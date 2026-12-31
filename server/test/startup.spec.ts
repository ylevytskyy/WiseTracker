import { setupLink, startupLines } from '../src/startup';

describe('startupLines', () => {
  const ifaces = { en0: [{ family: 'IPv4', internal: false, address: '192.168.1.5' }] };

  it('prints the public URL first when PUBLIC_URL is set, trailing slash dropped', () => {
    const lines = startupLines({
      host: '127.0.0.1',
      port: 3000,
      token: 't',
      publicUrl: 'https://demo.example.com/',
      interfaces: ifaces,
    });
    expect(lines[0]).toBe('Map (public): https://demo.example.com/#token=t');
    expect(lines).toContain('Map: http://127.0.0.1:3000/#token=t');
  });

  it('prints LAN URLs only when bound to all interfaces', () => {
    const all = startupLines({ host: '0.0.0.0', port: 8790, token: 't', interfaces: ifaces });
    expect(all.filter((l) => !l.startsWith('Parent setup'))).toEqual([
      'Map: http://localhost:8790/#token=t',
      'Phone (same Wi-Fi): http://192.168.1.5:8790/#token=t',
    ]);
    const local = startupLines({ host: '127.0.0.1', port: 8790, token: 't', interfaces: ifaces });
    expect(local.filter((l) => !l.startsWith('Parent setup'))).toEqual([
      'Map: http://127.0.0.1:8790/#token=t',
    ]);
  });

  it('ignores a PUBLIC_URL that is not http(s)', () => {
    const lines = startupLines({
      host: '127.0.0.1',
      port: 3000,
      token: 't',
      publicUrl: 'javascript:alert(1)',
      interfaces: {},
    });
    expect(lines.filter((l) => !l.startsWith('Parent setup'))).toEqual([
      'Map: http://127.0.0.1:3000/#token=t',
    ]);
    expect(lines.join('\n')).not.toContain('javascript');
  });

  it('prints the parent setup link for PUBLIC_URL, encoded, then the QR of that link', () => {
    const link = 'wisetracker-family://setup?url=https%3A%2F%2Fdemo.example.com&token=a%2Bb%26c';
    const qr = jest.fn((text: string) => `QR[${text}]`);
    const lines = startupLines({
      host: '0.0.0.0',
      port: 8790,
      token: 'a+b&c',
      publicUrl: 'https://demo.example.com/',
      interfaces: ifaces,
      renderQr: qr,
    });
    expect(lines).toContain(`Parent setup: ${link}`);
    expect(qr).toHaveBeenCalledWith(link);
    expect(lines[lines.indexOf(`Parent setup: ${link}`) + 1]).toBe(`QR[${link}]`);
  });

  it('builds the setup link from the first LAN URL without PUBLIC_URL, else localhost', () => {
    const base = { port: 8790, token: 't' };
    expect(setupLink({ ...base, host: '0.0.0.0', interfaces: ifaces })).toBe(
      'wisetracker-family://setup?url=http%3A%2F%2F192.168.1.5%3A8790&token=t'
    );
    expect(setupLink({ ...base, host: '0.0.0.0', interfaces: {} })).toBe(
      'wisetracker-family://setup?url=http%3A%2F%2Flocalhost%3A8790&token=t'
    );
  });

  it('prints no QR line when no renderer is given', () => {
    const lines = startupLines({ host: '0.0.0.0', port: 8790, token: 't', interfaces: ifaces });
    expect(lines.filter((l) => l.startsWith('Parent setup'))).toHaveLength(1);
  });
});
