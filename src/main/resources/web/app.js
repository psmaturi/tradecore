'use strict';

// ------------------------------------------------------------------ formatting

const INR = new Intl.NumberFormat('en-IN', { minimumFractionDigits: 2, maximumFractionDigits: 2 });
const INT = new Intl.NumberFormat('en-IN', { maximumFractionDigits: 0 });
const px = (paise) => INR.format(paise / 100);
const num = (n) => INT.format(n);
const css = (name) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

function fmtNanos(ns) {
  if (ns == null || ns < 0) return '–';
  if (ns < 1000) return ns + ' ns';
  if (ns < 1e6) return (ns / 1e3).toFixed(ns < 1e4 ? 1 : 0) + ' µs';
  return (ns / 1e6).toFixed(1) + ' ms';
}

function clock(ms) {
  const d = new Date(ms);
  return d.toLocaleTimeString('en-GB', { hour12: false });
}

// ------------------------------------------------------------------ state

const LEVELS = 10;
const WINDOW_SECONDS = 120;

const state = {
  symbols: [],
  sym: null,
  books: {},
  candles: {},
  trades: [],          // newest last, all symbols
  hits: new Set(),     // prices that just traded on the selected symbol
  mine: new Map(),     // orderId -> my order
  pending: new Map(),  // clientId -> draft, until ACK/REJECT
  cancelling: new Set(),
  dirty: true,
};

const cidPrefix = 'w' + Math.random().toString(36).slice(2, 6);
let cidSeq = 0;

const $ = (id) => document.getElementById(id);

// ------------------------------------------------------------------ stream

let stream = null;

function connect() {
  const es = new EventSource('/api/stream');
  stream = es;
  const conn = $('conn');
  es.onopen = () => { conn.className = 'conn live'; $('conn-text').textContent = 'Live'; };
  es.onerror = () => { conn.className = 'conn down'; $('conn-text').textContent = 'Reconnecting'; };

  es.addEventListener('init', (e) => {
    const d = JSON.parse(e.data);
    state.symbols = d.symbols;
    state.candles = d.candles;
    state.books = d.books || {};
    state.dirty = true;
    buildSymbolTabs();
    if (!state.sym) selectSymbol(location.hash.slice(1).toUpperCase() || d.symbols[0]);
    if (d.stats && d.stats.ordersPerSec != null) renderStats(d.stats);
  });

  es.addEventListener('book', (e) => { state.books = JSON.parse(e.data); state.dirty = true; });

  es.addEventListener('trades', (e) => {
    const batch = JSON.parse(e.data);
    for (const t of batch) {
      state.trades.push(t);
      if (t.s === state.sym) state.hits.add(t.p);
    }
    if (state.trades.length > 400) state.trades.splice(0, state.trades.length - 400);
    state.dirty = true;
  });

  es.addEventListener('candles', (e) => {
    const latest = JSON.parse(e.data);
    for (const [s, c] of Object.entries(latest)) {
      const list = state.candles[s] || (state.candles[s] = []);
      if (list.length && list[list.length - 1][0] === c[0]) list[list.length - 1] = c;
      else list.push(c);
      if (list.length > WINDOW_SECONDS) list.shift();
    }
    state.dirty = true;
  });

  es.addEventListener('reports', (e) => JSON.parse(e.data).forEach(onReport));
  es.addEventListener('stats', (e) => renderStats(JSON.parse(e.data)));
}

// ------------------------------------------------------------------ symbols

function buildSymbolTabs() {
  const nav = $('symbols');
  nav.innerHTML = '';
  for (const s of state.symbols) {
    const b = document.createElement('button');
    b.type = 'button';
    b.dataset.sym = s;
    b.setAttribute('aria-pressed', String(s === state.sym));   // survives a reconnect
    b.innerHTML = `${s}<span class="sym-ltp"></span>`;
    b.addEventListener('click', () => selectSymbol(s));
    nav.appendChild(b);
  }
}

function selectSymbol(s) {
  if (!state.symbols.includes(s)) s = state.symbols[0];
  state.sym = s;
  state.hits.clear();
  history.replaceState(null, '', '#' + s);
  document.title = `${s} live order book | TradeCore`;
  document.querySelectorAll('.sym-name').forEach((el) => { el.textContent = s; });
  document.querySelectorAll('#symbols button').forEach((b) => b.setAttribute('aria-pressed', String(b.dataset.sym === s)));
  $('f-price').value = '';
  updateSubmitLabel();
  state.dirty = true;
}

// ------------------------------------------------------------------ ladder

function buildLadder() {
  for (const id of ['asks', 'bids']) {
    const body = $(id);
    for (let i = 0; i < LEVELS; i++) {
      const tr = document.createElement('tr');
      tr.className = 'level empty';
      tr.innerHTML = '<td><span></span></td><td><i class="bar"></i><span></span></td><td><span></span></td>';
      tr.addEventListener('click', () => {
        if (tr.dataset.price) {
          $('f-price').value = (Number(tr.dataset.price) / 100).toFixed(2);
          $('f-type').value = 'LIMIT';
          onTypeChange();
          $('f-qty').focus();
        }
      });
      body.appendChild(tr);
    }
  }
}

function renderLadder(book) {
  const asks = (book && book.asks) || [];
  const bids = (book && book.bids) || [];
  const shown = [...asks.slice(0, LEVELS), ...bids.slice(0, LEVELS)];
  const maxQty = Math.max(1, ...shown.map((l) => l[1]));

  const fill = (rows, levelAt) => {
    rows.forEach((tr, i) => {
      const lvl = levelAt(i);
      const cells = tr.children;
      if (!lvl) {
        tr.className = 'level empty';
        delete tr.dataset.price;
        cells[1].firstChild.style.width = '0';
        return;
      }
      const [price, qty, orders] = lvl;
      tr.dataset.price = price;
      tr.className = 'level' + (state.hits.has(price) ? ' hit' : '');
      cells[0].lastChild.textContent = px(price);
      cells[1].firstChild.style.width = (qty / maxQty * 100).toFixed(1) + '%';
      cells[1].lastChild.textContent = num(qty);
      cells[2].lastChild.textContent = orders;
    });
  };
  // Asks: worst at the top, best next to the spread. Bids: best first.
  fill([...$('asks').children], (i) => asks[LEVELS - 1 - i]);
  fill([...$('bids').children], (i) => bids[i]);

  if (state.hits.size) {
    // remove the class on the next frame so the row fades back (see CSS)
    requestAnimationFrame(() => setTimeout(() => {
      document.querySelectorAll('.book tr.hit').forEach((tr) => tr.classList.remove('hit'));
    }, 60));
    state.hits.clear();
  }

  $('ladder-ltp').textContent = book && book.ltp != null ? px(book.ltp) : '–';
  const spreadEl = $('spread-text');
  if (asks.length && bids.length) spreadEl.textContent = `Spread ₹${px(asks[0][0] - bids[0][0])}`;
  else if (!asks.length && !bids.length) spreadEl.textContent = 'No orders yet';
  else spreadEl.textContent = asks.length ? 'No buy orders' : 'No sell orders';
}

// ------------------------------------------------------------------ canvas helpers

function setupCanvas(canvas) {
  const dpr = window.devicePixelRatio || 1;
  const w = canvas.clientWidth, h = canvas.clientHeight;
  if (canvas.width !== Math.round(w * dpr) || canvas.height !== Math.round(h * dpr)) {
    canvas.width = Math.round(w * dpr);
    canvas.height = Math.round(h * dpr);
  }
  const ctx = canvas.getContext('2d');
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
  ctx.clearRect(0, 0, w, h);
  ctx.font = `13px ${css('--font')}`;
  return { ctx, w, h };
}

function niceTicks(min, max, count) {
  const span = max - min || 1;
  const step0 = span / count;
  const mag = Math.pow(10, Math.floor(Math.log10(step0)));
  const step = [1, 2, 2.5, 5, 10].map((m) => m * mag).find((s) => s >= step0);
  const ticks = [];
  for (let v = Math.ceil(min / step) * step; v <= max + 1e-9; v += step) ticks.push(v);
  return ticks;
}

function placeTip(tip, canvas, x, y, html) {
  tip.innerHTML = html;
  tip.hidden = false;
  const w = tip.offsetWidth, h = tip.offsetHeight;
  let left = x + 14, top = y - h - 10;
  if (left + w > canvas.clientWidth) left = x - w - 14;
  if (top < 0) top = y + 14;
  tip.style.left = left + 'px';
  tip.style.top = top + 'px';
}

// ------------------------------------------------------------------ candles

const hover = { candles: null, depth: null };

function renderCandles() {
  const canvas = $('candles');
  const { ctx, w, h } = setupCanvas(canvas);
  const list = state.candles[state.sym] || [];
  const nowSec = Math.floor(Date.now() / 1000);
  const from = nowSec - WINDOW_SECONDS + 1;
  const visible = list.filter((c) => c[0] >= from);
  const pad = { l: 8, r: 64, t: 10, b: 24 };
  const plotW = w - pad.l - pad.r, plotH = h - pad.t - pad.b;

  const ink = css('--ink'), muted = css('--muted'), grid = css('--grid'), rule = css('--rule');
  const buy = css('--buy'), sell = css('--sell');

  if (!visible.length) {
    ctx.fillStyle = muted;
    ctx.fillText('No trades in the last two minutes. Place an order or start the bots.', pad.l + 4, pad.t + 20);
    canvas.setAttribute('aria-label', `${state.sym} price chart: no trades yet`);
    updatePriceHead(null, null);
    return;
  }

  let lo = Math.min(...visible.map((c) => c[3]));
  let hi = Math.max(...visible.map((c) => c[2]));
  const margin = Math.max(5, (hi - lo) * 0.08);
  lo -= margin; hi += margin;
  const y = (p) => pad.t + (hi - p) / (hi - lo) * plotH;
  const slot = plotW / WINDOW_SECONDS;
  const x = (sec) => pad.l + (sec - from + 0.5) * slot;

  // recessive grid + right-hand price axis
  ctx.lineWidth = 1;
  ctx.textBaseline = 'middle';
  for (const t of niceTicks(lo / 100, hi / 100, 5)) {
    const yy = Math.round(y(t * 100)) + 0.5;
    ctx.strokeStyle = grid;
    ctx.beginPath(); ctx.moveTo(pad.l, yy); ctx.lineTo(pad.l + plotW, yy); ctx.stroke();
    ctx.fillStyle = muted;
    ctx.fillText(INR.format(t), pad.l + plotW + 8, yy);
  }
  // time axis: every 30 s
  ctx.textBaseline = 'top';
  ctx.textAlign = 'center';
  for (let s = from + ((30 - (from % 30)) % 30); s <= nowSec; s += 30) {
    ctx.fillStyle = muted;
    ctx.fillText(clock(s * 1000).slice(3), x(s), pad.t + plotH + 6);
  }
  ctx.textAlign = 'left';
  ctx.strokeStyle = rule;
  ctx.beginPath(); ctx.moveTo(pad.l, pad.t + plotH + 0.5); ctx.lineTo(pad.l + plotW, pad.t + plotH + 0.5); ctx.stroke();

  // candles: 1px wick, body with a surface gap between neighbours
  const bodyW = Math.max(2, Math.min(9, slot - 2));
  for (const [sec, o, hgh, low, c] of visible) {
    const color = c >= o ? buy : sell;
    const cx = Math.round(x(sec)) + 0.5;
    ctx.strokeStyle = color;
    ctx.beginPath(); ctx.moveTo(cx, y(hgh)); ctx.lineTo(cx, y(low)); ctx.stroke();
    const top = y(Math.max(o, c)), bottom = y(Math.min(o, c));
    ctx.fillStyle = color;
    ctx.fillRect(cx - bodyW / 2, top, bodyW, Math.max(1.5, bottom - top));
  }

  // last price line + label
  const last = visible[visible.length - 1][4];
  const ly = Math.round(y(last)) + 0.5;
  ctx.setLineDash([3, 3]);
  ctx.strokeStyle = ink;
  ctx.beginPath(); ctx.moveTo(pad.l, ly); ctx.lineTo(pad.l + plotW, ly); ctx.stroke();
  ctx.setLineDash([]);
  ctx.fillStyle = ink;
  ctx.fillRect(pad.l + plotW + 2, ly - 10, pad.r - 2, 20);
  ctx.fillStyle = css('--panel');
  ctx.textBaseline = 'middle';
  ctx.font = `600 13px ${css('--font')}`;
  ctx.fillText(px(last), pad.l + plotW + 7, ly);

  // hover: crosshair + tooltip on the nearest candle
  const tip = $('candles-tip');
  if (hover.candles) {
    const sec = from + Math.floor((hover.candles.x - pad.l) / slot);
    const c = visible.find((k) => k[0] === sec);
    if (c && hover.candles.x >= pad.l && hover.candles.x <= pad.l + plotW) {
      const cx = Math.round(x(sec)) + 0.5;
      ctx.strokeStyle = muted;
      ctx.beginPath(); ctx.moveTo(cx, pad.t); ctx.lineTo(cx, pad.t + plotH); ctx.stroke();
      const dir = c[4] >= c[1] ? 'Closed higher' : 'Closed lower';
      placeTip(tip, canvas, cx, hover.candles.y,
        `<b>${clock(sec * 1000)}</b> · ${dir}<br>` +
        `<span class="k">Open</span> ${px(c[1])} &nbsp;<span class="k">High</span> ${px(c[2])}<br>` +
        `<span class="k">Low</span> ${px(c[3])} &nbsp;<span class="k">Close</span> ${px(c[4])}<br>` +
        `<span class="k">Shares traded</span> ${num(c[5])}`);
    } else tip.hidden = true;
  } else tip.hidden = true;

  updatePriceHead(visible[0][1], last);
  canvas.setAttribute('aria-label',
    `${state.sym} price over the last two minutes: from ${px(visible[0][1])} to ${px(last)}, ` +
    `low ${px(Math.min(...visible.map((c) => c[3])))}, high ${px(Math.max(...visible.map((c) => c[2])))}`);
}

function updatePriceHead(first, last) {
  $('price-last').textContent = last == null ? '–' : '₹' + px(last);
  const ch = $('price-change');
  if (first == null || last == null || first === 0) { ch.textContent = ''; return; }
  const pct = (last - first) / first * 100;
  const arrow = pct > 0 ? '▲' : pct < 0 ? '▼' : '';
  ch.textContent = `${arrow} ${pct >= 0 ? '+' : ''}${pct.toFixed(2)}% in 2 min`;
}

// ------------------------------------------------------------------ depth

function renderDepth(book) {
  const canvas = $('depth');
  const { ctx, w, h } = setupCanvas(canvas);
  const bids = (book && book.bids) || [];
  const asks = (book && book.asks) || [];
  const pad = { l: 56, r: 12, t: 10, b: 24 };
  const plotW = w - pad.l - pad.r, plotH = h - pad.t - pad.b;
  const muted = css('--muted'), grid = css('--grid'), ink = css('--ink'), rule = css('--rule');
  const buy = css('--buy'), sell = css('--sell'), buyTint = css('--buy-tint'), sellTint = css('--sell-tint');

  if (!bids.length && !asks.length) {
    ctx.fillStyle = muted;
    ctx.fillText('The book is empty.', pad.l, pad.t + 20);
    $('depth-tip').hidden = true;
    return;
  }

  // cumulative quantity walking away from the spread
  const cum = (levels) => { let s = 0; return levels.map(([p, q]) => [p, (s += q)]); };
  const cb = cum(bids), ca = cum(asks);
  const prices = [...bids.map((l) => l[0]), ...asks.map((l) => l[0])];
  let lo = Math.min(...prices), hi = Math.max(...prices);
  const span = Math.max(10, hi - lo);
  lo -= span * 0.04; hi += span * 0.04;
  const maxCum = Math.max(1, cb.length ? cb[cb.length - 1][1] : 0, ca.length ? ca[ca.length - 1][1] : 0);
  const x = (p) => pad.l + (p - lo) / (hi - lo) * plotW;
  const y = (q) => pad.t + plotH - q / (maxCum * 1.08) * plotH;

  ctx.lineWidth = 1;
  ctx.textBaseline = 'middle';
  for (const t of niceTicks(0, maxCum * 1.08, 4)) {
    const yy = Math.round(y(t)) + 0.5;
    ctx.strokeStyle = grid;
    ctx.beginPath(); ctx.moveTo(pad.l, yy); ctx.lineTo(pad.l + plotW, yy); ctx.stroke();
    ctx.fillStyle = muted;
    ctx.textAlign = 'right';
    ctx.fillText(num(t), pad.l - 8, yy);
  }
  ctx.textAlign = 'center';
  ctx.textBaseline = 'top';
  for (const t of niceTicks(lo / 100, hi / 100, 5)) {
    ctx.fillStyle = muted;
    ctx.fillText(INR.format(t), x(t * 100), pad.t + plotH + 6);
  }
  ctx.textAlign = 'left';
  ctx.strokeStyle = rule;
  ctx.beginPath(); ctx.moveTo(pad.l, pad.t + plotH + 0.5); ctx.lineTo(pad.l + plotW, pad.t + plotH + 0.5); ctx.stroke();

  // step areas: tint fill + 2px line
  const steps = (points, toward) => {
    const path = [];
    let prevQ = 0;
    for (const [p, q] of points) {
      path.push([x(p), y(prevQ)], [x(p), y(q)]);
      prevQ = q;
    }
    if (points.length) path.push([toward, y(prevQ)]);
    return path;
  };
  const drawSide = (points, toward, line, tint) => {
    const path = steps(points, toward);
    if (!path.length) return;
    ctx.beginPath();
    ctx.moveTo(path[0][0], pad.t + plotH);
    path.forEach(([px_, py]) => ctx.lineTo(px_, py));
    ctx.lineTo(path[path.length - 1][0], pad.t + plotH);
    ctx.closePath();
    ctx.fillStyle = tint;
    ctx.fill();
    ctx.beginPath();
    path.forEach(([px_, py], i) => (i ? ctx.lineTo(px_, py) : ctx.moveTo(px_, py)));
    ctx.strokeStyle = line;
    ctx.lineWidth = 2;
    ctx.stroke();
    ctx.lineWidth = 1;
  };
  drawSide(cb, pad.l, buy, buyTint);
  drawSide(ca, pad.l + plotW, sell, sellTint);

  // direct labels in ink, next to each area
  ctx.fillStyle = ink;
  ctx.font = `600 13px ${css('--font')}`;
  ctx.textBaseline = 'top';
  if (cb.length) ctx.fillText('Buy orders', pad.l + 6, pad.t + 2);
  if (ca.length) { ctx.textAlign = 'right'; ctx.fillText('Sell orders', pad.l + plotW - 6, pad.t + 2); ctx.textAlign = 'left'; }

  // hover tooltip
  const tip = $('depth-tip');
  const hv = hover.depth;
  if (hv && hv.x >= pad.l && hv.x <= pad.l + plotW) {
    const price = lo + (hv.x - pad.l) / plotW * (hi - lo);
    const bestBid = bids.length ? bids[0][0] : -Infinity;
    const bestAsk = asks.length ? asks[0][0] : Infinity;
    let html = null;
    if (price <= bestBid) {
      const lvl = cb.filter(([p]) => p >= price).pop();
      if (lvl) html = `<b>Buy orders at ₹${px(lvl[0])} or higher</b><br>${num(lvl[1])} shares`;
    } else if (price >= bestAsk) {
      const lvl = ca.filter(([p]) => p <= price).pop();
      if (lvl) html = `<b>Sell orders at ₹${px(lvl[0])} or lower</b><br>${num(lvl[1])} shares`;
    } else {
      html = `<b>Inside the spread</b><br>No orders between ₹${px(bestBid)} and ₹${px(bestAsk)}`;
    }
    if (html) {
      ctx.strokeStyle = muted;
      ctx.beginPath(); ctx.moveTo(Math.round(hv.x) + 0.5, pad.t); ctx.lineTo(Math.round(hv.x) + 0.5, pad.t + plotH); ctx.stroke();
      placeTip(tip, canvas, hv.x, hv.y, html);
    } else tip.hidden = true;
  } else tip.hidden = true;

  canvas.setAttribute('aria-label',
    `${state.sym} market depth: ${num(cb.length ? cb[cb.length - 1][1] : 0)} shares bid across ${bids.length} prices, ` +
    `${num(ca.length ? ca[ca.length - 1][1] : 0)} shares offered across ${asks.length} prices`);
}

function trackHover(canvasId, key) {
  const c = $(canvasId);
  c.addEventListener('mousemove', (e) => {
    const r = c.getBoundingClientRect();
    hover[key] = { x: e.clientX - r.left, y: e.clientY - r.top };
    state.dirty = true;
  });
  c.addEventListener('mouseleave', () => { hover[key] = null; state.dirty = true; });
}

// ------------------------------------------------------------------ tape, tabs, stats

function renderTape() {
  const rows = [];
  for (let i = state.trades.length - 1; i >= 0 && rows.length < 18; i--) {
    const t = state.trades[i];
    if (t.s !== state.sym) continue;
    rows.push(`<tr><td>${clock(t.t)}</td><td>${px(t.p)}</td><td>${num(t.q)}</td>` +
      `<td class="side-${t.side}">${t.side === 'buy' ? 'Buyer' : 'Seller'}</td></tr>`);
  }
  $('trades').innerHTML = rows.length ? rows.join('')
    : '<tr><td colspan="4" class="empty">No trades yet for this symbol.</td></tr>';
}

function renderTabs() {
  document.querySelectorAll('#symbols button').forEach((b) => {
    const book = state.books[b.dataset.sym];
    b.querySelector('.sym-ltp').textContent = book && book.ltp != null ? px(book.ltp) : '';
  });
  // Price hint: the live last price of the selected symbol, never a made-up example.
  const book = state.books[state.sym];
  $('f-price').placeholder = book && book.ltp != null ? (book.ltp / 100).toFixed(2) : '';
}

function renderStats(s) {
  $('s-orders').textContent = num(s.ordersPerSec);
  $('s-trades').textContent = num(s.tradesPerSec);
  $('s-p99').textContent = fmtNanos(s.p99);
  $('s-total').textContent = num(s.totalCommands);
  if (s.shards != null) {
    const h = Math.floor(s.uptime / 3600), m = Math.floor(s.uptime / 60) % 60;
    $('engine-info').textContent =
      `${state.symbols.length} symbols on ${s.shards} engine threads · up ${h ? h + ' h ' : ''}${m} min`;
  }
}

// ------------------------------------------------------------------ order ticket

const REASONS = {
  INVALID_QUANTITY: 'Enter a number of shares above zero.',
  INVALID_PRICE: 'Enter a price above zero.',
  PRICE_NOT_ON_TICK: 'Prices move in steps of ₹0.05.',
  PRICE_OUTSIDE_BAND: 'That price is more than 10% away from the last trade.',
  MAX_QUANTITY_EXCEEDED: 'That is more shares than one order allows.',
  DUPLICATE_CLIENT_ORDER_ID: 'That order was already sent.',
  UNKNOWN_SYMBOL: 'That symbol is not traded here.',
  UNKNOWN_ORDER: 'That order is already filled or cancelled.',
  INVALID_TRIGGER_PRICE: 'Enter a valid trigger price.',
  MODIFY_NOT_ALLOWED: 'This order cannot be changed.',
};

const CANCEL_TEXT = {
  REQUESTED: 'Cancelled',
  IOC_REMAINDER: 'Rest cancelled',
  FOK_NOT_FILLABLE: 'Not filled: not enough shares',
  NO_LIQUIDITY: 'Rest cancelled: no one to trade with',
};

function formSide() {
  return document.querySelector('input[name="side"]:checked').value;
}

function updateSubmitLabel() {
  const side = formSide();
  const btn = $('f-submit');
  const qty = $('f-qty').value.trim() || '0';
  const type = $('f-type').value;
  const price = $('f-price').value.trim();
  const verb = side === 'BUY' ? 'Buy' : 'Sell';
  btn.className = 'submit ' + (side === 'BUY' ? 'buy' : 'sell');
  btn.textContent = type === 'MARKET'
    ? `${verb} ${qty} ${state.sym || ''} at market`
    : `${verb} ${qty} ${state.sym || ''}${price ? ' at ₹' + price : ''}`;
}

function onTypeChange() {
  const market = $('f-type').value === 'MARKET';
  $('f-price').disabled = market;
  const gtc = $('f-tif').querySelector('option[value="GTC"]');
  gtc.disabled = market;
  if (market && $('f-tif').value === 'GTC') $('f-tif').value = 'IOC';
  updateSubmitLabel();
}

function feedback(text, isError) {
  const el = $('feedback');
  el.textContent = text;
  el.className = 'feedback' + (isError ? ' error' : '');
}

async function post(line) {
  let res;
  try {
    res = await fetch('/api/order', { method: 'POST', body: line });
  } catch (networkError) {
    throw new Error('Could not reach the exchange. Check that the server is running, then try again.');
  }
  if (!res.ok) throw new Error(await res.text());
}

/** If the exchange never answers an order, say so instead of showing "Sending…" forever. */
function expectAnswer(cid) {
  setTimeout(() => {
    if (state.pending.delete(cid)) {
      feedback('No answer from the exchange for that order. Check "Your orders" before sending it again.', true);
    }
  }, 5000);
}

async function submitOrder(e) {
  e.preventDefault();
  const side = formSide();
  const type = $('f-type').value;
  const tif = $('f-tif').value;
  const qtyText = $('f-qty').value.trim();
  const priceText = $('f-price').value.trim();
  $('f-qty').removeAttribute('aria-invalid');
  $('f-price').removeAttribute('aria-invalid');

  if (!/^\d+$/.test(qtyText) || Number(qtyText) <= 0) {
    $('f-qty').setAttribute('aria-invalid', 'true');
    feedback('Enter a whole number of shares above zero.', true);
    return;
  }
  let priceField = '-';
  if (type === 'LIMIT') {
    const p = Number(priceText);
    if (!priceText || !isFinite(p) || p <= 0) {
      $('f-price').setAttribute('aria-invalid', 'true');
      feedback('Enter a price, or click a price in the order book.', true);
      return;
    }
    if (Math.round(p * 100) % 5 !== 0 || Math.abs(p * 100 - Math.round(p * 100)) > 1e-6) {
      $('f-price').setAttribute('aria-invalid', 'true');
      feedback('Prices move in steps of ₹0.05.', true);
      return;
    }
    priceField = p.toFixed(2);
  }
  const cid = `${cidPrefix}-${++cidSeq}`;
  state.pending.set(cid, { side, sym: state.sym, qty: Number(qtyText), price: priceField });
  feedback('Sending…');
  try {
    await post(`NEW ${cid} ${state.sym} ${side} ${type} ${priceField} ${qtyText} ${tif}`);
    expectAnswer(cid);
  } catch (err) {
    state.pending.delete(cid);
    feedback('Order not sent. ' + err.message, true);
  }
}

async function cancelOrder(id) {
  state.cancelling.add(id);
  renderMine();
  try {
    await post('CANCEL ' + id);
  } catch (err) {
    state.cancelling.delete(id);
    feedback(`Order ${id} not cancelled. ` + err.message, true);
    renderMine();
  }
}

// ------------------------------------------------------------------ execution reports

function kv(line) {
  const out = {};
  for (const tok of line.split(' ')) {
    const i = tok.indexOf('=');
    if (i > 0) out[tok.slice(0, i)] = tok.slice(i + 1);
  }
  return out;
}

function onReport(line) {
  const kind = line.split(' ')[0];
  const f = kv(line);
  const id = f.id ? Number(f.id) : null;
  const o = id != null ? state.mine.get(id) : null;
  switch (kind) {
    case 'ACK': {
      const draft = state.pending.get(f.cid);
      if (!draft) return;
      state.pending.delete(f.cid);
      state.mine.set(id, { id, ...draft, remaining: draft.qty, filled: 0, status: 'Open', open: true, at: Date.now() });
      feedback(`Order ${id} accepted.`);
      break;
    }
    case 'REJECT': {
      const why = REASONS[f.reason] || f.reason;
      if (f.cid && state.pending.has(f.cid)) {
        state.pending.delete(f.cid);
        feedback('Order rejected. ' + why, true);
      } else if (id != null) {
        state.cancelling.delete(id);
        feedback(`Could not cancel order ${id}. ${why}`, true);
      }
      break;
    }
    case 'FILL':
    case 'PARTIAL_FILL': {
      if (!o) return;
      const qty = Number(f.qty);
      o.filled += qty;
      o.remaining = Number(f.remaining);
      if (o.remaining === 0) { o.open = false; o.status = 'Filled'; }
      else o.status = `${num(o.filled)} of ${num(o.qty)} filled`;
      feedback(`Order ${id}: ${o.side === 'BUY' ? 'bought' : 'sold'} ${num(qty)} at ₹${f.price}.`);
      break;
    }
    case 'CANCELLED': {
      if (!o) return;
      o.open = false;
      o.status = CANCEL_TEXT[f.reason] || 'Cancelled';
      state.cancelling.delete(id);
      if (f.reason !== 'REQUESTED') feedback(`Order ${id}: ${o.status.toLowerCase()}.`);
      break;
    }
    default:
      return;
  }
  renderMine();
}

function renderMine() {
  const list = [...state.mine.values()].sort((a, b) => b.at - a.at).slice(0, 8);
  $('my-empty').hidden = list.length > 0;
  $('my-orders').innerHTML = list.map((o) => {
    const action = o.open
      ? (state.cancelling.has(o.id) ? '<span class="status">Cancelling…</span>'
        : `<button type="button" data-cancel="${o.id}">Cancel</button>`)
      : '';
    const price = o.price === '-' ? 'market' : '₹' + o.price;
    return `<li class="${o.open ? '' : 'done'}">` +
      `<span class="tag ${o.side === 'BUY' ? 'buy' : 'sell'}">${o.side === 'BUY' ? 'Buy' : 'Sell'}</span>` +
      `<span>${num(o.qty)} ${o.sym} at ${price}<br><span class="status">${o.status}</span></span>` +
      `${action}</li>`;
  }).join('');
}

// ------------------------------------------------------------------ main loop

function frame() {
  if (state.dirty && state.sym) {
    state.dirty = false;
    const book = state.books[state.sym];
    renderLadder(book);
    renderCandles();
    renderDepth(book);
    renderTape();
    renderTabs();
  }
  requestAnimationFrame(frame);
}

function init() {
  buildLadder();
  trackHover('candles', 'candles');
  trackHover('depth', 'depth');
  $('ticket').addEventListener('submit', submitOrder);
  $('f-type').addEventListener('change', onTypeChange);
  ['f-qty', 'f-price'].forEach((id) => $(id).addEventListener('input', updateSubmitLabel));
  document.querySelectorAll('input[name="side"]').forEach((r) => r.addEventListener('change', updateSubmitLabel));
  $('my-orders').addEventListener('click', (e) => {
    const b = e.target.closest('button[data-cancel]');
    if (b) cancelOrder(Number(b.dataset.cancel));
  });
  window.addEventListener('resize', () => { state.dirty = true; });
  setInterval(() => { state.dirty = true; }, 1000);   // keep the time axis moving when quiet
  $('year').textContent = new Date().getFullYear();
  // Hidden tab: drop the stream (the browser already pauses drawing); reconnect on return.
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) {
      if (stream) { stream.close(); stream = null; }
    } else if (!stream) {
      connect();
    }
  });
  connect();
  requestAnimationFrame(frame);
}

init();
