/* WiseTracker live map. No inline script (CSP); all dynamic text via textContent. */
(function () {
  'use strict';
  var L = window.L;
  var lib = window.WTLib;
  var TOKEN_KEY = 'wisetracker.token';
  var ACCURACY_KEY = 'wisetracker.maxAccuracy';
  var $ = function (id) {
    return document.getElementById(id);
  };

  var state = {
    token: null,
    devices: [],
    deviceId: null,
    journeys: [],
    mode: 'live', // 'live' | 'journey'
    selectedJourneyId: null,
    trail: { journeyId: null, points: [] },
    lastPointTs: null,
    socket: null,
    replay: {
      all: [],
      points: [],
      t: 0,
      startTs: 0,
      endTs: 0,
      speed: 1,
      playing: false,
      raf: 0,
      last: 0,
    },
    hasConnected: false,
    maxAccuracy: lib.DEFAULT_MAX_ACCURACY, // metres, null = Off
    journeyPoints: [],
  };
  var MAX_TRAIL = 5000;
  var listGuard = lib.createGuard(); // journey list responses (newest wins)
  var trailGuard = lib.createGuard(); // live trail (re)loads
  var viewGuard = lib.createGuard(); // openJourney / leaveJourney / device switch

  // ---------- map ----------
  var map = L.map('map', { zoomControl: false }).setView([50.45, 30.52], 12);
  L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
    maxZoom: 19,
    attribution:
      '&copy; <a href="https://www.openstreetmap.org/copyright">OpenStreetMap</a> contributors',
    referrerPolicy: 'origin',
  }).addTo(map);
  var liveLine = L.polyline([], { color: '#3b9cff', weight: 5, opacity: 0.9 }).addTo(map);
  var liveMarker = null;
  var accuracyCircle = null;
  var journeyLine = L.polyline([], { color: '#3b9cff', weight: 5, opacity: 0.35 }).addTo(map);
  var replayTrail = L.polyline([], { color: '#22d3a5', weight: 5, opacity: 0.95 }).addTo(map);
  var replayMarker = null;
  var replayCircle = null;
  var endMarkers = [];

  function divIcon(cls, size) {
    return L.divIcon({
      className: '',
      html: '<div class="' + cls + '"></div>',
      iconSize: [size, size],
      iconAnchor: [size / 2, size / 2],
    });
  }

  L.control.zoom({ position: 'topright' }).addTo(map);

  // ---------- ui helpers ----------
  function setText(id, text) {
    $(id).textContent = text;
  }
  function setStatus(s, text) {
    $('status-dot').setAttribute('data-state', s);
    setText('status-text', text);
  }
  function showBanner(msg) {
    var b = $('banner');
    if (!msg) {
      b.hidden = true;
      return;
    }
    b.textContent = msg;
    b.hidden = false;
  }
  function pad2(n) {
    return n < 10 ? '0' + n : '' + n;
  }
  function fmtDate(ts) {
    var d = new Date(ts);
    return (
      d.toLocaleDateString(undefined, { month: 'short', day: 'numeric' }) +
      ' ' +
      pad2(d.getHours()) +
      ':' +
      pad2(d.getMinutes())
    );
  }
  function fmtClock(ms) {
    var s = Math.floor(ms / 1000);
    return Math.floor(s / 60) + ':' + pad2(s % 60);
  }

  // ---------- accuracy ----------
  function accuracyCircleOptions(color, radius) {
    return {
      radius: radius,
      weight: 1,
      color: color,
      opacity: 0.5,
      fillColor: color,
      fillOpacity: 0.1,
      interactive: false,
    };
  }
  // Create, move or remove a circle layer for a point; returns the (possibly new) layer.
  function syncCircle(circle, ll, accuracy, color) {
    var radius = lib.accuracyRadius(accuracy);
    if (radius === null) {
      if (circle) map.removeLayer(circle);
      return null;
    }
    if (!circle) return L.circle(ll, accuracyCircleOptions(color, radius)).addTo(map);
    circle.setLatLng(ll);
    circle.setRadius(radius);
    return circle;
  }
  function showShownNote(shown, total) {
    var n = $('shown-note');
    n.hidden = total === 0;
    n.textContent = shown + ' of ' + total + ' points shown';
  }
  try {
    state.maxAccuracy = lib.parseMaxAccuracy(localStorage.getItem(ACCURACY_KEY));
  } catch (e) {
    /* storage blocked: keep default */
  }
  $('max-accuracy').value = lib.serializeMaxAccuracy(state.maxAccuracy);
  $('max-accuracy').addEventListener('change', function (ev) {
    state.maxAccuracy = lib.parseMaxAccuracy(ev.target.value);
    try {
      localStorage.setItem(ACCURACY_KEY, lib.serializeMaxAccuracy(state.maxAccuracy));
    } catch (e) {
      /* storage blocked */
    }
    if (state.mode === 'live') drawLive(false, false);
    else if (state.journeyPoints.length) drawJourney(state.journeyPoints, false);
  });

  // ---------- token ----------
  function loadToken() {
    var fromHash = lib.parseTokenFromHash(location.hash);
    if (fromHash) {
      try {
        localStorage.setItem(TOKEN_KEY, fromHash);
      } catch (e) {
        /* storage blocked */
      }
      history.replaceState(null, '', location.pathname + location.search);
      return fromHash;
    }
    try {
      return localStorage.getItem(TOKEN_KEY);
    } catch (e) {
      return null;
    }
  }
  function promptToken(message) {
    $('token-overlay').hidden = false;
    var err = $('token-error');
    err.hidden = !message;
    err.textContent = message || '';
    $('token-input').value = '';
    $('token-input').focus();
  }
  $('token-form').addEventListener('submit', function (ev) {
    ev.preventDefault();
    var v = $('token-input').value.trim();
    if (!v) return;
    try {
      localStorage.setItem(TOKEN_KEY, v);
    } catch (e) {
      /* storage blocked */
    }
    $('token-overlay').hidden = true;
    start(v);
  });
  function authFailed() {
    try {
      localStorage.removeItem(TOKEN_KEY);
    } catch (e) {
      /* ignore */
    }
    if (state.socket) {
      state.socket.disconnect();
      state.socket = null;
    }
    setStatus('error', 'Unauthorized');
    promptToken('That token was not accepted.');
  }

  // ---------- api ----------
  function api(path) {
    return fetch(path, { headers: { Authorization: 'Bearer ' + state.token } }).then(
      function (res) {
        if (res.status === 401) {
          authFailed();
          throw new Error('unauthorized');
        }
        if (!res.ok) throw new Error('Request failed (' + res.status + ')');
        return res.json();
      }
    );
  }
  function fail(err) {
    if (err && err.message === 'unauthorized') return;
    showBanner('Could not load data: ' + (err && err.message ? err.message : 'network error'));
  }

  // ---------- devices ----------
  function renderDevices() {
    var sel = $('device-select');
    sel.textContent = '';
    state.devices.forEach(function (d) {
      var o = document.createElement('option');
      o.value = d.id;
      o.textContent = d.id + ' (' + d.pointCount + ' pts)';
      sel.appendChild(o);
    });
    sel.disabled = state.devices.length === 0;
    if (state.deviceId) sel.value = state.deviceId;
  }
  function applyDevices(list) {
    state.devices = list;
    renderDevices();
    if (!state.deviceId && list.length) selectDevice(list[0].id);
    if (!list.length) showEmpty('No devices yet. Send a location from the app to see it here.');
  }
  function showEmpty(msg) {
    var e = $('empty');
    e.hidden = !msg;
    e.textContent = msg || '';
  }
  $('device-select').addEventListener('change', function (ev) {
    selectDevice(ev.target.value);
  });

  function selectDevice(id) {
    state.deviceId = id;
    $('device-select').value = id;
    viewGuard.invalidate();
    trailGuard.invalidate();
    resetJourneyView();
    state.trail = { journeyId: null, points: [] };
    state.lastPointTs = null;
    clearLive();
    resetReadouts();
    if (state.socket) state.socket.emit('subscribe', { deviceId: id });
    loadJourneys(true);
  }

  function resetReadouts() {
    setText('r-speed', '\u2014');
    setText('r-accuracy', '\u2014');
    setText('r-heading', '\u2014');
    setText('r-age', '\u2014');
  }

  // ---------- journeys ----------
  // Loads the journey list. A plain refresh never cancels an openLatest load: the list and the
  // live trail use separate guards.
  function loadJourneys(openLatest) {
    var id = state.deviceId;
    if (!id) return Promise.resolve();
    var listTok = listGuard.begin(id);
    var trailTok = openLatest ? trailGuard.begin(id) : null;
    return api('/api/devices/' + encodeURIComponent(id) + '/journeys')
      .then(function (list) {
        if (listGuard.isCurrent(listTok, id)) {
          showBanner('');
          state.journeys = list;
          renderJourneys();
          var total = list.reduce(function (n, j) {
            return n + j.pointCount;
          }, 0);
          state.devices = lib.withPointCount(state.devices, id, total);
          renderDevices();
        }
        if (openLatest && trailGuard.isCurrent(trailTok, id)) {
          if (list.length) {
            showEmpty('');
            return loadTrail(id, list[0].id, trailTok, true);
          }
          showEmpty('No journeys for this device yet.');
        }
      })
      .catch(fail);
  }

  function loadTrail(deviceId, journeyId, tok, fit) {
    return api('/api/journeys/' + encodeURIComponent(journeyId) + '/points').then(function (pts) {
      if (!trailGuard.isCurrent(tok, deviceId)) return;
      state.trail = lib.mergeTrail(state.trail, journeyId, pts, MAX_TRAIL);
      drawLive(fit, false);
    });
  }

  // After a socket reconnect: refresh the list, then refill the live trail from the server.
  function resync() {
    var id = state.deviceId;
    if (!id) return;
    var tok = trailGuard.begin(id);
    loadJourneys(false).then(function () {
      var latest = state.journeys[0];
      if (!latest || !trailGuard.isCurrent(tok, id)) return;
      return loadTrail(id, latest.id, tok, false).catch(fail);
    });
  }

  function renderJourneys() {
    var ul = $('journey-list');
    ul.textContent = '';
    setText('journey-count', state.journeys.length ? state.journeys.length + ' total' : '');
    state.journeys.forEach(function (j) {
      var li = document.createElement('li');
      var b = document.createElement('button');
      b.type = 'button';
      var t = document.createElement('div');
      t.className = 'j-title';
      t.textContent = fmtDate(j.startedAt);
      var m = document.createElement('div');
      m.className = 'j-meta';
      m.textContent = [
        lib.formatDuration(j.endedAt - j.startedAt),
        lib.formatDistance(j.distanceM),
        j.pointCount + ' pts',
      ].join(' \u00b7 ');
      b.appendChild(t);
      b.appendChild(m);
      if (state.mode === 'journey' && state.selectedJourneyId === j.id)
        b.setAttribute('aria-current', 'true');
      b.addEventListener('click', function () {
        openJourney(j);
      });
      li.appendChild(b);
      ul.appendChild(li);
    });
  }

  function openJourney(j) {
    stopReplay();
    var deviceId = state.deviceId;
    var tok = viewGuard.begin(deviceId);
    api('/api/journeys/' + encodeURIComponent(j.id) + '/points')
      .then(function (pts) {
        if (!viewGuard.isCurrent(tok, deviceId)) return;
        showBanner('');
        state.mode = 'journey';
        state.selectedJourneyId = j.id;
        renderJourneys();
        setText('mode-title', 'Journey');
        $('live-btn').hidden = false;
        $('follow-wrap').hidden = true;
        $('replay-card').hidden = false;
        hideLive();
        if (!pts.length) {
          showBanner('This journey has no points.');
          return;
        }
        drawJourney(pts, true);
      })
      .catch(fail);
  }

  function clearEndMarkers() {
    endMarkers.forEach(function (m) {
      map.removeLayer(m);
    });
    endMarkers = [];
  }

  // pts: every stored point of the journey. The filter only changes what is drawn and replayed;
  // the replay clock keeps the full journey span. fit: first draw (zoom, reset replay position).
  function drawJourney(pts, fit) {
    state.journeyPoints = pts;
    var shown = lib.filterByAccuracy(pts, state.maxAccuracy);
    showShownNote(shown.length, pts.length);
    var latlngs = shown.map(function (p) {
      return [p.lat, p.lng];
    });
    journeyLine.setLatLngs(latlngs);
    clearEndMarkers();
    if (latlngs.length) {
      endMarkers.push(
        L.marker(latlngs[0], { icon: divIcon('mk-start', 12), interactive: false }).addTo(map)
      );
      endMarkers.push(
        L.marker(latlngs[latlngs.length - 1], {
          icon: divIcon('mk-end', 12),
          interactive: false,
        }).addTo(map)
      );
    }
    var r = state.replay;
    r.all = pts;
    r.points = shown;
    r.startTs = pts[0].ts;
    r.endTs = pts[pts.length - 1].ts;
    if (fit) {
      clearReplayMarker();
      r.t = r.startTs;
      var bounds = latlngs.length
        ? latlngs
        : pts.map(function (p) {
            return [p.lat, p.lng];
          });
      map.fitBounds(L.latLngBounds(bounds), {
        padding: [60, 60],
        paddingBottomRight:
          window.innerWidth <= 760 ? [60, Math.round(window.innerHeight * 0.46)] : [60, 60],
        paddingTopLeft: window.innerWidth <= 760 ? [60, 60] : [420, 60],
      });
    }
    updateReplayUi();
  }

  function resetJourneyView() {
    stopReplay();
    state.mode = 'live';
    state.selectedJourneyId = null;
    setText('mode-title', 'Live');
    $('live-btn').hidden = true;
    $('follow-wrap').hidden = false;
    $('replay-card').hidden = true;
    journeyLine.setLatLngs([]);
    replayTrail.setLatLngs([]);
    clearEndMarkers();
    clearReplayMarker();
    state.journeyPoints = [];
    state.replay.all = [];
    state.replay.points = [];
    showShownNote(0, 0);
    renderJourneys();
  }
  function clearReplayMarker() {
    if (replayMarker) {
      map.removeLayer(replayMarker);
      replayMarker = null;
    }
    if (replayCircle) {
      map.removeLayer(replayCircle);
      replayCircle = null;
    }
  }
  function leaveJourney() {
    viewGuard.invalidate();
    resetJourneyView();
    if (!state.trail.points.length) resetReadouts();
    drawLive(true, false);
  }
  $('live-btn').addEventListener('click', leaveJourney);

  // ---------- live ----------
  function hideLive() {
    liveLine.setLatLngs([]);
    if (liveMarker) {
      map.removeLayer(liveMarker);
      liveMarker = null;
    }
    if (accuracyCircle) {
      map.removeLayer(accuracyCircle);
      accuracyCircle = null;
    }
  }
  function clearLive() {
    hideLive();
  }

  function updateReadouts(p) {
    setText('r-speed', lib.formatSpeed(p.speed));
    setText('r-accuracy', lib.formatAccuracy(p.accuracy));
    setText('r-heading', lib.formatHeading(p.heading));
    state.lastPointTs = p.ts;
    tickAge();
  }
  function tickAge() {
    if (state.mode !== 'live') return;
    setText(
      'r-age',
      state.lastPointTs == null ? '\u2014' : lib.formatAge(Date.now() - state.lastPointTs)
    );
  }
  setInterval(tickAge, 1000);

  // incremental: only the newest point was appended, so extend the polyline instead of rebuilding.
  function drawLive(fit, incremental) {
    if (state.mode !== 'live') return;
    var pts = state.trail.points;
    var shown = lib.filterByAccuracy(pts, state.maxAccuracy);
    var latlngs = null;
    function all() {
      if (!latlngs)
        latlngs = shown.map(function (p) {
          return [p.lat, p.lng];
        });
      return latlngs;
    }
    if (incremental && pts.length) {
      var newest = pts[pts.length - 1];
      if (lib.filterByAccuracy([newest], state.maxAccuracy).length)
        liveLine.addLatLng([newest.lat, newest.lng]);
    } else liveLine.setLatLngs(all());
    if (!pts.length) {
      showShownNote(0, 0);
      return;
    }
    showShownNote(shown.length, pts.length);
    var last = pts[pts.length - 1];
    var ll = [last.lat, last.lng];
    if (!liveMarker)
      liveMarker = L.marker(ll, {
        icon: divIcon('mk', 20),
        interactive: false,
        zIndexOffset: 1000,
      }).addTo(map);
    else liveMarker.setLatLng(ll);
    accuracyCircle = syncCircle(accuracyCircle, ll, last.accuracy, '#3b9cff');
    updateReadouts(last);
    if (fit) {
      if (all().length > 1)
        map.fitBounds(L.latLngBounds(all()), {
          maxZoom: 17,
          paddingTopLeft: window.innerWidth <= 760 ? [40, 40] : [420, 40],
          paddingBottomRight:
            window.innerWidth <= 760 ? [40, Math.round(window.innerHeight * 0.46)] : [40, 40],
        });
      else map.setView(ll, 16);
    }
  }

  var refreshTimer = 0;
  function scheduleJourneyRefresh() {
    if (refreshTimer) return;
    refreshTimer = setTimeout(function () {
      refreshTimer = 0;
      loadJourneys(false);
    }, 2000);
  }

  function onLocation(msg) {
    if (!msg || msg.deviceId !== state.deviceId || !msg.point) return;
    var res = lib.appendLivePoint(state.trail, msg.journeyId, msg.point, MAX_TRAIL);
    state.trail = res.trail;
    var dev = state.devices.filter(function (d) {
      return d.id === msg.deviceId;
    })[0];
    if (dev) {
      state.devices = lib.withPointCount(state.devices, dev.id, dev.pointCount + 1);
      renderDevices();
    }
    if (state.mode === 'live') {
      drawLive(false, !res.reset && !res.trimmed);
      if ($('follow').checked) map.panTo([msg.point.lat, msg.point.lng], { animate: true });
    }
    scheduleJourneyRefresh();
  }

  // ---------- socket ----------
  function connectSocket() {
    if (state.socket) state.socket.disconnect();
    var s = window.io({ auth: { token: state.token }, reconnectionDelayMax: 5000 });
    state.socket = s;
    s.on('connect', function () {
      setStatus('connected', 'Live');
      if (state.deviceId) s.emit('subscribe', { deviceId: state.deviceId });
      if (state.deviceId && state.hasConnected) resync();
      state.hasConnected = true;
    });
    s.on('disconnect', function () {
      setStatus('connecting', 'Reconnecting');
    });
    s.io.on('reconnect_attempt', function () {
      setStatus('connecting', 'Reconnecting');
    });
    s.on('connect_error', function (err) {
      if (err && err.message === 'unauthorized') {
        authFailed();
        return;
      }
      setStatus('error', 'Connection error');
    });
    s.on('devices', function (list) {
      if (Array.isArray(list)) applyDevices(list);
    });
    s.on('location', onLocation);
    s.on('journey', function (msg) {
      if (msg && msg.deviceId === state.deviceId) loadJourneys(false);
    });
  }

  // ---------- replay ----------
  function updateReplayUi() {
    var r = state.replay;
    var span = r.endTs - r.startTs;
    $('scrub').value = span > 0 ? String(Math.round(((r.t - r.startTs) / span) * 1000)) : '0';
    setText('replay-clock', fmtClock(r.t - r.startTs) + ' / ' + fmtClock(span));
    var btn = $('play-btn');
    btn.textContent = r.playing ? 'Pause' : 'Play';
    btn.setAttribute('aria-label', r.playing ? 'Pause' : 'Play');
    var pos = lib.positionAt(r.points, r.t);
    if (!pos) {
      replayTrail.setLatLngs([]);
      clearReplayMarker();
      return;
    }
    var at = [pos.lat, pos.lng];
    if (replayMarker) replayMarker.setLatLng(at);
    else
      replayMarker = L.marker(at, {
        icon: divIcon('mk replay', 20),
        interactive: false,
        zIndexOffset: 1000,
      }).addTo(map);
    var trail = r.points.slice(0, pos.index + 1).map(function (p) {
      return [p.lat, p.lng];
    });
    trail.push([pos.lat, pos.lng]);
    replayTrail.setLatLngs(trail);
    var cur = r.points[pos.index];
    replayCircle = syncCircle(replayCircle, at, cur && cur.accuracy, '#22d3a5');
    if (cur) {
      setText('r-speed', lib.formatSpeed(cur.speed));
      setText('r-accuracy', lib.formatAccuracy(cur.accuracy));
      setText('r-heading', lib.formatHeading(cur.heading));
      setText('r-age', new Date(cur.ts).toLocaleTimeString());
    }
  }
  function frame(now) {
    var r = state.replay;
    if (!r.playing) return;
    var res = lib.advanceReplay(r.t, now - r.last, r.speed, r.endTs, r.startTs);
    r.last = now;
    r.t = res.t;
    if (res.done) r.playing = false;
    updateReplayUi();
    if (r.playing) r.raf = requestAnimationFrame(frame);
  }
  function stopReplay() {
    var r = state.replay;
    r.playing = false;
    if (r.raf) cancelAnimationFrame(r.raf);
    r.raf = 0;
  }
  $('play-btn').addEventListener('click', function () {
    var r = state.replay;
    if (!r.all || !r.all.length) return;
    if (r.playing) {
      stopReplay();
      updateReplayUi();
      return;
    }
    if (r.t >= r.endTs) r.t = r.startTs;
    r.playing = true;
    r.last = performance.now();
    r.raf = requestAnimationFrame(frame);
    updateReplayUi();
  });
  Array.prototype.forEach.call(document.querySelectorAll('.speed'), function (b) {
    b.addEventListener('click', function () {
      state.replay.speed = Number(b.getAttribute('data-speed'));
      Array.prototype.forEach.call(document.querySelectorAll('.speed'), function (o) {
        o.setAttribute('aria-pressed', String(o === b));
      });
    });
  });
  $('scrub').addEventListener('input', function (ev) {
    var r = state.replay;
    r.t = r.startTs + (Number(ev.target.value) / 1000) * (r.endTs - r.startTs);
    updateReplayUi();
  });

  // ---------- start ----------
  function start(token) {
    state.token = token;
    setStatus('connecting', 'Connecting');
    connectSocket();
    api('/api/devices')
      .then(function (list) {
        showBanner('');
        applyDevices(list);
      })
      .catch(fail);
  }

  var token = loadToken();
  if (token) start(token);
  else {
    setStatus('error', 'Token needed');
    promptToken('');
  }
})();
