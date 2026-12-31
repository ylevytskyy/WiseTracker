package test.invalid.wisetracker

import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.security.SecureRandom
import org.json.JSONArray
import org.json.JSONObject
import wisetracker.core.AccessLevel
import wisetracker.core.EndReason
import wisetracker.core.Gap
import wisetracker.core.JourneyRecord
import wisetracker.core.JourneyStore
import wisetracker.core.Mode
import wisetracker.core.PortFailure
import wisetracker.core.Reason
import wisetracker.core.SpaceCheck
import wisetracker.core.Status

/**
 * The journey record, in one JSON file next to the location database (same folder, noBackupFilesDir,
 * so Android never backs it up). Ids, times and status only, never a location. Each save is an
 * atomic write (AtomicFile: new bytes written and synced to disk, then the old file replaced; an
 * interrupted write leaves the previous record). Also reserves the space the end needs: a 64 KiB
 * file that saving an ending or ended record gives back first. Never overwrites a file it can't read.
 */
class JourneyStateStore(val directory: File) : JourneyStore, SpaceCheck {
  private val lock = Any()
  private val file get() = File(directory, "journey.json")
  private val reserve get() = File(directory, "end-reserve.bin")
  private var verified = false

  override fun save(record: JourneyRecord) {
    synchronized(lock) {
      try {
        ensureDirectory()
        verifyReadable()
        // The end must never fail for lack of space: use the reserve first.
        if (record.status == Status.ENDING || record.status == Status.ENDED) reserve.delete()
        val bytes = encode(record).toString().toByteArray()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
          out.write(bytes)
          atomic.finishWrite(out)
        } catch (e: Exception) {
          atomic.failWrite(out)
          throw e
        }
      } catch (e: PortFailure) {
        throw e
      } catch (e: Exception) {
        throw PortFailure()
      }
    }
  }

  override fun load(): JourneyRecord? =
    synchronized(lock) {
      try {
        ensureDirectory()
        readLocked().also { verified = true }
      } catch (e: PortFailure) {
        throw e
      } catch (e: Exception) {
        throw PortFailure()
      }
    }

  override fun clear() {
    synchronized(lock) {
      try {
        ensureDirectory()
        verifyReadable()
        AtomicFile(file).delete()
      } catch (e: PortFailure) {
        throw e
      } catch (e: Exception) {
        throw PortFailure()
      }
    }
  }

  override fun endSpaceReserved(): Boolean =
    synchronized(lock) {
      try {
        ensureDirectory()
        if (reserve.length() >= RESERVE_BYTES) return true
        val bytes = ByteArray(RESERVE_BYTES).also { SecureRandom().nextBytes(it) }
        FileOutputStream(reserve).use {
          it.write(bytes)
          it.fd.sync()
        }
        true
      } catch (e: Exception) {
        false
      }
    }

  private fun ensureDirectory() {
    if (!directory.isDirectory && !directory.mkdirs()) throw PortFailure()
  }

  private fun verifyReadable() {
    if (!verified) {
      readLocked()
      verified = true
    }
  }

  /** The saved record, or null when there is none. Throws PortFailure when the file can't be read. */
  private fun readLocked(): JourneyRecord? {
    val text =
      try {
        String(AtomicFile(file).readFully())
      } catch (e: FileNotFoundException) {
        return null
      }
    return decode(text) ?: throw PortFailure()
  }

  companion object {
    const val RESERVE_BYTES = 65_536

    internal fun encode(r: JourneyRecord): JSONObject =
      JSONObject().apply {
        put("id", r.id)
        put("owner", r.owner)
        put("timeLimitMs", r.timeLimitMs)
        put("maxLimitMs", r.maxLimitMs)
        put("timeSource", r.timeSource)
        put("access", r.access.wire)
        put("status", r.status.wire)
        put("needsResume", r.needsResume)
        put("startedAtMs", r.startedAtMs)
        put("deadlineMs", r.deadlineMs)
        put("stopPending", r.stopPending)
        put("continuePending", r.continuePending)
        put(
          "gaps",
          JSONArray().apply {
            for (g in r.gaps) {
              put(
                JSONObject().apply {
                  put("fromMs", g.fromMs)
                  put("reason", g.reason.wire)
                  if (g.toMs != null) put("toMs", g.toMs)
                }
              )
            }
          },
        )
        r.mode?.let { put("mode", it.wire) }
        r.pauseReason?.let { put("pauseReason", it.wire) }
        r.lastLocationAtMs?.let { put("lastLocationAtMs", it) }
        r.endReason?.let { put("endReason", it.wire) }
      }

    internal fun decode(text: String): JourneyRecord? =
      try {
        val o = JSONObject(text)
        val gaps = mutableListOf<Gap>()
        val rawGaps = o.getJSONArray("gaps")
        for (i in 0 until rawGaps.length()) {
          val g = rawGaps.getJSONObject(i)
          gaps.add(
            Gap(
              g.getLong("fromMs"),
              if (g.has("toMs")) g.getLong("toMs") else null,
              Reason.entries.first { it.wire == g.getString("reason") },
            )
          )
        }
        JourneyRecord(
          id = o.getString("id"),
          owner = o.getString("owner"),
          timeLimitMs = o.getLong("timeLimitMs"),
          maxLimitMs = o.getLong("maxLimitMs"),
          timeSource = o.getString("timeSource"),
          access = AccessLevel.fromWire(o.getString("access")),
          status = Status.entries.first { it.wire == o.getString("status") },
          mode = if (o.has("mode")) Mode.entries.first { it.wire == o.getString("mode") } else null,
          pauseReason =
            if (o.has("pauseReason")) Reason.entries.first { it.wire == o.getString("pauseReason") } else null,
          needsResume = o.getBoolean("needsResume"),
          startedAtMs = o.getLong("startedAtMs"),
          deadlineMs = o.getLong("deadlineMs"),
          lastLocationAtMs = if (o.has("lastLocationAtMs")) o.getLong("lastLocationAtMs") else null,
          gaps = gaps,
          endReason =
            if (o.has("endReason")) EndReason.entries.first { it.wire == o.getString("endReason") } else null,
          stopPending = o.optBoolean("stopPending", false),
          continuePending = o.optBoolean("continuePending", false),
        )
      } catch (e: Exception) {
        null
      }
  }
}
