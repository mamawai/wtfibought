import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type CSSProperties, type KeyboardEvent, type ReactNode } from 'react';
import { Link, Navigate, useNavigate, useParams } from 'react-router-dom';
import { Trans, useTranslation } from 'react-i18next';
import {
  ArrowRight, ChevronLeft, ChevronRight, CircleHelp, Loader2, Lock, MessageCircle, NotebookPen,
  Plus, RotateCcw, Sparkles, Trash2, TriangleAlert, Zap,
} from 'lucide-react';
import { llmEndpointApi, traderApi } from '../api';
import { AgyTag } from '../components/arena/AgyTag';
import { CoinStage } from '../components/arena/CoinStage';
import { ExperienceLedgerSection } from '../components/arena/ExperienceLedgerSection';
import { HeartbeatStrip } from '../components/arena/HeartbeatStrip';
import { PnlPct } from '../components/arena/PnlPct';
import { RulerSection } from '../components/arena/RulerSection';
import { ShadowSection } from '../components/arena/ShadowSection';
import { STATUS_META } from '../components/arena/traderStatus';
import { RangeRail, Slider, SwitchRow, WakeRuler } from '../components/arena/TraderControls';
import {
  BASE_EQUITY, beatsPerDay, INTERVALS, MAX_SYMBOLS, MAX_TRADERS, minToHm, parseWindow, posOf,
  TRADER_SYMBOLS, valueAt, windowText, type WakeWin,
} from '../components/arena/traderConfig';
import { DATA_TOOLS, TRADE_TOOLS, toolName } from '../components/arena/traderTools';
import { useKindLabel } from '../components/arena/useKindLabel';
import { GuidedTour, type TourStep } from '../components/GuidedTour';
import { LlmEndpointSelect } from '../components/LlmEndpointSelect';
import { Stepper } from '../components/Stepper';
import { SureButton } from '../components/SureButton';
import { Seg } from '../components/ui/seg';
import { Select } from '../components/ui/select';
import { useToast } from '../components/ui/use-toast';
import { COIN_MAP } from '../lib/coinConfig';
import { cn, fmtNum } from '../lib/utils';
import { ADMIN_USER_ID, useUserStore } from '../stores/userStore';
import type {
  AgyModel, LlmEndpointView, TraderActionPanel, TraderActionResult, TraderOwnerView, TraderSpec, TraderUpsertRequest,
} from '../types';
import '../components/arena/traderHead.css';
import './MyTrader.css';

const TOUR_SEEN_KEY = 'wiib-trader-tour-seen';
/** 动作面板多久刷一次：下次心跳、上次醒来、今天醒了几次都从它来 */
const PANEL_REFRESH_MS = 60_000;

/** 杠杆刻度；值 1~125 */
const LEV_T = [1, 2, 3, 5, 10, 20, 50, 100, 125];
/** 每笔新仓保证金上限最高 50%，跟后端 TraderRiskConfig.MARGIN_PCT_HARD_MAX 同一个数 */
const MARGIN_MAX = 50;
const MAR_T = [0.1, 0.5, 1, 2, 5, 10, 20, 30, MARGIN_MAX];
/** 警报灵敏度系数 1.0~4.0，只能调高 */
const SENS_T = [1, 2, 3, 4];
/** 权益回落警报的比例刻度%，在后端 TraderService 收的 1~90 之内；刚打开时给 15 */
const DROP_T = [5, 10, 15, 20, 30, 50];
const DROP_DEFAULT = 15;
/** 交易指令最多这么多字，跟后端 TraderService.MAX_CUSTOM_PROMPT 同一个数 */
const PROMPT_MAX = 4000;
/** 名字最多这么多字 */
const NAME_MAX = 32;
/** 时段默认 21:00–08:30（只盯夜盘） */
const DEFAULT_WIN: WakeWin = { from: 21 * 60, to: 8 * 60 + 30 };
/** 重置按住多久才生效 */
const HOLD_MS = 1200;
/** 分节索引：滚到页面顶上这么多以内的那节算当前这节 */
const SPY_TOP = 160;

const DEFAULT_SPEC: TraderSpec = {
  leverageMin: 3, leverageMax: 20, marginPctMax: 20,
  allowMultiPosition: true, allowHedge: false,
};

// 默认心跳 1h
const EMPTY_FORM: TraderUpsertRequest = {
  name: '', symbols: 'BTCUSDT', intervalCode: '1h', customPrompt: '',
  llmEndpointId: null, agyModel: null,
  spec: DEFAULT_SPEC, alertEnabled: true, alertThresholdMult: 1, equityDropPct: null, reviewEnabled: true,
  learnedRestrictionHold: false,
  webSearchEnabled: false,
  wakeWindow: null,
};

function formOf(v: TraderOwnerView): TraderUpsertRequest {
  return {
    name: v.pub.name, symbols: v.pub.symbols, intervalCode: v.pub.intervalCode,
    customPrompt: v.customPrompt ?? '', llmEndpointId: v.llmEndpointId, agyModel: v.agyModel,
    spec: v.spec,
    alertEnabled: v.alertEnabled, alertThresholdMult: v.alertThresholdMult,
    equityDropPct: v.equityDropPct,
    reviewEnabled: v.reviewEnabled,
    learnedRestrictionHold: v.learnedRestrictionHold,
    webSearchEnabled: v.webSearchEnabled,
    wakeWindow: v.wakeWindow,
  };
}

/** 每一节管哪几个表单项：保存条按它列出改了什么，左侧索引按它点橙点 */
const SECTIONS: { id: string; keys: (keyof TraderUpsertRequest)[] }[] = [
  { id: 'name', keys: ['name'] },
  { id: 'coins', keys: ['symbols'] },
  { id: 'beat', keys: ['intervalCode', 'wakeWindow'] },
  { id: 'spec', keys: ['spec'] },
  { id: 'alert', keys: ['alertEnabled', 'alertThresholdMult', 'equityDropPct', 'reviewEnabled', 'learnedRestrictionHold'] },
  { id: 'model', keys: ['llmEndpointId', 'agyModel', 'webSearchEnabled'] },
  { id: 'prompt', keys: ['customPrompt'] },
];

/** 左侧索引：own=只有建好的 trader 才有这一节 */
const INDEX: { id: string; no?: string; own?: boolean; red?: boolean }[] = [
  { id: 'name' },
  { id: 'ledger', own: true },
  { id: 'ruler', own: true },
  { id: 'shadow', own: true },
  { id: 'coins', no: '01' },
  { id: 'beat', no: '02' },
  { id: 'spec', no: '03' },
  { id: 'alert', no: '04' },
  { id: 'model', no: '05' },
  { id: 'prompt', no: '06' },
  { id: 'tools' },
  { id: 'danger', own: true, red: true },
];

const secId = (id: string) => `my-${id}`;

const same = (a: unknown, b: unknown) => JSON.stringify(a) === JSON.stringify(b);

function snapLev(v: number) {
  return Math.max(1, Math.min(125, Math.round(v)));
}

/** 保证金上限：1% 以下 0.1 一档，10% 以下 0.5 一档，再往上 1 一档 */
function snapMargin(v: number) {
  if (v < 1) return Math.max(0.1, Math.round(v * 10) / 10);
  if (v < 10) return Math.round(v * 2) / 2;
  return Math.min(MARGIN_MAX, Math.round(v));
}

function stepMargin(v: number, dir: number) {
  const st = v < 1 ? 0.1 : v < 10 ? 0.5 : 1;
  return Math.max(0.1, Math.min(MARGIN_MAX, snapMargin(v + dir * st)));
}

function snapSens(v: number) {
  return Math.max(SENS_T[0], Math.min(SENS_T[SENS_T.length - 1], Math.round(v * 10) / 10));
}

/** 权益回落比例：1% 一档 */
function snapDrop(v: number) {
  return Math.max(DROP_T[0], Math.min(DROP_T[DROP_T.length - 1], Math.round(v)));
}

function fmtPct(v: number) {
  return `${v < 1 || v % 1 !== 0 ? v.toFixed(1) : v}%`;
}

const symbolsOf = (s: string) => s.split(',').filter(Boolean);

/** /my-trader：有 trader 就进第一个，一个都没有进新建 */
export function MyTraderHome() {
  const { t } = useTranslation('common');
  const navigate = useNavigate();
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    traderApi.mine()
      .then(list => navigate(list.length ? `/my-trader/${list[0].pub.id}` : '/my-trader/new', { replace: true }))
      .catch(() => setFailed(true));
  }, [navigate]);
  return (
    <div className="page-shell p-mt">
      <div className="empty">{failed ? t('loadFailed') : <Loader2 className="ic animate-spin" />}</div>
    </div>
  );
}

/** /my-trader/:id：换一个 trader 整页重来；id 不是正整数直接回 /my-trader，一个请求都不发 */
export function MyTraderRoute() {
  const { id } = useParams<{ id: string }>();
  if (!/^[1-9]\d*$/.test(id ?? '')) return <Navigate to="/my-trader" replace />;
  return <MyTrader key={id} traderId={Number(id)} />;
}

/**
 * 我的 Trader 配置台（样式见 MyTrader.css）：页顶切换条 → 页头（直接改名）→ 心跳条 + 一排动作 → 左侧分节索引 ‖ 经验账本、尺子、币种、
 * 心跳与时段、仓位规格、警报与复盘、模型、交易指令、工具箱、危险区 → 有改动才从底边升起来的保存条。
 * 模型从 AI 页「模型配置」的端点库里选，不在这里填 key；提示词存库即热生效，下一根心跳就按新的来
 *
 * @param traderId 这页配的是哪个 trader；null=新建页
 */
export function MyTrader({ traderId }: { traderId: number | null }) {
  const { toast } = useToast();
  const { t } = useTranslation(['ai', 'common']);
  const navigate = useNavigate();
  const kindLabel = useKindLabel();
  /**
   * 配置引导：讲清楚"这是什么 + 配大配小会怎样 + 和别的字段怎么互相咬"。
   * 必须 memo 住：GuidedTour 的定位 effect 认 step 对象身份，每次渲染新建数组会让它反复重算。
   */
  const tourSteps = useMemo<TourStep[]>(() => [
    { target: 'name', title: t('tour.name.title'), body: t('tour.name.body') },
    { target: 'interval', title: t('tour.interval.title'), body: t('tour.interval.body') },
    { target: 'wake-window', title: t('tour.wakeWindow.title'), body: t('tour.wakeWindow.body') },
    { target: 'symbols', title: t('tour.symbols.title'), body: t('tour.symbols.body') },
    { target: 'leverage', title: t('tour.leverage.title'), body: t('tour.leverage.body') },
    { target: 'margin', title: t('tour.margin.title'), body: t('tour.margin.body') },
    { target: 'position-rules', title: t('tour.positionRules.title'), body: t('tour.positionRules.body') },
    { target: 'byok', title: t('tour.byok.title'), body: t('tour.byok.body') },
    { target: 'prompt', title: t('tour.prompt.title'), body: t('tour.prompt.body') },
    { target: 'save', title: t('tour.save.title'), body: t('tour.save.body') },
  ], [t]);

  // 名下全部 trader：切换条用它，这页配的那个也从里面挑
  const [list, setList] = useState<TraderOwnerView[]>([]);
  const mine = list.find(x => x.pub.id === traderId) ?? null;
  const [loaded, setLoaded] = useState(false);
  const [form, setForm] = useState<TraderUpsertRequest>(EMPTY_FORM);
  // 上次存下的那份：改动按它比，放弃改动回到它
  const [base, setBase] = useState<TraderUpsertRequest>(EMPTY_FORM);
  const [busy, setBusy] = useState<string | null>(null);
  const [tour, setTour] = useState(false);
  const [endpoints, setEndpoints] = useState<LlmEndpointView[]>([]);
  // 波动警报各币现在的基准阈值%：后端每天按最近 14 天重算
  const [alertBase, setAlertBase] = useState<Record<string, number>>({});
  const [panel, setPanel] = useState<TraderActionPanel | null>(null);
  const [noteOpen, setNoteOpen] = useState(false);
  const [noteText, setNoteText] = useState('');
  const [noteRounds, setNoteRounds] = useState(1);
  const [active, setActive] = useState('name');
  // 关掉时段前的那组起止，再打开还是它
  const [lastWin, setLastWin] = useState<WakeWin>(DEFAULT_WIN);
  const nameRef = useRef<HTMLInputElement>(null);
  // 只有管理员看得到"用 agy 跑"那个选项，后端也只认他
  const isAdmin = useUserStore(s => s.user)?.id === ADMIN_USER_ID;
  // agy 认的模型，没取到是 null；取不到（没装、没登录）时 agyError 是它报的原因
  const [agyModels, setAgyModels] = useState<AgyModel[] | null>(null);
  const [agyError, setAgyError] = useState<string | null>(null);
  // agyModel 不是 null 就是选了用 agy 跑；空串是选了但还没挑模型
  const onAgy = form.agyModel != null;

  useEffect(() => { llmEndpointApi.list().then(setEndpoints).catch(() => setEndpoints([])); }, []);
  useEffect(() => { traderApi.alertThresholds().then(setAlertBase).catch(() => setAlertBase({})); }, []);

  // 选了用 agy 跑才去问它认哪些模型：切到这一项时问一次，不定时问
  useEffect(() => {
    if (!isAdmin || !onAgy) return;
    let alive = true;
    traderApi.agyModels()
      .then(l => { if (alive) { setAgyModels(l); setAgyError(null); } })
      .catch(e => { if (alive) setAgyError((e as Error).message); });
    return () => { alive = false; };
  }, [isAdmin, onAgy]);

  /** 只刷状态（运行与否、上次唤醒、留言），表单里没存的改动不动 */
  const refreshOwner = useCallback(() => {
    traderApi.mine().then(setList).catch(() => {});
    if (traderId != null) traderApi.actionPanel(traderId).then(setPanel).catch(() => setPanel(null));
  }, [traderId]);
  useEffect(() => {
    const timer = setInterval(refreshOwner, PANEL_REFRESH_MS);
    return () => clearInterval(timer);
  }, [refreshOwner]);

  /** 整页重载：表单回到存下的那份 */
  const load = useCallback(() => {
    traderApi.mine().then(l => {
      setList(l);
      const v = l.find(x => x.pub.id === traderId);
      const f = v ? formOf(v) : EMPTY_FORM;
      setForm(f);
      setBase(f);
      const w = parseWindow(f.wakeWindow);
      if (w) setLastWin(w);
    }).finally(() => setLoaded(true));
    if (traderId != null) traderApi.actionPanel(traderId).then(setPanel).catch(() => setPanel(null));
  }, [traderId]);
  useEffect(() => { load(); }, [load]);

  // 地址里的 trader 不在名下（删了、别人的、乱填的）：回 /my-trader 重新挑
  useEffect(() => {
    if (loaded && traderId != null && !mine) navigate('/my-trader', { replace: true });
  }, [loaded, traderId, mine, navigate]);

  // 平台默认交易指令按主人的 agent 语言取（与模板预览同一门），不跟界面语言
  const [defaultInstructions, setDefaultInstructions] = useState('');
  useEffect(() => {
    traderApi.defaultInstructions().then(setDefaultInstructions).catch(() => setDefaultInstructions(''));
  }, []);
  // 新建页：指令框还空着就预填平台默认，可改可删
  useEffect(() => {
    if (loaded && traderId == null && defaultInstructions) {
      setForm(f => f.customPrompt ? f : { ...f, customPrompt: defaultInstructions });
      setBase(f => f.customPrompt ? f : { ...f, customPrompt: defaultInstructions });
    }
  }, [loaded, traderId, defaultInstructions]);

  // 首次进入自动跑一遍引导；标记落 localStorage，之后靠按钮重放
  useEffect(() => {
    if (loaded && !localStorage.getItem(TOUR_SEEN_KEY)) setTour(true);
  }, [loaded]);
  const closeTour = useCallback(() => {
    localStorage.setItem(TOUR_SEEN_KEY, '1');
    setTour(false);
  }, []);

  const exists = mine != null;

  // 左侧索引跟着滚动亮当前那节：顶上 SPY_TOP 以内的最后一节
  useEffect(() => {
    if (!loaded) return;
    const spy = () => {
      let cur = 'name';
      for (const x of INDEX) {
        const el = document.getElementById(secId(x.id));
        if (el && el.getBoundingClientRect().top < SPY_TOP) cur = x.id;
      }
      setActive(cur);
    };
    window.addEventListener('scroll', spy, { passive: true });
    return () => window.removeEventListener('scroll', spy);
  }, [loaded]);

  const run = useCallback(async (name: string, action: () => Promise<unknown>, okMsg: string | null, after?: () => void) => {
    setBusy(name);
    try {
      await action();
      if (okMsg) toast(okMsg, 'success');
      after?.();
    } catch (e) {
      toast((e as Error).message || t('toast.actionFailed'), 'error');
    } finally {
      setBusy(null);
    }
  }, [toast, t]);

  /** 动作面板的三个动作：结果原话一律显示 */
  const runAction = (name: string, action: () => Promise<TraderActionResult>) => void run(name, async () => {
    const r = await action();
    toast(r.message, r.ok ? 'success' : 'error');
  }, null, refreshOwner);

  const set = (patch: Partial<TraderUpsertRequest>) => setForm(f => ({ ...f, ...patch }));
  const setSpec = (patch: Partial<TraderSpec>) => setForm(f => {
    const spec = { ...f.spec, ...patch };
    // 单仓模式下双开无从谈起（双开本身要两个仓位），关多仓位时顺手把它归位
    if (!spec.allowMultiPosition) spec.allowHedge = false;
    return { ...f, spec };
  });
  const toggleSymbol = (s: string) => {
    const cur = symbolsOf(form.symbols);
    set({ symbols: (cur.includes(s) ? cur.filter(x => x !== s) : [...cur, s]).join(',') });
  };

  const status = mine?.pub.status;
  const running = status === 'RUNNING';
  const selected = symbolsOf(form.symbols);
  const win = parseWindow(form.wakeWindow);
  const perDay = beatsPerDay(form.intervalCode, win);
  // 表单里选的那条端点（没选就是默认端点）开没开联网搜索；没开的话联网搜索开关点不动
  const endpointSearch = (endpoints.find(e => e.id === form.llmEndpointId)
    ?? endpoints.find(e => e.isDefault) ?? endpoints[0])?.webSearch ?? false;
  // 下拉里的模型：存着的那个不在清单里（清单还没到、或 agy 那边下掉了）也摆出来
  const agyOptions = [
    ...(form.agyModel && !agyModels?.some(m => m.name === form.agyModel) ? [{ value: form.agyModel, label: form.agyModel }] : []),
    ...(agyModels ?? []).map(m => ({ value: m.name, label: m.label })),
  ];

  const dirty = SECTIONS.filter(s => s.keys.some(k => !same(form[k], base[k])));

  const goSection = (id: string) => {
    if (id === 'name') {
      window.scrollTo({ top: 0, behavior: 'smooth' });
      nameRef.current?.focus({ preventScroll: true });
      return;
    }
    document.getElementById(secId(id))?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };

  /** 存之前挑出第一处填得不对的：哪一节、说什么 */
  const firstError = (): [string, string] | null => {
    if (!form.name.trim()) return ['name', t('my.err.name')];
    if (selected.length === 0) return ['coins', t('my.err.coins')];
    if (win && win.from === win.to) return ['beat', t('my.err.sameTime')];
    if (win && perDay === 0) return ['beat', t('my.err.noBeat')];
    if (form.spec.marginPctMax > MARGIN_MAX) return ['spec', t('my.err.margin', { max: MARGIN_MAX })];
    if (form.agyModel === '') return ['model', t('my.err.agyModel')];
    return null;
  };
  const save = () => {
    const err = firstError();
    if (err) {
      toast(err[1], 'error');
      goSection(err[0]);
      return;
    }
    if (mine) {
      void run('save', () => traderApi.updateConfig(mine.pub.id, form), t('toast.saved'), load);
    } else {
      // 建好了进它自己那页
      void run('save', () => traderApi.create(form).then(id => navigate(`/my-trader/${id}`, { replace: true })), t('toast.created'));
    }
  };

  // 还没加载完，或地址里的 trader 不在名下（马上跳走），先转圈
  if (!loaded || (traderId != null && !mine)) {
    return <div className="page-shell p-mt"><div className="empty"><Loader2 className="ic animate-spin" /></div></div>;
  }

  const st = status ? (STATUS_META[status] ?? STATUS_META.PAUSED) : null;
  // 心跳条第四格：今天醒了几次，按叫醒原因分
  const todayWakes = Object.entries(panel?.todayWakes ?? {});
  const todayN = todayWakes.reduce((s, [, n]) => s + n, 0);
  // 运行开关：爆仓了拨不动，有动作在跑也先等它
  const power = (v: string) => {
    if (!mine || busy != null || status === 'LIQUIDATED') return false;
    const id = mine.pub.id;
    void run('power', () => v === 'RUN' ? traderApi.start(id) : traderApi.pause(id),
      v === 'RUN' ? t('toast.started') : t('status.paused'), refreshOwner);
  };
  const toggleNote = () => {
    if (!noteOpen) {
      setNoteText(panel?.note ?? '');
      setNoteRounds(panel?.note ? panel.noteRounds : 1);
    }
    setNoteOpen(o => !o);
  };

  return (
    <div className="page-shell p-mt">
      <GuidedTour steps={tourSteps} open={tour} onClose={closeTour} />

      {/* 切换条：名下的 trader（名字 + 状态点）和新建；满了新建点不动，悬停说上限 */}
      {list.length > 0 && (
        <nav className="mswitch" aria-label={t('my.switch.aria')}>
          {list.map(x => {
            const s = STATUS_META[x.pub.status] ?? STATUS_META.PAUSED;
            const on = x.pub.id === traderId;
            return (
              <Link key={x.pub.id} to={`/my-trader/${x.pub.id}`} className={cn(on && 'on')} aria-current={on ? 'page' : undefined}
                    title={t(s.labelKey)}>
                <i className={cn(s.tone, x.pub.status === 'RUNNING' && 'live')} /><span>{x.pub.name}</span>
              </Link>
            );
          })}
          {list.length >= MAX_TRADERS ? (
            <span className="add dis" aria-disabled="true" title={t('my.switch.full', { max: MAX_TRADERS })}>
              <Plus className="ic" />{t('my.switch.new')}
            </span>
          ) : (
            <Link to="/my-trader/new" className={cn('add', traderId == null && 'on')} aria-current={traderId == null ? 'page' : undefined}>
              <Plus className="ic" />{t('my.switch.new')}
            </Link>
          )}
        </nav>
      )}

      {/* 页头：名字就是个输入框，直接点着改；右边是本局收益 */}
      <section id={secId('name')} className="trhd">
        <div className="min-w-0">
          <Link to="/arena" className="back"><ChevronLeft className="ic" />{t('term.backToArena')}</Link>
          <div className="eye">{exists ? t('my.hero.eyebrow') : t('my.hero.eyebrowNew')}</div>
          <div className="nmrow">
            {/* ::after 放一份同样的字把框撑到字那么宽，输入框 size=1 不自己撑 */}
            <label className="mname" data-v={`${form.name || t('my.hero.namePh')} `} title={t('my.hero.nameTip')} data-tour="name">
              <input ref={nameRef} size={1} value={form.name} maxLength={NAME_MAX} placeholder={t('my.hero.namePh')}
                     aria-label={t('my.hero.nameAria')} autoComplete="off" spellCheck={false}
                     onChange={e => set({ name: e.target.value })} />
            </label>
            {st
              ? <span className={cn('tag', st.tone)}><i className={cn(running && 'live')} />{t(st.labelKey)}</span>
              : <span className="tag">{t('my.hero.notCreated')}</span>}
            {mine?.pub.viaAgy && <AgyTag />}
          </div>
          <div className="meta">
            {exists ? [
              mine.pub.model ?? t('term.noModel'),
              t('wb.meta.beat', { iv: base.intervalCode }),
              base.wakeWindow ? t('wb.meta.window', { win: base.wakeWindow.replace('-', '–') }) : t('detail.allDayWake'),
              t('wb.meta.round', { n: mine.pub.roundNo }),
            ].join(' · ') : t('my.hero.metaNew')}
          </div>
        </div>
        {exists ? (
          <div className="pnl">
            <b className={cn('big nf', mine.pub.pnlPct >= 0 ? 'up' : 'dn')}><PnlPct value={mine.pub.pnlPct} /></b>
            <div className="sub"><span>{t('term.equity')} <b>{fmtNum(mine.pub.equity)}</b></span><span>{t('arena.initial')}</span></div>
          </div>
        ) : (
          <button type="button" className="btn plain" onClick={() => setTour(true)}><CircleHelp className="ic" />{t('trader.tourBtn')}</button>
        )}
      </section>

      {mine?.pub.pausedReason && <div className="note w mt-4"><TriangleAlert className="ic" /><div>{mine.pub.pausedReason}</div></div>}

      {exists ? (
        <>
          {/* 心跳条：看的是已经存下的那份配置 */}
          <HeartbeatStrip traderId={mine.pub.id} intervalCode={mine.pub.intervalCode} wakeWindow={mine.pub.wakeWindow}
                          running={running} idleText={t('my.hb.stopped')} nextWakeAt={panel?.nextWakeAt ?? null}
                          mine refreshKey={panel}
                          extra={{
                            k: t('my.hb.today'), v: t('my.hb.todayN', { n: todayN }),
                            s: todayWakes.map(([k, n]) => `${kindLabel(k, true, mine.pub.intervalCode)} ${n}`).join(' · ')
                              || t('my.hb.todayNone'),
                          }} />

          {/* 动作一排：运行开关 + 三个动作 + 配置引导 / 去工作台 */}
          <div className="macts">
            <Seg value={running ? 'RUN' : 'PAUSE'} label={t('my.act.powerAria')} onChange={power}
                 options={[
                   { value: 'RUN', label: <><i className={cn(running && 'on')} />{t('my.act.run')}</> },
                   { value: 'PAUSE', label: t('my.act.pause') },
                 ]} />
            <button type="button" className={cn('btn', busy === 'wake' && 'busy')} disabled={busy != null || !!panel?.wakeBlockedReason}
                    title={panel?.wakeBlockedReason ?? undefined} onClick={() => runAction('wake', () => traderApi.wake(mine.pub.id))}>
              <Zap className="ic" /><span>{t('term.manualWake')}</span>
            </button>
            {/* 有一条留言还没念完时按钮是墨色的 */}
            <button type="button" className={cn('btn', panel?.note && 'on')} aria-expanded={noteOpen} onClick={toggleNote}>
              <MessageCircle className="ic" />{t('my.act.note')}
            </button>
            <button type="button" className={cn('btn', busy === 'review' && 'busy')} disabled={busy != null || !!panel?.reviewBlockedReason}
                    title={panel?.reviewBlockedReason ?? undefined} onClick={() => runAction('review', () => traderApi.review(mine.pub.id))}>
              <NotebookPen className="ic" /><span>{t('term.reviewNow')}</span>
            </button>
            <span className="sp" />
            <button type="button" className="btn plain" onClick={() => setTour(true)}><CircleHelp className="ic" />{t('trader.tourBtn')}</button>
            <Link className="btn ink" to={`/arena/${mine.pub.id}`}>{t('my.act.workbench')}<ArrowRight className="ic" /></Link>
          </div>
          <div className={cn('col', noteOpen && 'open')}>
            <div>
              {panel && (
                <div className="mnote blk">
                  <div>
                    <div className="lead">{panel.note ? t('my.note.current', { n: panel.noteRounds }) : t('my.note.lead')}</div>
                    <label className="inp ta">
                      <textarea rows={2} value={noteText} maxLength={panel.noteMaxChars} placeholder={t('my.note.ph')}
                                aria-label={t('my.act.note')} onChange={e => setNoteText(e.target.value)} />
                      <span className="cnt">{noteText.length} / {panel.noteMaxChars}</span>
                    </label>
                  </div>
                  <div className="rr">
                    <span>{t('my.note.for')}</span>
                    <Stepper value={noteRounds} onChange={setNoteRounds} min={1} max={panel.noteMaxRounds}
                             label={t('my.note.for')} lessLabel={t('my.note.less')} moreLabel={t('my.note.more')} />
                    <span>{t('my.note.wakes')}</span>
                    {panel.note && (
                      <button type="button" className="btn" disabled={busy != null}
                              onClick={() => { setNoteOpen(false); runAction('note', () => traderApi.clearNote(mine.pub.id)); }}>{t('my.note.clear')}</button>
                    )}
                    <button type="button" className="btn ink" disabled={busy != null || !noteText.trim()}
                            onClick={() => { setNoteOpen(false); runAction('note', () => traderApi.saveNote(mine.pub.id, noteText.trim(), noteRounds)); }}>
                      {t('my.act.note')}
                    </button>
                  </div>
                </div>
              )}
            </div>
          </div>
        </>
      ) : (
        <div className="steps3 blk">
          {[1, 2, 3].map(n => (
            <div key={n}><b className="nf">{n}</b><span>{t(`my.steps.s${n}`)}</span><em>{t(`my.steps.s${n}Sub`)}</em></div>
          ))}
        </div>
      )}

      <div className="mbody">
        <nav className="midx" aria-label={t('my.idx.aria')}>
          {INDEX.filter(x => exists || !x.own).map(x => (
            <a key={x.id} href={`#${secId(x.id)}`}
               className={cn(active === x.id && 'on', dirty.some(d => d.id === x.id) && 'dirty', x.red && 'red')}
               onClick={e => { e.preventDefault(); goSection(x.id); }}>
              <span className="no">{x.no}</span>{t(`my.idx.${x.id}`)}<i />
            </a>
          ))}
          <p>{t('my.idx.dirtyCap')}</p>
        </nav>

        <div className="mmain">
          {exists && <ExperienceLedgerSection id={secId('ledger')} traderId={mine.pub.id} />}
          {exists && <RulerSection id={secId('ruler')} traderId={mine.pub.id} />}
          {exists && <ShadowSection id={secId('shadow')} traderId={mine.pub.id} />}

          <section id={secId('coins')} className="msec" data-tour="symbols">
            <SecHead no="01" title={t('my.idx.coins')} desc={t('my.coins.desc', { n: TRADER_SYMBOLS.length, max: MAX_SYMBOLS })} />
            <CoinStage selected={selected} onToggle={toggleSymbol} />
          </section>

          <section id={secId('beat')} className="msec">
            <SecHead no="02" title={t('my.idx.beat')} desc={t('my.beat.desc')} />
            <div data-tour="interval">
              <Seg value={form.intervalCode} onChange={iv => set({ intervalCode: iv })} label={t('my.beat.aria')}
                   options={INTERVALS.map(iv => ({ value: iv, label: iv }))} />
              <p className="hint">{t('my.beat.hint', { iv: form.intervalCode, n: perDay, note: t(`my.beat.note.${form.intervalCode}`) })}</p>
            </div>
            <div className="swg" data-tour="wake-window">
              <SwitchRow checked={win != null}
                         title={win ? t('my.window.onTitle') : t('my.window.offTitle')}
                         desc={win ? t('my.window.onDesc') : t('my.window.offDesc')}
                         onChange={on => {
                           if (!on && win) setLastWin(win);
                           set({ wakeWindow: on ? windowText(lastWin) : null });
                         }} />
              {/* 时间尺收着的时候也挂着，开合才有动画 */}
              <div className={cn('col', win && 'open')}>
                <div><WakeRuler win={win ?? lastWin} onChange={w => set({ wakeWindow: windowText(w) })} /></div>
              </div>
              <p className={cn('hint', win && (win.from === win.to || perDay === 0) && 'dn')}>
                {!win ? t('my.window.readAll', { iv: form.intervalCode, n: perDay })
                  : win.from === win.to ? t('my.window.readSame')
                    : perDay === 0 ? t('my.window.readNone', { iv: form.intervalCode })
                      : t('my.window.read', {
                        from: minToHm(win.from), to: minToHm(win.to), n: perDay,
                        cross: win.from > win.to ? t('my.window.cross') : '',
                      })}
              </p>
            </div>
          </section>

          <section id={secId('spec')} className="msec">
            <SecHead no="03" title={t('my.idx.spec')} desc={t('my.spec.desc')} />
            <div className="two2">
              <div className="fld" data-tour="leverage">
                <div className="fl"><span>{t('my.spec.lev')}</span><span>{t('my.spec.levSub')}</span></div>
                <b className="bigv nf">
                  {form.spec.leverageMin === form.spec.leverageMax
                    ? `${form.spec.leverageMin}×` : `${form.spec.leverageMin}× – ${form.spec.leverageMax}×`}
                </b>
                <RangeRail values={[form.spec.leverageMin, form.spec.leverageMax]}
                           onChange={([lo, hi]) => setSpec({ leverageMin: lo, leverageMax: hi })}
                           pos={v => posOf(v, LEV_T)} val={p => snapLev(valueAt(p, LEV_T))} step={(v, d) => snapLev(v + d)}
                           ticks={LEV_T.map(v => [v, `${v}×`])} text={v => `${v}×`}
                           labels={[t('my.spec.levMinAria'), t('my.spec.levMaxAria')]} />
              </div>
              <div className="fld" data-tour="margin">
                <div className="fl"><span>{t('my.spec.margin')}</span><span>{t('my.spec.marginSub', { max: MARGIN_MAX })}</span></div>
                <b className="bigv nf">{fmtPct(form.spec.marginPctMax)}</b>
                <Slider nodes={MAR_T} value={form.spec.marginPctMax} onChange={v => setSpec({ marginPctMax: v })}
                        snap={snapMargin} step={stepMargin} tick={v => `${v}%`} text={fmtPct} label={t('my.spec.marginAria')} />
              </div>
            </div>
            <div className="conseq blk">
              <div>
                <div className="k">{t('my.spec.maxMargin')}</div>
                <div className="v nf">{fmtNum(BASE_EQUITY * form.spec.marginPctMax / 100, 0)}<small>U</small></div>
              </div>
              <div>
                <div className="k">{t('my.spec.maxNotional', { lev: form.spec.leverageMax })}</div>
                <div className="v nf">{fmtNum(BASE_EQUITY * form.spec.marginPctMax / 100 * form.spec.leverageMax, 0)}<small>U</small></div>
              </div>
            </div>
            <p className="hint">{t('my.spec.hint')}</p>
            <div className="swg" data-tour="position-rules">
              <SwitchRow checked={form.spec.allowMultiPosition} onChange={v => setSpec({ allowMultiPosition: v })}
                         title={t('cfg.multiPos')} desc={t('my.spec.multiDesc')} />
              <SwitchRow checked={form.spec.allowHedge} onChange={v => setSpec({ allowHedge: v })} disabled={!form.spec.allowMultiPosition}
                         title={t('cfg.hedge')} desc={form.spec.allowMultiPosition ? t('my.spec.hedgeDesc') : t('cfg.hedgeNeedMulti')} />
            </div>
          </section>

          <section id={secId('alert')} className="msec">
            <SecHead no="04" title={t('my.idx.alert')} />
            <SwitchRow checked={form.alertEnabled} onChange={v => set({ alertEnabled: v })} title={t('my.alert.title')} desc={t('my.alert.desc')} />
            <div className={cn('asub blk', !form.alertEnabled && 'dim')}>
              <div className="fld">
                <div className="fl"><span>{t('my.alert.mult')}</span><span>{t('my.alert.multSub')}</span></div>
                <b className="bigv nf">×{form.alertThresholdMult.toFixed(1)}</b>
                <Slider nodes={SENS_T} value={form.alertThresholdMult} onChange={v => set({ alertThresholdMult: v })}
                        snap={snapSens} step={(v, d) => snapSens(v + d * 0.1)} tick={v => `×${v.toFixed(1)}`}
                        text={v => `×${v.toFixed(1)}`} label={t('my.alert.multAria')} disabled={!form.alertEnabled} />
              </div>
              {/* 每个选中币的生效阈值 = 平台基准 × 系数；基准还没取到的币不列 */}
              <div className="thr">
                {selected.filter(s => alertBase[s] != null).map(s => {
                  const cfg = COIN_MAP[s];
                  const Icon = cfg.icon;
                  return <span key={s}><Icon className="ci" />{cfg.name} {(alertBase[s] * Math.max(1, form.alertThresholdMult)).toFixed(2)}%</span>;
                })}
              </div>
              <p className="hint">{t('my.alert.hint')}</p>
            </div>
            <SwitchRow checked={form.equityDropPct != null} onChange={v => set({ equityDropPct: v ? DROP_DEFAULT : null })}
                       title={t('my.alert.dropTitle')} desc={t('my.alert.dropDesc')} />
            <div className={cn('asub blk', form.equityDropPct == null && 'dim')}>
              <div className="fld">
                <div className="fl"><span>{t('my.alert.dropPct')}</span><span>{t('my.alert.dropPctSub')}</span></div>
                <b className="bigv nf">{form.equityDropPct ?? DROP_DEFAULT}%</b>
                <Slider nodes={DROP_T} value={form.equityDropPct ?? DROP_DEFAULT} onChange={v => set({ equityDropPct: v })}
                        snap={snapDrop} step={(v, d) => snapDrop(v + d)} tick={v => `${v}%`}
                        text={v => `${v}%`} label={t('my.alert.dropAria')} disabled={form.equityDropPct == null} />
              </div>
              <p className="hint">{t('my.alert.dropHint')}</p>
            </div>
            <div className="swg">
              <SwitchRow checked={form.reviewEnabled} onChange={v => set({ reviewEnabled: v })} title={t('cfg.reviewOn')} desc={t('my.alert.reviewDesc')} />
              <SwitchRow checked={form.learnedRestrictionHold} onChange={v => set({ learnedRestrictionHold: v })}
                         title={t('cfg.restrictionHold')} desc={t('my.alert.restrictDesc')} />
            </div>
          </section>

          <section id={secId('model')} className="msec" data-tour="byok">
            <SecHead no="05" title={t('my.idx.model')}>
              {!onAgy && <Link to="/ai" className="linkb d">{t('cfg.manageEndpoints')}</Link>}
            </SecHead>
            {/* 只有管理员有这一排：走端点库里的端点，还是交给服务器上的 agy 跑。切回 agy 时回到存着的那个模型 */}
            {isAdmin && (
              <Seg className="runby" label={t('my.model.runBy')} value={onAgy ? 'agy' : 'endpoint'}
                   onChange={v => set({ agyModel: v === 'agy' ? (base.agyModel ?? '') : null })}
                   options={[{ value: 'endpoint', label: t('my.model.byEndpoint') }, { value: 'agy', label: 'agy & MCP' }]} />
            )}
            {onAgy ? (
              <>
                {agyError ? (
                  <div className="note w"><TriangleAlert className="ic" /><div>{agyError}</div></div>
                ) : (
                  <div className="ep">
                    <Select className="wide" label={t('my.model.agyModel')} value={form.agyModel ?? ''} options={agyOptions}
                            placeholder={agyModels ? t('my.model.agyPick') : t('my.model.agyLoading')}
                            onChange={v => set({ agyModel: v })} />
                  </div>
                )}
                <p className="hint">{t('my.model.agyHint')}</p>
                <div className="swg">
                  <SwitchRow checked={form.webSearchEnabled} onChange={v => set({ webSearchEnabled: v })}
                             title={t('my.model.search')} desc={t('my.model.agySearchDesc')} />
                </div>
              </>
            ) : (
              <>
                <LlmEndpointSelect endpoints={endpoints} value={form.llmEndpointId} onChange={id => set({ llmEndpointId: id })} className="ep" />
                <p className="hint">{t('my.model.hint')}</p>
                {/* 端点列表到手了才摆这个开关：没到手时分不清端点开没开搜索 */}
                {endpoints.length > 0 && (
                  <div className="swg">
                    <SwitchRow checked={endpointSearch && form.webSearchEnabled} onChange={v => set({ webSearchEnabled: v })}
                               disabled={!endpointSearch} title={t('my.model.search')}
                               desc={endpointSearch ? t('my.model.searchDesc') : t('my.model.searchNeedEndpoint')} />
                  </div>
                )}
              </>
            )}
          </section>

          <PromptSection form={form} set={set} defaultInstructions={defaultInstructions} traderId={traderId} />

          <Toolbox agy={onAgy} />

          {/* 删掉后回 /my-trader：剩下的第一个，一个不剩就新建 */}
          {exists && (
            <DangerZone mine={mine} busy={busy != null}
                        onReset={carry => void run('reset', () => traderApi.reset(mine.pub.id, carry), t('toast.reset'), load)}
                        onDelete={name => void run('delete', () => traderApi.remove(mine.pub.id, name), t('toast.deleted'),
                          () => navigate('/my-trader', { replace: true }))} />
          )}
        </div>
      </div>

      {/* 保存条：有改动（或还没创建）才从底边升起来；跑引导时也亮着，好让最后一步指得到它 */}
      <div className={cn('msave', (!exists || dirty.length > 0 || tour) && 'on')} role="status" data-tour="save">
        <div className="t">
          <b>{exists ? t('my.save.dirty', { count: dirty.length }) : t('my.save.notCreated')}</b>
          <span>{exists ? dirty.map(d => t(`my.idx.${d.id}`)).join(' · ') : t(onAgy ? 'my.save.createSubAgy' : 'my.save.createSub')}</span>
        </div>
        {exists && (
          <button type="button" className="btn plain" disabled={dirty.length === 0 || busy != null} onClick={() => setForm(base)}>
            {t('my.save.discard')}
          </button>
        )}
        <button type="button" className={cn('btn go2', busy === 'save' && 'busy')} disabled={busy != null || (exists && dirty.length === 0)} onClick={save}>
          <span>{exists ? t('cfg.save') : t('cfg.create')}</span>
        </button>
      </div>
    </div>
  );
}

function SecHead({ no, title, desc, children }: { no?: string; title: string; desc?: string; children?: ReactNode }) {
  return (
    <div className="msec-h">
      <h2>{no && <span className="no">{no}</span>}{title}</h2>
      {desc && <span className="d">{desc}</span>}
      {children}
    </div>
  );
}

/** 交易指令 + 平台系统提示词预览（跟着上面的配置实时变，变了的行闪一下）；traderId 是这页的 trader，新建页为 null */
function PromptSection({ form, set, defaultInstructions, traderId }: {
  form: TraderUpsertRequest; set: (patch: Partial<TraderUpsertRequest>) => void; defaultInstructions: string;
  traderId: number | null;
}) {
  const { t } = useTranslation('ai');
  const [template, setTemplate] = useState<string[]>([]);
  const [open, setOpen] = useState(false);
  // 行号 → 闪了几次；单双数换着用两份一样的动画，连着变两次也能重播
  const [flash, setFlash] = useState<Record<number, number>>({});
  const prevRef = useRef<string[] | null>(null);
  const taRef = useRef<HTMLTextAreaElement>(null);

  // 与唤醒组装同一份文本，所见即所得。拖滑杆时连着变，停下来再拉；只认最后一次请求
  useEffect(() => {
    let stale = false;
    const timer = setTimeout(() => {
      traderApi.promptTemplate(form.intervalCode, form.symbols || 'BTCUSDT', form.spec, form.wakeWindow)
        .then(v => { if (!stale) setTemplate(v.split('\n')); })
        .catch(() => { if (!stale) setTemplate([]); });
    }, 300);
    return () => {
      stale = true;
      clearTimeout(timer);
    };
  }, [form.intervalCode, form.symbols, form.spec, form.wakeWindow]);

  useEffect(() => {
    const prev = prevRef.current;
    prevRef.current = template;
    if (!prev || prev.length === 0) return;
    const changed = template.map((l, i) => l !== prev[i] ? i : -1).filter(i => i >= 0);
    if (changed.length === 0) return;
    setFlash(f => {
      const next = { ...f };
      for (const i of changed) next[i] = (next[i] ?? 0) + 1;
      return next;
    });
    const timer = setTimeout(() => setFlash({}), 1500);
    return () => clearTimeout(timer);
  }, [template]);

  const prompt = form.customPrompt ?? '';
  // 指令框跟着内容长高
  useLayoutEffect(() => {
    const el = taRef.current!;
    el.style.height = 'auto';
    el.style.height = `${el.scrollHeight}px`;
  }, [prompt]);

  const isDefault = !!defaultInstructions && prompt === defaultInstructions;
  return (
    <section id={secId('prompt')} className="msec" data-tour="prompt">
      <SecHead no="06" title={t('my.idx.prompt')} desc={t('my.prompt.desc')} />
      <div className="prow">
        <span className={cn('tag', !isDefault && 'o')}>{isDefault ? t('my.prompt.isDefault') : t('my.prompt.edited')}</span>
        <span>
          {/* 重置会整段替换，要再点一次才生效 */}
          <SureButton className="btn sm" sureLabel={t('cfg.resetSure')} disabled={!defaultInstructions || isDefault}
                      onConfirm={() => set({ customPrompt: defaultInstructions })}>
            <RotateCcw className="ic" />{t('cfg.resetDefaultPrompt')}
          </SureButton>
          {/* 提示词生成：对话式写出交易指令，写完复制回这个框；带上是为哪个 trader 写的 */}
          <Link to={traderId == null ? '/prompt-gen' : `/prompt-gen?trader=${traderId}`} className="btn sm">
            <Sparkles className="ic" />{t('cfg.genPrompt')}
          </Link>
        </span>
      </div>
      <label className="inp ta">
        <textarea ref={taRef} value={prompt} maxLength={PROMPT_MAX} placeholder={t('cfg.customPromptPh')}
                  aria-label={t('my.idx.prompt')} onChange={e => set({ customPrompt: e.target.value })} />
      </label>
      <div className="meter">
        <span>{fmtNum(prompt.length, 0)} / {fmtNum(PROMPT_MAX, 0)}</span>
        <i><b style={{ transform: `scaleX(${prompt.length / PROMPT_MAX})` }} /></i>
        <span>{t('my.prompt.live')}</span>
      </div>
      <div className="pv">
        <button type="button" className="pv-h" aria-expanded={open} onClick={() => setOpen(o => !o)}>
          <Lock className="ic" />{t('my.prompt.sys')}<span className="sub">{t('my.prompt.sysSub')}</span>
          <ChevronRight className="ic chev" />
        </button>
        <div className={cn('col', open && 'open')}>
          <div>
            <div className="pv-b">
              {template.map((line, i) => (
                <div key={i} className={cn('pv-l', flash[i] && (flash[i] % 2 ? 'flash' : 'flash2'))}>
                  <span className="ln">{i + 1}</span><span>{line || ' '}</span>
                </div>
              ))}
            </div>
          </div>
        </div>
      </div>
    </section>
  );
}

/** 工具箱：它每次醒来拿到的全部工具，默认收着 */
function Toolbox({ agy }: { agy: boolean }) {
  const { t } = useTranslation('ai');
  const [open, setOpen] = useState(false);
  const groups = [
    { key: 'trade', tools: TRADE_TOOLS },
    // 用 agy 跑的，联网搜索是 agy 自带的那个
    { key: 'data', tools: agy ? DATA_TOOLS.map(id => id === 'web_search' ? 'search_web' : id) : DATA_TOOLS },
  ] as const;
  return (
    <section id={secId('tools')} className="msec">
      <SecHead title={t('my.idx.tools')} desc={t('skills.summary', { trade: TRADE_TOOLS.length, data: DATA_TOOLS.length })} />
      <button type="button" className="btn" aria-expanded={open} onClick={() => setOpen(o => !o)}>
        {open ? t('my.tools.close') : t('my.tools.open', { n: TRADE_TOOLS.length + DATA_TOOLS.length })}
      </button>
      <div className={cn('col', open && 'open')}>
        <div>
          {groups.map(g => (
            <div key={g.key} className="tool-g">
              <b>{t(`skills.${g.key}`)}</b><span>{t(`skills.${g.key}Hint`)}</span>
              {g.tools.map(id => (
                <div key={id} className="tool">
                  <b>{toolName(id)}<small>{id}</small></b>
                  <span><Trans ns="ai" i18nKey={`skills.desc.${id}`} components={[<b />]} /></span>
                </div>
              ))}
            </div>
          ))}
          <p className="hint">{t('skills.foot')}</p>
        </div>
      </div>
    </section>
  );
}

/** 危险区：重置要按住一会儿，删除要打对名字；两个都撤不回 */
function DangerZone({ mine, busy, onReset, onDelete }: {
  mine: TraderOwnerView; busy: boolean; onReset: (carry: boolean) => void; onDelete: (name: string) => void;
}) {
  const { t } = useTranslation('ai');
  const [carry, setCarry] = useState(true);
  const [holding, setHolding] = useState(false);
  const [delName, setDelName] = useState('');
  const timer = useRef<number | null>(null);
  useEffect(() => () => { if (timer.current != null) clearTimeout(timer.current); }, []);

  const startHold = () => {
    if (busy || timer.current != null) return;
    setHolding(true);
    timer.current = window.setTimeout(() => {
      timer.current = null;
      setHolding(false);
      onReset(carry);
    }, HOLD_MS);
  };
  const stopHold = () => {
    if (timer.current != null) clearTimeout(timer.current);
    timer.current = null;
    setHolding(false);
  };
  const holdKey = (e: KeyboardEvent) => {
    if ((e.key === ' ' || e.key === 'Enter') && !e.repeat) {
      e.preventDefault();
      startHold();
    }
  };

  return (
    <section id={secId('danger')} className="msec">
      <SecHead title={t('my.idx.danger')} desc={t('my.danger.desc')} />
      <div className="drow">
        <div>
          <b>{t('trader.reset')}</b>
          <p>{t('my.danger.resetDesc', { round: mine.pub.roundNo + 1 })}</p>
          <label className="ck">
            <input type="checkbox" checked={carry} onChange={e => setCarry(e.target.checked)} />
            {t('my.danger.carry')}
          </label>
        </div>
        {/* 按住才生效：底下一层红从左往右填满，中途松手退回 */}
        <button type="button" className={cn('btn risk hold', holding && 'holding')} disabled={busy}
                style={{ '--hold': `${HOLD_MS}ms` } as CSSProperties}
                onPointerDown={startHold} onPointerUp={stopHold} onPointerLeave={stopHold} onPointerCancel={stopHold}
                onKeyDown={holdKey} onKeyUp={stopHold}>
          <span>{holding ? t('my.danger.holding') : t('my.danger.hold')}</span>
        </button>
      </div>
      <div className="drow">
        <div>
          <b>{t('trader.delete')}</b>
          <p>{t('trader.deleteWarn')}</p>
          <label className="inp sm">
            <input value={delName} maxLength={NAME_MAX} autoComplete="off" onChange={e => setDelName(e.target.value)}
                   placeholder={t('my.danger.delPh', { name: mine.pub.name })} aria-label={t('my.danger.delAria')} />
          </label>
        </div>
        {/* 名字一字不差才点得动；后端也拦一道 */}
        <button type="button" className="btn danger" disabled={busy || delName.trim() !== mine.pub.name}
                onClick={() => onDelete(delName.trim())}>
          <Trash2 className="ic" />{t('my.danger.del')}
        </button>
      </div>
    </section>
  );
}
