import { readdirSync, readFileSync, statSync } from 'fs';
import { join } from 'path';

import {
  DEFAULT_LIMIT_MS,
  LIMIT_OPTIONS,
  canEnd,
  canResume,
  canStart,
  describeGap,
  formatAge,
  formatLimit,
  latestRecordedAt,
  showDelayed,
  statusTone,
} from '../journeyView';

describe('formatAge', () => {
  it('says there is no location yet when none arrived', () => {
    expect(formatAge(null)).toBe('none yet');
  });
  it('shows whole seconds under a minute', () => {
    expect(formatAge(0)).toBe('0 s ago');
    expect(formatAge(7400)).toBe('7 s ago');
    expect(formatAge(59999)).toBe('59 s ago');
  });
  it('shows minutes from one minute and hours from one hour', () => {
    expect(formatAge(60000)).toBe('1 min ago');
    expect(formatAge(185000)).toBe('3 min ago');
    expect(formatAge(7200000)).toBe('2 h ago');
  });
  it('never shows a negative age', () => {
    expect(formatAge(-500)).toBe('0 s ago');
  });
});

describe('formatLimit', () => {
  it('names minutes and hours', () => {
    expect(formatLimit(60000)).toBe('1 min');
    expect(formatLimit(900000)).toBe('15 min');
    expect(formatLimit(3600000)).toBe('1 h');
  });
});

describe('limit options', () => {
  it('offers the 3 minute limit the end-to-end flows rely on as the default', () => {
    expect(DEFAULT_LIMIT_MS).toBe(180000);
    expect(LIMIT_OPTIONS).toContain(DEFAULT_LIMIT_MS);
  });
  it('lists only positive whole millisecond limits', () => {
    for (const ms of LIMIT_OPTIONS) {
      expect(Number.isSafeInteger(ms) && ms > 0).toBe(true);
    }
  });
});

describe('describeGap', () => {
  it('describes a closed gap with its reason and length', () => {
    expect(describeGap({ fromMs: 1000, toMs: 26000, reason: 'locationServicesOff' })).toBe(
      'Location Services off, 25 s'
    );
  });
  it('describes an open gap as ongoing', () => {
    expect(describeGap({ fromMs: 1000, toMs: null, reason: 'accessReduced' })).toBe(
      'Access reduced, ongoing'
    );
  });
  it('names every reason in plain words', () => {
    expect(describeGap({ fromMs: 0, toMs: 60000, reason: 'processEnded' })).toBe(
      'App process ended, 1 min'
    );
    expect(describeGap({ fromMs: 0, toMs: 1000, reason: 'saveFailed' })).toBe('Save failed, 1 s');
    expect(describeGap({ fromMs: 0, toMs: 1000, reason: 'trackingFailed' })).toBe(
      'Tracking failed, 1 s'
    );
  });
});

describe('what the buttons offer', () => {
  it('allows Start only when no journey is running', () => {
    expect(canStart('none')).toBe(true);
    expect(canStart('ended')).toBe(true);
    for (const s of ['starting', 'active', 'paused', 'needsResume', 'ending']) {
      expect(canStart(s)).toBe(false);
    }
  });
  it('allows End only when the library offers it', () => {
    expect(canEnd(['end'])).toBe(true);
    expect(canEnd(['end', 'resume'])).toBe(true);
    expect(canEnd(['resume'])).toBe(false);
    expect(canEnd([])).toBe(false);
  });
  it('shows Resume only when the library offers it', () => {
    expect(canResume(['end', 'resume'])).toBe(true);
    expect(canResume(['end'])).toBe(false);
  });
});

describe('statusTone', () => {
  it('maps each status to a tone', () => {
    expect(statusTone('active')).toBe('good');
    expect(statusTone('starting')).toBe('busy');
    expect(statusTone('ending')).toBe('busy');
    expect(statusTone('paused')).toBe('warn');
    expect(statusTone('needsResume')).toBe('warn');
    expect(statusTone('ended')).toBe('muted');
    expect(statusTone('none')).toBe('muted');
  });
});

describe('latestRecordedAt', () => {
  it('is null when nothing was saved', () => {
    expect(latestRecordedAt([])).toBeNull();
  });
  it('is the newest recorded time, whatever the order', () => {
    expect(latestRecordedAt([1500, 9000, 4000])).toBe(9000);
  });
});

describe('showDelayed', () => {
  it('shows the delayed note only while the journey is active', () => {
    expect(showDelayed(true, 'active')).toBe(true);
    for (const s of ['paused', 'needsResume', 'ending', 'ended', 'none']) {
      expect(showDelayed(true, s)).toBe(false);
    }
  });
  it('shows nothing when no delay was reported', () => {
    expect(showDelayed(false, 'active')).toBe(false);
  });
});

describe('the example app sources', () => {
  const root = join(__dirname, '..', '..');
  const files: string[] = [join(root, 'App.tsx')];
  const walk = (dir: string) => {
    for (const name of readdirSync(dir)) {
      const p = join(dir, name);
      if (statSync(p).isDirectory()) {
        if (name !== '__tests__') walk(p);
      } else if (/\.tsx?$/.test(name)) files.push(p);
    }
  };
  walk(join(root, 'src'));

  // The Demo screen is a map demo: only it and its helpers may read coordinates. Nothing may log.
  const MAP_DEMO = /[\\/](DemoScreen\.tsx|demoConfig\.ts)$/;

  it('never read or print coordinates or log anything', () => {
    expect(files.length).toBeGreaterThan(1);
    for (const f of files) {
      const text = readFileSync(f, 'utf8');
      const pattern = MAP_DEMO.test(f) ? /console\./i : /latitude|longitude|console\./i;
      expect({ f, hit: pattern.test(text) }).toEqual({ f, hit: false });
    }
  });
});
