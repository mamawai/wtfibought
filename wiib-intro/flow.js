'use strict';
/* ============================================================
   全站共用的小工具、图标、圆点画布、那只小鸟 + 滚动故事
   滚动故事：一整屏圆点行情钉住不动，小鸟停在线头上，往下滚一下走一步，往上滚退一步
   ============================================================ */

/* ---------- 基础（别的脚本也用这几样） ---------- */
const REDUCED = matchMedia('(prefers-reduced-motion: reduce)').matches;
const store = {
  get(k) { try { return localStorage.getItem(k); } catch { return null; } },
  set(k, v) { try { localStorage.setItem(k, v); } catch { } }
};
let LANG = store.get('wiib-intro-lang') || ((navigator.language || '').startsWith('zh') ? 'zh' : 'en');
if (LANG !== 'zh' && LANG !== 'en') LANG = 'zh';
const T = o => typeof o === 'string' ? o : (o[LANG] ?? o.zh);

const esc = s => String(s).replace(/[&<>"]/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));
/* 词条里的 {名字} 换成值 */
const fmt = (o, vars) => T(o).replace(/\{(\w+)\}/g, (_, k) => vars[k]);
const fnum = (n, d = 2) => n.toLocaleString('en-US', { minimumFractionDigits: d, maximumFractionDigits: d });
const signed = (n, d = 2) => (n >= 0 ? '+' : '') + fnum(n, d);
/* 新加坡时间：月/日、时:分 */
function sgDt(t) {
  const d = new Date(t + 8 * 3600e3), p = n => String(n).padStart(2, '0');
  return { day: `${p(d.getUTCMonth() + 1)}/${p(d.getUTCDate())}`, hm: `${p(d.getUTCHours())}:${p(d.getUTCMinutes())}` };
}
const fmtDt = t => { const s = sgDt(t); return `${s.day} ${s.hm}`; };
const fmtHm = t => sgDt(t).hm;
/* 收益率大数：小数位另起一截放进 <i>，由样式压淡；正负按取整后的看（-0.004 写成 +0.00） */
function pnlHtml(v) {
  const r = Math.round(v * 100) / 100, [int, dec] = Math.abs(r).toFixed(2).split('.');
  return `${r >= 0 ? '+' : '-'}${int}<i>.${dec}%</i>`;
}
/* 只在文字变了才写：每秒重算时不打断用户正在选的字 */
const putText = (el, s) => { if (el.textContent !== s) el.textContent = s; };
/* 手机不挂看板和行情板 */
const MOBILE = matchMedia('(max-width: 900px)');
/* ?shot 是截长图用的：入场动画全关 */
const SHOT = location.search.includes('shot');
/* 不放动效的场合：画面直接摆到位 */
const STILL = REDUCED || SHOT;
const clamp01 = v => Math.min(1, Math.max(0, v));
const mix = (a, b, f) => a + (b - a) * f;
/* v 从 a 走到 b，换成 0~1，两头放缓 */
const ramp = (v, a, b) => { const s = clamp01((v - a) / (b - a)); return s * s * (3 - 2 * s); };
/* 一条折线 [[横向, 纵向], …] 在 u 处的纵向，中间走缓 */
function lineAt(line, u) {
  let i = 0;
  while (i < line.length - 2 && u > line[i + 1][0]) i++;
  const [u0, v0] = line[i], [u1, v1] = line[i + 1];
  return v0 + (v1 - v0) * ramp(u, u0, u1);
}

/* 数位滚动：每个数字是一条 0–9 竖排带子，start 是起始停在哪一位，滚到 data-d 那一位由调用方写 transform */
const stripHtml = (d, start, delay = 0) => `<span class="dg"><span class="dstrip" data-d="${d}" style="transform:translateY(-${start}em);transition-delay:${delay}ms">${'0123456789'.split('').map(x => `<i>${x}</i>`).join('')}</span></span>`;
const randDigit = () => Math.floor(Math.random() * 10);
/* 数字 → 数位带子：数字字符变成 0–9 竖排带，逗号小数点原样；from=从随机位起滚 */
function digitsHtml(v, dec, from) {
  const s = v.toLocaleString('en-US', { minimumFractionDigits: dec, maximumFractionDigits: dec });
  return s.split('').map((ch, i) => /\d/.test(ch) ? stripHtml(ch, from ? randDigit() : ch, i * 40) : `<span class="dc">${ch}</span>`).join('');
}
/* 只滚数位，不重建节点；位数变了才整体重画 */
function rollTo(el, v, dec) {
  const s = v.toLocaleString('en-US', { minimumFractionDigits: dec, maximumFractionDigits: dec });
  const strips = el.querySelectorAll('.dstrip');
  const digits = s.replace(/[^\d]/g, '');
  if (strips.length !== digits.length) { el.innerHTML = digitsHtml(v, dec, false); return; }
  strips.forEach((st, i) => { st.style.transitionDelay = '0ms'; st.style.transform = `translateY(-${digits[i]}em)`; });
}

/* ---------- 图标内嵌（lucide 线稿，MIT），不依赖任何 CDN ---------- */
const ICONS = {
  'sun': '<circle cx="12" cy="12" r="4"/><path d="M12 2v2"/><path d="M12 20v2"/><path d="m4.93 4.93 1.41 1.41"/><path d="m17.66 17.66 1.41 1.41"/><path d="M2 12h2"/><path d="M20 12h2"/><path d="m6.34 17.66-1.41 1.41"/><path d="m19.07 4.93-1.41 1.41"/>',
  'moon': '<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/>',
  'languages': '<path d="m5 8 6 6"/><path d="m4 14 6-6 2-3"/><path d="M2 5h12"/><path d="M7 2h1"/><path d="m22 22-5-10-5 10"/><path d="M14 18h6"/>',
  'github': '<path d="M15 22v-4a4.8 4.8 0 0 0-1-3.5c3 0 6-2 6-5.5.08-1.25-.27-2.48-1-3.5.28-1.15.28-2.35 0-3.5 0 0-1 0-3 1.5-2.64-.5-5.36-.5-8 0C6 2 5 2 5 2c-.3 1.15-.3 2.35 0 3.5A5.403 5.403 0 0 0 4 9c0 3.5 3 5.5 6 5.5-.39.49-.68 1.05-.85 1.65-.17.6-.22 1.23-.15 1.85v4"/><path d="M9 18c-4.51 2-5-2-7-2"/>',
  'arrow-right': '<path d="M5 12h14"/><path d="m12 5 7 7-7 7"/>',
  'arrow-up-right': '<path d="M7 7h10v10"/><path d="M7 17 17 7"/>',
  'chevron-down': '<path d="m6 9 6 6 6-6"/>',
  'chevron-right': '<path d="m9 18 6-6-6-6"/>',
  'chevrons-down': '<path d="m7 6 5 5 5-5"/><path d="m7 13 5 5 5-5"/>',
  'chevrons-up': '<path d="m17 11-5-5-5 5"/><path d="m17 18-5-5-5 5"/>',
  'notebook-pen': '<path d="M13.4 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-7.4"/><path d="M2 6h4"/><path d="M2 10h4"/><path d="M2 14h4"/><path d="M2 18h4"/><path d="M21.4 4.6a2 2 0 0 0-2.8 0L12 11.2V14h2.8l6.6-6.6a2 2 0 0 0 0-2.8Z"/>'
};
function icons(scope) {
  (scope || document).querySelectorAll('svg[data-icon]').forEach(s => {
    const body = ICONS[s.getAttribute('data-icon')];
    if (!body) return;
    s.setAttribute('viewBox', '0 0 24 24');
    s.setAttribute('fill', 'none');
    s.setAttribute('stroke', 'currentColor');
    s.setAttribute('stroke-width', '1.75');
    s.setAttribute('stroke-linecap', 'round');
    s.setAttribute('stroke-linejoin', 'round');
    s.innerHTML = body;
  });
}

/* ============================================================
   圆点画布：先在一张小画布上照常画，再把每个格点那儿的颜色读出来，画成一颗颗点
   小画布上用四种颜料：墨、橙、红、绿，越淡点越小；底是黑的，画黑就是擦掉
   draw(g, 秒, 过了几秒, 宽, 高, on) 按页面上的像素画就行；on(c => …) 是等点画完了，在上面用平滑线条再画点什么
   ============================================================ */
const shade = (r, g, b) => (a = 1) => `rgb(${[r, g, b].map(v => Math.round(v * a * 255)).join()})`;
const INK = shade(1, 0, 0), ORANGE = shade(0, 1, 0), RED = shade(0, 0, 1), GREEN = shade(0, 1, 1), NONE = '#000';
/* 平滑线条用的真颜色，正在画哪块就是哪块的：对话那块屏一直是深色，别处跟着明暗走。ROOT_PAL 是整页的那套 */
let PAL = {}, ROOT_PAL = {};
function readPal(el) {
  const css = getComputedStyle(el), v = n => css.getPropertyValue(`--color-${n}`).trim();
  return { ink: v('foreground'), bg: v('background'), orange: v('primary'), red: v('loss'), green: v('gain'), mute: v('faint') };
}
const SCENES = [];
const recolorScenes = () => { ROOT_PAL = readPal(document.documentElement); SCENES.forEach(s => s.recolor()); };
function dotScene(box, cv, { cells, draw, measure, seen }) {
  const cx = cv.getContext('2d'), bg = document.createElement('canvas');
  const pad = document.createElement('canvas'), g = pad.getContext('2d', { willReadFrequently: true });
  const s = { W: 0, H: 0, visible: false };
  let dpr = 1, cell = 10, cols = 0, rows = 0, K, A, C, raf = 0, last = 0;
  const px = (i, j) => i * cell + (j & 1 ? cell / 2 : 0);
  const fill = (c, dots) => {
    c.beginPath();
    for (let i = 0; i < dots.length; i += 3) {
      c.moveTo(dots[i] + dots[i + 2], dots[i + 1]);
      c.arc(dots[i], dots[i + 1], dots[i + 2], 0, Math.PI * 2);
    }
    c.fill();
  };
  s.wake = () => { if (!raf && s.W && (s.visible || STILL)) raf = requestAnimationFrame(paint); };
  // 底下那层最淡的点不会变，画好一张垫着
  s.recolor = () => {
    const c = bg.getContext('2d'), dots = [], r = cell * .46 * DOT_BASE ** .8;
    s.pal = readPal(box);
    bg.width = cv.width; bg.height = cv.height;
    for (let j = 0; j < rows; j++) for (let i = 0; i < cols; i++) dots.push(px(i, j), j * cell, r);
    c.setTransform(dpr, 0, 0, dpr, 0, 0);
    c.fillStyle = s.pal.ink; c.globalAlpha = DOT_ALPHA[0];
    fill(c, dots);
    s.wake();
  };
  const size = () => {
    dpr = Math.min(2, devicePixelRatio || 1);
    s.W = box.clientWidth; s.H = box.clientHeight;
    cell = s.W < 700 ? cells[1] : cells[0];
    cv.width = Math.round(s.W * dpr); cv.height = Math.round(s.H * dpr);
    cols = Math.ceil(s.W / cell) + 1; rows = Math.ceil(s.H / cell) + 1;
    pad.width = cols * 2; pad.height = rows * 2;
    K = new Float32Array(cols * rows); A = new Float32Array(cols * rows); C = new Uint8Array(cols * rows);
    measure?.(s.W, s.H);
    s.recolor();
  };
  function paint(ts) {
    raf = 0;
    PAL = s.pal;
    const dt = Math.min(60, ts - last || 16), ease = STILL ? 1 : 1 - Math.exp(-dt / 60), dot = cell * .46, after = [];
    last = ts;
    g.setTransform(1, 0, 0, 1, 0, 0);
    g.fillStyle = NONE; g.fillRect(0, 0, pad.width, pad.height);
    g.setTransform(2 / cell, 0, 0, 2 / cell, .5, .5);
    g.lineCap = g.lineJoin = 'round';
    draw(g, ts / 1000, dt / 1000, s.W, s.H, fn => after.push(fn));
    const data = g.getImageData(0, 0, pad.width, pad.height).data;
    // 每种颜色按浓淡分三档：外圈的点又小又浅，图样一胀一缩就看得出外圈在动
    const gray = [[], [], []], lit = Array.from({ length: 9 }, () => []), tier = v => v > .8 ? 2 : v > .44 ? 1 : 0;
    for (let j = 0, n = 0; j < rows; j++) for (let i = 0; i < cols; i++, n++) {
      const o = (j * 2 * pad.width + i * 2 + (j & 1)) * 4, r = data[o] / 255, gr = data[o + 1] / 255, b = data[o + 2] / 255;
      const a = Math.max(gr, b);
      K[n] += (r - K[n]) * ease; A[n] += (a - A[n]) * ease;
      if (a > .06) C[n] = b < gr * .6 ? 0 : gr < b * .6 ? 1 : 2;
      // 有颜色的和墨色叠在一起时，谁浓画谁
      if (A[n] > Math.max(.06, K[n] * .5)) lit[C[n] * 3 + tier(A[n])].push(px(i, j), j * cell, dot * A[n] ** .7);
      else if (K[n] > DOT_BASE) gray[tier(K[n])].push(px(i, j), j * cell, dot * K[n] ** .8);
    }
    cx.setTransform(1, 0, 0, 1, 0, 0);
    cx.clearRect(0, 0, cv.width, cv.height);
    cx.drawImage(bg, 0, 0);
    cx.setTransform(dpr, 0, 0, dpr, 0, 0);
    cx.fillStyle = PAL.ink;
    gray.forEach((dots, i) => { cx.globalAlpha = DOT_ALPHA[i]; fill(cx, dots); });
    lit.forEach((dots, i) => { cx.fillStyle = [PAL.orange, PAL.red, PAL.green][i / 3 | 0]; cx.globalAlpha = [.4, .68, 1][i % 3]; fill(cx, dots); });
    cx.globalAlpha = 1;
    cx.lineCap = cx.lineJoin = 'round';
    for (const fn of after) { cx.save(); fn(cx); cx.restore(); }
    if (!STILL) s.wake();
  }
  SCENES.push(s);
  new ResizeObserver(size).observe(box);
  new IntersectionObserver(es => { s.visible = es[0].isIntersecting; if (s.visible) { seen?.(); s.wake(); } }).observe(box);
  return s;
}

/* ---------- 几样画具（画在小画布上，出来是点） ---------- */
const blob = (g, x, y, rx, ry, c, rot = 0) => { g.fillStyle = c; g.beginPath(); g.ellipse(x, y, rx, ry, rot, 0, 7); g.fill(); };
const poly = (g, pts, c) => { g.fillStyle = c; g.beginPath(); pts.forEach(([x, y], i) => i ? g.lineTo(x, y) : g.moveTo(x, y)); g.closePath(); g.fill(); };
const stroke = (g, pts, w, c) => { g.strokeStyle = c; g.lineWidth = w; g.beginPath(); pts.forEach(([x, y], i) => i ? g.lineTo(x, y) : g.moveTo(x, y)); g.stroke(); };
/* 用圆点拼一行大字，(x, y) 是正中；字和图样乘上 breathe 就一直轻轻胀缩，外圈的点跟着一明一暗 */
const breathe = t => 1 + Math.sin(t * 1.6) * .018;
function dotText(g, text, x, y, size, c) {
  g.font = `600 ${size}px "Geist Variable", sans-serif`;
  g.textAlign = 'center'; g.textBaseline = 'middle';
  g.fillStyle = c; g.fillText(text, x, y);
}
/* 一道山脊：线在最上面最浓，往下按 fade 淡没；color 是哪种颜料 */
function ridge(g, pts, floor, fade, color = INK, k = 1) {
  const [x0] = pts[0], [x1] = pts[pts.length - 1];
  for (let d = 0; d < fade * 3; d += 9) poly(g, [...pts.map(([x, y]) => [x, y + d]), [x1, floor], [x0, floor]], color(k * Math.exp(-d / fade)));
}
/* 一圈涟漪：f 0~1 从小到大、越走越淡 */
function ring(g, x, y, r, f, c) {
  if (f <= 0 || f >= 1) return;
  // 叠上去，不盖掉底下的行情
  g.globalCompositeOperation = 'lighter';
  g.strokeStyle = c(1 - f); g.lineWidth = 34;
  g.beginPath(); g.arc(x, y, Math.max(1, r * f), 0, 7); g.stroke();
  g.globalCompositeOperation = 'source-over';
}

/* ============================================================
   那只小鸟，用平滑线条画在点上面。(x, y) 站着是脚底、飞着是身子正中；s 多高（像素）；face 朝右 1 朝左 -1
   pose：sit 站着 / fly 飞；flap 翅膀扇到哪了（弧度，一圈一下），glide 0~1 张开翅膀滑翔
   look 站着时头朝哪：SIDE 朝前、0 正对着你、-SIDE 扭头往后
   sleep 0~1 睡着多深；guest 是来围观的，通身灰
   ============================================================ */
const SIDE = Math.PI / 2;
/* 摇头：f 0~1 摇完一轮，身子不动 */
const shakeHead = f => mix(SIDE, .3 + Math.sin(f * Math.PI * 5) * .95, ramp(f, 0, .12) * (1 - ramp(f, .88, 1)));
function bird(c, { x, y, s, face = 1, pose = 'sit', rot = 0, flap = 0, glide = 0, look = SIDE, sleep = 0, squash = 0, guest = false }) {
  const u = s / 100, body = guest ? PAL.mute : PAL.ink;
  const path = (d, color) => { c.fillStyle = color; c.beginPath(); d(); c.closePath(); c.fill(); };
  // 眼睛转到侧边就变窄
  const eye = (ex, ey, wide = 1) => {
    c.strokeStyle = PAL.bg; c.fillStyle = PAL.bg;
    if (sleep > .5) { c.lineWidth = 2.4; c.beginPath(); c.arc(ex, ey - 1.5, 3.4 * wide, .3, Math.PI - .3); c.stroke(); }
    else { c.beginPath(); c.ellipse(ex, ey, 3.3 * wide, 3.3, 0, 0, 7); c.fill(); }
  };
  c.translate(x, y);
  c.scale(face * u * (1 + squash * .6), u * (1 - squash));
  c.rotate(rot);
  if (pose === 'sit') {
    c.translate(-46, -96);
    c.strokeStyle = guest ? PAL.mute : PAL.orange; c.lineWidth = 2.6;
    c.beginPath(); c.moveTo(43, 78); c.lineTo(41, 95); c.moveTo(52, 78); c.lineTo(52, 95); c.stroke();
    // 身子：头顶 → 后颈 → 背 → 尾尖 → 肚子 → 胸
    const shape = () => {
      c.moveTo(72, 27);
      c.bezierCurveTo(70, 14, 50, 11, 44, 25); c.bezierCurveTo(41, 34, 30, 41, 25, 53);
      c.bezierCurveTo(20, 65, 12, 78, 0, 95); c.lineTo(9, 99);
      c.bezierCurveTo(17, 92, 26, 85, 36, 81); c.bezierCurveTo(54, 87, 71, 76, 74, 57);
      c.bezierCurveTo(76, 45, 74, 37, 72, 27);
    };
    path(shape, body);
    if (!guest) {
      // 橙色的胸口，不出身子的边
      c.save(); c.beginPath(); shape(); c.closePath(); c.clip();
      path(() => { c.moveTo(80, 33); c.bezierCurveTo(60, 38, 56, 50, 60, 62); c.bezierCurveTo(62, 72, 56, 80, 44, 88); c.lineTo(90, 90); }, PAL.orange);
      c.restore();
    }
    // 收着的翅膀，留一道底色的缝
    c.lineWidth = 2.4; c.strokeStyle = PAL.bg;
    c.beginPath(); c.moveTo(45, 41); c.bezierCurveTo(60, 50, 56, 68, 36, 77); c.bezierCurveTo(28, 81, 20, 87, 12, 94); c.stroke();
    // 头是个球：嘴和眼睛按朝向绕着它转，正对着你时嘴是脸中间一小块
    const hx = 58, sn = Math.sin(look), cs = Math.cos(look);
    path(() => { c.moveTo(hx + 11 * sn, 21); c.quadraticCurveTo(hx + 19 * sn, 23, hx + 24 * sn, 29); c.quadraticCurveTo(hx + 18 * sn, 31, hx + 12 * sn, 31); }, body);
    if (cs > .2) path(() => { const bx = hx + 9 * sn, w = 4.6 * cs; c.moveTo(bx - w, 29); c.lineTo(bx, 26.5); c.lineTo(bx + w, 29); c.lineTo(bx + 3 * sn, 35); }, PAL.bg);
    for (const d of [-1, 1]) {
      const a = look + d * mix(.62, 1.29, Math.abs(sn)), wide = Math.cos(a);
      if (wide > .15) eye(hx + 14.5 * Math.sin(a), 25, wide);
    }
  } else {
    // 翅膀往下扇时身子往上顶一点
    c.translate(-50, -50 + Math.cos(flap) * 2.5 * (1 - glide));
    // 翅膀分两节：胳膊带着翅尖，翅尖慢半拍。near 1 是靠近你的那只，-1 是远处那只
    const wing = near => {
      const arm = mix(Math.sin(flap) * .95 + .15, .95, glide), hand = mix(Math.sin(flap - .9) * 1.15 + .15, .6, glide);
      const go = ([x, y], len, a, back) => [x + len * back, y + len * (near * .2 * Math.cos(a) - Math.sin(a))];
      // 肩、腕、翅尖、后缘、翅根；扇平的时候翅尖往后掠
      const s0 = near > 0 ? [64, 46] : [70, 43], w = go(s0, 30, arm, -.08), tip = go(w, 46, hand, -.55 - .45 * Math.cos(hand) ** 4);
      const lead = go(w, 28, hand, -.14), rear = [w[0] - 24, w[1] + 10 * Math.sin(arm)], root = [s0[0] - 32, s0[1] + 9];
      // 羽尖：从 a 到 b 分成 n 小瓣，每瓣往后鼓一点；翅膀侧对着你、收成一条时就不分瓣了
      const puff = 3.4 * clamp01(Math.abs(tip[1] - rear[1]) / 34);
      const feathers = (a, b, n) => {
        for (let i = 1; i <= n; i++) c.quadraticCurveTo(mix(a[0], b[0], (i - .5) / n) - puff, mix(a[1], b[1], (i - .4) / n), mix(a[0], b[0], i / n), mix(a[1], b[1], i / n));
      };
      path(() => {
        c.moveTo(...s0); c.quadraticCurveTo(s0[0] + 3, mix(s0[1], w[1], .6), ...w); c.quadraticCurveTo(...lead, ...tip);
        feathers(tip, rear, 4); feathers(rear, root, 2);
      }, body);
      if (near < 0) return;
      // 翅膀中间一道底色的缝，跟站着时那道一样：不出翅膀的边，扇平了就淡掉
      const mid = (a, b, f) => [mix(a[0], b[0], f), mix(a[1], b[1], f)];
      c.save(); c.clip();
      c.globalAlpha = clamp01((Math.abs(tip[1] - s0[1]) - 20) / 14);
      c.lineWidth = 2.2; c.strokeStyle = PAL.bg;
      c.beginPath(); c.moveTo(...mid(s0, root, .3)); c.quadraticCurveTo(...mid(w, rear, .3), ...mid(mid(w, rear, .5), tip, .72)); c.stroke();
      c.restore();
    };
    c.globalAlpha = .45; wing(-1); c.globalAlpha = 1;
    // 尾巴张开一点，中间一个小缺口
    path(() => { c.moveTo(40, 43); c.quadraticCurveTo(18, 50, -3, 45); c.lineTo(1, 53); c.lineTo(-6, 60); c.quadraticCurveTo(18, 59, 40, 68); }, body);
    // 身子：头顶 → 后颈 → 背 → 尾根 → 肚子 → 胸
    const shape = () => {
      c.moveTo(90, 42);
      c.bezierCurveTo(89, 28, 69, 26, 61, 35); c.bezierCurveTo(50, 40, 36, 43, 24, 49);
      c.lineTo(24, 60); c.bezierCurveTo(38, 70, 58, 73, 72, 66); c.bezierCurveTo(84, 60, 91, 53, 90, 42);
    };
    path(shape, body);
    if (!guest) {
      c.save(); c.beginPath(); shape(); c.closePath(); c.clip();
      path(() => { c.moveTo(96, 46); c.bezierCurveTo(80, 47, 72, 56, 58, 60); c.bezierCurveTo(48, 63, 42, 66, 36, 72); c.lineTo(96, 76); }, PAL.orange);
      c.restore();
    }
    wing(1);
    path(() => { c.moveTo(88, 36); c.quadraticCurveTo(96, 38, 101, 44); c.quadraticCurveTo(95, 46, 89, 46); }, body);
    eye(80, 40);
  }
}
/* 一面小旗：吃过亏、做完单的地方插一面。(x, y) 是杆脚，h 多高，up 0~1 插上来多少 */
function flag(c, x, y, h, t, up = 1) {
  if (up <= 0) return;
  const top = y - h * up, w = Math.sin(t * 4) * h * .05;
  c.strokeStyle = PAL.ink; c.lineWidth = Math.max(2, h * .05);
  c.beginPath(); c.moveTo(x, y); c.lineTo(x, top); c.stroke();
  const f = ramp(up, .5, 1);
  c.fillStyle = PAL.orange; c.beginPath(); c.moveTo(x, top);
  c.quadraticCurveTo(x + h * .28 * f, top + h * .02 + w, x + h * .56 * f, top + h * .19 + w); c.quadraticCurveTo(x + h * .28 * f, top + h * .3 - w, x, top + h * .4); c.fill();
}

/* ============================================================
   滚动故事：一只 trader 的一笔空单，从醒来到记下来
   ============================================================ */
/* 每一步只有一句大字，ms 是这一步演多久；下单那一步的倍数由圆点拼出来，大字只写 short，全句留给读屏 */
const STORY = [
  { ms: 1500, t: { zh: '21:00，它醒了', en: '21:00. It wakes.' } },
  { ms: 1800, t: { zh: '看盘', en: 'It looks' } },
  { ms: 1300, t: { zh: '看跌', en: 'Bearish' } },
  { ms: 2000, t: { zh: '别追', en: 'Don’t chase' } },
  { ms: 3400, t: { zh: '做空，25 倍被拦下，改 8 倍', en: 'Short: 25× blocked, 8× goes in' }, short: { zh: '做空', en: 'Short' } },
  { ms: 3000, t: { zh: '全程公开', en: 'All in the open' } },
  { ms: 1500, t: { zh: '平仓后，记下来', en: 'Closed. Noted.' } }
];
const [S_WAKE, S_LOOK, S_VIEW, S_RECALL, S_ORDER, S_OPEN, S_KEEP] = STORY.keys();
/* 往回退一步用多久；同一下滚动的余劲不算第二下：停这么久没动静才算新的一下，一直滚着不停的，每步演完再等这么久接着走 */
const BACK_MS = 420, NEW_GESTURE_MS = 160, KEEP_ROLLING_MS = 600;
/* 「别追」那一步，贴着上次那段行情放的一句 */
const LAST_NOTE = { zh: '上次追空，止损', en: 'chased last time, stopped out' };
/* 行情：[横向 0~1, 纵向 0（最高）~1（最低）]。先急跌、反抽，再走低，反抽停在前高下面，之后跌到止盈 */
const PRICE = [[0, .04], [.05, .14], [.1, .08], [.18, .46], [.22, .6], [.27, .42], [.32, .28], [.4, .5], [.47, .74], [.52, .78],
  [.57, .56], [.62, .44], [.67, .57], [.73, .51], [.82, .76], [.9, .92], [1, .88]];
/* 它停在哪、最后落在哪、「上次」是哪一段、上次摔在哪 */
const U_NOW = .62, U_END = .9, LAST_FROM = .13, LAST_TO = .335, U_LAST = .225;
/* 公开那一步飞来围观的几只：停在行情线的哪儿、多大、脸朝哪 */
const GUESTS = [[.05, .8, 1], [.33, .95, 1], [.365, .72, 1], [.505, .85, 1], [.735, .78, -1]];

/* 大字、图上的字、底下的刻度：切语言时重写 */
let storyShow = () => { };
function renderStory() {
  document.getElementById('say').innerHTML = STORY.map(s => `<li>${s.short ? `<span class="sr">${esc(T(s.t))}</span><span aria-hidden="true">${esc(T(s.short))}</span>` : esc(T(s.t))}</li>`).join('');
  document.getElementById('ticks').innerHTML = STORY.map((s, i) => `<button type="button" data-step="${i}" aria-label="${esc(T(s.t))}"><i></i></button>`).join('');
  document.getElementById('last-note').textContent = T(LAST_NOTE);
  storyShow();
}

function startStory() {
  const host = document.getElementById('s-wake'), stage = host.querySelector('.stage');
  const say = document.getElementById('say'), ticks = document.getElementById('ticks'), note = document.getElementById('last-note');
  const N = STORY.length;
  // 行情画在哪两条线之间、顶栏多高、鸟多高
  let top = 0, low = 0, stick = 0, size = 0;
  // 走到第几步、这一步演了多少
  let step = SHOT ? S_ORDER : 0, q = SHOT ? 1 : 0;
  // 正在演的这一段：从哪演到哪、几点开始、演多久；没在演是 null
  let run = null;
  // locked 页面钉住、滚动只换步；done 走完过一遍，以后不再钉
  let locked = false, done = SHOT;
  const yOf = v => top + (low - top) * v;

  // 大字、刻度、图上的字换到现在这一步
  const show = () => {
    [...say.children].forEach((li, i) => { li.className = i === step ? 'on' : i < step ? 'past' : ''; });
    [...ticks.children].forEach((b, i) => {
      b.firstElementChild.style.transform = `scaleX(${i < step ? 1 : i > step ? 0 : q.toFixed(3)})`;
      b.toggleAttribute('aria-current', i === step);
    });
    note.classList.toggle('on', step === S_RECALL);
    scene.wake();
  };

  const scene = dotScene(stage, stage.querySelector('canvas'), {
    cells: [12, 9],
    seen: () => show(),
    measure: (W, H) => {
      stick = parseFloat(getComputedStyle(stage).top) || 0;
      size = Math.min(92, W * .17);
      top = H * .44; low = H * .86;
      note.style.left = `${(LAST_FROM + .03) * W}px`; note.style.top = `${yOf(.1)}px`;
      show();
    },
    draw: (g, t, dt, W, H, on) => {
      if (run) {
        const f = Math.min(1, (performance.now() - run.at) / run.ms), p = run.from + (run.to - run.from) * f;
        step = Math.min(N - 1, Math.floor(p)); q = p - step;
        if (f === 1) { step = run.step; q = 1; run = null; }
        show();
      }
      const Y = u => yOf(lineAt(PRICE, u)), px = U_NOW * W, py = Y(U_NOW), floor = H - 34, fade = (low - top) * .3;
      const go = step === S_OPEN ? ramp(q, .2, .85) : step > S_OPEN ? 1 : 0, front = mix(U_NOW, U_END, go);
      const cut = (a, b) => { const pts = []; for (let u = a; u < b; u += .006) pts.push([u * W, Y(u)]); return [...pts, [b * W, Y(b)]]; };

      // 公开：整屏的点一圈圈亮起来，垫在最底下
      if (step === S_OPEN) blob(g, px, py, W * 1.3 * ramp(q, 0, .6), W * 1.3 * ramp(q, 0, .6), INK(.3));
      // 行情。想起上次、记下来那两步别处压暗，只亮要紧的那一段
      const dim = step === S_RECALL ? ramp(q, 0, .15) : step === S_KEEP ? ramp(q, .1, .3) : 0;
      ridge(g, cut(0, front), floor, fade, INK, 1 - dim * .62);
      if (step === S_RECALL) ridge(g, cut(LAST_FROM, LAST_TO), floor, fade, ORANGE, dim);
      if (step === S_KEEP) { ridge(g, cut(LAST_FROM, LAST_TO), floor, fade * .7, ORANGE, dim * .6); ridge(g, cut(U_NOW, U_END), floor, fade, ORANGE, dim); }

      // 小鸟：站在线头上，各步各有各的动作
      const b = { x: px, y: py - 5, s: size, squash: Math.sin(t * 2.4) * .012 };
      if (step === S_WAKE) {
        b.sleep = 1 - ramp(q, .3, .4);
        const hop = Math.sin(clamp01((q - .36) / .24) * Math.PI);
        b.y -= hop * 26; b.squash += b.sleep * .07 - hop * .06;
        ring(g, px, py, W * .3, clamp01((q - .4) / .6), ORANGE);
      } else if (step === S_LOOK) {
        // 一道亮光把走过的行情从头扫到尾
        const u = mix(0, U_NOW, ramp(q, .05, .85)), a = Math.max(0, u - .05), on2 = 1 - ramp(q, .85, 1);
        if (on2 && u > a) ridge(g, cut(a, u), floor, fade * 1.5, ORANGE, on2);
        // 先扭头往回看，跟着光转回来
        b.look = mix(SIDE, mix(-1.1, SIDE, ramp(q, .3, .9)), ramp(q, 0, .12));
      } else if (step === S_VIEW) {
        // 往右下张开的一把扇子：它觉得会往哪走
        const f = ramp(q, .05, .8), x1 = mix(px, W + 30, f);
        for (let i = 6; i >= 0; i--) { const w = (low - top) * (.02 + .3 * f) * (i / 6), m = mix(py, yOf(.9), f); poly(g, [[px, py], [x1, m - w], [x1, m + w]], ORANGE(1 - i * .13)); }
        b.rot = .2 * ramp(q, 0, .3);
      } else if (step === S_RECALL) {
        b.look = shakeHead(clamp01((q - .2) / .7));
      } else if (step === S_ORDER) {
        // 圆点拼出 25×，左右晃两下过不去，掉下去；8× 从上面落下来，站住
        const wide = W >= 700, nx = W * (wide ? .69 : .5), ny = H * (wide ? .27 : .32), big = wide ? Math.min(H * .42, W * .28) : W * .42;
        const no = ramp(q, .22, .28) * (1 - ramp(q, .44, .5)), drop = clamp01((q - .46) / .2) ** 2, land = clamp01((q - .58) / .16);
        if (drop < 1) dotText(g, '25×', nx + Math.sin(q * 90) * no * big * .07, ny + drop * H * .3, big * mix(.7, 1, ramp(q, 0, .2)) * breathe(t), RED(ramp(q, 0, .12) * (1 - drop)));
        // 落地弹一小下
        const bounce = land < .7 ? 1 - (land / .7) ** 2 : Math.sin((land - .7) / .3 * Math.PI) * .12;
        if (land) dotText(g, '8×', nx, ny - bounce * H * .22, big * 1.2 * breathe(t), ORANGE(ramp(land, 0, .4)));
        b.look = shakeHead(clamp01((q - .18) / .4)); b.rot = -.12 * ramp(q, .02, .12);
        b.y -= Math.sin(clamp01((q - .7) / .14) * Math.PI) * 20;
      } else if (step === S_OPEN) {
        // 顺着行情滑到止盈，围观的一只只飞来停在线上
        const slope = Math.atan2(Y(Math.min(1, front + .015)) - Y(front - .015), .03 * W), away = go < 1;
        Object.assign(b, { x: front * W, y: Y(front) - (away ? size * .42 : 5) }, away && q > .18 && { pose: 'fly', flap: t * 22, glide: ramp(go, .1, .3) * (1 - ramp(go, .85, .97)), rot: slope * .55 });
        ring(g, U_END * W, Y(U_END), W * .2, clamp01((q - .84) / .16), GREEN);
      } else {
        // 插上旗，扭头看它一眼
        b.x = U_END * W; b.y = Y(U_END) - 5 - Math.sin(ramp(q, .25, .5) * Math.PI) * 12;
        b.look = mix(SIDE, -1.1, ramp(q, .5, .75));
      }

      // 围观的：公开那步飞来，记下来那步还在
      const guests = step === S_OPEN ? q : step === S_KEEP ? 1 : 0;
      if (guests) for (const [i, [u, m, face]] of GUESTS.entries()) {
        const f = ramp(guests, .06 + i * .1, .32 + i * .1), s = size * .78 * m, gx = u * W, gy = Y(u) - 5;
        if (f) on(c => bird(c, f < 1 ? { x: gx - face * (1 - f) * W * .16, y: gy - s * .5 - (1 - f) * H * .42, s, face, guest: true, pose: 'fly', flap: t * 24 + i, glide: ramp(f, .1, .3) * (1 - ramp(f, .7, .9)) }
          : { x: gx, y: gy, s, face: b.x > gx ? 1 : -1, guest: true, squash: Math.sin(t * 2.4 + i) * .012 }));
      }
      on(c => flag(c, U_LAST * W, Y(U_LAST) - 4, size * .7, t));
      if (step === S_KEEP) { const u = U_END - size * .86 / W; on(c => flag(c, u * W, Y(u) - 4, size * .7, t + 2, ramp(q, .4, .75))); }
      on(c => bird(c, b));
    }
  });
  storyShow = show;

  /* ---- 换步：滚一下走一步 ---- */
  let steppedAt = 0, playEnd = 0;
  const play = i => {
    const back = i < step, ms = REDUCED ? 1 : back ? BACK_MS : STORY[i].ms;
    // 往前从这一步的开头演起；往回从现在的样子倒着退到那一步演完的样子
    run = { step: i, from: back ? step + q : i, to: i + (back ? .999 : 1), at: performance.now(), ms };
    steppedAt = run.at; playEnd = run.at + ms;
    scene.wake();
  };
  // 钉住：页面自己不滚了，全站本来就不显示滚动条，不会跳一下
  const lock = on => { locked = on; document.body.style.overflow = on ? 'hidden' : ''; };
  const pinned = () => { const r = host.getBoundingClientRect(); return r.top <= stick + 1 && r.bottom >= stick + scene.H - 1; };
  const move = d => {
    // 还在演的，从它要去的那一步算
    const next = (run ? run.step : step) + d;
    if (next >= 0 && next < N) { play(next); return; }
    lock(false);
    // 走完了：外层收成一屏高，以后路过不再停；从头往上走：回到刚钉住的地方
    if (d > 0) { done = true; host.classList.add('done'); }
    scrollTo({ top: scrollY + host.getBoundingClientRect().top - stick, behavior: 'instant' });
  };

  // jumping 点了链接、按了 Tab 或 End，正往别处跳：路过不拦，等人再动手滚才算完
  let jumping = false, prevY = scrollY;
  addEventListener('scroll', () => {
    const down = scrollY > prevY;
    prevY = scrollY;
    if (locked) { if (!pinned()) lock(false); return; }
    if (down && !done && !jumping && pinned()) { lock(true); play(S_WAKE); }
  }, { passive: true });

  let wheelAt = 0, wheelAbs = 0, wheelDir = 0;
  addEventListener('wheel', e => {
    jumping = false;
    const now = performance.now(), d = Math.sign(e.deltaY);
    if (!d || e.ctrlKey) return;
    const abs = Math.abs(e.deltaY) * (e.deltaMode ? 33 : 1);
    // 新的一下：停过一会儿、掉头了、或者余劲里又猛地一推
    const fresh = now - wheelAt > NEW_GESTURE_MS || d !== wheelDir || (abs > 30 && abs > wheelAbs * 1.6);
    wheelAt = now; wheelAbs = abs; wheelDir = d;
    if (!locked) return;
    if (fresh ? now - steppedAt > 300 : abs >= 40 && now > playEnd + KEEP_ROLLING_MS) move(d);
  }, { passive: true });

  let touchY = 0;
  stage.addEventListener('touchstart', e => { touchY = e.touches[0].clientY; }, { passive: true });
  stage.addEventListener('touchmove', e => { if (locked && e.cancelable) e.preventDefault(); }, { passive: false });
  stage.addEventListener('touchend', e => {
    const dy = touchY - e.changedTouches[0].clientY;
    if (locked && Math.abs(dy) > 36) move(Math.sign(dy));
  });
  addEventListener('touchmove', () => { jumping = false; }, { passive: true });

  addEventListener('keydown', e => {
    jumping = e.key === 'Tab' || e.key === 'End';
    if (!locked || e.target.closest('a, button, input, textarea')) return;
    const d = ['ArrowDown', 'PageDown', ' '].includes(e.key) ? 1 : ['ArrowUp', 'PageUp'].includes(e.key) ? -1 : 0;
    if (d) { e.preventDefault(); move(d); } else if (e.key === 'Home' || e.key === 'End') lock(false);
  });
  document.addEventListener('click', e => { if (e.target.closest('a')) jumping = true; });
  // 点刻度：直接演那一步
  ticks.addEventListener('click', e => { const b = e.target.closest('[data-step]'); if (b) play(+b.dataset.step); });
}
