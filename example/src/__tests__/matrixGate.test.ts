import { matrixBase, matrixEnabled, matrixHeaders } from '../matrixGate';

describe('matrixEnabled', () => {
  it('is off when the opt-in variable is missing', () => {
    expect(matrixEnabled({})).toBe(false);
  });

  it('is off for any value other than 1', () => {
    expect(matrixEnabled({ EXPO_PUBLIC_WT_MATRIX: '0' })).toBe(false);
    expect(matrixEnabled({ EXPO_PUBLIC_WT_MATRIX: 'true' })).toBe(false);
  });

  it('is on only when the variable is 1', () => {
    expect(matrixEnabled({ EXPO_PUBLIC_WT_MATRIX: '1' })).toBe(true);
  });
});

describe('matrixBase', () => {
  it('is the loopback mock server by default', () => {
    expect(matrixBase({})).toBe('http://127.0.0.1:8787');
  });

  it('takes a private LAN address with a port (a physical phone run)', () => {
    expect(matrixBase({ EXPO_PUBLIC_WT_MATRIX_URL: 'http://192.168.0.12:8787' })).toBe(
      'http://192.168.0.12:8787'
    );
    expect(matrixBase({ EXPO_PUBLIC_WT_MATRIX_URL: 'http://10.1.2.3:8787' })).toBe(
      'http://10.1.2.3:8787'
    );
    expect(matrixBase({ EXPO_PUBLIC_WT_MATRIX_URL: 'http://172.20.0.5:9000' })).toBe(
      'http://172.20.0.5:9000'
    );
  });

  it('ignores anything that is not plain http to a private IPv4 address and port', () => {
    for (const url of [
      'https://192.168.0.12:8787',
      'http://example.com:8787',
      'http://8.8.8.8:8787',
      'http://172.32.0.1:8787',
      'http://192.168.0.12',
      'http://192.168.0.12:8787/path',
      'http://user@192.168.0.12:8787',
    ]) {
      expect(matrixBase({ EXPO_PUBLIC_WT_MATRIX_URL: url })).toBe('http://127.0.0.1:8787');
    }
  });
});

describe('matrixHeaders', () => {
  it('sends no header without a token', () => {
    expect(matrixHeaders({})).toEqual({});
  });

  it('sends a well-formed token as x-wt-matrix-token', () => {
    expect(matrixHeaders({ EXPO_PUBLIC_WT_MATRIX_TOKEN: 'a1B2c3D4e5F6a7B8' })).toEqual({
      'x-wt-matrix-token': 'a1B2c3D4e5F6a7B8',
    });
  });

  it('ignores a short or malformed token', () => {
    for (const t of ['short', 'has space in it 1234', 'x'.repeat(200), 'bad\nnewline-token-1234']) {
      expect(matrixHeaders({ EXPO_PUBLIC_WT_MATRIX_TOKEN: t })).toEqual({});
    }
  });
});
