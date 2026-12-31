package test.invalid.wisetracker

import java.io.File

class OpenedStores(val locations: LocationStore, val state: JourneyStateStore)

/**
 * Opens both stores in the library folder. If the folder can't be found or created, nothing is
 * opened and the caller refuses to start: there is no fallback folder, so locations and journey
 * state never end up somewhere that is backed up.
 */
object StoreBootstrap {
  fun open(directory: () -> File, keys: JourneyKeys): OpenedStores? =
    try {
      val dir = directory()
      OpenedStores(LocationStore(dir, keys), JourneyStateStore(dir))
    } catch (e: Exception) {
      null
    }
}
