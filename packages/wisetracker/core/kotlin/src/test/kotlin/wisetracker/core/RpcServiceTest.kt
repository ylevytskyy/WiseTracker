package wisetracker.core

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val WAIT_SECONDS = 5L

/** Records every command; [behavior] decides each outcome (default DONE) and may block or throw. */
private class FakeDispatcher : RpcDispatcher {
  val executed = CopyOnWriteArrayList<RpcCommand>()
  val threads = CopyOnWriteArrayList<String>()
  val running = AtomicInteger()
  val maxRunning = AtomicInteger()
  @Volatile var behavior: (RpcCommand) -> RpcOutcome = { RpcOutcome.DONE }

  override fun execute(command: RpcCommand): RpcOutcome {
    val now = running.incrementAndGet()
    maxRunning.accumulateAndGet(now) { a, b -> maxOf(a, b) }
    try {
      executed.add(command)
      threads.add(Thread.currentThread().name)
      return behavior(command)
    } finally {
      running.decrementAndGet()
    }
  }
}

private class RpcHarness {
  val dispatcher = FakeDispatcher()
  val diag = CapturingDiag()
  private val workerPool: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "rpc-worker") }
  val worker = SyncExecutor { workerPool.execute(it) }
  val service = RpcService(worker, dispatcher, diag)

  /** Waits until everything queued so far has run. */
  fun drain() {
    val done = CountDownLatch(1)
    worker.execute { done.countDown() }
    assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS), "worker did not drain")
  }

  fun names() = dispatcher.executed.map { it.name }

  fun close() {
    workerPool.shutdownNow()
  }
}

class RpcServiceTest {
  private val h = RpcHarness()

  @AfterTest
  fun tearDown() = h.close()

  private fun body(commands: String) = """{"background_geolocation":$commands}"""

  @Test
  fun `commands run in order with their typed arguments`() {
    h.service.responseBody(200, body("""[["start"],["changePace",true],["setConfig",{"a":1}],["setOdometer",5],["stop"]]"""))
    h.drain()
    assertEquals(
      listOf(
        RpcCommand.Start,
        RpcCommand.ChangePace(true),
        RpcCommand.SetConfig(mapOf("a" to 1L)),
        RpcCommand.SetOdometer(5.0),
        RpcCommand.Stop,
      ),
      h.dispatcher.executed.toList(),
    )
  }

  @Test
  fun `the single-command form runs one command`() {
    h.service.responseBody(200, body("""["changePace",true]"""))
    h.drain()
    assertEquals(listOf<RpcCommand>(RpcCommand.ChangePace(true)), h.dispatcher.executed.toList())
  }

  @Test
  fun `an invalid entry before stop is skipped, logged with index and stop still runs`() {
    h.service.responseBody(200, body("""[["bogus"],["stop"]]"""))
    h.drain()
    assertEquals(listOf("stop"), h.names())
    assertEquals(listOf("RPC invalid: #0"), h.diag.lines.toList())
  }

  @Test
  fun `an invalid entry of a known command is logged with its name`() {
    h.service.responseBody(200, body("""[["start"],["setOdometer",-1]]"""))
    h.drain()
    assertEquals(listOf("start"), h.names())
    assertEquals(listOf("RPC invalid: #1 setOdometer"), h.diag.lines.toList())
  }

  @Test
  fun `invalid entries are logged on the calling thread before responseBody returns`() {
    val blocked = CountDownLatch(1)
    h.worker.execute { blocked.await() } // the worker is busy: nothing queued can run yet
    h.service.responseBody(200, body("""[["nope"]]"""))
    assertEquals(listOf("RPC invalid: #0"), h.diag.lines.toList())
    blocked.countDown()
  }

  @Test
  fun `an unsupported command is logged and skipped, the next one runs`() {
    h.dispatcher.behavior = { if (it is RpcCommand.StartSchedule) RpcOutcome.UNSUPPORTED else RpcOutcome.DONE }
    h.service.responseBody(200, body("""[["startSchedule"],["stop"]]"""))
    h.drain()
    assertEquals(listOf("startSchedule", "stop"), h.names())
    assertEquals(listOf("RPC unsupported: startSchedule"), h.diag.lines.toList())
  }

  @Test
  fun `every run command is logged by name with its outcome and never its arguments`() {
    val store = MemoryLogStore()
    val logger = installTestLogger(store, "Info")
    try {
      h.dispatcher.behavior = {
        when {
          it is RpcCommand.StartSchedule -> RpcOutcome.UNSUPPORTED
          it is RpcCommand.SetConfig -> throw IllegalStateException("boom")
          else -> RpcOutcome.DONE
        }
      }
      h.service.responseBody(
        200,
        body("""[["start"],["setConfig",{"accessToken":"abc123SECRETvalue"}],["startSchedule"],["stop"]]"""),
      )
      h.drain()
      logger.flush()
      assertEquals(
        listOf("rpc run start", "rpc run setConfig failed", "rpc run startSchedule unsupported", "rpc run stop"),
        store.lines,
      )
    } finally {
      uninstallTestLogger()
    }
  }

  @Test
  fun `a failing command is logged and the next one still runs`() {
    h.dispatcher.behavior = { if (it is RpcCommand.SetConfig) throw IllegalStateException("boom") else RpcOutcome.DONE }
    h.service.responseBody(200, body("""[["setConfig",{"a":1}],["stop"]]"""))
    h.drain()
    assertEquals(listOf("setConfig", "stop"), h.names())
    assertEquals(listOf("RPC failed: setConfig"), h.diag.lines.toList())
  }

  @Test
  fun `commands of two batches run in arrival order`() {
    h.service.responseBody(200, body("""[["start"],["changePace",true]]"""))
    h.service.responseBody(401, body("""[["stop"],["resetOdometer"]]"""))
    h.drain()
    assertEquals(listOf("start", "changePace", "stop", "resetOdometer"), h.names())
  }

  @Test
  fun `a command starts only after the previous one completed`() {
    h.dispatcher.behavior = {
      Thread.sleep(20)
      RpcOutcome.DONE
    }
    h.service.responseBody(200, body("""[["start"],["stop"],["resetOdometer"]]"""))
    h.service.responseBody(200, body("""[["destroyLocations"]]"""))
    h.drain()
    assertEquals(4, h.dispatcher.executed.size)
    assertEquals(1, h.dispatcher.maxRunning.get())
    assertEquals(setOf("rpc-worker"), h.dispatcher.threads.toSet())
  }

  @Test
  fun `responseBody returns while a command is still running`() {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    h.dispatcher.behavior = {
      started.countDown()
      release.await(WAIT_SECONDS, TimeUnit.SECONDS)
      RpcOutcome.DONE
    }
    h.service.responseBody(200, body("""[["start"]]"""))
    assertTrue(started.await(WAIT_SECONDS, TimeUnit.SECONDS))
    h.service.responseBody(200, body("""[["stop"]]""")) // returns although "start" is still running
    assertEquals(listOf("start"), h.names())
    release.countDown()
    h.drain()
    assertEquals(listOf("start", "stop"), h.names())
  }

  @Test
  fun `every status carries commands`() {
    for (status in listOf(200, 201, 401, 404, 500)) h.service.responseBody(status, body("""[["start"]]"""))
    h.drain()
    assertEquals(5, h.dispatcher.executed.size)
  }

  @Test
  fun `a body that carries no commands logs nothing and runs nothing`() {
    for (text in listOf("", "not json", """{"x":1}""", body("[]"), body("""{"stop":true}"""))) h.service.responseBody(200, text)
    h.drain()
    assertTrue(h.dispatcher.executed.isEmpty())
    assertTrue(h.diag.lines.isEmpty())
  }

  @Test
  fun `log lines never carry an argument or the body`() {
    val secret = "rpc-leak-probe-value"
    h.dispatcher.behavior = {
      when (it) {
        is RpcCommand.SetConfig -> throw IllegalStateException(secret)
        is RpcCommand.UploadLog -> RpcOutcome.UNSUPPORTED
        else -> RpcOutcome.DONE
      }
    }
    h.service.responseBody(
      200,
      body("""[["setConfig",{"http":{"headers":{"Authorization":"$secret"}}}],["uploadLog","https://x.example.com/$secret"],["changePace","$secret"],["$secret"]]"""),
    )
    h.drain()
    assertEquals(
      listOf("RPC invalid: #2 changePace", "RPC invalid: #3", "RPC failed: setConfig", "RPC unsupported: uploadLog"),
      h.diag.lines.toList(),
    )
    assertFalse(h.diag.lines.any { it.contains(secret) })
  }

  @Test
  fun `the worker is not the sync executor, so a command that starts a sync and waits does not deadlock`() {
    val syncPool = Executors.newSingleThreadExecutor { Thread(it, "sync-worker") }
    try {
      val sync = SyncExecutor { syncPool.execute(it) }
      h.dispatcher.behavior = {
        val synced = CountDownLatch(1)
        sync.execute { synced.countDown() } // like sync(): queue a drain on the sync executor and wait for it
        if (!synced.await(WAIT_SECONDS, TimeUnit.SECONDS)) throw IllegalStateException("sync never ran")
        RpcOutcome.DONE
      }
      val finished = CountDownLatch(1)
      // The coordinator calls responseBody from a task on the sync executor.
      sync.execute {
        h.service.responseBody(200, body("""[["changePace",true]]"""))
        finished.countDown()
      }
      assertTrue(finished.await(WAIT_SECONDS, TimeUnit.SECONDS), "responseBody did not return")
      h.drain()
      assertEquals(listOf("changePace"), h.names())
      assertTrue(h.diag.lines.isEmpty(), "command failed: ${h.diag.lines}")
    } finally {
      syncPool.shutdownNow()
    }
  }

  @Test
  fun `an interrupted command restores the flag, is not logged and does not throw`() {
    val tasks = mutableListOf<Runnable>()
    val service = RpcService({ tasks.add(it) }, FakeDispatcher().also { it.behavior = { throw InterruptedException() } }, h.diag)
    service.responseBody(200, body("""[["start"]]"""))
    try {
      tasks.single().run()
      assertTrue(Thread.interrupted(), "interrupt flag restored")
    } finally {
      Thread.interrupted()
    }
    assertTrue(h.diag.lines.isEmpty())
  }

  @Test
  fun `a service without a logger still runs commands`() {
    val service = RpcService(h.worker, h.dispatcher, null)
    service.responseBody(200, body("""[["bogus"],["stop"]]"""))
    h.drain()
    assertEquals(listOf("stop"), h.names())
  }
}
