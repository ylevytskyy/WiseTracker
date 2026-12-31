import Foundation

/// Sends one HTTP request per call over its own ephemeral `URLSession` (slice 8.2, decisions 7, 11, 13).
/// - Redirects are never followed: the delegate completes `willPerformHTTPRedirection` with nil, so the 3xx response comes
///   back and `SyncCoordinator` decides with `RedirectPolicy`.
/// - `timeoutIntervalForRequest` and an overall watchdog both use the `http.timeout` value.
/// - The response body is read up to 64 KiB, the rest is dropped (the request is cancelled once the cap is reached).
/// - Network, timeout and TLS failures come back as status 0. `cancelInFlight()` makes the current and every later
///   request throw `CancellationError` until `clearCancel()`.
/// Blocks the calling thread (the sync worker), never the main thread.
public final class URLSessionTransport: HttpTransportPort, @unchecked Sendable {
  public static let maxBodyBytes = 64 * 1024

  private let diag: DiagSink?
  private let lock = NSLock()
  private var cancelled = false
  private var active: Exchange?

  public init(diag: DiagSink? = nil) {
    self.diag = diag
  }

  /// Cancels the request in flight and refuses new ones until `clearCancel()`. Never blocks.
  public func cancelInFlight() {
    lock.lock()
    cancelled = true
    let exchange = active
    lock.unlock()
    exchange?.cancelByCaller()
  }

  public func clearCancel() {
    lock.lock()
    cancelled = false
    lock.unlock()
  }

  public func send(method: String, url: String, headers: [String: String], body: String, timeoutMs: Int) throws
    -> HttpResponse
  {
    let host = SyncLog.host(of: url)
    guard let target = URL(string: url), let scheme = target.scheme?.lowercased(),
      scheme == "http" || scheme == "https", target.host != nil
    else {
      diag?.log("event=httpError host=\(host) reason=badUrl")
      return HttpResponse(status: 0)
    }
    let timeout = Double(max(timeoutMs, 1)) / 1000.0
    var request = URLRequest(url: target, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: timeout)
    request.httpMethod = method
    request.httpShouldHandleCookies = false
    for (name, value) in headers { request.setValue(value, forHTTPHeaderField: name) }
    request.httpBody = Data(body.utf8)

    let configuration = URLSessionConfiguration.ephemeral
    configuration.timeoutIntervalForRequest = timeout
    configuration.timeoutIntervalForResource = timeout
    configuration.waitsForConnectivity = false
    configuration.httpShouldSetCookies = false
    configuration.httpCookieStorage = nil
    configuration.urlCache = nil
    let exchange = Exchange(cap: Self.maxBodyBytes)
    let session = URLSession(configuration: configuration, delegate: exchange, delegateQueue: nil)
    let task = session.dataTask(with: request)
    exchange.task = task

    lock.lock()
    if cancelled {
      lock.unlock()
      session.invalidateAndCancel()
      throw CancellationError()
    }
    active = exchange
    lock.unlock()
    defer {
      lock.lock()
      if active === exchange { active = nil }
      lock.unlock()
      session.invalidateAndCancel()
    }

    task.resume()
    if exchange.done.wait(timeout: .now() + timeout) == .timedOut {
      exchange.timeOut()
      diag?.log("event=httpError host=\(host) reason=timeout")
      return HttpResponse(status: 0)
    }
    let outcome = exchange.outcome()
    if outcome.cancelledByCaller { throw CancellationError() }
    if let response = outcome.response, outcome.error == nil || outcome.capped {
      diag?.log("event=httpResponse host=\(host) status=\(response.statusCode)")
      return HttpResponse(
        status: response.statusCode, locationHeader: response.value(forHTTPHeaderField: "Location"),
        body: String(decoding: outcome.data, as: UTF8.self))
    }
    diag?.log("event=httpError host=\(host) code=\((outcome.error as NSError?)?.code ?? 0)")
    return HttpResponse(status: 0)
  }

  private final class Exchange: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    struct Outcome {
      var response: HTTPURLResponse?
      var data: Data
      var error: Error?
      var capped: Bool
      var cancelledByCaller: Bool
    }

    let done = DispatchSemaphore(value: 0)
    var task: URLSessionTask?
    private let cap: Int
    private let lock = NSLock()
    private var response: HTTPURLResponse?
    private var data = Data()
    private var error: Error?
    private var capped = false
    private var cancelledByCaller = false
    private var finished = false

    init(cap: Int) { self.cap = cap }

    func cancelByCaller() {
      lock.lock()
      cancelledByCaller = true
      lock.unlock()
      task?.cancel()
    }

    func timeOut() { task?.cancel() }

    func outcome() -> Outcome {
      lock.lock()
      defer { lock.unlock() }
      return Outcome(
        response: response, data: data, error: error, capped: capped, cancelledByCaller: cancelledByCaller)
    }

    func urlSession(
      _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
      newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
    ) {
      completionHandler(nil)
    }

    func urlSession(
      _ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
      completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
      lock.lock()
      self.response = response as? HTTPURLResponse
      lock.unlock()
      completionHandler(.allow)
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive chunk: Data) {
      lock.lock()
      let room = cap - data.count
      if room > 0 { data.append(chunk.prefix(room)) }
      let reached = chunk.count >= room
      if reached { capped = true }
      lock.unlock()
      if reached { dataTask.cancel() }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
      lock.lock()
      if !finished {
        finished = true
        self.error = error
      }
      lock.unlock()
      done.signal()
    }
  }
}
