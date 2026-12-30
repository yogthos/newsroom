// The day's map laid out: no label covers a box, an arrowhead or another
// label, and no box another box. Run with `jolt js-test`.
import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

// resources/ has no package.json to call its files modules, so it is loaded
// as one from its text
const source = readFileSync(new URL('../../resources/public/js/story-layout.js', import.meta.url), 'utf8');
const { layout, pointOn, wrap } = await import('data:text/javascript;base64,' + Buffer.from(source).toString('base64'));

const hit = (a, b) => Math.abs(a.x - b.x) < (a.w + b.w) / 2 && Math.abs(a.y - b.y) < (a.h + b.h) / 2;

function check(graph, cols, what) {
  const { nodes, edges } = layout(graph, cols);
  const labels = edges.filter(e => e.label);
  labels.forEach((e, i) => {
    assert.ok(e.at, `${what}: "${e.label}" has no place`);
    nodes.forEach(n => assert.ok(!hit(e.at, n), `${what}: "${e.label}" covers the box "${n.label}"`));
    labels.slice(0, i).forEach(o => assert.ok(!hit(e.at, o.at), `${what}: "${e.label}" covers "${o.label}"`));
    edges.forEach(o => assert.ok(!hit(e.at, { ...o.line.P3, w: 1, h: 1 }), `${what}: "${e.label}" covers an arrowhead`));
    const touches = Array.from({ length: 201 }, (_, t) => pointOn(e.line, t / 200))
      .some(p => Math.abs(p.x - e.at.x) <= e.at.w / 2 && Math.abs(p.y - e.at.y) <= e.at.h / 2);
    assert.ok(touches, `${what}: "${e.label}" is off its own edge`);
  });
  nodes.forEach((n, i) => nodes.slice(0, i).forEach(m =>
    assert.ok(!hit(n, m), `${what}: the box "${n.label}" covers "${m.label}"`)));
  return { nodes, edges };
}

// the same numbers every run
function random(seed) {
  let s = seed;
  return () => { s = (s * 1664525 + 1013904223) >>> 0; return s / 4294967296; };
}
const WORDS = 'strained reset reopens Lebanon front allies rearm beyond umbrella Chinese arms spread across South Asia tariffs squeeze exporters counterterrorism'.split(' ');

function mapOf(seed, size, density) {
  const r = random(seed), say = n => Array.from({ length: n }, () => WORDS[Math.floor(r() * WORDS.length)]).join(' ');
  const kinds = ['news', 'news', 'trend', 'trend', 'implied', 'force'];
  const nodes = Array.from({ length: size }, (_, i) => ({ id: 'n' + i, kind: kinds[Math.floor(r() * kinds.length)], label: say(2 + Math.floor(r() * 9)) }));
  const edges = Array.from({ length: Math.round(size * density) }, () => ({
    from: 'n' + Math.floor(r() * size), to: 'n' + Math.floor(r() * size), label: say(1 + Math.floor(r() * 7))
  })).filter(e => e.from !== e.to);
  return { nodes, edges };
}

test('labels keep clear on maps of every density', () => {
  for (const cols of [5, 3])
    for (const [size, density] of [[6, 1], [16, 1], [25, 1.2], [25, 1.8], [40, 1.5]])
      for (let seed = 1; seed <= 12; seed++) check(mapOf(seed, size, density), cols, `${size} pieces x${density}, seed ${seed}, ${cols} across`);
});

test('many edges into one piece', () => {
  const nodes = [{ id: 'f', kind: 'force', label: 'One force' }], edges = [];
  for (let i = 0; i < 12; i++) {
    nodes.push({ id: 'n' + i, kind: 'news', label: 'Report ' + i });
    edges.push({ from: 'n' + i, to: 'f', label: 'strained reset reopens Lebanon front' });
  }
  check({ nodes, edges }, 5, 'a fan');
});

test('edges within a row, and back down it', () => {
  const nodes = ['a', 'b', 'c'].map(id => ({ id, kind: 'news', label: 'Report ' + id }));
  nodes.push({ id: 'f', kind: 'force', label: 'Force f' }, { id: 'g', kind: 'force', label: 'Force g' });
  check({ nodes, edges: [
    { from: 'a', to: 'c', label: 'passes over the one between' }, { from: 'c', to: 'a', label: 'and back again' },
    { from: 'f', to: 'g', label: 'at the very top' }, { from: 'f', to: 'b', label: 'comes back down to the news' }
  ] }, 5, 'a row');
});

test('a map with room keeps its rows where they were', () => {
  const { nodes } = check({
    nodes: [{ id: 'a', kind: 'news', label: 'Short' }, { id: 'b', kind: 'trend', label: 'Short' }],
    edges: [{ from: 'a', to: 'b', label: 'lifts' }]
  }, 5, 'two pieces');
  assert.equal(nodes[0].y - nodes[1].y, 140);
});

test('edges to pieces that are not there, no labels and no pieces', () => {
  assert.equal(layout({ nodes: [], edges: [] }, 5).edges.length, 0);
  const { edges } = check({ nodes: [{ id: 'a', kind: 'news', label: 'A' }, { id: 'b', kind: 'force', label: 'B' }],
    edges: [{ from: 'a', to: 'b' }, { from: 'a', to: 'gone', label: 'x' }] }, 5, 'a bare edge');
  assert.equal(edges.length, 1);
  assert.equal(edges[0].at, null);
});

test('text wraps at its measured width', () => {
  assert.deepEqual(wrap('aa bb  cc', 5, s => s.length), ['aa bb', 'cc']);
  assert.deepEqual(wrap('unbreakable no', 5, s => s.length), ['unbreakable', 'no']);
});
