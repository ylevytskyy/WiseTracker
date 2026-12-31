package wisetracker.core

import kotlin.test.Test
import kotlin.test.assertEquals

class UpdatesRemovalTest {
  private val diag = RecordingDiag()

  @Test
  fun aRemovalThatWorksIsTriedOnceAndLogsNothing() {
    var attempts = 0
    UpdatesRemoval.remove(diag) { attempts += 1 }
    assertEquals(1, attempts)
    assertEquals(emptyList<String>(), diag.lines)
  }

  @Test
  fun aFailedRemovalIsLoggedAndTriedOnceMore() {
    var attempts = 0
    UpdatesRemoval.remove(diag) { onFailure -> attempts += 1; if (attempts == 1) onFailure(RuntimeException("x")) }
    assertEquals(2, attempts)
    assertEquals(listOf("event=locationRequest state=stopFailed"), diag.lines)
  }

  @Test
  fun aRemovalThatKeepsFailingIsLoggedEachTimeButTriedOnlyTwice() {
    var attempts = 0
    UpdatesRemoval.remove(diag) { onFailure -> attempts += 1; onFailure(RuntimeException("x")) }
    assertEquals(2, attempts)
    assertEquals(2, diag.lines.size)
  }
}
