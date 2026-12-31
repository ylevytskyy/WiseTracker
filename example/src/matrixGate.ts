// The HTTP matrix driver is off unless the bundle was built with EXPO_PUBLIC_WT_MATRIX=1, which only
// scripts/http-matrix.sh sets (when it starts Metro). Expo inlines EXPO_PUBLIC_* variables at bundle time.
export function matrixEnabled(env: Record<string, string | undefined>): boolean {
  return env.EXPO_PUBLIC_WT_MATRIX === '1';
}

const LOOPBACK = 'http://127.0.0.1:8787';

/**
 * The mock server the driver polls: loopback (simulator, emulator through adb reverse) unless the bundle was built with
 * EXPO_PUBLIC_WT_MATRIX_URL set to plain http on a private IPv4 address with a port and nothing else (a physical phone
 * reaching the Mac on the LAN, scripts/geofence-matrix.sh --ios-device). Anything else falls back to loopback.
 */
export function matrixBase(env: Record<string, string | undefined>): string {
  const m = /^http:\/\/(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3}):(\d{1,5})$/.exec(
    env.EXPO_PUBLIC_WT_MATRIX_URL ?? ''
  );
  if (!m) return LOOPBACK;
  const [a, b, c, d, port] = m.slice(1).map(Number);
  if ([a, b, c, d].some((n) => n > 255) || port < 1 || port > 65535) return LOOPBACK;
  const isPrivate = a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168);
  return isPrivate ? `http://${a}.${b}.${c}.${d}:${port}` : LOOPBACK;
}

/**
 * The control-token header for a LAN-bound mock server (scripts/geofence-matrix.sh --ios-device bakes a random token
 * into EXPO_PUBLIC_WT_MATRIX_TOKEN). 16 to 128 letters, digits or dashes; anything else sends no header.
 */
export function matrixHeaders(env: Record<string, string | undefined>): Record<string, string> {
  const token = env.EXPO_PUBLIC_WT_MATRIX_TOKEN ?? '';
  return /^[A-Za-z0-9-]{16,128}$/.test(token) ? { 'x-wt-matrix-token': token } : {};
}
