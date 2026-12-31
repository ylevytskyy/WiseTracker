package wisetracker.core

/** A single event emitted from native core toward the JS bridge. */
data class TrackingEvent<Payload>(
  val name: String,
  val payload: Payload,
  val watchId: String? = null,
)

/**
 * Pre-`ready` event gate with a bounded per-type ring buffer (default 100 events per event name).
 * Overflow drops the oldest buffered event of that same type while preserving cross-type order.
 * Uses a `flushing` gate so concurrent live emits cannot overtake buffered events or interleave
 * `location` -> `motionchange` transitions while keeping sink invocations outside the lock.
 */
class EventManager<Payload>(maxBufferedPerType: Int = 100) {
  val maxBufferedPerType: Int = maxOf(0, maxBufferedPerType)

  private val lock = Any()
  private var currentBridgeId: String? = null
  private var sink: ((TrackingEvent<Payload>) -> Unit)? = null
  private var ready: Boolean = false
  private var flushing: Boolean = false
  private val buffer = ArrayDeque<TrackingEvent<Payload>>()
  private val countsByType = mutableMapOf<String, Int>()
  private val droppedByType = mutableMapOf<String, Int>()

  val isReady: Boolean
    get() = synchronized(lock) { ready && sink != null }

  val activeBridgeId: String?
    get() = synchronized(lock) { currentBridgeId }

  val bufferedCount: Int
    get() = synchronized(lock) { buffer.size }

  fun bufferedCount(name: String): Int = synchronized(lock) { countsByType[name] ?: 0 }

  fun droppedCount(name: String): Int = synchronized(lock) { droppedByType[name] ?: 0 }

  fun attach(
    bridgeId: String,
    ready: Boolean = false,
    sink: (TrackingEvent<Payload>) -> Unit,
  ) {
    val shouldDrain =
      synchronized(lock) {
        this.currentBridgeId = bridgeId
        this.sink = sink
        this.ready = ready
        if (ready && !this.flushing) {
          this.flushing = true
          true
        } else {
          false
        }
      }
    if (shouldDrain) {
      drainLoop()
    }
  }

  fun markReady(bridgeId: String) {
    val shouldDrain =
      synchronized(lock) {
        if (this.currentBridgeId != bridgeId || this.sink == null) {
          false
        } else {
          this.ready = true
          if (!this.flushing) {
            this.flushing = true
            true
          } else {
            false
          }
        }
      }
    if (shouldDrain) {
      drainLoop()
    }
  }

  fun detach(bridgeId: String) {
    synchronized(lock) {
      if (this.currentBridgeId != bridgeId) return
      this.currentBridgeId = null
      this.sink = null
      this.ready = false
    }
  }

  fun emit(event: TrackingEvent<Payload>) {
    val shouldDrain =
      synchronized(lock) {
        val live = this.ready && this.sink != null
        enqueueLocked(event, enforceCap = !live)
        if (live && !this.flushing) {
          this.flushing = true
          true
        } else {
          false
        }
      }
    if (shouldDrain) {
      drainLoop()
    }
  }

  /** Emits `location` strictly before `motionchange` (both live and when buffered). */
  fun emitMotionTransition(location: Payload, motionChange: Payload) {
    val locEvent = TrackingEvent("location", location)
    val mcEvent = TrackingEvent("motionchange", motionChange)
    val shouldDrain =
      synchronized(lock) {
        val live = this.ready && this.sink != null
        enqueueLocked(locEvent, enforceCap = !live)
        enqueueLocked(mcEvent, enforceCap = !live)
        if (live && !this.flushing) {
          this.flushing = true
          true
        } else {
          false
        }
      }
    if (shouldDrain) {
      drainLoop()
    }
  }

  private fun drainLoop() {
    while (true) {
      val next: Pair<(TrackingEvent<Payload>) -> Unit, TrackingEvent<Payload>>? =
        synchronized(lock) {
          val activeSink = this.sink
          if (!this.ready || activeSink == null || this.buffer.isEmpty()) {
            this.flushing = false
            null
          } else {
            val event = this.buffer.removeFirst()
            val remaining = (this.countsByType[event.name] ?: 1) - 1
            if (remaining <= 0) {
              this.countsByType.remove(event.name)
            } else {
              this.countsByType[event.name] = remaining
            }
            activeSink to event
          }
        }
      if (next == null) return
      next.first(next.second)
    }
  }

  private fun enqueueLocked(event: TrackingEvent<Payload>, enforceCap: Boolean) {
    if (enforceCap) {
      if (maxBufferedPerType <= 0) {
        droppedByType[event.name] = (droppedByType[event.name] ?: 0) + 1
        return
      }
      val current = countsByType[event.name] ?: 0
      if (current >= maxBufferedPerType) {
        val idx = buffer.indexOfFirst { it.name == event.name }
        if (idx >= 0) {
          buffer.removeAt(idx)
          countsByType[event.name] = current - 1
          droppedByType[event.name] = (droppedByType[event.name] ?: 0) + 1
        }
      }
    }
    buffer.addLast(event)
    countsByType[event.name] = (countsByType[event.name] ?: 0) + 1
  }
}
