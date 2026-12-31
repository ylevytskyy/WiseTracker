import { CircleLayer, LineLayer, ShapeSource } from '@maplibre/maplibre-react-native';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Pressable, Text, View } from 'react-native';

import { MapBase } from '../MapBase';
import { journeyPoints, listJourneys, type ApiJourney } from '../api';
import type { Nav } from '../navigation';
import {
  SPEEDS,
  formatClock,
  formatDistance,
  formatDuration,
  isEnded,
  newReplay,
  pause,
  play,
  positionAt,
  fitView,
  progress,
  seek,
  setSpeed,
  sortPoints,
  tick,
  type Replay,
  type ReplayPoint,
  type Speed,
} from '../replay';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title, colors, explain } from '../ui';

type Parent = Extract<Session, { role: 'parent' }>;

const FRAME_MS = 100;
const STEP = 0.1;
const MAP_HEIGHT = 300;
const FIT_PADDING = 28;

type Collection = { type: 'FeatureCollection'; features: GeoJSON.Feature[] };

const collection = (geometry: GeoJSON.Geometry | null): Collection => ({
  type: 'FeatureCollection',
  features: geometry ? [{ type: 'Feature', properties: {}, geometry }] : [],
});

const line = (coords: [number, number][]) =>
  collection(coords.length >= 2 ? { type: 'LineString', coordinates: coords } : null);

const when = (ts: number) =>
  new Date(ts).toLocaleString(undefined, {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  });

/** The child's stored journeys; opening one shows its full track and a replay marker with play, speed and seek. */
export function History({
  session,
  nav,
  childId,
  childName,
}: {
  session: Parent;
  nav: Nav;
  childId: string;
  childName: string;
}) {
  const endpoint = useMemo(
    () => ({ url: session.url, token: session.parentToken }),
    [session.url, session.parentToken]
  );
  const [journeys, setJourneys] = useState<ApiJourney[] | null>(null);
  const [selected, setSelected] = useState<ApiJourney | null>(null);
  const [points, setPoints] = useState<ReplayPoint[]>([]);
  const [replay, setReplay] = useState<Replay>(() => newReplay([]));
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const alive = useRef(true);
  const [barWidth, setBarWidth] = useState(0);
  const [mapWidth, setMapWidth] = useState(0);
  const [notice, setNotice] = useState('');

  useEffect(() => {
    alive.current = true;
    listJourneys(endpoint, childId)
      .then((list) => alive.current && setJourneys(list))
      .catch((e) => {
        if (!alive.current) return;
        setJourneys([]);
        setError(explain(e, 'parent token'));
      });
    return () => {
      alive.current = false;
    };
  }, [endpoint, childId]);

  const open = useCallback(
    async (journey: ApiJourney) => {
      setLoading(true);
      setError('');
      setNotice('');
      try {
        const raw = await journeyPoints(endpoint, journey.id);
        if (!alive.current) return;
        if (raw.length === 0) {
          setNotice('No points stored');
          return;
        }
        const sorted = sortPoints(raw);
        setPoints(sorted);
        setReplay(newReplay(sorted));
        setSelected(journey);
      } catch (e) {
        if (alive.current) setError(explain(e, 'parent token'));
      } finally {
        if (alive.current) setLoading(false);
      }
    },
    [endpoint]
  );

  // The replay timer runs only while playing; each frame advances by the real time since the last one.
  const playing = replay.playing;
  useEffect(() => {
    if (!playing) return;
    let last = Date.now();
    const timer = setInterval(() => {
      const now = Date.now();
      const dt = now - last;
      last = now;
      setReplay((r) => tick(r, dt));
    }, FRAME_MS);
    return () => clearInterval(timer);
  }, [playing]);

  // The map's measured width and its fixed height: the view the track must fit in.
  const fit = useMemo(
    () =>
      points.length > 0 && mapWidth > 0
        ? fitView(points, { width: mapWidth, height: MAP_HEIGHT }, FIT_PADDING)
        : null,
    [points, mapWidth]
  );
  const fullTrack = useMemo(() => line(points.map((p) => [p.lng, p.lat])), [points]);
  const position = positionAt(points, replay.t);
  const markerShape = collection(
    position ? { type: 'Point', coordinates: [position.lng, position.lat] } : null
  );
  const playedShape = line(
    position
      ? [
          ...points.slice(0, position.index + 1).map((p): [number, number] => [p.lng, p.lat]),
          [position.lng, position.lat],
        ]
      : []
  );

  if (selected) {
    const span = replay.endTs - replay.startTs;
    const fraction = progress(replay);
    return (
      <Page testID="screen-history-replay">
        <Title>{when(selected.startedAt)}</Title>
        <View
          testID="map-frame"
          style={{ height: MAP_HEIGHT }}
          onLayout={(e) => setMapWidth(Math.round(e.nativeEvent.layout.width))}
        >
          {fit ? (
            <MapBase
              key={selected.id}
              height={MAP_HEIGHT}
              zoom={fit.zoom}
              center={fit.center}
              follow={fit.center}
            >
              <ShapeSource id="full-track" shape={fullTrack}>
                <LineLayer
                  id="full-track-line"
                  style={{
                    lineColor: '#d1495b',
                    lineWidth: 3,
                    lineJoin: 'round',
                    lineCap: 'round',
                  }}
                />
              </ShapeSource>
              <ShapeSource id="played-track" shape={playedShape}>
                <LineLayer
                  id="played-track-line"
                  style={{
                    lineColor: '#22a07a',
                    lineWidth: 5,
                    lineJoin: 'round',
                    lineCap: 'round',
                  }}
                />
              </ShapeSource>
              <ShapeSource id="replay-marker" shape={markerShape}>
                <CircleLayer
                  id="replay-marker-dot"
                  style={{
                    circleRadius: 8,
                    circleColor: '#2a6f97',
                    circleStrokeColor: '#ffffff',
                    circleStrokeWidth: 3,
                  }}
                />
              </ShapeSource>
            </MapBase>
          ) : null}
        </View>
        <Body testID="replay-clock">
          {formatClock(replay.t - replay.startTs)} / {formatClock(span)}
          {isEnded(replay) && span > 0 ? ' (end)' : ''}
        </Body>
        <Body testID="replay-info">
          {formatDuration(selected.endedAt - selected.startedAt)},{' '}
          {formatDistance(selected.distanceM)}, {points.length} points
        </Body>
        <Pressable
          testID="replay-bar"
          accessibilityRole="adjustable"
          accessibilityLabel="Replay position"
          onLayout={(e) => setBarWidth(e.nativeEvent.layout.width)}
          onPress={(e) =>
            barWidth > 0 && setReplay((r) => seek(r, e.nativeEvent.locationX / barWidth))
          }
          style={{ height: 28, justifyContent: 'center' }}
        >
          <View style={{ height: 8, borderRadius: 4, backgroundColor: colors.line }}>
            <View
              style={{
                height: 8,
                borderRadius: 4,
                backgroundColor: colors.accent,
                width: `${Math.round(fraction * 100)}%`,
              }}
            />
          </View>
        </Pressable>
        <View style={{ flexDirection: 'row', gap: 10 }}>
          <View style={{ flex: 1 }}>
            <Button
              testID="step-back"
              kind="secondary"
              label="-10%"
              onPress={() => setReplay((r) => seek(r, progress(r) - STEP))}
            />
          </View>
          <View style={{ flex: 2 }}>
            <Button
              testID="play-pause"
              label={replay.playing ? 'Pause' : isEnded(replay) && span > 0 ? 'Replay' : 'Play'}
              onPress={() => setReplay((r) => (r.playing ? pause(r) : play(r)))}
            />
          </View>
          <View style={{ flex: 1 }}>
            <Button
              testID="step-forward"
              kind="secondary"
              label="+10%"
              onPress={() => setReplay((r) => seek(r, progress(r) + STEP))}
            />
          </View>
        </View>
        <View style={{ flexDirection: 'row', gap: 10 }}>
          {SPEEDS.map((s: Speed) => (
            <View key={s} style={{ flex: 1 }}>
              <Button
                testID={`speed-${s}`}
                kind={replay.speed === s ? 'primary' : 'secondary'}
                label={`x${s}`}
                onPress={() => setReplay((r) => setSpeed(r, s))}
              />
            </View>
          ))}
        </View>
        <Button
          testID="back"
          kind="secondary"
          label="Back"
          onPress={() => {
            setReplay((r) => pause(r));
            setSelected(null);
            setPoints([]);
          }}
        />
      </Page>
    );
  }

  return (
    <Page testID="screen-history">
      <Title>History of {childName}</Title>
      {journeys === null ? <Body testID="loading">Loading journeys...</Body> : null}
      {journeys !== null && journeys.length === 0 && !error ? (
        <Body testID="no-journeys">No journeys stored yet.</Body>
      ) : null}
      {journeys?.map((j) => (
        <Pressable
          key={j.id}
          testID={`journey-${j.id}`}
          accessibilityRole="button"
          disabled={loading}
          onPress={() => open(j)}
          style={{
            borderWidth: 1,
            borderColor: colors.line,
            borderRadius: 10,
            backgroundColor: colors.surface,
            padding: 14,
            gap: 4,
          }}
        >
          <Text style={{ fontSize: 17, fontWeight: '600', color: colors.ink }}>
            {when(j.startedAt)}
          </Text>
          <Text style={{ fontSize: 15, color: colors.muted }}>
            {formatDuration(j.endedAt - j.startedAt)}, {formatDistance(j.distanceM)}, {j.pointCount}{' '}
            points
          </Text>
        </Pressable>
      ))}
      {loading ? <Body>Loading the track...</Body> : null}
      {notice ? <Body testID="no-points">{notice}</Body> : null}
      {error ? <ErrorText>{error}</ErrorText> : null}
      <Button
        testID="back"
        kind="secondary"
        label="Back"
        onPress={() => nav.go({ name: 'childMap', childId, childName })}
      />
    </Page>
  );
}
