/* Pure helpers shared by the browser (window.WTLib) and Jest (module.exports). */
(function (root, factory) {
  var api = factory();
  if (typeof module === 'object' && module.exports) module.exports = api;
  else root.WTLib = api;
})(typeof self !== 'undefined' ? self : this, function () {
  'use strict';
  var DASH = '\u2014';
  var EARTH_R = 6371000;

  function isNum(v) {
    return typeof v === 'number' && isFinite(v);
  }

  function parseTokenFromHash(hash) {
    var h = String(hash || '').replace(/^#/, '');
    var parts = h.split('&');
    for (var i = 0; i < parts.length; i++) {
      var kv = parts[i].split('=');
      if (kv[0] === 'token') {
        var v = '';
        try {
          v = decodeURIComponent(kv.slice(1).join('='));
        } catch (e) {
          return null;
        }
        return v ? v : null;
      }
    }
    return null;
  }

  function formatSpeed(mps) {
    if (!isNum(mps) || mps < 0) return DASH;
    return (mps * 3.6).toFixed(1) + ' km/h';
  }

  function formatAccuracy(m) {
    if (!isNum(m) || m < 0) return DASH;
    return Math.round(m) + ' m';
  }

  function formatHeading(deg) {
    if (!isNum(deg) || deg < 0) return DASH;
    var names = ['N', 'NE', 'E', 'SE', 'S', 'SW', 'W', 'NW'];
    var name = names[Math.round(deg / 45) % 8];
    return name + ' ' + Math.round(deg) + '\u00b0';
  }

  function formatDuration(ms) {
    var s = Math.max(0, Math.round(ms / 1000));
    if (s < 60) return s + ' s';
    var m = Math.floor(s / 60);
    if (m < 60) return m + ' min ' + (s % 60) + ' s';
    return Math.floor(m / 60) + ' h ' + (m % 60) + ' min';
  }

  function formatDistance(m) {
    return (Math.max(0, m) / 1000).toFixed(2) + ' km';
  }

  function formatAge(ms) {
    if (!isNum(ms)) return DASH;
    var s = Math.max(0, Math.round(ms / 1000));
    if (s < 60) return s + ' s ago';
    var m = Math.floor(s / 60);
    if (m < 60) return m + ' min ago';
    return Math.floor(m / 60) + ' h ago';
  }

  function haversine(a, b) {
    var rad = Math.PI / 180;
    var dLat = (b.lat - a.lat) * rad;
    var dLng = (b.lng - a.lng) * rad;
    var h =
      Math.sin(dLat / 2) * Math.sin(dLat / 2) +
      Math.cos(a.lat * rad) * Math.cos(b.lat * rad) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
    return 2 * EARTH_R * Math.asin(Math.min(1, Math.sqrt(h)));
  }

  function journeyStats(points) {
    if (!points.length) return { count: 0, durationMs: 0, distanceM: 0 };
    var d = 0;
    for (var i = 1; i < points.length; i++) d += haversine(points[i - 1], points[i]);
    return {
      count: points.length,
      durationMs: points[points.length - 1].ts - points[0].ts,
      distanceM: d,
    };
  }

  function positionAt(points, t) {
    var n = points.length;
    if (!n) return null;
    if (t <= points[0].ts) return { lat: points[0].lat, lng: points[0].lng, index: 0 };
    if (t >= points[n - 1].ts)
      return { lat: points[n - 1].lat, lng: points[n - 1].lng, index: n - 1 };
    var lo = 0;
    var hi = n - 1;
    while (hi - lo > 1) {
      var mid = (lo + hi) >> 1;
      if (points[mid].ts <= t) lo = mid;
      else hi = mid;
    }
    var a = points[lo];
    var b = points[hi];
    var span = b.ts - a.ts;
    var f = span > 0 ? (t - a.ts) / span : 0;
    return { lat: a.lat + (b.lat - a.lat) * f, lng: a.lng + (b.lng - a.lng) * f, index: lo };
  }

  var MAX_FRAME_MS = 250;

  /** Advance replay time; wall delta is clamped to [0, 250 ms], result to [startTs, endTs]. */
  function advanceReplay(t, wallMs, speed, endTs, startTs) {
    var lo = isNum(startTs) ? startTs : -Infinity;
    var dt = Math.min(MAX_FRAME_MS, Math.max(0, isNum(wallMs) ? wallMs : 0));
    var next = Math.max(lo, t + dt * speed);
    if (next >= endTs) return { t: endTs, done: true };
    return { t: next, done: false };
  }

  /**
   * Add a live point to the trail { journeyId, points }. The trail restarts only when the
   * point's journey differs from the trail's own journey. Mutates trail.points in place when
   * it can; returns { trail, reset, trimmed } so callers know whether a full redraw is needed.
   */
  function appendLivePoint(trail, journeyId, point, cap) {
    var reset = false;
    var points = trail.points;
    var id = trail.journeyId;
    if (id !== null && journeyId != null && id !== journeyId) {
      points = [];
      reset = true;
    }
    if (journeyId != null) id = journeyId;
    points.push(point);
    var trimmed = false;
    if (points.length > cap) {
      points.splice(0, points.length - cap);
      trimmed = true;
    }
    return { trail: { journeyId: id, points: points }, reset: reset, trimmed: trimmed };
  }

  /** Combine freshly fetched points of a journey with live points that arrived meanwhile. */
  function mergeTrail(current, journeyId, fetched, cap) {
    var points = fetched.slice();
    if (current.journeyId === null || current.journeyId === journeyId) {
      var lastTs = points.length ? points[points.length - 1].ts : -Infinity;
      for (var i = 0; i < current.points.length; i++) {
        if (current.points[i].ts > lastTs) points.push(current.points[i]);
      }
    }
    if (points.length > cap) points = points.slice(points.length - cap);
    return { journeyId: journeyId, points: points };
  }

  /** Request guard: a request is current only if nothing newer began and the device is unchanged. */
  function createGuard() {
    var seq = 0;
    return {
      begin: function (deviceId) {
        seq += 1;
        return { seq: seq, deviceId: deviceId };
      },
      isCurrent: function (token, deviceId) {
        return token.seq === seq && token.deviceId === deviceId;
      },
      invalidate: function () {
        seq += 1;
      },
    };
  }

  var ACCURACY_CHOICES = [null, 20, 50, 100];
  var DEFAULT_MAX_ACCURACY = 50;

  /** Stored value ('off', '20', ...) to a limit in metres, or null for Off; unknown values give the default. */
  function parseMaxAccuracy(raw) {
    if (raw === 'off') return null;
    for (var i = 0; i < ACCURACY_CHOICES.length; i++) {
      if (ACCURACY_CHOICES[i] !== null && String(ACCURACY_CHOICES[i]) === raw)
        return ACCURACY_CHOICES[i];
    }
    return DEFAULT_MAX_ACCURACY;
  }

  function serializeMaxAccuracy(max) {
    return max === null ? 'off' : String(max);
  }

  /** Drop points whose accuracy is worse than max metres; null max keeps all, missing accuracy is kept. */
  function filterByAccuracy(points, max) {
    if (max === null) return points.slice();
    return points.filter(function (p) {
      // No accuracy: kept. Negative: the platforms' "invalid fix" value, hidden like a bad fix.
      return !isNum(p.accuracy) || (p.accuracy >= 0 && p.accuracy <= max);
    });
  }

  /** Circle radius in metres for a point's accuracy, or null when there is nothing to draw. */
  function accuracyRadius(accuracy) {
    return isNum(accuracy) && accuracy > 0 ? accuracy : null;
  }

  function withPointCount(devices, id, count) {
    return devices.map(function (d) {
      if (d.id !== id) return d;
      var copy = {};
      for (var k in d) copy[k] = d[k];
      copy.pointCount = count;
      return copy;
    });
  }

  return {
    parseTokenFromHash: parseTokenFromHash,
    formatSpeed: formatSpeed,
    formatAccuracy: formatAccuracy,
    formatHeading: formatHeading,
    formatDuration: formatDuration,
    formatDistance: formatDistance,
    formatAge: formatAge,
    haversine: haversine,
    journeyStats: journeyStats,
    positionAt: positionAt,
    advanceReplay: advanceReplay,
    appendLivePoint: appendLivePoint,
    mergeTrail: mergeTrail,
    createGuard: createGuard,
    withPointCount: withPointCount,
    ACCURACY_CHOICES: ACCURACY_CHOICES,
    DEFAULT_MAX_ACCURACY: DEFAULT_MAX_ACCURACY,
    parseMaxAccuracy: parseMaxAccuracy,
    serializeMaxAccuracy: serializeMaxAccuracy,
    filterByAccuracy: filterByAccuracy,
    accuracyRadius: accuracyRadius,
  };
});
