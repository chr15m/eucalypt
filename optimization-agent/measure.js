#!/usr/bin/env node
// Build Eucalypt artifacts and report sizes plus compiled JS bloat summary.
import fs from 'node:fs';
import zlib from 'node:zlib';
import { execSync } from 'node:child_process';

const args = new Set(process.argv.slice(2));
const jsonMode = args.has('--json');
const skipBuild = args.has('--no-build');

function runBuild() {
  try {
    execSync('pnpm demo:build && pnpm dist:build', {
      stdio: ['ignore', 'pipe', 'pipe'],
      encoding: 'utf8',
    });
  } catch (err) {
    const out = `${err.stdout || ''}\n${err.stderr || ''}`.trim();
    const lines = out.split('\n').slice(-60).join('\n');
    console.error('Build failed:\n' + lines);
    process.exit(1);
  }
}

function fileSizes(relPath) {
  if (!fs.existsSync(relPath)) {
    return { raw: null, gz: null };
  }
  const buf = fs.readFileSync(relPath);
  const gz = zlib.gzipSync(buf, { level: 9 }).length;
  return { raw: buf.length, gz };
}

function cljsStats(relPath) {
  const text = fs.readFileSync(relPath, 'utf8');
  const lines = text.split('\n');
  const codeLines = lines.filter((l) => {
    const t = l.trim();
    return t.length > 0 && !t.startsWith(';');
  });
  return {
    chars: text.length,
    loc_total: lines.length,
    loc_code: codeLines.length,
  };
}

function analyzeBloat(mjsPath) {
  if (!fs.existsSync(mjsPath)) {
    return { top_decls: [], squint_imports: [] };
  }
  const src = fs.readFileSync(mjsPath, 'utf8');

  const counts = new Map();
  for (const m of src.matchAll(/squint_core\.([A-Za-z0-9_$]+)/g)) {
    const name = m[1];
    counts.set(name, (counts.get(name) || 0) + 1);
  }
  const squintImports = [...counts.entries()]
    .sort((a, b) => a[1] - b[1] || a[0].localeCompare(b[0]))
    .map(([name, count]) => ({ name, count }));

  const declRe =
    /^(?:export\s+)?(?:var|function|class)\s+([A-Za-z0-9_$]+)/gm;
  const starts = [];
  for (const m of src.matchAll(declRe)) {
    starts.push({ name: m[1], index: m.index });
  }
  const decls = starts.map((s, i) => {
    const end = i + 1 < starts.length ? starts[i + 1].index : src.length;
    const chunk = src.slice(s.index, end).trim();
    return {
      name: s.name,
      bytes: Buffer.byteLength(chunk, 'utf8'),
    };
  });
  decls.sort((a, b) => b.bytes - a.bytes);

  return {
    top_decls: decls.slice(0, 15),
    squint_imports: squintImports,
  };
}

if (!skipBuild) {
  runBuild();
}

const cljs = cljsStats('src/eucalypt.cljs');
const eucalypt = fileSizes('eucalypt.mjs');
const small = fileSizes('docs/small.html');
const index = fileSizes('docs/index.html');
const games = fileSizes('docs/games.html');
const bloat = analyzeBloat('eucalypt.mjs');

const result = {
  metrics: {
    cljs_chars: cljs.chars,
    cljs_loc_code: cljs.loc_code,
    cljs_loc_total: cljs.loc_total,
    eucalypt_mjs_raw: eucalypt.raw,
    eucalypt_mjs_gz: eucalypt.gz,
    small_html_raw: small.raw,
    small_html_gz: small.gz,
    index_html_raw: index.raw,
    index_html_gz: index.gz,
    games_html_raw: games.raw,
    games_html_gz: games.gz,
  },
  bloat,
};

if (jsonMode) {
  console.log(JSON.stringify(result, null, 2));
} else {
  const m = result.metrics;
  console.log('=== Eucalypt Size Metrics ===');
  console.log(
    `src/eucalypt.cljs : ${m.cljs_chars} chars | ` +
      `${m.cljs_loc_code} code LOC (${m.cljs_loc_total} total)`
  );
  console.log(
    `eucalypt.mjs      : ${m.eucalypt_mjs_raw} B raw | ${m.eucalypt_mjs_gz} B gz`
  );
  console.log(
    `docs/small.html   : ${m.small_html_raw} B raw | ${m.small_html_gz} B gz`
  );
  console.log(
    `docs/index.html   : ${m.index_html_raw} B raw | ${m.index_html_gz} B gz`
  );
  console.log(
    `docs/games.html   : ${m.games_html_raw} B raw | ${m.games_html_gz} B gz`
  );
  console.log('\n=== Top 15 Compiled Decls (eucalypt.mjs) ===');
  for (const d of bloat.top_decls) {
    console.log(`  ${String(d.bytes).padStart(5)} B  ${d.name}`);
  }
  const singleUse = bloat.squint_imports.filter((x) => x.count === 1);
  console.log(
    `\n=== squint_core Imports (${bloat.squint_imports.length} total, ` +
      `${singleUse.length} single-use) ===`
  );
  console.log(
    bloat.squint_imports.map((x) => `${x.name}(${x.count})`).join(', ')
  );
}
