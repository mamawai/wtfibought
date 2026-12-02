'use strict';
/* ============================================================
   agent-flow 面板：三块 harness 的信号路径动画
   宽屏 = 泳道图（绝对坐标）；窄屏 = 单轨 stepper（一条总线，卡片按信号顺序竖排）
   ============================================================ */

/* ---------- 基础（全站共用，board.js、intro.js 也用这几样） ---------- */
const REDUCED = matchMedia('(prefers-reduced-motion: reduce)').matches;
const store = {
  get(k) { try { return localStorage.getItem(k); } catch { return null; } },
  set(k, v) { try { localStorage.setItem(k, v); } catch { } }
};
let LANG = store.get('wiib-intro-lang') || ((navigator.language || '').startsWith('zh') ? 'zh' : 'en');
if (LANG !== 'zh' && LANG !== 'en') LANG = 'zh';
const T = o => typeof o === 'string' ? o : (o[LANG] ?? o.zh);

function el(tag, cls, html) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (html != null) e.innerHTML = html;
  return e;
}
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
/* 手机只放文字，面板、流程图、行情板都不挂 */
const MOBILE = matchMedia('(max-width: 900px)');
/* ?shot 是截长图用的：入场动画全关 */
const SHOT = location.search.includes('shot');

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

const SVGNS = 'http://www.w3.org/2000/svg';
const UI = {
  st: {
    run: { zh: '运行中', en: 'Running' }, sleep: { zh: '休眠', en: 'Sleeping' }, hitl: { zh: '等用户确认', en: 'Awaiting the user' },
    paused: { zh: '已暂停', en: 'Paused' }, bg: { zh: '后台子运行在跑', en: 'Child runs active' }, wake: { zh: '唤醒轮', en: 'Follow-up turn' },
    still: { zh: '静态全图', en: 'Static diagram' }
  },
  play: { zh: '播放', en: 'Play' }, pause: { zh: '暂停', en: 'Pause' }, restart: { zh: '重放', en: 'Replay' }, speed: { zh: '倍速', en: 'Speed' },
  auto: { zh: '轮播', en: 'Auto' },
  reduced: { zh: '系统开了「减少动态效果」，展示静态全图。', en: 'Reduced motion is on — showing the static diagram.' },
  legend: {
    pulse: { zh: '橙点 = 数据在走', en: 'orange = data moving' },
    led: { zh: '绿灯 = 闸门放行', en: 'green = gate passed' },
    back: { zh: '虚线 = 回边', en: 'dashed = feedback edge' },
    bad: { zh: '红点 = 被拒', en: 'red = rejected' },
    dim: { zh: '灰点 = 回执', en: 'grey = result coming back' },
    click: { zh: '点节点看说明', en: 'click a node to read' }
  }
};

/* ---------- 面板配置（label 全部中英双写；事实以 docs/agent-harness 为准） ---------- */
const PANELS = [
  {
    id: 'trader',
    num: 'HARNESS 01',
    title: { zh: 'trader agent', en: 'trader agent' },
    sub: { zh: '唯一会动真账本的 · 几轮可并行', en: 'the only one that touches the real ledger · rounds run in parallel' },
    w: 1168, h: 688,
    lanes: [
      { x: 224, y: 34, t: { zh: '一次唤醒 · 几轮可以并行', en: 'One wake · rounds run in parallel' } },
      { x: 456, y: 376, t: { zh: '复盘 · 有自己的位子，不挡唤醒', en: 'Reviews · own slot, never block a wake' } }
    ],
    nodes: [
      // 左列：六路叫醒
      { id: 'clock', x: 16, y: 16, w: 176, h: 86, tag: 'CLOCK', icon: 'clock',
        title: { zh: 'K 线收盘 · 例行', en: 'Candle close · routine' },
        sub: { zh: '心跳 1h / 4h · 撞上数据公布先等实际值', en: '1h / 4h heartbeat · waits for data prints' },
        detail: { zh: 'trader 的例行唤醒。主人选 1 小时或 4 小时一档，每到这一档的 K 线收盘，就叫醒它看一遍整盘。', en: 'The routine wakeup. The owner picks a 1h or 4h pace, and each time that candle closes the trader wakes up and looks over the whole book.' } },
      { id: 'sentinel', x: 16, y: 114, w: 176, h: 90, tag: 'SENTRY', icon: 'activity',
        title: { zh: '波动警报', en: 'Volatility alert' },
        rows: [
          { id: 'amp', t: { zh: '振幅 > 阈值×灵敏度', en: 'range > thresh × sens' } },
          { id: 'hold', t: { zh: '有仓位才叫 · 一段一次', en: 'holders · once a move' } }
        ],
        detail: { zh: '它持有的币突然剧烈波动时叫醒它，让它马上看这个币，不用等下一次例行唤醒。', en: 'Wakes it when a coin it holds suddenly moves hard, so it looks at that coin right away instead of waiting for the next routine wakeup.' } },
      { id: 'watch', x: 16, y: 216, w: 176, h: 106, tag: 'WATCH', icon: 'eye',
        title: { zh: '盯盘条件', en: 'Watch conditions' },
        rows: [
          { id: 'touch', t: { zh: '触及价位 · 到时刻', en: 'touch price · at time' } },
          { id: 'close', t: { zh: '周期收盘站上/跌破', en: 'close above / below' } },
          { id: 'preset', t: { zh: '预案：命中当场减风险', en: 'standing order on hit' } }
        ],
        detail: { zh: '模型自己设的提醒条件，比如价格到了某个位置、到了某个时间。条件命中就叫醒它；也可以事先写好命中后立刻执行的减仓动作。', en: 'Conditions the model sets for itself, such as a price being reached or a time arriving. A hit wakes it up, and it can also leave an order that cuts risk the moment a condition hits.' } },
      { id: 'event', x: 16, y: 334, w: 176, h: 90, tag: 'EVENT', icon: 'bell',
        title: { zh: '持仓事件', en: 'Position events' },
        rows: [
          { id: 'ev', t: { zh: '止损 · 强平 · 限价成交', en: 'stop · liq · fill' } },
          { id: 'tp', t: { zh: '止盈不叫醒', en: 'take-profit: no wake' } }
        ],
        detail: { zh: '仓位有变化就叫醒它：止损被触发、被强平，或者挂的限价单成交了。止盈成交不叫醒。', en: 'Wakes it when a position changes: a stop is hit, it gets liquidated, or a limit order fills. A take-profit fill does not wake it.' } },
      { id: 'drop', x: 16, y: 436, w: 176, h: 90, tag: 'DRAWDOWN', icon: 'trending-down',
        title: { zh: '权益回落警报', en: 'Equity drawdown alert' },
        rows: [
          { id: 'peak', t: { zh: '从最高点回落到比例', en: 'drop from the peak' } },
          { id: 'book', t: { zh: '叫醒一轮整盘轮', en: 'wakes a book round' } }
        ],
        detail: { zh: '账户权益从最高点回落到主人设定的比例时叫醒它，让它重新看一遍所有持仓。平台只负责叫醒，不会替它平仓。', en: 'Wakes it when equity has fallen from its peak by the share the owner set, so it goes over every position again. The platform only wakes it and never closes anything for it.' } },
      { id: 'manual', x: 16, y: 538, w: 176, h: 72, tag: 'MANUAL', icon: 'mouse-pointer-click',
        title: { zh: '手动唤醒', en: 'Manual wake' },
        sub: { zh: '主人点 · 一轮整盘的', en: 'owner clicks · a book round' },
        detail: { zh: '主人自己点一下，立刻叫醒它看一遍整盘。', en: 'The owner clicks, and it wakes at once to look over the whole book.' } },
      // 中间：准入分发 → 提示词 → 循环 → 决策行
      { id: 'sched', x: 224, y: 62, w: 200, h: 146, tag: 'SCHED', icon: 'split',
        title: { zh: '准入分发', en: 'Admission & routing' },
        rows: [
          { id: 'window', t: { zh: '时段过滤 · 新加坡时间', en: 'wake window · SGT' } },
          { id: 'route', t: { zh: '在跑就插话 · 没有新起一轮', en: 'join live round, else new' } },
          { id: 'budget', t: { zh: '预算 ≤900s · 边界前 5s', en: 'budget ≤900s · −5s edge' } }
        ],
        chips: [
          { lab: { zh: '一轮整盘 + 每个币一轮', en: 'one book round + one per symbol' } },
          { id: 'book', t: { zh: '整盘', en: 'book' } }, { id: 'BTC', t: 'BTC' }, { id: 'ETH', t: 'ETH' }, { id: 'SOL', t: 'SOL' }
        ],
        detail: { zh: '决定这次唤醒要不要放行、交给谁处理：不在唤醒时段就跳过；已经有一轮在跑，就把消息递给它，没有就新开一轮。一个 trader 可以同时跑一轮看整盘的，再加每个币各一轮。', en: 'Decides whether a wakeup goes ahead and who handles it: outside the waking hours it is skipped; if a round is already running the message is passed to it, otherwise a new round starts. One trader can run a round over the whole book plus one round per coin at the same time.' } },
      { id: 'asm', x: 456, y: 62, w: 212, h: 174, tag: 'PROMPT', icon: 'file-text',
        title: { zh: '系统提示词 + 开场白', en: 'System prompt + opening' },
        chips: [
          { lab: { zh: '系统提示词 · 所有轮共用', en: 'system prompt · shared by every round' } },
          { id: 'c1', t: { zh: '平台规则', en: 'rules' } },
          { id: 'c2', t: { zh: '经验账本', en: 'ledger' } },
          { id: 'c3', t: { zh: '主人指令', en: 'instructions' } },
          { lab: { zh: '开场白 · 按唤醒种类拆', en: 'opening · by wake kind' } },
          { id: 'o1', t: { zh: '为什么醒', en: 'why awake' } },
          { id: 'o2', t: { zh: '承诺', en: 'commitments' } },
          { id: 'o3', t: { zh: '整盘事实', en: 'book facts' } },
          { id: 'o4', t: { zh: '单币事实', en: 'this symbol' } },
          { id: 'o5', t: { zh: '账户概况', en: 'account' } },
          { id: 'o6', t: { zh: '上轮结论', en: 'conclusions' } },
          { id: 'o7', t: { zh: '主人留言', en: 'owner note' } }
        ],
        detail: { zh: '每一轮开始前给模型准备的文字：平台规则、经验账本里的规律、主人的交易指令，再加这一轮的开场白，里面写着为什么醒、当前的持仓和行情、上一轮的结论和主人的留言。', en: 'The text prepared for the model before each round: the platform rules, the rules from the experience ledger and the owner’s trading brief, plus this round’s opening, which says why it woke, what it holds, how the market stands, what it concluded last time and any note from the owner.' } },
      { id: 'agent', x: 700, y: 62, w: 200, h: 118, tag: 'REACT', icon: 'cpu',
        title: { zh: 'ReactLoop 决策循环', en: 'ReactLoop' },
        counter: { label: { zh: '模型调用', en: 'model calls' }, max: 12 },
        rows: [
          { id: 'scope', t: { zh: '本轮 · 整盘 / 单币', en: 'scope · book / one symbol' } },
          { id: 'inbox', t: { zh: '调模型前先取插话', en: 'interjections each call' } }
        ],
        detail: { zh: '模型在这里做决定：先调工具看数据，想清楚了再下单，或者继续观望。一轮最多调用模型 12 次。', en: 'Where the model decides: it calls tools to read the data, thinks it through, then places orders or stays out. A round is capped at 12 model calls.' } },
      { id: 'dec', x: 700, y: 216, w: 200, h: 132, tag: 'OUTPUT', icon: 'scroll-text',
        title: { zh: 'ai_trader_decision', en: 'ai_trader_decision' },
        rows: [
          { id: 'full', t: { zh: '决策全文 + 动作轨迹 + 权益', en: 'text · actions · equity' } },
          { id: 'seg', t: { zh: '结论按币增量', en: 'conclusions per symbol' } },
          { id: 'plan2', t: { zh: '计划 → ai_trader_plan', en: 'plans → ai_trader_plan' } }
        ],
        badge: { zh: '全站公开', en: 'Public' },
        detail: { zh: '这一轮的完整记录：模型的思考全文、做了哪些交易动作、当时的权益。全部公开，谁都能在 trader 的页面上看到。', en: 'The full record of the round: everything the model thought, the trades it made and the equity at that moment. All of it is public on the trader’s page.' } },
      // 右列：循环里被调用的
      { id: 'data', x: 944, y: 16, w: 208, h: 250, tag: 'TOOLS', icon: 'database',
        title: { zh: '数据工具 ×12', en: 'Data tools ×12' },
        rows: [
          { id: 'klines', t: 'klines' }, { id: 'kstruct', t: 'kline_structure' },
          { id: 'ind', t: 'indicators' }, { id: 'snap', t: 'market_snapshot' },
          { id: 'iv', t: 'option_iv' }, { id: 'fund', t: 'funding_history' },
          { id: 'depth', t: 'orderbook_depth' }, { id: 'deriv', t: 'derivatives_history' },
          { id: 'whale', t: 'whale_positions' }, { id: 'cross', t: 'cross_asset_snapshot' },
          { id: 'news', t: 'news_search' }, { id: 'hist', t: 'trade_history' }
        ],
        detail: { zh: '模型用来看行情的 12 个工具：K 线、指标、资金费、盘口深度、大户持仓、快讯等等。这些工具只读数据，不会动账户。', en: 'The 12 tools the model uses to read the market: candles, indicators, funding, order-book depth, whale positions, news and more. They only read data and never touch the account.' } },
      { id: 'guard', x: 944, y: 280, w: 208, h: 90, tag: 'GUARD', icon: 'shield-check',
        title: { zh: 'TradeGuard 硬校验', en: 'TradeGuard' },
        rows: [
          { id: 'spec', t: { zh: '杠杆 · 保证金 · 仓位 · 双开', en: 'lev · margin · hedge' } },
          { id: 'veto', t: { zh: '止损必填 · 越界即拒', en: 'SL required · veto' } }
        ],
        detail: { zh: '下单前的硬性检查：杠杆、保证金、仓位有没有超出主人设的范围，止损填了没有。不合规就直接拒绝，并把原因告诉模型。', en: 'The hard check before an order: are leverage, margin and position size inside the range the owner set, and is there a stop-loss. Anything out of bounds is rejected, and the model is told why.' } },
      { id: 'trade', x: 944, y: 384, w: 208, h: 202, tag: 'TOOLS', icon: 'wrench',
        title: { zh: '交易工具 ×9', en: 'Trade tools ×9' },
        rows: [
          { id: 'acct', t: 'get_account' }, { id: 'open', t: 'open_position' },
          { id: 'close', t: 'close_position' }, { id: 'reverse', t: 'reverse_position' }, { id: 'sl', t: 'set_stop_loss' },
          { id: 'tp', t: 'set_take_profit' }, { id: 'plan', t: 'write_plan' },
          { id: 'cancel', t: 'cancel_order' }, { id: 'watch', t: 'set_watch' }
        ],
        detail: { zh: '模型用来操作账户的 9 个工具：查账户、开仓、平仓、反手、设止损止盈、写计划、撤单、设盯盘条件。', en: 'The 9 tools the model uses to act on the account: check the account, open, close, reverse, set stop-loss and take-profit, write a plan, cancel an order and set a watch.' } },
      { id: 'sim', x: 944, y: 600, w: 208, h: 72, tag: 'SIM', icon: 'server',
        title: { zh: 'wiib-sim 子账户', en: 'wiib-sim account' },
        sub: { zh: '模拟盘账本 · 唯一事实源', en: 'the ledger of record' },
        detail: { zh: 'trader 的模拟账户，所有成交都记在这里。规则和真人用户的模拟盘完全一样：真实的杠杆档位、真实的资金费，保证金不够会强平。', en: 'The trader’s simulated account, where every fill is booked. The rules are exactly those of a human user’s paper account: real leverage tiers, real funding, and liquidation when margin runs out.' } },
      // 下半：复盘两层，从右往左回到提示词
      { id: 'debrief', x: 700, y: 402, w: 200, h: 218, tag: 'DEBRIEF', icon: 'notebook-pen',
        title: { zh: '单笔复盘 agent', en: 'Debrief agent' },
        sub: { zh: '平仓满 24h · 或主人点立即复盘', en: 'closed 24h ago · or “Debrief now”' },
        counter: { label: { zh: '模型调用 · ≤1800s', en: 'model calls · ≤1800s' }, max: 16 },
        chips: [
          { id: 'rd', t: 'round_detail' }, { id: 'th', t: 'trade_history' },
          { id: 'kl', t: 'klines' }, { id: 'in', t: 'indicators' },
          { id: 'ks', t: 'kline_structure' }, { id: 'na', t: 'news_archive' }
        ],
        stream: 2,
        detail: { zh: '一笔单子平仓满 24 小时后，由一个 agent 单独复盘这一笔：回到当时的行情里，看这笔是怎么走的、问题出在哪。主人也可以点「立即复盘」提前做。', en: 'Once a trade has been closed for 24 hours, an agent reviews that one trade: it goes back to the market as it was, and works out how the trade played out and where it went wrong. The owner can also tap “Debrief now” to do it sooner.' } },
      { id: 'review', x: 456, y: 402, w: 212, h: 196, tag: 'REVIEW', icon: 'clipboard-list',
        title: { zh: '统一复盘 workflow', en: 'Unified review workflow' },
        sub: { zh: '每天 08:00 · 单次调用 · 无工具', en: 'daily 08:00 · one call · no tools' },
        rows: [
          { id: 'u1', t: { zh: '收做完单笔复盘的 · ≤20 笔', en: 'debriefed trades · ≤20' } },
          { id: 'u2', t: { zh: '自己分组 · 每组写原因', en: 'groups the batch · says why' } },
          { id: 'u3', t: { zh: '没单子 · 静默跳过', en: 'nothing new → skipped' } }
        ],
        stream: 2,
        detail: { zh: '每天早上 8 点（新加坡时间）做一次，把已经做完单笔复盘的单子放在一起看：自己分组，写清每组为什么会这样，再更新经验账本。没有新单子就跳过。', en: 'Runs once a day at 08:00 Singapore time and looks at the debriefed trades together: it groups them, writes why each group went the way it did, then updates the experience ledger. With no new trades it is skipped.' } },
      { id: 'ledger', x: 224, y: 402, w: 200, h: 126, tag: 'LEDGER · CODE', icon: 'book-marked',
        title: { zh: '经验账本 · 代码记账', en: 'Experience ledger' },
        rows: [
          { id: 'l1', t: { zh: '合并各笔【归类】', en: 'merges debrief sorting' } },
          { id: 'l2', t: { zh: '按名下单子记钱', en: 'books money per trade' } },
          { id: 'l3', t: { zh: '转正 · 降级 · 退役', en: 'promote · demote · retire' } },
          { id: 'l4', t: { zh: '渲染 → 下一轮注入', en: 'rendered → next wake' } }
        ],
        detail: { zh: 'trader 攒下来的经验。模型只负责把单子归到对应的经验下面，盈亏由代码来记；一条经验被足够多的单子验证之后转成规律，下一轮唤醒时会写进提示词。', en: 'The lessons the trader has built up. The model only files trades under the lessons they belong to, and code keeps the profit and loss; once enough trades back a lesson it becomes a rule and is written into the prompt of the next wakeup.' } }
    ],
    edges: [
      // 六路叫醒共用 x=208 那条竖线，从同一个口进准入
      { id: 'ck-sch', from: 'clock', to: 'sched', pts: [[192, 52], [208, 52], [208, 150], [224, 150]] },
      { id: 'sn-sch', from: 'sentinel', to: 'sched', pts: [[192, 150], [224, 150]] },
      { id: 'wt-sch', from: 'watch', to: 'sched', pts: [[192, 252], [208, 252], [208, 150], [224, 150]] },
      { id: 'ev-sch', from: 'event', to: 'sched', pts: [[192, 370], [208, 370], [208, 150], [224, 150]] },
      { id: 'dd-sch', from: 'drop', to: 'sched', pts: [[192, 472], [208, 472], [208, 150], [224, 150]] },
      { id: 'mn-sch', from: 'manual', to: 'sched', pts: [[192, 574], [208, 574], [208, 150], [224, 150]] },
      { id: 'sch-asm', from: 'sched', to: 'asm', pts: [[424, 150], [456, 150]] },
      { id: 'asm-ag', from: 'asm', to: 'agent', pts: [[668, 150], [700, 150]] },
      { id: 'ag-data', from: 'agent', to: 'data', pts: [[900, 100], [944, 100]] },
      // 开仓、布盯盘先过 TradeGuard；移止损止盈、平仓、撤单直接到交易工具。两条共用 x=922 那条竖线
      { id: 'ag-guard', from: 'agent', to: 'guard', pts: [[900, 160], [922, 160], [922, 325], [944, 325]] },
      { id: 'ag-trade', from: 'agent', to: 'trade', pts: [[900, 160], [922, 160], [922, 466], [944, 466]] },
      { id: 'guard-trade', from: 'guard', to: 'trade', pts: [[1048, 370], [1048, 384]] },
      { id: 'trade-sim', from: 'trade', to: 'sim', pts: [[1048, 586], [1048, 600]] },
      { id: 'ag-dec', from: 'agent', to: 'dec', pts: [[800, 180], [800, 216]] },
      { id: 'dec-deb', from: 'dec', to: 'debrief', pts: [[800, 348], [800, 402]] },
      { id: 'deb-rev', from: 'debrief', to: 'review', pts: [[700, 460], [668, 460]] },
      { id: 'rev-led', from: 'review', to: 'ledger', pts: [[456, 460], [424, 460]] },
      // 账本回注提示词：从两条泳道中间那条空廊道绕上去
      { id: 'led-asm', from: 'ledger', to: 'asm', cls: 'back', pts: [[324, 402], [324, 290], [540, 290], [540, 236]] }
    ]
  },
  {
    id: 'chat',
    num: 'HARNESS 02',
    title: { zh: 'chat agent', en: 'chat agent' },
    sub: { zh: '研判工作台 · 单 ReAct 主 agent + 后台子运行', en: 'research workbench · one ReAct main agent + background child runs' },
    w: 1180, h: 600,
    lanes: [
      { x: 556, y: 22, t: { zh: '后台子运行 · CHILD RUNS', en: 'CHILD RUNS · BACKGROUND' } }
    ],
    nodes: [
      { id: 'user', x: 16, y: 64, w: 150, h: 76, tag: 'USER', icon: 'user',
        title: { zh: '用户提问', en: 'User question' },
        sub: { zh: 'BYOK · SSE 流式', en: 'BYOK · SSE streaming' },
        detail: { zh: '用户在对话框里提问。用的是用户自己配的模型和 key，回答边生成边显示。', en: 'The user asks in the chat box. It runs on the user’s own model and key, and the answer appears as it is written.' } },
      { id: 'gates', x: 16, y: 174, w: 150, h: 130, tag: 'GATE', icon: 'shield-check',
        title: { zh: '四道准入', en: 'Four gates' },
        rows: [
          { id: 'g1', t: { zh: '端点解析 · 2201', en: 'endpoint · 2201' } },
          { id: 'g2', t: { zh: '叶子缓存 LRU32 · 2202', en: 'leaf LRU32 · 2202' } },
          { id: 'g3', t: { zh: '用户并发闸 · 2203', en: 'user gate · 2203' } },
          { id: 'g4', t: { zh: '全局闸 10 槽 · 2204', en: 'global ×10 · 2204' } }
        ],
        detail: { zh: '开始回答前的四项检查：模型配置能不能用、对话实例有没有准备好、这个用户是不是已经有对话在跑、全站同时在跑的对话是不是满了。任何一项不通过，就直接告诉用户原因。', en: 'Four checks before an answer starts: is the model setup usable, is the chat instance ready, does this user already have a turn running, and is the site-wide limit on running turns reached. If any check fails, the user is told why straight away.' } },
      { id: 'main', x: 226, y: 120, w: 270, h: 308, tag: 'MAIN AGENT', icon: 'zap',
        title: { zh: '主 agent · 深模型', en: 'main agent · deep model' },
        counter: { label: { zh: '模型调用', en: 'model calls' }, max: 8 },
        chips: [
          { id: 'cmk', t: 'market ×4' }, { id: 'cin', t: 'indicators ×3' }, { id: 'cmc', t: 'macro ×5' },
          { id: 'ctr', t: 'trader_* ×6' }, { id: 'cfm', t: 'wake / review / note' },
          { id: 'cnw', t: 'news_search' }, { id: 'cbh', t: 'analyze_my_behavior' },
          { id: 'cda', t: 'run_deep_analysis' }, { id: 'cdg', t: 'delegate' }
        ],
        rows: [
          { id: 'par', t: { zh: '同批 tool_call 并发执行', en: 'same-batch tool calls run in parallel' } },
          { id: 'inbox', t: { zh: '收件箱 · 调模型前先排报告', en: 'inbox · reports queued before each call' } },
          { id: 'ws', t: { zh: '服务端搜索 · 端点勾选才有', en: 'server search · if the endpoint allows' } }
        ],
        stream: 3,
        detail: { zh: '回答问题的主 agent。它自己调工具查行情、指标、宏观数据、快讯和你的 trader，然后作答；耗时长的活交给后台去跑。一轮最多调用模型 8 次。', en: 'The main agent that answers. It calls tools itself for prices, indicators, macro data, news and your trader, then replies, and hands long jobs to the background. A turn is capped at 8 model calls.' } },
      { id: 'cr', x: 556, y: 40, w: 230, h: 150, tag: 'CHILD RUNS', icon: 'layers',
        title: 'ChildRunRegistry',
        rows: [
          { id: 'c1', t: { zh: '用户开关 · 上限 3 · 全局 20', en: 'user switch · limit 3 · global 20' } },
          { id: 'c2', t: { zh: '轮在跑 → 进收件箱', en: 'turn running → inbox' } },
          { id: 'c3', t: { zh: '没轮 → 落库标 pending', en: 'no turn → stored, pending' } }
        ],
        detail: { zh: '后台任务的登记处。主 agent 派出去的长任务都在这里排队运行，跑完把报告交回对话。每个用户同时最多跑 3 个。', en: 'The register of background jobs. Long tasks the main agent hands off queue and run here, and each returns a report to the chat when done. A user can have up to 3 running at once.' } },
      { id: 'wr', x: 836, y: 40, w: 170, h: 92, tag: 'WORKER', icon: 'globe',
        title: { zh: 'researcher · 浅模型', en: 'researcher · light model' },
        rows: [
          { id: 'rn', t: 'news_search' },
          { id: 'rw', t: { zh: '联网搜索 · 端点允许时', en: 'web search · if allowed' } }
        ],
        detail: { zh: '后台的调研员，用的是轻量模型。负责查快讯、联网搜索，然后写一份带来源的报告。', en: 'The background researcher, on a lighter model. It searches the news and the web, then writes a report with its sources.' } },
      { id: 'wa', x: 836, y: 150, w: 170, h: 92, tag: 'WORKER', icon: 'candlestick-chart',
        title: { zh: 'analyst · 浅模型', en: 'analyst · light model' },
        rows: [
          { id: 'am', t: { zh: '行情 ×4 · 指标 ×3', en: 'market 4 · indicators 3' } },
          { id: 'ab', t: { zh: '只读 · 不许再派', en: 'read-only · no delegate' } }
        ],
        detail: { zh: '后台的行情分析员，用的是轻量模型。负责取 K 线和指标，写一份行情简报。它只能看数据，不能再派别的任务。', en: 'The background market analyst, on a lighter model. It pulls candles and indicators and writes a short market brief. It can only read data and cannot hand off further tasks.' } },
      { id: 'da', x: 836, y: 260, w: 170, h: 92, tag: 'CHILD', icon: 'scale',
        title: { zh: '深研判子运行', en: 'deep-analysis run' },
        rows: [
          { id: 'd1', t: 'Bull ∥ Bear → Judge' },
          { id: 'd2', t: { zh: '3 次深模型调用', en: '3 deep-model calls' } }
        ],
        detail: { zh: '深度研判：看多和看空两方各自陈述理由，再由裁判给出结论。一共调用 3 次深模型，在后台跑。', en: 'Deep analysis: a bull and a bear each make their case, then a judge gives the verdict. It takes 3 deep-model calls and runs in the background.' } },
      { id: 'hitl', x: 1016, y: 190, w: 150, h: 186, tag: 'HITL', icon: 'shield-check', hitl: true,
        title: 'run_deep_analysis',
        rows: [
          { id: 'hsym', t: { zh: '标的 ETHUSDT', en: 'symbol ETHUSDT' } },
          { id: 'hcost', t: { zh: '烧 3 次深模型调用', en: 'costs 3 deep calls' } },
          { id: 'hkey', t: { zh: '键 = 会话+工具+标的', en: 'key = session+tool+symbol' } }
        ],
        btns: { ok: { zh: '确认执行', en: 'Approve' }, no: { zh: '取消', en: 'Dismiss' } },
        detail: { zh: '花钱的操作会先弹出这张确认卡，写明要分析哪个币、要花多少次模型调用。你点了确认才会执行。', en: 'A costly action first brings up this card, which says which coin it will analyse and how many model calls it costs. It runs only after you approve.' } },
      { id: 'hist', x: 226, y: 460, w: 270, h: 108, tag: 'STORE', icon: 'database',
        title: { zh: '会话历史', en: 'Session history' },
        rows: [
          { id: 'ow', t: { zh: '终态整体覆盖写', en: 'final state overwrites whole' } },
          { id: 'cp', t: { zh: '到窗口 90% 主模型整理', en: '90% of window → main-model summary' } },
          { id: 'nx', t: { zh: '下一轮从这里起跑', en: 'the next turn starts here' } }
        ],
        detail: { zh: '这段对话的历史记录，下一次提问从这里接着聊。对话太长时，模型会先把前面的内容整理成一份摘要。', en: 'The history of this conversation, which the next question picks up from. When it grows too long, the model first condenses the earlier part into a summary.' } },
      { id: 'wake', x: 16, y: 444, w: 150, h: 108, tag: 'WAKE', icon: 'activity',
        title: { zh: '唤醒轮 · /wake', en: 'follow-up · /wake' },
        rows: [
          { id: 'w1', t: 'done.pending = true' },
          { id: 'w2', t: { zh: '前端本地空闲时发起', en: 'fired when idle' } },
          { id: 'w3', t: { zh: '答案带【补充回答】标头', en: 'answer: [Follow-up]' } }
        ],
        detail: { zh: '后台报告回来时如果没有在回答，页面会自动发起一轮补充回答，把报告里的结论告诉你。', en: 'If a background report comes back while nothing is being answered, the page starts a follow-up turn on its own and tells you what the report found.' } }
    ],
    edges: [
      { id: 'u-g', from: 'user', to: 'gates', pts: [[91, 140], [91, 174]] },
      { id: 'g-m', from: 'gates', to: 'main', pts: [[166, 250], [226, 250]] },
      { id: 'm-cr', from: 'main', to: 'cr', pts: [[496, 160], [526, 160], [526, 115], [556, 115]] },
      { id: 'cr-wr', from: 'cr', to: 'wr', pts: [[786, 86], [836, 86]] },
      { id: 'cr-wa', from: 'cr', to: 'wa', pts: [[786, 130], [811, 130], [811, 196], [836, 196]] },
      { id: 'cr-da', from: 'cr', to: 'da', pts: [[786, 160], [801, 160], [801, 306], [836, 306]] },
      { id: 'cr-m', from: 'cr', to: 'main', cls: 'back', pts: [[556, 170], [516, 170], [516, 300], [496, 300]] },
      { id: 'cr-h', from: 'cr', to: 'hist', cls: 'back', pts: [[671, 190], [671, 510], [496, 510]] },
      { id: 'm-h', from: 'main', to: 'hist', pts: [[361, 428], [361, 460]] },
      { id: 'h-w', from: 'hist', to: 'wake', cls: 'back', pts: [[226, 510], [166, 510]] },
      { id: 'w-m', from: 'wake', to: 'main', cls: 'back', pts: [[91, 444], [91, 430], [200, 430], [200, 380], [226, 380]] },
      { id: 's-u', from: 'main', to: 'user', cls: 'answer', pts: [[361, 120], [361, 16], [91, 16], [91, 64]] }
    ]
  },
  {
    id: 'alpha',
    num: 'HARNESS 03',
    title: { zh: '因子挖掘 agent', en: 'factor-mining agent' },
    sub: { zh: '生成角色 ↔ 评审角色 · 代码硬门判真假', en: 'generator ↔ reviewer · code gates decide' },
    w: 1180, h: 620,
    lanes: [
      { x: 216, y: 22, t: { zh: '每条候选并行 · PER CANDIDATE', en: 'PER CANDIDATE · IN PARALLEL' } },
      { x: 466, y: 422, t: { zh: '一轮收尾 · END OF ROUND', en: 'END OF ROUND' } }
    ],
    nodes: [
      { id: 'camp', x: 16, y: 50, w: 170, h: 112, tag: 'CAMPAIGN', icon: 'route',
        title: { zh: '跑一个 campaign', en: 'A campaign' },
        rows: [
          { id: 'r1', t: { zh: 'R 轮 × 每轮 K 条', en: 'R rounds × K each' } },
          { id: 'r2', t: { zh: '可带本轮方向要求', en: 'optional note' } },
          { id: 'r3', t: { zh: '跑完一轮查停止条件', en: 'checks stop rules' } }
        ],
        detail: { zh: '一次挖掘任务：一共跑几轮、每轮提几条候选因子，可以附带方向要求。它在服务器后台跑，关掉页面也不会停。', en: 'One mining job: how many rounds to run and how many candidate factors per round, with an optional note on direction. It runs on the server in the background and keeps going after you close the page.' } },
      { id: 'mem', x: 16, y: 184, w: 170, h: 148, tag: 'MEMORY', icon: 'database',
        title: { zh: '出题素材', en: 'What it reads' },
        sub: { zh: '都只来自搜索段', en: 'search span only' },
        rows: [
          { id: 'lib', t: { zh: '库里的因子', en: 'library factors' } },
          { id: 'les', t: { zh: '经验 · 最近 20 条', en: 'lessons · latest 20' } },
          { id: 'tri', t: { zh: '试过的 · 最近 200 条', en: 'tried · latest 200' } },
          { id: 'fam', t: { zh: '方向提示 · 7 类', en: 'families · 7 hints' } }
        ],
        detail: { zh: '每轮开始前模型先读的材料：因子库里已有的因子、前几轮总结的经验、已经试过的假设，以及可选的方向提示。', en: 'What the model reads before each round: the factors already in the library, lessons from earlier rounds, hypotheses already tried, and the optional hints on direction.' } },
      { id: 'gen', x: 216, y: 50, w: 210, h: 282, tag: 'GEN AGENT', icon: 'bot',
        title: { zh: '生成角色 · 挖掘 agent', en: 'Generator · mining agent' },
        sub: { zh: '重写时方向锁定 · 每评估一版算一次试验', en: 'direction locked on rewrites · every evaluated version is a trial' },
        rows: [
          { id: 'p', t: { zh: '① 提 K 条假设', en: '① propose K hypotheses' } },
          { id: 'i', t: { zh: '② 写表达式 · 声明方向', en: '② expression + direction' } },
          { id: 'w', t: { zh: '③ 门没过 → 看数字重写 ≤2', en: '③ gates fail → redo ≤2' } },
          { id: 'v', t: { zh: '④ 评审打回 → 照意见改 ≤2', en: '④ sent back → redo ≤2' } },
          { id: 'r', t: { zh: '⑤ 轮后复盘 → 写经验', en: '⑤ reflect → lessons' } }
        ],
        stream: 2,
        detail: { zh: '提出因子的模型。它先提几条假设，再把每条写成一个公式；检验没通过或者被评审打回，就按反馈重写，各最多两次。每轮结束后它会总结经验。', en: 'The model that proposes factors. It puts forward a few hypotheses and writes each as a formula; when a test fails or the reviewer sends one back, it rewrites from the feedback, up to twice for each. After every round it writes down what it learned.' } },
      { id: 'dsl', x: 466, y: 50, w: 190, h: 112, tag: 'PARSE · CODE', icon: 'file-text',
        title: { zh: 'DSL 解析', en: 'DSL parser' },
        rows: [
          { id: 'syn', t: { zh: 'Python 写法 · 35 个算子', en: 'Python syntax · 35 ops' } },
          { id: 'cx', t: { zh: '复杂度按不同的数', en: 'distinct-count limits' } },
          { id: 're', t: { zh: '不合法 → 带毛病再要', en: 'invalid → ask again' } }
        ],
        detail: { zh: '检查模型写的公式是否合法：只能用规定的数据列和 35 个算子，也不能太复杂。不合法就把问题告诉模型，让它重写。', en: 'Checks that the formula the model wrote is valid: only the allowed data columns and 35 operators, and not too complex. If it is invalid, the model is told what is wrong and asked to write it again.' } },
      { id: 'eval', x: 466, y: 180, w: 190, h: 220, tag: 'GATES · CODE', icon: 'shield-check',
        title: { zh: '硬门 G0–G10', en: 'Hard gates G0–G10' },
        sub: { zh: '只看搜索段 · 代码判，不是模型', en: 'search span only · code, not a model' },
        rows: [
          { id: 'g0', t: { zh: 'G0 前视 · G1 样本', en: 'G0 lookahead · G1 n' } },
          { id: 'g2', t: { zh: 'G2 IC · 顶组减底组', en: 'G2 IC · top − bottom' } },
          { id: 'g3', t: { zh: 'G3 四段 · G4 三档', en: 'G3 4 segs · G4 3 horizons' } },
          { id: 'g5', t: { zh: 'G5 多空腿排列检验', en: 'G5 long-short permutation' } },
          { id: 'g6', t: { zh: 'G6 冗余 · G7 复杂度', en: 'G6 redundancy · G7 size' } },
          { id: 'g8', t: { zh: 'G8 结构原创', en: 'G8 new structure' } },
          { id: 'g9', t: { zh: 'G9 交易方案增量', en: 'G9 scheme Sharpe gain' } },
          { id: 'g10', t: { zh: 'G10 方向对上声明', en: 'G10 sign = declared' } }
        ],
        detail: { zh: '代码做的一系列统计检验，判断因子是不是真的有效：有没有用到未来数据、样本够不够、预测能力够不够强、不同时间段是否稳定、和已有因子是不是重复等等。全部由代码计算，不由模型判断。', en: 'A series of statistical tests run by code to decide whether a factor really works: does it use future data, is the sample large enough, is it predictive enough, does it hold across periods, does it repeat an existing factor, and so on. Code does all of it, and no model has a say.' } },
      { id: 'rev', x: 706, y: 92, w: 200, h: 196, tag: 'REVIEW AGENT', icon: 'scale',
        title: { zh: '评审角色', en: 'Reviewer' },
        sub: { zh: '过了硬门才出场 · 不对数字投票', en: 'only after the gates · never votes on numbers' },
        rows: [
          { id: 'c1', t: { zh: '对得上假设吗', en: 'matches the hypothesis?' } },
          { id: 'c2', t: { zh: '机制讲得通吗', en: 'mechanism makes sense?' } },
          { id: 'c3', t: { zh: '有没有换皮 · 凑常量', en: 'reskin · padded constants?' } },
          { id: 'pass', t: { zh: 'pass → 同批收尾', en: 'pass → batch wrap-up' } },
          { id: 'rv', t: { zh: 'revise → 带理由和改法', en: 'revise → reason + fix' } },
          { id: 'rj', t: { zh: 'reject → 停在这一版', en: 'reject → ends here' } }
        ],
        detail: { zh: '另一个模型，只在因子通过全部检验之后出场。它不评数字好坏，只判断公式是不是真的在算假设说的东西、道理讲不讲得通、是不是旧因子换了个写法。', en: 'A second model that steps in only after a factor has passed every test. It does not judge the numbers; it checks whether the formula really computes what the hypothesis says, whether the reasoning holds, and whether it is an old factor written another way.' } },
      { id: 'batch', x: 216, y: 448, w: 210, h: 124, tag: 'BATCH · CODE', icon: 'layers',
        title: { zh: '同批收尾', en: 'Batch wrap-up' },
        rows: [
          { id: 'bh', t: { zh: 'BH-FDR · 旧版也占名额', en: 'BH-FDR · old versions count' } },
          { id: 'dd', t: { zh: '同批查重 · 留增量大的', en: 'dedupe · keep the best G9' } },
          { id: 'tr', t: { zh: '累计试验数', en: 'running trial count' } }
        ],
        detail: { zh: '一轮结束时把所有候选放在一起再筛一次：修正「试得多了总会碰巧有效」的问题，并去掉彼此太相似的，只留更好的那条。', en: 'At the end of a round all candidates are screened together once more: this corrects for the fact that trying many will turn up some that work by chance, and drops near-duplicates so only the better one stays.' } },
      { id: 'hold', x: 466, y: 448, w: 190, h: 124, tag: 'HOLDOUT', icon: 'key',
        title: { zh: 'holdout 只算一次', en: 'Holdout, once' },
        rows: [
          { id: 'h1', t: { zh: '最近 180 天锁住', en: 'last 180 days locked' } },
          { id: 'h2', t: { zh: '只给留下的算', en: 'survivors only' } },
          { id: 'h3', t: { zh: '不回喂任何模型', en: 'never fed back to a model' } }
        ],
        detail: { zh: '最近 180 天的数据全程锁住，前面的检验、评审和重写都看不到。最后只给留下来的因子在这段数据上算一次，结果只给人看，不反馈给模型。', en: 'The latest 180 days of data stay locked throughout, out of sight of the tests, the reviewer and the rewrites. At the end only the surviving factors are scored on it once, and the result is shown to a human and never fed back to a model.' } },
      { id: 'obs', x: 706, y: 448, w: 200, h: 124, tag: 'WATCH LIST', icon: 'user',
        title: { zh: '观察区 · 人决定入库', en: 'Watch list · a human decides' },
        rows: [
          { id: 'o1', t: { zh: '搜索段数字 + holdout', en: 'search numbers + holdout' } },
          { id: 'o2', t: { zh: '已进 G6 对比集', en: 'already in the G6 set' } },
          { id: 'o3', t: { zh: '入库 / 丢弃 · 可复评', en: 'approve / drop / re-run' } }
        ],
        detail: { zh: '通过所有环节的因子先放在这里。管理员看过数据后，决定入库还是丢弃。', en: 'Factors that made it through every stage wait here. An admin looks at the numbers and decides whether to add each one to the library or drop it.' } },
      { id: 'lib', x: 946, y: 448, w: 218, h: 124, tag: 'LIBRARY → TRADER', icon: 'trending-up',
        title: { zh: '因子库 → 因子交易员', en: 'Library → factor trader' },
        rows: [
          { id: 'l1', t: { zh: '成为 G6 · G8 · G9 的尺子', en: 'the yardstick for G6/G8/G9' } },
          { id: 'l2', t: { zh: '资金全给因子组合', en: 'all capital on the factor combo' } },
          { id: 'l3', t: { zh: '每天 UTC 00:15 调仓', en: 'rebalance daily 00:15 UTC' } }
        ],
        detail: { zh: '入库的因子成为之后新因子的对比基准，同时交给因子交易员使用：它每天按这些因子的组合调一次仓。', en: 'A factor in the library becomes the benchmark later candidates are compared against, and it is handed to the factor trader, which rebalances once a day on the combination of these factors.' } }
    ],
    edges: [
      { id: 'cp-gen', from: 'camp', to: 'gen', pts: [[186, 106], [216, 106]] },
      { id: 'mem-gen', from: 'mem', to: 'gen', pts: [[186, 232], [216, 232]] },
      { id: 'gen-mem', from: 'gen', to: 'mem', cls: 'back', pts: [[216, 300], [186, 300]] },
      { id: 'gen-dsl', from: 'gen', to: 'dsl', pts: [[426, 106], [466, 106]] },
      { id: 'dsl-eval', from: 'dsl', to: 'eval', pts: [[561, 162], [561, 180]] },
      { id: 'eval-gen', from: 'eval', to: 'gen', cls: 'back', pts: [[466, 350], [446, 350], [446, 310], [426, 310]] },
      { id: 'eval-rev', from: 'eval', to: 'rev', pts: [[656, 240], [681, 240], [681, 190], [706, 190]] },
      { id: 'rev-gen', from: 'rev', to: 'gen', cls: 'back', pts: [[806, 92], [806, 42], [380, 42], [380, 50]] },
      { id: 'rev-batch', from: 'rev', to: 'batch', pts: [[806, 288], [806, 410], [380, 410], [380, 448]] },
      { id: 'bt-gen', from: 'batch', to: 'gen', pts: [[260, 448], [260, 332]] },
      { id: 'bt-ho', from: 'batch', to: 'hold', pts: [[426, 510], [466, 510]] },
      { id: 'ho-obs', from: 'hold', to: 'obs', pts: [[656, 510], [706, 510]] },
      { id: 'obs-lib', from: 'obs', to: 'lib', pts: [[906, 510], [946, 510]] },
      { id: 'lib-mem', from: 'lib', to: 'mem', cls: 'back', pts: [[1055, 572], [1055, 600], [101, 600], [101, 332]] }
    ]
  }
];

/* 窄屏 stepper：卡片顺序 + 缩进层级 + 分组括注。所有边都走左侧同一条总线 */
const STEP = {
  trader: {
    order: ['clock', 'sentinel', 'watch', 'event', 'drop', 'manual', 'sched', 'asm', 'agent', 'data', 'guard', 'trade', 'sim', 'dec', 'debrief', 'review', 'ledger'],
    indent: { data: 1, guard: 1, trade: 1, sim: 2 },
    groups: [
      { from: 'clock', to: 'manual', t: { zh: '六路叫醒 · 任一路都行', en: 'six ways to wake it' } },
      { from: 'data', to: 'sim', t: { zh: '决策循环里被调用', en: 'called from inside the loop' } },
      { from: 'debrief', to: 'ledger', t: { zh: '复盘 · 有自己的位子，不挡唤醒', en: 'reviews · own slot, never block a wake' } }
    ]
  },
  chat: {
    order: ['user', 'gates', 'main', 'cr', 'wr', 'wa', 'da', 'hist', 'wake'],
    indent: { cr: 1, wr: 2, wa: 2, da: 2, wake: 1 },
    float: { hitl: { over: 'main', dy: 0, inset: 0 } },   // 窄屏卡片只剩标题，HITL 卡直接盖在主 agent 上
    groups: [
      { from: 'cr', to: 'da', t: { zh: '后台子运行 · 并行', en: 'child runs · in parallel' } }
    ]
  },
  alpha: {
    order: ['camp', 'mem', 'gen', 'dsl', 'eval', 'rev', 'batch', 'hold', 'obs', 'lib'],
    indent: { dsl: 1, eval: 1, rev: 1 },
    groups: [
      { from: 'gen', to: 'rev', t: { zh: '每条候选并行', en: 'per candidate · in parallel' } },
      { from: 'batch', to: 'lib', t: { zh: '一轮收尾', en: 'end of round' } }
    ]
  }
};

/* ---------- 渲染 ---------- */
/* 导线：直角折线，拐角倒成小圆角（半径不超过两边各一半） */
function orthPath(pts, r = 8) {
  let d = `M ${pts[0][0]} ${pts[0][1]}`;
  for (let i = 1; i < pts.length - 1; i++) {
    const [px, py] = pts[i - 1], [x, y] = pts[i], [nx, ny] = pts[i + 1];
    const k = Math.min(r, Math.hypot(x - px, y - py) / 2, Math.hypot(nx - x, ny - y) / 2);
    d += ` L ${x - Math.sign(x - px) * k} ${y - Math.sign(y - py) * k} Q ${x} ${y} ${x + Math.sign(nx - x) * k} ${y + Math.sign(ny - y) * k}`;
  }
  const [lx, ly] = pts[pts.length - 1];
  return `${d} L ${lx} ${ly}`;
}

function nodeHtml(n) {
  let h = `<div class="nhead"><svg data-icon="${n.icon}"></svg><span class="ntag">${n.tag}</span><span class="ndot"></span></div>`;
  h += `<div class="ntitle">${esc(T(n.title))}</div>`;
  if (n.sub) h += `<div class="nsub">${esc(T(n.sub))}</div>`;
  if (n.counter) h += `<div class="ncount"><b data-c>0</b><span>/ <em data-cm>${n.counter.max}</em> · ${esc(T(n.counter.label))}</span></div>`;
  if (n.rows) h += `<div class="nrows">${n.rows.map(r => `<div class="nrow" data-row="${r.id}"><i></i><span>${esc(T(r.t))}</span></div>`).join('')}</div>`;
  // 胶囊里带 lab 的是一组的小标题
  if (n.chips) h += `<div class="nchips">${n.chips.map(c => c.lab ? `<span class="nclab">${esc(T(c.lab))}</span>` : `<span class="nchip" data-chip="${c.id}">${esc(T(c.t))}</span>`).join('')}</div>`;
  if (n.stream) h += `<div class="nstream">${'<div class="sline"></div>'.repeat(n.stream)}</div>`;
  if (n.badge) h += `<span class="tag sm npub">${esc(T(n.badge))}</span>`;
  if (n.btns) h += `<div class="hitl-btns"><button type="button" class="btn sm ink wide" data-ok>${esc(T(n.btns.ok))}</button><button type="button" class="btn sm wide">${esc(T(n.btns.no))}</button></div>`;
  return h;
}

function renderPanel(cfg, mount) {
  const panel = el('section', 'panel');
  panel.id = 'panel-' + cfg.id;

  const head = el('div', 'panel-head');
  const lamp = el('span', 'lamp');
  const title = el('div', 'panel-title', `<span class="pn">${cfg.num}</span><b>${esc(T(cfg.title))}</b><small>${esc(T(cfg.sub))}</small>`);
  const status = el('div', 'panel-status');
  const transport = el('div', 'transport');
  const btn = (cls, html, tip) => { const b = el('button', cls, html); b.type = 'button'; b.title = T(tip); return b; };
  const bPlay = btn('ib sm', '<svg data-icon="pause"></svg>', UI.pause);
  const bRe = btn('ib sm', '<svg data-icon="rotate-ccw"></svg>', UI.restart);
  const bSpd = btn('ib sm tx num', '1.0×', UI.speed);
  transport.append(bPlay, bRe, bSpd);
  head.append(lamp, title, status, transport);

  const wrap = el('div', 'canvas-wrap');
  const canvas = el('div', 'canvas');
  const svg = document.createElementNS(SVGNS, 'svg');
  svg.setAttribute('class', 'wires');
  svg.setAttribute('aria-hidden', 'true');
  // 总线底轨：只在 stepper 模式画
  const rail = document.createElementNS(SVGNS, 'path');
  rail.setAttribute('class', 'rail');
  svg.appendChild(rail);
  const paths = {};
  for (const eg of cfg.edges) {
    const p = document.createElementNS(SVGNS, 'path');
    if (eg.cls) p.classList.add(eg.cls);
    svg.appendChild(p);
    paths[eg.id] = p;
  }
  // 脉冲层放最后，永远压在线上面
  const pulses = document.createElementNS(SVGNS, 'g');
  svg.appendChild(pulses);
  canvas.appendChild(svg);

  const view = { cfg, panel, lamp, status, bPlay, bRe, bSpd, svg, rail, paths, pulses, nodes: {}, tlines: null, canvas, wrap, legend: null, box: {}, mode: null, lanes: [], groups: [] };

  for (const ln of cfg.lanes) {
    const d = el('div', 'lane-label', esc(T(ln.t)));
    canvas.appendChild(d);
    view.lanes.push({ cfg: ln, el: d });
  }

  for (const n of cfg.nodes) {
    const d = el('div', 'node' + (n.hitl ? ' hitl-card' : ''), nodeHtml(n));
    if (!n.hitl) d.addEventListener('click', ev => { ev.stopPropagation(); showPop(view, n); });
    canvas.appendChild(d);
    view.nodes[n.id] = d;
  }

  // stepper 的分组括注
  for (const g of STEP[cfg.id].groups) {
    const d = el('div', 'step-group', `<span>${esc(T(g.t))}</span>`);
    canvas.appendChild(d);
    view.groups.push({ cfg: g, el: d });
  }

  // 图例：画布底下一行，左边和节点对齐
  const lg = UI.legend;
  const legend = el('div', 'legend', `<span><i class="lg-dot"></i>${esc(T(lg.pulse))}</span><span><i class="lg-dot ok"></i>${esc(T(lg.led))}</span><span><i class="lg-dash"></i>${esc(T(lg.back))}</span><span><i class="lg-dot bad"></i>${esc(T(lg.bad))}</span><span><i class="lg-dot dim"></i>${esc(T(lg.dim))}</span><span><svg data-icon="mouse-pointer-click"></svg>${esc(T(lg.click))}</span>`);
  view.legend = legend;
  wrap.append(canvas, legend);

  const trace = el('div', 'trace');
  view.tlines = el('div', 'trace-box');
  trace.appendChild(view.tlines);

  panel.append(head, wrap, trace);
  mount.appendChild(panel);
  applyLayout(view);
  return view;
}

/* 节点说明浮层：宽屏放节点旁边，字多的放宽一档；窄屏压在卡片上。量完高度再定位置，不出画布 */
const POP_W = 300, POP_WIDE = 440, POP_TALL = 400;
let popEl = null;
function closePop() { if (popEl) { popEl.remove(); popEl = null; } }
function showPop(view, n) {
  closePop();
  const box = view.box[n.id];
  // 说明里的 \n 是分段
  const pop = el('div', 'pop', `<div class="pt"><b>${esc(T(n.title))}</b><button type="button" class="ib sm" aria-label="close"><svg data-icon="x"></svg></button></div><div class="pd">${T(n.detail || n.sub || '').split('\n').map(s => `<p>${esc(s)}</p>`).join('')}</div>`);
  pop.addEventListener('click', ev => ev.stopPropagation());
  pop.querySelector('button').addEventListener('click', closePop);
  view.canvas.appendChild(pop);
  icons(pop);
  let top = box.y;
  if (view.mode === 'step') {
    pop.style.left = box.x + 'px';
    pop.style.width = box.w + 'px';
    top = box.y + 30;
  } else {
    let w = POP_W;
    if (pop.offsetHeight > POP_TALL) { w = POP_WIDE; pop.style.width = w + 'px'; }
    let left = box.x + box.w + 12;
    if (left + w > view.canvas.clientWidth) left = Math.max(8, box.x - w - 12);
    pop.style.left = left + 'px';
  }
  pop.style.top = Math.max(0, Math.min(top, view.canvas.clientHeight - pop.offsetHeight)) + 'px';
  popEl = pop;
}
document.addEventListener('click', closePop);

/* ---------- 布局：宽屏泳道图 / 窄屏单轨 stepper ---------- */
/* 宽屏用 cfg 里的绝对坐标（cfg.w × cfg.h）。放不下就切 stepper：
   一条竖直总线贴左，卡片按 STEP.order 竖排、按 indent 缩进；
   每条边 = 出卡片头行 → 上总线 → 沿总线走到目标卡头行 → 进卡片。
   所有边共用一条轨，只有点亮的那条会显色，脉冲永远沿轨走，一眼看得出方向。
   高度实测（中英文换行不同，写死必截断）。既不横滚，也不 scale 糊字。 */
const STEP_RAIL = 20;     // 总线 x
const STEP_PAD_L = 38;    // 卡片左边缘（一级）
const STEP_INDENT = 18;   // 每级缩进
const STEP_PAD_R = 20;
const STEP_GAP = 10;      // 卡片竖向间距
const STEP_LABEL = 26;    // 分组括注占的高
const STUB_Y = 18;        // 出 / 入卡片的线落在单行卡的竖向中线

function applyLayout(view) {
  const cfg = view.cfg;
  // 量 panel 而不是 canvas-wrap：wrap 的 clientWidth 会被自己的滚动条影响，反复横跳
  const avail = Math.max(272, view.panel.clientWidth);
  const mode = avail >= cfg.w ? 'wide' : 'step';
  const changed = mode !== view.mode;
  view.mode = mode;
  view.panel.classList.toggle('step', mode === 'step');

  let CW, CH;
  if (mode === 'wide') {
    CW = cfg.w; CH = cfg.h;
    for (const n of cfg.nodes) {
      view.nodes[n.id].style.cssText = `left:${n.x}px;top:${n.y}px;width:${n.w}px;height:${n.h}px`;
      view.box[n.id] = { x: n.x, y: n.y, w: n.w, h: n.h };
    }
    for (const eg of cfg.edges) view.paths[eg.id].setAttribute('d', orthPath(eg.pts));
    view.rail.setAttribute('d', '');
    for (const ln of view.lanes) {
      ln.el.style.display = '';
      ln.el.style.left = ln.cfg.x + 'px'; ln.el.style.top = ln.cfg.y + 'px';
    }
  } else {
    const sp = STEP[cfg.id];
    CW = avail;
    const floats = sp.float || {};
    const indentOf = id => (sp.indent && sp.indent[id]) || 0;
    const groupStart = new Set(sp.groups.map(g => g.from));

    // ① 先写宽度、高度放开，② 一次性量高，③ 再落 top —— 只触发一次回流
    for (const id of sp.order) {
      const x = STEP_PAD_L + indentOf(id) * STEP_INDENT;
      view.nodes[id].style.cssText = `left:${x}px;top:0px;width:${CW - x - STEP_PAD_R}px;height:auto`;
    }
    for (const id in floats) {
      const f = floats[id];
      view.nodes[id].style.cssText = `left:${STEP_PAD_L + f.inset}px;top:0px;width:${CW - STEP_PAD_L - STEP_PAD_R - f.inset * 2}px;height:auto`;
    }
    const hs = sp.order.map(id => view.nodes[id].offsetHeight);
    let y = 0;
    sp.order.forEach((id, i) => {
      if (groupStart.has(id)) y += STEP_LABEL;
      const x = STEP_PAD_L + indentOf(id) * STEP_INDENT;
      view.nodes[id].style.top = y + 'px';
      view.box[id] = { x, y, w: CW - x - STEP_PAD_R, h: hs[i] };
      y += hs[i] + STEP_GAP;
    });
    CH = y - STEP_GAP;
    for (const id in floats) {
      const f = floats[id], base = view.box[f.over], top = base.y + f.dy;
      view.nodes[id].style.top = top + 'px';
      view.box[id] = { x: base.x + f.inset, y: top, w: base.w - f.inset * 2, h: view.nodes[id].offsetHeight };
    }
    // 边：出头行 → 总线 → 目标头行
    for (const eg of cfg.edges) {
      const a = view.box[eg.from], b = view.box[eg.to];
      const ay = a.y + STUB_Y, by = b.y + STUB_Y;
      view.paths[eg.id].setAttribute('d', orthPath([[a.x, ay], [STEP_RAIL, ay], [STEP_RAIL, by], [b.x, by]]));
    }
    // 底轨：从第一张卡头行到最后一张
    const first = view.box[sp.order[0]], last = view.box[sp.order[sp.order.length - 1]];
    view.rail.setAttribute('d', `M ${STEP_RAIL} ${first.y + STUB_Y} V ${last.y + STUB_Y}`);
    for (const ln of view.lanes) ln.el.style.display = 'none';
    for (const g of view.groups) {
      const from = view.box[g.cfg.from];
      g.el.style.left = from.x + 'px';
      g.el.style.top = from.y + 'px';
    }
  }
  view.canvas.style.width = CW + 'px';
  view.canvas.style.height = CH + 'px';
  view.svg.setAttribute('viewBox', `0 0 ${CW} ${CH}`);
  view.legend.style.width = CW + 'px';
  view.legend.style.paddingLeft = (mode === 'wide' ? 16 : STEP_PAD_L) + 'px';
  return changed;
}

/* ---------- 图标内嵌（lucide 线稿，MIT），不依赖任何 CDN ---------- */
const ICONS = {
  'sun': '<circle cx="12" cy="12" r="4"/><path d="M12 2v2"/><path d="M12 20v2"/><path d="m4.93 4.93 1.41 1.41"/><path d="m17.66 17.66 1.41 1.41"/><path d="M2 12h2"/><path d="M20 12h2"/><path d="m6.34 17.66-1.41 1.41"/><path d="m19.07 4.93-1.41 1.41"/>',
  'moon': '<path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/>',
  'play': '<polygon points="6 3 20 12 6 21 6 3"/>',
  'pause': '<rect width="4" height="16" x="6" y="4" rx="1"/><rect width="4" height="16" x="14" y="4" rx="1"/>',
  'rotate-ccw': '<path d="M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/>',
  'x': '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
  'clock': '<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>',
  'activity': '<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>',
  'eye': '<path d="M2.062 12.348a1 1 0 0 1 0-.696 10.75 10.75 0 0 1 19.876 0 1 1 0 0 1 0 .696 10.75 10.75 0 0 1-19.876 0"/><circle cx="12" cy="12" r="3"/>',
  'bell': '<path d="M10.268 21a2 2 0 0 0 3.464 0"/><path d="M3.262 15.326A1 1 0 0 0 4 17h16a1 1 0 0 0 .74-1.673C19.41 13.956 18 12.499 18 8A6 6 0 0 0 6 8c0 4.499-1.411 5.956-2.738 7.326"/>',
  'mouse-pointer-click': '<path d="m9 9 5 12 1.8-5.2L21 14Z"/><path d="M7.2 2.2 8 5.1"/><path d="m5.1 8-2.9-.8"/><path d="M14 4.1 12 6"/><path d="m6 12-1.9 2"/>',
  'timer': '<line x1="10" x2="14" y1="2" y2="2"/><line x1="12" x2="15" y1="14" y2="11"/><circle cx="12" cy="14" r="8"/>',
  'file-text': '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/><path d="M16 13H8"/><path d="M16 17H8"/><path d="M10 9H8"/>',
  'cpu': '<rect x="4" y="4" width="16" height="16" rx="2"/><rect x="9" y="9" width="6" height="6"/><path d="M9 2v2"/><path d="M15 2v2"/><path d="M9 20v2"/><path d="M15 20v2"/><path d="M2 9h2"/><path d="M2 15h2"/><path d="M20 9h2"/><path d="M20 15h2"/>',
  'database': '<ellipse cx="12" cy="5" rx="9" ry="3"/><path d="M3 5v14c0 1.66 4 3 9 3s9-1.34 9-3V5"/><path d="M3 12c0 1.66 4 3 9 3s9-1.34 9-3"/>',
  'shield-check': '<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/><path d="m9 12 2 2 4-4"/>',
  'wrench': '<path d="M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z"/>',
  'server': '<rect width="20" height="8" x="2" y="2" rx="2"/><rect width="20" height="8" x="2" y="14" rx="2"/><path d="M6 6h.01"/><path d="M6 18h.01"/>',
  'scroll-text': '<path d="M8 21h12a2 2 0 0 0 2-2v-2H10v2a2 2 0 1 1-4 0V5a2 2 0 1 0-4 0v3h4"/><path d="M19 17V5a2 2 0 0 0-2-2H4"/><path d="M15 8h-5"/><path d="M15 12h-5"/>',
  'user': '<path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>',
  'route': '<circle cx="6" cy="19" r="3"/><path d="M9 19h8.5a3.5 3.5 0 0 0 0-7h-11a3.5 3.5 0 0 1 0-7H15"/><circle cx="18" cy="5" r="3"/>',
  'candlestick-chart': '<path d="M9 5v4"/><rect width="4" height="6" x="7" y="9" rx="1"/><path d="M9 15v2"/><path d="M17 3v2"/><rect width="4" height="8" x="15" y="5" rx="1"/><path d="M17 13v3"/><path d="M3 3v18h18"/>',
  'newspaper': '<path d="M4 22h16a2 2 0 0 0 2-2V4a2 2 0 0 0-2-2H8a2 2 0 0 0-2 2v16a2 2 0 0 1-2 2Zm0 0a2 2 0 0 1-2-2v-9c0-1.1.9-2 2-2h2"/><path d="M18 14h-8"/><path d="M15 18h-5"/><path d="M10 6h8v4h-8V6Z"/>',
  'bot': '<path d="M12 8V4H8"/><rect width="16" height="12" x="4" y="8" rx="2"/><path d="M2 14h2"/><path d="M20 14h2"/><path d="M15 13v2"/><path d="M9 13v2"/>',
  'zap': '<polygon points="13 2 3 14 12 14 11 22 21 10 12 10 13 2"/>',
  'arrow-right': '<path d="M5 12h14"/><path d="m12 5 7 7-7 7"/>',
  'arrow-up-right': '<path d="M7 7h10v10"/><path d="M7 17 17 7"/>',
  'arrow-down-right': '<path d="m7 7 10 10"/><path d="M17 7v10H7"/>',
  'github': '<path d="M15 22v-4a4.8 4.8 0 0 0-1-3.5c3 0 6-2 6-5.5.08-1.25-.27-2.48-1-3.5.28-1.15.28-2.35 0-3.5 0 0-1 0-3 1.5-2.64-.5-5.36-.5-8 0C6 2 5 2 5 2c-.3 1.15-.3 2.35 0 3.5A5.403 5.403 0 0 0 4 9c0 3.5 3 5.5 6 5.5-.39.49-.68 1.05-.85 1.65-.17.6-.22 1.23-.15 1.85v4"/><path d="M9 18c-4.51 2-5-2-7-2"/>',
  'layers': '<path d="M12.83 2.18a2 2 0 0 0-1.66 0L2.6 6.08a1 1 0 0 0 0 1.83l8.58 3.91a2 2 0 0 0 1.66 0l8.58-3.9a1 1 0 0 0 0-1.83Z"/><path d="m22 17.65-9.17 4.16a2 2 0 0 1-1.66 0L2 17.65"/><path d="m22 12.65-9.17 4.16a2 2 0 0 1-1.66 0L2 12.65"/>',
  'scale': '<path d="m16 16 3-8 3 8c-.87.65-1.92 1-3 1s-2.13-.35-3-1Z"/><path d="m2 16 3-8 3 8c-.87.65-1.92 1-3 1s-2.13-.35-3-1Z"/><path d="M7 21h10"/><path d="M12 3v18"/><path d="M3 7h2c2 0 5-1 7-2 2 1 5 2 7 2h2"/>',
  'trending-up': '<polyline points="22 7 13.5 15.5 8.5 10.5 2 17"/><polyline points="16 7 22 7 22 13"/>',
  'key': '<path d="m15.5 7.5 2.3 2.3a1 1 0 0 0 1.4 0l2.1-2.1a1 1 0 0 0 0-1.4L19 4"/><path d="m21 2-9.6 9.6"/><circle cx="7.5" cy="15.5" r="5.5"/>',
  'notebook-pen': '<path d="M13.4 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-7.4"/><path d="M2 6h4"/><path d="M2 10h4"/><path d="M2 14h4"/><path d="M2 18h4"/><path d="M21.4 4.6a2 2 0 0 0-2.8 0L12 11.2V14h2.8l6.6-6.6a2 2 0 0 0 0-2.8Z"/>',
  'clipboard-list': '<rect width="8" height="4" x="8" y="2" rx="1" ry="1"/><path d="M16 4h2a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h2"/><path d="M12 11h4"/><path d="M12 16h4"/><path d="M8 11h.01"/><path d="M8 16h.01"/>',
  'chevron-down': '<path d="m6 9 6 6 6-6"/>',
  'chevron-up': '<path d="m18 15-6-6-6 6"/>',
  'wallet': '<path d="M19 7V4a1 1 0 0 0-1-1H5a2 2 0 0 0 0 4h15a1 1 0 0 1 1 1v4h-3a2 2 0 0 0 0 4h3a1 1 0 0 0 1-1v-2a1 1 0 0 0-1-1"/><path d="M3 5v14a2 2 0 0 0 2 2h15a1 1 0 0 0 1-1v-4"/>',
  'smartphone': '<rect width="14" height="20" x="5" y="2" rx="2" ry="2"/><path d="M12 18h.01"/>',
  'flask-conical': '<path d="M14 2v6a2 2 0 0 0 .245.96l5.51 10.08A2 2 0 0 1 18 22H6a2 2 0 0 1-1.755-2.96l5.51-10.08A2 2 0 0 0 10 8V2"/><path d="M6.453 15h11.094"/><path d="M8.5 2h7"/>',
  'line-chart': '<path d="M3 3v18h18"/><path d="m19 9-5 5-4-4-3 3"/>',
  'message-square': '<path d="M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z"/>',
  'globe': '<circle cx="12" cy="12" r="10"/><path d="M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20"/><path d="M2 12h20"/>',
  'mouse': '<rect x="5" y="2" width="14" height="20" rx="7"/><path d="M12 6v4"/>',
  'chevrons-down': '<path d="m7 6 5 5 5-5"/><path d="m7 13 5 5 5-5"/>',
  'chevron-right': '<path d="m9 18 6-6-6-6"/>',
  'percent': '<line x1="19" x2="5" y1="5" y2="19"/><circle cx="6.5" cy="6.5" r="2.5"/><circle cx="17.5" cy="17.5" r="2.5"/>',
  'landmark': '<line x1="3" x2="21" y1="22" y2="22"/><line x1="6" x2="6" y1="18" y2="11"/><line x1="10" x2="10" y1="18" y2="11"/><line x1="14" x2="14" y1="18" y2="11"/><line x1="18" x2="18" y1="18" y2="11"/><polygon points="12 2 20 7 4 7"/>',
  'bitcoin': '<path d="M11.767 19.089c4.924.868 6.14-6.025 1.216-6.894m-1.216 6.894L5.86 18.047m5.908 1.042-.347 1.97m1.563-8.864c4.924.869 6.14-6.025 1.215-6.893m-1.215 6.893-3.94-.694m5.155-6.2L8.29 4.26m5.908 1.042.348-1.97M7.48 20.364l3.126-17.727"/>',
  'gem': '<path d="M6 3h12l4 6-10 13L2 9Z"/><path d="M11 3 8 9l4 13 4-13-3-6"/><path d="M2 9h20"/>',
  'chevrons-up': '<path d="m17 11-5-5-5 5"/><path d="m17 18-5-5-5 5"/>',
  'languages': '<path d="m5 8 6 6"/><path d="m4 14 6-6 2-3"/><path d="M2 5h12"/><path d="M7 2h1"/><path d="m22 22-5-10-5 10"/><path d="M14 18h6"/>',
  'trending-down': '<path d="M16 17h6v-6"/><path d="m22 17-8.5-8.5-5 5L2 7"/>',
  'split': '<path d="M16 3h5v5"/><path d="M8 3H3v5"/><path d="M12 22v-8.3a4 4 0 0 0-1.172-2.872L3 3"/><path d="m15 9 6-6"/>',
  'book-marked': '<path d="M10 2v8l3-3 3 3V2"/><path d="M4 19.5v-15A2.5 2.5 0 0 1 6.5 2H19a1 1 0 0 1 1 1v18a1 1 0 0 1-1 1H6.5a1 1 0 0 1 0-5H20"/>',
  'repeat': '<path d="m17 2 4 4-4 4"/><path d="M3 11v-1a4 4 0 0 1 4-4h14"/><path d="m7 22-4-4 4-4"/><path d="M21 13v1a4 4 0 0 1-4 4H3"/>'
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

/* ---------- 动画引擎 ---------- */
class Abort extends Error { }
class Runner {
  constructor(view, script, scenes) {
    this.v = view; this.script = script; this.scenes = scenes;
    this.pinned = null;   // 钉住的场景序号，null=轮播
    this.speed = 1; this.paused = false; this.runId = 0; this.userPaused = false;
    this._st = 'run';
    this.clock = 8 * 3600 * 1000; // 08:00:00 起步的假钟
  }
  chk(id) { if (id !== this.runId) throw new Abort(); }
  async sleep(ms) {
    const id = this.runId, end = performance.now() + ms / this.speed;
    while (performance.now() < end || this.paused) {
      this.chk(id);
      await new Promise(r => setTimeout(r, 40));
      if (this.paused) continue;
    }
    this.chk(id);
  }
  node(nid) { return this.v.nodes[nid]; }
  on(nid) { this.node(nid).classList.add('on'); this.node(nid).classList.remove('done', 'err', 'hold'); }
  done(nid) { this.node(nid).classList.remove('on', 'err', 'hold'); this.node(nid).classList.add('done'); }
  err(nid) { this.node(nid).classList.add('err'); }
  clearErr(nid) { this.node(nid).classList.remove('err'); }
  hold(nid) { this.node(nid).classList.remove('on', 'done'); this.node(nid).classList.add('hold'); }
  row(nid, rid, cls = 'hit', keep = false) {
    const r = this.node(nid).querySelector(`[data-row="${rid}"]`);
    r.classList.add(cls);
    if (!keep) setTimeout(() => r.classList.remove(cls), 1100 / this.speed);
  }
  ledOk(nid, rid) { this.node(nid).querySelector(`[data-row="${rid}"]`).classList.add('ok'); }
  clearRows(nid) { this.node(nid).querySelectorAll('.nrow').forEach(r => r.classList.remove('hit', 'ok', 'bad')); }
  chip(nid, cid, cls = 'hit') { this.node(nid).querySelector(`[data-chip="${cid}"]`).classList.add(cls); }
  count(nid, val) { this.node(nid).querySelector('[data-c]').textContent = val; }
  /* 改行字 / 计数上限：原文记在 data-orig 上，reset 时换回去 */
  swap(e, s) { if (e.dataset.orig == null) e.dataset.orig = e.textContent; e.textContent = s; }
  text(nid, rid, msg) { this.swap(this.node(nid).querySelector(`[data-row="${rid}"] span`), T(msg)); this.row(nid, rid, 'hit', true); }
  max(nid, v) { this.swap(this.node(nid).querySelector('[data-cm]'), v); }
  /* 假钟拨到这一幕的时刻 */
  at(hms) { const [h, m, s] = hms.split(':').map(Number); this.clock = ((h * 60 + m) * 60 + s) * 1000; }
  status(k) { this._st = k; this.paint(); }
  paint() {
    const k = this.userPaused ? 'paused' : this._st;
    this.v.lamp.dataset.st = k;
    this.v.status.textContent = T(UI.st[k]);
  }
  log(tag, msg, cls) {
    this.clock += 300 + Math.random() * 1500; // 假钟随手走
    const d = new Date(this.clock);
    const tt = `${String(d.getUTCHours()).padStart(2, '0')}:${String(d.getUTCMinutes()).padStart(2, '0')}:${String(d.getUTCSeconds()).padStart(2, '0')}`;
    const line = el('div', 'tline' + (cls ? ' ' + cls : ''), `<span class="tt">${tt}</span><span class="tg">${tag}</span><span class="tm">${esc(T(msg))}</span>`);
    this.v.tlines.appendChild(line);
    const kids = this.v.tlines.children;
    while (kids.length > 6) kids[0].remove();
    for (let i = 0; i < kids.length - 4; i++) kids[i].classList.add('dim');
  }
  pulse(eid, opts = {}) {
    const path = this.v.paths[eid];
    const id = this.runId;
    path.classList.add('on');
    this.v.svg.insertBefore(path, this.v.pulses);   // 点亮的那条挪到最上面，不被并行的线盖住
    const len = path.getTotalLength();
    const r = opts.r || 3.5;
    const g = document.createElementNS(SVGNS, 'g');
    g.setAttribute('class', 'pulse' + (opts.cls ? ' ' + opts.cls : ''));
    g.innerHTML = `<circle class="halo" r="${r * 2}"/><circle r="${r}"/>`;
    const at = k => { const p = path.getPointAtLength((opts.reverse ? 1 - k : k) * len); g.setAttribute('transform', `translate(${p.x} ${p.y})`); };
    at(0);
    this.v.pulses.appendChild(g);
    const dur = (opts.dur || 650) / this.speed;
    return new Promise((res, rej) => {
      let elapsed = 0, last = null;
      const step = ts => {
        // 被新一轮打断：和 sleep 一样抛 Abort，旧剧本停在这一步
        if (id !== this.runId) { g.remove(); path.classList.remove('on'); return rej(new Abort()); }
        if (this.paused) { last = null; return requestAnimationFrame(step); }
        if (last == null) last = ts;
        elapsed += ts - last; last = ts;
        const k = Math.min(elapsed / dur, 1);
        at(k);
        if (k < 1) requestAnimationFrame(step);
        else { g.remove(); if (!opts.hold) setTimeout(() => { if (id === this.runId) path.classList.remove('on'); }, 350); res(); }
      };
      requestAnimationFrame(step);
    });
  }
  /* 发出去不等它走完的脉冲（回复流式回传那条线）：被打断就算了 */
  blip(eid, opts) { this.pulse(eid, opts).catch(e => { if (!(e instanceof Abort)) throw e; }); }
  async type(nid, idx, msg) {
    const target = this.node(nid).querySelectorAll('.sline')[idx];
    const text = T(msg);
    for (let i = 1; i <= text.length; i++) {
      target.textContent = text.slice(0, i);
      await this.sleep(26);
    }
  }
  clearStream(nid) { this.node(nid).querySelectorAll('.sline').forEach(s => s.textContent = ''); }
  hitl(showing) { this.node('hitl').classList.toggle('show', showing); }
  hitlPress() {
    const b = this.node('hitl').querySelector('[data-ok]');
    b.classList.add('pressed'); setTimeout(() => b.classList.remove('pressed'), 900 / this.speed);
  }
  reset() {
    const v = this.v;
    Object.values(v.nodes).forEach(n => n.classList.remove('on', 'done', 'err', 'hold', 'show'));
    v.panel.querySelectorAll('.nrow').forEach(r => r.classList.remove('hit', 'ok', 'bad'));
    v.panel.querySelectorAll('.nchip').forEach(c => c.classList.remove('hit', 'busy'));
    v.panel.querySelectorAll('[data-c]').forEach(b => b.textContent = '0');
    v.panel.querySelectorAll('.sline').forEach(s => s.textContent = '');
    v.panel.querySelectorAll('[data-orig]').forEach(e => { e.textContent = e.dataset.orig; delete e.dataset.orig; });
    Object.values(v.paths).forEach(p => p.classList.remove('on'));
    v.pulses.replaceChildren();
    v.tlines.replaceChildren();
  }
  async run() {
    const id = ++this.runId;
    this.reset();
    let cycle = 0;
    try {
      while (true) {
        this.chk(id);
        const scene = this.pinned ?? (cycle++ % this.scenes.length);
        if (this.onScene) this.onScene(scene);
        this.status('run');
        await this.script(this, scene);
        this.status('sleep');
        await this.sleep(2600);
        this.reset();
      }
    } catch (e) { if (!(e instanceof Abort)) throw e; }
  }
  stop() { this.runId++; }
}

/* ---------- 剧本：trader 六个场景轮播（时刻和数字对着看板上 kestrel 的示例） ---------- */
const TR_SCENES = [
  { zh: 'A · 例行唤醒 → 开仓', en: 'A · routine wake → open' },
  { zh: 'B · 盯盘命中 → 单币轮', en: 'B · watch hit → one-symbol round' },
  { zh: 'C · 波动警报 → 失效退出', en: 'C · alert → invalidation exit' },
  { zh: 'D · 例行 → 观望布防', en: 'D · routine → wait and arm' },
  { zh: 'E · 立即复盘 → 单笔复盘', en: 'E · review now → debrief' },
  { zh: 'F · 08:00 统一复盘 → 账本', en: 'F · 08:00 unified review → ledger' }
];
const TR_SCOPE = {
  book: { zh: '本轮 · 整盘', en: 'scope · whole book' },
  ETH: { zh: '本轮 · 只处理 ETH', en: 'scope · ETH only' },
  SOL: { zh: '本轮 · 只处理 SOL', en: 'scope · SOL only' }
};

/* 准入分发：时段、分发、预算三道放行，再点亮交给的那一轮；from 是叫醒它的那个节点 */
async function trRoute(c, from, round, msg) {
  c.on('sched');
  for (const r of ['window', 'route', 'budget']) { c.ledOk('sched', r); await c.sleep(260); }
  c.chip('sched', round);
  c.log('SCHED', msg);
  await c.sleep(500);
  c.done(from);
  await c.pulse('sch-asm');
  c.done('sched');
}

/* 拼提示词：系统提示词三块所有轮共用，开场白按唤醒种类亮 */
async function trPrompt(c, round, opening, msg) {
  c.on('asm');
  for (const ch of ['c1', 'c2', 'c3', ...opening]) { c.chip('asm', ch); await c.sleep(110); }
  c.log('PROMPT', msg);
  await c.sleep(500);
  await c.pulse('asm-ag');
  c.done('asm'); c.on('agent');
  c.text('agent', 'scope', TR_SCOPE[round]);
  c.count('agent', 1);
}

/* 整盘轮第二段：承诺处置完才追加整盘事实，多给一次收尾 */
async function trStage2(c, msg) {
  c.on('asm'); c.chip('asm', 'o3');
  c.max('agent', 13);
  c.log('PROMPT', msg);
  await c.sleep(400);
  await c.pulse('asm-ag');
  c.done('asm');
}

/* 数据工具一来一回：n 是发出这批调用的那次模型调用，同批几条一起亮 */
async function trData(c, n, rows, msgs) {
  c.count('agent', n);
  await c.pulse('ag-data'); c.on('data');
  for (const r of rows) c.row('data', r);
  for (const m of msgs) c.log('TOOL', m);
  await c.pulse('ag-data', { reverse: true, cls: 'dim' });
  await c.sleep(300);
}

/* 落决策行 */
async function trDecide(c, rows, msg) {
  await c.pulse('ag-dec', { dur: 800 });
  c.done('agent'); c.on('dec');
  for (const r of rows) c.row('dec', r, 'hit', true);
  c.log('DB', msg, 'good');
  await c.sleep(1100);
  c.done('dec');
}

async function traderScript(c, scene) {
  if (scene === 0) {
    // 09/01 21:00 整盘轮：第一段处置上一轮的等待行，第二段看整盘开仓
    c.at('21:00:02');
    c.on('clock');
    c.log('CLOCK', { zh: '1h 边界 21:00 · 例行唤醒', en: '1h boundary 21:00 · routine wake' });
    await c.sleep(600);
    await c.pulse('ck-sch');
    await trRoute(c, 'clock', 'book', { zh: '时段内 ✓ · 没有整盘轮在跑 → 起一轮整盘轮 · 预算 900s', en: 'inside the window ✓ · no book round running → start one · budget 900s' });
    await trPrompt(c, 'book', ['o1', 'o2', 'o6'], { zh: '开场白第一段只念承诺：上一轮的等待行「ETH 反弹到 3,140–3,160 且资金费仍为负，再考虑做空」', en: 'opening part one reads only its commitments: last round’s waiting line “a bounce into 3,140–3,160 with funding still negative, then consider shorting ETH”' });
    c.log('REACT', { zh: '模型调用 1/12 · 第一段：先处置自己留下的承诺', en: 'model call 1/12 · part one: deal with its own commitments' });
    await c.sleep(700);
    await trData(c, 1, ['klines', 'fund'], [
      { zh: 'klines ETHUSDT 1h · 反弹到 3,158，没过前高 3,160', en: 'klines ETHUSDT 1h · bounced to 3,158, under the 3,160 high' },
      { zh: 'funding_history · 连续 3 期为负', en: 'funding_history · negative 3 periods straight' }
    ]);
    c.count('agent', 2);
    c.log('REACT', { zh: '等的条件出现了 · 第一段答完', en: 'what it was waiting for showed up · part one answered' });
    await c.sleep(600);
    await trStage2(c, { zh: '追加第二段：各币开高低收 · 行情快照 · 财经日历 · 论点战绩 · 最近轨迹', en: 'part two appended: each symbol’s OHLC · snapshot · econ calendar · play stats · recent rounds' });
    await trData(c, 3, ['snap', 'depth'], [
      { zh: 'market_snapshot · 资金费 −0.018%，空头拥挤', en: 'market_snapshot · funding −0.018%, shorts crowded' },
      { zh: 'orderbook_depth · 25bp 内卖压 2.1×', en: 'orderbook_depth · asks 2.1× bids within 25bp' }
    ]);
    c.done('data');
    // 开仓：先被拒，改了再过
    c.count('agent', 4);
    await c.pulse('ag-guard'); c.on('guard');
    await c.sleep(400);
    c.err('guard'); c.row('guard', 'veto', 'bad');
    c.log('GUARD', { zh: '拒绝：杠杆 25x 超出主人区间 3–10x · 拒因原样回给模型，附上能用的数量区间', en: 'rejected: 25x is outside the owner’s 3–10x · the reason goes back verbatim with the allowed size range' }, 'bad');
    await c.pulse('ag-guard', { reverse: true, cls: 'bad' });
    await c.sleep(800);
    c.clearErr('guard');
    c.count('agent', 5);
    await c.pulse('ag-guard');
    c.row('guard', 'spec');
    c.log('GUARD', { zh: '改 8x 重试 · 校验通过', en: 'retried at 8x · passed' }, 'good');
    await c.pulse('guard-trade'); c.on('trade'); c.row('trade', 'open');
    await c.pulse('trade-sim'); c.on('sim');
    c.log('SIM', { zh: 'open_position ETHUSDT 空 8x · 2.4 ETH 成交 3,142.50 · 止损 3,260 · 止盈 2,990', en: 'open_position ETHUSDT short 8x · 2.4 ETH filled at 3,142.50 · SL 3,260 · TP 2,990' });
    await c.pulse('trade-sim', { reverse: true, cls: 'dim' });
    c.log('PLAN', { zh: '计划随开仓落库：PULLBACK · 数据引用 · 失效条件「1h 收盘站上 3,208」· 行情判断与目标依据', en: 'plan stored with the open: PULLBACK · citation · invalidation “1h close above 3,208” · market read and target basis' });
    await c.sleep(600);
    // 同一批：BTC 限价单 + ETH 盯盘，批里有动作工具就整批串行
    c.count('agent', 6);
    await c.pulse('ag-guard');
    c.row('guard', 'spec');
    c.log('GUARD', { zh: 'BTC 限价离现价 0.6% ≤ 5% ✓ · ETH 盯盘条件 ✓', en: 'BTC limit 0.6% from mark ≤ 5% ✓ · ETH watch ✓' }, 'good');
    c.done('guard');
    await c.pulse('guard-trade'); c.row('trade', 'open');
    await c.pulse('trade-sim');
    c.log('SIM', { zh: 'open_position BTCUSDT 限价多 5x · 0.06 BTC 挂在 78,420 · 止损 77,800 · 止盈 81,200', en: 'open_position BTCUSDT limit long 5x · 0.06 BTC resting at 78,420 · SL 77,800 · TP 81,200' });
    await c.pulse('trade-sim', { reverse: true, cls: 'dim' });
    c.done('sim');
    c.row('trade', 'watch');
    c.log('TOOL', { zh: 'set_watch ETHUSDT · 15m 收盘跌破 3,080 · 备注「跌破就收紧止损锁利润」', en: 'set_watch ETHUSDT · 15m close under 3,080 · note “if it breaks, tighten the stop to lock profit”' });
    c.done('trade');
    await c.sleep(600);
    c.count('agent', 7);
    c.log('REACT', { zh: '模型调用 7/13 · [本轮结论] 总评 + ETH、BTC 两段 · SOL 没变化不写', en: 'model call 7/13 · [Conclusion] overview + ETH and BTC · SOL unchanged, left out' });
    await c.sleep(800);
    await trDecide(c, ['full', 'seg', 'plan2'], { zh: '决策行公开「例行 · 1h」· 两份计划落 ai_trader_plan', en: 'decision row published “Routine · 1h” · two plans stored in ai_trader_plan' });

  } else if (scene === 1) {
    // 09/02 09:40 盯盘命中：只处理 ETH 的单币轮，动作在前
    c.at('09:40:01');
    c.on('watch'); c.row('watch', 'close', 'hit', true);
    c.log('WATCH', { zh: '盯盘命中：ETH 5m 收盘 3,076 跌破 3,080 · 备注「跌破就收紧止损锁利润」', en: 'watch hit: ETH 5m closed at 3,076, under 3,080 · note “if it breaks, tighten the stop to lock profit”' }, 'warn');
    await c.sleep(800);
    await c.pulse('wt-sch');
    await trRoute(c, 'watch', 'ETH', { zh: '时段内 ✓ · ETH 没有在跑的单币轮，也没有整盘轮可插 → 新起一轮只处理 ETH · 预算 900s', en: 'inside the window ✓ · no ETH round and no book round to join → start an ETH-only round · budget 900s' });
    await trPrompt(c, 'ETH', ['o1', 'o4', 'o5', 'o6'], { zh: '开场白：命中哪条 + 当时的备注 · 只带 ETH 的事实 · 账户概况只给数字 · 一行 BTC 大盘参考', en: 'opening: which watch fired + its note · ETH facts only · a numbers-only account summary · one BTC reference line' });
    c.log('REACT', { zh: '模型调用 1/12 · 动作在前，先求证是不是插针', en: 'model call 1/12 · act first, but check it isn’t a wick' });
    await c.sleep(600);
    await trData(c, 1, ['klines', 'depth'], [
      { zh: 'klines ETHUSDT 5m · 09:35 那根实打实收在 3,076，不是插针', en: 'klines ETHUSDT 5m · the 09:35 candle really closed at 3,076, not a wick' },
      { zh: 'orderbook_depth · 25bp 内卖压 1.8×', en: 'orderbook_depth · asks 1.8× bids within 25bp' }
    ]);
    c.done('data');
    // 移止损不过 TradeGuard，只许收紧在工具里判
    c.count('agent', 2);
    await c.pulse('ag-trade'); c.on('trade'); c.row('trade', 'sl');
    await c.pulse('trade-sim'); c.on('sim');
    c.log('SIM', { zh: 'set_stop_loss ETHUSDT 3,208 → 3,120 · 账户闸排队 ✓ · 账户没变 ✓ · 只许收紧 ✓', en: 'set_stop_loss ETHUSDT 3,208 → 3,120 · account gate ✓ · account unchanged ✓ · tighten only ✓' });
    await c.pulse('trade-sim', { reverse: true, cls: 'dim' });
    c.done('sim');
    await c.pulse('ag-guard'); c.on('guard');
    c.log('GUARD', { zh: '盯盘条件校验 · 每路 ≤1 条 · 触及价位没被现价越过 ✓', en: 'watch check · ≤1 per direction · touch level not already crossed ✓' }, 'good');
    c.done('guard');
    await c.pulse('guard-trade'); c.row('trade', 'watch');
    c.log('TOOL', { zh: 'set_watch ETHUSDT · 15m 收盘站回 3,080 · 跌到 3,010（预案：平掉一半再叫醒）', en: 'set_watch ETHUSDT · 15m close back above 3,080 · touch 3,010 (standing order: close half, then wake)' });
    c.done('trade');
    await c.sleep(600);
    c.count('agent', 3);
    c.log('REACT', { zh: '模型调用 3/12 · 结论只写 [ETHUSDT] 一段，不写总评', en: 'model call 3/12 · the conclusion has only [ETHUSDT], no overview' });
    await c.sleep(700);
    await trDecide(c, ['full', 'seg'], { zh: '决策行公开「盯盘触发 · 只处理 ETH」', en: 'decision row published “Watch hit · ETH only”' });

  } else if (scene === 2) {
    // 波动警报：ETH 那一轮还在跑，SOL 并行另起一轮，失效条件触发就走
    c.at('14:05:12');
    c.on('sentinel'); c.row('sentinel', 'amp', 'hit', true); c.row('sentinel', 'hold', 'hit', true);
    c.log('SENTRY', { zh: 'SOL 5min 振幅 2.6% 超「基准 × 灵敏度」· 持有 SOL 多单 → 警报', en: 'SOL 5-min range 2.6% beats threshold × sensitivity · holds a SOL long → alert' }, 'warn');
    await c.sleep(700);
    await c.pulse('sn-sch');
    c.chip('sched', 'ETH', 'busy');
    await trRoute(c, 'sentinel', 'SOL', { zh: 'ETH 那一轮还在跑，不归它管 · SOL 没有在跑的轮 → 并行新起一轮只处理 SOL', en: 'the ETH round is still running and isn’t its round · nothing on SOL → start a SOL-only round alongside' });
    await trPrompt(c, 'SOL', ['o1', 'o4', 'o5', 'o6'], { zh: '开场白：剧烈波动 + SOL 的事实 + 账户概况 · 动作在前', en: 'opening: sharp move + SOL facts + account summary · act first' });
    c.log('REACT', { zh: '模型调用 1/12 · 先对计划写的失效条件「15m 收盘跌破 181.0」', en: 'model call 1/12 · check the plan’s invalidation “15m close under 181.0” first' });
    await c.sleep(700);
    await trData(c, 1, ['klines'], [{ zh: 'klines SOLUSDT 15m · 已收盘 180.40，跌破失效位 181.0', en: 'klines SOLUSDT 15m · closed at 180.40, under the 181.0 invalidation' }]);
    c.done('data');
    c.count('agent', 2);
    c.log('REACT', { zh: '失效条件触发 → 平仓', en: 'invalidation hit → close' }, 'warn');
    await c.sleep(600);
    // 平仓不过 TradeGuard，它只卡开仓和盯盘
    await c.pulse('ag-trade'); c.on('trade'); c.row('trade', 'close');
    c.log('TOOL', { zh: '账户闸：ETH 那一轮正在改止损 → 排在它后面', en: 'account gate: the ETH round is moving its stop → queued behind it' }, 'dim');
    await c.sleep(700);
    await c.pulse('trade-sim'); c.on('sim');
    c.log('SIM', { zh: 'close_position SOLUSDT 全平 · 理由：失效条件触发 · 已实现 −52.30', en: 'close_position SOLUSDT flat · reason: invalidation hit · realized −52.30' });
    await c.pulse('trade-sim', { reverse: true, cls: 'dim' });
    c.done('sim'); c.done('trade');
    await c.sleep(500);
    c.count('agent', 3);
    c.log('REACT', { zh: '模型调用 3/12 · 结论只写 [SOLUSDT]', en: 'model call 3/12 · the conclusion has only [SOLUSDT]' });
    await c.sleep(600);
    await trDecide(c, ['full', 'seg', 'plan2'], { zh: '决策行公开「剧烈波动 · 只处理 SOL」· 计划归档，是单笔复盘的原料', en: 'decision row published “Sharp move · SOL only” · plan archived as debrief material' });

  } else if (scene === 3) {
    // 09/02 10:00 整盘轮：多数唤醒长这样——处置承诺、看一圈、把要等的布成盯盘
    c.at('10:00:03');
    c.on('clock');
    c.log('CLOCK', { zh: '1h 边界 10:00 · 例行唤醒', en: '1h boundary 10:00 · routine wake' });
    await c.sleep(600);
    await c.pulse('ck-sch');
    await trRoute(c, 'clock', 'book', { zh: '时段内 ✓ · 没有整盘轮在跑 → 起一轮整盘轮（有单币轮在跑也照样起）', en: 'inside the window ✓ · no book round running → start one (single-symbol rounds don’t stop it)' });
    await trPrompt(c, 'book', ['o1', 'o2', 'o6'], { zh: '第一段只念承诺：ETH 空单的失效条件 · BTC 限价单 · 两条 ETH 盯盘离现价多远 · 上一轮的等待行', en: 'part one reads only its commitments: the ETH short’s invalidation · the BTC limit · how far the two ETH watches are · last round’s waiting lines' });
    c.log('REACT', { zh: '模型调用 1/12 · 逐条处置：ETH 没触失效，BTC 限价还没成交 → 先不动', en: 'model call 1/12 · one by one: ETH invalidation not hit, BTC limit unfilled → no change' });
    await c.sleep(1000);
    await trStage2(c, { zh: '追加第二段：各币开高低收 · 快照 · 财经日历（今晚 20:30 有美国数据）· 战绩 · 轨迹', en: 'part two appended: each symbol’s OHLC · snapshot · econ calendar (US data at 20:30 tonight) · play stats · recent rounds' });
    await trData(c, 2, ['klines', 'ind', 'snap'], [
      { zh: 'klines BTCUSDT 4h · 还在通道下沿 77,800 上方', en: 'klines BTCUSDT 4h · still above the 77,800 channel floor' },
      { zh: 'indicators · ATR 收缩，没有新信号', en: 'indicators · ATR contracting, no new signal' },
      { zh: 'market_snapshot · BTC 资金费 +0.006%', en: 'market_snapshot · BTC funding +0.006%' }
    ]);
    c.done('data');
    c.count('agent', 3);
    await c.pulse('ag-guard'); c.on('guard');
    c.log('GUARD', { zh: '盯盘条件校验 ✓', en: 'watch check ✓' }, 'good');
    c.done('guard');
    await c.pulse('guard-trade'); c.on('trade'); c.row('trade', 'watch');
    c.log('TOOL', { zh: 'set_watch BTCUSDT · 4h 收盘跌破 77,800（撤限价单）· 到 20:25（数据公布前复查挂单）', en: 'set_watch BTCUSDT · 4h close under 77,800 (cancel the limit) · at 20:25 (review the order before the data)' });
    c.done('trade');
    await c.sleep(600);
    c.count('agent', 4);
    c.log('REACT', { zh: '模型调用 4/13 · 结论只写有变化的 [BTCUSDT] + 总评 · ETH、SOL 由代码带上它们上一段', en: 'model call 4/13 · only [BTCUSDT] changed, plus the overview · code carries ETH and SOL over from their last sections' });
    await c.sleep(800);
    await trDecide(c, ['full', 'seg'], { zh: '观望 · 要等的布成了盯盘 · 决策行公开「例行 · 1h」', en: 'waiting · what it waits for is armed as watches · decision row published “Routine · 1h”' });
    c.log('SCHED', { zh: '多数唤醒长这样：复查 → 布防 → 等', en: 'most wakes look like this: re-check → arm → wait' }, 'dim');

  } else if (scene === 4) {
    // 09/02 09:20 单笔复盘 BTC 多 1187：主人在交易卡上提前点的
    c.at('09:20:00');
    c.on('dec'); c.row('dec', 'plan2', 'hit', true);
    c.log('CARD', { zh: '主人在交易卡上点「立即复盘」· BTCUSDT 多 1187 · 平仓后 13 小时（不点就等满 24 小时自动做）', en: 'the owner hits “Debrief now” on the trade card · BTCUSDT long 1187 · 13h after the close (otherwise it runs at 24h)' });
    await c.sleep(900);
    c.log('SLOT', { zh: '复盘位空着 → 拿到 · 不占唤醒位，ETH 照样能被叫醒', en: 'the review slot is free → taken · no wake slot used, ETH can still be woken' });
    await c.sleep(700);
    await c.pulse('dec-deb', { dur: 900 });
    c.done('dec'); c.on('debrief'); c.count('debrief', 1);
    c.log('DEBRIEF', { zh: '素材代码备好：这一笔的事实表 · 开仓那轮到平仓后第一轮的各轮决策（全给）· 账本现役条目', en: 'material prepared by code: the trade’s fact sheet · every round from the entry to the first after the close (in full) · live ledger entries' });
    await c.sleep(1000);
    c.count('debrief', 2); c.chip('debrief', 'rd');
    c.log('TOOL', { zh: 'round_detail 09/01 19:00 那轮 · 写的是「再看一根」', en: 'round_detail 09/01 19:00 · it wrote “one more candle”' });
    await c.sleep(900);
    c.count('debrief', 3); c.chip('debrief', 'kl');
    c.log('TOOL', { zh: 'klines BTCUSDT 1h · endTime 09/01 20:00 · 19:00 收 78,870，已跌破失效位 78,900', en: 'klines BTCUSDT 1h · endTime 09/01 20:00 · the 19:00 close at 78,870 was already under the 78,900 invalidation' });
    await c.sleep(900);
    c.count('debrief', 4); c.chip('debrief', 'na');
    c.log('TOOL', { zh: 'news_archive 09/01 18:00–20:00 · 没有相关快讯', en: 'news_archive 09/01 18:00–20:00 · nothing relevant' });
    await c.sleep(800);
    c.count('debrief', 6);
    await c.type('debrief', 0, { zh: '【单笔复盘】失效条件触发后多拿了一根才平', en: '[DEBRIEF] held one candle past the invalidation' });
    await c.type('debrief', 1, { zh: '【归类】#3 破 1187', en: '[SORTING] #3 BROKEN 1187' });
    c.log('DB', { zh: 'DEBRIEF 行公开「单笔复盘 · BTCUSDT 多」· 只判这一笔，不碰账本', en: 'DEBRIEF row published “Debrief · BTCUSDT long” · this trade only, ledger untouched' }, 'good');
    await c.sleep(900);
    await c.pulse('deb-rev', { cls: 'dim', dur: 900 });
    c.done('debrief'); c.hold('review');
    c.log('REVIEW', { zh: '归类行等统一复盘来收：窗口盖住它平仓那一刻的那一篇（09/03 08:00）', en: 'the sorting rows wait for the unified review whose window covers the close (09/03 08:00)' }, 'warn');
    await c.sleep(1500);

  } else {
    // 09/02 08:00：统一复盘和例行唤醒同一刻，各走各的位子
    c.at('08:00:00');
    c.on('clock');
    c.log('CLOCK', { zh: '日线边界 08:00（新加坡）· 统一复盘和例行唤醒同一刻', en: 'daily boundary 08:00 (Singapore) · unified review and routine wake at once' });
    await c.sleep(700);
    await Promise.all([
      (async () => {
        await c.pulse('ck-sch');
        c.on('sched'); c.chip('sched', 'book');
        c.log('SCHED', { zh: '例行照常起整盘轮 · 复盘不挡唤醒（这一轮 HOLD）', en: 'the routine starts its book round as usual · reviews never block it (this one HOLDs)' }, 'dim');
        await c.sleep(900);
        c.done('clock'); c.done('sched');
      })(),
      (async () => {
        c.on('review'); c.row('review', 'u1', 'hit', true);
        c.log('REVIEW', { zh: '素材代码算齐：战绩表 · 论点战绩 · 本批单子（做完单笔复盘的，代码不分组）· 本期行情 · 盯盘布防 · 账本', en: 'material gathered by code: scorecard · play stats · the batch (debriefed trades, not grouped by code) · market · watches · ledger' });
        await c.sleep(1000);
      })()
    ]);
    c.row('review', 'u2', 'hit', true);
    c.log('REVIEW', { zh: '单次调用 · 无工具 · 不是 agent', en: 'one call · no tools · not an agent' });
    await c.sleep(600);
    await c.type('review', 0, { zh: '【本期复盘】分组：反弹停在前高下方再进空 ｜ 1184、1186', en: '[REVIEW] Group: short only once the bounce stalls under the prior high | 1184, 1186' });
    await c.type('review', 1, { zh: '【经验更新】新增 PULLBACK 入场条件 机会型', en: '[LEDGER UPDATES] ADD PULLBACK ENTRY OPPORTUNITY' });
    await c.sleep(500);
    await c.pulse('rev-led');
    c.done('review'); c.on('ledger');
    c.row('ledger', 'l1', 'hit', true); c.row('ledger', 'l2', 'hit', true);
    c.log('LEDGER', { zh: '合并各笔单笔复盘的【归类】· 按名下单子记钱、笔数、平仓日', en: 'merges every debrief’s [SORTING] rows · books money, trades and close days per entry' });
    await c.sleep(1000);
    c.row('ledger', 'l3', 'hit', true);
    c.log('LEDGER', { zh: '#5 转为规律（当前段名下 5 笔，3 个平仓日，合计 +968.40）', en: '#5 promoted to a rule (5 trades in the current stretch, 3 close days, net +968.40)' }, 'good');
    await c.sleep(1000);
    c.row('ledger', 'l4', 'hit', true);
    c.log('LEDGER', { zh: 'memory 重渲染：只放规律和破满 2 笔的执行缺口', en: 'memory re-rendered: only rules and execution gaps broken twice or more' });
    await c.sleep(600);
    await c.pulse('led-asm', { dur: 1100 });
    c.done('ledger'); c.on('asm'); c.chip('asm', 'c2');
    c.log('PROMPT', { zh: '下一轮唤醒的系统提示词带上新账本', en: 'the next wake’s system prompt carries the new ledger' }, 'good');
    await c.sleep(1200);
    c.done('asm');
  }
}

/* ---------- 剧本：chat 三个场景轮播 ---------- */
const CH_SCENES = [
  { zh: 'A · 完整一轮：取数 → HITL → 深研判转后台 → 唤醒补答', en: 'A · full turn: tools → HITL → deep analysis in background → follow-up' },
  { zh: 'B · 派子 agent：researcher ∥ analyst → 报告回灌 → 补充回答', en: 'B · delegate: researcher ∥ analyst → reports back → follow-up' },
  { zh: 'C · 新闻双源：news_search + 联网搜索', en: 'C · dual-source news: news_search + web search' }
];

/* 共用开场：提问 → 四道准入 → SSE → 主 agent 亮起 */
async function chGates(c, qMsg, fast) {
  c.on('user');
  c.log('USER', qMsg);
  await c.sleep(fast ? 400 : 600);
  await c.pulse('u-g');
  c.on('gates');
  for (const g of ['g1', 'g2', 'g3', 'g4']) { c.ledOk('gates', g); await c.sleep(fast ? 180 : 320); }
  c.log('GATE', { zh: '端点 ✓ 叶子缓存命中 ✓ 用户闸 ✓ 全局 3/10 ✓ → SSE 建流', en: 'endpoint ✓ leaf cache hit ✓ user gate ✓ global 3/10 ✓ → SSE opened' });
  await c.sleep(400);
  c.done('gates'); c.done('user');
  await c.pulse('g-m');
  c.on('main');
}

/* 共用收尾：终态覆盖写 */
async function chStore(c, msg) {
  await c.pulse('m-h');
  c.done('main'); c.on('hist');
  c.row('hist', 'ow', 'hit', true);
  c.log('DB', msg, 'good');
  await c.sleep(1000);
  c.done('hist');
}

/* 共用：报告到了没轮在跑 → 落库标 pending → 前端空闲发起唤醒轮，主 agent 重新亮起 */
async function chWake(c, storeMsg) {
  c.row('cr', 'c3', 'hit', true);
  await c.pulse('cr-h');
  c.on('hist'); c.row('hist', 'ow', 'hit', true);
  c.log('DB', storeMsg, 'good');
  await c.sleep(700);
  c.done('hist');
  await c.pulse('h-w');
  c.on('wake'); c.row('wake', 'w1', 'hit', true); c.row('wake', 'w2', 'hit', true);
  c.status('wake');
  c.log('WAKE', { zh: 'done / status 带 pending · 本地没有轮在跑 → POST /wake', en: 'done / status carry pending · nothing running locally → POST /wake' }, 'good');
  await c.sleep(700);
  c.row('wake', 'w3', 'hit', true);
  await c.pulse('w-m');
  c.done('wake'); c.on('main'); c.clearStream('main'); c.count('main', 1);
  c.log('MAIN', { zh: '唤醒轮：不落 user 行 · 用户侧消息是唤醒指令 · 据报告补充回答', en: 'follow-up turn: no user row · the user-side message is a wake instruction · it answers from the reports' });
}

async function chatScript(c, scene) {
  if (scene === 0) {
    await chGates(c, { zh: '「ETH 永续现在适合做空吗？给我来个深度研判」', en: '“Is ETH perp a short right now? Run a deep analysis.”' });

    // 第 1 次调用：一批 tool_call 并发取数
    c.count('main', 1);
    c.chip('main', 'cmk'); c.chip('main', 'ctr'); c.row('main', 'par', 'hit', true);
    c.log('MAIN', { zh: 'tool_call ×4：market_snapshot + funding_history + orderbook_depth + trader_positions · 同批并发（虚拟线程）', en: 'tool_call ×4: market_snapshot + funding_history + orderbook_depth + trader_positions · one batch, in parallel (virtual threads)' });
    await c.sleep(1100);
    c.log('TOOL', { zh: '回执按 tool_call 顺序配对成一条接回历史', en: 'results paired back in call order as one message' });
    c.count('main', 2);
    await c.type('main', 0, { zh: '资金费连续 3 期为负，空头已拥挤；', en: 'Funding negative 3 straight periods, shorts crowded;' });

    // HITL：深研判要用户点头，本轮先收尾弹卡
    c.chip('main', 'cda');
    c.status('hitl');
    c.hold('main');
    c.hitl(true);
    c.log('HITL', { zh: 'run_deep_analysis 需确认 · 键 = 会话+工具+标的 · 本轮先收尾、弹卡', en: 'run_deep_analysis needs approval · key = session+tool+symbol · the turn ends and the card pops' }, 'warn');
    await c.sleep(1800);
    c.hitlPress();
    await c.sleep(600);
    c.hitl(false);
    c.on('main');
    c.status('run');
    c.log('HITL', { zh: '用户已确认 · 前端补发「请继续」· 新一轮里闸门放行', en: 'approved · the client sends “continue” · the gate lets it through in the next turn' }, 'good');
    c.count('main', 1);

    // 批准后不同步跑：转后台子运行，主 agent 先答能答的
    await c.pulse('m-cr');
    c.on('cr'); c.row('cr', 'c1', 'hit', true);
    c.log('CHILD', { zh: 'spawn #1 深研判 ETHUSDT · 开关 ✓ 在跑 0/3 ✓ 全局 4/20 ✓ → 工具立即返回 RUNNING', en: 'spawn #1 deep analysis ETHUSDT · switch ✓ running 0/3 ✓ global 4/20 ✓ → the tool returns RUNNING at once' });
    await c.pulse('cr-da');
    c.on('da'); c.row('da', 'd1', 'hit', true);
    c.count('main', 2);
    await c.type('main', 1, { zh: '盘口 25bp 内买盘压卖盘 3.2×，急跌有接；', en: 'Bids 3.2× asks within 25bp, dips get bought;' });
    c.blip('s-u', { dur: 1400, cls: 'dim', r: 2.5 });
    await c.type('main', 2, { zh: '深度研判已在后台跑，裁决稍后补上。', en: 'Deep analysis is running in the background; verdict to follow.' });
    c.blip('s-u', { dur: 1400, cls: 'dim', r: 2.5 });
    c.log('MAIN', { zh: '主 agent 不等、不轮询：先答能答的，本轮结束', en: 'the main agent neither waits nor polls: it answers what it can and the turn ends' });
    await c.sleep(700);
    await chStore(c, { zh: '终态覆盖写 · done.pending=false · 名额释放，期间用户可以继续问', en: 'final state overwritten · done.pending=false · slot released, the user can keep asking meanwhile' });

    // 子运行在跑：Bull ∥ Bear → Judge
    c.status('bg');
    c.log('CHILD', { zh: '#1 Bull ∥ Bear 并行辩论 → Judge 裁决 · 3 次深模型调用 · 进度推到过程轨', en: '#1 Bull ∥ Bear argue in parallel → Judge rules · 3 deep-model calls · progress on the process rail' });
    c.row('da', 'd2', 'hit', true);
    await c.sleep(1800);
    c.done('da');
    c.log('CHILD', { zh: '#1 完成 · 没轮在跑 → 报告以用户侧消息追加进上下文、标 pending', en: '#1 done · no turn running → the report is appended to the context as a user-side message, pending set' }, 'good');
    await chWake(c, { zh: '【后台任务#1 深研判 ETHUSDT 已完成】+ 裁决 JSON 落进 workbench_chat_context', en: '[Background task #1 deep analysis ETHUSDT done] + verdict JSON stored in workbench_chat_context' });
    c.done('cr');
    await c.type('main', 0, { zh: '【补充回答】裁决：bull 30 / range 50 / bear 20，倾向不追空；', en: '[Follow-up] Verdict: bull 30 / range 50 / bear 20 — don’t chase the short;' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.type('main', 1, { zh: '失效条件：4H 收在 3,180 供给区上方。', en: 'Invalidation: a 4H close above the 3,180 supply zone.' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.sleep(700);
    c.status('run');
    await chStore(c, { zh: '唤醒轮与普通轮同款收尾：终态覆盖写 · pending 清零', en: 'a follow-up turn ends like any other: final state overwritten · pending cleared' });
    c.log('GATE', { zh: '闸门释放 · 等下一条消息', en: 'gates released · waiting for the next message' }, 'dim');

  } else if (scene === 1) {
    // 三幕：派两个 worker 并行 → 本轮先答能答的 → 报告分两路回来（落库唤醒 / 轮内收件箱）
    await chGates(c, { zh: '「开两个子 agent：一个查本周 ETF 资金流和监管动态，一个看 BTC / ETH 的四小时结构」', en: '“Spin up two sub-agents: one on this week’s ETF flows and regulation, one on the BTC / ETH 4H structure.”' }, true);
    c.count('main', 1);
    c.chip('main', 'cdg'); c.row('main', 'par', 'hit', true);
    c.log('MAIN', { zh: 'tool_call ×2：delegate(researcher, 任务书 A) ∥ delegate(analyst, 任务书 B) · 任务书自足：目标 / 范围 / 报告要什么', en: 'tool_call ×2: delegate(researcher, brief A) ∥ delegate(analyst, brief B) · each brief stands alone: objective / scope / what the report must contain' });
    await c.pulse('m-cr');
    c.on('cr'); c.row('cr', 'c1', 'hit', true);
    c.log('CHILD', { zh: '三道检查：开关开 ✓ 在跑 0/3 ✓ 全局 2/20 ✓ → spawn #2 #3，各建一个 worker（浅模型 · 独享账本）', en: 'three checks: switch on ✓ running 0/3 ✓ global 2/20 ✓ → spawn #2 #3, one fresh worker each (light model · own ledger)' });
    await Promise.all([
      (async () => {
        await c.pulse('cr-wr'); c.on('wr');
        c.row('wr', 'rn', 'hit', true); await c.sleep(700);
        c.row('wr', 'rw', 'hit', true);
        c.log('WORKER', { zh: '#2 researcher：news_search → 联网补充 · 看不到主对话 · ≤8 次调用', en: '#2 researcher: news_search → web supplement · blind to the main chat · ≤8 calls' });
      })(),
      (async () => {
        await c.pulse('cr-wa'); c.on('wa');
        c.row('wa', 'am', 'hit', true);
        c.log('WORKER', { zh: '#3 analyst：klines ×2 + indicators + kline_structure · 不凭记忆给数字', en: '#3 analyst: klines ×2 + indicators + kline_structure · never quotes a number from memory' });
      })()
    ]);
    c.count('main', 2);
    c.log('MAIN', { zh: '两个 delegate 都回 {runId, status: running} · 主 agent 不等、不轮询、不重复派', en: 'both delegates return {runId, status: running} · the main agent neither waits, polls nor re-dispatches' });
    await c.type('main', 0, { zh: '两项已派后台子 agent 并行去查，先说现在能答的：', en: 'Both parts are with background sub-agents; what I can say now:' });
    c.blip('s-u', { dur: 1100, cls: 'dim', r: 2.5 });
    await c.type('main', 1, { zh: 'BTC 现价 97,420，4H 仍在区间内。', en: 'BTC at 97,420, still inside the 4H range.' });
    c.blip('s-u', { dur: 1100, cls: 'dim', r: 2.5 });
    await c.sleep(500);
    await chStore(c, { zh: '本轮结束 · done.pending=false（报告还没到）', en: 'turn ends · done.pending=false (no report yet)' });

    // 幕 2：analyst 先回，没轮在跑 → 落库标 pending → 唤醒轮
    c.status('bg');
    await c.sleep(900);
    c.done('wa');
    c.log('CHILD', { zh: '#3 analyst 完成 · 没轮在跑 → 落库标 pending', en: '#3 analyst done · no turn running → stored, pending set' }, 'good');
    await chWake(c, { zh: '【后台任务#3 行情分析 已完成】追加进上下文', en: '[Background task #3 market analysis done] appended to the context' });
    c.row('main', 'inbox', 'hit', true);

    // 幕 3：researcher 在唤醒轮进行中回来 → 进收件箱，下一次调模型前排进上下文
    await c.sleep(600);
    c.done('wr'); c.row('cr', 'c2', 'hit', true);
    c.log('CHILD', { zh: '#2 researcher 完成 · 轮正在跑 → 进收件箱 · 下一次调模型前排进上下文（不直接落库，由轮自己落）', en: '#2 researcher done · a turn is running → into its inbox · queued before the next model call (the turn stores it, not the registry)' }, 'good');
    await c.pulse('cr-m');
    c.count('main', 2);
    c.done('cr');
    await c.type('main', 0, { zh: '【补充回答】结构：BTC 4H 高点压低，ETH 守住 3,050 需求区；', en: '[Follow-up] Structure: BTC 4H highs stepping down, ETH holding the 3,050 demand zone;' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.type('main', 1, { zh: '资金流：ETF 本周净流出 4.1 亿 [BlockBeats]，SEC 听证推迟 [Web]。', en: 'Flows: ETF net outflow $410M this week [BlockBeats]; SEC hearing postponed [Web].' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.sleep(600);
    c.status('run');
    await chStore(c, { zh: '两份报告一轮答完 · pending 清零', en: 'both reports answered in one turn · pending cleared' });

  } else {
    await chGates(c, { zh: '「今晚有什么可能砸盘的消息？」', en: '“Any news tonight that could dump the market?”' });
    c.count('main', 1); c.chip('main', 'cnw');
    c.log('MAIN', { zh: 'tool_call → news_search · BlockBeats 近 24h 快讯 12 条（按叶子语言给译文）', en: 'tool_call → news_search · 12 BlockBeats flashes from the last 24h (in the leaf’s language)' });
    await c.sleep(900);
    c.count('main', 2);
    c.row('main', 'ws', 'hit', true);
    c.log('MAIN', { zh: '端点支持服务端搜索且勾了开关 → 这次调用捎上搜索许可', en: 'endpoint supports server search and has it on → this call carries the search grant' });
    await c.sleep(700);
    c.log('MAIN', { zh: '服务端搜索关不掉 · 与其硬压不如分工：快讯清单 + 联网补充', en: 'server-side search can’t be switched off — so split the work: flash list + web supplement' });
    await c.type('main', 0, { zh: '[BlockBeats] 美 CPI 今晚 21:30 公布；', en: '[BlockBeats] US CPI 21:30 tonight;' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.type('main', 1, { zh: '[Web] 某 L1 主网升级窗口撞同一时段；', en: '[Web] L1 mainnet upgrade, same window;' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    await c.type('main', 2, { zh: '[BlockBeats+Web] ETF 连续两日净流出。', en: '[BlockBeats+Web] ETF outflows continue.' });
    c.blip('s-u', { dur: 1200, cls: 'dim', r: 2.5 });
    c.log('MAIN', { zh: '两边都有的合并 · 独有条目带源标签', en: 'overlaps merged · unique items keep their source tag' });
    await c.sleep(700);
    await chStore(c, { zh: '终态覆盖写 workbench_chat_context', en: 'final state overwrites workbench_chat_context' });
  }
}

/* ---------- 剧本：因子挖掘三个场景轮播 ---------- */
const AL_SCENES = [
  { zh: 'A · 门没过带数字重写 → 过门 → 评审通过', en: 'A · gates fail → rewrite with the numbers → pass → reviewer passes' },
  { zh: 'B · 评审打回：带理由和改法重写', en: 'B · reviewer sends it back with a reason and a fix' },
  { zh: 'C · 一轮收尾：同批 BH → holdout → 复盘 → 入库', en: 'C · end of round: batch BH → holdout → reflect → library' }
];

/* 共用开场：campaign 起一轮 → 读出题素材 → 生成角色提假设，跟其中一条往下走 */
async function alPropose(c, hyp) {
  c.on('camp');
  c.log('CAMP', { zh: '第 3 / 10 轮 · K = 5 · 方向要求：换手低一点', en: 'round 3 / 10 · K = 5 · note: keep turnover low' });
  await c.sleep(600);
  c.on('mem');
  for (const r of ['lib', 'les', 'tri', 'fam']) { c.row('mem', r, 'hit', true); await c.sleep(160); }
  c.log('MEM', { zh: '库里 2 条因子 · 经验 20 条 · 试过的 200 条 · 数字都来自搜索段', en: '2 library factors · 20 lessons · 200 tried · every number from the search span' });
  await c.sleep(500);
  await Promise.all([c.pulse('cp-gen'), c.pulse('mem-gen')]);
  c.done('camp'); c.done('mem'); c.on('gen');
  c.row('gen', 'p', 'hit');
  c.log('GEN', { zh: '提出 5 条假设 · 每条各走一路并行，下面跟其中一条', en: '5 hypotheses · each runs on its own in parallel; following one of them' });
  await c.type('gen', 0, hyp);
}

/* 写一版表达式 → 解析过了 → 进硬门 */
async function alWrite(c, expr, parsed) {
  c.row('gen', 'i', 'hit');
  await c.type('gen', 1, expr);
  await c.pulse('gen-dsl');
  c.on('dsl'); c.clearRows('dsl');
  c.row('dsl', 'syn', 'hit'); c.row('dsl', 'cx', 'hit');
  c.log('DSL', parsed);
  await c.sleep(500);
  await c.pulse('dsl-eval');
  c.done('dsl'); c.on('eval'); c.clearRows('eval');
}

/* 硬门逐道亮；fail 是没过的那道，返回过没过 */
async function alGates(c, fail, msg) {
  c.log('GATE', { zh: '全池逐币求值 · 门只看搜索段，holdout 锁着', en: 'evaluated over the whole pool · gates read the search span, holdout locked' });
  for (const g of ['g0', 'g2', 'g3', 'g5', 'g6', 'g8', 'g9', 'g10']) {
    if (g === fail) {
      c.row('eval', g, 'bad', true); c.err('eval');
      c.log('GATE', msg, 'bad');
      return false;
    }
    c.ledOk('eval', g); await c.sleep(220);
  }
  c.log('GATE', msg, 'good');
  return true;
}

/* 评审过三问，给出裁决 */
async function alReview(c, verdictRow, msgs) {
  await c.pulse('eval-rev');
  c.done('eval'); c.on('rev'); c.clearRows('rev');
  for (const r of ['c1', 'c2', 'c3']) { c.row('rev', r, 'hit'); await c.sleep(300); }
  for (const [msg, cls] of msgs) { c.log('REVIEW', msg, cls); await c.sleep(800); }
  c.row('rev', verdictRow, 'hit', true);
}

async function alphaScript(c, scene) {
  if (scene === 0) {
    await alPropose(c, { zh: '假设：7 天主动买入占比一直偏高的币，之后 24h 相对更强', en: 'Hypothesis: coins with a persistently high 7-day taker-buy share outperform over the next 24h' });
    await alWrite(c, 'Mean($taker_buy_quote / $quote_volume, 96) · +1', { zh: '解析通过 · 节点 4 · 窗口 1 · 常量 0', en: 'parsed · 4 nodes · 1 window · 0 constants' });
    await alGates(c, 'g5', { zh: 'G5 排列分位 0.71 没过 · 换手 0.31 · 盈亏平衡 3.2 bps', en: 'G5 permutation 0.71, failed · turnover 0.31 · break-even 3.2 bps' });
    await c.pulse('eval-gen', { cls: 'bad' });
    c.clearErr('eval');
    c.row('gen', 'w', 'hit', true);
    c.log('GEN', { zh: '带着没过的门和搜索段数字重写 · 方向沿用 +1，看过 IC 也不许翻', en: 'rewrites with the failed gate and search-span numbers · direction stays +1, seeing the IC changes nothing' }, 'warn');
    await c.sleep(700);
    await alWrite(c, 'Mean($taker_buy_quote / $quote_volume, 672) · +1', { zh: '解析通过 · 窗口拉到 7 天', en: 'parsed · window stretched to 7 days' });
    await alGates(c, null, { zh: 'G0–G10 全过 · G9 净 Sharpe +0.14 · IC +0.011 和声明的 +1 一致', en: 'G0–G10 pass · G9 net Sharpe +0.14 · IC +0.011 matches the declared +1' });
    c.done('gen');
    await alReview(c, 'pass', [
      [{ zh: '公式量的就是假设说的东西 · 资金流持续讲得通 · 没有凑常量', en: 'the formula measures what the hypothesis says · persistent flow is plausible · no padded constants' }],
      [{ zh: 'pass', en: 'pass' }, 'good']
    ]);
    await c.pulse('rev-batch');
    c.done('rev'); c.on('batch');
    c.log('BATCH', { zh: '等同批另外 4 条走完，一起收尾', en: 'waits for the other 4 in the batch, then wraps up together' }, 'dim');
    await c.sleep(1000);
    c.done('batch');

  } else if (scene === 1) {
    await alPropose(c, { zh: '假设：成交额全天均匀到场的币盘口更稳，之后 24h 相对更强', en: 'Hypothesis: coins whose volume arrives evenly through the day have steadier books and outperform' });
    // 负号后面接个 U+2060，别让浏览器在 "-" 后面折行
    await alWrite(c, '-⁠(Abs(Corr($quote_volume, $hour, 672)) + …) · +1', { zh: '解析通过 · 节点 12 · 窗口 1 · 常量 1', en: 'parsed · 12 nodes · 1 window · 1 constant' });
    await alGates(c, null, { zh: 'G0–G10 全过 · G9 净 Sharpe +0.10', en: 'G0–G10 pass · G9 net Sharpe +0.10' });
    c.done('gen');
    await alReview(c, 'rv', [
      [{ zh: '对不上假设：$hour 被当成线性变量，量的不是日内分布有多均匀', en: 'does not match: $hour is treated as linear, so this is not how evenly volume is spread' }, 'warn'],
      [{ zh: 'revise · 改法：4 个 6 小时时段的成交额占比算负赫芬达尔，要写得进复杂度上限', en: 'revise · fix: negative Herfindahl of volume share over four 6-hour buckets, within the complexity limits' }, 'warn']
    ]);
    c.row('rev', 'c1', 'bad', true);
    await c.pulse('rev-gen', { dur: 900 });
    c.done('rev'); c.on('gen');
    c.row('gen', 'v', 'hit', true);
    c.log('GEN', { zh: '拿到评审的理由和改法照着重写 · 这条路方向可以重新声明', en: 'gets the reviewer’s reason and fix and rewrites · on this path the direction may be re-declared' });
    await c.sleep(600);
    // 第一次照抄改法超了上限：解析当场拒，带着毛病再要
    c.row('gen', 'i', 'hit');
    await c.type('gen', 1, '-⁠(Pow(Sum(If(Lt($hour,6),$quote_volume,0),672)/…,2) + …)');
    await c.pulse('gen-dsl');
    c.on('dsl'); c.clearRows('dsl');
    c.row('dsl', 'cx', 'bad', true); c.err('dsl');
    c.log('DSL', { zh: '太复杂：不同的常量值 8 个，上限 6 → 带着毛病再要', en: 'too complex: 8 distinct constants, limit 6 → asked again with the problem' }, 'bad');
    await c.pulse('gen-dsl', { reverse: true, cls: 'bad' });
    c.clearErr('dsl');
    await alWrite(c, '-⁠(Pow(Sum(Lt($hour,6)*$quote_volume,672),2) + …)/Pow(Sum($quote_volume,672),2)', { zh: '解析通过 · 节点 32 · 窗口 1 · 常量 5，重复写的只算一个', en: 'parsed · 32 nodes · 1 window · 5 constants, repeats count once' });
    await alGates(c, null, { zh: 'G0–G10 全过 · G9 净 Sharpe +0.12', en: 'G0–G10 pass · G9 net Sharpe +0.12' });
    c.done('gen');
    await alReview(c, 'pass', [
      [{ zh: 'pass · 度量对上了假设', en: 'pass · the measure now matches the hypothesis' }, 'good']
    ]);
    await c.pulse('rev-batch');
    c.done('rev'); c.on('batch');
    c.log('BATCH', { zh: '进同批收尾', en: 'on to the batch wrap-up' }, 'dim');
    await c.sleep(1000);
    c.done('batch');

  } else {
    c.on('batch');
    c.row('batch', 'bh', 'hit', true);
    c.log('BATCH', { zh: '5 条候选、评估了 9 版一起做 BH · 重写掉的旧版按 p=1 占名额', en: '5 candidates, 9 evaluated versions, one BH pass · replaced versions hold a slot at p = 1' });
    await c.sleep(1000);
    c.log('BATCH', { zh: '1 条没扛住 BH → 拒', en: '1 fails BH → rejected' }, 'bad');
    await c.sleep(700);
    c.row('batch', 'dd', 'hit', true);
    c.log('BATCH', { zh: '过门的 2 条截面 |ρ| 0.78 → 只留 G9 增量大的那条', en: '2 survivors at |ρ| 0.78 → only the larger G9 gain stays' }, 'warn');
    await c.sleep(1000);
    c.row('batch', 'tr', 'hit', true);
    c.log('BATCH', { zh: '本轮 9 次试验 · 累计 293 次', en: '9 trials this round · 293 so far' });
    await c.sleep(700);
    await c.pulse('bt-ho');
    c.on('hold');
    for (const r of ['h1', 'h2', 'h3']) { c.row('hold', r, 'hit', true); await c.sleep(200); }
    c.log('HOLDOUT', { zh: '只给留下的 1 条在最近 180 天上算一次 IC：+0.019', en: 'one IC on the last 180 days, for the single survivor: +0.019' }, 'good');
    await c.sleep(900);
    c.log('HOLDOUT', { zh: '这个数只给人看，不进评审、重写、复盘', en: 'for humans only — never in review, rewrites or reflection' }, 'dim');
    await c.sleep(600);
    // 复盘也是生成角色：看全部候选的结局和搜索段数字写经验
    await c.pulse('bt-gen');
    c.on('gen'); c.row('gen', 'r', 'hit', true);
    c.log('GEN', { zh: '复盘：看这一轮全部候选的结局和搜索段数字，写 3 条经验', en: 'reflects on every candidate’s outcome and search-span numbers, writes 3 lessons' });
    await c.type('gen', 0, { zh: '[try] 资金流信号拉到 7 天，换手降一半，IC 还在', en: '[try] stretch flow signals to 7 days: half the turnover, the IC holds' });
    await c.type('gen', 1, { zh: '[avoid] 拿 $hour 做线性相关量不出日内分布', en: '[avoid] a linear Corr with $hour cannot measure the intraday profile' });
    await c.pulse('gen-mem');
    c.done('gen'); c.on('mem'); c.row('mem', 'les', 'hit', true);
    c.log('MEM', { zh: '经验存表 · 之后几轮出题都带着', en: 'lessons stored · every later proposal carries them' }, 'good');
    await c.sleep(700);
    await c.pulse('ho-obs');
    c.done('hold'); c.on('obs');
    c.row('obs', 'o1', 'hit', true); c.row('obs', 'o2', 'hit', true); c.row('mem', 'tri', 'hit', true);
    c.log('OBS', { zh: '留下的进观察区 · 5 条连同结局记进 tried', en: 'the survivor joins the watch list · all 5 go into tried with their outcomes' });
    await c.sleep(1000);
    c.row('obs', 'o3', 'hit', true);
    c.log('OBS', { zh: '管理员看完搜索段和 holdout 的数字 → 入库', en: 'an admin reads the search and holdout numbers → approves' }, 'good');
    await c.pulse('obs-lib');
    c.done('obs'); c.on('lib');
    for (const r of ['l1', 'l2', 'l3']) { c.row('lib', r, 'hit', true); await c.sleep(200); }
    c.log('LIB', { zh: '成为 G6 / G8 / G9 的尺子 · 交易员勾上后下一次 00:15 调仓起生效', en: 'a yardstick for G6 / G8 / G9 · once ticked, the trader uses it from the next 00:15 rebalance' }, 'good');
    await c.sleep(900);
    await c.pulse('lib-mem', { dur: 1100 });
    c.done('lib'); c.row('mem', 'lib', 'hit', true);
    c.log('MEM', { zh: '下一轮出题看得到它', en: 'the next proposal sees it' });
    await c.sleep(600);
    c.done('mem'); c.on('camp');
    c.log('CAMP', { zh: '第 3 轮完 · 没到停止条件 → 起第 4 轮', en: 'round 3 done · no stop rule hit → round 4 starts' }, 'good');
    await c.pulse('cp-gen');
    c.done('camp');
  }
}

/* ---------- 装配 ---------- */
const SPEEDS = [1, 1.5, 2];
// 面板 id → [剧本, 场景]
const SCRIPTS = { trader: [traderScript, TR_SCENES], chat: [chatScript, CH_SCENES], alpha: [alphaScript, AL_SCENES] };
let runners = [], views = [];

function mountPanel(cfg) {
  const mount = document.getElementById('mount-' + cfg.id);
  if (!mount) return null;
  mount.innerHTML = '';
  const view = renderPanel(cfg, mount);
  const runner = new Runner(view, ...SCRIPTS[cfg.id]);
  view.runner = runner;
  runners.push(runner);
  views.push(view);

  // 场景选择：点谁跑谁，「轮播」恢复轮流放；选中的填墨，正在放的那一幕前面一颗橙点
  const setPlayIcon = () => {
    view.bPlay.innerHTML = `<svg data-icon="${runner.userPaused ? 'play' : 'pause'}"></svg>`;
    view.bPlay.title = T(runner.userPaused ? UI.play : UI.pause);
    icons(view.bPlay);
  };
  const resume = () => { runner.paused = false; runner.userPaused = false; setPlayIcon(); };
  const bar = el('div', 'chips scenes');
  const chipBtn = html => { const b = el('button', 'chip', html); b.type = 'button'; bar.appendChild(b); return b; };
  const autoBtn = chipBtn(`<svg data-icon="repeat"></svg>${esc(T(UI.auto))}`);
  const sceneBtns = runner.scenes.map(s => chipBtn(esc(T(s))));
  view.panel.insertBefore(bar, view.wrap);
  runner.onScene = live => {
    autoBtn.setAttribute('aria-pressed', runner.pinned == null);
    sceneBtns.forEach((b, i) => {
      b.setAttribute('aria-pressed', runner.pinned === i);
      b.classList.toggle('live', live === i);
    });
  };
  autoBtn.addEventListener('click', () => { runner.pinned = null; resume(); runner.run(); });
  sceneBtns.forEach((b, i) => b.addEventListener('click', () => { runner.pinned = i; resume(); runner.run(); }));

  if (REDUCED) {
    // 降级成静态全图：节点做完态、导线全亮、行首灯全绿，控件停用
    Object.values(view.nodes).forEach(n => n.classList.add('done'));
    Object.values(view.paths).forEach(p => p.classList.add('on'));
    view.panel.querySelectorAll('.nrow').forEach(r => r.classList.add('ok'));
    runner.status('still');
    runner.log('NOTE', UI.reduced);
    view.bPlay.disabled = view.bRe.disabled = view.bSpd.disabled = true;
    bar.querySelectorAll('button').forEach(b => b.disabled = true);
    return view;
  }
  view.bPlay.addEventListener('click', () => {
    runner.paused = !runner.paused;
    runner.userPaused = runner.paused;
    setPlayIcon();
    runner.paint();
  });
  view.bRe.addEventListener('click', () => { resume(); runner.run(); });
  view.bSpd.addEventListener('click', () => {
    runner.speed = SPEEDS[(SPEEDS.indexOf(runner.speed) + 1) % SPEEDS.length];
    view.bSpd.textContent = runner.speed.toFixed(1) + '×';
  });
  // 滚出视口自动挂起，省 CPU；用户手动暂停的不抢救
  view.io = new IntersectionObserver(es => {
    for (const e of es) {
      if (runner.userPaused) continue;
      runner.paused = !e.isIntersecting;
    }
  }, { threshold: .12 });
  view.io.observe(view.panel);
  runner.run();
  return view;
}

/* 重排：宽窄切换时把动画从头放一遍，同宽度内的高度变化就地重算不打断 */
function relayoutAll() {
  closePop();
  for (const v of views) {
    const switched = applyLayout(v);
    if (switched && !REDUCED && v.runner) v.runner.run();
  }
}
let rzTimer = 0;
addEventListener('resize', () => { clearTimeout(rzTimer); rzTimer = setTimeout(relayoutAll, 130); });
addEventListener('orientationchange', () => { clearTimeout(rzTimer); rzTimer = setTimeout(relayoutAll, 260); });
if (document.fonts && document.fonts.ready) document.fonts.ready.then(() => relayoutAll()).catch(() => { });

function stopFlowPanels() {
  closePop();
  runners.forEach(r => r.stop());
  views.forEach(v => { if (v.io) v.io.disconnect(); });
  runners = []; views = [];
  for (const cfg of PANELS) { const m = document.getElementById('mount-' + cfg.id); if (m) m.innerHTML = ''; }
}
function mountFlowPanels() {
  stopFlowPanels();
  for (const cfg of PANELS) mountPanel(cfg);
  icons();
  relayoutAll();   // 图标换进来之后再量一次高，行高会变
}
