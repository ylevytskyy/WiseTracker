package test.invalid.wisetracker

import android.util.Log
import wisetracker.core.DiagSink

/**
 * Diagnostics for a real-phone test: one line per event, tag WiseTracker. Only handed out for a
 * debuggable build (FLAG_DEBUGGABLE); release builds get null and log nothing. The lines are made
 * by wisetracker.core.DiagLine, which cannot carry a coordinate.
 */
object AndroidDiag : DiagSink {
  const val TAG = "WiseTracker"

  override fun log(line: String) {
    Log.i(TAG, line)
  }
}
