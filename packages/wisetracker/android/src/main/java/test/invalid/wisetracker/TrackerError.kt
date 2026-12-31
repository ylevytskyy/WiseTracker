package test.invalid.wisetracker

import expo.modules.kotlin.exception.CodedException

/**
 * A stable error code for JavaScript (the codes in src/errors.ts). The text is fixed, so no
 * native message can carry anything sensitive.
 */
class TrackerError(code: String) : CodedException(code, "WiseTracker error $code.", null)
