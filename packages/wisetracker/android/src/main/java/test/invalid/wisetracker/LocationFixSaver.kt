package test.invalid.wisetracker

import wisetracker.core.FixSaver
import wisetracker.core.RawFix

/** Saves accepted fixes into the encrypted store. Never logs a fix. */
class LocationFixSaver(private val store: LocationStore) : FixSaver {
  override fun save(fix: RawFix, owner: String, journeyId: String, savedAtMs: Long) {
    val details =
      LocationDetails(fix.lat, fix.lon, fix.accuracyM, fix.recordedProtectedMs, fix.recordedWallMs)
    store.save(owner, journeyId, details, savedAtMs)
  }

  override fun count(owner: String, journeyId: String): Int = store.count(owner, journeyId)
}
