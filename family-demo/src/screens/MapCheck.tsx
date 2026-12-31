import { MapBase } from '../MapBase';
import type { Nav } from '../navigation';
import { Body, Button, Page, Title } from '../ui';

/** Debug-only screen: the map without a role, to prove MapLibre renders on the device. */
export function MapCheck({ nav }: { nav: Nav }) {
  return (
    <Page testID="screen-map-check">
      <Title>Map check</Title>
      <MapBase />
      <Body>OpenFreeMap style, MapLibre.</Body>
      <Button
        testID="back"
        kind="secondary"
        label="Back"
        onPress={() => nav.go({ name: 'role' })}
      />
    </Page>
  );
}
