import { Camera, MapView } from '@maplibre/maplibre-react-native';
import type { ReactNode } from 'react';
import { StyleSheet, View } from 'react-native';

export const MAP_STYLE = 'https://tiles.openfreemap.org/styles/liberty';

/**
 * A MapLibre map with the keyless OpenFreeMap style. Later screens pass sources and layers as children.
 * `follow` moves the camera to that [lng, lat] whenever it changes; `onUserPan` fires when the user
 * moves or zooms the map by hand (not for the camera's own moves).
 */
export function MapBase({
  center = [13.405, 52.52],
  zoom = 10,
  height = 360,
  follow,
  onUserPan,
  children,
}: {
  center?: [number, number];
  zoom?: number;
  height?: number;
  follow?: [number, number] | null;
  onUserPan?: () => void;
  children?: ReactNode;
}) {
  return (
    <View testID="map" style={[styles.map, { height }]}>
      <MapView
        style={styles.fill}
        mapStyle={MAP_STYLE}
        onRegionWillChange={(feature) => {
          if (feature.properties.isUserInteraction) onUserPan?.();
        }}
      >
        <Camera
          defaultSettings={{ centerCoordinate: center, zoomLevel: zoom }}
          centerCoordinate={follow ?? undefined}
          zoomLevel={follow ? zoom : undefined}
          animationMode="easeTo"
          animationDuration={600}
        />
        {children}
      </MapView>
    </View>
  );
}

const styles = StyleSheet.create({
  map: { borderRadius: 12, overflow: 'hidden', backgroundColor: '#e8edf3' },
  fill: { flex: 1 },
});
