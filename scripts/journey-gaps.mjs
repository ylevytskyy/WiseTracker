#!/usr/bin/env node
// Reads one child's journeys and points through the demo server's API and prints, per journey and overall, the
// longest gap between two points while the child was moving. Never prints coordinates, tokens or point ids.
//
//   node scripts/journey-gaps.mjs --child <child id> --url <demo server> [--since <epoch ms>]
//                                 [--max-gap <seconds>] [--token-file server/data/token]
//
//   node scripts/journey-gaps.mjs --help
//
// The token is the demo token: the file given by --token-file when that option is present, else env DEMO_TOKEN, else
// server/data/token under the repo. The paired child's id is its device id, so the demo routes read its journeys.
// A gap counts as "while moving" when both points that bound it have isMoving other than false. A gap that has a
// point with isMoving=false at either end (the child stopped, or started again after standing) is not counted as
// moving: it is reported separately as the longest gap into or out of stillness and never fails --max-gap, because
// a child that stands still legitimately sends rarely.
// Output lines: "journey <n>: ..." per journey, then "JOURNEYS=", "POINTS=", "DISTANCE_M=" (journey lengths added up),
// "LONGEST_GAP_MOVING_S=<n>" and "LONGEST_GAP_STILLNESS_S=<n>". With --max-gap the exit code is 1 when the longest
// gap while moving is above the limit, 0 when it is not (and there are two or more points), 2 for any failure to read.
import { readFileSync } from 'node:fs';
import { dirname, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--help' || a === '-h') {
      out.help = true;
      continue;
    }
    if (!a.startsWith('--')) throw new Error(`unexpected argument: ${a}`);
    const key = a.slice(2);
    const val = argv[++i];
    if (val === undefined) throw new Error(`--${key} needs a value`);
    out[key] = val;
  }
  return out;
}

/**
 * Longest gap in ms between consecutive points, in two kinds (points are sorted by ts first): "moving" when both
 * points have isMoving other than false, "stillness" when either has isMoving === false.
 */
export function longestGaps(points) {
  const sorted = [...points].sort((a, b) => a.ts - b.ts);
  let moving = 0;
  let stillness = 0;
  for (let i = 1; i < sorted.length; i++) {
    const a = sorted[i - 1];
    const b = sorted[i];
    const gap = b.ts - a.ts;
    if (a.isMoving === false || b.isMoving === false) stillness = Math.max(stillness, gap);
    else moving = Math.max(moving, gap);
  }
  return { moving, stillness };
}

export function longestGapWhileMoving(points) {
  return longestGaps(points).moving;
}

const HELP = `Usage: node scripts/journey-gaps.mjs --child <child id> --url <demo server> [options]
  --child <id>        the child's id (its device id), required
  --url <url>         demo server, required: the demo token is sent there
  --since <epoch ms>  only points at or after this time
  --max-gap <s>       exit 1 when the longest gap while moving is above this many seconds
  --token-file <path> file with the demo token (wins over env DEMO_TOKEN; default server/data/token)
  --help              this text
Prints counts, journey length and the longest gaps, never coordinates or tokens.`;

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log(HELP);
    return;
  }
  const child = args.child;
  if (!child) throw new Error('--child <child id> is required');
  if (!args.url) throw new Error('--url <demo server> is required');
  const url = args.url.replace(/\/+$/, '');
  const since = args.since === undefined ? 0 : Number(args.since);
  const maxGap = args['max-gap'] === undefined ? null : Number(args['max-gap']);
  if (Number.isNaN(since) || (maxGap !== null && Number.isNaN(maxGap))) throw new Error('--since and --max-gap are numbers');
  // An explicit --token-file wins over the environment; the environment wins over the default file.
  const token = (
    args['token-file'] !== undefined
      ? readFileSync(args['token-file'], 'utf8')
      : (process.env.DEMO_TOKEN ?? readFileSync(resolve(root, 'server/data/token'), 'utf8'))
  ).trim();

  const get = async (path) => {
    // The message never carries the URL or the headers, so the token cannot leak through an error.
    let res;
    try {
      res = await fetch(`${url}${path}`, { headers: { Authorization: `Bearer ${token}`, Accept: 'application/json' } });
    } catch {
      throw new Error('could not reach the server');
    }
    if (!res.ok) throw new Error(`GET ${path.replace(child, '<child>')} answered ${res.status}`);
    try {
      return await res.json();
    } catch {
      // A SyntaxError message can quote the start of the body: never pass it on.
      throw new Error(`GET ${path.replace(child, '<child>')} answered something that is not JSON`);
    }
  };

  const journeys = await get(`/api/devices/${encodeURIComponent(child)}/journeys`);
  if (!Array.isArray(journeys)) throw new Error('unexpected journeys answer');
  const all = [];
  let n = 0;
  let distance = 0;
  for (const j of journeys.sort((a, b) => a.startedAt - b.startedAt)) {
    if (j.endedAt < since) continue;
    const points = (await get(`/api/journeys/${j.id}/points`)).filter((p) => p.ts >= since);
    if (points.length === 0) continue;
    n++;
    all.push(...points);
    distance += Number(j.distanceM) || 0;
    const ts = points.map((p) => p.ts);
    const span = (Math.max(...ts) - Math.min(...ts)) / 1000;
    const g = longestGaps(points);
    console.log(
      `journey ${n}: points=${points.length} span=${span.toFixed(0)}s distance=${Math.round(j.distanceM)}m longest-gap-moving=${(g.moving / 1000).toFixed(0)}s longest-gap-stillness=${(g.stillness / 1000).toFixed(0)}s`
    );
  }
  // Across journeys too: a new journey starts only after 10 minutes, so this equals the per-journey maximum
  // unless a window spans two of them.
  const overall = longestGaps(all);
  const longest = overall.moving / 1000;
  console.log(`JOURNEYS=${n}`);
  console.log(`POINTS=${all.length}`);
  console.log(`DISTANCE_M=${Math.round(distance)}`);
  console.log(`LONGEST_GAP_MOVING_S=${longest.toFixed(0)}`);
  console.log(`LONGEST_GAP_STILLNESS_S=${(overall.stillness / 1000).toFixed(0)}`);
  if (maxGap !== null) {
    if (all.length < 2) {
      console.log('FAIL: fewer than two points');
      process.exit(1);
    }
    const ok = longest <= maxGap;
    console.log(`${ok ? 'PASS' : 'FAIL'}: longest gap while moving ${longest.toFixed(0)}s, limit ${maxGap}s`);
    process.exit(ok ? 0 : 1);
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  main().catch((e) => {
    console.error(`journey-gaps: ${e instanceof Error ? e.message : 'failed'}`);
    process.exit(2);
  });
}
