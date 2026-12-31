package test.invalid.wisetracker

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import wisetracker.core.HttpResponse
import wisetracker.core.HttpTransportPort

/**
 * One request over HttpURLConnection. Redirects are never followed here (the core decides), the timeout covers
 * connect and read and, as an overall deadline of the same length, the whole request, and the body is read for every status (error stream included), capped at 64 KiB. Network
 * failures answer status 0; an interrupt or [cancel] surfaces as an exception so the core unlocks its claim.
 */
class HttpUrlConnectionTransport : HttpTransportPort {
  @Volatile private var current: HttpURLConnection? = null
  @Volatile private var cancelled = false
  @Volatile private var timedOut = false

  /** Aborts the request in flight from another thread; that [send] then throws a [CancellationException]. */
  fun cancel() {
    cancelled = true
    current?.disconnect()
  }

  override fun send(method: String, url: String, headers: Map<String, String>, body: String, timeoutMs: Int): HttpResponse {
    if (Thread.interrupted()) throw InterruptedException()
    cancelled = false
    timedOut = false
    val target = try { URL(url) } catch (_: java.net.MalformedURLException) { return HttpResponse(0) }
    if (target.protocol != "http" && target.protocol != "https") return HttpResponse(0)
    val conn =
      try {
        target.openConnection() as HttpURLConnection
      } catch (_: IOException) {
        return HttpResponse(0)
      }
    current = conn
    // Overall deadline: the read timeout restarts on every byte, so a trickling server would hold the worker.
    val watchdog: ScheduledFuture<*> =
      watchdogs.schedule({ timedOut = true; conn.disconnect() }, timeoutMs.toLong(), TimeUnit.MILLISECONDS)
    try {
      conn.instanceFollowRedirects = false
      conn.useCaches = false
      conn.connectTimeout = timeoutMs
      conn.readTimeout = timeoutMs
      conn.requestMethod = method
      for ((name, value) in headers) conn.setRequestProperty(name, value)
      // Only POST and PUT reach here (config normalization), so there is always a body.
      val bytes = body.toByteArray(Charsets.UTF_8)
      conn.doOutput = true
      conn.setFixedLengthStreamingMode(bytes.size)
      conn.outputStream.use { it.write(bytes) }
      val status = conn.responseCode
      if (status <= 0) return HttpResponse(0)
      val location = conn.getHeaderField("Location")
      val stream = try { conn.inputStream } catch (_: IOException) { conn.errorStream }
      val text = stream?.use(::readCapped) ?: ""
      return if (timedOut) { endIfAborted(); HttpResponse(0) } else HttpResponse(status, location, text)
    } catch (_: java.net.ProtocolException) {
      return HttpResponse(0)
    } catch (_: IOException) {
      endIfAborted()
      return HttpResponse(0)
    } finally {
      watchdog.cancel(false)
      current = null
      conn.disconnect()
    }
  }

  private fun endIfAborted() {
    if (cancelled) throw CancellationException("cancelled")
    if (Thread.interrupted()) throw InterruptedException()
  }

  private fun readCapped(input: InputStream): String {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (out.size() < MAX_BODY_BYTES) {
      val n = input.read(buffer, 0, minOf(buffer.size, MAX_BODY_BYTES - out.size()))
      if (n < 0) break
      out.write(buffer, 0, n)
    }
    return out.toString("UTF-8")
  }

  private companion object {
    const val MAX_BODY_BYTES = 64 * 1024
    val watchdogs = Executors.newSingleThreadScheduledExecutor { Thread(it, "wisetracker-http-deadline").apply { isDaemon = true } }
  }
}
