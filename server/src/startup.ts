export type Iface = { family: string | number; internal: boolean; address: string };

export type StartupInfo = {
  host: string;
  port: number;
  token: string;
  /** PUBLIC_URL, e.g. the ngrok tunnel; printed first when it is an http(s) URL. */
  publicUrl?: string;
  interfaces: Record<string, Iface[] | undefined>;
  /** Renders text as a terminal QR (injected so startupLines stays pure). */
  renderQr?: (text: string) => string;
};

function publicBase(info: StartupInfo): string | undefined {
  const pub = info.publicUrl?.trim().replace(/\/+$/, '');
  return pub && /^https?:\/\/[^\s/?#]+$/i.test(pub) ? pub : undefined;
}

function lanAddresses(info: StartupInfo): string[] {
  if (info.host !== '0.0.0.0' && info.host !== '::') return [];
  const out: string[] = [];
  for (const addrs of Object.values(info.interfaces)) {
    for (const a of addrs ?? []) {
      if ((a.family === 'IPv4' || a.family === 4) && !a.internal) out.push(a.address);
    }
  }
  return out;
}

/** Parent setup link: PUBLIC_URL, else the first LAN URL, else localhost. */
export function setupLink(info: StartupInfo): string {
  const all = info.host === '0.0.0.0' || info.host === '::';
  const lan = lanAddresses(info)[0];
  const url = publicBase(info) ?? `http://${lan ?? (all ? 'localhost' : info.host)}:${info.port}`;
  return `wisetracker-family://setup?url=${encodeURIComponent(url)}&token=${encodeURIComponent(info.token)}`;
}

/** Lines printed at start: the public map URL, the local one, and LAN ones when bound to all interfaces. */
export function startupLines(info: StartupInfo): string[] {
  const lines: string[] = [];
  const pub = publicBase(info);
  if (pub) lines.push(`Map (public): ${pub}/#token=${info.token}`);
  const all = info.host === '0.0.0.0' || info.host === '::';
  const shown = all ? 'localhost' : info.host;
  lines.push(`Map: http://${shown}:${info.port}/#token=${info.token}`);
  for (const address of lanAddresses(info))
    lines.push(`Phone (same Wi-Fi): http://${address}:${info.port}/#token=${info.token}`);
  const link = setupLink(info);
  lines.push(`Parent setup: ${link}`);
  if (info.renderQr) lines.push(info.renderQr(link));
  return lines;
}
