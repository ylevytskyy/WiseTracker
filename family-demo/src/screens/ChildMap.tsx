import { CircleLayer, FillLayer, LineLayer, ShapeSource } from '@maplibre/maplibre-react-native';
import { useCallback, useEffect, useMemo, useReducer, useRef, useState } from 'react';
import { View } from 'react-native';

import { MapBase } from '../MapBase';
import {
  ApiError,
  journeyPoints,
  listChildren,
  listJourneys,
  openLiveChannel,
  type ApiPoint,
} from '../api';
import {
  circlePolygon,
  emptyLive,
  followChild,
  journeysToLoad,
  liveStatusLabel,
  liveView,
  reduceLive,
  startOfLocalDay,
  type LiveView,
  type LivePoint,
  type WatchState,
} from '../liveTrack';
import type { Nav } from '../navigation';
import type { Session } from '../setup';
import { Body, Button, ErrorText, Page, Title, explain } from '../ui';
import { PresetPicker } from './PresetPicker';

type Parent = Extract<Session, { role: 'parent' }>;

const FOLLOW_ZOOM = 17;

const toLivePoint = (p: ApiPoint): LivePoint => ({
  uuid: p.uuid,
  ts: p.ts,
  lat: p.lat,
  lng: p.lng,
  accuracy: p.accuracy,
});

type Collection = { type: 'FeatureCollection'; features: GeoJSON.Feature[] };

/** The marker, accuracy circle and track of a view as GeoJSON. */
function shapesOf(view: LiveView): { marker: Collection; circle: Collection; track: Collection } {
  const m = view.marker;
  const feature = (geometry: GeoJSON.Geometry): GeoJSON.Feature => ({
    type: 'Feature',
    properties: {},
    geometry,
  });
  return {
    marker: {
      type: 'FeatureCollection',
      features: m ? [feature({ type: 'Point', coordinates: [m.lng, m.lat] })] : [],
    },
    circle: {
      type: 'FeatureCollection',
      features:
        m && m.accuracy !== null && m.accuracy > 0
          ? [
              feature({
                type: 'Polygon',
                coordinates: [circlePolygon(m.lat, m.lng, m.accuracy)],
              }),
            ]
          : [],
    },
    track: {
      type: 'FeatureCollection',
      features:
        view.todayTrack.length >= 2
          ? [
              feature({
                type: 'LineString',
                coordinates: view.todayTrack.map((p) => [p.lng, p.lat]),
              }),
            ]
          : [],
    },
  };
}

/** The child map: live position with accuracy circle, today's track, age and banner. */
export function ChildMap({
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
  const [live, dispatch] = useReducer(reduceLive, emptyLive);
  const [now, setNow] = useState(() => Date.now());
  const [following, setFollowing] = useState(true);
  const [error, setError] = useState('');
  const [connected, setConnected] = useState(false);
  const [watch, setWatch] = useState<WatchState>('pending');
  const alive = useRef(true);

  const endpoint = useMemo(
    () => ({ url: session.url, token: session.parentToken }),
    [session.url, session.parentToken]
  );

  // Today's points (or the newest journey's, for the marker); safe to run again, points are deduplicated.
  const load = useCallback(async () => {
    const requestedAt = Date.now();
    try {
      const [children, journeys] = await Promise.all([
        listChildren(endpoint),
        listJourneys(endpoint, childId),
      ]);
      const me = children.find((c) => c.id === childId);
      if (!me) {
        if (alive.current) dispatch({ type: 'unpaired' });
        return;
      }
      const lists = await Promise.all(
        journeysToLoad(journeys, Date.now()).map((j) => journeyPoints(endpoint, j.id))
      );
      if (!alive.current) return;
      setError('');
      dispatch({
        type: 'loaded',
        points: lists.flat().map(toLivePoint),
        paused: me.paused,
        preset: me.preset,
        presetChange: me.presetChange,
        requestedAt,
        now: Date.now(),
      });
    } catch (e) {
      if (!alive.current) return;
      if (e instanceof ApiError && e.status === 404) dispatch({ type: 'unpaired' });
      else setError(explain(e, 'parent token'));
    }
  }, [endpoint, childId]);

  useEffect(() => {
    alive.current = true;
    const channel = openLiveChannel(endpoint, {
      onEvent: (event) => dispatch(event),
      onWatching: () => load(),
      onConnection: (up) => alive.current && setConnected(up),
    });
    followChild(channel, childId).then((state) => alive.current && setWatch(state));
    // The first setState happens after the awaited requests, not synchronously.
    // eslint-disable-next-line react-hooks/set-state-in-effect
    load();
    return () => {
      alive.current = false;
      channel.close();
    };
  }, [endpoint, childId, load]);

  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, []);

  const view = liveView(live, now);
  const marker = view.marker;
  // The shapes depend on the points and the day only, not on the ticking clock.
  const day = startOfLocalDay(now);
  const shapes = useMemo(() => shapesOf(liveView(live, day)), [live, day]);

  // The same array until a new point arrives (the marker is the newest point): the camera is
  // commanded again only when the child moves, not on every clock tick.
  const newest = live.points[live.points.length - 1];
  const follow = useMemo<[number, number] | null>(
    () => (following && newest ? [newest.lng, newest.lat] : null),
    [following, newest]
  );

  return (
    <Page testID="screen-child-map">
      <Title>{childName}</Title>
      {view.banner ? (
        <View testID="banner" style={{ backgroundColor: '#fff3cd', borderRadius: 8, padding: 10 }}>
          <Body testID="banner-text">{view.banner}</Body>
        </View>
      ) : null}
      <MapBase
        height={420}
        zoom={FOLLOW_ZOOM}
        follow={follow}
        onUserPan={() => setFollowing(false)}
      >
        <ShapeSource id="accuracy" shape={shapes.circle}>
          <FillLayer id="accuracy-fill" style={{ fillColor: '#2a6f97', fillOpacity: 0.18 }} />
          <LineLayer
            id="accuracy-line"
            style={{ lineColor: '#2a6f97', lineOpacity: 0.6, lineWidth: 1 }}
          />
        </ShapeSource>
        <ShapeSource id="track" shape={shapes.track}>
          <LineLayer
            id="track-line"
            style={{ lineColor: '#d1495b', lineWidth: 3, lineJoin: 'round', lineCap: 'round' }}
          />
        </ShapeSource>
        <ShapeSource id="marker" shape={shapes.marker}>
          <CircleLayer
            id="marker-dot"
            style={{
              circleRadius: 5,
              circleColor: '#2a6f97',
              circleStrokeColor: '#ffffff',
              circleStrokeWidth: 2,
            }}
          />
        </ShapeSource>
      </MapBase>
      <Body testID="age-label">
        {marker ? `Last position ${view.ageLabel}` : view.ageLabel}
        {marker && marker.accuracy !== null && marker.accuracy > 0
          ? `, accuracy about ${Math.round(marker.accuracy)} m`
          : ''}
      </Body>
      <Body testID="live-status">{liveStatusLabel(connected, watch)}</Body>
      {error ? <ErrorText>{error}</ErrorText> : null}
      {!following && marker ? (
        <Button
          testID="follow"
          kind="secondary"
          label="Follow the child"
          onPress={() => setFollowing(true)}
        />
      ) : null}
      <PresetPicker
        endpoint={endpoint}
        childId={childId}
        childName={childName}
        preset={live.preset}
        change={live.presetChange}
        now={now}
        deliveredSeenAt={live.deliveredSeenAt}
        onQueued={(presetChange) => dispatch({ type: 'preset', presetChange })}
      />
      <Button
        testID="open-history"
        label="Journey history"
        onPress={() => nav.go({ name: 'history', childId, childName })}
      />
      <Button
        testID="back"
        kind="secondary"
        label="Back"
        onPress={() => nav.go({ name: 'parentHome' })}
      />
    </Page>
  );
}
