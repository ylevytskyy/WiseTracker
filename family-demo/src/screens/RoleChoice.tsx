import type { Nav } from '../navigation';
import { Body, Button, Page, Title } from '../ui';

export function RoleChoice({ nav }: { nav: Nav }) {
  return (
    <Page testID="screen-role">
      <Title>WiseTracker Family</Title>
      <Body>
        A demo of WiseTracker for a parent and a child. Choose what this phone is. To change it
        later you reset the app.
      </Body>
      <Button
        testID="role-parent"
        label="This is the parent's phone"
        onPress={() => nav.go({ name: 'parentSetup' })}
      />
      <Button
        testID="role-child"
        label="This is the child's phone"
        onPress={() => nav.go({ name: 'childPairing' })}
      />
      {__DEV__ ? (
        <Button
          testID="role-map-check"
          kind="secondary"
          label="Map check (debug)"
          onPress={() => nav.go({ name: 'mapCheck' })}
        />
      ) : null}
    </Page>
  );
}
