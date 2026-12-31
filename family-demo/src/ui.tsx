import type { ReactNode } from 'react';
import {
  ActivityIndicator,
  Platform,
  Pressable,
  ScrollView,
  StatusBar,
  StyleSheet,
  Text,
  TextInput,
  View,
  type TextInputProps,
} from 'react-native';

import { ApiError } from './api';

export const colors = {
  ink: '#14213d',
  muted: '#5c677d',
  accent: '#2a6f97',
  danger: '#b00020',
  line: '#d6dbe3',
  surface: '#f4f6fa',
};

const topInset = Platform.OS === 'android' ? (StatusBar.currentHeight ?? 24) + 12 : 64;

/** A scrolling page with the status bar inset. */
export function Page({ children, testID }: { children: ReactNode; testID?: string }) {
  return (
    <ScrollView
      testID={testID}
      style={styles.page}
      contentContainerStyle={styles.pageContent}
      keyboardShouldPersistTaps="handled"
    >
      {children}
    </ScrollView>
  );
}

export const Title = ({ children }: { children: ReactNode }) => (
  <Text accessibilityRole="header" style={styles.title}>
    {children}
  </Text>
);

export const Body = ({ children, testID }: { children: ReactNode; testID?: string }) => (
  <Text testID={testID} style={styles.body}>
    {children}
  </Text>
);

export const ErrorText = ({ children }: { children: ReactNode }) => (
  <Text testID="error" style={styles.error}>
    {children}
  </Text>
);

export function Button({
  label,
  onPress,
  testID,
  kind = 'primary',
  busy = false,
  disabled = false,
  selected,
}: {
  label: string;
  onPress: () => void;
  testID: string;
  kind?: 'primary' | 'secondary' | 'danger';
  busy?: boolean;
  /** Not pressable, label still shown. */
  disabled?: boolean;
  /** Reported to screen readers as the chosen one of a group. */
  selected?: boolean;
}) {
  return (
    <Pressable
      testID={testID}
      accessibilityRole="button"
      accessibilityState={selected === undefined ? undefined : { selected }}
      disabled={busy || disabled}
      onPress={onPress}
      style={[styles.button, styles[kind], (busy || disabled) && styles.disabled]}
    >
      {busy ? (
        <ActivityIndicator color="#fff" />
      ) : (
        <Text style={[styles.buttonText, kind === 'secondary' && { color: colors.accent }]}>
          {label}
        </Text>
      )}
    </Pressable>
  );
}

export function Field({
  label,
  testID,
  ...input
}: { label: string; testID: string } & TextInputProps) {
  return (
    <View style={styles.field}>
      <Text style={styles.label}>{label}</Text>
      <TextInput
        testID={testID}
        accessibilityLabel={label}
        autoCapitalize="none"
        autoCorrect={false}
        style={styles.input}
        placeholderTextColor={colors.muted}
        {...input}
      />
    </View>
  );
}

/** A short, safe sentence for a failed request (no URL, no token). */
export function explain(error: unknown, what: string): string {
  if (error instanceof ApiError) {
    if (error.status === 0)
      return 'Could not reach the server. Check the address and your connection.';
    if (error.status >= 200 && error.status < 300)
      return 'The server answered something this app does not understand.';
    if (error.status === 401) return `The server did not accept the token for ${what}.`;
    if (error.status === 404)
      return `The server did not accept this ${what}. It may be used or expired.`;
    if (error.status === 429) return 'Too many tries. Wait a minute and try again.';
    return `The server refused (${error.status}).`;
  }
  return 'Something went wrong.';
}

const styles = StyleSheet.create({
  page: { flex: 1, backgroundColor: '#fff' },
  pageContent: { paddingTop: topInset, paddingHorizontal: 20, paddingBottom: 40, gap: 14 },
  title: { fontSize: 26, fontWeight: '700', color: colors.ink },
  body: { fontSize: 16, lineHeight: 22, color: colors.ink },
  error: { fontSize: 15, color: colors.danger },
  button: { paddingVertical: 14, paddingHorizontal: 18, borderRadius: 10, alignItems: 'center' },
  primary: { backgroundColor: colors.accent },
  secondary: { backgroundColor: colors.surface, borderWidth: 1, borderColor: colors.line },
  danger: { backgroundColor: colors.danger },
  disabled: { opacity: 0.6 },
  buttonText: { color: '#fff', fontSize: 16, fontWeight: '600' },
  field: { gap: 4 },
  label: { fontSize: 14, color: colors.muted },
  input: {
    borderWidth: 1,
    borderColor: colors.line,
    borderRadius: 8,
    paddingHorizontal: 12,
    paddingVertical: 10,
    fontSize: 16,
    color: colors.ink,
  },
});
