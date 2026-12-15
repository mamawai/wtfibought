import { useEffect, useState } from 'react';
import { Trans, useTranslation } from 'react-i18next';
import { ChevronRight, Loader2, Pin, RefreshCw } from 'lucide-react';
import { traderApi } from '../../api';
import { useToast } from '../ui/use-toast';
import { Select } from '../ui/select';
import { Tabs } from '../ui/tabs';
import { SureButton } from '../SureButton';
import { cn, fmtSigned } from '../../lib/utils';
import type { TraderExperience, TraderExperienceGroup, TraderExperienceTally, TraderLedger, TraderShadow } from '../../types';

type Tab = 'active' | 'findings' | 'retired';
const TABS: Tab[] = ['active', 'findings', 'retired'];

type Kind = TraderExperience['kind'];
type Direction = TraderExperience['direction'];
type KindFilter = 'all' | 'RULE' | 'HYPOTHESIS' | 'GAP';
type DirFilter = 'all' | Direction;
type SeenFilter = 'all' | 'on' | 'off';
type Sort = 'default' | 'under' | 'net' | 'cited';
interface Filters { kind: KindFilter; dir: DirFilter; seen: SeenFilter; sort: Sort }
const NO_FILTER: Filters = { kind: 'all', dir: 'all', seen: 'all', sort: 'default' };

/** 说明面板收起后记住，下次进来不再自动展开 */
const HELP_KEY = 'wiib-ledger-help-closed';

/** 种类标签的颜色：规律绿、待验证灰、没做到黄、给你的提醒橙 */
const KIND_TONE: Record<Kind, string> = { RULE: 'g', HYPOTHESIS: '', GAP: 'w', FINDING: 'o' };

/** 会转正的假设只在这两格；失败判定、失败处理、盈利处理三格不再新增，存量的留着但不转正 */
const PROMOTABLE: TraderExperience['slot'][] = ['ENTRY', 'RISK'];

/** 转正要名下满这么多笔，概览里数「还不到」的用 */
const PROMOTE_TRADES = 5;

/**
 * 填了某一条编号的影子单合起来：n、r 是进过每日反思、出了结果的几张和合计几 R（它在账本里看到的半句数的就是这些），
 * wait 是还没进每日反思的几张（还开着的，或出了结果还没轮到反思的）
 */
interface ShadowSum { n: number; r: number; wait: number }
const NO_SHADOW: ShadowSum = { n: 0, r: 0, wait: 0 };

/** 进过每日反思、出了结果的影子单：它在账本里看到的数只算这些 */
function reviewed(s: TraderShadow): boolean {
  return s.status === 'SETTLED' && s.reviewId != null;
}

function sumByRef(shadows: TraderShadow[]): Map<number, ShadowSum> {
  const out = new Map<number, ShadowSum>();
  for (const s of shadows) {
    if (s.ledgerRef == null || s.status === 'UNFILLED' || s.status === 'NO_DATA') continue;
    const cur = out.get(s.ledgerRef) ?? { ...NO_SHADOW };
    if (reviewed(s)) {
      cur.n++;
      cur.r += s.r ?? 0;
    } else {
      cur.wait++;
    }
    out.set(s.ledgerRef, cur);
  }
  return out;
}

function sumOf(ids: number[], byRef: Map<number, ShadowSum>): ShadowSum {
  return ids.reduce((acc, id) => {
    const s = byRef.get(id);
    return s ? { n: acc.n + s.n, r: acc.r + s.r, wait: acc.wait + s.wait } : acc;
  }, NO_SHADOW);
}

/** 这条在不在用：自己在用，归进的大类也在用 */
function live(e: TraderExperience, groups: Map<number, TraderExperienceGroup>): boolean {
  return e.status === 'ACTIVE' && (e.groupId == null || groups.get(e.groupId)?.status === 'ACTIVE');
}

/** 条目在哪个页签：随大类停用的条目算已停用 */
function inTab(e: TraderExperience, tab: Tab, groups: Map<number, TraderExperienceGroup>): boolean {
  if (tab === 'retired') return !live(e, groups);
  return live(e, groups) && (tab === 'findings') === (e.kind === 'FINDING');
}

/** 它现在看不看得到这条（后端给的 shown）；看不到的说一句什么时候才看得到。kind 是算数的那个种类：归了大类的跟大类 */
function stateOf(e: TraderExperience, kind: Kind): string {
  if (e.status === 'RETIRED') return 'off';
  if (kind === 'FINDING') return 'me';
  if (e.shown) return 'on';
  if (kind === 'GAP') return 'gap';
  return PROMOTABLE.includes(e.slot) ? 'hyp' : 'stay';
}

/** 在用的大类它现在看不看得到；看不到的说一句什么时候才看得到 */
function groupStateOf(g: TraderExperienceGroup, members: TraderExperience[]): string {
  if (g.shown) return 'on';
  if (g.kind === 'GAP') return 'gap';
  return members.some(m => PROMOTABLE.includes(m.slot)) ? 'hyp' : 'stay';
}

/** 排序用的那个数：名下几笔（执行缺口是碰到几次）、合计盈亏、被它引用几次 */
function sortKey(e: TraderExperience, kind: Kind, sort: Sort): number {
  if (sort === 'net') return e.tally.net;
  if (sort === 'cited') return e.citedOpen + e.citedHold;
  return kind === 'GAP' ? e.tally.kept + e.tally.broken : e.tally.under;
}

/** 一条或一个大类能做的事：钉住、停用（先填理由）、恢复、删除 */
interface RowOps {
  busy: boolean;
  retiring: boolean;
  reason: string;
  onReason: (v: string) => void;
  onPin: () => void;
  onRetire: () => void;
  onRetireOk: () => void;
  onRetireCancel: () => void;
  onRevive: () => void;
  onDelete: () => void;
}

/**
 * 账本页的「经验账本」页签（样式见 TraderBook.css .le / .lgp / .lhelp）：一句概览 → 三个小页签（经验 / 给你的提醒 / 已停用）
 * 和筛选排序 → 一块能收起的说明 → 条目。有大类时先列大类（点开看下面的条目），再列没归类的；筛了或排了序就不分大类、平着列。
 * 每条前面是它的编号（trader 在结论里引用的就是这个号），后面跟着填了它的影子单合起来的账。
 * 每日反思后代码记账，这里只管不写——条目正文和大类都来自模型的复盘
 *
 * @param data     本局的大类和条目；null=还没取到
 * @param shadows  本局的影子单，算每条后面那半句用；null=还没取到，那半句先不显示
 * @param focus    要找的那一条的编号：切到它所在的页签、点开它的大类、滚到它
 * @param onShadows 去影子单页签只看填了这几条编号的
 */
export function LedgerPanel({ traderId, data, failed, onReload, shadows, focus, onShadows }: {
  traderId: number;
  data: TraderLedger | null;
  failed: boolean;
  onReload: () => void;
  shadows: TraderShadow[] | null;
  focus: number | null;
  onShadows: (refs: number[]) => void;
}) {
  const { t } = useTranslation(['ai', 'common']);
  const { toast } = useToast();
  // 正在操作的：条目是 e+编号，大类是 g+编号（两张表的编号会撞）
  const [busy, setBusy] = useState<string | null>(null);
  const [tab, setTab] = useState<Tab>('active');
  const [filters, setFilters] = useState<Filters>(NO_FILTER);
  const [helpOpen, setHelpOpen] = useState(() => localStorage.getItem(HELP_KEY) !== '1');
  // 正在填停用理由的那一条或那个大类，键同上
  const [retiring, setRetiring] = useState<string | null>(null);
  const [reason, setReason] = useState('');
  // 点开了的大类
  const [opened, setOpened] = useState<Set<number>>(() => new Set());
  // 已经带到过的那一条：同一个编号只带一次，之后用户自己切页签、收大类不再拽回去
  const [led, setLed] = useState<number | null>(null);

  const rows = data?.entries ?? null;
  const groups = data?.groups ?? [];
  const all = rows ?? [];
  const byId = new Map(groups.map(g => [g.id, g]));

  const target = focus != null ? all.find(e => e.id === focus) : undefined;
  if (target && led !== target.id) {
    setLed(target.id);
    setTab(TABS.find(k => inTab(target, k, byId)) ?? 'active');
    setFilters(NO_FILTER);
    if (target.groupId != null) setOpened(s => new Set(s).add(target.groupId!));
  }
  // 大类展开有个过渡，等它展开完再滚
  useEffect(() => {
    if (led == null) return;
    const timer = setTimeout(() => {
      document.getElementById(`le-${led}`)?.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }, 260);
    return () => clearTimeout(timer);
  }, [led]);

  const toggleHelp = () => {
    const open = !helpOpen;
    setHelpOpen(open);
    localStorage.setItem(HELP_KEY, open ? '0' : '1');
  };
  const toggleGroup = (gid: number) => setOpened(s => {
    const next = new Set(s);
    if (!next.delete(gid)) next.add(gid);
    return next;
  });

  const act = async (key: string, action: () => Promise<unknown>) => {
    setBusy(key);
    try {
      await action();
      onReload();
    } catch (e) {
      toast((e as Error).message || t('toast.actionFailed'), 'error');
    } finally {
      setBusy(null);
    }
  };
  const opsOf = (key: string, api: {
    pin: () => Promise<unknown>; retire: (reason: string) => Promise<unknown>;
    revive: () => Promise<unknown>; del: () => Promise<unknown>;
  }): RowOps => ({
    busy: busy === key,
    retiring: retiring === key,
    reason,
    onReason: setReason,
    onPin: () => void act(key, api.pin),
    onRetire: () => { setRetiring(key); setReason(t('ledger.retireDefault')); },
    onRetireOk: () => {
      if (!reason.trim()) return;
      setRetiring(null);
      void act(key, () => api.retire(reason.trim()));
    },
    onRetireCancel: () => setRetiring(null),
    onRevive: () => void act(key, api.revive),
    onDelete: () => void act(key, api.del),
  });
  const entryOps = (e: TraderExperience) => opsOf(`e${e.id}`, {
    pin: () => traderApi.pinExperience(traderId, e.id, !e.pinned),
    retire: r => traderApi.retireExperience(traderId, e.id, r),
    revive: () => traderApi.reviveExperience(traderId, e.id),
    del: () => traderApi.deleteExperience(traderId, e.id),
  });
  const groupOps = (g: TraderExperienceGroup) => opsOf(`g${g.id}`, {
    pin: () => traderApi.pinExperienceGroup(traderId, g.id, !g.pinned),
    retire: r => traderApi.retireExperienceGroup(traderId, g.id, r),
    revive: () => traderApi.reviveExperienceGroup(traderId, g.id),
    del: () => traderApi.deleteExperienceGroup(traderId, g.id),
  });

  // 算数的种类和方向：归进在用大类的跟大类，别的是自己的
  const eff = (e: TraderExperience): { kind: Kind; direction: Direction } => {
    const g = e.groupId != null ? byId.get(e.groupId) : undefined;
    return g && g.status === 'ACTIVE' ? { kind: g.kind, direction: g.direction } : { kind: e.kind, direction: e.direction };
  };
  const byRef = shadows ? sumByRef(shadows) : null;

  const list = all.filter(e => inTab(e, tab, byId));
  // 这一页列的大类：经验页是在用的，已停用页是停用的
  const tabGroups = tab === 'findings' ? [] : groups.filter(g => (g.status === 'ACTIVE') === (tab === 'active'));
  // 挂着大类的列在大类下面：经验页是大类里在用的，已停用页是随大类停用的；自己停用的不挂大类，单列
  const grouped = (e: TraderExperience) => e.groupId != null;
  const singles = list.filter(e => !grouped(e));

  // 筛选和排序只管「经验」这一页；动了任何一项就不分大类、平着列
  const flat = tab === 'active' && (filters.kind !== 'all' || filters.dir !== 'all' || filters.seen !== 'all' || filters.sort !== 'default');
  const flatList = !flat ? [] : list
    .filter(e => {
      const x = eff(e);
      return (filters.kind === 'all' || x.kind === filters.kind)
        && (filters.dir === 'all' || x.direction === filters.dir)
        && (filters.seen === 'all' || e.shown === (filters.seen === 'on'));
    })
    .sort((a, b) => filters.sort === 'default' ? 0 : sortKey(b, eff(b).kind, filters.sort) - sortKey(a, eff(a).kind, filters.sort));

  // 概览：它现在看得到几条，待验证的几条、其中名下还不到转正笔数的几条
  const lessons = all.filter(e => live(e, byId) && e.kind !== 'FINDING');
  const seen = lessons.filter(e => e.shown);
  const waiting = lessons.filter(e => eff(e).kind === 'HYPOTHESIS');
  // 页尾按方向的合计：进过每日反思的全部影子单，填没填编号都算
  const done = (shadows ?? []).filter(reviewed);
  const sideSum = (side: TraderShadow['side']) => {
    const of = done.filter(s => s.side === side);
    return { n: of.length, r: fmtSigned(of.reduce((sum, s) => sum + (s.r ?? 0), 0)) };
  };

  const rowOf = (e: TraderExperience, opts: { member: boolean; gated: boolean; groupNo?: number }) => {
    const x = eff(e);
    return (
      <LedgerRow key={e.id} e={e} kind={x.kind} direction={x.direction} member={opts.member} gated={opts.gated} groupNo={opts.groupNo}
                 focused={led === e.id} shadow={byRef?.get(e.id)} onShadows={() => onShadows([e.id])} ops={entryOps(e)} />
    );
  };

  return (
    <div>
      {lessons.length > 0 && (
        <p className="lsum">
          <Trans ns="ai" i18nKey="ledger.overview" components={{ b: <b /> }}
                 values={{
                   seen: seen.length,
                   rules: seen.filter(e => eff(e).kind === 'RULE').length,
                   gaps: seen.filter(e => eff(e).kind === 'GAP').length,
                   waiting: waiting.length,
                   thin: waiting.filter(e => e.tally.under < PROMOTE_TRADES).length,
                   need: PROMOTE_TRADES,
                 }} />
        </p>
      )}
      <div className="lg-h">
        <Tabs value={tab} onChange={k => { setTab(k); setRetiring(null); }}
              items={TABS.map(k => ({ value: k, label: t(`ledger.tab.${k}`), count: rows ? all.filter(e => inTab(e, k, byId)).length : undefined }))} />
        <button type="button" className="linkb" aria-expanded={helpOpen} onClick={toggleHelp}>
          {helpOpen ? t('ledger.helpClose') : t('ledger.helpOpen')}
        </button>
      </div>
      <div className={cn('col', helpOpen && 'open')}><div><LedgerHelp /></div></div>

      {tab === 'active' && list.length > 0 && (
        <div className="bkf">
          <Select className="sm" label={t('ledger.filter.kind')} value={filters.kind} onChange={kind => setFilters(f => ({ ...f, kind }))}
                  options={(['all', 'RULE', 'HYPOTHESIS', 'GAP'] as const).map(k => ({ value: k, label: k === 'all' ? t('ledger.filter.kindAll') : t(`ledger.kind.${k}`) }))} />
          <Select className="sm" label={t('ledger.filter.dir')} value={filters.dir} onChange={dir => setFilters(f => ({ ...f, dir }))}
                  options={(['all', 'OPPORTUNITY', 'RESTRICTION', 'EXECUTION'] as const).map(k => ({ value: k, label: k === 'all' ? t('ledger.filter.dirAll') : t(`ledger.dir.${k}`) }))} />
          <Select className="sm" label={t('ledger.filter.seen')} value={filters.seen} onChange={v => setFilters(f => ({ ...f, seen: v }))}
                  options={(['all', 'on', 'off'] as const).map(k => ({ value: k, label: t(`ledger.filter.seen_${k}`) }))} />
          <Select className="sm" label={t('ledger.sort.label')} value={filters.sort} onChange={sort => setFilters(f => ({ ...f, sort }))}
                  options={(['default', 'under', 'net', 'cited'] as const).map(k => ({ value: k, label: t(`ledger.sort.${k}`) }))} />
          {flat && <button type="button" className="linkb" onClick={() => setFilters(NO_FILTER)}>{t('ledger.filter.clear')}</button>}
        </div>
      )}

      {failed ? (
        <div className="empty">
          <b>{t('ledger.loadFailed')}</b>
          <button type="button" className="btn" onClick={onReload}><RefreshCw className="ic" />{t('ledger.retry')}</button>
        </div>
      ) : rows == null ? (
        <div className="empty"><Loader2 className="ic animate-spin" /></div>
      ) : list.length === 0 && tabGroups.length === 0 ? (
        <div className="empty"><b>{all.length === 0 ? t('ledger.empty') : t(`ledger.emptyTab.${tab}`)}</b></div>
      ) : flat ? (
        flatList.length === 0
          ? <div className="empty"><b>{t('ledger.filter.none')}</b></div>
          : <div>{flatList.map(e => rowOf(e, { member: false, gated: false, groupNo: e.groupId ?? undefined }))}</div>
      ) : (
        <div>
          {tabGroups.map(g => {
            const members = list.filter(e => grouped(e) && e.groupId === g.id);
            const open = opened.has(g.id);
            const ids = members.map(m => m.id);
            return (
              <div key={g.id} className="lgp">
                <GroupHead g={g} members={members} open={open} onToggle={() => toggleGroup(g.id)} ops={groupOps(g)}
                           shadow={byRef ? sumOf(ids, byRef) : undefined} onShadows={() => onShadows(ids)} />
                <div className={cn('col', open && 'open')}>
                  <div>
                    <div className="lgp-m">
                      {members.map(e => rowOf(e, { member: true, gated: tab === 'retired' }))}
                    </div>
                  </div>
                </div>
              </div>
            );
          })}
          {tabGroups.length > 0 && singles.length > 0 && (
            <h3 className="lgp-u">{t(tab === 'retired' ? 'ledger.retiredAlone' : 'ledger.ungrouped')}</h3>
          )}
          {singles.map(e => rowOf(e, { member: false, gated: false }))}
        </div>
      )}

      {done.length > 0 && (
        <p className="hint">
          {t('ledger.shadowTail', { longN: sideSum('LONG').n, longR: sideSum('LONG').r, shortN: sideSum('SHORT').n, shortR: sideSum('SHORT').r })}
        </p>
      )}
    </div>
  );
}

/**
 * 一个大类：类编号、点开按钮（大类 · 几条）和种类、方向标签一排（右边能点的按钮）→ 类名 → 停用原因 → 合起来的账、影子单、它现在看不看得到。
 * 在用的能钉住、停用、拆开；停用的能恢复（下面还有随它停用的条目才行）、删除
 */
function GroupHead({ g, members, open, onToggle, ops, shadow, onShadows }: {
  g: TraderExperienceGroup; members: TraderExperience[]; open: boolean; onToggle: () => void; ops: RowOps;
  shadow?: ShadowSum; onShadows: () => void;
}) {
  const { t } = useTranslation(['ai', 'common']);
  const retired = g.status === 'RETIRED';
  return (
    <div className="le">
      <div className="le-h">
        <span className="no nf">{t('ledger.groupNo', { id: g.id })}</span>
        <button type="button" className="tag b lgp-t" aria-expanded={open} title={t('ledger.group.tagTip')} onClick={onToggle}>
          <ChevronRight className="ic" />{t('ledger.group.tag', { count: members.length })}
        </button>
        <span className={cn('tag', KIND_TONE[g.kind])} title={t(`ledger.kindTip.${g.kind}`)}>{t(`ledger.kind.${g.kind}`)}</span>
        <span className="tag" title={t(`ledger.dirTip.${g.direction}`)}>{t(`ledger.dir.${g.direction}`)}</span>
        {g.pinned && !retired && <span className="tag ink"><Pin className="ic" />{t('ledger.pinned')}</span>}
        <span className="acts">
          {ops.busy ? <Loader2 className="ic animate-spin mute" /> : retired ? (
            <>
              {members.length > 0 && <button type="button" className="btn sm" onClick={ops.onRevive}>{t('ledger.revive')}</button>}
              <SureButton className="btn sm" idleClassName="plain" sureLabel={t('ledger.deleteSure')} title={t('ledger.group.deleteConfirm')} onConfirm={ops.onDelete}>
                {t('ledger.delete')}
              </SureButton>
            </>
          ) : (
            <>
              <button type="button" className="btn sm" onClick={ops.onPin}>{g.pinned ? t('ledger.unpin') : t('ledger.pin')}</button>
              {!ops.retiring && <button type="button" className="btn sm" onClick={ops.onRetire}>{t('ledger.retire')}</button>}
              <SureButton className="btn sm" idleClassName="plain" sureLabel={t('ledger.group.splitSure')} title={t('ledger.group.splitConfirm')} onConfirm={ops.onDelete}>
                {t('ledger.group.split')}
              </SureButton>
            </>
          )}
        </span>
      </div>
      <p className="tx">{g.name}</p>
      {retired && g.retireReason && <p className="evd">{t('ledger.retiredReasonOf', { v: g.retireReason })}</p>}
      <div className="ft">
        {members.length > 0 && <Tally kind={g.kind} direction={g.direction} tl={g.tally} seg group />}
        <ShadowLine sum={shadow} direction={g.direction} onClick={onShadows} />
        <span>{retired ? t('ledger.state.off') : t(`ledger.group.state.${groupStateOf(g, members)}`)}</span>
      </div>
      {ops.retiring && <RetireInput ops={ops} />}
    </div>
  );
}

/**
 * 一条经验：编号和标签一排（右边能点的按钮）→ 正文 → 证据 / 停用原因 → 名下单子的账、影子单、它用过几次、它现在看不看得到。
 * kind、direction 是算数的那个（归了大类的跟大类）。member：列在大类下面，种类、方向和看不看得到跟着大类，这里不重复，账也只列累计；
 * gated：随大类停用的，没有按钮（去大类上恢复）；groupNo：平着列时标出它归在哪个大类
 */
function LedgerRow({ e, kind, direction, member, gated, groupNo, focused, shadow, onShadows, ops }: {
  e: TraderExperience; kind: Kind; direction: Direction; member: boolean; gated: boolean; groupNo?: number;
  focused: boolean; shadow?: ShadowSum; onShadows: () => void; ops: RowOps;
}) {
  const { t } = useTranslation(['ai', 'common']);
  const retired = e.status === 'RETIRED';
  const finding = kind === 'FINDING';
  // 删除只给已停用的和给你的提醒；在用的经验先停用
  const del = (
    <SureButton className="btn sm" idleClassName="plain" sureLabel={t('ledger.deleteSure')} title={t('ledger.deleteConfirm')} onConfirm={ops.onDelete}>
      {t('ledger.delete')}
    </SureButton>
  );
  return (
    <div id={`le-${e.id}`} className={cn('le', focused && 'hl')}>
      <div className="le-h">
        <span className="no nf" title={t('ledger.noTip')}>#{e.id}</span>
        {!member && <span className={cn('tag', KIND_TONE[kind])} title={t(`ledger.kindTip.${kind}`)}>{t(`ledger.kind.${kind}`)}</span>}
        {!finding && (
          <>
            <span className="tag" title={t('ledger.slotTip')}>{t(`ledger.slot.${e.slot}`)}</span>
            {!member && <span className="tag" title={t(`ledger.dirTip.${direction}`)}>{t(`ledger.dir.${direction}`)}</span>}
            <span className="tag">{e.playType ?? t('ledger.general')}</span>
          </>
        )}
        {groupNo != null && <span className="tag b">{t('ledger.groupNo', { id: groupNo })}</span>}
        {e.pinned && !retired && <span className="tag ink"><Pin className="ic" />{t('ledger.pinned')}</span>}
        {!gated && (
          <span className="acts">
            {ops.busy ? <Loader2 className="ic animate-spin mute" /> : retired ? (
              <>
                <button type="button" className="btn sm" onClick={ops.onRevive}>{t('ledger.revive')}</button>
                {del}
              </>
            ) : finding ? del : (
              <>
                <button type="button" className="btn sm" onClick={ops.onPin}>{e.pinned ? t('ledger.unpin') : t('ledger.pin')}</button>
                {!ops.retiring && <button type="button" className="btn sm" onClick={ops.onRetire}>{t('ledger.retire')}</button>}
              </>
            )}
          </span>
        )}
      </div>
      <p className="tx">{e.text}</p>
      {e.evidence && <p className="evd">{t('ledger.evidenceOf', { v: e.evidence })}</p>}
      {retired && e.retireReason && <p className="evd">{t('ledger.retiredReasonOf', { v: e.retireReason })}</p>}
      <div className="ft">
        {/* 段号从 0 起，大于 0 说明转正或降级过，当前段才和累计不一样 */}
        {!finding && <Tally kind={kind} direction={direction} tl={e.tally} seg={!member && e.segmentNo > 0} group={false} />}
        {!finding && <ShadowLine sum={shadow} direction={direction} onClick={onShadows} />}
        {!finding && e.citedOpen + e.citedHold > 0 && (
          <span>{t('ledger.cited', { open: t('ledger.times', { count: e.citedOpen }), hold: t('ledger.times', { count: e.citedHold }) })}</span>
        )}
        {!member && <span>{t(`ledger.state.${stateOf(e, kind)}`)}</span>}
      </div>
      {ops.retiring && <RetireInput ops={ops} />}
    </div>
  );
}

/**
 * 填了它的影子单那半句，点一下去影子单页签看是哪几张。限制型说「拦下」，别的只说记影子单时填了它；
 * 一张都没有不出。进过每日反思的才算进合计，和它自己在账本里看到的是同一个数
 */
function ShadowLine({ sum, direction, onClick }: { sum?: ShadowSum; direction: Direction; onClick: () => void }) {
  const { t } = useTranslation('ai');
  if (!sum || sum.n + sum.wait === 0) return null;
  return (
    <button type="button" className="shl" title={t('ledger.shadowTip')} onClick={onClick}>
      {sum.n > 0 && (
        <Trans ns="ai" i18nKey={direction === 'RESTRICTION' ? 'ledger.blocked' : 'ledger.shadowCited'} count={sum.n}
               values={{ r: fmtSigned(sum.r) }} components={{ b: <b /> }} />
      )}
      {sum.wait > 0 && <span>{t(sum.n > 0 ? 'ledger.shadowWaitMore' : 'ledger.shadowWait', { count: sum.wait })}</span>}
    </button>
  );
}

/** 停用：填一句理由，回车确定、Esc 取消 */
function RetireInput({ ops }: { ops: RowOps }) {
  const { t } = useTranslation(['ai', 'common']);
  return (
    <div className="rt">
      <label className="inp sm">
        <input value={ops.reason} onChange={ev => ops.onReason(ev.target.value)} maxLength={200} autoFocus
               aria-label={t('ledger.retireReasonAria')}
               onKeyDown={ev => { if (ev.key === 'Enter') ops.onRetireOk(); if (ev.key === 'Escape') ops.onRetireCancel(); }} />
      </label>
      <button type="button" className="btn danger" onClick={ops.onRetireOk} disabled={!ops.reason.trim()}>{t('ledger.retireOk')}</button>
      <button type="button" className="btn" onClick={ops.onRetireCancel}>{t('common:cancel')}</button>
    </div>
  );
}

/**
 * 名下单子的账：规律和假设记钱（限制型记的是违反它的单子），seg 为真再列出当前这一段；执行缺口只记碰到几次、做到几次。
 * group：大类合起来的账（同一笔只算一次），当前段是转正、降级看的那份（不算各条新增时自带的单子）
 */
function Tally({ kind, direction, tl, seg, group }: {
  kind: Kind; direction: Direction; tl: TraderExperienceTally; seg: boolean; group: boolean;
}) {
  const { t } = useTranslation('ai');
  const ns = group ? 'ledger.group' : 'ledger';
  const tip = group ? t('ledger.group.tallyTip') : undefined;
  if (kind === 'GAP') {
    return (
      <span title={tip}>
        <Trans ns="ai" i18nKey={`${ns}.gapTally`} count={tl.kept + tl.broken} values={{ kept: tl.kept }} components={{ b: <b /> }} />
      </span>
    );
  }
  return (
    <>
      <span title={tip}>
        <Trans ns="ai" i18nKey={`${ns}.${direction === 'RESTRICTION' ? 'tallyAgainst' : 'tally'}`} count={tl.under}
               values={{ w: tl.wins, l: tl.losses, net: fmtSigned(tl.net), days: t('ledger.days', { count: tl.days }) }}
               components={{ b: <b /> }} />
      </span>
      {tl.miscited > 0 && <span>{t('ledger.miscited', { count: tl.miscited })}</span>}
      {seg && (
        <span title={group ? t('ledger.group.segmentTip') : undefined}>
          <Trans ns="ai" i18nKey={`${ns}.${kind === 'RULE' ? 'segmentRule' : 'segmentHyp'}`} count={tl.segmentUnder}
                 values={{ net: fmtSigned(tl.segmentNet), days: t('ledger.days', { count: tl.segmentDays }) }} components={{ b: <b /> }} />
        </span>
      )}
    </>
  );
}

/**
 * 说明：这是什么 → 四种标签各是什么 → 一条经验怎么变成规律（四步）→ 每条下面那行小字怎么读 → 你要做什么（三种情况）
 * → 更多细则（收着，点开才看）
 */
function LedgerHelp() {
  const { t } = useTranslation('ai');
  return (
    <div className="lhelp blk">
      <h4>{t('ledger.help.whatTitle')}</h4>
      <p>{t('ledger.help.what')}</p>
      <h4>{t('ledger.help.kindsTitle')}</h4>
      <div className="kinds">
        {(['RULE', 'HYPOTHESIS', 'GAP', 'FINDING'] as const).map(k => (
          <div key={k}>
            <span className={cn('tag sm', KIND_TONE[k])}>{t(`ledger.kind.${k}`)}</span>
            <span>{t(`ledger.help.kind${k}`)}</span>
          </div>
        ))}
      </div>
      <h4>{t('ledger.help.flowTitle')}</h4>
      <ol className="flow">
        {[1, 2, 3, 4].map(n => <li key={n}>{t(`ledger.help.step${n}`)}</li>)}
      </ol>
      <h4>{t('ledger.help.rowTitle')}</h4>
      <ul className="pts">
        {['rowTally', 'rowShadow', 'rowState'].map(k => <li key={k}>{t(`ledger.help.${k}`)}</li>)}
      </ul>
      <h4>{t('ledger.help.todoTitle')}</h4>
      <p>{t('ledger.help.todoLead')}</p>
      <div className="todo">
        {['finding', 'retire', 'pin'].map(k => (
          <div key={k}><b>{t(`ledger.help.todo.${k}Title`)}</b><span>{t(`ledger.help.todo.${k}`)}</span></div>
        ))}
      </div>
      <details className="how">
        <summary>{t('ledger.help.moreTitle')}</summary>
        <div className="more">
          {['tally', 'promote', 'idle', 'group', 'manage', 'delete', 'switch'].map(k => (
            <div key={k}><b>{t(`ledger.help.more.${k}Title`)}</b><span>{t(`ledger.help.more.${k}`)}</span></div>
          ))}
        </div>
      </details>
    </div>
  );
}
