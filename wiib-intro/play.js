'use strict';
/* ============================================================
   两块能玩的：记忆（镜头跟着小鸟走，掉过的坑插块牌子，下一圈飞过去）、对话（研究员猫头鹰蹲在圆点屏上，拿教鞭敲着讲；问题每次随机出）
   圆点画布和小鸟在 flow.js
   ============================================================ */

/* ---------- 记忆 ---------- */
/* 坑的名字都是真会犯的毛病：头两个一开始就有，后面的轮着给新挖的坑 */
const PIT_NAMES = [
  { zh: '急跌追空', en: 'Chased the drop' }, { zh: '多等了一根', en: 'Waited one more candle' },
  { zh: '止损贴太近', en: 'Stop too tight' }, { zh: '亏了马上反手', en: 'Flipped right after a loss' },
  { zh: '没等收盘', en: 'Didn’t wait for the close' }, { zh: '震荡里追突破', en: 'Chased a breakout in a range' }
];
/* 最多几个坑（多了从最早挖的填掉）、坑多深 */
const PIT_MAX = 4, PIT_D = 104;
/* 路是一圈，走完从头再来。u 坑在这一圈的几分之几；deep 挖到多深了；known 掉过了；up 牌子插上来多少 */
const pit = (u, name, deep = +STILL) => ({ u, name, deep, known: STILL, up: +STILL });
const ROAD = { pits: [pit(.2, 0, 1), pit(.6, 1, 1)], next: 2 };

/* 坑里插的牌子，写着在这儿犯过什么错。(x, y) 是杆脚，h 多高，fs 字号 */
function sign(c, text, { x, y, h, t, up, fs }) {
  const top = y - h * up;
  c.strokeStyle = PAL.ink; c.lineWidth = 3;
  c.beginPath(); c.moveTo(x, y); c.lineTo(x, top + 6 * up); c.stroke();
  c.font = `500 ${fs}px ${getComputedStyle(document.body).fontFamily}`;
  const w = c.measureText(text).width + fs * 1.7, bh = fs * 2.1;
  c.translate(x, top); c.rotate(Math.sin(t * 1.8) * .025); c.scale(ramp(up, .5, 1), 1);
  c.fillStyle = PAL.orange; c.beginPath(); c.roundRect(-w / 2, 0, w, bh, 8); c.fill();
  c.fillStyle = '#fff'; c.textAlign = 'center'; c.textBaseline = 'middle'; c.fillText(text, 0, bh / 2 + 1);
}

function startRoad() {
  const box = document.getElementById('road');
  // 一圈多长、路面多高、鸟多高、坑多宽、一蹦多远；镜头左边在路上的哪儿、远山挪了多少
  let L = 1, base = 0, size = 0, pw = 0, hop = 0, cam = null, drift = 0;
  // 它在哪、在干嘛（hop 蹦着走 / trip 一脚踩空 / down 摔在坑底 / over 飞过去 / back 回头看一眼）、这件事做了几秒、对着哪个坑、从哪儿开始的
  const b = { x: 0, act: 'hop', t: 0, pit: null, from: 0 };
  const act = (a, p = b.pit) => Object.assign(b, { act: a, t: 0, pit: p, from: b.x });
  // 从 a 走到 to 差多远，挑近的那边绕
  const gap = (a, to) => { const d = (to - a) % L; return d > L / 2 ? d - L : d < -L / 2 ? d + L : d; };
  const road = x => { const a = x / L * Math.PI * 2; return base + Math.sin(a * 3) * 24 + Math.sin(a * 7 + 1) * 9; };
  // 这儿的地面：在坑里就低下去
  const floor = x => ROAD.pits.reduce((y, p) => y + PIT_D * ramp(p.deep, 0, 1) * ramp(pw / 2 - Math.abs(gap(p.u * L, x)), 0, pw * .32), road(x));

  // 落地了，看看前头：没见过的坑一脚踩空，见过的飞过去
  const next = () => {
    if (b.x > L) { b.x -= L; cam -= L; }
    const p = ROAD.pits.find(v => { const d = gap(b.x, v.u * L); return d > 0 && d - pw / 2 < hop + (v.known ? size * .9 : 0); });
    act(!p ? 'hop' : p.known ? 'over' : 'trip', p ?? null);
  };

  // 挖坑：点在哪挖哪，挤着它的老坑填掉；正好在小鸟脚下，或者挨着它正在对付的那个坑，就往前挪
  const dig = at => {
    let x = at;
    if (Math.abs(gap(b.x, x)) < pw * .9) x = b.x + pw * .9;
    if (b.pit && Math.abs(gap(b.pit.u * L, x)) < pw * 1.6) x = b.pit.u * L + pw * 1.6;
    ROAD.pits = ROAD.pits.filter(p => p === b.pit || Math.abs(gap(p.u * L, x)) > pw * 1.6);
    if (ROAD.pits.length >= PIT_MAX) ROAD.pits.splice(ROAD.pits.findIndex(p => p !== b.pit), 1);
    ROAD.pits.push(pit(x / L, ROAD.next));
    ROAD.next = ROAD.next + 1 < PIT_NAMES.length ? ROAD.next + 1 : 2;
    scene.wake();
  };

  // 它这一刻的样子
  const pose = t => {
    const me = { x: b.x, y: floor(b.x) - 4, s: size, squash: Math.sin(t * 2.4) * .012 };
    const px = b.pit && b.from + gap(b.from, b.pit.u * L);
    if (b.act === 'hop') {
      const f = Math.min(1, b.t / .26);
      b.x = b.from + hop * f;
      Object.assign(me, { x: b.x, y: floor(b.x) - 4 - Math.sin(f * Math.PI) * size * .22, squash: f < 1 ? -.03 : .07 });
      if (b.t > .36) next();
    } else if (b.act === 'trip') {
      // 踩空了，悬在半空扭头看你一眼，再直直掉下去
      const f = Math.min(1, b.t / .36), hang = b.t - .36, fall = clamp01((hang - .6) / .26) ** 2, level = road(px) - 4;
      b.x = mix(b.from, px, f);
      Object.assign(me, { x: b.x, y: f < 1 ? mix(road(b.from) - 4, level, f) - Math.sin(f * Math.PI) * size * .35 : mix(level, floor(px) - 4, fall), look: mix(SIDE, 0, ramp(hang, .06, .22)), squash: -.1 * fall });
      if (fall === 1) act('down');
    } else if (b.act === 'down') {
      Object.assign(me, { squash: .34 * (1 - ramp(b.t, .12, .4)), sleep: b.t < .6 ? 1 : 0, look: shakeHead(clamp01((b.t - .65) / .85)) });
      if (b.t > 1.6) act('over');
    } else if (b.act === 'over') {
      const to = px + pw / 2 + size * .55, f = Math.min(1, b.t / .95), y0 = floor(b.from), y1 = road(to), lift = size * 1.6;
      b.x = mix(b.from, to, f);
      Object.assign(me, { x: b.x, y: mix(y0, y1, f) - 4 * f * (1 - f) * lift - size * .45, pose: 'fly', flap: b.t * 26, glide: ramp(f, .5, .68), rot: Math.atan2(y1 - y0 - 4 * (1 - 2 * f) * lift, to - b.from) * .5 });
      if (f === 1) { if (b.pit.known) act('hop', null); else { b.pit.known = true; act('back', null); } }
    } else {
      me.look = mix(SIDE, -1.1, ramp(b.t, .05, .25) * (1 - ramp(b.t, .95, 1.15)));
      if (b.t > 1.2) next();
    }
    return me;
  };

  const scene = dotScene(box, box.querySelector('canvas'), {
    cells: [11, 8],
    measure: (W, H) => {
      L = Math.max(1650, W * 1.15); size = Math.min(84, W * .2); base = H * .56; pw = Math.min(150, W * .3); hop = size * .76;
      if (STILL) b.x = b.from = L * .4;
      cam = null;
    },
    draw: (g, t, dt, W, H, on) => {
      if (!STILL) b.t += dt;
      for (const p of ROAD.pits) { p.deep = Math.min(1, p.deep + dt * 3); if (p.known) p.up = Math.min(1, p.up + dt * 3); }
      const me = pose(t), aim = b.x - W * (STILL ? .5 : .36);
      if (cam === null) cam = aim;
      const pan = (aim - cam) * (1 - Math.exp(-dt * 3.5));
      cam += pan; drift += pan * .35;

      const line = (a, z, y) => { const pts = []; for (let x = a; x <= z; x += 6) pts.push([x, y(x)]); return pts; };
      ridge(g, line(-20, W + 20, x => base - H * .1 - Math.sin((x + drift) / 170) * 30 - Math.sin((x + drift) / 71 + 2) * 14), H, H * .12, INK, .3);
      ridge(g, line(-20, W + 20, x => floor(cam + x)), H, H * .16);
      for (const p of ROAD.pits) {
        const x = W / 2 + gap(cam + W / 2, p.u * L);
        if (!p.up || x < -pw * 1.5 || x > W + pw * 1.5) continue;
        const edge = line(x - pw * .6, x + pw * .6, v => floor(cam + v));
        ridge(g, edge, H, H * .16, ORANGE, p.up);
        stroke(g, edge, 12, ORANGE(p.up));
        on(c => sign(c, T(PIT_NAMES[p.name]), { x, y: floor(p.u * L) - 3, h: PIT_D + size * .8, t: t + p.u * 9, up: p.up, fs: W < 700 ? 13 : 15 }));
      }
      if (b.act === 'down') ring(g, b.x - cam, floor(b.x), 240, clamp01(b.t / .6), RED);
      on(c => bird(c, { ...me, x: me.x - cam }));
    }
  });

  box.addEventListener('click', e => dig(cam + e.clientX - box.getBoundingClientRect().left));
  document.getElementById('dig').addEventListener('click', () => dig(cam + scene.W * .74));
}

/* ---------- 对话 ---------- */
/* 答话的是研究员（猫头鹰），不是 trader（小鸟），所以说到 trader 都用「它」。
   三类问题每类随机出一个：问它的 trader / 问行情 / 叫它做点事。每次进页面、点「换几个问题」都跟上一回不重样
   pic 是左边圆点演的那一幕：
     line 一段行情，pts 写法同 PRICE；level [高度, 颜色, 从哪开始]；at 小鸟站在哪；ring 哪儿起涟漪；sleep 小鸟睡着，wake 醒过来
     text 一行大字 / count 从 0 数上去 / bars 柱子 / whale 鲸鱼 / duel 牛熊对顶，won 分出胜负；没写 pic 的是一个问号 */
const RANGE = [[0, .55], [.12, .4], [.24, .64], [.36, .46], [.5, .62], [.62, .42], [.76, .6], [.88, .5], [1, .56]];
const TALK = [
  [
    { q: { zh: '它为什么空 ETH？', en: 'Why is it short ETH?' },
      pic: { k: 'line', pts: [[0, .5], [.12, .16], [.24, .44], [.36, .8], [.44, .92], [.58, .6], [.7, .34], [.8, .52], [1, .74]], level: [.16, RED, .12], ring: [.7, ORANGE], at: .9 },
      a: { zh: '它看反抽没过前高，资金费还是负的。站回 3,208，它就认错。', en: 'The bounce failed under the prior high, and funding is still negative. Above 3,208 it’s wrong.' } },
    { q: { zh: '它这单最差会怎样？', en: 'What’s its worst case?' }, pic: { k: 'count', to: 46 },
      a: { zh: '最差也赚 46U 左右，它已经把止损挪到开仓价下面了。', en: 'Still up about 46U. It has already moved the stop below its entry.' } },
    { q: { zh: '它刚才为什么止损？', en: 'Why did it stop out?' },
      pic: { k: 'line', pts: [[0, .1], [.14, .2], [.28, .5], [.38, .42], [.5, .46], [.64, .7], [.8, .94], [1, .86]], level: [.7, RED, .38], ring: [.64, RED], at: .64 },
      a: { zh: 'ZEC 抄底抄早了，又跌一截。打到止损就走，没有反手。', en: 'It bought the ZEC dip too early. The stop hit, and it didn’t flip.' } },
    { q: { zh: '它怎么一直没动？', en: 'Why isn’t it trading?' }, pic: { k: 'line', pts: RANGE, level: [.18, ORANGE, 0], at: .62, sleep: true },
      a: { zh: 'DOGE 还在中间晃。它在等收上 0.2140，盯盘布好了，先睡。', en: 'DOGE is mid-range. It set a watch for a close above 0.2140, then slept.' } }
  ],
  [
    { q: { zh: '现在谁在付资金费？', en: 'Who’s paying funding?' }, pic: { k: 'text', text: '−0.01%', c: RED },
      a: { zh: '做空的在付，这一期 0.01%。空头那边更挤。', en: 'The shorts are, 0.01% this period. That side is more crowded.' } },
    { q: { zh: '鲸鱼在哪会被强平？', en: 'Where do whales blow up?' }, pic: { k: 'whale' },
      a: { zh: 'BTC 大户的多单，强平价多在 74,200 附近。只是部分地址，不是全市场。', en: 'Big BTC longs cluster near 74,200. That’s a sample, not the whole market.' } },
    { q: { zh: '今晚有什么数据？', en: 'Any data tonight?' }, pic: { k: 'text', text: '20:30', c: INK },
      a: { zh: '20:30 公布美国 CPI，市场预测 2.9%。', en: 'US CPI at 20:30. The forecast is 2.9%.' } },
    { q: { zh: 'ETF 的钱在流入吗？', en: 'Is ETF money coming in?' }, pic: { k: 'bars', v: [.3, .58, 1] },
      a: { zh: '在。BTC 的 ETF 连着三天净流入，昨天 3.1 亿美元。', en: 'Yes. BTC ETFs took in money three days running, $310M yesterday.' } }
  ],
  [
    { q: { zh: '让多空为 ETH 吵一架', en: 'Bull vs bear on ETH' }, duel: true, yes: { zh: '吵', en: 'Fight' },
      ask: { zh: '要花 3 次模型调用，吵吗？', en: 'That’s 3 model calls. Shall they?' },
      a: { zh: '熊赢。前高没过，这只是反弹。', en: 'Bear wins. The prior high held, so it’s only a bounce.' },
      bull: { zh: '牛赢。空头太挤，一站上前高就会被逼着平仓。', en: 'Bull wins. Shorts are crowded, and a break of the prior high would squeeze them.' } },
    { q: { zh: '叫它起来看一眼', en: 'Wake it up' }, yes: { zh: '叫醒', en: 'Wake it' },
      ask: { zh: '表单开好了，叫醒它吗？', en: 'The form is ready. Wake it?' },
      askPic: { k: 'line', pts: RANGE, at: .62, sleep: true }, pic: { k: 'line', pts: RANGE, at: .62, wake: true },
      a: { zh: '醒了，正在看盘。', en: 'It’s up, and looking at the chart.' } },
    { q: { zh: '我是哪种交易者？', en: 'What kind of trader am I?' }, pic: { k: 'text', text: '2h', c: INK },
      a: { zh: '赚的单你平均只拿 2 小时，亏的倒拿得久。', en: 'You hold winners for just 2 hours, and losers far longer.' } }
  ]
];
const TALK_UI = { hi: { zh: '问吧。', en: 'Go ahead, ask.' }, no: { zh: '算了', en: 'Never mind' }, skipped: { zh: '行，省了。', en: 'Fine. Saved.' } };
/* 每类现在出的是第几个 / 点了第几个问题（-1 还没问）/ 场次：换了问题、切了语言，上一场剩下的就作废 / 左边演哪一幕、几点开始的 / 在想、在说 */
const TK = { set: [], i: -1, run: 0, pic: null, at: 0, thinking: false, talking: false };
const setPic = p => { TK.pic = p; TK.at = performance.now(); SCENES.forEach(s => s.wake()); };
/* 换一批：每类都跳到别的一个，跟上一回（上次打开页面也算）不一样 */
function dealTalk() {
  const last = (store.get('wiib-intro-talk') || '').split(',');
  TK.set = TALK.map((pool, k) => SHOT ? 0 : last[k] ? (+last[k] + 1 + Math.floor(Math.random() * (pool.length - 1))) % pool.length : Math.floor(Math.random() * pool.length));
  store.set('wiib-intro-talk', TK.set.join());
  Object.assign(TK, { i: -1, run: TK.run + 1, thinking: false, talking: false });
  setPic(null);
}
dealTalk();
const talkNow = () => TALK.map((pool, k) => pool[TK.set[k]]);

function renderTalk() {
  document.getElementById('talk-q').innerHTML = talkNow().map((c, i) => `<button type="button" class="btn lg" data-q="${i}" aria-pressed="${i === TK.i}">${esc(T(c.q))}</button>`).join('');
  if (TK.i < 0) document.getElementById('talk-a').innerHTML = `<p>${esc(T(TALK_UI.hi))}</p>`;
  else playTalk(TK.i);
}
async function playTalk(i) {
  const run = ++TK.run, c = talkNow()[i], box = document.getElementById('talk-a'), say = document.getElementById('talk-say');
  const wait = ms => new Promise(r => setTimeout(r, STILL ? 0 : ms));
  const stale = () => run !== TK.run;
  TK.i = i; TK.talking = TK.thinking = false;
  document.querySelectorAll('#talk-q button').forEach((b, j) => b.setAttribute('aria-pressed', j === i));
  const speak = async text => {
    box.innerHTML = '<p></p>';
    say.textContent = text;
    TK.talking = true;
    for (let n = 1; n < text.length && !STILL; n += LANG === 'zh' ? 1 : 2) {
      box.firstChild.textContent = text.slice(0, n);
      await wait(34);
      if (stale()) return;
    }
    box.firstChild.textContent = text;
    TK.talking = false;
  };
  if (c.ask) {
    setPic(c.askPic);
    await speak(T(c.ask));
    if (stale()) return;
    box.insertAdjacentHTML('beforeend', `<div class="talk-ask"><button type="button" class="btn lg ink" data-go="1">${esc(T(c.yes))}</button><button type="button" class="btn lg" data-go="0">${esc(T(TALK_UI.no))}</button></div>`);
    const go = await new Promise(r => { box.querySelector('.talk-ask').onclick = e => { const b = e.target.closest('[data-go]'); if (b) r(b.dataset.go === '1'); }; });
    if (stale()) return;
    if (!go) { speak(T(TALK_UI.skipped)); return; }
  }
  box.innerHTML = '<p class="dots"><i></i><i></i><i></i></p>';
  TK.thinking = true;
  // 牛熊谁赢，每回现掷
  const bull = !!c.duel && Math.random() < .5;
  if (c.duel) setPic({ k: 'duel', bull });
  await wait(c.duel ? 4200 : 900);
  if (stale()) return;
  TK.thinking = false;
  setPic(c.duel ? { k: 'won', bull } : c.pic);
  speak(T(bull ? c.bull : c.a));
}

/* ============================================================
   研究员：一只小猫头鹰，正脸，画法跟小鸟一套。(x, y) 是脚底，s 多高（像素）
   look -1~1 脸往左右转多少，tilt 歪头，blink 0~1 闭眼，talk 0~1 张嘴，flap 扇翅膀（弧度），不扇是 null
   ============================================================ */
function owl(c, { x, y, s, look = 0, tilt = 0, blink = 0, talk = 0, flap = null, squash = 0 }) {
  const u = s / 100, line = (w, color, d) => { c.lineWidth = w; c.strokeStyle = color; c.beginPath(); d(); c.stroke(); };
  c.translate(x, y); c.scale(u * (1 + squash * .6), u * (1 - squash)); c.rotate(tilt * .5); c.translate(-50, -98);
  for (const d of [-1, 1]) line(2.8, PAL.orange, () => { for (const k of [-5, 0, 5]) { c.moveTo(50 + d * 11, 88); c.lineTo(50 + d * 11 + k, 97); } });
  // 展开的翅膀，左右各一片
  if (flap !== null) for (const d of [-1, 1]) {
    const a = Math.sin(flap) * .8, tx = 50 + d * (26 + 42 * Math.cos(a)), ty = 50 - 42 * Math.sin(a);
    c.fillStyle = PAL.ink; c.beginPath(); c.moveTo(50 + d * 22, 42);
    c.quadraticCurveTo(50 + d * 48, 36 - 22 * Math.sin(a), tx, ty); c.quadraticCurveTo(50 + d * 50, 68 - 14 * Math.sin(a), 50 + d * 22, 74); c.fill();
  }
  // 身子：左耳尖 → 右耳尖 → 右身 → 左身
  c.fillStyle = PAL.ink; c.beginPath(); c.moveTo(24, 5);
  c.quadraticCurveTo(35, 14, 50, 14); c.quadraticCurveTo(65, 14, 76, 5);
  c.bezierCurveTo(81, 18, 81, 30, 81, 46); c.bezierCurveTo(82, 72, 70, 92, 50, 92); c.bezierCurveTo(30, 92, 18, 72, 19, 46); c.bezierCurveTo(19, 30, 19, 18, 24, 5); c.fill();
  // 两道收着的翅膀缝，胸口几撇羽毛
  if (flap === null) for (const d of [-1, 1]) line(2.4, PAL.bg, () => { c.moveTo(50 + d * 25, 54); c.bezierCurveTo(50 + d * 27, 68, 50 + d * 21, 80, 50 + d * 13, 87); });
  line(2, PAL.bg, () => { for (const [fx, fy] of [[42, 63], [50, 63], [58, 63], [46, 71], [54, 71], [50, 79]]) { c.moveTo(fx - 2.6, fy); c.quadraticCurveTo(fx, fy + 3.6, fx + 2.6, fy); } });
  // 脸：转头时眼睛和嘴一起挪，眼珠挪得更多
  const cx = 50 + look * 5;
  c.translate(cx, 36); c.rotate(tilt); c.translate(-cx, -36);
  for (const d of [-1, 1]) {
    // 转到边上的那只眼睛窄一点
    const wide = 1 - .22 * Math.max(0, d * look), ex = cx + d * 13 * wide, open = 1 - blink;
    c.fillStyle = PAL.bg; c.beginPath(); c.ellipse(ex, 35, 11.2 * wide, Math.max(1.2, 11.2 * open), 0, 0, 7); c.fill();
    if (open < .4) continue;
    c.fillStyle = PAL.ink; c.beginPath(); c.ellipse(ex + look * 3.4, 35, 6.6 * wide, 6.6 * open, 0, 0, 7); c.fill();
    c.fillStyle = PAL.bg; c.beginPath(); c.arc(ex + look * 3.4 + 2, 32.6, 1.9 * open, 0, 7); c.fill();
  }
  c.fillStyle = PAL.orange; c.beginPath(); c.moveTo(cx - 4.4, 44); c.lineTo(cx, 40); c.lineTo(cx + 4.4, 44); c.lineTo(cx + look, 51 + talk * 4); c.fill();
}

/* 伸缩教鞭：(x, y) 是手攥着的地方，a 指向哪边，len 抽出来多长，s 猫头鹰多高。三节银灰的杆越往前越细，橙色手柄，杆头一颗小珠子 */
function baton(c, x, y, a, len, s) {
  const bar = (x0, x1, w, color) => { c.strokeStyle = color; c.lineWidth = w; c.beginPath(); c.moveTo(x0, 0); c.lineTo(x1, 0); c.stroke(); };
  const u = s / 96, steel = c.createLinearGradient(0, -1.8 * u, 0, 1.8 * u);
  steel.addColorStop(0, '#d2d2d8'); steel.addColorStop(1, '#808088');
  c.save(); c.translate(x, y); c.rotate(a);
  c.lineCap = 'butt';
  [3.6, 2.6, 1.7].forEach((w, i) => {
    bar(len * i / 3, len * (i + 1) / 3, w * u, steel);
    // 两节接头的地方有一圈箍
    if (i < 2) bar(len * (i + 1) / 3 - 3 * u, len * (i + 1) / 3, (w + 1.3) * u, '#8e8e96');
  });
  c.lineCap = 'round';
  bar(-11 * u, 17 * u, 6 * u, PAL.orange);
  c.fillStyle = PAL.orange; c.beginPath(); c.arc(len, 0, 3.6 * u, 0, 7); c.fill();
  c.fillStyle = 'rgb(255 255 255 / .75)'; c.beginPath(); c.arc(len - .9 * u, -1.1 * u, 1.1 * u, 0, 7); c.fill();
  c.restore();
}

/* 圆点拼的鲸鱼，头朝左，(x, y) 正中，s 半个身子多长 */
function whale(g, x, y, s, t) {
  g.save(); g.translate(x, y); g.scale(s, s);
  g.fillStyle = INK(); g.beginPath(); g.moveTo(-1, .08);
  g.bezierCurveTo(-1, -.44, -.3, -.6, .28, -.24); g.bezierCurveTo(.52, -.08, .68, -.1, .76, -.3);
  g.bezierCurveTo(.6, -.38, .5, -.52, .48, -.68); g.bezierCurveTo(.66, -.66, .8, -.58, .87, -.46); g.bezierCurveTo(.95, -.6, 1.08, -.68, 1.26, -.68);
  g.bezierCurveTo(1.22, -.48, 1.1, -.34, .95, -.28); g.bezierCurveTo(.94, .2, .6, .5, .06, .5); g.bezierCurveTo(-.56, .52, -1, .44, -1, .08); g.fill();
  // 浅色的肚子、嘴、眼睛
  g.save(); g.clip(); blob(g, -.3, .6, 1, .32, INK(.62)); g.restore();
  stroke(g, [[-1, .2], [-.74, .23], [-.54, .13]], .05, NONE);
  blob(g, -.42, -.02, .055, .055, NONE);
  // 喷水，一股一股的
  const up = .5 + .5 * Math.sin(t * 2.2);
  for (const d of [-1, 1]) stroke(g, [[-.4, -.52], [-.4 + d * .06, -.72 - up * .1], [-.4 + d * .2, -.78 - up * .1], [-.4 + d * .26, -.64 - up * .06]], .075, ORANGE(.45 + up * .55));
  g.restore();
}

/* 牛头和熊头，正脸，拧着眉；(x, y) 是脸正中，s 多大，rot 往哪边歪 */
function beast(g, x, y, s, rot, c, bull) {
  g.save(); g.translate(x, y); g.scale(s, s); g.rotate(rot);
  for (const d of [-1, 1]) {
    if (bull) { stroke(g, [[d * .2, -.26], [d * .44, -.34], [d * .5, -.62]], .12, c); blob(g, d * .4, -.1, .15, .07, c, d * .35); }
    else { blob(g, d * .29, -.33, .16, .16, c); blob(g, d * .29, -.33, .07, .07, NONE); }
  }
  if (bull) blob(g, 0, -.04, .31, .36, c); else blob(g, 0, 0, .42, .39, c);
  // 口鼻：牛是一大块带两个鼻孔，熊是空出一圈加个鼻头
  blob(g, 0, bull ? .24 : .16, bull ? .29 : .2, bull ? .21 : .16, NONE);
  if (bull) { blob(g, 0, .25, .255, .175, c); for (const d of [-1, 1]) blob(g, d * .1, .23, .04, .055, NONE); }
  else blob(g, 0, .09, .09, .06, c);
  for (const d of [-1, 1]) { blob(g, d * .15, -.08, .055, .06, NONE); stroke(g, [[d * .26, -.25], [d * .07, -.18]], .055, NONE); }
  g.restore();
}

/* 圆点屏上演的那一幕；返回教鞭该指哪儿，还没什么可指的是 null */
function drawPic(g, t, W, H, on, robin) {
  const w = W * .84, h = H * .6, y0 = H * .21, cx = W / 2, cy = y0 + h / 2, since = STILL ? 9 : (performance.now() - TK.at) / 1000;
  const p = TK.pic ?? { k: 'text', text: '?', c: INK };
  // 一行大字，撑满这块屏
  const print = (text, c) => {
    g.font = '600 100px "Geist Variable", sans-serif';
    const s = Math.min(h * 1.1, w * 98 / g.measureText(text).width);
    dotText(g, text, cx, cy, s * breathe(t), c());
    return [cx + g.measureText(text).width * .3, cy - s * .44];
  };
  if (p.k === 'text') { const aim = print(p.text, p.c); return TK.pic && aim; }
  if (p.k === 'count') return print(`+${Math.round(p.to * ramp(since, 0, .9))}`, GREEN);
  if (p.k === 'whale') {
    const s = Math.min(w * .37, h * .74), y = cy + h * .1 + Math.sin(t * 1.3) * 5;
    whale(g, cx - w * .04, y, s * mix(.6, 1, ramp(since, 0, .5)) * breathe(t), t);
    return since > .5 ? [cx, y - s * .32] : null;
  }
  if (p.k === 'bars') {
    p.v.forEach((v, i) => {
      const x = cx + (i - 1) * w * .3, top = y0 + h - h * v * ramp(since, i * .22, i * .22 + .6) * breathe(t + i * 2);
      poly(g, [[x - w * .1, y0 + h], [x - w * .1, top], [x + w * .1, top], [x + w * .1, y0 + h]], GREEN());
    });
    return since > 1 ? [cx + w * .3, y0] : null;
  }
  if (p.k === 'line') {
    const at = u => [u * W, y0 + lineAt(p.pts, u) * h], f = p.wake ? 1 : ramp(since, 0, 1.4), pts = [];
    for (let u = 0; u < f; u += .008) pts.push(at(u));
    if (f === 1) pts.push([W + 10, at(1)[1]]);
    if (pts.length > 1) ridge(g, pts, H + 20, h * .3);
    let aim = null;
    if (p.ring) {
      const [x, y] = at(p.ring[0]);
      ring(g, x, y, h * .36, since > 1.2 ? ((since - 1.2) / 1.6) % 1 : 0, p.ring[1]);
      if (f === 1) aim = [x, y - robin * .3];
    }
    if (p.level) {
      const [v, c, from] = p.level, y = y0 + v * h, k = ramp(since, .5, 1.3);
      if (k) stroke(g, [[from * W, y], [mix(from * W, W + 20, k), y]], 10, c());
      if (k === 1 && !p.ring) aim = [W * .5, y];
    }
    // trader 那只小鸟：飞进来落在行情上；睡着的就一直睡，叫醒的蹦一下
    const [bx, by] = at(p.at), land = p.wake ? 1 : clamp01((since - .3 - p.at) / .4);
    if (p.wake) { ring(g, bx, by, h * .6, clamp01(since / .9), ORANGE); aim = since > .5 ? [bx, by - robin * 1.05] : null; }
    if (land) on(c => bird(c, land < 1 ? { x: bx - (1 - land) * 70, y: by - robin * .45 - (1 - land) * 80, s: robin, pose: 'fly', flap: t * 26, glide: 1 - ramp(land, .6, .9) }
      : { x: bx, y: by - 3 - (p.wake ? Math.sin(clamp01(since / .4) * Math.PI) * 20 : 0), s: robin, sleep: p.sleep ? 1 : 0,
        look: p.wake ? mix(0, SIDE, ramp(since, 1, 1.4)) : SIDE, squash: p.sleep ? .07 + Math.sin(t * 1.6) * .025 : Math.sin(t * 2.4) * .012 }));
    return aim;
  }
  // 牛熊对顶：先势均力敌地晃，后来赢的一点点推过去，输的被顶翻
  const won = p.k === 'won', side = p.bull ? 1 : -1, s = Math.min(h * .66, w * .4), y = cy + h * .06, enter = won ? 1 : ramp(since, 0, .6), out = won ? ramp(since, 0, .5) : 0;
  const push = Math.sin(t * 7) * s * .05 * (1 - out) + side * (won ? 1 : ramp(since, 2.2, 3.9)) * s * .06, jit = Math.sin(t * 31) * 3 * (1 - out);
  if (enter === 1 && !out) ring(g, cx + push, y, s * .8, (t * 1.8) % 1, ORANGE);
  for (const d of [-1, 1]) {
    const lost = d === side ? out : 0;
    beast(g, cx + push + d * (s * mix(2, .47, enter) + lost * s * .1), y - d * jit + lost * s * .12, s * breathe(t + d), d * (lost * 1.7 - .2 * enter * (1 - out)), d < 0 ? GREEN() : RED(), d < 0);
  }
  return out === 1 ? [cx + push - side * s * .47, y - s * .5] : null;
}

function startTalk() {
  const board = document.getElementById('board'), qs = document.getElementById('talk-q');
  // 猫头鹰另画一张画布，盖在屏上头：它蹲在屏的上沿，教鞭伸进屏里
  const cv = document.getElementById('owl'), c = cv.getContext('2d');
  // 蹲在上沿哪儿、要去哪儿、从哪儿来、挪了几秒；脸朝哪；教鞭指着哪、抽出来多少；这一轮敲到第几秒
  const b = { x: null, to: 0, from: 0, t: 1, look: 0, aim: null, reach: 0, tap: 0 };
  let dpr = 1, size = 0;
  dotScene(board, board.querySelector('canvas'), {
    cells: [9, 6],
    measure: W => {
      dpr = Math.min(2, devicePixelRatio || 1); size = W < 500 ? 70 : 96;
      cv.width = Math.round(cv.clientWidth * dpr); cv.height = Math.round(cv.clientHeight * dpr);
      b.x = b.to = b.from = W * .74;
    },
    draw: (g, t, dt, W, H, on) => {
      const aim = drawPic(g, t, W, H, on, size * .74), duel = TK.pic?.k === 'duel', near = 1 - Math.exp(-dt * 9);
      // 挪到要讲的地方旁边，右边站不下就站左边；牛熊吵架时蹲正中间当裁判
      const to = aim ? aim[0] + (aim[0] + size * 1.1 < W - 50 ? 1 : -1) * size * .8 : duel ? W / 2 : TK.pic ? b.to : W * .74;
      if (Math.abs(to - b.to) > 36) Object.assign(b, { from: b.x, to, t: 0 });
      b.t += dt;
      const f = STILL ? 1 : Math.min(1, b.t / .55), hop = Math.sin(f * Math.PI) * Math.min(54, Math.abs(b.to - b.from) * .4);
      b.x = mix(b.from, b.to, ramp(f, 0, 1));
      if (aim) b.aim = aim;
      b.reach = STILL ? +!!aim : mix(b.reach, aim && f === 1 ? 1 : 0, near);
      // 讲的时候看看屏、看看你；牛熊吵架左右来回看；闲着偶尔瞟一眼
      const face = duel ? Math.sin(t * 6) : aim ? (Math.sin(t * 1.9) > .1 ? Math.sign(aim[0] - b.x) : 0) : Math.sin(t * .8) > .8 ? -1 : 0;
      b.look = mix(b.look, face, near);

      // 敲黑板：教鞭抽出来以后笃笃两下，话没讲完就隔一会儿再敲。TAP 是一下多久，每一下扬起来慢、敲下去快
      const TAP = .26;
      b.tap = STILL || !aim || f < 1 ? -.45 : b.tap > 2.2 && TK.talking ? 0 : b.tap + dt;
      let lift = 0, jolt = 0;
      for (const n of [0, 1]) {
        const q = b.tap / TAP - n, after = (q - 1) * TAP;
        if (q > 0 && q < 1) lift = q < .6 ? Math.sin(q / .6 * Math.PI / 2) : 1 - ((q - .6) / .4) ** 2;
        if (after < 0) continue;
        // 敲中的地方圆点荡开一圈，屏跟着震一下
        ring(g, ...b.aim, size * .95, clamp01(after / .5), INK);
        jolt = 3 * Math.exp(-after * 16) * Math.cos(after * 55);
      }
      board.style.transform = `translateY(${jolt.toFixed(2)}px)`;

      const pal = PAL, x = board.offsetLeft + b.x, y = board.offsetTop + 3 - hop + jolt;
      PAL = ROOT_PAL;
      c.setTransform(dpr, 0, 0, dpr, 0, 0);
      c.clearRect(0, 0, cv.width, cv.height);
      c.lineCap = c.lineJoin = 'round';
      c.save();
      owl(c, { x, y, s: size, look: b.look, tilt: TK.thinking && !duel ? Math.sin(t * 2.6) * .16 : 0, blink: clamp01(1 - Math.abs(t % 3.7 - 3.5) / .09),
        talk: TK.talking ? Math.abs(Math.sin(t * 12)) : 0, flap: f < 1 ? t * 30 : null, squash: Math.sin(t * 2.1) * .014 - lift * .03 });
      c.restore();
      if (b.reach > .03) {
        // d 往哪边伸翅膀；扬起来时手抬高一点，教鞭往外撩
        const d = Math.sign(b.aim[0] - b.x), hx = x + d * size * .41, hy = y - size * (.31 + lift * .08);
        const tx = board.offsetLeft + b.aim[0] - hx, ty = board.offsetTop + b.aim[1] - hy;
        baton(c, hx, hy, Math.atan2(ty, tx) - d * lift * .3, Math.min(Math.hypot(tx, ty), size * 3.4) * b.reach, size);
        // 攥着它的翅膀，从肩膀伸出来裹住手柄
        const at = (px, py) => [x + d * size * px, y - size * py];
        c.fillStyle = PAL.ink; c.strokeStyle = PAL.bg; c.lineWidth = 2;
        c.beginPath(); c.moveTo(...at(.24, .5));
        c.quadraticCurveTo(...at(.37, .5), hx + d * size * .05, hy - size * .045); c.quadraticCurveTo(hx + d * size * .08, hy + size * .02, hx + d * size * .01, hy + size * .045);
        c.quadraticCurveTo(...at(.33, .2), ...at(.19, .18)); c.stroke(); c.fill();
      }
      PAL = pal;
    }
  });
  qs.addEventListener('click', e => { const q = e.target.closest('[data-q]'); if (q) playTalk(+q.dataset.q); });
  document.getElementById('talk-more').addEventListener('click', () => { dealTalk(); renderTalk(); });
}
