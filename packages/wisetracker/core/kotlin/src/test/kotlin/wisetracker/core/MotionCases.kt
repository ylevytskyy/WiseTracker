package wisetracker.core

object MotionCases {
  private fun mDouble(v: Any?): Double? =
    when (v) {
      is Number -> v.toDouble()
      is String -> v.toDoubleOrNull()
      else -> null
    }

  private fun mLong(v: Any?): Long? = (v as? Number)?.toLong()

  private fun mInt(v: Any?): Int? = (v as? Number)?.toInt()

  @Suppress("UNCHECKED_CAST")
  private fun parseConfig(raw: Map<String, Any?>, platform: ConfigPlatform): MotionConfig {
    var cfg = MotionConfig.defaults(platform)
    (raw["isMoving"] as? Boolean)?.let { cfg = cfg.copy(isMoving = it) }
    mDouble(raw["stationaryRadius"])?.let { cfg = cfg.copy(stationaryRadius = it) }
    mDouble(raw["stopTimeout"])?.let { cfg = cfg.copy(stopTimeoutMinutes = it) }
    mDouble(raw["stopDetectionDelay"])?.let { cfg = cfg.copy(stopDetectionDelayMinutes = it) }
    mLong(raw["motionTriggerDelay"])?.let { cfg = cfg.copy(motionTriggerDelayMs = it) }
    (raw["disableStopDetection"] as? Boolean)?.let { cfg = cfg.copy(disableStopDetection = it) }
    (raw["pausesLocationUpdatesAutomatically"] as? Boolean)?.let { b ->
      cfg =
        if (!b) cfg.copy(pausesLocationUpdatesAutomatically = false, disableStopDetection = true, preventSuspend = false)
        else cfg.copy(pausesLocationUpdatesAutomatically = true)
    }
    (raw["stopOnStationary"] as? Boolean)?.let { cfg = cfg.copy(stopOnStationary = it) }
    mDouble(raw["stopAfterElapsedMinutes"])?.let { cfg = cfg.copy(stopAfterElapsedMinutes = it) }
    when (val ta = raw["triggerActivities"]) {
      is String -> cfg = cfg.copy(triggerActivities = MotionActivityType.parseTriggerList(ta))
      is List<*> ->
        cfg = cfg.copy(triggerActivities = MotionActivityType.parseTriggerList(ta.filterIsInstance<String>().joinToString(",")))
    }
    (raw["useSignificantChangesOnly"] as? Boolean)?.let { cfg = cfg.copy(useSignificantChangesOnly = it) }
    (raw["preventSuspend"] as? Boolean)?.let { b ->
      cfg = cfg.copy(preventSuspend = b && cfg.pausesLocationUpdatesAutomatically)
    }
    mInt(raw["heartbeatInterval"])?.let { cfg = cfg.copy(heartbeatIntervalSeconds = it) }
    (raw["notificationSticky"] as? Boolean)?.let { cfg = cfg.copy(notificationSticky = it) }
    (raw["schedulerEnabled"] as? Boolean)?.let { cfg = cfg.copy(schedulerEnabled = it) }
    return cfg
  }

  private fun parseEnv(raw: Map<String, Any?>, base: MotionEnvironment = MotionEnvironment()): MotionEnvironment {
    var env = base
    (raw["authorization"] as? String)?.let { auth ->
      env =
        env.copy(
          authorization =
            when (auth) {
              "always" -> LocationAuthLevel.ALWAYS
              "whenInUse" -> LocationAuthLevel.WHEN_IN_USE
              else -> LocationAuthLevel.DENIED
            }
        )
    }
    (raw["isForeground"] as? Boolean)?.let { env = env.copy(isForeground = it) }
    (raw["motionPermissionGranted"] as? Boolean)?.let { env = env.copy(motionPermissionGranted = it) }
    mLong(raw["nowElapsedMs"])?.let { env = env.copy(nowElapsedMs = it) }
    (raw["bootId"] as? String)?.let { env = env.copy(bootId = it) }
    return env
  }

  private fun parseAnchor(raw: Map<String, Any?>?): MotionAnchor? {
    if (raw == null) return null
    val tMs = mLong(raw["tMs"]) ?: 0L
    return MotionAnchor(
      latitude = mDouble(raw["lat"]) ?: 0.0,
      longitude = mDouble(raw["lon"]) ?: 0.0,
      accuracy = mDouble(raw["acc"]) ?: 0.0,
      timestampMs = 1_700_000_000_000L + tMs,
      elapsedRealtimeMs = tMs,
      isMock = (raw["isMock"] as? Boolean) ?: false,
    )
  }

  private fun parseActivity(raw: Map<String, Any?>): MotionActivity {
    val type = MotionActivityType.fromString((raw["type"] as? String) ?: "unknown")
    val confidence = mInt(raw["confidence"]) ?: 100
    val tMs = mLong(raw["tMs"]) ?: 0L
    return MotionActivity(type = type, confidence = confidence, timestampMs = tMs)
  }

  @Suppress("UNCHECKED_CAST")
  fun run(json: Map<String, Any?>): List<String> {
    val failures = mutableListOf<String>()
    val cases = json["motionTransitionCases"] as? List<Map<String, Any?>>
    if (cases.isNullOrEmpty()) return listOf("no motionTransitionCases")

    for (c in cases) {
      val id = c["id"] as? String ?: "?"
      val platform = if (c["platform"] == "android") ConfigPlatform.ANDROID else ConfigPlatform.IOS
      val currentRawConfig = LinkedHashMap<String, Any?>((c["config"] as? Map<String, Any?>) ?: emptyMap())
      var config = parseConfig(currentRawConfig, platform)
      var env = parseEnv((c["env"] as? Map<String, Any?>) ?: emptyMap())
      var state = MotionState()
      val steps = (c["steps"] as? List<Map<String, Any?>>) ?: emptyList()

      for ((idx, step) in steps.withIndex()) {
        val op = step["op"] as? String ?: "?"
        val label = "$id step ${idx + 1} ($op)"
        mLong(step["nowElapsedMs"])?.let { env = env.copy(nowElapsedMs = it) }
        if (op == "setEnv") {
          env = parseEnv(step, env)
          continue
        }

        val input: MotionInput =
          when (op) {
            "start" -> MotionInput.Start
            "startGeofences" -> MotionInput.StartGeofences
            "stop" -> MotionInput.Stop
            "changePace" -> MotionInput.ChangePace((step["moving"] as? Boolean) ?: false)
            "setConfig" -> {
              val prevSlc = config.useSignificantChangesOnly
              ((step["config"] as? Map<String, Any?>) ?: emptyMap()).forEach { (k, v) -> currentRawConfig[k] = v }
              config = parseConfig(currentRawConfig, platform)
              MotionInput.ConfigChanged(prevSlc)
            }
            "activityUpdate" ->
              MotionInput.ActivityUpdate(parseActivity((step["activity"] as? Map<String, Any?>) ?: emptyMap()))
            "motionTriggerDelayFired" -> {
              val token =
                if (step["useCurrentMotionDelayToken"] == true) (state.motionDelayToken ?: -1L)
                else (mLong(step["token"]) ?: -1L)
              MotionInput.MotionTriggerDelayFired(token)
            }
            "stopDelayFired" -> {
              val token =
                if (step["useCurrentStopToken"] == true) (state.stopTimerToken ?: -1L)
                else (mLong(step["token"]) ?: -1L)
              MotionInput.StopDelayFired(token)
            }
            "stopTimeoutFired" -> {
              val token =
                if (step["useCurrentStopToken"] == true) (state.stopTimerToken ?: -1L)
                else (mLong(step["token"]) ?: -1L)
              MotionInput.StopTimeoutFired(token)
            }
            "elapsedLimitFired" -> {
              val token =
                if (step["useCurrentElapsedToken"] == true) (state.elapsedLimitToken ?: -1L)
                else (mLong(step["token"]) ?: -1L)
              MotionInput.ElapsedLimitFired(token)
            }
            "transitionFixResult" -> {
              val tid = mLong(step["transitionId"]) ?: state.transitionId
              val fix = parseAnchor(step["fix"] as? Map<String, Any?>)
              MotionInput.TransitionFixResult(tid, fix)
            }
            "stationaryRegionArmed" -> {
              val tid = mLong(step["transitionId"]) ?: state.transitionId
              val ok = (step["success"] as? Boolean) ?: true
              val anchor = parseAnchor(step["anchor"] as? Map<String, Any?>)
              MotionInput.StationaryRegionArmed(tid, ok, anchor)
            }
            "stationaryExit" -> {
              val loc = parseAnchor(step["location"] as? Map<String, Any?>)
              val isCurrent = (step["isCurrentRegion"] as? Boolean) ?: true
              MotionInput.StationaryExit(loc, isCurrent)
            }
            "exitVerificationFixResult" -> {
              val tid =
                mLong(step["transitionId"]) ?: (state.pendingExitVerificationTransitionId ?: state.transitionId)
              val fix = parseAnchor(step["fix"] as? Map<String, Any?>)
              MotionInput.ExitVerificationFixResult(tid, fix)
            }
            "streamLocation" -> {
              val loc = parseAnchor(step["location"] as? Map<String, Any?>)
              if (loc == null) {
                failures.add("$label: missing location")
                continue
              }
              MotionInput.StreamLocation(loc)
            }
            "systemDidPauseLocationUpdates" -> MotionInput.SystemDidPauseLocationUpdates
            "foregroundReady" -> MotionInput.ForegroundReady(mLong(step["transitionId"]) ?: state.transitionId)
            "foregroundDenied" -> MotionInput.ForegroundDenied(mLong(step["transitionId"]) ?: state.transitionId)
            "permissionRevoked" -> MotionInput.PermissionRevoked
            else -> {
              failures.add("$label: unknown op")
              continue
            }
          }

        val reduction = MotionReducer.reduce(state, input, config, env)
        state = reduction.state
        val effectKinds = reduction.effects.map { it.kind }

        val expect = step["expect"] as? Map<String, Any?> ?: continue

        (expect["enabled"] as? Boolean)?.let { exp ->
          if (state.enabled != exp) failures.add("$label: expected enabled=$exp, got ${state.enabled}")
        }
        (expect["isMoving"] as? Boolean)?.let { exp ->
          if (state.isMoving != exp) failures.add("$label: expected isMoving=$exp, got ${state.isMoving}")
        }
        (expect["trackingMode"] as? String)?.let { exp ->
          if (state.trackingMode.wireValue != exp) {
            failures.add("$label: expected trackingMode=$exp, got ${state.trackingMode.wireValue}")
          }
        }
        (expect["phase"] as? String)?.let { exp ->
          if (state.phase.wireValue != exp) failures.add("$label: expected phase=$exp, got ${state.phase.wireValue}")
        }
        mLong(expect["transitionId"])?.let { exp ->
          if (state.transitionId != exp) failures.add("$label: expected transitionId=$exp, got ${state.transitionId}")
        }
        if (expect.containsKey("pendingStopTransitionId")) {
          val exp = mLong(expect["pendingStopTransitionId"])
          if (state.pendingStopTransitionId != exp) {
            failures.add("$label: expected pendingStopTransitionId=$exp, got ${state.pendingStopTransitionId}")
          }
        }
        (expect["significantChangesActive"] as? Boolean)?.let { exp ->
          if (state.significantChangesActive != exp) {
            failures.add("$label: expected significantChangesActive=$exp, got ${state.significantChangesActive}")
          }
        }
        (expect["stationaryAnchor"] as? Map<String, Any?>)?.let { exp ->
          val lat = (exp["lat"] as? Number)?.toDouble()
          val lon = (exp["lon"] as? Number)?.toDouble()
          if (state.stationaryAnchor?.latitude != lat || state.stationaryAnchor?.longitude != lon) {
            failures.add("$label: expected stationaryAnchor=($lat, $lon), got ${state.stationaryAnchor}")
          }
        }
        (expect["armRegionRadiusMeters"] as? Number)?.toDouble()?.let { exp ->
          val armed = reduction.effects.filterIsInstance<MotionEffect.ArmStationaryRegion>().map { it.radiusMeters }
          if (armed != listOf(exp)) failures.add("$label: expected one ArmStationaryRegion with radius $exp, got $armed")
        }
        (expect["effectsContains"] as? List<String>)?.forEach { kind ->
          if (!effectKinds.contains(kind)) failures.add("$label: missing effect '$kind' in $effectKinds")
        }
        (expect["effectsAbsent"] as? List<String>)?.forEach { kind ->
          if (effectKinds.contains(kind)) failures.add("$label: unexpected effect '$kind' in $effectKinds")
        }
        (expect["effectsOrder"] as? List<String>)?.let { ordered ->
          var cursor = -1
          for (kind in ordered) {
            val found = effectKinds.indexOf(kind)
            if (found <= cursor) {
              failures.add("$label: expected effect order $ordered, got $effectKinds")
              break
            }
            cursor = found
          }
        }
      }
    }
    return failures
  }
}
