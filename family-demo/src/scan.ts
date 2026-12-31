import { parseLink, type Link } from './setup';

export type ScanResult = { ok: true; link: Link } | { ok: false; message: string };

/**
 * What a scanned QR code means on a screen that expects a setup link (parent) or a pair link (child). The message
 * never repeats the scanned text, which may hold a token.
 */
export function handleScan(data: string, expect: Link['kind'], dev?: boolean): ScanResult {
  const link = parseLink(data, dev === undefined ? {} : { dev });
  if (!link) return { ok: false, message: 'This QR code is not a WiseTracker Family link.' };
  if (link.kind !== expect) {
    return {
      ok: false,
      message:
        expect === 'pair'
          ? 'This is a parent setup QR code. Scan the pairing QR code your parent shows.'
          : 'This is a pairing QR code. Parent setup needs the QR code the server printed.',
    };
  }
  return { ok: true, link };
}
