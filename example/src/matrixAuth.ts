// Pure helpers of the matrix driver's authorization commands. Nothing here returns or prints a token value.
const KEYS = [
  'strategy',
  'accessToken',
  'refreshToken',
  'refreshUrl',
  'refreshPayload',
  'refreshHeaders',
  'expires',
] as const;

/** The `authorization` config group made of the known keys of a driver command. */
export function authorizationConfig(cmd: Record<string, unknown>): {
  authorization: Record<string, unknown>;
} {
  const authorization: Record<string, unknown> = {};
  for (const key of KEYS) if (cmd[key] !== undefined) authorization[key] = cmd[key];
  return { authorization };
}

/** Compares the stored tokens (nested group or flat aliases in the state) with expected ones. Booleans only. */
export function compareTokens(
  state: Record<string, unknown>,
  expected: { accessToken?: unknown; refreshToken?: unknown }
): { found: boolean; accessMatches: boolean; refreshMatches: boolean } {
  const group = state.authorization;
  const source =
    typeof group === 'object' && group !== null ? (group as Record<string, unknown>) : state;
  const access = source.accessToken;
  const refresh = source.refreshToken;
  const found = typeof access === 'string' || typeof refresh === 'string';
  return {
    found,
    accessMatches: typeof access === 'string' && access === expected.accessToken,
    refreshMatches: typeof refresh === 'string' && refresh === expected.refreshToken,
  };
}

/** What the driver reports of an `authorization` event: never the response. */
export function summarizeAuthorizationEvent(e: {
  success: boolean;
  status: number;
  response?: unknown;
  error?: string;
}): { success: boolean; status: number; error?: string } {
  return e.error === undefined
    ? { success: e.success, status: e.status }
    : { success: e.success, status: e.status, error: e.error };
}
