package wisetracker.core

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RuntimeRpcDispatcherTest {
  private fun withRuntime(block: (TrackingRuntimeCore) -> Unit) {
    val runtime = TrackingRuntimeCore()
    try {
      runtime.ready("b1", emptyMap()).get(2, TimeUnit.SECONDS)
      block(runtime)
    } finally {
      runtime.close()
    }
  }

  private val geofenceStore = FakeGeofenceWriteStore()
  private val geofenceChanges = mutableListOf<GeofenceChange>()
  private val geofences = GeofenceService(geofenceStore) { geofenceChanges.add(it) }

  private fun geofence(id: String) = mapOf<String, Any?>("identifier" to id, "latitude" to 1.0, "longitude" to 2.0, "radius" to 50.0)

  private fun state(runtime: TrackingRuntimeCore) = runtime.getState().get(2, TimeUnit.SECONDS)

  private fun only(body: String): RpcCommand = RpcParser.parse(body).commands.single()

  @Test
  fun setConfigFromAResponseBodyCommitsTheConfig() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    val outcome = dispatcher.execute(only("""{"background_geolocation":[["setConfig",{"distanceFilter":37}]]}"""))
    assertEquals(RpcOutcome.DONE, outcome)
    assertEquals(37.0, (state(runtime).config["distanceFilter"] as Number).toDouble())
  }

  @Test
  fun startTurnsTrackingOn() = withRuntime { runtime ->
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.Start))
    val after = state(runtime)
    assertTrue(after.enabled)
    assertEquals("location", after.trackingMode)
  }

  @Test
  fun stopTurnsTrackingOff() = withRuntime { runtime ->
    runtime.start().get(2, TimeUnit.SECONDS)
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.Stop))
    assertFalse(state(runtime).enabled)
  }

  @Test
  fun startGeofencesSwitchesToGeofenceMode() = withRuntime { runtime ->
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.StartGeofences))
    assertEquals("geofences", state(runtime).trackingMode)
  }

  @Test
  fun changePaceSetsIsMoving() = withRuntime { runtime ->
    runtime.start().get(2, TimeUnit.SECONDS)
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.ChangePace(true)))
    assertTrue(state(runtime).isMoving)
  }

  @Test
  fun changePaceFalseMakesAMovingRuntimeStationary() = withRuntime { runtime ->
    runtime.start().get(2, TimeUnit.SECONDS)
    runtime.changePace(true).get(2, TimeUnit.SECONDS)
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.ChangePace(false)))
    assertFalse(state(runtime).isMoving)
  }

  @Test
  fun executeReturnsOnlyAfterTheRuntimeOperationCompleted() = withRuntime { runtime ->
    val release = CountDownLatch(1)
    runtime.queue.submit { release.await(5, TimeUnit.SECONDS) }
    val returned = CountDownLatch(1)
    val caller = Thread {
      RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.Stop)
      returned.countDown()
    }
    caller.start()
    try {
      assertFalse(returned.await(300, TimeUnit.MILLISECONDS), "execute returned while the runtime queue was blocked")
    } finally {
      release.countDown()
    }
    assertTrue(returned.await(5, TimeUnit.SECONDS))
  }

  @Test
  fun setOdometerSetsTheOdometerWhileTrackingIsOff() = withRuntime { runtime ->
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.SetOdometer(1234.5)))
    assertEquals(1234.5, state(runtime).odometer)
  }

  @Test
  fun resetOdometerSetsTheOdometerToZero() = withRuntime { runtime ->
    runtime.setOdometer(50.0).get(2, TimeUnit.SECONDS)
    assertEquals(RpcOutcome.DONE, RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.ResetOdometer))
    assertEquals(0.0, state(runtime).odometer)
  }

  @Test
  fun destroyLocationsCallsTheDatabaseDeleteOnce() = withRuntime { runtime ->
    val calls = AtomicInteger()
    val outcome = RuntimeRpcDispatcher(runtime, geofences) { calls.incrementAndGet() }.execute(RpcCommand.DestroyLocations)
    assertEquals(RpcOutcome.DONE, outcome)
    assertEquals(1, calls.get())
  }

  @Test
  fun aFailingDestroyLocationsThrows() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) { throw IllegalStateException("disk") }
    assertFailsWith<IllegalStateException> { dispatcher.execute(RpcCommand.DestroyLocations) }
  }

  @Test
  fun aRejectedRuntimeOperationThrows() = withRuntime { runtime ->
    assertFailsWith<Exception> { RuntimeRpcDispatcher(runtime, geofences) {}.execute(RpcCommand.SetOdometer(-1.0)) }
  }

  @Test
  fun theScheduleAndLogCommandsAreUnsupported() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) { error("must not run") }
    val later = listOf(RpcCommand.StartSchedule, RpcCommand.StopSchedule, RpcCommand.UploadLog("https://example.com/log"), RpcCommand.DestroyLog)
    for (command in later) assertEquals(RpcOutcome.UNSUPPORTED, dispatcher.execute(command), command.name)
    assertFalse(state(runtime).enabled)
    assertTrue(geofenceChanges.isEmpty())
  }

  @Test
  fun addGeofenceStoresTheGeofence() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    assertEquals(RpcOutcome.DONE, dispatcher.execute(RpcCommand.AddGeofence(geofence("a"))))
    assertEquals(listOf("a"), geofences.list().map { it.definition.identifier })
  }

  @Test
  fun addGeofencesStoresEveryGeofence() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    assertEquals(RpcOutcome.DONE, dispatcher.execute(RpcCommand.AddGeofences(listOf(geofence("a"), geofence("b")))))
    assertEquals(listOf("a", "b"), geofences.list().map { it.definition.identifier })
  }

  @Test
  fun addGeofencesWithOneBadEntryStoresNoneOfTheBatch() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    val bad = mapOf<String, Any?>("identifier" to "c", "latitude" to 91.0, "longitude" to 2.0, "radius" to 50.0)
    val e = assertFailsWith<GeofenceError> { dispatcher.execute(RpcCommand.AddGeofences(listOf(geofence("a"), geofence("b"), bad))) }
    assertEquals("INVALID_ARGUMENT", e.code)
    assertEquals(emptyList(), geofences.list())
  }

  @Test
  fun removeGeofenceRemovesIt() = withRuntime { runtime ->
    geofences.add(geofence("a"))
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    assertEquals(RpcOutcome.DONE, dispatcher.execute(RpcCommand.RemoveGeofence("a")))
    assertEquals(0, geofenceStore.count())
  }

  @Test
  fun removeGeofencesWithNullRemovesAllAndWithAListRemovesThoseOnly() = withRuntime { runtime ->
    geofences.addAll(listOf(geofence("a"), geofence("b"), geofence("c")))
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    assertEquals(RpcOutcome.DONE, dispatcher.execute(RpcCommand.RemoveGeofences(listOf("a"))))
    assertEquals(listOf("b", "c"), geofences.list().map { it.definition.identifier })
    assertEquals(RpcOutcome.DONE, dispatcher.execute(RpcCommand.RemoveGeofences(null)))
    assertEquals(0, geofenceStore.count())
    assertEquals(GeofenceChange.REMOVED_ALL, geofenceChanges.last())
  }

  @Test
  fun geofenceErrorsPropagateFromEveryGeofenceCommand() = withRuntime { runtime ->
    val dispatcher = RuntimeRpcDispatcher(runtime, geofences) {}
    assertEquals("INVALID_ARGUMENT", assertFailsWith<GeofenceError> { dispatcher.execute(RpcCommand.AddGeofence(mapOf("identifier" to "a"))) }.code)
    assertEquals("INVALID_ARGUMENT", assertFailsWith<GeofenceError> { dispatcher.execute(RpcCommand.AddGeofences(listOf(mapOf("identifier" to "a")))) }.code)
    assertEquals("NOT_FOUND", assertFailsWith<GeofenceError> { dispatcher.execute(RpcCommand.RemoveGeofence("zz")) }.code)
    assertEquals("NOT_FOUND", assertFailsWith<GeofenceError> { dispatcher.execute(RpcCommand.RemoveGeofences(listOf("zz"))) }.code)
    assertEquals(0, geofenceStore.count())
  }

  @Test
  fun aFailingGeofenceRpcIsLoggedAsRpcFailedByTheService() = withRuntime { runtime ->
    val worker = Executors.newSingleThreadExecutor()
    try {
      val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
      val service = RpcService(SyncExecutor { worker.execute(it) }, RuntimeRpcDispatcher(runtime, geofences) {}, object : DiagSink { override fun log(line: String) { lines.add(line) } })
      service.responseBody(200, """{"background_geolocation":[["removeGeofence","missing"]]}""")
      val drained = CountDownLatch(1)
      worker.execute { drained.countDown() }
      assertTrue(drained.await(5, TimeUnit.SECONDS))
      assertEquals(listOf("RPC failed: removeGeofence"), lines)
    } finally {
      worker.shutdownNow()
    }
  }

  @Test
  fun aServiceWiredToTheRuntimeRunsInvalidBeforeStopEndToEnd() = withRuntime { runtime ->
    runtime.start().get(2, TimeUnit.SECONDS)
    val worker = Executors.newSingleThreadExecutor()
    try {
      val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
      val service = RpcService(SyncExecutor { worker.execute(it) }, RuntimeRpcDispatcher(runtime, geofences) {}, object : DiagSink { override fun log(line: String) { lines.add(line) } })
      service.responseBody(401, """{"background_geolocation":[["bogus"],["setConfig","x"],["stop"]]}""")
      val drained = CountDownLatch(1)
      worker.execute { drained.countDown() }
      assertTrue(drained.await(5, TimeUnit.SECONDS))
      assertFalse(state(runtime).enabled)
      assertEquals(listOf("RPC invalid: #0", "RPC invalid: #1 setConfig"), lines)
    } finally {
      worker.shutdownNow()
    }
  }
}
