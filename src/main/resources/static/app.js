'use strict';

/* Pluggis – föräldravy. Inga beroenden, inget byggsteg. */

// ---------- Hjälpare ----------

const store = {
  get(key, fallback) {
    try { const v = localStorage.getItem(key); return v === null ? fallback : v; } catch { return fallback; }
  },
  set(key, value) {
    try { localStorage.setItem(key, value); } catch { /* privat läge e.d. */ }
  },
};

const state = {
  deviceId: store.get('lc.device', 'tab5-1'),
  // Tab5-hårdvaran är dold tills den används på riktigt (Inställningar → Tab5)
  showTab5: store.get('lc.showTab5', '') === '1',
  studentId: store.get('lc.student', ''),
  students: [],
  homework: [],
  openHomeworkId: null,
  openDeckId: null,
  ws: null,
  speak: store.get('lc.speak', '1') === '1',
};

const $ = (sel, root = document) => root.querySelector(sel);

// replaceChildren/append skriver ut null och false som text ("null") – hoppa över tomma delar
for (const fn of ['replaceChildren', 'append', 'prepend']) {
  const orig = Element.prototype[fn];
  Element.prototype[fn] = function (...kids) { return orig.apply(this, kids.flat(Infinity).filter(k => k !== null && k !== undefined && k !== false)); };
}

/** Skapar element säkert (text sätts som text, aldrig som HTML). */
function h(tag, attrs = {}, ...children) {
  const el = document.createElement(tag);
  for (const [k, v] of Object.entries(attrs || {})) {
    if (v === null || v === undefined || v === false) continue;
    if (k.startsWith('on') && typeof v === 'function') el.addEventListener(k.slice(2), v);
    else if (k === 'class') el.className = v;
    else if (k === 'value') el.value = v;
    else if (k === 'checked') el.checked = !!v;
    else el.setAttribute(k, v === true ? '' : v);
  }
  for (const c of children.flat(Infinity)) {
    if (c === null || c === undefined || c === false) continue;
    el.append(c instanceof Node ? c : document.createTextNode(String(c)));
  }
  return el;
}

function toast(message, isError = false) {
  const t = h('div', { class: 'toast' + (isError ? ' error' : '') }, message);
  $('#toasts').append(t);
  setTimeout(() => t.remove(), isError ? 6000 : 3000);
}

async function api(path, { method = 'GET', body, form, raw } = {}) {
  const headers = {};
  if (state.studentId) headers['X-Pluggis-Student'] = state.studentId;
  let payload;
  if (form) payload = form;
  else if (body !== undefined) {
    headers['Content-Type'] = typeof body === 'string' ? 'text/plain' : 'application/json';
    payload = typeof body === 'string' ? body : JSON.stringify(body);
  }
  const res = await fetch(path, { method, headers, body: payload });
  if (res.status === 401) {
    requireLogin();
    throw new Error('401');
  }
  if (raw) return res;
  if (res.status === 204) return null;
  const type = res.headers.get('content-type') || '';
  const data = type.includes('json') ? await res.json() : await res.text();
  if (!res.ok) {
    const msg = (data && data.error) || (typeof data === 'string' && data) || res.statusText;
    throw new Error(msg);
  }
  return data;
}

/** Kör en åtgärd med felhantering och valfri knapp som visar att något händer. */
async function run(fn, button, okMessage) {
  const label = button ? button.textContent : null;
  if (button) { button.disabled = true; button.replaceChildren(h('span', { class: 'spinner' }), ' ', label); }
  try {
    const result = await fn();
    if (okMessage) toast(okMessage);
    return result;
  } catch (e) {
    if (e.message !== '401') toast(e.message || 'Något gick fel', true);
    return undefined;
  } finally {
    if (button) { button.disabled = false; button.textContent = label; }
  }
}

const SV_DAY = new Intl.DateTimeFormat(I18N.locale(), { weekday: 'short', day: 'numeric', month: 'numeric' });
const SV_LONG = new Intl.DateTimeFormat(I18N.locale(), { weekday: 'long', day: 'numeric', month: 'long' });

function parseDay(iso) {
  if (!iso) return null;
  const [y, m, d] = iso.split('-').map(Number);
  return new Date(y, m - 1, d);
}
function fmtDay(iso) { const d = parseDay(iso); return d ? SV_DAY.format(d) : '–'; }
function fmtLong(iso) { const d = parseDay(iso); return d ? SV_LONG.format(d) : '–'; }
function todayIso() {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`;
}
function daysUntil(iso) {
  const d = parseDay(iso);
  if (!d) return null;
  const t = parseDay(todayIso());
  return Math.round((d - t) / 86400000);
}
function relDays(iso) {
  const n = daysUntil(iso);
  if (n === null) return '';
  if (n === 0) return I18N.t('idag');
  if (n === 1) return I18N.t('imorgon');
  if (n < 0) return I18N.t(`${-n} dagar sedan`);
  return I18N.t(`om ${n} dagar`);   // står inne i längre texter, så översätts här
}
function kr(v) {
  const n = Number(v || 0);
  return n.toLocaleString('sv-SE', { minimumFractionDigits: 0, maximumFractionDigits: 2 }) + ' kr';
}
function lines(text) { return (text || '').split('\n').map(s => s.trim()).filter(Boolean); }
function kindTag(kind) {
  if (kind === 'TEST') return h('span', { class: 'tag test' }, 'Prov');
  if (kind === 'OTHER') return h('span', { class: 'tag other' }, 'Annat');
  return h('span', { class: 'tag' }, 'Läxa');
}
const enc = encodeURIComponent;
const FILE_ACCEPT = 'image/*,.pdf,.docx,.pptx,.txt,.md,application/pdf,application/vnd.openxmlformats-officedocument.wordprocessingml.document,application/vnd.openxmlformats-officedocument.presentationml.presentation';
const MAX_FILES = 10;

/** Förminskar foton (max 2000 px, JPEG) innan uppladdning – snabbare och inom Claudes gränser. */
async function shrinkImage(file) {
  if (!file.type || !file.type.startsWith('image/') || file.type === 'image/gif') return file;
  try {
    const url = URL.createObjectURL(file);
    const img = await new Promise((ok, fail) => { const i = new Image(); i.onload = () => ok(i); i.onerror = fail; i.src = url; });
    URL.revokeObjectURL(url);
    const max = 2000;
    const scale = Math.min(1, max / Math.max(img.naturalWidth, img.naturalHeight));
    if (scale === 1 && file.size < 1_500_000) return file;
    const c = document.createElement('canvas');
    c.width = Math.round(img.naturalWidth * scale); c.height = Math.round(img.naturalHeight * scale);
    c.getContext('2d').drawImage(img, 0, 0, c.width, c.height);
    const blob = await new Promise(ok => c.toBlob(ok, 'image/jpeg', 0.85));
    if (!blob) return file;
    return new File([blob], file.name.replace(/\.[^.]+$/, '') + '.jpg', { type: 'image/jpeg' });
  } catch {
    return file;
  }
}

/** FormData med alla filer (foton förminskade). */
async function filesForm(files) {
  const fd = new FormData();
  for (const f of files.slice(0, MAX_FILES)) {
    const small = await shrinkImage(f);
    fd.append('file', small, small.name || f.name);
  }
  return fd;
}

/** Bild bakom inloggningen: hämta som blob. */
async function authImage(path) {
  const res = await api(path, { raw: true });
  if (!res.ok) throw new Error(String(res.status));
  return URL.createObjectURL(await res.blob());
}

async function loadHomework(all = true) {
  state.homework = await api(`/api/homework?openOnly=${!all}`);
  return state.homework;
}
function homeworkTitle(id) {
  const hw = state.homework.find(x => x.id === id);
  return hw ? hw.title : `Läxa ${id}`;
}

// ---------- Diagram ----------

function barChart(series, labels, { height = 160, colors = ['bar', 'bar2'], unit = '', values = labels.length <= 16 } = {}) {
  const ns = 'http://www.w3.org/2000/svg';
  const w = 600, pad = 22, n = labels.length;
  const max = Math.max(1, ...series.flat());
  const top = values ? 16 : 0;   // plats för siffran ovanför den högsta stapeln
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', `0 0 ${w} ${height + pad}`);
  svg.setAttribute('role', 'img');
  const slot = (w - 10) / n;
  const bw = Math.max(3, (slot - 6) / series.length);
  series.forEach((vals, si) => {
    vals.forEach((v, i) => {
      const bh = Math.round((v / max) * (height - 14 - top));
      const r = document.createElementNS(ns, 'rect');
      r.setAttribute('x', 5 + i * slot + 3 + si * bw);
      r.setAttribute('y', height - bh);
      r.setAttribute('width', bw - 1);
      r.setAttribute('height', Math.max(bh, v > 0 ? 2 : 0));
      r.setAttribute('rx', 2);
      r.setAttribute('class', colors[si]);
      const title = document.createElementNS(ns, 'title');
      title.textContent = `${labels[i]}: ${v}${unit}`;
      r.append(title);
      svg.append(r);
      // Siffran syns direkt (hovringstexten syns inte på mobil och surfplatta)
      if (values && v > 0) {
        const t = document.createElementNS(ns, 'text');
        t.setAttribute('x', 5 + i * slot + 3 + si * bw + (bw - 1) / 2);
        t.setAttribute('y', height - Math.max(bh, 2) - 4);
        t.setAttribute('text-anchor', 'middle');
        t.setAttribute('class', 'val');
        t.textContent = Number.isInteger(v) ? v : v.toFixed(1);
        svg.append(t);
      }
    });
  });
  labels.forEach((l, i) => {
    if (n > 16 && i % 2) return;
    const t = document.createElementNS(ns, 'text');
    t.setAttribute('x', 5 + i * slot + slot / 2);
    t.setAttribute('y', height + 14);
    t.setAttribute('text-anchor', 'middle');
    t.setAttribute('class', 'axis');
    t.textContent = l;
    svg.append(t);
  });
  return h('div', { class: 'chart' }, svg);
}

// ---------- Vyer ----------

const views = {};

views.oversikt = async (main) => {
  main.append(h('div', { style: 'display:flex;align-items:center;gap:10px' }, h('h1', { style: 'flex:1' }, 'Översikt'),
    h('a', { class: 'btn small', href: '#elev/rapport' }, '📄 Veckorapport')));
  // Två flikar: Nu (det som behöver göras) och Statistik (frågor per läxa, passen, diagram)
  const tab = state.sub === 'statistik' ? 'statistik' : 'nu';
  const nu = h('div'), stat = h('div');
  main.append(subnav('oversikt', [['nu', 'Nu'], ['statistik', 'Statistik']], tab), tab === 'nu' ? nu : stat);
  const [week, stats, today, student] = await Promise.all([
    api(`/api/devices/${enc(state.deviceId)}/rewards`),
    api(`/api/devices/${enc(state.deviceId)}/stats?days=14`),
    api('/api/plan/today'),
    api('/api/student').catch(() => ({})),
    loadHomework(false),
  ]);
  const pointsOn = student.pointsEnabled !== false;
  // Ingen Claude-nyckel än: inget fungerar förrän den finns – säg det först, med länk till guiden
  api('/api/family').then(f => {
    if (!f.claudeKey && !f.envClaude && !(isOwner() && f.owner)) {
      main.insertBefore(h('div', { class: 'who-bar', style: 'border-color:var(--gold)' }, '🔑 ',
        h('strong', {}, 'Lägg in er Claude-nyckel'), h('span', { class: 'item-meta' }, ' – utan den kan Pluggis inte svara, göra planer eller frågor. '),
        h('a', { href: '#guide/claude' }, 'Så gör du ›')), main.children[1] || null);
    }
  }).catch(() => {});
  // Claude-abonnemanget nära eller vid gränsen: syns först på översikten (bara ägaren har abonnemanget)
  if (isOwner()) api('/api/claude').then(st => {
    const sub = st.subscription || {};
    if (st.mode !== 'api' && (sub.reached || sub.near)) {
      const box = subscriptionBox(st, () => route());
      const link = h('a', { href: '#system/kostnad', style: 'margin-left:6px' }, 'Claude och kostnad ›');
      main.insertBefore(h('div', {}, box.firstChild, link), main.children[1] || null);
    }
  }).catch(() => {});

  // --- Behöver dig: sådant som väntar på en förälder
  const open = state.homework.filter(x => x.status === 'OPEN' && x.kind !== 'OTHER');
  const missingContent = open.filter(x => !x.description && !(x.steps || []).length);
  const overdue = today.filter(t => t.overdue && !(t.item || t).done);
  const needs = [];
  for (const x of missingContent) {
    needs.push(h('div', { class: 'check' }, kindTag(x.kind),
      h('div', { class: 'grow' }, h('div', { class: 'task' }, x.title),
        h('div', { class: 'item-meta' }, [x.subject, x.dueDate ? relDays(x.dueDate) : null, 'vad som ingår saknas – ingen plan än'].filter(Boolean).flatMap((t, i) => i ? [' · ', t] : [t]))),
      h('button', { class: 'small primary', onclick: () => { state.openHomeworkId = x.id; location.hash = '#laxor'; } }, 'Fyll i')));
  }
  // Fotade sidor utan sidnummer: "Läs s. 40–45" i planen hittar dem inte
  const missingPages = await api('/api/homework/missing-pages').catch(() => ({}));
  for (const x of open.filter(y => missingPages[y.id])) {
    needs.push(h('div', { class: 'check' }, h('span', { class: 'tag late' }, 'sidnr'),
      h('div', { class: 'grow' }, h('div', { class: 'task' }, x.title),
        h('div', { class: 'item-meta' }, `${missingPages[x.id]} ${missingPages[x.id] === 1 ? 'sida saknar sidnummer' : 'sidor saknar sidnummer'}`, ' · ', 'uppläsningen hittar inte rätt sidor')),
      h('button', { class: 'small', onclick: () => { state.openHomeworkId = x.id; state.openHomeworkTab = 'material'; location.hash = '#laxor'; } }, 'Fixa')));
  }
  if (overdue.length) {
    needs.push(h('div', { class: 'check' }, h('span', { class: 'tag late' }, 'efter'),
      h('div', { class: 'grow' }, h('div', { class: 'task' }, `${overdue.length} ${overdue.length === 1 ? 'moment ligger' : 'moment ligger'} efter i planen`),
        h('div', { class: 'item-meta' }, 'Flytta till en annan dag, eller planera om.')),
      h('button', { class: 'small', onclick: () => { location.hash = '#plan'; } }, 'Till planen')));
  }
  // --- Hur går det? En mening överst, och ett kort per kommande prov
  const tests = open.filter(x => x.kind === 'TEST' && x.dueDate && daysUntil(x.dueDate) >= 0 && daysUntil(x.dueDate) <= 21)
    .sort((a, b) => a.dueDate.localeCompare(b.dueDate));
  if (needs.length) nu.append(h('section', { class: 'panel needs', style: 'margin-bottom:16px' }, h('h2', {}, 'Behöver dig'), needs));
  const testBox = h('div', { class: 'test-cards' });
  if (tests.length) nu.append(h('h2', { class: 'section-head' }, 'Kommande prov'), testBox);
  const statsByHw = new Map();
  let progressByHw = new Map();
  const drawTests = () => {
    testBox.replaceChildren(...tests.map(x => {
      const p = progressByHw.get(x.id), st = statsByHw.get(x.id), d = daysUntil(x.dueDate);
      const color = subjectColor(x.subject, x.title);
      return h('section', { class: 'panel test-card', style: `--c:${color}` },
        h('div', { class: 'test-card-head' },
          h('span', { class: 'test-ico' }, subjectIcon(x.subject, x.title)),
          h('div', { class: 'grow' }, h('div', { class: 'task' }, x.title),
            h('div', { class: 'item-meta' }, [x.subject, fmtLong(x.dueDate)].filter(Boolean).join(' · '))),
          h('div', { class: 'countdown' + (d <= 2 ? ' soon' : '') }, d === 0 ? 'idag' : d === 1 ? 'imorgon' : `om ${d} dagar`)),
        p ? h('div', {}, h('div', { class: 'progress' }, h('i', { style: `width:${p.percent}%` })),
          h('div', { class: 'item-meta' }, `Plan: ${p.doneItems} av ${p.totalItems} moment klara`, p.behind ? ` · ${p.behind} ligger efter` : ''))
          : h('div', { class: 'item-meta' }, !x.description && !(x.steps || []).length ? 'Vad som ingår saknas – ingen plan än' : 'Ingen plan än'),
        h('div', { class: 'test-card-stats' },
          st && st.total.questions ? pctTag(st.total) : h('span', { class: 'item-meta' }, 'Inga frågor besvarade än'),
          st && (st.hard || []).length ? h('button', { type: 'button', class: 'tag late tag-link', title: 'Visa frågorna',
            onclick: () => popup(x.title, hardList(st.hard)) }, `${st.hard.length} svåra just nu ›`) : null));
    }));
  };
  drawTests();
  api('/api/plan/progress').then(list => { progressByHw = new Map(list.map(p => [p.homeworkId, p])); drawTests(); }).catch(() => {});

  // --- Idag och kommande
  const upcoming = open
    .filter(x => x.kind !== 'TEST' && x.dueDate && daysUntil(x.dueDate) >= 0 && daysUntil(x.dueDate) <= 21)
    .sort((a, b) => a.dueDate.localeCompare(b.dueDate));
  nu.append(h('div', { class: 'grid cols-2', style: 'margin-top:16px' },
    h('section', { class: 'panel' }, h('h2', {}, 'Idag'), planChecklist(today, true, true)),
    h('section', { class: 'panel' }, h('h2', {}, tests.length ? 'Kommande läxor' : 'Kommande läxor och prov'),
      upcoming.length ? h('div', { class: 'list' }, upcoming.map(x => h('div', { class: 'check' },
        kindTag(x.kind),
        h('div', { style: 'flex:1' }, h('div', { class: 'task' }, x.title),
          h('div', { class: 'item-meta' }, [x.subject, `${fmtLong(x.dueDate)} · ${relDays(x.dueDate)}`].filter(Boolean).join(' · '))))))
        : h('div', { class: 'empty' }, 'Inget inom tre veckor.'))));

  // --- Frågor per läxa: hur många frågor och hur stor andel rätt (övningar och testprov), filtrerbart
  const perHw = h('section', { class: 'panel quiet', style: 'margin-top:16px' }, h('h2', {}, 'Frågor per läxa'), h('div', { class: 'empty' }, 'Laddar…'));
  stat.append(perHw);
  api(`/api/devices/${enc(state.deviceId)}/stats/homework`).then(rows => {
    rows.forEach(r => { if (r.homeworkId != null) statsByHw.set(r.homeworkId, r); });
    drawTests();
    homeworkStatsPanel(perHw, rows);
  }).catch(() => perHw.remove());

  // --- Senaste passen och övningarna (de senaste, eller en vald dag), och kurvor
  const recentPanel = recentByDay(stats.recent || []);
  // Kort etikett ("mån 16") så att 14 dagar får plats utan att gå in i varandra
  const labels = stats.perDay.map(d => new Date(d.day + 'T12:00').toLocaleDateString(I18N.locale(), { weekday: 'short', day: 'numeric' }).replace('.', ''));
  stat.append(h('div', { class: 'grid cols-2', style: 'margin-top:16px' },
    recentPanel,
    h('section', { class: 'panel quiet' }, h('h2', {}, 'Pluggminuter per dag'),
      h('div', { class: 'item-meta', style: 'margin:-4px 0 6px' }, stats.activeDays
        ? `${stats.totalMinutes} min på 14 dagar · i snitt ${Math.round(stats.totalMinutes / stats.activeDays)} min per pluggdag`
        : 'Inga pluggminuter de senaste 14 dagarna.'),
      barChart([stats.perDay.map(d => d.minutes)], labels, { unit: ' min' }),
      h('h2', { style: 'margin-top:18px' }, 'Besvarade frågor per dag'),
      h('div', { class: 'item-meta', style: 'margin:-4px 0 6px' }, stats.totalCardsReviewed
        ? `${stats.totalCardsReviewed} frågor på 14 dagar · ${stats.totalCardsCorrect} rätt (${Math.round(100 * stats.totalCardsCorrect / stats.totalCardsReviewed)} %)`
        : 'Inga besvarade frågor de senaste 14 dagarna.'),
      barChart([stats.perDay.map(d => d.cardsReviewed), stats.perDay.map(d => d.cardsCorrect)], labels, { colors: ['bar', 'bar-good'] }),
      h('div', { class: 'legend' }, h('span', {}, h('i', { style: 'background:var(--accent)' }), 'besvarade'),
        h('span', {}, h('i', { class: 'good' }), 'rätt')))));
};

/** Pass och övningar: de senaste, eller alla en vald dag (med dagens summa). */
/**
 * Slår ihop det som hör ihop (högst 20 min mellanrum, samma dag): övningar i följd blir en rad ("Övningar: Snabbquiz,
 * Lucktext"), lyssnande och pluggpass med samma namn blir en rad. Testprov visas alltid för sig.
 */
function mergeRecent(list) {
  const MS = 60000, GAP = 20 * MS;
  const cls = r => !r.practice ? 'pass' : /^Lyssnar/.test(r.task) ? 'listen' : /^(Testprov|Bokens frågor)/.test(r.task) ? 'exam' : 'ex';
  const sorted = list.slice().sort((a, b) => a.startedAt.localeCompare(b.startedAt));
  const out = [];
  for (const r of sorted) {
    const start = new Date(r.startedAt).getTime();
    const c = cls(r);
    const last = out[out.length - 1];
    if (last && c !== 'exam' && last.cls === c && (c === 'ex' || last.task === r.task)
        && new Date(last.startedAt).toDateString() === new Date(start).toDateString() && start - last.endMs <= GAP) {
      last.minutes += r.minutes || 0;
      last.endMs = Math.max(last.endMs, start + (r.minutes || 0) * MS);
      last.parts++;
      last.names.push(r.task);
    } else {
      out.push({ ...r, cls: c, minutes: r.minutes || 0, endMs: start + (r.minutes || 0) * MS, parts: 1, names: [r.task] });
    }
  }
  for (const r of out) {
    if (r.cls !== 'ex' || r.parts < 2) continue;
    const uniq = a => [...new Set(a)];
    const kinds = uniq(r.names.map(n => n.split(':')[0].trim()));
    const titles = uniq(r.names.map(n => n.includes(':') ? n.slice(n.indexOf(':') + 1).trim() : ''));
    r.task = `Övningar: ${kinds.join(', ')}` + (titles.length === 1 && titles[0] ? ` · ${titles[0]}` : '');
  }
  return out.reverse();   // senaste först
}

function recentByDay(raw) {
  const all = mergeRecent(raw);
  const dayKey = r => { const d = new Date(r.startedAt); return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`; };
  const days = {};
  for (const r of all) (days[dayKey(r)] = days[dayKey(r)] || []).push(r);
  const keys = Object.keys(days).sort().reverse();
  const dayName = k => new Date(k + 'T12:00').toLocaleDateString(I18N.locale(), { weekday: 'long', day: 'numeric', month: 'numeric' });
  const sum = list => list.reduce((n, r) => n + (r.minutes || 0), 0);
  const sel = h('select', { class: 'hw-filter' }, h('option', { value: '' }, 'Senaste'),
    keys.map(k => h('option', { value: k }, `${dayName(k)} · ${days[k].length} st · ${sum(days[k])} min`)));
  const body = h('div');
  const row = (r, withDay) => {
    const when = new Date(r.startedAt);
    const hm = d => d.toLocaleTimeString(I18N.locale(), { hour: '2-digit', minute: '2-digit' });
    const time = r.parts > 1 ? `${hm(when)}–${hm(new Date(r.endMs))} · ${r.parts} delar` : hm(when);
    return h('div', { class: 'check' },
      h('div', { class: 'grow' }, h('div', { class: 'task' }, (r.task || '').replace(/^Övning:\s*/, '') || 'Pass'),
        h('div', { class: 'item-meta' }, withDay ? `${when.toLocaleDateString(I18N.locale(), { weekday: 'short', day: 'numeric', month: 'numeric' })} ${time}` : time)),
      h('span', { class: 'item-meta' }, `${r.minutes} min`));
  };
  const draw = () => {
    if (!all.length) { body.replaceChildren(h('div', { class: 'empty' }, 'Inget de senaste två veckorna.')); return; }
    if (!sel.value) {
      body.replaceChildren(h('div', { class: 'list' }, all.slice(0, 8).map(r => row(r, true))));
      return;
    }
    const list = days[sel.value].slice().sort((a, b) => a.startedAt.localeCompare(b.startedAt));
    body.replaceChildren(
      h('div', { class: 'item-meta', style: 'margin:2px 0 6px' }, `${list.length} pass och övningar · ${sum(list)} min`),
      h('div', { class: 'list' }, list.map(r => row(r, false))));
  };
  sel.onchange = draw;
  draw();
  return h('section', { class: 'panel recent quiet' },
    h('div', { style: 'display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin-bottom:6px' },
      h('h2', { style: 'flex:1;margin:0' }, 'Senaste passen och övningarna'), all.length ? sel : null), body);
}

function pctTag(c) {
  if (!c || !c.questions) return h('span', { class: 'item-meta' }, '–');
  const cls = c.percent >= 80 ? 'good' : c.percent >= 50 ? 'warn' : 'bad';
  return h('span', { class: 'pct ' + cls }, h('i', { style: `width:${c.percent}%` }), h('b', {}, `${c.percent} %`));
}

/** Svårt just nu: fel nyligen och inte rätt de två senaste gångerna. Kommer med i nya övningar och testprov tills det sitter. */
function hardList(hard) {
  if (!hard || !hard.length) return h('div', { class: 'item-meta', style: 'margin-top:14px' }, 'Svårt just nu: inget – allt som blivit fel sitter nu.');
  return h('div', { class: 'hard-list', style: 'margin-top:16px' },
    h('h3', { style: 'margin:0 0 4px' }, 'Svårt just nu'),
    h('div', { class: 'item-meta', style: 'margin-bottom:8px' },
      'Det här kommer med i nya snabbquiz, lucktexter och testprov tills det sitter (rätt två gånger i rad).'),
    h('table', {}, h('thead', {}, h('tr', {}, ['Fråga', 'Rätt svar', 'Fel', 'Rätt'].map(t => h('th', {}, t)))),
      h('tbody', {}, hard.map(x => h('tr', {}, h('td', {}, x.front), h('td', { class: 'item-meta' }, x.back || ''),
        h('td', {}, String(x.wrong)), h('td', {}, String(x.right)))))));
}

function homeworkStatsPanel(panel, rows) {
  const title = r => r.title || 'Utan läxa (egna kortlekar m.m.)';
  if (!rows.length) {
    panel.replaceChildren(h('h2', {}, 'Frågor per läxa'), h('div', { class: 'empty' }, 'Inga besvarade frågor än.'));
    return;
  }
  const sel = h('select', { class: 'hw-filter' }, h('option', { value: '' }, `Alla läxor (${rows.length})`),
    rows.map((r, i) => h('option', { value: String(i) }, [title(r), r.subject].filter(Boolean).join(' · '))));
  const body = h('div');
  const count = c => c.questions ? `${c.questions} st` : '–';
  const draw = () => {
    const pick = sel.value === '' ? rows : [rows[+sel.value]];
    if (pick.length === 1 && sel.value !== '') {
      // En läxa: siffrorna stort, uppdelat på övningar och testprov
      const r = pick[0];
      body.replaceChildren(
        h('div', { class: 'item-meta', style: 'margin:4px 0 10px' }, [r.kind ? (r.kind === 'TEST' ? 'Prov' : 'Läxa') : null, r.subject,
          r.dueDate ? fmtLong(r.dueDate) : null, r.status === 'DONE' ? 'klar' : null].filter(Boolean).join(' · ')),
        h('div', { class: 'grid cols-4' },
          kpi('Besvarade frågor', r.total.questions, `${r.total.correct} rätt`),
          kpi('Andel rätt', `${r.total.percent} %`, r.total.percent >= 80 ? 'sitter bra' : r.total.percent >= 50 ? 'på god väg' : 'behöver övas mer'),
          kpi('Övningar', count(r.practice), r.practice.questions ? `${r.practice.percent} % rätt` : 'inga än'),
          kpi('Testprov', count(r.exam), r.exam.questions ? `${r.exam.percent} % rätt` : 'inget än')),
        r.lastAt ? h('div', { class: 'item-meta', style: 'margin-top:8px' }, 'Senast: ' + new Date(r.lastAt).toLocaleDateString(I18N.locale(), { weekday: 'short', day: 'numeric', month: 'numeric' })) : null,
        hardList(r.hard));
      return;
    }
    // Mobilen: ett kort per läxa i stället för tabellen
    const cards = h('div', { class: 'hw-cards' }, pick.map(r => h('button', { type: 'button', class: 'hw-card', onclick: () => { sel.value = String(rows.indexOf(r)); draw(); } },
      h('div', { class: 'hw-card-head' }, r.kind ? kindTag(r.kind) : null, h('span', { class: 'task' }, title(r))),
      pctTag(r.total),
      h('div', { class: 'item-meta' }, [`${r.total.questions} frågor`, r.practice.questions ? `${r.practice.questions} övn` : null,
        r.exam.questions ? `${r.exam.questions} prov` : null, (r.hard || []).length ? `${r.hard.length} svåra` : null].filter(Boolean)
        .flatMap((t, i) => i ? [' · ', t] : [t])))));
    body.replaceChildren(cards, h('table', { class: 'hw-stats' },
      h('thead', {}, h('tr', {}, ['Läxa', 'Frågor', 'Rätt', 'Övningar', 'Testprov', 'Svårt just nu'].map(t => h('th', {}, t)))),
      h('tbody', {}, pick.map((r, i) => h('tr', { style: 'cursor:pointer', onclick: () => { sel.value = String(rows.indexOf(r)); draw(); } },
        h('td', {}, r.kind ? kindTag(r.kind) : null, ' ', h('span', { class: 'task' }, title(r)),
          r.subject ? h('div', { class: 'item-meta' }, r.subject) : null),
        h('td', {}, String(r.total.questions)),
        h('td', {}, pctTag(r.total)),
        h('td', {}, r.practice.questions ? `${r.practice.questions} · ${r.practice.percent} %` : '–'),
        h('td', {}, r.exam.questions ? `${r.exam.questions} · ${r.exam.percent} %` : '–'),
        h('td', {}, (r.hard || []).length ? h('button', { type: 'button', class: 'tag late tag-link', title: 'Visa frågorna',
          onclick: () => popup(title(r), hardList(r.hard)) }, `${r.hard.length} st ›`) : h('span', { class: 'item-meta' }, '–')))))));
  };
  sel.onchange = draw;
  panel.replaceChildren(h('div', { style: 'display:flex;align-items:center;gap:10px;flex-wrap:wrap' },
    h('h2', { style: 'flex:1;margin:0' }, 'Frågor per läxa'), sel), body);
  draw();
  // Från provkortet: visa läxan och rulla till "Svårt just nu"
  panel.showHard = (homeworkId) => {
    const i = rows.findIndex(r => r.homeworkId === homeworkId);
    if (i < 0) return;
    sel.value = String(i);
    draw();
    (body.querySelector('.hard-list') || panel).scrollIntoView({ behavior: 'smooth', block: 'start' });
  };
}

/** En ruta ovanpå sidan (stängs med ✕, Esc eller ett tryck utanför). */
function popup(title, content) {
  const close = () => { box.remove(); document.removeEventListener('keydown', onKey); };
  const onKey = (e) => { if (e.key === 'Escape') close(); };
  const box = h('div', { class: 'popup-back', onclick: (e) => { if (e.target === box) close(); } },
    h('div', { class: 'popup panel', role: 'dialog', 'aria-modal': 'true' },
      h('div', { class: 'popup-head' }, h('h2', { style: 'flex:1;margin:0' }, title),
        h('button', { class: 'ghost small', 'aria-label': 'Stäng', onclick: close }, '✕')),
      content));
  document.addEventListener('keydown', onKey);
  document.body.append(box);
}

function kpi(label, value, hint) {
  return h('div', { class: 'panel kpi' }, h('div', { class: 'label' }, label), h('div', { class: 'value' }, value),
    hint ? h('div', { class: 'hint' }, hint) : null);
}

function planChecklist(items, showHomework, readOnly = false) {
  if (!items.length) return h('div', { class: 'empty' }, 'Inget planerat.');
  return h('div', {}, items.map(t => {
    const item = t.item || t;
    if (readOnly) {   // Översikten: bara visa (avbockning sker i Plan)
      return h('div', { class: 'check' + (item.done ? ' done' : '') },
        h('span', { class: 'check-mark' + (item.done ? ' on' : '') }, item.done ? '✓' : ''),
        h('div', {}, h('div', { class: 'task' }, item.task),
          h('div', { class: 'item-meta' }, `${item.minutes} min`,
            showHomework && t.homeworkTitle ? ` · ${t.homeworkTitle}` : '',
            t.overdue ? ' · ' : '', t.overdue ? h('span', { class: 'tag late' }, 'ligger efter') : '')));
    }
    const box = h('input', {
      type: 'checkbox', checked: item.done, title: item.done ? 'Klicka för att ångra' : 'Bocka av',
      onchange: async () => {
        if (box.checked) {
          if (!confirm(`Klarmarkera "${item.task}"?`)) { box.checked = false; return; }
          const ok = await run(() => api(`/api/plan/items/${item.id}/done?deviceId=${enc(state.deviceId)}`, { method: 'POST' }),
            null, 'Bra jobbat! +3 poäng');
          if (ok !== undefined) { item.done = true; row.classList.add('done'); } else box.checked = false;
        } else {
          if (!confirm(`Ångra att "${item.task}" är gjort? Poängen för det tas bort.`)) { box.checked = true; return; }
          const ok = await run(() => api(`/api/plan/items/${item.id}/undo?deviceId=${enc(state.deviceId)}`, { method: 'POST' }),
            null, 'Ångrat – momentet är inte gjort');
          if (ok !== undefined) { item.done = false; row.classList.remove('done'); } else box.checked = true;
        }
      },
    });
    const row = h('label', { class: 'check' + (item.done ? ' done' : '') }, box,
      h('div', {}, h('div', { class: 'task' }, item.task),
        h('div', { class: 'item-meta' }, `${item.minutes} min`,
          showHomework && t.homeworkTitle ? ` · ${t.homeworkTitle}` : '',
          t.overdue ? ' · ' : '', t.overdue ? h('span', { class: 'tag late' }, 'ligger efter') : '')));
    return row;
  }));
}

// ----- Läxor & prov -----

views.laxor = async (main) => {
  state.missingPages = await api('/api/homework/missing-pages').catch(() => ({}));
  main.append(h('h1', {}, 'Läxor & prov'),
    info('Lägg till läxor och prov, och material att plugga på.', 'Prenumerera på skolans kalender (t.ex. InfoMentor), lägg till för hand, klistra in text eller fota sidor och ladda upp Word, PDF och PowerPoint.'));

  const showDone = h('input', { type: 'checkbox', checked: store.get('lc.showDone', '0') === '1',
    onchange: () => { store.set('lc.showDone', showDone.checked ? '1' : '0'); render(); } });
  const forms = h('div');
  const photoInput = h('input', { type: 'file', accept: FILE_ACCEPT, multiple: true, style: 'display:none',
    onchange: () => {
      const files = [...photoInput.files];
      photoInput.value = '';
      if (files.length > MAX_FILES) toast(`Högst ${MAX_FILES} filer åt gången – tar de första ${MAX_FILES}`, true);
      if (files.length) forms.replaceChildren(uploadForm(files.slice(0, MAX_FILES)));
    } });
  const photoBtn = h('button', { onclick: () => photoInput.click() }, '📎 Ladda upp fil');

  main.append(h('div', { class: 'toolbar' },
    h('button', { class: 'primary', onclick: () => toggleForm(forms, newHomeworkForm) }, '+ Ny läxa eller prov'),
    h('button', { onclick: () => toggleForm(forms, calendarForm) }, '📅 Kalender'),
    h('button', { onclick: () => toggleForm(forms, pasteForm) }, '📋 Klistra in text'),
    photoBtn, photoInput,
    h('span', { class: 'spacer' }),
    h('label', { style: 'display:flex;gap:6px;align-items:center;margin:0' }, showDone, 'Visa klara')),
    forms);

  const list = h('div', { class: 'list' });
  main.append(list);

  async function render() {
    const all = await loadHomework(true);
    const items = all.filter(x => showDone.checked || x.status === 'OPEN')
      .sort((a, b) => (a.dueDate || '9999').localeCompare(b.dueDate || '9999'));
    if (!items.length) { list.replaceChildren(h('div', { class: 'empty' }, 'Inga läxor här än.')); return; }
    const past = items.filter(x => x.dueDate && daysUntil(x.dueDate) < 0);
    const upcoming = items.filter(x => x.dueDate && daysUntil(x.dueDate) >= 0);
    const undated = items.filter(x => !x.dueDate);
    // Passerat: senaste först
    past.reverse();
    const openPast = past.filter(x => x.status === 'OPEN');
    const pastOpen = store.get('lc.pastOpen', '0') === '1';
    const pastBody = h('div', { style: pastOpen ? '' : 'display:none' }, past.map(x => homeworkItem(x, render)));
    const parts = [];
    parts.push(h('h3', { class: 'group-head' }, `Kommande (${upcoming.length})`),
      upcoming.length ? upcoming.map(x => homeworkItem(x, render)) : h('div', { class: 'empty' }, 'Inget kommande.'));
    if (undated.length) parts.push(h('h3', { class: 'group-head' }, `Utan datum (${undated.length})`), undated.map(x => homeworkItem(x, render)));
    if (past.length) {
      const toggle = h('button', { class: 'small', onclick: () => {
        const show = pastBody.style.display === 'none';
        pastBody.style.display = show ? '' : 'none';
        toggle.textContent = show ? 'Dölj' : 'Visa';
        store.set('lc.pastOpen', show ? '1' : '0');
      } }, pastOpen ? 'Dölj' : 'Visa');
      parts.push(h('div', { class: 'group-head', style: 'display:flex;gap:8px;align-items:center;margin-top:18px' },
        h('h3', { style: 'margin:0;flex:1' }, `Passerat (${past.length})`), toggle,
        openPast.length ? h('button', { class: 'small', onclick: async (e) => {
          if (!confirm(`Markera ${openPast.length} passerade som klara?`)) return;
          const r = await run(() => api('/api/homework/archive-past', { method: 'POST' }), e.target);
          if (r) { toast(`${r.archived} markerade som klara`); render(); }
        } }, `✓ Markera ${openPast.length} som klara`) : null),
        pastBody);
    }
    list.replaceChildren(...parts.flat());
  }

  function newHomeworkForm() {
    const f = homeworkFields({});
    return h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, 'Ny läxa eller prov'), f.el,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          const v = f.values();
          if (!v.title) return toast('Ange en titel', true);
          const created = await run(() => api('/api/homework', { method: 'POST',
            body: { subject: v.subject, title: v.title, description: v.description, dueDate: v.dueDate, steps: v.steps } }), e.target);
          if (!created) return;
          await api(`/api/homework/${created.id}`, { method: 'PUT', body: { kind: v.kind, weight: v.weight, replan: false } });
          if (v.dueDate && (v.description || v.steps.length)) {
            await run(() => api(`/api/plan/homework/${created.id}`, { method: 'POST' }), null, 'Sparad och planerad');
          } else toast('Sparad');
          state.openHomeworkId = created.id;
          forms.replaceChildren();
          render();
        } }, 'Spara'),
        h('button', { onclick: () => forms.replaceChildren() }, 'Avbryt')));
  }

  function uploadForm(files) {
    const target = h('select', {}, h('option', { value: '' }, 'Ny läxa eller prov – läs av allt i filen'),
      state.homework.filter(x => x.status === 'OPEN' && x.kind !== 'OTHER' && !(x.dueDate && daysUntil(x.dueDate) < 0))
        .sort((a, b) => (a.dueDate || '9999').localeCompare(b.dueDate || '9999'))
        .map(x => h('option', { value: x.id }, `${x.kind === 'TEST' ? 'Prov' : 'Läxa'}: ${x.title}${x.dueDate ? ` (${fmtDay(x.dueDate)})` : ''}`)));
    const cards = h('input', { type: 'checkbox' });
    const cardsRow = h('label', { style: 'display:none;gap:6px;align-items:center' }, cards, 'Gör också flashkort av materialet');
    target.addEventListener('change', () => { cardsRow.style.display = target.value ? 'flex' : 'none'; });
    return h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, files.length === 1 ? `Ladda upp: ${files[0].name}` : `Ladda upp ${files.length} filer`),
      h('label', {}, 'Vad är det här?'), target, cardsRow,
      h('p', { class: 'item-meta' }, 'Koppla till en läxa eller ett prov: Claude läser vad som ingår (avsnitt, sidor, begrepp), lägger in det och gör om planen.'),
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          const fd = await filesForm(files);
          const q = new URLSearchParams({ deviceId: state.deviceId });
          if (target.value) { q.set('homeworkId', target.value); q.set('flashcards', String(cards.checked)); }
          const r = await run(() => api(`/api/homework/upload?${q}`, { method: 'POST', form: fd }), e.target);
          if (!r) return;
          if (target.value) {
            toast([`${r.sections.length} avsnitt inlagda`, r.replanned ? 'ny plan gjord' : null,
              r.deckId ? `${r.cardCount} flashkort` : null, r.note].filter(Boolean).join(' · '));
            state.openHomeworkId = Number(target.value);
          } else {
            toast(`La till ${r.saved.length} st${r.note ? ' – ' + r.note : ''}`);
          }
          forms.replaceChildren();
          render();
        } }, 'Ladda upp'),
        h('button', { onclick: () => forms.replaceChildren() }, 'Avbryt')));
  }

  const calendarForm = () => schoolCalendarPanel({ onChange: render, onClose: () => forms.replaceChildren() });


  function pasteForm() {
    const ta = h('textarea', { rows: 8, placeholder: 'Klistra in veckoplanen eller veckobrevet från InfoMentor…' });
    return h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, 'Klistra in från InfoMentor'), ta,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          if (!ta.value.trim()) return;
          const r = await run(() => api(`/api/homework/text?deviceId=${enc(state.deviceId)}`, { method: 'POST', body: { text: ta.value } }), e.target);
          if (r) { toast(`La till ${r.saved.length} st${r.note ? ' – ' + r.note : ''}`); forms.replaceChildren(); render(); }
        } }, 'Läs av med Claude'),
        h('button', { onclick: () => forms.replaceChildren() }, 'Avbryt')));
  }

  await render();
};

function toggleForm(container, factory) {
  if (container.firstChild && container.firstChild.dataset.factory === factory.name) { container.replaceChildren(); return; }
  const el = factory();
  el.dataset.factory = factory.name;
  container.replaceChildren(el);
}

function homeworkFields(x) {
  const title = h('input', { value: x.title || '', placeholder: 'T.ex. NO-prov fotosyntes' });
  const subject = h('input', { value: x.subject || '', placeholder: 'T.ex. NO' });
  const kind = h('select', {}, h('option', { value: 'HOMEWORK' }, 'Läxa / inlämning'), h('option', { value: 'TEST' }, 'Prov / förhör'),
    h('option', { value: 'OTHER' }, 'Annat (räknas inte)'));
  kind.value = x.kind || 'HOMEWORK';
  const due = h('input', { type: 'date', value: x.dueDate || '' });
  const noDate = h('button', { type: 'button', class: 'small', title: 'Ta bort datumet', onclick: () => { due.value = ''; } }, '✕');
  const description = h('textarea', { rows: 3, placeholder: 'Vad ingår? T.ex. "Utkik kap 4 s. 40–72 + begreppslistan"' }, x.description || '');
  const steps = h('textarea', { rows: 3, placeholder: 'Ett per rad (valfritt) – avsnitt eller delsteg' }, (x.steps || []).join('\n'));
  const weight = h('select', {}, [10, 20, 30, 40, 50, 60, 70, 80, 90, 100].map(w => h('option', { value: w },
    `${w} %${w === 10 ? ' – litet' : w === 50 ? ' – normalt' : w === 100 ? ' – mycket viktigt' : ''}`)));
  weight.value = String(x.weight || 50);
  const el = h('div', {},
    h('div', { class: 'row' },
      h('div', {}, h('label', {}, 'Titel'), title),
      h('div', {}, h('label', {}, 'Ämne'), subject),
      h('div', {}, h('label', {}, 'Typ'), kind),
      h('div', {}, h('label', {}, 'Datum (inlämning/prov)'), h('div', { style: 'display:flex;gap:6px;align-items:center' }, due, noDate)),
      h('div', {}, h('label', { title: 'Hur viktigt det är. Högre vikt ger mer tid och fler repetitioner i planen.' }, 'Vikt'), weight)),
    h('label', {}, 'Vad som ingår'), description,
    h('label', {}, 'Avsnitt / delsteg'), steps);
  return {
    el,
    values: () => ({
      title: title.value.trim(), subject: subject.value.trim(), kind: kind.value,
      dueDate: due.value || null, clearDueDate: !due.value && !!x.dueDate,
      description: description.value.trim(), steps: lines(steps.value),
      weight: Number(weight.value),
    }),
  };
}

function homeworkItem(x, rerender) {
  const open = state.openHomeworkId === x.id;
  const body = h('div', { class: 'item-body' });
  const meta = [x.subject, x.dueDate ? `${fmtLong(x.dueDate)} (${relDays(x.dueDate)})` : 'inget datum'].filter(Boolean).join(' · ');
  const missing = x.kind !== 'OTHER' && !x.description && !(x.steps || []).length;
  const item = h('div', { class: 'item subj', style: `--c:${x.kind === 'OTHER' ? 'var(--line)' : subjectColor(x.subject, x.title)}` },
    h('div', { class: 'item-head', onclick: () => {
      state.openHomeworkId = state.openHomeworkId === x.id ? null : x.id;
      if (state.openHomeworkId === x.id) fill(); else body.remove();
    } },
      kindTag(x.kind),
      h('div', { class: 'item-title' }, x.kind === 'OTHER' ? '' : subjectIcon(x.subject, x.title) + ' ', x.title),
      missing ? h('span', { class: 'tag late', title: 'Tryck för att fylla i vad som ingår' }, '✎ fyll i vad som ingår') : null,
      x.weight && x.weight !== 50 && x.kind !== 'OTHER' ? h('span', { class: 'tag' + (x.weight >= 80 ? ' late' : ''), title: 'Vikt' }, `vikt ${x.weight} %`) : null,
      x.status === 'DONE' ? h('span', { class: 'tag done' }, 'klar') : null,
      (state.missingPages || {})[x.id] ? h('span', { class: 'tag late', title: 'Fotade sidor utan sidnummer – uppläsningen av "Läs s. …" hittar inte rätt sidor' }, `🔢 ${state.missingPages[x.id]} utan sidnr`) : null,
      h('div', { class: 'item-meta' }, meta)));

  async function fill() {
    const f = homeworkFields(x);
    const planBox = h('div', {}, h('span', { class: 'spinner' }));
    const matBox = h('div', {}, h('span', { class: 'spinner' }));
    const staged = [];
    const stageBox = h('div');
    const drawStage = () => {
      if (!staged.length) { stageBox.replaceChildren(); return; }
      const cardsCb = h('input', { type: 'checkbox' });
      stageBox.replaceChildren(h('div', { class: 'stage' },
        h('div', { class: 'stage-list' }, staged.map((f, i) => h('div', { class: 'stage-item' },
          f.type && f.type.startsWith('image/') ? h('img', { src: URL.createObjectURL(f), alt: '' }) : h('span', { class: 'stage-doc' }, (f.name.split('.').pop() || 'fil').toUpperCase()),
          h('span', { class: 'item-meta' }, `${i + 1}. ${f.name}`),
          h('button', { class: 'ghost', title: 'Ta bort', onclick: () => { staged.splice(i, 1); drawStage(); } }, '✕')))),
        // Flera sidor på raken: "Ta en till" öppnar kameran direkt (på datorn: välj fil)
        h('div', { class: 'toolbar', style: 'margin-top:8px' },
          staged.length < MAX_FILES ? h('button', { class: 'primary', onclick: () => camInput.click() }, '📷 Ta en till') : null,
          staged.length < MAX_FILES ? h('button', { onclick: () => matInput.click() }, '🖼 Välj fler') : null,
          h('button', { class: 'primary', onclick: () => sendMaterial(staged.splice(0), cardsCb.checked) },
            `Skicka ${staged.length} ${staged.length === 1 ? 'fil' : 'sidor'}`),
          h('button', { class: 'ghost', onclick: () => { staged.length = 0; drawStage(); } }, 'Avbryt'))));
      stageBox.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    };
    const addPicked = (input) => {
      const picked = [...input.files];
      input.value = '';
      const room = MAX_FILES - staged.length;
      if (picked.length > room) toast(`Högst ${MAX_FILES} sidor åt gången`, true);
      staged.push(...picked.slice(0, room));
      drawStage();
    };
    const matInput = h('input', { type: 'file', accept: FILE_ACCEPT, multiple: true, style: 'display:none', onchange: () => addPicked(matInput) });
    const camInput = h('input', { type: 'file', accept: 'image/*', capture: 'environment', style: 'display:none', onchange: () => addPicked(camInput) });
    const sendMaterial = async (files, cards) => {
      drawStage();
      if (!files.length) return;
      matBox.replaceChildren(h('span', { class: 'spinner' }), files.length > 1 ? ` Claude läser ${files.length} filer…` : ' Claude läser materialet…');
      const fd = await filesForm(files);
      const r = await run(() => api(`/api/homework/upload?homeworkId=${x.id}&flashcards=${cards}&deviceId=${enc(state.deviceId)}`,
        { method: 'POST', form: fd }));
      if (r) {
        toast([`${r.sections.length} avsnitt inlagda`, r.replanned ? 'ny plan gjord' : null,
          r.deckId ? `${r.cardCount} flashkort` : null, r.note].filter(Boolean).join(' · '));
        state.openHomeworkId = x.id;
        rerender();
      } else showMaterial();
    };
    // Tre flikar i läxan: Om läxan, Material och Plan. Klar och Ta bort ligger i ⋯ så de inte trycks av misstag.
    const more = h('div', { class: 'more-menu', hidden: true },
      x.status === 'OPEN'
        ? h('button', { onclick: async () => { await run(() => api(`/api/homework/${x.id}/done`, { method: 'POST' }), null, 'Markerad som klar'); rerender(); } }, '✓ Markera som klar')
        : h('button', { onclick: async () => { await run(() => api(`/api/homework/${x.id}`, { method: 'PUT', body: { open: true } }), null, 'Öppnad igen'); rerender(); } }, 'Öppna igen'),
      h('button', { class: 'danger', onclick: async () => {
        if (!confirm(`Ta bort "${x.title}" och dess plan?`)) return;
        await run(() => api(`/api/homework/${x.id}`, { method: 'DELETE' }), null, 'Borttagen');
        rerender();
      } }, '🗑 Ta bort'));
    const moreBtn = h('button', { class: 'ghost', title: 'Mer', onclick: (e) => { e.stopPropagation(); more.hidden = !more.hidden; } }, '⋯');
    const planBtn = x.kind === 'OTHER' ? null : h('button', { class: 'primary', onclick: async (e) => {
      const v = f.values();
      await api(`/api/homework/${x.id}`, { method: 'PUT', body: { ...v, replan: false } });
      const r = await run(() => api(`/api/plan/homework/${x.id}`, { method: 'POST' }), e.target, 'Ny plan gjord');
      if (r) { if (r.note) toast(r.note); showPlan(); }
    } }, '🗓 Planera');
    const panes = {
      om: h('div', {}, f.el,
        h('div', { class: 'toolbar', style: 'margin-top:12px' },
          h('button', { class: 'primary', onclick: async (e) => {
            const v = f.values();
            const r = await run(() => api(`/api/homework/${x.id}`, { method: 'PUT', body: v }), e.target, 'Sparat');
            if (r) rerender();
          } }, 'Spara'),
          h('span', { class: 'spacer' }),
          h('div', { class: 'more-wrap' }, moreBtn, more))),
      material: h('div', {},
        h('div', { class: 'toolbar' },
          h('button', { class: 'primary', onclick: () => camInput.click() }, '📷 Fota sida'),
          h('button', { onclick: () => matInput.click() }, '📎 Ladda upp fil')),
        stageBox, matBox, matInput, camInput),
      plan: h('div', {}, planBtn ? h('div', { class: 'toolbar' }, planBtn) : null, planBox),
    };
    const tabs = [['om', 'Om läxan'], ['material', 'Material'], ['plan', 'Plan']].filter(([id]) => id !== 'plan' || x.kind !== 'OTHER');
    let tab = tabs.some(([id]) => id === state.openHomeworkTab) ? state.openHomeworkTab : 'om';
    const tabBar = h('div', { class: 'hw-tabs' });
    const paneBox = h('div');
    const showTab = (id) => {
      tab = id; state.openHomeworkTab = id;
      tabBar.replaceChildren(...tabs.map(([t, label]) => h('button', { type: 'button', class: 'hw-tab' + (t === tab ? ' on' : ''), onclick: () => showTab(t) }, label)));
      paneBox.replaceChildren(panes[tab]);
    };
    showTab(tab);
    body.replaceChildren(tabBar, paneBox);
    item.append(body);
    showMaterial();

    async function showMaterial() {
      const list = await api(`/api/homework/${x.id}/material`);
      if (!list.length) {
        matBox.replaceChildren(h('div', { class: 'empty' }, 'Inget material än. Ladda upp en skärmdump, Word-fil, PDF eller text så läser Claude vad som ingår.'));
        return;
      }
      // Sidorna i boken (t.ex. 182, eller 182–183 för ett uppslag) – så hittar "Läs s. 182–187" i planen rätt
      const pagesLabel = m => m.bookPage ? `Sida ${m.bookPage}${m.bookPageTo ? '–' + m.bookPageTo : ''} · ` : (m.page ? `Del ${m.page} · ` : '');
      const noPage = list.filter(m => m.hasImage && !m.bookPage).length;
      const readPages = list.some(m => m.hasImage) ? h('div', { class: noPage ? 'page-warn' : null, style: 'display:flex;gap:8px;align-items:center;margin-bottom:8px;flex-wrap:wrap' },
        noPage ? h('strong', { style: 'flex-basis:100%' }, `⚠️ ${noPage} ${noPage === 1 ? 'sida saknar sidnummer' : 'sidor saknar sidnummer'} – "Läs s. …" i planen hittar dem inte`) : null,
        h('button', { class: 'small', onclick: async (e) => {
          const r = await run(() => api(`/api/homework/${x.id}/material/pages`, { method: 'POST' }), e.target);
          if (r !== undefined) {
            const n = r.filter(m => m.bookPage).length;
            toast(n ? `Sidnummer finns nu på ${n} av ${r.length} delar` : 'Hittade inga sidnummer på fotona – ange dem för hand');
            showMaterial();
          }
        } }, '🔢 Läs av sidnummer'),
        h('span', { class: 'item-meta' }, 'Claude läser sidnumret på fotona. Rätta eller fyll i för hand vid varje sida (uppslag: t.ex. 182–183).')) : null;
      const pageInputs = m => {
        const from = h('input', { type: 'number', min: 1, max: 9999, value: m.bookPage ?? '', placeholder: 'sida', style: 'width:72px', 'aria-label': 'Första sidan i boken' });
        const to = h('input', { type: 'number', min: 1, max: 9999, value: m.bookPageTo ?? '', placeholder: 'till', style: 'width:72px', 'aria-label': 'Sista sidan (uppslag)' });
        const save = async () => {
          const a = from.value ? Number(from.value) : null, b = to.value ? Number(to.value) : null;
          if (b && (!a || b <= a)) return toast('Sista sidan ska vara större än första', true);
          const r = await run(() => api(`/api/homework/material/${m.id}/pages`, { method: 'PUT', body: { bookPage: a, bookPageTo: b } }));
          if (r !== undefined) { toast('Sidorna sparade'); showMaterial(); }
        };
        from.onchange = save;
        to.onchange = save;
        return h('div', { style: 'display:flex;gap:6px;align-items:center;margin-top:4px;flex-wrap:wrap' },
          h('span', { class: 'item-meta' }, 'Sida i boken:'), from, '–', to);
      };
      matBox.replaceChildren(...(readPages ? [readPages] : []), ...list.map(m => {
        const thumb = m.hasImage ? h('img', { class: 'mat-thumb', alt: m.filename || 'sida' }) : null;
        if (thumb) authImage(`/api/homework/material/${m.id}/image`).then(u => { thumb.src = u; thumb.onclick = () => window.open(u, '_blank'); }).catch(() => thumb.remove());
        const textBox = h('pre', { class: 'mat-text', style: 'display:none' }, m.text || '');
        return h('div', { class: 'check' },
          thumb || h('span', { class: 'tag' }, { IMAGE: 'Bild', PDF: 'PDF', WORD: 'Word', TEXT: 'Text' }[m.kind] || m.kind),
          h('div', { style: 'flex:1;min-width:0' }, h('div', { class: 'task' }, pagesLabel(m) + (m.filename || 'fil')),
            pageInputs(m),
            m.summary ? h('div', { class: 'item-meta' }, m.summary) : null,
            m.text ? h('button', { class: 'small', style: 'margin-top:4px', onclick: (e) => {
              const show = textBox.style.display === 'none';
              textBox.style.display = show ? '' : 'none'; e.target.textContent = show ? 'Dölj text' : 'Visa text';
            } }, 'Visa text') : null, textBox),
          h('button', { class: 'small danger', onclick: async (e) => {
            const r = await run(() => api(`/api/homework/material/${m.id}`, { method: 'DELETE' }), e.target);
            if (r !== undefined) showMaterial();
          } }, '✕'));
      }));
    }

    async function showPlan() {
      const items = await api(`/api/plan/homework/${x.id}`);
      if (!items.length) {
        planBox.replaceChildren(h('div', { class: 'empty' },
          x.dueDate ? 'Ingen plan än – fyll i vad som ingår och tryck Planera.' : 'Ange datum och vad som ingår, tryck sedan Planera.'));
        return;
      }
      planBox.replaceChildren(...groupByDay(items).map(([day, its]) =>
        h('div', {}, h('div', { class: 'day-head' }, fmtLong(day)), planChecklist(its, false))));
    }
    showPlan();
  }

  if (open) fill();
  return item;
}

function groupByDay(items) {
  const map = new Map();
  for (const i of items) {
    const d = i.planDate;
    if (!map.has(d)) map.set(d, []);
    map.get(d).push(i);
  }
  return [...map.entries()].sort((a, b) => a[0].localeCompare(b[0]));
}

// ----- Plan -----

views.plan = async (main) => {
  const replanInfo = h('div');
  const replanBtn = h('button', { class: 'secondary', onclick: async () => {
    const r = await run(() => api('/api/plan/replan-all', { method: 'POST' }), replanBtn);
    if (r !== undefined) watchReplan();
  } }, '🔄 Planera om allt');
  // Visar hur det går (Claude tar en stund per läxa) och vad som hoppades över
  const showReplan = (st) => {
    const lines = [];
    if (st.skipped && st.skipped.length) lines.push(h('div', {}, 'Hoppades över: ', st.skipped.join(' · ')));
    if (st.failed && st.failed.length) lines.push(h('div', { style: 'color:var(--danger, #c0392b)' }, 'Gick inte: ', st.failed.join(' · ')));
    replanInfo.replaceChildren(...(lines.length ? [h('div', { class: 'item-meta', style: 'margin:-4px 0 12px' }, ...lines)] : []));
  };
  const watchReplan = async () => {
    replanBtn.disabled = true;
    for (;;) {
      let st;
      try { st = await api('/api/plan/replan-all'); } catch { break; }
      replanBtn.textContent = st.total ? `⏳ Planerar om ${Math.min(st.done + 1, st.total)} av ${st.total}…` : '⏳ Planerar om…';
      showReplan(st);
      if (!st.running) {
        replanBtn.disabled = false; replanBtn.textContent = '🔄 Planera om allt';
        toast(st.total ? `Planerade om ${st.done - (st.failed || []).length} av ${st.total}` : 'Inget att planera om');
        if (location.hash === '#plan') { route(); setTimeout(() => showReplan(st), 50); }
        return;
      }
      await new Promise(res => setTimeout(res, 2000));
    }
    replanBtn.disabled = false; replanBtn.textContent = '🔄 Planera om allt';
  };
  main.append(h('div', { style: 'display:flex;justify-content:space-between;align-items:center;gap:12px;flex-wrap:wrap' },
      h('h1', {}, 'Plan'), replanBtn),
    info('Tre veckor framåt. Bocka av när det är gjort.', 'Dra ⠿ för att flytta ett moment till en annan dag eller ändra ordning (eller ⋯ i mobilen). "Planera om allt" gör om planerna med max minuter per dag och pluggdagar.'), replanInfo);
  api('/api/plan/replan-all').then(st => { if (st.running) watchReplan(); else if (st.finishedAt) showReplan(st); }).catch(() => {});
  const [today, upcoming, , st] = await Promise.all([api('/api/plan/today'), api('/api/plan/upcoming?days=20'), loadHomework(true),
    api('/api/student').catch(() => ({}))]);
  const max = st.maxMinutesPerDay || 40;
  const studyDays = new Set(st.studyDays || []);
  const DOW = ['SUNDAY', 'MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY'];
  const hwById = new Map(state.homework.map(x => [x.id, x]));
  const titleOf = (id) => { const x = hwById.get(id); return x ? [x.subject, x.title].filter(Boolean).join(' · ') : `Läxa ${id}`; };

  const overdue = today.filter(t => t.overdue);
  const manual = state.homework.filter(x => x.manualPlan && x.status === 'OPEN');
  if (manual.length) {
    main.append(h('p', { class: 'item-meta', style: 'margin:-4px 0 12px' }, '✋ Flyttat för hand: ', manual.map(x => x.title).join(', '),
      '. Dessa planeras inte om automatiskt på natten – tryck Planera på läxan om Pluggis ska ta över igen.'));
  }

  let dragId = null;
  const byDay = new Map();
  for (const i of upcoming) { if (!byDay.has(i.planDate)) byDay.set(i.planDate, []); byDay.get(i.planDate).push(i); }

  async function arrange(day, ids) {
    const r = await run(() => api(`/api/plan/days/${day}`, { method: 'PUT', body: { ids } }));
    if (r !== undefined) route();
  }
  const openIds = (day) => (byDay.get(day) || []).filter(i => !i.done).map(i => i.id);
  function moveTo(id, day, index) {
    const ids = openIds(day).filter(x => x !== id);
    ids.splice(index == null ? ids.length : Math.max(0, Math.min(index, ids.length)), 0, id);
    arrange(day, ids);
  }

  function itemRow(t, day) {
    const item = t.item || t;
    const x = hwById.get(item.homeworkId);
    const row = h('div', { class: 'dnd-row' + (item.done ? ' is-done' : ''), draggable: item.done ? null : 'true' });
    row.dataset.id = item.id;
    const tools = h('div', { class: 'dnd-tools', hidden: true });
    const handle = item.done ? h('span', { class: 'dnd-handle off' }, '') : h('span', { class: 'dnd-handle', title: 'Dra för att flytta' }, '⠿');
    const more = item.done ? null : h('button', { class: 'ghost small', title: 'Flytta', onclick: (e) => {
      e.preventDefault(); tools.hidden = !tools.hidden;
      if (tools.hidden || tools.childElementCount) return;
      const date = h('input', { type: 'date', value: item.planDate, min: todayIso() });
      if (x && x.dueDate) { const d = parseDay(x.dueDate); d.setDate(d.getDate() - 1); date.max = d.toLocaleDateString('sv-SE'); }
      const ids = day ? openIds(day) : [];
      const pos = ids.indexOf(item.id);
      tools.append(h('label', { class: 'item-meta' }, 'Flytta till '), date,
        h('button', { class: 'small', onclick: () => { if (date.value) moveTo(item.id, date.value, null); } }, 'Flytta'),
        day && pos > 0 ? h('button', { class: 'small', title: 'Upp', onclick: () => moveTo(item.id, day, pos - 1) }, '↑') : null,
        day && pos >= 0 && pos < ids.length - 1 ? h('button', { class: 'small', title: 'Ner', onclick: () => moveTo(item.id, day, pos + 1) }, '↓') : null);
    } }, '⋯');
    const check = planChecklist([{ item, homeworkTitle: titleOf(item.homeworkId), overdue: t.overdue }], true);
    row.append(h('div', { class: 'dnd-main' }, handle, h('div', { style: 'flex:1;min-width:0' }, check), more), tools);
    row.addEventListener('dragstart', (e) => { dragId = item.id; row.classList.add('dragging'); document.body.classList.add('is-dragging'); e.dataTransfer.effectAllowed = 'move'; e.dataTransfer.setData('text/plain', String(item.id)); });
    row.addEventListener('dragend', () => { row.classList.remove('dragging'); document.body.classList.remove('is-dragging'); document.querySelectorAll('.drop-mark').forEach(m => m.remove()); });
    return row;
  }

  function dayZone(day) {
    const items = byDay.get(day) || [];
    const total = items.reduce((n, i) => n + i.minutes, 0);
    const d = parseDay(day);
    const off = studyDays.size && !studyDays.has(DOW[d.getDay()]);
    const list = h('div', { class: 'dnd-list' });
    let cur = null;
    for (const i of items) {
      const x = hwById.get(i.homeworkId);
      const color = subjectColor(x && x.subject, x ? x.title : '');
      if (cur !== i.homeworkId) {
        cur = i.homeworkId;
        const mins = items.filter(o => o.homeworkId === cur).reduce((n, o) => n + o.minutes, 0);
        list.append(h('div', { class: 'dnd-group', style: `--c:${color}` }, `${subjectIcon(x && x.subject, x ? x.title : '')} ${x ? blockLabel(x) : 'Övrigt'}`,
          h('span', { class: 'item-meta' }, ` · ${mins} min`)));
      }
      const row = itemRow(i, day);
      row.style.setProperty('--c', color); row.classList.add('in-group');
      list.append(row);
    }
    if (!items.length) list.append(h('div', { class: 'dnd-empty' }, off ? 'ledig dag' : 'inget planerat – släpp här'));
    const zone = h('div', { class: 'dnd-day' + (off ? ' off' : '') },
      h('div', { class: 'day-head dnd-head' }, h('span', {}, `${fmtLong(day)}${day === todayIso() ? ' – idag' : ''}`),
        total ? h('span', { class: 'item-meta' + (total > max ? ' over' : '') }, `${total} / ${max} min`) : null),
      list);
    const indexAt = (y) => {
      const rows = [...list.querySelectorAll('.dnd-row:not(.is-done)')].filter(r => Number(r.dataset.id) !== dragId);
      let i = 0; for (const r of rows) { const b = r.getBoundingClientRect(); if (y > b.top + b.height / 2) i++; }
      return { i, rows };
    };
    zone.addEventListener('dragover', (e) => {
      if (dragId == null) return;
      e.preventDefault(); e.dataTransfer.dropEffect = 'move';
      document.querySelectorAll('.drop-mark').forEach(m => m.remove());
      const { i, rows } = indexAt(e.clientY);
      const mark = h('div', { class: 'drop-mark' });
      if (rows[i]) list.insertBefore(mark, rows[i]); else list.append(mark);
    });
    zone.addEventListener('dragleave', (e) => { if (!zone.contains(e.relatedTarget)) zone.querySelectorAll('.drop-mark').forEach(m => m.remove()); });
    zone.addEventListener('drop', (e) => {
      e.preventDefault();
      if (dragId == null) return;
      const { i } = indexAt(e.clientY);
      const id = dragId; dragId = null;
      moveTo(id, day, i);
    });
    return zone;
  }

  if (overdue.length) {
    // En gul list: snabbt flytta till idag eller planera om, momenten fälls ut vid behov
    const list = h('div', { class: 'dnd-list', hidden: true }, overdue.map(t => itemRow(t, null)),
      h('p', { class: 'item-meta' }, 'Dra till en dag nedan, eller tryck ⋯ och välj dag.'));
    const ids = overdue.map(t => (t.item || t).id);
    const hwIds = [...new Set(overdue.map(t => (t.item || t).homeworkId))];
    main.append(h('div', { class: 'behind-strip' },
      h('div', { class: 'behind-row' },
        h('strong', { class: 'grow' }, `⚠️ ${overdue.length} ${overdue.length === 1 ? 'moment ligger' : 'moment ligger'} efter`),
        h('button', { class: 'small', onclick: () => arrange(todayIso(), [...openIds(todayIso()).filter(id => !ids.includes(id)), ...ids]) }, 'Flytta till idag'),
        h('button', { class: 'small', onclick: async (e) => {
          e.target.disabled = true;
          for (const id of hwIds) await api(`/api/plan/homework/${id}`, { method: 'POST' }).catch(() => {});
          toast('Planerat om'); route();
        } }, '🔄 Planera om'),
        h('button', { class: 'small ghost', onclick: (e) => { list.hidden = !list.hidden; e.target.textContent = list.hidden ? 'Visa' : 'Dölj'; } }, 'Visa')),
      list));
  }
  const panel = h('section', { class: 'panel' });
  if (!upcoming.length) panel.append(h('div', { class: 'empty' }, 'Inget planerat. Gå till Läxor & prov, fyll i vad som ingår och tryck Planera.'));
  // Dagar utan moment slås ihop till en rad ("5 dagar utan plugg"), men går att öppna och släppa moment på
  const start = parseDay(todayIso());
  const hasItems = (iso) => upcoming.some(t => (t.item || t).planDate === iso);
  let emptyDays = [];
  const flush = () => {
    if (!emptyDays.length) return;
    if (emptyDays.length < 2) { panel.append(dayZone(emptyDays[0])); emptyDays = []; return; }
    const days = emptyDays.slice();
    const inner = h('div', { class: 'empty-run-days' }, days.map(dayZone));
    const btn = h('button', { class: 'empty-run-btn', onclick: () => box.classList.toggle('open') },
      `▸ ${fmtDay(days[0])} – ${fmtDay(days[days.length - 1])}: ${days.length} dagar utan plugg`);
    const box = h('div', { class: 'empty-run' }, btn, inner);
    panel.append(box);
    emptyDays = [];
  };
  for (let n = 0; n <= 20; n++) {
    const d = new Date(start); d.setDate(d.getDate() + n);
    const iso = d.toLocaleDateString('sv-SE');
    if (n > 0 && !hasItems(iso)) { emptyDays.push(iso); continue; }
    flush();
    panel.append(dayZone(iso));
  }
  flush();
  main.append(panel);
};

// ----- Kostnad -----

views.kostnad = async (main) => {
  // Claude-läget (abonnemang/API) är ägarens; andra familjer kör alltid sin egen API-nyckel
  const [c, cb] = await Promise.all([api('/api/costs?days=30'), isOwner() ? api('/api/claude') : Promise.resolve(null)]);
  const kr = (v) => `${(v || 0).toLocaleString('sv-SE', { minimumFractionDigits: 2, maximumFractionDigits: 2 })} kr`;
  const n = (v) => (v || 0).toLocaleString('sv-SE');
  const sub = c.backend !== 'api';
  main.append(h('h1', {}, 'Kostnad'),
    h('p', { class: 'sub' }, `Uppskattat från tokens som Claude rapporterar, med API-prislistan och 1 USD = ${c.usdSek} kr. Den exakta fakturan finns i Claude Console.`));

  const card = (title, big, small) => h('div', { class: 'cost-card' }, h('div', { class: 'item-meta' }, title),
    h('div', { class: 'cost-big' }, big), small ? h('div', { class: 'item-meta' }, small) : null);
  if (cb) main.append(claudeBackendPanel(cb));
  main.append(h('div', { class: 'cost-cards', style: 'margin-top:16px' },
    card(`Betalt i ${c.monthName}`, kr(c.month.sek), `${n(c.month.calls)} anrop`),
    card('Idag', kr(c.today.sek), `${n(c.today.calls)} anrop`),
    sub ? card('Sparat via abonnemanget', kr(c.month.subscriptionSek), 'hade kostat med API-nyckel') : null,
    card('Azure-röst', `${Math.round(100 * c.azure.characters / c.azure.free)} %`,
      `${n(c.azure.characters)} av ${n(c.azure.free)} gratis tecken`)));

  // Stapeldiagram senaste 30 dagarna
  const max = Math.max(0.01, ...c.days.map(d => d.sek + d.subscriptionSek));
  const bars = h('div', { class: 'cost-bars' }, c.days.map(d => h('div', {
      class: 'cost-bar', title: `${fmtDay(d.day)}: ${kr(d.sek)}${d.subscriptionSek ? ` (+ ${kr(d.subscriptionSek)} via abonnemang)` : ''}` },
    h('div', { class: 'cost-bar-sub', style: `height:${100 * d.subscriptionSek / max}%` }),
    h('div', { class: 'cost-bar-api', style: `height:${100 * d.sek / max}%` }))));
  main.append(h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Senaste 30 dagarna'), bars,
    h('p', { class: 'item-meta' }, h('span', { class: 'cost-dot api' }), ' betalt via API',
      sub ? [' ', h('span', { class: 'cost-dot sub' }), ' via abonnemanget (kostar inget extra)'] : null,
      ` · högsta dagen ${kr(max)}`)));

  const table = (rows, first) => h('table', {},
    h('thead', {}, h('tr', {}, [first, 'Anrop', 'Token in', 'Token ut', 'Betalt', sub ? 'Abonnemang' : null].filter(Boolean).map(t => h('th', {}, t)))),
    h('tbody', {}, rows.map(r => h('tr', {}, h('td', {}, r.label || r.name, r.models ? h('div', { class: 'item-meta' }, r.models.join(', ')) : null),
      h('td', {}, n(r.calls)), h('td', {}, n(r.inputTokens)), h('td', {}, n(r.outputTokens)), h('td', {}, kr(r.sek)),
      sub ? h('td', {}, kr(r.subscriptionSek)) : null))));
  main.append(h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, `Per funktion i ${c.monthName}`),
    c.purposes.length ? table(c.purposes, 'Funktion') : h('div', { class: 'empty' }, 'Inga anrop ännu den här månaden.')));
  if (c.students.length > 1) {
    main.append(h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, `Per elev i ${c.monthName}`), table(c.students, 'Elev')));
  }
  main.append(h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Priser som används'),
    h('table', {}, h('thead', {}, h('tr', {}, ['Modell', 'In', 'Ut', 'Cache läs', 'Cache skriv'].map(t => h('th', {}, t)))),
      h('tbody', {}, c.prices.map(p => h('tr', {}, h('td', {}, p.model),
        ...[p.input, p.output, p.cacheRead, p.cacheWrite].map(v => h('td', {}, `$${v}`)))))),
    h('p', { class: 'item-meta' }, 'USD per miljon token. Ändras under pluggis.costs i application.yml, växelkursen med PLUGGIS_USD_SEK. Kostnadsloggningen startade när den här fliken kom till – äldre anrop finns inte med.')));
};

function claudeBackendPanel(st) {
  const MODES = [
    ['api', 'Bara API-nyckel', 'Allt betalas per token. Snabbast, strömmad röst, inga gränser från abonnemanget.'],
    ['hybrid', 'Hybrid', `Rösten (${(st.apiPurposes || []).join(', ')}) via API-nyckeln, foto, planer, flashkort och material via abonnemanget. Faller tillbaka till API-nyckeln om abonnemanget inte går.`],
    ['claude-code', 'Bara abonnemanget', 'Allt via Claude Code på ditt Pro-abonnemang. Kostar inget extra, men rösten blir någon sekund långsammare och delar gränser med din egen användning.'],
  ];
  const ok = (b) => b ? '✅' : '❌';
  const when = (iso) => iso ? new Date(iso).toLocaleString(I18N.locale(), { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }) : '–';
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Claude: API eller abonnemang'));
  const list = h('div', { class: 'mode-list' });
  for (const [id, title, desc] of MODES) {
    const radio = h('input', { type: 'radio', name: 'claudeMode', value: id, checked: st.mode === id });
    radio.addEventListener('change', async () => {
      const r = await run(() => api('/api/claude', { method: 'PUT', body: { mode: id } }), null, `Claude körs nu: ${title.toLowerCase()}`);
      if (r === undefined) { list.querySelector(`input[value="${st.mode}"]`).checked = true; return; }
      route();
    });
    list.append(h('label', { class: 'mode-opt' + (st.mode === id ? ' on' : '') }, radio,
      h('div', {}, h('strong', {}, title, st.configuredMode === id ? h('span', { class: 'item-meta' }, '  (som i .env)') : null),
        h('div', { class: 'item-meta' }, desc))));
  }
  const cc = st.claudeCode || {};
  // Abonnemangets gräns, så långt Claude Code berättar det
  const subLine = st.mode === 'api' ? null : subscriptionBox(st, () => route());
  panel.append(subLine, list,
    st.problems && st.problems.length ? h('p', { style: 'color:var(--red)' }, '⚠️ ', st.problems.join(' ')) : null,
    h('table', { style: 'margin-top:10px' }, h('tbody', {},
      h('tr', {}, h('td', {}, 'API-nyckel (ANTHROPIC_API_KEY)'), h('td', {}, ok(st.apiKey))),
      h('tr', {}, h('td', {}, 'Claude Code-token (CLAUDE_CODE_OAUTH_TOKEN)'), h('td', {}, ok(st.token))),
      h('tr', {}, h('td', {}, 'Claude Code-programmet'), h('td', {}, st.cliVersion ? `✅ ${st.cliVersion}` : '❌ hittas inte')),
      h('tr', {}, h('td', {}, 'Anrop via abonnemanget sedan start'), h('td', {}, `${cc.ok || 0} lyckade, ${cc.failed || 0} misslyckade`)),
      h('tr', {}, h('td', {}, 'Senast lyckat via abonnemanget'), h('td', {}, when(cc.lastOk))),
      cc.lastError ? h('tr', {}, h('td', {}, 'Senaste fel'), h('td', {}, `${when(cc.lastFailure)}: ${cc.lastError}`)) : null,
      h('tr', {}, h('td', {}, 'Föll tillbaka till API-nyckeln'), h('td', {}, `${st.fallbacks || 0} gånger sedan start`)))),
    h('p', { class: 'item-meta' }, 'Valet sparas och gäller direkt, även efter omstart. Gränsen visas när Claude Code har berättat om den (efter ett anrop via abonnemanget). Hela bilden finns i Claude-appen under Inställningar → Användning.'));
  return panel;
}

// ----- Flashkort -----

views.kort = async (main) => {
  main.append(h('h1', {}, 'Öva – kort och quiz'),
    h('p', { class: 'sub' }, `Skapa kortlekar för hand, låt Claude göra dem från ett ämne eller ett foto, och öva här, i elevchatten${T5(' eller på Tab5')}.`));
  const forms = h('div');
  const photoInput = h('input', { type: 'file', accept: FILE_ACCEPT, style: 'display:none', onchange: async () => {
    const file = photoInput.files[0];
    if (!file) return;
    const fd = new FormData(); fd.append('image', file);
    const r = await run(() => api(`/api/flashcards/photo?deviceId=${enc(state.deviceId)}`, { method: 'POST', form: fd }), photoBtn);
    if (r) { toast(`"${r.deck.name}": ${r.cardCount} kort`); render(); }
    photoInput.value = '';
  } });
  const photoBtn = h('button', { onclick: () => photoInput.click() }, '📎 Från fil (foto, Word, PowerPoint, PDF)');
  main.append(h('div', { class: 'toolbar' },
    h('button', { class: 'primary', onclick: () => toggleForm(forms, generateForm) }, '✨ Generera med Claude'),
    h('button', { onclick: () => toggleForm(forms, manualForm) }, '+ Skriv egen lek'),
    photoBtn, photoInput), forms);
  const deckPanel = h('section', { class: 'panel' });
  const detail = h('div', { style: 'margin-top:16px' });
  main.append(deckPanel, detail);

  async function render() {
    const decks = await api('/api/flashcards/decks');
    if (!decks.length) { deckPanel.replaceChildren(h('div', { class: 'empty' }, 'Inga kortlekar än.')); return; }
    deckPanel.replaceChildren(h('table', {},
      h('thead', {}, h('tr', {}, ['Lek', 'Ämne', 'Kort', 'Att repetera', 'Sitter', ''].map(t => h('th', {}, t)))),
      h('tbody', {}, decks.map(d => h('tr', {},
        h('td', {}, d.deck.name), h('td', {}, d.deck.subject || '–'), h('td', {}, d.cards),
        h('td', {}, d.dueNow), h('td', {}, d.learned),
        h('td', { style: 'white-space:nowrap' },
          h('button', { class: 'small', onclick: () => showDeck(d.deck) }, 'Kort'), ' ',
          h('button', { class: 'small primary', onclick: () => quiz(d.deck) }, 'Öva'), ' ',
          h('button', { class: 'small', onclick: () => exportDeck(d.deck) }, 'Anki'), ' ',
          h('button', { class: 'small', title: 'Börja om: alla kort till fack 1', onclick: async () => {
            if (!confirm(`Nollställa framstegen i "${d.deck.name}"? Alla kort börjar om i fack 1.`)) return;
            const r = await run(() => api(`/api/flashcards/decks/${d.deck.id}/reset`, { method: 'POST' }), null, 'Kortleken börjar om');
            if (r) render();
          } }, '↺'), ' ',
          h('button', { class: 'small danger', onclick: async () => {
            if (!confirm(`Ta bort leken "${d.deck.name}"?`)) return;
            await run(() => api(`/api/flashcards/decks/${d.deck.id}`, { method: 'DELETE' }), null, 'Borttagen');
            detail.replaceChildren(); render();
          } }, '✕')))))));
  }

  function generateForm() {
    const topic = h('input', { placeholder: 'T.ex. Engelska glosor kapitel 3, eller Fotosyntesen' });
    const subject = h('input', { placeholder: 'Ämne' });
    const count = h('input', { type: 'number', value: 12, min: 3, max: 40 });
    const source = h('textarea', { rows: 5, placeholder: 'Valfritt: klistra in ordlistan eller anteckningarna som korten ska bygga på' });
    return h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, 'Generera kortlek'),
      h('div', { class: 'row' }, h('div', {}, h('label', {}, 'Område'), topic), h('div', {}, h('label', {}, 'Ämne'), subject),
        h('div', {}, h('label', {}, 'Antal kort'), count)),
      h('label', {}, 'Material'), source,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          if (!topic.value.trim() && !source.value.trim()) return toast('Ange område eller material', true);
          const r = await run(() => api(`/api/flashcards/generate?deviceId=${enc(state.deviceId)}`, { method: 'POST',
            body: { topic: topic.value, subject: subject.value, sourceText: source.value, count: Number(count.value) } }), e.target);
          if (r) { toast(`"${r.deck.name}": ${r.cardCount} kort`); forms.replaceChildren(); render(); showDeck(r.deck); }
        } }, 'Generera'),
        h('button', { onclick: () => forms.replaceChildren() }, 'Avbryt')));
  }

  function manualForm() {
    const name = h('input', { placeholder: 'T.ex. Tyska glosor v.48' });
    const subject = h('input', { placeholder: 'Ämne' });
    const cards = h('textarea', { rows: 8, placeholder: 'En rad per kort: framsida ; baksida ; ledtråd (valfri)\nhund ; der Hund\nkatt ; die Katze ; feminin' });
    return h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, 'Egen kortlek'),
      h('div', { class: 'row' }, h('div', {}, h('label', {}, 'Namn'), name), h('div', {}, h('label', {}, 'Ämne'), subject)),
      h('label', {}, 'Kort'), cards,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          const parsed = lines(cards.value).map(l => l.split(/\s*[;\t]\s*/))
            .filter(p => p.length >= 2).map(([front, back, hint]) => ({ front, back, hint: hint || null }));
          if (!name.value.trim() || !parsed.length) return toast('Ange namn och minst ett kort (fram ; bak)', true);
          const deck = await run(() => api('/api/flashcards/decks', { method: 'POST',
            body: { name: name.value, subject: subject.value || null, cards: parsed } }), e.target, 'Sparad');
          if (deck) { forms.replaceChildren(); render(); showDeck(deck); }
        } }, 'Spara'),
        h('button', { onclick: () => forms.replaceChildren() }, 'Avbryt')));
  }

  async function showDeck(deck) {
    const cards = await api(`/api/flashcards/decks/${deck.id}/cards`);
    const tbody = h('tbody');
    const row = (c) => {
      const front = h('input', { value: c.front }), back = h('input', { value: c.back }), hint = h('input', { value: c.hint || '' });
      const kind = c.kind === 'CHOICE' ? 'flerval' : c.kind === 'CLOZE' ? 'lucktext' : null;
      return h('tr', {}, h('td', {}, front, kind ? h('div', { class: 'item-meta' }, `${kind} · fel alternativ: ${(c.wrongOptions || []).join(', ')}`) : null),
        h('td', {}, back), h('td', {}, hint), h('td', {}, `fack ${c.box}`),
        h('td', { style: 'white-space:nowrap' },
          h('button', { class: 'small', onclick: (e) => run(() => api(`/api/flashcards/cards/${c.id}`, { method: 'PUT',
            body: { front: front.value, back: back.value, hint: hint.value } }), e.target, 'Sparat') }, 'Spara'), ' ',
          h('button', { class: 'small danger', onclick: async (e) => {
            const r = await run(() => api(`/api/flashcards/cards/${c.id}`, { method: 'DELETE' }), e.target);
            if (r !== undefined) e.target.closest('tr').remove();
          } }, '✕')));
    };
    cards.forEach(c => tbody.append(row(c)));
    const nf = h('input', { placeholder: 'Framsida' }), nb = h('input', { placeholder: 'Baksida' }), nh = h('input', { placeholder: 'Ledtråd' });
    detail.replaceChildren(h('section', { class: 'panel' }, h('h2', {}, `${deck.name} – ${cards.length} kort`),
      h('table', {}, h('thead', {}, h('tr', {}, ['Framsida', 'Baksida', 'Ledtråd', '', ''].map(t => h('th', {}, t)))), tbody,
        h('tfoot', {}, h('tr', {}, h('td', {}, nf), h('td', {}, nb), h('td', {}, nh), h('td'),
          h('td', {}, h('button', { class: 'small primary', onclick: async (e) => {
            if (!nf.value.trim() || !nb.value.trim()) return;
            const added = await run(() => api(`/api/flashcards/decks/${deck.id}/cards`, { method: 'POST',
              body: [{ front: nf.value, back: nb.value, hint: nh.value || null }] }), e.target);
            if (added) { added.forEach(c => tbody.append(row(c))); nf.value = nb.value = nh.value = ''; nf.focus(); }
          } }, '+ Lägg till')))))));
    detail.scrollIntoView({ behavior: 'smooth', block: 'start' });
  }

  async function exportDeck(deck) {
    const res = await run(() => api(`/api/flashcards/decks/${deck.id}/export.tsv`, { raw: true }));
    if (!res || !res.ok) return;
    const blob = await res.blob();
    const a = h('a', { href: URL.createObjectURL(blob), download: `${deck.name}.tsv` });
    document.body.append(a); a.click(); a.remove();
  }

  async function quiz(deck) {
    const area = h('div', { class: 'quiz-card' });
    const controls = h('div', { class: 'toolbar', style: 'justify-content:center' });
    const status = h('div', { class: 'item-meta', style: 'text-align:center' });
    let score = { done: 0, right: 0 };
    detail.replaceChildren(h('section', { class: 'panel' }, h('h2', {}, `Öva: ${deck.name}`), area, controls, status));
    detail.scrollIntoView({ behavior: 'smooth', block: 'start' });

    async function next() {
      const res = await api(`/api/flashcards/decks/${deck.id}/next?practiceAnyway=true&deviceId=${enc(state.deviceId)}`, { raw: true });
      if (res.status === 404) { area.replaceChildren('Inga kort i leken.'); controls.replaceChildren(); return; }
      const card = await res.json();
      area.replaceChildren(card.front, card.hint ? h('div', { class: 'item-meta', style: 'font-size:14px;margin-top:8px' }, '') : null);
      const hintEl = area.querySelector('.item-meta');
      controls.replaceChildren(
        card.hint ? h('button', { onclick: () => { if (hintEl) hintEl.textContent = `Ledtråd: ${card.hint}`; } }, 'Ledtråd') : null,
        h('button', { class: 'primary', onclick: () => reveal(card) }, 'Visa svar'));
    }
    function reveal(card) {
      area.append(h('div', { class: 'answer' }, card.back));
      controls.replaceChildren(
        h('button', { onclick: () => grade(card, false) }, '✗ Fel'),
        h('button', { class: 'primary', onclick: () => grade(card, true) }, '✓ Rätt'));
    }
    async function grade(card, correct) {
      await run(() => api(`/api/flashcards/cards/${card.id}/grade?deviceId=${enc(state.deviceId)}`, { method: 'POST', body: { correct } }));
      score.done++; if (correct) score.right++;
      status.textContent = `${score.right} rätt av ${score.done}`;
      next();
    }
    next();
  }

  await render();
};

// ----- Poäng -----

views.poang = async (main) => {
  main.append(h('h1', {}, 'Poäng och veckopeng'));
  try {
    const st = await api('/api/student');
    if (st.pointsEnabled === false) main.append(h('p', { class: 'item-meta', style: 'color:var(--gold)' },
      `⏸ Poäng är avstängt för den här eleven – visas inte i chatten${T5(' eller på Tab5')}. Slå på under Inställningar → Eleven och coachen.`));
  } catch { /* visa ändå */ }
  const base = `/api/devices/${enc(state.deviceId)}/rewards`;
  const [week, events, payouts] = await Promise.all([api(base), api(`${base}/events`), api(`${base}/payouts`)]);
  const perPoint = Number(week.sekPerPoint || 0);
  main.append(h('p', { class: 'sub' },
    perPoint > 0 ? `${Math.round(1 / perPoint)} poäng = 1 kr` : 'Ingen växelkurs satt', week.weeklyCapSek ? ` · tak ${kr(week.weeklyCapSek)} per vecka` : '',
    ' · ändras med PLUGGIS_SEK_PER_POINT och PLUGGIS_WEEKLY_CAP_SEK'));
  main.append(h('div', { class: 'grid cols-4' },
    kpi('Poäng denna vecka', week.weekPoints, `vecka från ${fmtDay(week.weekStart)}`),
    kpi('Intjänat', kr(week.earnedSek)), kpi('Utbetalt', kr(week.paidSek)), kpi('Kvar att betala', kr(week.unpaidSek)),
    kpi('Streak', `${week.streakDays} d`)));

  const bonusPts = h('input', { type: 'number', min: 1, value: 20 });
  const bonusReason = h('input', { placeholder: 'T.ex. Bra jobbat på provet!' });
  const payAmount = h('input', { type: 'number', step: '0.5', placeholder: String(week.unpaidSek) });
  main.append(h('div', { class: 'grid cols-2', style: 'margin-top:16px' },
    h('section', { class: 'panel' }, h('h2', {}, 'Ge bonuspoäng'),
      h('div', { class: 'row' }, h('div', {}, h('label', {}, 'Poäng'), bonusPts), h('div', {}, h('label', {}, 'Anledning'), bonusReason)),
      h('div', { class: 'toolbar', style: 'margin-top:12px' }, h('button', { class: 'primary', onclick: async (e) => {
        const r = await run(() => api(`${base}/bonus`, { method: 'POST', body: { points: Number(bonusPts.value), reason: bonusReason.value || null } }), e.target, 'Bonus utdelad');
        if (r) route();
      } }, 'Ge bonus'))),
    h('section', { class: 'panel' }, h('h2', {}, 'Markera utbetalning'),
      h('label', {}, 'Belopp (tomt = hela det obetalda)'), payAmount,
      h('div', { class: 'toolbar', style: 'margin-top:12px' }, h('button', { class: 'primary', onclick: async (e) => {
        const amount = payAmount.value ? Number(payAmount.value) : null;
        const r = await run(() => api(`${base}/payouts`, { method: 'POST', body: { amountSek: amount, note: 'Utbetalt via webben' } }), e.target, 'Utbetalning sparad');
        if (r) route();
      } }, 'Markera utbetalt')))));

  main.append(h('div', { class: 'grid cols-2', style: 'margin-top:16px' },
    h('section', { class: 'panel' }, h('h2', {}, 'Senaste poängen'),
      events.length ? h('table', {}, h('tbody', {}, events.map(e => h('tr', {},
        h('td', {}, fmtDay(e.awardedOn)), h('td', {}, e.reason), h('td', { style: 'text-align:right;font-weight:600' }, `+${e.points}`),
        h('td', { style: 'width:1%' }, h('button', { class: 'small danger', title: 'Ta bort de här poängen', onclick: async (ev) => {
          if (!confirm(`Ta bort ${e.points} poäng (${e.reason || 'poäng'})?`)) return;
          const r = await run(() => api(`${base}/events/${e.id}`, { method: 'DELETE' }), ev.target, 'Borttaget');
          if (r !== undefined) route();
        } }, '✕'))))))
        : h('div', { class: 'empty' }, 'Inga poäng än.')),
    h('section', { class: 'panel' }, h('h2', {}, 'Utbetalningar'),
      payouts.length ? h('table', {}, h('tbody', {}, payouts.map(p => h('tr', {},
        h('td', {}, new Date(p.paidAt).toLocaleDateString('sv-SE')), h('td', {}, `vecka ${fmtDay(p.weekStart)}`),
        h('td', { style: 'text-align:right' }, kr(p.amountSek))))))
        : h('div', { class: 'empty' }, 'Inga utbetalningar än.'))));

  // Nollställ
  const alsoPayouts = h('input', { type: 'checkbox' });
  const reset = (scope) => async (e) => {
    const what = scope === 'all' ? 'ALLA poäng (även streaken)' : 'den här veckans poäng';
    if (!confirm(`Nollställa ${what}${alsoPayouts.checked ? ' och utbetalningarna' : ''}? Det går inte att ångra.`)) return;
    const r = await run(() => api(`${base}/reset`, { method: 'POST', body: { scope, payouts: alsoPayouts.checked } }), e.target);
    if (r) { toast(`Nollställt – ${r.removed} poänghändelser borttagna`); route(); }
  };
  main.append(h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Nollställ'),
    h('p', { class: 'item-meta' }, 'Till exempel efter att ha testat, eller för att börja om en ny period. Enskilda poäng tar du bort med ✕ ovan.'),
    h('label', { style: 'display:flex;gap:6px;align-items:center' }, alsoPayouts, 'Ta även bort utbetalningarna för samma period'),
    h('div', { class: 'toolbar', style: 'margin-top:10px' },
      h('button', { onclick: reset('week') }, 'Nollställ veckans poäng'),
      h('button', { class: 'danger', onclick: reset('all') }, 'Nollställ alla poäng'))));
};

// ----- Logg -----

views.logg = async (main) => {
  const level = h('select', {}, ['DEBUG', 'INFO', 'WARN', 'ERROR'].map(l => h('option', { value: l }, l)));
  level.value = store.get('lc.logLevel', 'INFO');
  const search = h('input', { placeholder: 'Sök i loggen…', style: 'max-width:260px' });
  const pause = h('input', { type: 'checkbox' });
  const view = h('div', { class: 'logview', role: 'log', 'aria-live': 'off' });
  const status = h('span', { class: 'item-meta' }, '');
  let after = 0;
  let timer = null;
  let searchTimer = null;

  const fmtTime = (iso) => {
    const d = new Date(iso);
    return d.toLocaleTimeString('sv-SE', { hour12: false }) + '.' + String(d.getMilliseconds()).padStart(3, '0');
  };

  function reset() {
    after = 0;
    view.replaceChildren();
    poll();
  }

  async function poll() {
    if (pause.checked) return;
    try {
      const q = search.value.trim();
      const data = await api(`/api/logs?after=${after}&level=${level.value}&limit=500${q ? '&q=' + enc(q) : ''}`);
      const atBottom = view.scrollHeight - view.scrollTop - view.clientHeight < 40;
      for (const l of data.lines) {
        view.append(h('span', { class: 'logline ' + l.level },
          h('span', { class: 't' }, fmtTime(l.time)), ' ',
          h('span', { class: 'lv' }, l.level), ' ',
          h('span', { class: 'lg' }, l.logger), '  ',
          l.message));
      }
      while (view.childElementCount > 2000) view.firstChild.remove();
      after = Math.max(after, data.last);
      if (atBottom && data.lines.length) view.scrollTop = view.scrollHeight;
      status.textContent = `${view.childElementCount} rader · uppdaterad ${new Date().toLocaleTimeString('sv-SE')}`;
    } catch (e) {
      status.textContent = e.message === '401' ? 'Inte inloggad – ladda om sidan och logga in' : `Fel: ${e.message}`;
    }
  }

  level.addEventListener('change', () => { store.set('lc.logLevel', level.value); reset(); });
  search.addEventListener('input', () => { clearTimeout(searchTimer); searchTimer = setTimeout(reset, 300); });
  pause.addEventListener('change', () => { if (!pause.checked) poll(); });

  main.append(h('h1', {}, 'Logg'),
    h('p', { class: 'sub' }, 'Backendens senaste 2 000 loggrader, uppdateras varannan sekund. Ljudtjänstens logg syns med docker compose logs speech.'),
    h('div', { class: 'toolbar' },
      h('label', { style: 'margin:0' }, 'Nivå '), level, search,
      h('label', { style: 'display:flex;gap:6px;align-items:center;margin:0' }, pause, 'Pausa'),
      h('button', { onclick: () => view.replaceChildren() }, 'Rensa vyn'),
      h('button', { onclick: () => { view.scrollTop = view.scrollHeight; } }, '↓ Till slutet'),
      h('span', { class: 'spacer' }), status),
    view);

  await poll();
  view.scrollTop = view.scrollHeight;
  timer = setInterval(poll, 2000);
  state.leaveView = () => clearInterval(timer);
};

// ----- Inställningar -----

// ----- Skolans kalender (InfoMentor): finns under eleven → Kalender, och som genväg i Läxor & prov -----
function schoolCalendarPanel({ onChange = () => {}, onClose = null } = {}) {
  const changed = () => onChange();
  const close = () => { if (onClose) onClose(); };
  const kid = (state.students || []).find(x => String(x.id) === String(state.studentId));
  const panel = h('div', { class: 'panel', style: 'margin-bottom:16px' }, h('h2', {}, 'Skolans kalender (InfoMentor)'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' }), ' Hämtar…'));
  (async () => {
    const st = await api('/api/calendar');
    const url = h('input', { value: st.url || '', placeholder: 'webcals://im2-api.infomentor.se/V1/CalendarV2/IcalSubscription/Subscription/…', autocomplete: 'off' });
    const only = h('input', { type: 'checkbox', checked: st.onlySchoolwork !== false });
    const status = h('p', { class: 'item-meta' }, syncText(st));
    const previewBox = h('div');
    const fileInput = h('input', { type: 'file', accept: '.ics,text/calendar', style: 'display:none' });
    let fileText = null;

    fileInput.addEventListener('change', async () => {
      const f = fileInput.files[0];
      if (!f) return;
      fileText = await f.text();
      const entries = await run(() => api('/api/calendar/preview', { method: 'POST', body: fileText }), fileBtn);
      if (entries) showPreview(entries, true);
      fileInput.value = '';
    });
    const fileBtn = h('button', { onclick: () => fileInput.click() }, '📂 Välj .ics-fil');

    function showPreview(entries, selectable) {
      if (!entries.length) { previewBox.replaceChildren(h('div', { class: 'empty' }, 'Kalendern var tom.')); return; }
      const boxes = [];
      const rows = entries.map(e => {
        const note = !e.inRange ? 'utanför tidsfönstret' : e.alreadyImported ? 'finns redan – uppdateras'
          : !e.schoolwork ? 'ser inte ut som läxa/prov' : '';
        const box = h('input', { type: 'checkbox', checked: e.inRange && (e.schoolwork || !only.checked), disabled: !e.inRange || !selectable });
        box.dataset.uid = e.uid;
        boxes.push(box);
        return h('tr', {}, h('td', {}, box), h('td', { style: 'white-space:nowrap' }, fmtDay(e.date)), h('td', {}, e.summary),
          h('td', {}, kindTag(e.kind)), h('td', { class: 'item-meta' }, note));
      });
      const willImport = () => boxes.filter(b => b.checked && !b.disabled).length;
      const count = h('span', { class: 'item-meta' }, '');
      const update = () => { count.textContent = selectable ? `${willImport()} valda` : `${entries.filter(e => e.inRange && (e.schoolwork || !only.checked)).length} importeras`; };
      boxes.forEach(b => b.addEventListener('change', update));
      update();
      previewBox.replaceChildren(
        h('table', { style: 'margin-top:12px' }, h('thead', {}, h('tr', {}, ['', 'Datum', 'Händelse', 'Typ', ''].map(t => h('th', {}, t)))), h('tbody', {}, rows)),
        h('div', { class: 'toolbar', style: 'margin-top:10px' },
          selectable ? h('button', { class: 'primary', onclick: async (e) => {
            const uids = boxes.filter(b => b.checked && !b.disabled).map(b => b.dataset.uid);
            if (!uids.length) return toast('Inget valt', true);
            const r = await run(() => api(`/api/calendar/import?uids=${enc(uids.join(','))}`, { method: 'POST', body: fileText }), e.target);
            if (r) { toast(`Importerade ${r.imported}${r.replanned ? `, planerade om ${r.replanned}` : ''}`); close(); changed(); }
          } }, 'Importera valda') : null,
          count));
    }

    panel.replaceChildren(h('h2', {}, 'Skolans kalender (InfoMentor)'),
      h('h3', {}, 'Prenumerera (synkas varje timme)'),
      h('p', { class: 'item-meta' }, 'InfoMentor: öppna kalendern, välj prenumerera/exportera och kopiera länken (webcals://…). Google Kalender: Inställningar → kalendern → "Hemlig adress i iCal-format". Länken är personlig – behandla den som ett lösenord.'),
      url,
      h('label', { style: 'display:flex;gap:6px;align-items:center' }, only, 'Bara läxor och prov (hoppa över studiedagar, lov m.m.)'),
      h('div', { class: 'toolbar', style: 'margin-top:10px' },
        h('button', { onclick: async (e) => {
          if (!url.value.trim()) return toast('Klistra in en länk', true);
          const entries = await run(() => api(`/api/calendar/preview?url=${enc(url.value.trim())}`, { method: 'POST' }), e.target);
          if (entries) showPreview(entries, false);
        } }, 'Förhandsgranska'),
        h('button', { class: 'primary', onclick: async (e) => {
          const r = await run(() => api('/api/calendar', { method: 'PUT', body: { url: url.value.trim(), onlySchoolwork: only.checked } }), e.target);
          if (r) { toast(`Sparad – importerade ${r.imported}, hoppade över ${r.skipped}${r.merged ? `, ${r.merged} dubbletter borttagna` : ''}`); status.textContent = syncText(await api('/api/calendar')); changed(); }
        } }, 'Spara och synka'),
        st.url ? h('button', { onclick: async (e) => {
          const r = await run(() => api('/api/calendar/sync', { method: 'POST' }), e.target);
          if (r) { toast(`Synkad – ${r.created || 0} nya, ${r.updated || 0} ändrade${r.merged ? `, ${r.merged} dubbletter borttagna` : ''}`); status.textContent = syncText(await api('/api/calendar')); changed(); }
        } }, '↻ Synka nu') : null,
        h('button', { onclick: async (e) => {
          const r = await run(() => api('/api/calendar/dedupe', { method: 'POST' }), e.target);
          if (r) { toast(r.merged ? `Tog bort ${r.merged} dubbletter` : 'Inga dubbletter hittades'); changed(); }
        } }, '🧹 Rensa dubbletter'),
        st.url ? h('button', { class: 'danger', onclick: async () => {
          if (!confirm('Sluta prenumerera? Redan importerade läxor ligger kvar.')) return;
          await run(() => api('/api/calendar', { method: 'DELETE' }), null, 'Prenumerationen borttagen');
          close();
        } }, 'Ta bort') : null),
      status,
      h('h3', { style: 'margin-top:16px' }, 'Eller importera en fil'),
      h('div', { class: 'toolbar' }, fileBtn, fileInput, h('span', { class: 'item-meta' }, 'Du väljer själv vilka händelser som importeras.')),
      previewBox);
  })().catch(e => panel.replaceChildren(h('h2', {}, 'Kalender'), h('div', { class: 'empty' }, e.message)));
  return panel;
}

function syncText(st) {
  if (!st.url) return 'Ingen prenumeration än.';
  if (st.lastError) return `Senaste synk misslyckades: ${st.lastError}`;
  if (!st.lastSync) return 'Prenumeration sparad – synkas varje timme.';
  const r = st.lastResult || {};
  return `Senast synkad ${new Date(st.lastSync).toLocaleString('sv-SE')}: ${r.imported ?? 0} läxor och prov (${r.created ?? 0} nya, ${r.updated ?? 0} ändrade), ${r.skipped ?? 0} annat överhoppat.`;
}

// ----- Eleven: allt som gäller den valda eleven -----

function currentStudentName() {
  return (state.students.find(x => String(x.id) === String(state.studentId)) || {}).name || 'Eleven';
}

function subnav(base, items, active) {
  return h('nav', { class: 'subnav' }, items.map(([id, label]) =>
    h('a', { href: `#${base}/${id}`, class: id === active ? 'active' : null }, label)));
}

views.elev = async (main) => {
  let s = {};
  try { s = await api('/api/student'); } catch { /* visas i panelerna */ }
  // Inställningar för eleven, i grupper. Veckorapporten nås från Översikten (och #elev/rapport).
  const items = [['planering', 'Plan och tider'], ['coachen', 'Coach och röst'], ['kalender', 'Kalender']];
  if (s.pointsEnabled !== false) items.push(['poang', 'Poäng']);
  const sub = state.sub === 'rapport' || state.sub === 'rost' ? state.sub : items.some(([id]) => id === state.sub) ? state.sub : 'planering';
  if (sub === 'rapport') {
    main.append(h('div', { class: 'toolbar' }, h('a', { class: 'btn small', href: '#oversikt' }, '‹ Översikt')), weeklyReport());
    return;
  }
  main.append(h('h1', {}, `Inställningar för ${currentStudentName()}`), subnav('elev', items, sub === 'rost' ? 'coachen' : sub));
  if (sub === 'coachen' || sub === 'rost') main.append(studentPanel(), h('div', { style: 'height:16px' }), voicePanel(), readAloudPanel(s));
  else if (sub === 'planering') main.append(planningPanel());
  else if (sub === 'kalender') {
    main.append(schoolCalendarPanel({ onChange: () => loadHomework(false).catch(() => {}) }),
      h('p', { class: 'item-meta', style: 'margin:-4px 0 16px' }, 'Läxor och prov hämtas härifrån till Pluggis. Nedan: Pluggis plan ut till Google Kalender.'),
      googlePanel());
  }
  else if (sub === 'poang') { const box = h('div'); await views.poang(box); box.querySelector('h1')?.remove(); main.append(box); }
};

// ----- Guide: hur allt fungerar, vilka nycklar som behövs och hur man skaffar och lägger in dem -----

views.guide = async (main) => {
  const L = (sv, en) => (window.I18N && I18N.lang === 'en' ? en : sv);
  const owner = isOwner();
  const [fam, kids, cb, cal] = await Promise.all([api('/api/family').catch(() => ({})), api('/api/students').catch(() => []),
    owner ? api('/api/claude').catch(() => ({})) : Promise.resolve({}), api('/api/calendar').catch(() => ({}))]);
  const viaSubscription = owner && cb.mode && cb.mode !== 'api' && cb.token;
  const origin = location.origin;
  const ext = (href, text) => h('a', { href, target: '_blank', rel: 'noopener' }, text || href.replace(/^https?:\/\//, ''));
  const go = (hash, text) => h('a', { href: hash }, text);
  const code = (t) => h('code', {}, t);
  const steps = (...items) => h('ol', { class: 'guide-steps' }, items.map(i => h('li', {}, ...[].concat(i))));
  const section = (id, title, open, ...body) => h('details', { class: 'guide-sec', id: `g-${id}`, open: open || null },
    h('summary', {}, title), h('div', { class: 'guide-body' }, ...body));
  const note = (...t) => h('p', { class: 'item-meta' }, ...t);

  // Kom igång: det som är gjort är bockat (läses från servern)
  const hasClaude = !!(fam.claudeKey || fam.envClaude || viaSubscription);
  const check = (done, text, link) => h('li', { class: done ? 'done' : '' }, h('span', { class: 'guide-tick' }, done ? '✓' : '○'), ' ', text,
    link && !done ? h('span', {}, ' – ', link) : null);
  const firstKid = kids[0];
  main.append(h('h1', {}, L('Guide', 'Guide')),
    h('p', { class: 'sub' }, L('Så fungerar Pluggis, vilka nycklar ni behöver och hur ni skaffar och lägger in dem.',
      'How Pluggis works, which keys you need and how to get and enter them.')),
    h('section', { class: 'panel' }, h('h2', {}, L('Kom igång', 'Getting started')),
      h('ul', { class: 'guide-check' },
        check(true, L('Konto skapat och godkänt', 'Account created and approved')),
        check(hasClaude, owner ? L('Claude: API-nyckel eller ditt Pro/Max-abonnemang (krävs)', 'Claude: API key or your Pro/Max subscription (required)')
          : L('Claude-nyckel inlagd (krävs)', 'Claude key added (required)'), go(owner ? '#guide/abonnemang' : '#system/familj', L('Lägg in den', 'Add it'))),
        check(!!fam.azureKey || owner, L('Azure-nyckel för naturligare röster (valfritt)', 'Azure key for more natural voices (optional)'), go('#guide/azure', L('se nedan', 'see below'))),
        check(kids.length > 0, L('Minst en elev med kod', 'At least one student with a code'), go('#system/elever', L('Elever och koder', 'Students and codes'))),
        check(!!cal.url, L('Skolans kalender kopplad, t.ex. InfoMentor (valfritt)', "The school's calendar connected, e.g. InfoMentor (optional)"), go('#guide/kalender', L('Så gör du', 'How'))),
        check(false, L('Eleven har appen på telefonen och/eller Tab5:an kopplad', 'The student has the app on the phone and/or the Tab5 connected')))),

    section('hur', L('Så fungerar Pluggis', 'How Pluggis works'), true,
      h('p', {}, L('Pluggis är en läxcoach som bygger på Claude (AI från Anthropic). Den har tre delar:', 'Pluggis is a homework coach built on Claude (AI from Anthropic). It has three parts:')),
      h('ul', {},
        h('li', {}, h('strong', {}, L('Föräldravyn', 'The parent view')), L(' (det här): lägg in läxor och prov, fota sidor ur boken, följ planen och ställ in allt.', ' (this): add homework and tests, photograph pages from the book, follow the plan and set everything up.')),
        h('li', {}, h('strong', {}, L('Elevappen', 'The student app')), L(' i elevens telefon: coachen, planen för dagen, lyssna med frågor, övningar och testprov. Eleven loggar in med sin kod.', " on the student's phone: the coach, today's plan, listening with questions, exercises and mock tests. The student logs in with their code.")),
        h('li', {}, h('strong', {}, 'Tab5'), L(' (valfritt): en skrivbordsskärm utan appar och notiser – samma sak som elevappen, utan distraktioner.', ' (optional): a desk screen without apps or notifications – the same as the student app, without distractions.'))),
      h('p', {}, L('Allt Claude gör åt er – svarar som coach, läser foton av sidor, gör planer, frågor och prov – går via ', 'Everything Claude does for you – answering as the coach, reading photos of pages, making plans, questions and tests – goes via '),
        h('strong', {}, owner ? L('din Claude-nyckel eller ditt abonnemang', 'your Claude key or your subscription') : L('er egen Claude-nyckel', 'your own Claude key')), L('. Ni betalar för det ni använder direkt till Anthropic. Uppläsningen sker med Piper på servern, eller med Azure om ni lägger in en nyckel.', '. You pay for what you use directly to Anthropic. Reading aloud is done by Piper on the server, or by Azure if you add a key.'))),

    section('claude', owner ? L('1. Claude-nyckel (eller ditt abonnemang)', '1. Claude key (or your subscription)') : L('1. Claude-nyckel (krävs)', '1. Claude key (required)'), !hasClaude,
      owner ? note(L('Har du Claude Pro eller Max räcker abonnemanget för din familj – då behövs ingen API-nyckel. Se ', 'If you have Claude Pro or Max, the subscription is enough for your family – then no API key is needed. See '),
        go('#guide/abonnemang', L('Claude på ditt abonnemang', 'Claude on your subscription')), L(' längre ner.', ' further down.')) : null,
      h('p', {}, L('En API-nyckel från Anthropic. Den börjar med ', 'An API key from Anthropic. It starts with '), code('sk-ant-'), '.'),
      owner ? null : h('div', { class: 'who-bar', style: 'border-color:var(--gold)' },
        h('strong', {}, L('Ett Claude-abonnemang (Pro eller Max) räcker inte här. ', 'A Claude subscription (Pro or Max) is not enough here. ')),
        L('Abonnemanget är personligt och får inte användas av en tjänst som någon annan kör, som den här servern. Ni behöver en API-nyckel från Anthropic Console – den betalas per användning och är fristående från ett eventuellt abonnemang.',
          "The subscription is personal and may not be used by a service someone else runs, like this server. You need an API key from the Anthropic Console – it is paid per use and separate from any subscription.")),
      steps(
        [L('Gå till ', 'Go to '), ext('https://console.anthropic.com'), L(' och skapa ett konto (eller logga in).', ' and create an account (or log in).')],
        [L('Under ', 'Under '), h('strong', {}, 'Billing'), L(': lägg in betalkort och ', ': add a card and '), h('strong', {}, L('köp krediter', 'buy credits')),
          L(' – t.ex. 10 dollar (ca 100 kr) räcker en elev ungefär en till två månader. Pluggis fungerar bara så länge det finns krediter kvar. Slå gärna på ', ' – e.g. 10 dollars lasts one student roughly one to two months. Pluggis only works while there are credits left. Consider turning on '),
          h('strong', {}, 'auto-reload'), L(' så fylls det på av sig självt.', ' so it tops up by itself.')],
        [L('Under ', 'Under '), h('strong', {}, 'Limits'), L(': sätt gärna en månadsgräns, så vet ni att det aldrig blir dyrare än så.', ": consider setting a monthly limit, so you know it never costs more than that.")],
        [L('Under ', 'Under '), h('strong', {}, 'API Keys'), L(' → ', ' → '), h('strong', {}, 'Create Key'), L('. Ge den ett namn, t.ex. Pluggis, och kopiera nyckeln direkt – den visas bara en gång.', '. Give it a name, e.g. Pluggis, and copy the key right away – it is only shown once.')],
        [L('Här i Pluggis: ', 'Here in Pluggis: '), go('#system/familj', L('System → Familj och nycklar', 'System → Family and keys')), L(', klistra in nyckeln under Claude och tryck ', ', paste the key under Claude and press '), h('strong', {}, L('Spara', 'Save')), L(', sedan ', ', then '), h('strong', {}, L('Testa', 'Test')), '.']),
      note(L('Nyckeln sparas krypterad och visas aldrig igen – bara slutet.', 'The key is stored encrypted and never shown again – only the end.')),

      h('h3', {}, L('Vad kostar det?', 'What does it cost?')),
      h('p', {}, L('Ni betalar Anthropic per användning (i dollar). Ungefär, per elev och månad:', 'You pay Anthropic per use (in dollars). Roughly, per student and month:')),
      h('table', { class: 'guide-table' },
        h('tr', {}, h('th', {}, L('Användning', 'Use')), h('th', {}, L('Per månad', 'Per month'))),
        h('tr', {}, h('td', {}, L('Lite – några pass i veckan', 'Light – a few sessions a week')), h('td', {}, L('ca 25 kr', 'about $2.5'))),
        h('tr', {}, h('td', {}, L('Vanligt – plugg de flesta dagar', 'Normal – studying most days')), h('td', {}, h('strong', {}, L('ca 60 kr', 'about $6')))),
        h('tr', {}, h('td', {}, L('Mycket – inför prov, många testprov och foton', 'A lot – before tests, many mock tests and photos')), h('td', {}, L('ca 100–150 kr', 'about $10–15')))),
      h('table', { class: 'guide-table' },
        h('tr', {}, h('th', {}, L('Det kostar mest', 'What costs the most')), h('th', {}, L('Ungefär', 'Roughly'))),
        h('tr', {}, h('td', {}, L('Ett testprov (största modellen)', 'A mock test (largest model)')), h('td', {}, L('ca 1 kr', 'about $0.11'))),
        h('tr', {}, h('td', {}, L('En ny plan för en läxa', 'A new plan for a homework')), h('td', {}, L('ca 40 öre', 'about $0.04'))),
        h('tr', {}, h('td', {}, L('En övning (quiz, para ihop, lucktext …)', 'An exercise (quiz, match, gap fill …)')), h('td', {}, L('ca 20 öre', 'about $0.02'))),
        h('tr', {}, h('td', {}, L('Ett foto av en sida', 'A photo of a page')), h('td', {}, L('ca 15 öre', 'about $0.015'))),
        h('tr', {}, h('td', {}, L('Ett svar från coachen', 'A reply from the coach')), h('td', {}, L('under 1 öre', 'under $0.001')))),
      note(L('En uppskattning med Anthropics priser och en dollar på ca 10 kr – det verkliga beror på hur mycket eleven pluggar och hur långa läxorna är. Exakt vad ni använt ser ni under ', "An estimate with Anthropic's prices and a dollar at about 10 SEK – the real cost depends on how much the student studies and how long the homework is. Exactly what you've used is shown under "),
        go('#system/kostnad', L('System → Kostnad', 'System → Cost')), L('. Sätt en månadsgräns under Limits i Anthropic Console, så blir det aldrig dyrare än ni bestämt. Azure-rösterna och Google Kalender är gratis.', '. Set a monthly limit under Limits in the Anthropic Console, so it never costs more than you decided. The Azure voices and Google Calendar are free.'))),

    section('azure', L('2. Azure-röster (valfritt)', '2. Azure voices (optional)'), false,
      h('p', {}, L('Naturligare röster för uppläsningen (t.ex. Sofie och Mattias, och röster för engelska, spanska, tyska och franska). Utan nyckel används Piper.',
        'More natural voices for reading aloud (e.g. Sofie and Mattias, and voices for English, Spanish, German and French). Without a key Piper is used.')),
      steps(
        [L('Gå till ', 'Go to '), ext('https://portal.azure.com'), L(' och logga in med ett Microsoft-konto.', ' and log in with a Microsoft account.')],
        [h('strong', {}, L('Skapa en resurs', 'Create a resource')), ' → ', L('sök på ', 'search for '), h('strong', {}, 'Speech'), ' → ', h('strong', {}, L('Skapa', 'Create')), '.'],
        [L('Resursgrupp: skapa en ny, t.ex. ', 'Resource group: create a new one, e.g. '), code('pluggis'), L('. Region: ', '. Region: '), h('strong', {}, 'Sweden Central'), L('. Prisnivå: ', '. Pricing tier: '), h('strong', {}, 'Free F0'),
          L(' – gratis, 500 000 tecken i månaden, och kan inte debiteras.', ' – free, 500,000 characters a month, and cannot be charged.')],
        [L('När resursen är klar: ', 'When the resource is ready: '), h('strong', {}, L('Nycklar och slutpunkt', 'Keys and Endpoint')), L(' – kopiera ', ' – copy '), h('strong', {}, 'KEY 1'), L(' och ', ' and '), h('strong', {}, L('Plats/region', 'Location/region')), L(' (t.ex. ', ' (e.g. '), code('swedencentral'), ').'],
        [go('#system/familj', L('System → Familj och nycklar', 'System → Family and keys')), L(': klistra in nyckeln och regionen under Azure, ', ': paste the key and the region under Azure, '), h('strong', {}, L('Spara', 'Save')), L(' och ', ' and '), h('strong', {}, L('Testa', 'Test')), '.'],
        [L('Välj röst under ', 'Choose the voice under '), go('#elev/coachen', L('Eleven → Coach och röst', 'The student → Coach and voice')), '.']),
      note(L('Bara text skickas till Azure (det som ska läsas upp), aldrig elevens röst. Tar gratisgränsen slut tar Piper över av sig själv.', "Only text is sent to Azure (what is to be read aloud), never the student's voice. If the free limit runs out, Piper takes over by itself."))),

    section('elever', L('3. Elever och koder', '3. Students and codes'), false,
      h('p', {}, L('Varje elev har en egen kod på 10 tecken (visas i två grupper, t.ex. K7M2Q 8HXR4 – mellanslaget behöver inte skrivas). Den är elevens inloggning i appen och på Tab5:an.', "Each student has their own 10-character code (shown in two groups, e.g. K7M2Q 8HXR4 – the space doesn't need to be typed). It is the student's login in the app and on the Tab5.")),
      steps(
        [go('#system/elever', L('System → Elever och koder', 'System → Students and codes')), L(': lägg till en elev per barn (namnet räcker).', ': add a student per child (the name is enough).')],
        L('Koden visas där. Ny kod gör den gamla ogiltig direkt (om den kommit bort).', 'The code is shown there. New code makes the old one invalid immediately (if it got lost).'),
        L('Välj vilken elev du tittar på uppe till vänster. Läxor, plan och inställningar gäller den valda eleven.', "Choose which student you're looking at top left. Homework, plan and settings apply to the chosen student.")),
      firstKid ? note(L('Elevappens adress med koden: ', "The student app's address with the code: "), code(`${origin}/elev#k=${firstKid.code}`)) : null),

    section('kalender', L('4. Skolans kalender – läxor och prov in automatiskt', "4. The school's calendar – homework and tests in automatically"), false,
      h('p', {}, L('Pluggis kan hämta läxor och prov från skolans kalender och planera dem direkt. Det fungerar med InfoMentor och alla tjänster som har en kalenderprenumeration (iCal/webcal), t.ex. Google Classroom, Teams/Outlook, Schoolsoft, Unikum och Vklass.',
        "Pluggis can fetch homework and tests from the school's calendar and plan them right away. It works with InfoMentor and any service with a calendar subscription (iCal/webcal), e.g. Google Classroom, Teams/Outlook, Schoolsoft, Unikum and Vklass.")),
      h('h3', {}, 'InfoMentor'),
      steps(
        [L('Logga in på ', 'Log in at '), ext('https://hub.infomentor.se'), L(' (som förälder eller som eleven).', ' (as a parent or as the student).')],
        [L('Gå till ', 'Go to '), h('strong', {}, L('Kalender', 'Calendar')), '.'],
        [L('Tryck ', 'Press '), h('strong', {}, L('Prenumerera', 'Subscribe')), L(' och kopiera länken som visas (den börjar med ', ' and copy the link shown (it starts with '), code('webcal://'), L(' eller ', ' or '), code('https://'), ').'],
        [L('Här i Pluggis: välj eleven uppe till vänster och gå till ', 'Here in Pluggis: choose the student top left and go to '), go('#elev/kalender', L('Eleven → Kalender', 'The student → Calendar')),
          L('. Klistra in länken och tryck ', '. Paste the link and press '), h('strong', {}, L('Spara och synka', 'Save and sync')), '.'],
        L('Läxor och prov dyker upp under Läxor & prov, och Pluggis gör en plan för dem. Kalendern synkas varje timme.', 'Homework and tests appear under Homework & tests, and Pluggis makes a plan for them. The calendar is synced every hour.')),
      h('h3', {}, L('Andra skolplattformar', 'Other school platforms')),
      h('p', {}, L('Leta efter Prenumerera, Exportera kalender, iCal eller webcal i kalendern och gör likadant. Går det bara att ladda ner en .ics-fil kan den laddas upp på samma ställe.',
        "Look for Subscribe, Export calendar, iCal or webcal in the calendar and do the same. If you can only download an .ics file, it can be uploaded in the same place.")),
      note(L('Länken är personlig – behandla den som ett lösenord. Den sparas bara i Pluggis. Varje elev har sin egen kalender.', "The link is personal – treat it like a password. It is only stored in Pluggis. Each student has their own calendar."))),

    section('google', L('Google Kalender (valfritt)', 'Google Calendar (optional)'), false,
      steps(
        [ext('https://console.cloud.google.com'), L(': skapa ett projekt och aktivera ', ': create a project and enable the '), h('strong', {}, 'Google Calendar API'), '.'],
        [h('strong', {}, 'IAM → Service Accounts'), L(': skapa ett tjänstekonto → Keys → Add key → JSON.', ': create a service account → Keys → Add key → JSON.')],
        [L('Ladda upp JSON-filen under ', 'Upload the JSON file under '), go('#system/familj', L('System → Familj och nycklar', 'System → Family and keys')), L(' → Google Kalender. Där visas tjänstekontots adress.', " → Google Calendar. The service account's address is shown there.")],
        L('Dela elevens kalender med tjänstekontots adress (Gör ändringar i händelser) och klistra in kalender-ID:t under Eleven → Kalender.', "Share the student's calendar with the service account's address (Make changes to events) and paste the calendar ID under The student → Calendar."))),

    section('app', L('5. Elevappen på telefonen', '5. The student app on the phone'), false,
      steps(
        [L('Öppna ', 'Open '), code(`${origin}/elev`), L(' (eller ', ' (or '), code(`${origin}/`), L(') i elevens telefon och skriv elevens kod.', ") on the student's phone and enter the student's code.")],
        [h('strong', {}, 'iPhone'), L(': öppna i Safari → ', ': open in Safari → '), h('strong', {}, L('Dela', 'Share')), ' (□↑) → ', h('strong', {}, L('Lägg till på hemskärmen', 'Add to Home Screen')), '.'],
        [h('strong', {}, 'Android'), L(': öppna i Chrome → menyn ⋮ → ', ': open in Chrome → the ⋮ menu → '), h('strong', {}, L('Installera app', 'Install app')), L(' (eller Lägg till på startskärmen).', ' (or Add to Home screen).')],
        L('Appen på hemskärmen har sin egen inloggning – skriv koden en gång till där första gången.', 'The home screen app has its own login – enter the code once more there the first time.')),
      note(L('Lägg gärna in föräldravyn likadant i din egen telefon (den här adressen).', 'You can add the parent view the same way on your own phone (this address).'))),

    section('tab5', L('6. Tab5-skärmen (valfritt)', '6. The Tab5 screen (optional)'), false,
      h('p', {}, L('M5Stack Tab5 är en liten skärm för skrivbordet som bara kan köra Pluggis.', 'The M5Stack Tab5 is a small desk screen that can only run Pluggis.')),
      steps(
        L('Koppla Tab5:an till WiFi (⚙ på skärmen).', 'Connect the Tab5 to WiFi (⚙ on the screen).'),
        [L('Server: skriv ', 'Server: enter '), code(origin.replace(/^https?:\/\//, location.protocol === 'https:' ? 'https://' : '')),
          location.protocol === 'https:' ? L(' (med https:// först).', ' (with https:// first).') : L(' (adressen du når den här sidan på).', ' (the address you reach this page on).')],
        L('Kod: elevens kod (samma som i appen).', "Code: the student's code (the same as in the app)."),
        L('Ny programvara hämtas under ⚙ → Firmware → Leta efter uppdatering.', 'New software is fetched under ⚙ → Firmware → Check for update.'))),

    section('foraldrar', L('7. Fler föräldrar', '7. More parents'), false,
      h('p', {}, L('Under ', 'Under '), go('#system/familj', L('System → Familj och nycklar', 'System → Family and keys')),
        L(' kan du bjuda in den andra föräldern med e-post. Hen får ett mejl och väljer ett eget lösenord. Båda ser samma familj.',
          ' you can invite the other parent by email. They get an email and choose their own password. Both see the same family.'))),

    section('problem', L('Om något inte fungerar', "If something doesn't work"), false,
      h('ul', {},
        h('li', {}, h('strong', {}, L('"Familjen har ingen Claude-nyckel"', '"The family has no Claude key"')), L(' – lägg in nyckeln (steg 1).', ' – add the key (step 1).')),
        h('li', {}, h('strong', {}, L('Testa säger fel på nyckeln', 'Test says the key is wrong')), L(' – kopiera om den från Anthropic Console (hela nyckeln, inga mellanslag), och kolla att det finns krediter under Billing.', ' – copy it again from the Anthropic Console (the whole key, no spaces), and check there are credits under Billing.')),
        h('li', {}, h('strong', {}, L('Eleven kommer inte in', "The student can't get in")), L(' – kolla koden under Elever och koder. För många fel försök spärrar en stund.', ' – check the code under Students and codes. Too many wrong attempts block for a while.')),
        h('li', {}, h('strong', {}, L('Glömt lösenordet', 'Forgot the password')), L(' – "Glömt lösenordet?" på inloggningssidan skickar en länk med e-post.', ' – "Forgot your password?" on the login page sends a link by email.')))));

  // #guide/claude m.fl.: öppna och visa det avsnittet
  if (state.sub) setTimeout(() => {
    const d = document.getElementById(`g-${state.sub}`);
    if (d) { d.open = true; d.scrollIntoView({ behavior: 'smooth', block: 'start' }); }
  }, 50);
  if (!owner) return;

  // ---- Bara för den som kör servern ----
  main.append(h('h2', { style: 'margin-top:28px' }, L('För dig som kör servern', 'For you who run the server')),
    section('server', L('Servern och .env', 'The server and .env'), false,
      h('p', {}, L('Pluggis körs i Docker. Hemligheter som bara servern behöver ligger i ', 'Pluggis runs in Docker. Secrets only the server needs are in '), code('.env'),
        L(' bredvid docker-compose.yml – allt annat ställs in här i admin.', ' next to docker-compose.yml – everything else is set here in admin.')),
      h('table', { class: 'guide-table' },
        h('tr', {}, h('th', {}, L('I .env', 'In .env')), h('th', {}, L('Krävs', 'Required')), h('th', {}, L('Vad', 'What'))),
        [[code('PLUGGIS_ADMIN_PASSWORD'), L('Första gången', 'The first time'), L('Ditt lösenord till föräldravyn. Sparas krypterat; raden kan tas bort efteråt.', 'Your parent view password. Stored hashed; the line can be removed afterwards.')],
          [code('PLUGGIS_ADMIN_EMAIL'), L('Nej', 'No'), L('Din e-post för inloggningen (annars "admin").', 'Your login email (otherwise "admin").')],
          [code('PLUGGIS_SECRET_KEY'), L('Rekommenderas', 'Recommended'), [L('Krypterar familjernas nycklar. Skapa med ', "Encrypts the families' keys. Create with "), code('openssl rand -base64 32'), L('. Byt den aldrig efteråt.', '. Never change it afterwards.')]],
          [code('ANTHROPIC_API_KEY'), L('Nej', 'No'), L('Din Claude-nyckel – kan i stället läggas in under Familj och nycklar.', 'Your Claude key – can be added under Family and keys instead.')],
          [code('CLAUDE_CODE_OAUTH_TOKEN'), L('Nej', 'No'), L('Gammalt sätt för abonnemanget – lägg hellre in token under Familj och nycklar (se nedan).', 'Old way for the subscription – better to add the token under Family and keys (see below).')],
          [code('AZURE_SPEECH_KEY'), L('Nej', 'No'), L('Gammalt sätt för Azure – lägg hellre in den under Familj och nycklar.', 'Old way for Azure – better to add it under Family and keys.')]]
          .map(([a, b, c]) => h('tr', {}, h('td', {}, a), h('td', {}, b), h('td', {}, ...[].concat(c))))),
      steps(
        [L('Uppdatera: ', 'Update: '), code('/srv/samba/share/pluggis/scripts/update.sh'), L(' – hämtar senaste versionen och startar om.', ' – fetches the latest version and restarts.')],
        [L('Logg: ', 'Log: '), go('#system/logg', L('System → Logg', 'System → Log')), L(' eller ', ' or '), code('sudo docker compose logs -f pluggis'), '.'])),

    section('epost', L('E-post (för nya familjer och glömt lösenord)', 'Email (for new families and forgotten passwords)'), false,
      steps(
        [L('Med Gmail: aktivera tvåstegsverifiering och skapa ett ', 'With Gmail: turn on 2-step verification and create an '), h('strong', {}, L('applösenord', 'app password')), L(' på ', ' at '), ext('https://myaccount.google.com/apppasswords'), '.'],
        [go('#system/server', L('System → Server och e-post', 'System → Server and email')), L(': serverns adress (t.ex. Funnel-adressen), ', ": the server's address (e.g. the Funnel address), "), code('smtp.gmail.com'), L(' port ', ' port '), code('587'), L(', din Gmail-adress och applösenordet.', ', your Gmail address and the app password.')],
        [h('strong', {}, L('Skicka testmejl till mig', 'Send a test email to me')), L(' visar att det fungerar.', ' shows that it works.')])),

    section('familjer', L('Nya familjer', 'New families'), false,
      steps(
        L('Ge familjen adressen till föräldravyn. De väljer "Skapa konto för en ny familj".', 'Give the family the address of the parent view. They choose "Create an account for a new family".'),
        [L('Du får ett mejl. Godkänn under ', 'You get an email. Approve under '), go('#system/familjer', L('System → Familjer', 'System → Families')), '.'],
        L('De lägger in sin egen Claude-nyckel (och Azure) – din nyckel och ditt abonnemang används aldrig för dem.', 'They add their own Claude key (and Azure) – your key and your subscription are never used for them.')),
      note(L('Du lagrar andra familjers barns uppgifter – säkerhetskopiorna innehåller allas data.', "You store other families' children's data – the backups contain everyone's data."))),

    section('funnel', L('Nå servern utanför hemmet (Tailscale Funnel)', 'Reach the server outside home (Tailscale Funnel)'), false,
      steps(
        [L('På servern: ', 'On the server: '), code('curl -fsSL https://tailscale.com/install.sh | sh'), L(' och ', ' and '), code('sudo tailscale up'), '.'],
        [code('sudo tailscale funnel --bg 8080'), L(' – godkänn i webbläsaren första gången.', ' – approve in the browser the first time.')],
        [code('tailscale funnel status'), L(' visar adressen, t.ex. ', ' shows the address, e.g. '), code('https://datorn.tail1234.ts.net'), '.'],
        L('Ange den som serverns adress under Server och e-post, och som server på Tab5:an.', "Enter it as the server's address under Server and email, and as the server on the Tab5."))),

    section('abonnemang', L('Claude på ditt abonnemang (bara din familj)', 'Claude on your subscription (only your family)'), false,
      h('p', {}, h('strong', {}, L('Claude Pro eller Max räcker – då behövs ingen API-nyckel. ', 'Claude Pro or Max is enough – then no API key is needed. ')),
        L('Läget ', 'The mode '), code('claude-code'), L(' kör allt på abonnemanget. Vill du ha snabbast möjliga röst kan du välja ', ' runs everything on the subscription. If you want the fastest possible voice you can choose '), code('hybrid'),
        L(': coachens röst via en API-nyckel, resten via abonnemanget (då behövs båda). Max ger mer utrymme än Pro om flera i familjen pluggar mycket.',
          ': the coach voice via an API key, the rest via the subscription (then you need both). Max gives more room than Pro if several in the family study a lot.')),
      note(L('Pluggis kör Claude Code (', 'Pluggis runs Claude Code ('), code('claude -p'), L(') på din server. Den användningen räknas mot abonnemangets gränser för Claude Code och Agent SDK – läs ', ') on your server. That usage counts against the subscription limits for Claude Code and the Agent SDK – see '),
        ext('https://support.claude.com/en/articles/15036540-use-the-claude-plan-usage-limits', L('Anthropics hjälpartikel', "Anthropic's help article")),
        L('. Abonnemanget är bara för dig och din familj – andra familjer på servern kör alltid sin egen API-nyckel.', '. The subscription is only for you and your family – other families on the server always use their own API key.')),
      steps(
        [L('På en dator med Node: ', 'On a computer with Node: '), code('npm install -g @anthropic-ai/claude-code'), '.'],
        [code('claude setup-token'), L(' – logga in i webbläsaren; en token som börjar med ', ' – log in in the browser; a token starting with '), code('sk-ant-oat01-'), L(' skrivs ut (gäller ett år).', ' is printed (valid for a year).')],
        [L('Klistra in den under ', 'Paste it under '), go('#system/familj', L('System → Familj och nycklar', 'System → Family and keys')), L(' → Claude-abonnemang och tryck Spara.', ' → Claude subscription and press Save.')],
        [L('Välj ', 'Choose '), h('strong', {}, L('Abonnemang', 'Subscription')), L(' (eller Hybrid) under ', ' (or Hybrid) under '), go('#system/kostnad', L('System → Claude och kostnad', 'System → Claude and cost')), '.']),
      null));
};

// ----- System: sådant som gäller hela Pluggis -----

views.system = async (main) => {
  const owner = isOwner();
  // Ägaren (den som kör servern) ser även familjer, e-post, logg och säkerhetskopior
  const items = [['familj', 'Familj och nycklar'], ['elever', 'Elever och koder'], ['kostnad', owner ? 'Claude och kostnad' : 'Kostnad'],
    ['anslutning', 'Inloggning'], ['tab5', 'Tab5']];
  if (owner) items.splice(1, 0, ['familjer', 'Familjer']), items.push(['server', 'Server och e-post'], ['logg', 'Logg'], ['backup', 'Säkerhetskopior']);
  const sub = items.some(([id]) => id === state.sub) ? state.sub : 'familj';
  main.append(h('h1', {}, owner ? 'System' : 'Familj och inställningar'), subnav('system', items, sub));
  const box = h('div');
  if (sub === 'familj') box.append(familyPanel());
  else if (sub === 'familjer') box.append(familiesPanel());
  else if (sub === 'server') box.append(serverPanel());
  else if (sub === 'elever') box.append(studentsPanel());
  else if (sub === 'kostnad') await views.kostnad(box);
  else if (sub === 'logg') await views.logg(box);
  else if (sub === 'anslutning') box.append(connectionPanel());
  else if (sub === 'tab5') box.append(tab5Panel());
  else if (sub === 'backup') box.append(backupPanel());
  box.querySelector('h1')?.remove();
  main.append(box);
};

/** Säkerhetskopior av databasen: varje natt och med knappen, de senaste sparas på servern. */
/** Läget för Claude-abonnemanget: nådd, nära, ok eller okänt – med "Kolla nu". */
function subscriptionBox(st, refresh) {
  const sub = st.subscription || {};
  const typeName = { five_hour: '5-timmarsgränsen', seven_day: 'veckogränsen', seven_day_opus: 'veckogränsen (Opus)' }[sub.type] || 'gränsen';
  const resets = sub.resetsAt ? new Date(sub.resetsAt).toLocaleString(I18N.locale(), { weekday: 'short', hour: '2-digit', minute: '2-digit' }) : null;
  const used = sub.utilization != null ? ` · ${Math.round(sub.utilization * 100)} % använt` : '';
  const checked = sub.updatedAt ? ` · kollat ${new Date(sub.updatedAt).toLocaleString(I18N.locale(), { weekday: 'short', hour: '2-digit', minute: '2-digit' })}` : '';
  const style = (bg, fg) => `margin:10px 0;padding:10px 12px;border-radius:10px;background:${bg};color:${fg}`;
  let box;
  if (sub.reached) {
    box = h('div', { style: style('#fde8e7', '#8a1f1a') }, h('strong', {}, `⛔ Abonnemangets ${typeName} är nådd`),
      resets ? ` – släpper ${resets}.` : ' – när den släpper vet vi inte än.',
      st.apiKey && st.mode === 'hybrid' ? ' API-nyckeln tar jobben så länge.' : st.apiKey ? ' Välj Hybrid nedan så tar API-nyckeln jobben så länge.' : ' Eleven får veta det i appen och på Tab5.');
  } else if (sub.near) {
    box = h('div', { style: style('#fff4dc', '#7a5200') }, h('strong', {}, `⚠️ Nära ${typeName}`), used, resets ? ` · nollställs ${resets}` : '',
      st.apiKey && st.mode !== 'hybrid' ? '. Välj Hybrid så tar API-nyckeln över om gränsen nås.' : '.');
  } else if (sub.status && sub.status !== 'unknown') {
    box = h('p', { class: 'item-meta' }, '✅ Abonnemanget går', used, resets ? ` · nollställs ${resets}` : '', checked);
  } else {
    box = h('p', { class: 'item-meta' }, 'Abonnemangets läge är inte känt än – det syns efter nästa anrop via abonnemanget, eller tryck Kolla nu.');
  }
  const btn = h('button', { class: 'small', style: 'margin-left:8px', onclick: async (e) => {
    const r = await run(() => api('/api/claude/subscription/check', { method: 'POST' }), e.target, 'Kollat');
    if (r) refresh();
  } }, '🔄 Kolla nu');
  return h('div', {}, box, usageBars(sub.usage), h('div', { class: 'item-meta' }, 'Ett litet anrop via abonnemanget visar läget just nu.', btn));
}

/** 5-timmarsgränsen och veckogränsen i procent, med när de nollställs. */
function usageBars(u) {
  if (!u) return null;
  if (u.error === 'token') {
    return h('p', { class: 'item-meta' }, 'Procenten för 5 timmar och vecka går inte att läsa med en token från "claude setup-token" (den får bara köra Claude). ',
      'Den visas här när Claude Code själv rapporterar den, vilket brukar ske när gränsen närmar sig. Hela bilden finns i Claude-appen under Inställningar → Användning.');
  }
  if (u.error && !u.fiveHour && !u.sevenDay) {
    return h('p', { class: 'item-meta' }, `Procent av gränsen går inte att hämta just nu (${u.error}).`);
  }
  const when = (iso) => iso ? new Date(iso).toLocaleString(I18N.locale(), { weekday: 'short', hour: '2-digit', minute: '2-digit' }) : null;
  const row = (label, w) => {
    if (!w) return null;
    const p = Math.max(0, Math.min(100, w.percent || 0));
    const color = p >= 90 ? '#d64541' : p >= 75 ? '#e8a317' : '#2e9e5b';
    return h('div', { style: 'margin:8px 0' },
      h('div', { style: 'display:flex;justify-content:space-between;font-size:14px' },
        h('span', {}, h('strong', {}, label), `  ${p} %`), h('span', { class: 'item-meta' }, w.resetsAt ? `nollställs ${when(w.resetsAt)}` : '')),
      h('div', { style: 'height:10px;border-radius:5px;background:var(--line, #e5e5e5);overflow:hidden;margin-top:4px' },
        h('div', { style: `height:100%;width:${p}%;background:${color}` })));
  };
  return h('div', { style: 'margin:6px 0 10px' }, row('5 timmar', u.fiveHour), row('Vecka', u.sevenDay), row('Vecka (Opus)', u.sevenDayOpus));
}

/** Veckorapporten: de senaste sju dagarna och nästa vecka. ‹ › bläddrar bakåt, 🖨 skriver ut. */
function weeklyReport() {
  const panel = h('section', { class: 'panel report' }, h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  let weeksAgo = 0;
  const day = (iso, o) => new Date(iso + 'T12:00').toLocaleDateString(I18N.locale(), o);
  const minFmt = (m) => m >= 60 ? `${Math.floor(m / 60)} h ${m % 60} min` : `${m} min`;
  async function paint() {
    let r;
    try { r = await api(`/api/report/week?weeksAgo=${weeksAgo}`); } catch (e) { panel.replaceChildren(h('p', {}, e.message)); return; }
    const pct = r.plan.minutes ? Math.round(100 * r.plan.doneMinutes / r.plan.minutes) : null;
    const maxMin = Math.max(30, ...r.perDay.map(d => d.minutes));
    const stat = (big, small) => kpi(small, big);
    panel.replaceChildren(
      h('div', { style: 'display:flex;align-items:center;gap:8px;flex-wrap:wrap' },
        h('h2', { style: 'margin:0;flex:1' }, `Veckorapport ${day(r.from, { day: 'numeric', month: 'short' })} – ${day(r.to, { day: 'numeric', month: 'short' })}`),
        h('button', { class: 'small', onclick: () => { weeksAgo++; paint(); } }, '‹ Förra'),
        weeksAgo ? h('button', { class: 'small', onclick: () => { weeksAgo--; paint(); } }, 'Nästa ›') : null,
        h('button', { class: 'small', onclick: () => window.print() }, '🖨 Skriv ut')),
      h('div', { class: 'grid cols-4', style: 'margin-top:12px' },
        stat(minFmt(r.minutes), 'Pluggat'),
        stat(`${r.activeDays} av 7`, 'Dagar med plugg'),
        stat(pct == null ? '–' : `${pct} %`, `Av planen (${r.plan.done} av ${r.plan.items} moment)`),
        stat(r.cards.reviewed ? `${Math.round(100 * r.cards.correct / r.cards.reviewed)} %` : '–', `Rätt på ${r.cards.reviewed} frågor`),
        r.reward ? stat(`${r.reward.weekPoints} p`, r.reward.moneyEnabled ? `Poäng (= ${kr(r.reward.earnedSek)})` : 'Poäng') : null),
      h('h3', { style: 'margin-top:18px' }, 'Pluggtid per dag'),
      h('div', { class: 'report-bars', style: 'display:flex;gap:6px;align-items:flex-end;height:110px;margin:6px 0 4px' },
        r.perDay.map(d => h('div', { style: 'flex:1;text-align:center;font-size:12px' },
          h('div', { title: `${d.minutes} min`, style: `height:${Math.round(80 * d.minutes / maxMin)}px;min-height:2px;background:${d.minutes ? 'var(--accent, #2f62c8)' : 'var(--line, #ddd)'};border-radius:4px 4px 0 0` }),
          h('div', {}, day(d.day, { weekday: 'short' })), h('div', { class: 'item-meta' }, d.minutes ? `${d.minutes}` : '')))),
      r.missed.length ? h('div', {}, h('h3', {}, 'Blev inte gjort'), h('ul', {}, r.missed.map(t => h('li', {}, t)))) : null,
      h('h3', {}, 'Svårt just nu'),
      r.weak.length
        ? h('table', {}, h('tbody', {}, r.weak.map(w => h('tr', {}, h('td', {}, w.front), h('td', { class: 'item-meta' }, w.back || ''),
            h('td', { style: 'white-space:nowrap;text-align:right' }, `${w.wrong} fel, ${w.right} rätt`)))))
        : h('p', { class: 'item-meta' }, 'Inget som ofta blev fel den här veckan (eller inga frågor besvarade).'),
      r.practised.length ? h('div', {}, h('h3', {}, 'Övat på'), h('ul', {}, r.practised.map(p => h('li', {}, `${p.task} · ${p.minutes} min`)))) : null,
      weeksAgo === 0 ? h('div', {},
        h('h3', {}, 'Nästa vecka'),
        h('p', {}, `${r.nextWeek.items} moment i planen, ${minFmt(r.nextWeek.minutes)}.`),
        r.upcoming.length
          ? h('ul', {}, r.upcoming.map(u => h('li', {}, kindTag(u.kind), ` ${u.title}`, u.subject ? ` · ${u.subject}` : '', ` · ${relDays(u.dueDate)}`)))
          : h('p', { class: 'item-meta' }, 'Inga läxor eller prov nästa vecka.')) : null);
  }
  paint();
  return panel;
}

function backupPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Säkerhetskopior'), h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  const fmt = (iso) => new Date(iso).toLocaleString(I18N.locale(), { weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' });
  function paint(st) {
    if (!st.supported) {
      panel.replaceChildren(h('h2', {}, 'Säkerhetskopior'),
        h('p', { class: 'item-meta' }, 'Pluggis kör med Postgres – ta kopior med pg_dump i stället.'));
      return;
    }
    const nightly = h('input', { type: 'checkbox', checked: st.nightly });
    nightly.addEventListener('change', async () => {
      const r = await run(() => api('/api/backups', { method: 'PUT', body: { nightly: nightly.checked } }), null, 'Sparat');
      if (r) paint(r);
    });
    const rows = st.backups.map(b => h('tr', {},
      h('td', {}, fmt(b.createdAt)), h('td', {}, `${Math.max(1, Math.round(b.size / 1024))} kB`),
      h('td', { style: 'text-align:right;white-space:nowrap' },
        h('a', { class: 'btn small', href: `/api/backups/${encodeURIComponent(b.name)}`, download: b.name }, '⬇ Ladda ner'), ' ',
        h('button', { class: 'small danger', onclick: async (e) => {
          if (!confirm(`Ta bort kopian från ${fmt(b.createdAt)}?`)) return;
          const r = await run(() => api(`/api/backups/${encodeURIComponent(b.name)}`, { method: 'DELETE' }), e.target, 'Borttagen');
          if (r) paint(r);
        } }, '✕'))));
    panel.replaceChildren(h('h2', {}, 'Säkerhetskopior'),
      h('p', { class: 'item-meta' }, `Hela databasen: läxor, planer, material, poäng, elever och inställningar. De ${st.keep} senaste sparas på servern (${st.dir}, i Docker-volymen). Ladda ner en ibland och spara den någon annanstans.`),
      h('label', { style: 'display:flex;gap:8px;align-items:center' }, nightly, 'Varje natt kl 03:15'),
      h('div', { class: 'toolbar', style: 'margin-top:12px' }, h('button', { class: 'primary', onclick: async (e) => {
        const r = await run(() => api('/api/backups', { method: 'POST' }), e.target, 'Kopia gjord');
        if (r) paint(r);
      } }, '💾 Gör en kopia nu')),
      st.backups.length
        ? h('table', { class: 'table', style: 'margin-top:12px' }, h('tbody', {}, rows))
        : h('p', { class: 'item-meta', style: 'margin-top:12px' }, 'Inga kopior än.'),
      h('details', { style: 'margin-top:14px' }, h('summary', {}, 'Återställa en kopia'),
        h('p', { class: 'item-meta' }, 'Stoppa Pluggis, packa upp zip-filen i datamappen (den ersätter pluggis.mv.db) och starta igen:'),
        h('pre', { class: 'login-pre' }, 'docker compose stop pluggis\n' +
          'docker run --rm -v pluggis_pluggis-data:/data -v "$PWD":/b alpine sh -c "cd /data && unzip -o /b/KOPIA.zip"\n' +
          'docker compose start pluggis')));
  }
  api('/api/backups').then(paint).catch(e => panel.replaceChildren(h('h2', {}, 'Säkerhetskopior'), h('p', { class: 'item-meta' }, e.message)));
  return panel;
}

function connectionPanel() {
  const cur = h('input', { type: 'password', autocomplete: 'current-password', placeholder: 'Nuvarande lösenord' });
  const pw = h('input', { type: 'password', autocomplete: 'new-password', placeholder: 'Nytt lösenord (minst 8 tecken)' });
  const pw2 = h('input', { type: 'password', autocomplete: 'new-password', placeholder: 'Samma igen' });
  const post = async (path, body) => {
    const r = await fetch(path, { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body || {}) });
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(d.error || r.statusText);
    return d;
  };
  const login = h('section', { class: 'panel' },
    h('h2', {}, 'Inloggning'),
    h('p', { class: 'item-meta' }, `Inloggad som ${(state.me || {}).email || ''}. Föräldravyn kommer ihåg inloggningen i 30 dagar per webbläsare.`),
    h('label', {}, 'Byt lösenord'), cur, pw, pw2,
    h('div', { class: 'toolbar', style: 'margin-top:12px' },
      h('button', { onclick: async (e) => {
        if (pw.value.length < 8) return toast('Minst 8 tecken', true);
        if (pw.value !== pw2.value) return toast('Lösenorden är inte lika', true);
        await run(() => post('/auth/password', { current: cur.value, password: pw.value }), e.target, 'Lösenordet är bytt');
        cur.value = pw.value = pw2.value = '';
      } }, 'Spara lösenord'),
      h('button', { onclick: async () => { await post('/auth/logout'); location.reload(); } }, 'Logga ut'),
      h('button', { class: 'danger', onclick: async (e) => {
        if (!confirm('Logga ut i alla webbläsare och telefoner?')) return;
        await run(() => post('/auth/logout-all'), e.target);
        location.reload();
      } }, 'Logga ut överallt')));
  return login;
}

/** Den som kör servern (ägaren) – ser familjer, e-post, logg, säkerhetskopior och Claude-läget. */
function isOwner() {
  return !!(state.me && state.me.owner);
}

/** Familjen: namn, föräldrar och egna nycklar till Claude och Azure. */
function familyPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Familj'), h('div', { class: 'empty' }, '…'));
  const paint = (f) => {
    const name = h('input', { value: f.name || '' });
    const claude = h('input', { type: 'password', autocomplete: 'off', placeholder: f.claudeKey ? `Inlagd: ${f.claudeHint}` : f.envClaude ? 'Finns i .env – klistra in här i stället' : 'sk-ant-…' });
    const azure = h('input', { type: 'password', autocomplete: 'off', placeholder: f.azureKey ? `Inlagd: ${f.azureHint}` : f.envAzure ? 'Finns i .env – klistra in här i stället' : 'Key 1 från Azure' });
    const region = h('input', { value: f.azureRegion || '', placeholder: 'swedencentral' });
    const parentEmail = h('input', { type: 'email', placeholder: 'den andra förälderns e-post' });
    const status = (on, label) => h('span', { class: 'tag' + (on ? ' ok' : ' late') }, on ? `✓ ${label}` : `Ingen ${label.toLowerCase()}`);
    const test = (path) => async (e) => {
      const r = await run(() => api(path, { method: 'POST' }), e.target);
      if (r) toast(r.ok ? 'Nyckeln fungerar' : `Fungerar inte: ${r.error}`, !r.ok);
    };
    const saveKeys = async (e, body) => {
      const r = await run(() => api('/api/family/keys', { method: 'PUT', body }), e.target, 'Sparat');
      if (r) paint(r);
    };
    panel.replaceChildren(
      h('h2', {}, 'Familj'),
      h('label', {}, 'Familjens namn'),
      h('div', { class: 'keyrow' }, name, h('button', { onclick: async (e) => {
        const r = await run(() => api('/api/family', { method: 'PUT', body: { name: name.value } }), e.target, 'Sparat');
        if (r) paint(r);
      } }, 'Spara')),

      h('h2', { style: 'margin-top:22px' }, 'Claude ', status(f.claudeKey || f.envClaude, 'nyckel')),
      h('p', { class: 'item-meta' }, f.owner
        ? (f.envClaude && !f.claudeKey ? 'Nyckeln i .env används. Lägg in den här i stället, så kan raden i .env tas bort.' : 'Nyckeln används för allt som går via API (Claude Code-abonnemanget väljs under Claude och kostnad).')
        : 'Pluggis använder er egen nyckel för allt Claude gör åt er: coachen, frågor, planer, foton av sidor. Ni köper krediter i Anthropic Console – ungefär 60 kr i månaden per elev (25–150 kr). Tar krediterna slut slutar Pluggis svara.'),
      info('Så skaffar ni en nyckel', 'Gå till console.anthropic.com, skapa ett konto, lägg in betalkort (eller köp krediter), och välj API Keys → Create Key. Kopiera nyckeln (börjar med sk-ant-) och klistra in den här. Sätt gärna en månadsgräns under Limits.'),
      h('div', { class: 'keyrow' }, claude,
        h('button', { onclick: (e) => saveKeys(e, { claude: claude.value }) }, 'Spara'),
        h('button', { onclick: test('/api/family/keys/test-claude') }, 'Testa'),
        f.claudeKey ? h('button', { class: 'danger', onclick: (e) => confirm('Ta bort Claude-nyckeln?') && saveKeys(e, { claude: '' }) }, 'Ta bort') : null),

      f.owner ? subscriptionTokenBox() : null,

      h('h2', { style: 'margin-top:22px' }, 'Azure-röster ', status(f.azureKey || f.envAzure, 'nyckel')),
      h('p', { class: 'item-meta' }, 'Valfritt. Naturligare röster för uppläsningen. Utan nyckel används Piper, som också låter bra.'),
      info('Så skaffar ni en nyckel', 'portal.azure.com → Skapa resurs → Speech. Välj region Sweden Central och prisnivå Free F0 (500 000 tecken i månaden gratis, kan inte debiteras). Kopiera Key 1 och regionen hit.'),
      h('div', { class: 'keyrow' }, azure, region,
        h('button', { onclick: (e) => saveKeys(e, { azure: azure.value || null, azureRegion: region.value }) }, 'Spara'),
        h('button', { onclick: test('/api/family/keys/test-azure') }, 'Testa'),
        f.azureKey ? h('button', { class: 'danger', onclick: (e) => confirm('Ta bort Azure-nyckeln?') && saveKeys(e, { azure: '' }) }, 'Ta bort') : null),
      h('p', { class: 'item-meta' }, 'Nycklarna sparas krypterade på servern och visas aldrig igen – bara slutet, så att ni känner igen dem.'),

      h('h2', { style: 'margin-top:22px' }, 'Google Kalender ', status(f.googleKey || f.googleFromFile, 'nyckel')),
      h('p', { class: 'item-meta' }, 'Valfritt. Lägger ut planen i elevens Google-kalender, med en notis när det är dags att plugga.'),
      info('Så skaffar ni en nyckel', 'console.cloud.google.com → nytt projekt → aktivera Google Calendar API → IAM → Service Accounts → skapa ett → Keys → Add key → JSON. Ladda upp filen här. Dela sedan elevens kalender med tjänstekontots adress (Gör ändringar i händelser) och klistra in kalender-ID:t under Eleven → Kalender.'),
      f.googleEmail ? h('p', {}, 'Dela kalendern med: ', h('code', {}, f.googleEmail), f.googleFromFile ? h('span', { class: 'item-meta' }, ' (nyckeln i secrets/)') : null) : null,
      h('div', { class: 'keyrow' }, (() => {
        const file = h('input', { type: 'file', accept: '.json,application/json' });
        return [file, h('button', { onclick: async (e) => {
          if (!file.files.length) return toast('Välj JSON-filen först', true);
          const json = await file.files[0].text();
          const r = await run(() => api('/api/family/google', { method: 'PUT', body: { json } }), e.target, 'Sparat');
          if (r) paint(r);
        } }, 'Ladda upp')];
      })(),
        f.googleKey ? h('button', { class: 'danger', onclick: async (e) => {
          if (!confirm('Ta bort Google-nyckeln? Planen slutar synkas till Google.')) return;
          const r = await run(() => api('/api/family/google', { method: 'PUT', body: { json: '' } }), e.target, 'Borttagen');
          if (r) paint(r);
        } }, 'Ta bort') : null),

      h('h2', { style: 'margin-top:22px' }, 'Föräldrar'),
      h('div', { class: 'box' }, ...(f.parents || []).map(p => h('div', { class: 'item', style: 'display:flex;align-items:center;gap:10px' },
        h('div', { class: 'grow', style: 'flex:1' }, p.email, p.self ? h('span', { class: 'item-meta' }, ' (du)') : null,
          !p.verified ? h('span', { class: 'tag' }, 'inbjuden') : null),
        !p.self ? h('button', { class: 'small', onclick: async (e) => {
          if (!confirm(`Ta bort ${p.email}?`)) return;
          const r = await run(() => api(`/api/family/parents/${p.id}`, { method: 'DELETE' }), e.target, 'Borttagen');
          if (r) paint(r);
        } }, 'Ta bort') : null))),
      f.mail ? h('div', { class: 'keyrow', style: 'margin-top:8px' }, parentEmail, h('button', { onclick: async (e) => {
        const r = await run(() => api('/api/family/parents', { method: 'POST', body: { email: parentEmail.value } }), e.target, 'Inbjudan skickad');
        if (r) paint(r);
      } }, 'Bjud in')) : h('p', { class: 'item-meta' }, 'Fler föräldrar kan bjudas in när servern kan skicka mejl.'));
  };
  api('/api/family').then(paint).catch(e => panel.replaceChildren(h('h2', {}, 'Familj'), h('p', { class: 'item-meta' }, e.message)));
  return panel;
}

/** Ägaren: Claude Pro/Max-abonnemangets token (från "claude setup-token") – räcker utan API-nyckel. */
function subscriptionTokenBox() {
  const box = h('div', {}, h('div', { class: 'empty' }, '…'));
  const paint = (cb) => {
    const token = h('input', { type: 'password', autocomplete: 'off', placeholder: cb.token ? (cb.tokenFromGui ? 'Inlagd – klistra in en ny för att byta' : 'Finns i .env – klistra in här i stället') : 'sk-ant-oat01-…' });
    const save = async (e, value) => {
      const r = await run(() => api('/api/claude/token', { method: 'PUT', body: { token: value } }), e.target, 'Sparat');
      if (r) paint(r);
    };
    const MODE = { api: 'API-nyckel', 'claude-code': 'abonnemanget', hybrid: 'hybrid (rösten via API-nyckel, resten via abonnemanget)' };
    box.replaceChildren(
      h('h2', { style: 'margin-top:22px' }, 'Claude-abonnemang ', h('span', { class: 'tag' + (cb.token ? ' ok' : '') }, cb.token ? '✓ token' : 'Ingen token')),
      h('p', { class: 'item-meta' }, 'Har du Claude Pro eller Max räcker abonnemanget för din familj – då behövs ingen API-nyckel. Bara din familj använder det.'),
      info('Så skapar du token', 'På en dator med Node: npm install -g @anthropic-ai/claude-code, kör sedan claude setup-token. Webbläsaren öppnas för inloggning och en token som börjar med sk-ant-oat01- skrivs ut. Den gäller ett år.'),
      h('div', { class: 'keyrow' }, token,
        h('button', { onclick: (e) => token.value && save(e, token.value) }, 'Spara'),
        cb.tokenFromGui ? h('button', { class: 'danger', onclick: (e) => confirm('Ta bort abonnemangets token?') && save(e, '') }, 'Ta bort') : null),
      h('p', { class: 'item-meta' }, `Pluggis kör nu via ${MODE[cb.mode] || cb.mode}. `, h('a', { href: '#system/kostnad' }, 'Byt läge under Claude och kostnad ›')),
      cb.token && cb.mode === 'api' ? h('p', { class: 'item-meta', style: 'color:var(--gold)' }, 'Token finns men används inte – välj Abonnemang eller Hybrid under Claude och kostnad.') : null);
  };
  api('/api/claude').then(paint).catch(() => box.replaceChildren());
  return box;
}

/** Ägaren: nya familjer väntar på godkännande; avstäng eller ta bort. */
function familiesPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Familjer'), h('div', { class: 'empty' }, '…'));
  const STATUS = { PENDING: ['Väntar på godkännande', 'late'], ACTIVE: ['Aktiv', 'ok'], DISABLED: ['Avstängd', ''] };
  const act = (path, method, okText, ask) => async (e) => {
    if (ask && !confirm(ask)) return;
    const r = await run(() => api(path, { method }), e.target, okText === 'Godkänd' ? null : okText);
    if (!r) return;
    if (r.mail) toast(`Godkänd. ${r.mail}`, !/^Mejl skickat/.test(r.mail));   // vad som hände med mejlet till familjen
    paint(r.families || r);
  };
  const paint = (list) => {
    const pending = list.filter(f => f.status === 'PENDING').length;
    panel.replaceChildren(h('h2', {}, 'Familjer'),
      h('p', { class: 'item-meta' }, pending ? `${pending} väntar på att du godkänner dem.` : 'Nya familjer skapar konto på inloggningssidan och visas här.'),
      h('div', { class: 'box' }, ...list.map(f => {
        const [label, cls] = STATUS[f.status] || [f.status, ''];
        return h('div', { class: 'item', style: 'align-items:flex-start' },
          h('div', { class: 'grow' },
            h('div', { class: 'item-title' }, f.name, ' ', h('span', { class: `tag ${cls}` }, f.owner ? 'Du' : label)),
            h('div', { class: 'item-meta' }, (f.parents || []).map(p => p.email + (p.verified ? '' : ' (e-post ej bekräftad)')).join(', ')),
            h('div', { class: 'item-meta' }, `Elever: ${(f.students || []).join(', ') || '–'} · Claude: ${f.claudeKey ? 'ja' + (f.claudeVia ? ` (${f.claudeVia})` : '') : 'nej'} · Azure: ${f.azureKey ? 'ja' + (f.azureVia ? ` (${f.azureVia})` : '') : 'nej'}`),
            h('div', { class: 'item-meta' }, `Skapad ${new Date(f.createdAt).toLocaleDateString(I18N.locale())}`)),
          f.owner ? null : h('div', { class: 'toolbar' },
            f.status !== 'ACTIVE' ? h('button', { class: 'primary small', onclick: act(`/api/families/${f.id}/approve`, 'POST', 'Godkänd') }, '✓ Godkänn') : null,
            f.status === 'ACTIVE' ? h('button', { class: 'small', onclick: act(`/api/families/${f.id}/disable`, 'POST', 'Avstängd', `Stänga av ${f.name}? De loggas ut direkt.`) }, 'Stäng av') : null,
            h('button', { class: 'small danger', onclick: act(`/api/families/${f.id}`, 'DELETE', 'Borttagen', `Ta bort ${f.name} helt? Elever, läxor, planer och allt annat försvinner.`) }, 'Ta bort')));
      })));
  };
  api('/api/families').then(paint).catch(e => panel.replaceChildren(h('h2', {}, 'Familjer'), h('p', { class: 'item-meta' }, e.message)));
  return panel;
}

/** Ägaren: e-post (SMTP) för bekräftelser, nytt lösenord och godkännanden, och serverns adress för länkarna. */
function serverPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'E-post'), h('div', { class: 'empty' }, '…'));
  const paint = (m) => {
    const f = {
      publicUrl: h('input', { value: m.publicUrl, placeholder: 'https://datorn.tailnet.ts.net' }),
      host: h('input', { value: m.host, placeholder: 'smtp.gmail.com' }),
      port: h('input', { value: m.port, inputmode: 'numeric', style: 'max-width:110px' }),
      user: h('input', { value: m.user, autocomplete: 'off', placeholder: 'du@gmail.com' }),
      password: h('input', { type: 'password', autocomplete: 'new-password', placeholder: m.passwordSet ? 'Sparat – skriv för att byta' : 'Applösenord' }),
      from: h('input', { value: m.from, placeholder: 'Pluggis <du@gmail.com>' }),
    };
    panel.replaceChildren(h('h2', {}, 'Server och e-post ', h('span', { class: 'tag' + (m.configured ? ' ok' : ' late') }, m.configured ? '✓ Kan skicka mejl' : 'Skickar inga mejl')),
      h('p', { class: 'item-meta' }, 'Mejlen bekräftar nya konton, skickar länkar för nytt lösenord och säger till dig när en familj väntar på godkännande. Utan e-post kan nya familjer ändå skapa konto – du godkänner dem här.'),
      h('label', {}, 'Serverns adress utåt (för länkarna i mejlen)'), f.publicUrl,
      info('Varför?', 'Länkarna i mejlen måste peka på er server, t.ex. Tailscale Funnel-adressen. Pluggis tar den aldrig från webbläsarens anrop – då kunde någon lura servern att skicka länkar till en annan sida.'),
      h('label', {}, 'SMTP-server och port'), h('div', { class: 'keyrow' }, f.host, f.port),
      h('label', {}, 'Användare'), f.user, h('label', {}, 'Lösenord'), f.password,
      info('Gmail', 'Använd smtp.gmail.com port 587, din Gmail-adress som användare och ett applösenord (myaccount.google.com → Säkerhet → Applösenord). Vanliga lösenordet fungerar inte.'),
      h('label', {}, 'Avsändare'), f.from,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          const body = { publicUrl: f.publicUrl.value, host: f.host.value, port: f.port.value, user: f.user.value, from: f.from.value, password: f.password.value || null };
          const r = await run(() => api('/api/server/mail', { method: 'PUT', body }), e.target, 'Sparat');
          if (r) paint(r);
        } }, 'Spara'),
        h('button', { onclick: async (e) => {
          const r = await run(() => api('/api/server/mail/test', { method: 'POST' }), e.target);
          if (r) toast(r.ok ? `Testmejl skickat till ${r.to} – kolla även skräpposten` : `Gick inte: ${r.error}`, !r.ok);
        } }, 'Skicka testmejl till mig')));
  };
  api('/api/server/mail').then(paint).catch(e => panel.replaceChildren(h('h2', {}, 'E-post'), h('p', { class: 'item-meta' }, e.message)));
  return panel;
}

function tab5Panel() {
  const on = h('input', { type: 'checkbox', checked: state.showTab5 });
  on.addEventListener('change', () => {
    state.showTab5 = on.checked;
    store.set('lc.showTab5', on.checked ? '1' : '');
    applyTab5(); pollDevice(); route();
  });
  const hw = h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Tab5 (hårdvara)'),
    h('label', { style: 'display:flex;gap:8px;align-items:center' }, on, 'Visa Tab5: anslutningsstatus uppe till höger'),
    h('p', { class: 'item-meta' }, 'Dolt så länge ni bara använder elevchatten i mobilen. Inget slutar fungera – det syns bara inte. Gäller den här webbläsaren.'));;
  return h('div', {}, hw, firmwarePanel());
}

/** Tab5-firmware över WiFi: senaste från GitHub-releasen "tab5" (byggd av CI), eller en egen fil. */
function firmwarePanel() {
  const panel = h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Tab5-programvara'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  const fmt = (iso) => iso ? new Date(iso).toLocaleString(I18N.locale(), { day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' }) : '–';
  function paint(st) {
    const file = h('input', { type: 'file', accept: '.bin' });
    const ver = h('input', { placeholder: 'Version (valfritt)', maxlength: '40', style: 'max-width:240px' });
    panel.replaceChildren(h('h2', {}, 'Tab5-programvara'),
      h('p', { class: 'item-meta' }, 'Tab5 uppdateras över WiFi: Inställningar (⚙) → Leta efter uppdatering → Uppdatera nu. ',
        isOwner() ? 'Servern hämtar den senaste versionen som byggts från main (' : '', isOwner() ? st.repo : '', isOwner() ? ') när någon letar.' : ''),
      st.available
        ? h('p', {}, h('b', {}, `På servern: ${st.version}`), ` · ${Math.round(st.size / 1024)} kB · ${st.source === 'GitHub' ? 'från GitHub' : 'uppladdad'} ${fmt(st.savedAt)}`)
        : h('p', { class: 'item-meta' }, 'Ingen firmware på servern än.'),
      st.lastError ? h('p', { class: 'item-meta', style: 'color:var(--bad)' }, `Senaste försöket: ${st.lastError}`) : null,
      // Hämta ny version och ladda upp egen fil gäller hela servern – bara ägaren
      !isOwner() ? null : h('div', { class: 'toolbar' }, h('button', { onclick: async (e) => {
        const r = await run(() => api('/api/firmware/check', { method: 'POST' }), e.target, 'Klart');
        if (r) paint(r);
      } }, '🔄 Leta efter ny version')),
      !isOwner() ? null : h('h3', { style: 'margin-top:14px' }, 'Egen fil'),
      !isOwner() ? null : h('p', { class: 'item-meta' }, 'Byggt själv? Ladda upp .pio/build/tab5/firmware.bin så installeras den i stället.'),
      !isOwner() ? null : h('div', { class: 'toolbar' }, file, ver, h('button', { onclick: async (e) => {
        if (!file.files.length) return toast('Välj firmware.bin först', true);
        const fd = new FormData();
        fd.append('file', file.files[0]);
        if (ver.value.trim()) fd.append('version', ver.value.trim());
        const r = await run(() => api('/api/firmware', { method: 'POST', form: fd }), e.target, 'Uppladdad');
        if (r) paint(r);
      } }, '⬆ Ladda upp')));
  }
  api('/api/firmware').then(paint).catch(e => panel.replaceChildren(h('h2', {}, 'Tab5-programvara'), h('p', { class: 'item-meta' }, e.message)));
  return panel;
}

/** "K7M2Q8HXR4" → "K7M2Q 8HXR4" (lättare att läsa av och skriva in). */
function prettyCode(c) {
  return c && c.length === 10 ? `${c.slice(0, 5)} ${c.slice(5)}` : (c || '');
}

function studentsPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Elever'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  async function paint() {
    let list;
    try { list = await api('/api/students'); } catch (e) { panel.replaceChildren(h('h2', {}, 'Elever'), h('div', { class: 'empty' }, e.message)); return; }
    state.students = list;
    const chatUrl = `${location.origin}/elev`;
    const rows = list.map(s => {
      const name = h('input', { value: s.name || '', placeholder: 'Namn' });
      const link = `${chatUrl}#k=${s.code}`;
      return h('div', { class: 'student-row' },
        h('div', { class: 'row' },
          h('div', {}, h('label', {}, 'Namn'), name),
          h('div', {}, h('label', {}, T5('Kod (mobilchatten och Tab5)', 'Kod till mobilchatten')), h('div', { class: 'code' }, prettyCode(s.code)),
            s.code && s.code.length < 10 ? h('div', { class: 'item-meta', style: 'color:var(--gold)' },
              'Kort kod (5 tecken). Tryck 🔄 Ny kod för en säkrare kod med 10 tecken – skriv sedan in den i elevappen och på Tab5.') : null)),
        h('div', { class: 'toolbar', style: 'margin-top:8px' },
          h('button', { class: 'small primary', onclick: async (e) => {
            const r = await run(() => api(`/api/students/${s.id}`, { method: 'PUT', body: { name: name.value } }), e.target, 'Sparat');
            if (r) { await loadStudents(); paint(); }
          } }, 'Spara'),
          h('button', { class: 'small', onclick: async () => { try { await navigator.clipboard.writeText(link); toast('Länk med kod kopierad'); } catch { toast(link); } } }, '📋 Kopiera länk'),
          navigator.share ? h('button', { class: 'small', onclick: () => navigator.share({ title: 'Pluggis', text: `Din kod till Pluggis: ${prettyCode(s.code)}`, url: link }).catch(() => {}) }, '📤 Dela') : null,
          h('button', { class: 'small', onclick: async (e) => {
            if (!confirm(`Ny kod för ${s.name || 'eleven'}? Den gamla slutar fungera.`)) return;
            const r = await run(() => api(`/api/students/${s.id}/code`, { method: 'POST' }), e.target, 'Ny kod');
            if (r) paint();
          } }, '🔄 Ny kod'),
          h('span', { class: 'spacer' }),
          list.length > 1 ? h('button', { class: 'small danger', onclick: async (e) => {
            if (!confirm(`Ta bort ${s.name || 'eleven'} med alla läxor, planer och flashkort? Det går inte att ångra.`)) return;
            const r = await run(() => api(`/api/students/${s.id}`, { method: 'DELETE' }), e.target, 'Borttagen');
            if (r !== undefined) { await loadStudents(); paint(); route(); }
          } }, 'Ta bort') : null));
    });
    const newName = h('input', { placeholder: 'Namn, t.ex. Lisa' });
    panel.replaceChildren(h('h2', {}, 'Elever'),
      h('p', { class: 'item-meta' }, 'Varje elev har egna läxor, plan, flashkort, kalender, ton och poäng. Välj elev uppe till vänster. ',
        'Eleven öppnar ', h('code', {}, chatUrl), ' på mobilen och skriver in sin kod (eller får länken med koden).'),
      ...rows,
      h('h3', { style: 'margin-top:16px' }, 'Lägg till elev'),
      h('div', { class: 'row' }, h('div', {}, h('label', {}, 'Namn'), newName)),
      h('div', { class: 'toolbar' }, h('button', { class: 'primary', onclick: async (e) => {
        if (!newName.value.trim()) return toast('Ange ett namn', true);
        const r = await run(() => api('/api/students', { method: 'POST', body: { name: newName.value } }), e.target, 'Elev tillagd');
        if (r) { await loadStudents(); paint(); }
      } }, '+ Lägg till elev')));
  }
  paint();
  return panel;
}

function googlePanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Google Kalender'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  async function paint(st) {
    if (!st) {
      try { st = await api('/api/google-calendar'); } catch (e) { panel.replaceChildren(h('h2', {}, 'Google Kalender'), h('div', { class: 'empty' }, e.message)); return; }
    }
    const who = (state.students.find(x => String(x.id) === String(state.studentId)) || {}).name || 'eleven';
    const body = [h('h2', {}, `Google Kalender för ${who}`),
      h('p', { class: 'item-meta' }, 'Planen läggs in som ett pass per dag vid pluggtiden, med dagens moment i beskrivningen och en notis när det är dags. Avbockningar syns i kalendern efter en liten stund.')];
    if (!st.enabled) {
      body.push(h('div', { class: 'empty', style: 'text-align:left' },
        'Inte påslaget än. Skapa ett tjänstekonto i Google Cloud och ladda upp dess JSON-nyckel under ',
        h('a', { href: '#system/familj' }, 'System → Familj och nycklar'), '. ', h('a', { href: '#guide/google' }, 'Så gör du ›')));
      panel.replaceChildren(...body);
      return;
    }
    const cal = h('input', { value: st.calendarId || '', placeholder: 'xxxx@group.calendar.google.com eller elevens gmail-adress' });
    body.push(
      h('label', {}, '1. Dela kalendern med den här adressen (”Gör ändringar i händelser”)'),
      h('div', { class: 'toolbar' }, h('code', { class: 'sa' }, st.serviceAccountEmail),
        h('button', { class: 'small', onclick: async () => { try { await navigator.clipboard.writeText(st.serviceAccountEmail); toast('Kopierad'); } catch { toast(st.serviceAccountEmail); } } }, '📋')),
      h('label', {}, '2. Kalender-id (Inställningar för kalendern → Integrera kalender)'), cal,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { class: 'primary', onclick: async (e) => {
          const r = await run(() => api('/api/google-calendar', { method: 'PUT', body: { calendarId: cal.value } }), e.target);
          if (r) { toast(`Synkat: ${r.result.created} nya, ${r.result.updated} ändrade, ${r.result.deleted} borttagna`); paint(r); }
        } }, st.calendarId ? 'Spara och synka' : 'Koppla och synka'),
        st.calendarId ? h('button', { onclick: async (e) => {
          const r = await run(() => api('/api/google-calendar/sync', { method: 'POST' }), e.target);
          if (r) { toast(`Synkat: ${r.result.created} nya, ${r.result.updated} ändrade, ${r.result.deleted} borttagna`); paint(r); }
        } }, '🔄 Synka nu') : null,
        h('span', { class: 'spacer' }),
        st.calendarId ? h('button', { class: 'danger', onclick: async (e) => {
          if (!confirm('Koppla bort kalendern? Kommande pluggpass tas bort ur den.')) return;
          const r = await run(() => api('/api/google-calendar', { method: 'DELETE' }), e.target, 'Bortkopplad');
          if (r) paint(r);
        } }, 'Koppla bort') : null),
      st.lastError ? h('p', { class: 'item-meta', style: 'color:var(--red)' }, '⚠️ ', st.lastError)
        : st.lastSync ? h('p', { class: 'item-meta' }, `Senast synkad ${new Date(st.lastSync).toLocaleString('sv-SE')}`) : null,
      (st.upcoming || []).length ? h('div', {}, h('label', {}, 'Närmaste passen i kalendern'),
        h('ul', { class: 'gcal-list' }, st.upcoming.map(ev => h('li', {},
          h('span', { class: 'item-meta' }, new Date(ev.start).toLocaleString('sv-SE', { weekday: 'short', day: 'numeric', month: 'short', hour: '2-digit', minute: '2-digit' })), ' ',
          ev.link ? h('a', { href: ev.link, target: '_blank', rel: 'noopener' }, ev.summary) : ev.summary))))
        : st.calendarId ? h('p', { class: 'item-meta' }, 'Inga kommande pass i kalendern – finns det en plan de närmaste tre veckorna?') : null);
    panel.replaceChildren(...body);
  }
  paint();
  return panel;
}

/** Valknappar (t.ex. 20 · 30 · 45 · 60 min) i stället för ett brett reglage. value() ger valt värde. */
function choiceRow(options, value, label = v => String(v)) {
  let cur = value;
  const opts = options.includes(value) || value == null ? options : [...options, value].sort((a, b) => a - b);
  const btns = opts.map(v => h('button', { type: 'button', class: 'choice' + (v === cur ? ' on' : ''), onclick: () => {
    cur = v; btns.forEach((b, i) => b.classList.toggle('on', opts[i] === cur)); el.dispatchEvent(new Event('change', { bubbles: true }));
  } }, label(v)));
  const el = h('div', { class: 'choices' }, btns);
  return { el, value: () => cur };
}

/** Kort förklaring med en ⓘ som fäller ut resten. */
function info(short, more) {
  const extra = h('span', { class: 'info-more', hidden: true }, ' ', more);
  return h('p', { class: 'sub' }, short, more ? h('button', { type: 'button', class: 'info-btn', title: 'Mer', onclick: (e) => {
    extra.hidden = !extra.hidden; e.currentTarget.classList.toggle('on', !extra.hidden);
  } }, 'ⓘ') : null, extra);
}

/** Spara-list som ligger kvar längst ned i fönstret och lyser när något ändrats. */
function saveBar(form, ...buttons) {
  const bar = h('div', { class: 'savebar' }, h('span', { class: 'savebar-msg item-meta' }, ''), ...buttons);
  const mark = () => { bar.classList.add('dirty'); bar.querySelector('.savebar-msg').textContent = 'Ändrat – inte sparat'; };
  form.addEventListener('input', mark);
  form.addEventListener('change', mark);
  bar.saved = () => { bar.classList.remove('dirty'); bar.querySelector('.savebar-msg').textContent = 'Sparat ✓'; };
  return bar;
}

function planningPanel() {
  const who = () => (state.students.find(x => String(x.id) === String(state.studentId)) || {}).name;
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Planering'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  const DAYS = [['MONDAY', 'Mån'], ['TUESDAY', 'Tis'], ['WEDNESDAY', 'Ons'], ['THURSDAY', 'Tor'], ['FRIDAY', 'Fre'], ['SATURDAY', 'Lör'], ['SUNDAY', 'Sön']];
  (async () => {
    let s;
    try { s = await api('/api/student'); } catch (e) { panel.replaceChildren(h('h2', {}, 'Planering'), h('div', { class: 'empty' }, e.message)); return; }
    const minutes = choiceRow([20, 30, 45, 60, 75, 90, 120], s.maxMinutesPerDay, v => `${v} min`);
    const crunch = choiceRow([0, 60, 90, 120, 150, 180], s.crunchMinutesPerDay ?? 120, v => v ? `${v} min` : 'av');
    const boxes = DAYS.map(([id, txt]) => {
      const cb = h('input', { type: 'checkbox', checked: s.studyDays.includes(id) });
      cb.dataset.day = id;
      return h('label', { class: 'daybox' }, cb, txt);
    });
    const replan = h('input', { type: 'checkbox', checked: true });
    const time = h('input', { type: 'time', value: s.studyTime || '16:30', step: '300' });
    const cue = h('input', { value: s.studyCue || '', placeholder: 'T.ex. efter mellanmålet', maxlength: '80' });
    // När pluggandet inför prov börjar: mellan senast och tidigast dagar före, per provstorlek (vikten avgör storleken)
    const lead = (s.planLead || s.planLeadDefaults || [2, 4, 4, 10, 7, 11]).slice();
    const leadInputs = lead.map(v => h('input', { type: 'number', min: '1', max: '42', value: String(v), class: 'num' }));
    const leadRow = (label, hint, i) => h('div', { class: 'lead-row' },
      h('div', { class: 'grow' }, h('div', {}, label), h('div', { class: 'item-meta' }, hint)),
      h('div', { class: 'lead-range' }, h('span', { class: 'item-meta' }, 'börja'), leadInputs[i], '–', leadInputs[i + 1],
        h('span', { class: 'item-meta' }, 'dagar före')));
    // Antal frågor som standard (eleven kan välja 10/15/20 just den gången i appen och på Tab5)
    const practiceCount = choiceRow([10, 15, 20], s.practiceCount || 10, v => `${v}`);
    const examCount = choiceRow([10, 15, 20], s.examCount || 10, v => `${v}`);
    const section = (title, ...kids) => h('div', { class: 'set-section' }, h('h3', {}, title), ...kids);
    const form = h('div', {},
      section('Hur mycket',
        h('label', {}, 'Max plugg per dag, alla läxor och prov tillsammans'), minutes.el,
        h('p', { class: 'item-meta' }, 'För årskurs 8 brukar 20–45 minuter vara lagom en vanlig dag.'),
        h('label', {}, 'Vid ont om tid inför prov, de sista 3 dagarna'), crunch.el,
        info('Bara när det inte ryms inom max.', 'T.ex. när pluggandet skjutits upp. Pluggis planerar om varje natt det som ligger efter.')),
      section('När',
        h('label', {}, 'Pluggdagar'), h('div', { class: 'days' }, boxes),
        h('div', { class: 'row', style: 'margin-top:8px' },
          h('div', {}, h('label', {}, 'Pluggtid'), time),
          h('div', {}, h('label', {}, 'När (om-så-plan)'), cue)),
        info('Bestäm gärna tillsammans med eleven: "När jag ätit mellanmål, då tar jag fram boken."',
          'Påminnelsen kommer vid pluggtiden och en knuff två timmar senare; passet i Google Kalender läggs då.')),
      section('Inför prov',
        info('Pluggis räknar ut hur många dagar provet behöver och börjar inom de här gränserna.',
          'Lästid, övning och testprov, gånger vikten. Aldrig tidigare än det högre talet och aldrig senare än det lägre.'),
        leadRow('Litet förhör', 'vikt 30 % eller lägre', 0),
        leadRow('Vanligt prov', 'vikt 40–70 %', 2),
        leadRow('Stort prov', 'vikt 80 % eller högre', 4),
        h('button', { class: 'ghost small', type: 'button', onclick: () => { (s.planLeadDefaults || [2, 4, 4, 10, 7, 11]).forEach((v, i) => { leadInputs[i].value = String(v); }); form.dispatchEvent(new Event('change')); } }, 'Återställ standard')),
      section('Antal frågor',
        h('div', { class: 'grid cols-2', style: 'gap:10px' },
          h('div', {}, h('label', {}, 'Övningar (snabbquiz, lucktext, glosförhör)'), practiceCount.el),
          h('div', {}, h('label', {}, 'Testprov'), examCount.el)),
        h('p', { class: 'item-meta' }, 'Standard. Eleven kan välja 10, 15 eller 20 just den gången i appen och på Tab5.')));
    [minutes, crunch, practiceCount, examCount].forEach(c => c.el.addEventListener('change', () => form.dispatchEvent(new Event('change'))));
    const bar = saveBar(form,
      h('label', { class: 'inline', style: 'margin:0' }, replan, 'Gör om planerna'),
      h('button', { class: 'primary', onclick: async (e) => {
        const days = boxes.map(b => b.querySelector('input')).filter(c => c.checked).map(c => c.dataset.day);
        if (!days.length) return toast('Välj minst en pluggdag', true);
        const r = await run(() => api('/api/student', { method: 'PUT', body: { maxMinutesPerDay: minutes.value(), crunchMinutesPerDay: crunch.value(), studyDays: days, studyTime: time.value, studyCue: cue.value, planLead: leadInputs.map(x => Number(x.value) || 1), practiceCount: practiceCount.value(), examCount: examCount.value() } }), e.target);
        if (!r) return;
        s = r;
        bar.saved();
        if (replan.checked) {
          await run(() => api('/api/plan/replan-all', { method: 'POST' }), null, 'Sparat – planerna görs om (tar en liten stund)');
        } else toast('Sparat – gäller nya planer');
      } }, 'Spara'));
    panel.replaceChildren(h('h2', {}, 'Planering'), form, bar);
  })();
  return panel;
}

function studentPanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Eleven och coachen'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' })));
  (async () => {
    let s;
    try { s = await api('/api/student'); } catch (e) { panel.replaceChildren(h('h2', {}, 'Eleven och coachen'), h('div', { class: 'empty' }, e.message)); return; }
    const name = h('input', { value: s.name || '', placeholder: 'T.ex. Fred', maxlength: '40' });
    const tone = h('select', {}, s.tones.map(t => h('option', { value: t.id }, t.label)));
    tone.value = s.tone;
    const toneHelp = h('p', { class: 'item-meta' });
    const showHelp = () => { toneHelp.textContent = (s.tones.find(t => t.id === tone.value) || {}).instruction || ''; };
    tone.addEventListener('change', showHelp); showHelp();
    const extra = h('textarea', { rows: 3, maxlength: '600',
      placeholder: 'Valfritt. T.ex. "Han gillar fotboll – använd gärna fotbollsexempel. Påminn om att dricka vatten."' }, s.extra || '');
    const who = (state.students.find(x => String(x.id) === String(state.studentId)) || {}).name;
    const usePoints = h('input', { type: 'checkbox', checked: s.pointsEnabled !== false });
    const language = h('select', {}, h('option', { value: 'sv' }, 'Svenska'), h('option', { value: 'en' }, 'English'));
    language.value = s.language === 'en' ? 'en' : 'sv';
    const CHEER = { CALM: 'Lugn', PEPPY: 'Peppig', RAW: 'Rå' };
    const cheer = choiceRow(['CALM', 'PEPPY', 'RAW'], s.cheerTone || 'RAW', v => CHEER[v]);
    const form = h('div', {},
      h('div', { class: 'row' },
        h('div', {}, h('label', {}, 'Elevens namn'), name),
        h('div', {}, h('label', {}, 'Coachens ton'), tone)),
      toneHelp,
      h('label', {}, 'Egna önskemål till coachen'), extra,
      h('p', { class: 'item-meta' }, 'Läggs till efter coachens fasta regler. Coachen ger fortfarande inga färdiga svar, oavsett vad som står här.'),
      h('div', { class: 'row', style: 'margin-top:12px' }, h('div', {}, h('label', {}, 'Språk för eleven'), language)),
      h('label', { style: 'margin-top:12px' }, 'Pepp när något i planen är klart'), cheer.el,
      info('Lugn: varm och konkret. Peppig: energisk med utrop. Rå: som en kompis – kaxig och får svära lite.',
        `Claude skriver peppen när planen görs, kopplad till det som pluggas. Den visas med fyrverkeriet i appen${T5(' och läses upp på Tab5')}. En ny ton gäller från nästa planering (Planera om allt för att byta direkt).`),
      h('p', { class: 'item-meta' }, `Coachen, planer och övningar, elevchatten${T5(', Tab5')} och rösten. Svenska är standard.`),
      h('label', { style: 'display:flex;gap:8px;align-items:center;margin-top:12px' }, usePoints, 'Använd poäng'),
      info('Av: poängen syns inte för eleven och coachen pratar inte om poäng eller veckopeng.',
        'De räknas ändå i bakgrunden, så inget försvinner om du slår på igen.'));
    const bar = saveBar(form, h('button', { class: 'primary', onclick: async (e) => {
      const r = await run(() => api('/api/student', { method: 'PUT', body: { name: name.value, tone: tone.value, extra: extra.value, pointsEnabled: usePoints.checked, language: language.value, cheerTone: cheer.value() } }), e.target, 'Sparat – gäller från nästa svar');
      if (r) { s = r; bar.saved(); }
    } }, 'Spara'));
    panel.replaceChildren(h('h2', {}, 'Coachen'), form, bar);
  })();
  return panel;
}

/** Uppläsning för eleven: läs upp svarsalternativen eller bara frågan. Gäller appen och Tab5. */
function readAloudPanel(s) {
  const box = h('input', { type: 'checkbox', checked: s.readChoices !== false });
  // Lyssna med frågor: hur många frågor per paus, och om eleven får hoppa över dem
  const perPause = choiceRow([1, 2, 3], s.listenQuestions || 2, v => `${v}`);
  const skip = h('input', { type: 'checkbox', checked: s.listenSkip !== false });
  return h('section', { class: 'panel', style: 'margin-top:16px' }, h('h2', {}, 'Uppläsning'),
    h('label', { style: 'display:flex;gap:8px;align-items:center' }, box, 'Läs upp svarsalternativen (A, B, C, D)'),
    h('p', { class: 'item-meta' }, 'I snabbquiz och testprov. Av: bara frågan läses upp – alternativen står på skärmen. Gäller appen och Tab5.'),
    h('h3', { style: 'margin-top:14px' }, 'Lyssna med frågor'),
    h('label', {}, 'Frågor per paus'), perPause.el,
    h('label', { style: 'display:flex;gap:8px;align-items:center;margin-top:8px' }, skip, 'Eleven får hoppa över frågorna'),
    h('p', { class: 'item-meta' }, 'Av: knappen "Hoppa över frågorna" syns inte – frågorna måste besvaras innan uppläsningen fortsätter.'),
    h('button', { class: 'primary', onclick: (e) => run(() => api('/api/student', { method: 'PUT', body: { readChoices: box.checked, listenQuestions: perPause.value(), listenSkip: skip.checked } }), e.target, 'Sparat') }, 'Spara'));
}

function voicePanel() {
  const panel = h('section', { class: 'panel' }, h('h2', {}, 'Röst'),
    h('div', { class: 'empty' }, h('span', { class: 'spinner' }), ' Hämtar röster…'));
  (async () => {
    let s;
    try { s = await api('/api/speech'); } catch (e) {
      panel.replaceChildren(h('h2', {}, 'Röst'), h('div', { class: 'empty' }, e.message === '401' ? 'Logga in först.' : e.message));
      return;
    }
    if (!s.enabled) {
      panel.replaceChildren(h('h2', {}, 'Röst'), h('p', { class: 'item-meta' },
        'Ljudtjänsten är inte påslagen. Starta med docker compose (eller sätt PLUGGIS_SPEECH_URL) så kan du välja röst här.'));
      return;
    }
    const voices = Array.isArray(s.voices) ? s.voices : [];
    const select = h('select', {}, voices.map(v => h('option', { value: v.id },
      `${v.name.charAt(0).toUpperCase() + v.name.slice(1)}${v.quality ? ` (${v.quality})` : ''}${v.default ? ' – standard' : ''}`)));
    select.value = s.voice || (voices.find(v => v.default) || voices[0] || {}).id || '';
    const speed = h('input', { type: 'range', min: '0.7', max: '1.4', step: '0.05', value: String(s.speed || 1) });
    const speedLabel = h('span', { class: 'item-meta' }, `${Math.round((s.speed || 1) * 100)} %`);
    speed.addEventListener('input', () => { speedLabel.textContent = `${Math.round(Number(speed.value) * 100)} %`; });
    const sample = h('input', { value: 'Hej! Jag är Pluggis. Ska vi ta första uppgiften tillsammans?' });
    let audio = null;
    async function listen(e) {
      const res = await run(() => api('/api/speech/preview', { method: 'POST', raw: true,
        body: { text: sample.value, voice: select.value, speed: Number(speed.value) } }), e.target);
      if (!res || !res.ok) { if (res) toast('Kunde inte läsa upp', true); return; }
      if (audio) audio.pause();
      audio = new Audio(URL.createObjectURL(await res.blob()));
      audio.play();
    }
    panel.replaceChildren(h('h2', {}, 'Röst'),
      s.error ? h('p', { class: 'item-meta' }, s.error) : null,
      h('div', { class: 'row' },
        h('div', {}, h('label', {}, 'Röst'), select),
        h('div', {}, h('label', {}, 'Tempo '), speed, ' ', speedLabel)),
      h('label', {}, 'Provmening'), sample,
      h('div', { class: 'toolbar', style: 'margin-top:12px' },
        h('button', { onclick: listen }, '▶ Lyssna'),
        h('button', { class: 'primary', onclick: (e) => run(() => api('/api/speech', { method: 'PUT',
          body: { voice: select.value, speed: Number(speed.value) } }), e.target, 'Rösten sparad') }, 'Spara')),
      h('p', { class: 'item-meta' }, `Gäller elevchatten med rösten "Pluggis"${T5(' och Tab5')}.`));
  })();
  return panel;
}

// ---------- Router ----------

async function route() {
  if (state.leaveView) { try { state.leaveView(); } catch { /* ignore */ } state.leaveView = null; }
  let [view, sub] = (location.hash || '#oversikt').slice(1).split('/');
  // Gamla adresser (bokmärken, länkar i texter) leder rätt
  const OLD = { installningar: ['elev', 'coachen'], poang: ['elev', 'poang'], kostnad: ['system', 'kostnad'],
    logg: ['system', 'logg'], simulator: ['system', 'tab5'], kort: ['oversikt'] };
  if (OLD[view]) [view, sub] = OLD[view];
  state.sub = sub || null;
  const render = views[view] || views.oversikt;
  const elevTab = $('#tabs a[data-view=elev]');
  if (elevTab && state.students && state.students.length) (elevTab.querySelector('.lbl') || elevTab).textContent = currentStudentName();
  document.querySelectorAll('#tabs a').forEach(a => a.classList.toggle('active', a.dataset.view === view));
  const main = $('#main');
  main.replaceChildren(h('div', { class: 'empty' }, h('span', { class: 'spinner' }), ' Laddar…'));
  const fresh = h('div');
  try {
    await render(fresh);
    // Flera elever: visa tydligt vems sida det är, så att inget läggs in på fel elev
    const who = state.students && state.students.length > 1 && view !== 'system' 
      ? state.students.find(s => String(s.id) === String(state.studentId)) : null;
    if (who) {
      const others = state.students.filter(s => s !== who);
      fresh.prepend(h('div', { class: 'who-bar' }, '👤 ', h('strong', {}, who.name || `Elev ${who.id}`),
        h('span', { class: 'item-meta' }, ' – läxor, prov, kalender, plan, material och poäng här gäller bara den här eleven. '),
        others.map(o => h('button', { class: 'ghost small', onclick: () => { $('#studentSel').value = String(o.id); selectStudent(o); } },
          `Byt till ${o.name || 'elev ' + o.id}`))));
    }
    main.replaceChildren(fresh);
  } catch (e) {
    main.replaceChildren(h('section', { class: 'panel' }, h('h2', {}, 'Kunde inte ladda'),
      h('p', {}, e.message === '401' ? 'Inte inloggad – ladda om sidan och logga in.' : (e.message || 'Okänt fel'))));
  }
}

async function pollDevice() {
  const el = $('#deviceStatus');
  if (!state.showTab5) return;
  try {
    const r = await fetch('/api/devices');
    if (!r.ok) throw new Error();
    const data = await r.json();
    const id = String(state.deviceId || '').toLowerCase();
    const on = (data.tab5 || data.connected).some(d => String(d).toLowerCase() === id);
    el.classList.toggle('on', on);
    el.textContent = on ? '● Tab5 ansluten' : '○ Tab5 av';
    el.title = on ? `${currentStudentName()}s Tab5 är ansluten`
      : `${currentStudentName()}s Tab5 är inte ansluten just nu (avstängd, sover eller utan WiFi). Detaljer finns under ⚙ på Tab5.`;
  } catch {
    el.classList.remove('on');
    el.textContent = '○ –';
  }
}

// ---------- Elever ----------

/** Visa eller dölj allt som bara gäller Tab5-hårdvaran. */
function applyTab5() {
  document.querySelectorAll('[data-tab5]').forEach(el => { el.hidden = !state.showTab5; });
}
const T5 = (withTab5, without = '') => state.showTab5 ? withTab5 : without;

/** Hämtar elever och fyller elevväljaren. Vald elev styr läxor, plan, kort, poäng och Tab5-id. */
async function loadStudents() {
  const sel = $('#studentSel');
  try {
    state.students = await api('/api/students');
  } catch {
    state.students = [];
  }
  if (!state.students.length) { sel.hidden = true; return; }
  let current = state.students.find(s => String(s.id) === String(state.studentId)) || state.students[0];
  selectStudent(current, false);
  sel.replaceChildren(...state.students.map(s => h('option', { value: s.id }, s.name || `Elev ${s.id}`)));
  sel.value = String(current.id);
  sel.hidden = state.students.length < 2;
}

function selectStudent(s, rerender = true) {
  state.studentId = String(s.id);
  state.deviceId = s.deviceId;
  store.set('lc.student', state.studentId);
  store.set('lc.device', state.deviceId);
  state.homework = [];
  if (rerender) { route(); pollDevice(); }
}

$('#studentSel').addEventListener('change', (e) => {
  const s = state.students.find(x => String(x.id) === e.target.value);
  if (s) selectStudent(s);
});

window.addEventListener('hashchange', route);

// ---- Inloggning: lösenord (cookie i 30 dagar) ----
async function authStatus() {
  try {
    const r = await fetch('/auth/status');
    return await r.json();
  } catch { return { loggedIn: true, passwordSet: true }; }   // servern svarar inte: visa sidan, felen syns där
}

let loginShown = false;
async function requireLogin() {
  if (loginShown) return;
  const st = await authStatus();
  if (!st.loggedIn) showLogin(st);
}

function showLogin(st, mode) {
  if (loginShown) return;
  loginShown = true;
  const overlay = h('div', { class: 'login' });
  document.body.append(overlay);
  const close = () => { overlay.remove(); loginShown = false; };
  const postJson = async (path, body) => {
    const r = await fetch(path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });
    const d = await r.json().catch(() => ({}));
    if (!r.ok) throw new Error(d.error || r.statusText);
    return d;
  };
  const logo = () => h('img', { src: '/logo-220.png', alt: '', class: 'login-logo' });
  const link = (text, to) => h('a', { href: '#', onclick: (e) => { e.preventDefault(); paint(to); } }, text);
  const token = (location.hash.match(/(?:verify|reset)=([\w-]+)/) || [])[1];

  function paint(m) {
    const msg = h('div', { class: 'login-msg', role: 'alert' });
    const ok = h('div', { class: 'login-ok', role: 'status' });
    const email = h('input', { type: 'email', autocomplete: 'username', placeholder: 'namn@exempel.se' });
    const pw = h('input', { type: 'password', autocomplete: m === 'login' ? 'current-password' : 'new-password', placeholder: m === 'login' ? 'Lösenord' : 'Minst 8 tecken' });
    const busy = async (e, fn) => {
      e.preventDefault();
      msg.textContent = ''; ok.textContent = '';
      const btn = e.target.querySelector('button[type=submit]');
      if (btn) btn.disabled = true;
      try { await fn(); } catch (err) { msg.textContent = err.message; } finally { if (btn) btn.disabled = false; }
    };
    let box;
    if (m === 'register') {
      const fam = h('input', { placeholder: 't.ex. Familjen Berg', autocomplete: 'organization' });
      const kid = h('input', { placeholder: 'Elevens förnamn' });
      box = h('form', { class: 'login-box', onsubmit: (e) => busy(e, async () => {
        const d = await postJson('/auth/register', { email: email.value, password: pw.value, familyName: fam.value, studentName: kid.value });
        box.replaceChildren(logo(), h('h1', {}, 'Tack!'),
          h('p', {}, d.verify ? 'Vi har skickat ett mejl – klicka på länken i det för att bekräfta din e-post.' : 'Kontot är skapat.'),
          h('p', {}, 'Sedan godkänner den som kör Pluggis er familj, och du får ett mejl när du kan logga in.'),
          h('button', { class: 'primary', onclick: () => paint('login') }, 'Till inloggningen'));
      }) },
        logo(), h('h1', {}, 'Skapa konto'),
        h('p', { class: 'item-meta' }, 'För en ny familj. Kontot godkänns av den som kör servern innan ni kan logga in.'),
        h('label', {}, 'E-post'), email, h('label', {}, 'Lösenord'), pw,
        h('label', {}, 'Familjens namn'), fam, h('label', {}, 'Elevens förnamn'), kid,
        h('p', { class: 'item-meta' }, 'Ni behöver en egen nyckel till Claude med krediter på (ni betalar Anthropic per användning – ungefär 25–150 kr i månaden per elev, oftast runt 60 kr). Den lägger ni in efter godkännandet.'),
        msg, h('button', { class: 'primary', type: 'submit' }, 'Skapa konto'),
        h('p', { class: 'item-meta' }, 'Har du redan ett konto? ', link('Logga in', 'login')));
    } else if (m === 'forgot') {
      box = h('form', { class: 'login-box', onsubmit: (e) => busy(e, async () => {
        const d = await postJson('/auth/forgot', { email: email.value });
        ok.textContent = d.mail ? 'Finns kontot har vi skickat ett mejl med en länk (gäller en timme).'
          : 'Servern kan inte skicka mejl. Be den som kör Pluggis om hjälp.';
      }) },
        logo(), h('h1', {}, 'Glömt lösenordet'),
        h('label', {}, 'E-post'), email, msg, ok,
        h('button', { class: 'primary', type: 'submit' }, 'Skicka länk'),
        h('p', { class: 'item-meta' }, link('Tillbaka till inloggningen', 'login')));
    } else if (m === 'reset') {
      const pw2 = h('input', { type: 'password', autocomplete: 'new-password', placeholder: 'Samma igen' });
      box = h('form', { class: 'login-box', onsubmit: (e) => busy(e, async () => {
        if (pw.value !== pw2.value) throw new Error('Lösenorden är inte lika');
        await postJson('/auth/reset', { token, password: pw.value });
        history.replaceState(null, '', location.pathname);
        box.replaceChildren(logo(), h('h1', {}, 'Klart!'), h('p', {}, 'Ditt nya lösenord är sparat.'),
          h('button', { class: 'primary', onclick: () => paint('login') }, 'Logga in'));
      }) },
        logo(), h('h1', {}, 'Välj lösenord'),
        h('label', {}, 'Nytt lösenord'), pw, pw2, msg,
        h('button', { class: 'primary', type: 'submit' }, 'Spara'));
    } else if (m === 'verify') {
      box = h('div', { class: 'login-box' }, logo(), h('h1', {}, 'Bekräftar …'));
      postJson('/auth/verify', { token }).then(() => {
        history.replaceState(null, '', location.pathname);
        box.replaceChildren(logo(), h('h1', {}, 'E-posten är bekräftad'),
          h('p', {}, 'Nu väntar ni på att den som kör Pluggis godkänner er familj. Ni får ett mejl när det är klart.'),
          h('button', { class: 'primary', onclick: () => paint('login') }, 'Till inloggningen'));
      }).catch(err => box.replaceChildren(logo(), h('h1', {}, 'Länken gäller inte'), h('p', {}, err.message),
        h('button', { class: 'primary', onclick: () => paint('login') }, 'Till inloggningen')));
    } else {
      box = h('form', { class: 'login-box', onsubmit: (e) => busy(e, async () => {
        await postJson('/auth/login', { email: email.value, password: pw.value });
        close();
        state.me = await authStatus();
        startAdmin();
      }) },
        logo(), h('h1', {}, 'Logga in'),
        h('p', { class: 'item-meta' }, 'Föräldravyn i Pluggis.'),
        h('label', {}, 'E-post'), email, h('label', {}, 'Lösenord'), pw, msg,
        h('button', { class: 'primary', type: 'submit' }, 'Logga in'),
        h('p', { class: 'item-meta' }, link('Glömt lösenordet?', 'forgot'), ' · ', link('Skapa konto för en ny familj', 'register')));
    }
    overlay.replaceChildren(box);
    setTimeout(() => box.querySelector('input')?.focus(), 50);
  }
  paint(mode || (/verify=/.test(location.hash) ? 'verify' : /reset=/.test(location.hash) ? 'reset' : /register/.test(location.hash) ? 'register' : 'login'));
}

let started = false;
function startAdmin() {
  if (started) return;
  started = true;
  applyTab5();
  loadStudents().then(() => { route(); pollDevice(); });
  setInterval(pollDevice, 30000);
}

try { localStorage.removeItem('lc.token'); } catch { /* gammal token behövs inte längre */ }
authStatus().then(st => {
  state.me = st;
  // Länkar från mejl (#verify=… / #reset=…) öppnar rätt ruta även om någon redan är inloggad
  if (/(verify|reset)=/.test(location.hash) || (!st.loggedIn && /register/.test(location.hash))) showLogin(st);
  else if (st.loggedIn) startAdmin();
  else showLogin(st);
});

// ---- Ljust/mörkt: ◐ följer telefonen/datorn, ☀ ljust, ☾ mörkt. Sparas i webbläsaren (samma för appen och admin). ----
(function themeToggle() {
  const btn = document.getElementById('theme');
  if (!btn) return;
  const order = ['auto', 'light', 'dark'];
  const names = { auto: 'Följer telefonen/datorn', light: 'Ljust', dark: 'Mörkt' };
  const get = () => { try { return localStorage.getItem('pluggis.theme') || 'auto'; } catch { return 'auto'; } };
  const paint = (t) => {
    if (t === 'auto') delete document.documentElement.dataset.theme; else document.documentElement.dataset.theme = t;
    btn.textContent = { auto: '🌓', light: '☀️', dark: '🌙' }[t];
    btn.title = `Tema: ${names[t]} – tryck för att byta`;
  };
  paint(get());
  btn.addEventListener('click', () => {
    const t = order[(order.indexOf(get()) + 1) % order.length];
    try { localStorage.setItem('pluggis.theme', t); } catch { /* bara den här gången */ }
    paint(t);
    toast(names[t]);
  });
})();

// ---- Språk i föräldravyn (svenska/engelska), sparas i webbläsaren. Elevens språk väljs under Coachen. ----
(function langToggle() {
  const btn = document.getElementById('langBtn');
  if (!btn || !window.I18N) return;
  btn.textContent = I18N.lang === 'en' ? 'EN' : 'SV';
  btn.addEventListener('click', () => {
    const next = I18N.lang === 'en' ? 'sv' : 'en';
    if (!I18N.setLang(next)) location.reload();   // datum och allt ritas om på det nya språket
  });
})();

/**
 * Ny version av föräldravyn på servern? Hemskärmsappen på iPhone laddas inte om när man växlar tillbaka till den,
 * så vi frågar när den kommer fram (och var tionde minut) och laddar om – inte mitt i en osparad ändring.
 */
let adminVersion = null;
async function checkAdminVersion() {
  let v;
  try { v = (await api('/api/chat/me')).adminVersion; } catch { return; }
  if (!v) return;
  if (!adminVersion) { adminVersion = v; return; }
  if (v === adminVersion) return;
  const reload = () => {
    if (document.querySelector('.savebar.dirty') || document.activeElement?.matches('input, textarea, select')) { setTimeout(reload, 15000); return; }
    location.reload();
  };
  reload();
}
checkAdminVersion();
document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'visible') checkAdminVersion(); });
setInterval(() => { if (document.visibilityState === 'visible') checkAdminVersion(); }, 10 * 60 * 1000);
