// Where everything on the day's map goes: the boxes, the edges between them
// and the edges' labels. No drawing here, so it can be tested on its own
// (test/js/story-layout.test.mjs).
//
// The boxes stand in bands, a row of the map being one band or, when it has
// more than fit across, several. Every label is then given a place on its own
// edge where it covers no box, no arrowhead and no other label, and a gap
// between bands that is too tight for its labels is opened until they fit.
// The last step of a day shows every label at once, so they are placed all
// together, and any fewer of them can't overlap either.
export const FS = 13, LH = 16, PAD = 10, NW = 164;
export const LABEL_FS = 11, LABEL_LH = 13;
const LABEL_W = 132;                    // a label's lines are wrapped to this
const COL_W = 196;                      // between the boxes of a band
const ROW = { pitch: 140, min: 60 };    // between two rows: centre to centre, and at least this clear
const SUB = { pitch: 86, min: 28 };     // between the bands of one row
const CLEAR = 5;                        // kept between a label and a box
const GROW = 18, TRIES = 200;           // what a tight gap is opened by, and how often

// a width when there is no canvas to measure one on
const roughly = (text, size, weight) => text.length * size * (weight >= 600 ? 0.56 : 0.52);

export function wrap(text, width, widthOf) {
  const lines = []; let cur = '';
  for (const w of String(text).split(/\s+/).filter(Boolean)) {
    const next = cur ? cur + ' ' + w : w;
    if (cur && widthOf(next) > width) { lines.push(cur); cur = w; } else cur = next;
  }
  if (cur) lines.push(cur);
  return lines;
}

const overlap = (a, b, by = 0) =>
  Math.abs(a.x - b.x) < (a.w + b.w) / 2 + by && Math.abs(a.y - b.y) < (a.h + b.h) / 2 + by;

export function pointOn({ P0, P3, c1, c2 }, t) {
  const u = 1 - t, a = u * u * u, b = 3 * u * u * t, c = 3 * u * t * t, d = t * t * t;
  return {
    x: a * P0.x + b * (P0.x + c1.x) + c * (P3.x + c2.x) + d * P3.x,
    y: a * P0.y + b * (P0.y + c1.y) + c * (P3.y + c2.y) + d * P3.y
  };
}

const isMid = n => n.kind === 'trend' || n.kind === 'implied';

// The rows of the map, the news at the foot, the forces at the top and what
// pushes what between them, each ordered to keep its edges short.
function rowsOf(nodes, edges, N, maxCols) {
  const rank = new Map(), visiting = new Set();
  const r = id => {
    if (rank.has(id)) return rank.get(id);
    if (visiting.has(id)) return 1;
    visiting.add(id); let v = 1;
    for (const e of edges) if (e.to === id && isMid(N.get(e.from))) v = Math.max(v, r(e.from) + 1);
    visiting.delete(id); rank.set(id, v); return v;
  };
  nodes.forEach(n => isMid(n) && r(n.id));
  const top = Math.max(1, ...rank.values()) + 1;
  nodes.forEach(n => { if (!isMid(n)) rank.set(n.id, n.kind === 'force' ? top : 0); });
  const rows = [];
  for (let k = 0; k <= top; k++) { const row = nodes.filter(n => rank.get(n.id) === k); if (row.length) rows.push(row); }
  const nb = new Map(nodes.map(n => [n.id, []]));
  edges.forEach(e => { nb.get(e.from).push(N.get(e.to)); nb.get(e.to).push(N.get(e.from)); });
  const place = row => {
    const p = Math.ceil(row.length / maxCols), sp = COL_W / p;
    row.forEach((n, i) => { n.x = (i - (row.length - 1) / 2) * sp; n.sub = i % p; });
  };
  rows.forEach(place);
  for (let it = 0; it < 8; it++) {
    const order = it % 2 ? [...rows].reverse() : rows;
    order.forEach(row => {
      row.forEach(n => { const ns = nb.get(n.id); n.bx = ns.length ? ns.reduce((s, m) => s + m.x, 0) / ns.length : n.x; });
      row.sort((a, b) => a.bx - b.bx); place(row);
    });
  }
  return rows;
}

// The bands from the foot up, each with its height and the gap under it. The
// last gap is the room over the top band, for an edge that arches over it.
function bandsOf(rows) {
  const bands = [], gaps = [0];
  rows.forEach(row => {
    const p = 1 + Math.max(...row.map(n => n.sub));
    for (let s = 0; s < p; s++) {
      const nodes = row.filter(n => n.sub === s), h = Math.max(...nodes.map(n => n.h)), below = bands.at(-1);
      if (below) { const g = s ? SUB : ROW; gaps[bands.length] = Math.max(g.min, g.pitch - (below.h + h) / 2); }
      nodes.forEach(n => { n.band = bands.length; });
      bands.push({ nodes, h });
    }
  });
  gaps.push(ROW.min);
  return { bands, gaps };
}

function stack({ bands, gaps }) {
  let y = 0;
  bands.forEach((b, i) => {
    if (i) y -= bands[i - 1].h / 2 + gaps[i] + b.h / 2;
    b.nodes.forEach(n => { n.y = y; });
  });
}

// An edge leaves the top of a box for the foot of one above it. One back down
// goes round by the right, and one within a band arches over it.
function route(edges, N, gaps) {
  const by = (key, id) => edges.filter(e => e[key] === id);
  const slot = (list, e, w, key) => {
    list.sort((a, b) => N.get(a[key]).x - N.get(b[key]).x);
    return list.length === 1 ? 0 : (-0.36 + 0.72 * list.indexOf(e) / (list.length - 1)) * w;
  };
  edges.forEach(e => {
    const a = N.get(e.from), b = N.get(e.to);
    if (a.band < b.band) {
      const P0 = { x: a.x + slot(by('from', a.id), e, a.w, 'to'), y: a.y - a.h / 2 };
      const P3 = { x: b.x + slot(by('to', b.id), e, b.w, 'from'), y: b.y + b.h / 2 };
      const dy = Math.max(30, (P0.y - P3.y) * 0.5);
      e.line = { P0, P3, c1: { x: 0, y: -dy }, c2: { x: 0, y: dy } };
    } else if (a.band > b.band) {
      e.line = { P0: { x: a.x + a.w / 2, y: a.y }, P3: { x: b.x + b.w / 2, y: b.y }, c1: { x: 90, y: 0 }, c2: { x: 90, y: 0 } };
    } else {
      const side = a.x <= b.x ? 1 : -1, dy = gaps[a.band + 1] * 0.9;
      e.line = {
        P0: { x: a.x + side * a.w / 4, y: a.y - a.h / 2 }, P3: { x: b.x - side * b.w / 4, y: b.y - b.h / 2 },
        c1: { x: 0, y: -dy }, c2: { x: 0, y: -dy }
      };
    }
  });
}

// where an edge's arrowhead or cross is
function headOf({ P3, c2 }) {
  const d = Math.hypot(c2.x, c2.y) || 1;
  return { x: P3.x + c2.x / d * 7, y: P3.y + c2.y / d * 7, w: 14, h: 14 };
}

const TS = Array.from({ length: 31 }, (_, i) => 0.05 + i * 0.03);
const DX = [0, -0.22, 0.22, -0.44, 0.44], DY = [0, -0.4, 0.4];

// The places a label could go, each touching its own edge and clear of the
// boxes and arrowheads, the best first: near the middle, centred on the edge,
// and off the other edges, which it would hide and could be taken for.
function placesFor(e, nodes, heads, curves) {
  const { w, h } = e.text, out = [];
  TS.forEach(t => {
    const p = pointOn(e.line, t);
    DX.forEach(dx => DY.forEach(dy => {
      const r = { x: p.x + dx * w, y: p.y + dy * h, w, h };
      if (nodes.some(n => overlap(r, n, CLEAR)) || heads.some(m => overlap(r, m))) return;
      out.push({ r, cost: Math.abs(t - 0.5) * 40 + Math.abs(dx) * 20 + Math.abs(dy) * 10 });
    }));
  });
  out.forEach(c => {
    for (const k of curves) if (k.e !== e && k.pts.some(p => Math.abs(p.x - c.r.x) < w / 2 && Math.abs(p.y - c.r.y) < h / 2)) c.cost += 25;
  });
  return out.sort((a, b) => a.cost - b.cost);
}

// Gives every label a place, those with the fewest to choose from first, and
// answers the edges whose labels got none.
function placeLabels(edges, nodes) {
  const labelled = edges.filter(e => e.text);
  const heads = edges.map(e => headOf(e.line));
  const curves = edges.map(e => ({ e, pts: TS.map(t => pointOn(e.line, t)) }));
  const places = new Map(labelled.map(e => [e, placesFor(e, nodes, heads, curves)]));
  const stuck = labelled.filter(e => !places.get(e).length);
  if (stuck.length) return stuck;
  let order = [...labelled].sort((a, b) => places.get(a).length - places.get(b).length), missed = [];
  for (let turn = 0; turn < 6; turn++) {
    const taken = []; missed = [];
    order.forEach(e => {
      const c = places.get(e).find(c => !taken.some(o => overlap(c.r, o, 2)));
      if (c) { taken.push(c.r); e.at = c.r; } else { e.at = null; missed.push(e); }
    });
    if (!missed.length) return [];
    order = [...missed, ...order.filter(e => !missed.includes(e))];
  }
  return missed;
}

// Lays the graph out in place. A node gets its x, y, w, h and lines, and an
// edge its line, and with a label, its text ({lines, w, h}) and the place it
// has, at. `measure` is a text's width, given its size and weight.
export function layout(graph, maxCols, measure = roughly) {
  const { nodes } = graph, N = new Map(nodes.map(n => [n.id, n]));
  const edges = graph.edges.filter(e => N.has(e.from) && N.has(e.to));
  nodes.forEach(n => {
    n.lines = wrap(n.label, NW - PAD * 2, s => measure(s, FS, n.kind === 'force' ? 800 : 600));
    n.w = NW; n.h = n.lines.length * LH + PAD * 2;
  });
  edges.forEach(e => {
    e.at = e.text = null;
    if (!e.label) return;
    const width = s => measure(s, LABEL_FS, 400), lines = wrap(e.label, LABEL_W, width);
    e.text = { lines, w: Math.max(...lines.map(width)) + 12, h: lines.length * LABEL_LH + 4 };
  });
  if (!nodes.length) return { nodes, edges };
  const column = bandsOf(rowsOf(nodes, edges, N, maxCols)), { gaps } = column;
  for (let i = 0; i < TRIES; i++) {
    stack(column); route(edges, N, gaps);
    const missed = placeLabels(edges, nodes);
    if (!missed.length) break;
    // open the tightest gap each of them crosses, once
    const open = new Set(missed.map(e => {
      const a = N.get(e.from).band, b = N.get(e.to).band, lo = Math.min(a, b) + 1, hi = Math.max(a, b, lo);
      let g = lo; for (let k = lo; k <= hi; k++) if (gaps[k] < gaps[g]) g = k;
      return g;
    }));
    if (i < TRIES - 1) open.forEach(g => { gaps[g] += GROW; });
  }
  return { nodes, edges };
}
