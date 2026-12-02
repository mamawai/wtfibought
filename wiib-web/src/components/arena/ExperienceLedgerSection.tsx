import { useCallback, useEffect, useState } from 'react';
import { Trans, useTranslation } from 'react-i18next';
import { ChevronRight, Loader2, Pin, RefreshCw } from 'lucide-react';
import { traderApi } from '../../api';
import { useToast } from '../ui/use-toast';
import { Tabs } from '../ui/tabs';
import { SureButton } from '../SureButton';
import { cn, fmtSigned } from '../../lib/utils';
import type { TraderExperience, TraderExperienceGroup, TraderExperienceTally } from '../../types';

type Tab = 'active' | 'findings' | 'retired';
const TABS: Tab[] = ['active', 'findings', 'retired'];

/** 说明面板收起后记住，下次进来不再自动展开 */
const HELP_KEY = 'wiib-ledger-help-closed';

/** 种类标签的颜色：规律绿、待验证灰、没做到黄、给你的提醒橙 */
const KIND_TONE: Record<TraderExperience['kind'], string> = { RULE: 'g', HYPOTHESIS: '', GAP: 'w', FINDING: 'o' };

/** 会转正的假设只在这两格；失败判定、失败处理、盈利处理三格不再新增，存量的留着但不转正 */
const PROMOTABLE: TraderExperience['slot'][] = ['ENTRY', 'RISK'];

/** 这条在不在用：自己在用，归进的大类也在用 */
function live(e: TraderExperience, groups: Map<number, TraderExperienceGroup>): boolean {
  return e.status === 'ACTIVE' && (e.groupId == null || groups.get(e.groupId)?.status === 'ACTIVE');
}

/** 条目在哪个页签：随大类停用的条目算已停用 */
function inTab(e: TraderExperience, tab: Tab, groups: Map<number, TraderExperienceGroup>): boolean {
  if (tab === 'retired') return !live(e, groups);
  return live(e, groups) && (tab === 'findings') === (e.kind === 'FINDING');
}

/** 它现在看不看得到这条（后端给的 shown）；看不到的说一句什么时候才看得到 */
function stateOf(e: TraderExperience): string {
  if (e.status === 'RETIRED') return 'off';
  if (e.kind === 'FINDING') return 'me';
  if (e.shown) return 'on';
  if (e.kind === 'GAP') return 'gap';
  return PROMOTABLE.includes(e.slot) ? 'hyp' : 'stay';
}

/** 在用的大类它现在看不看得到；看不到的说一句什么时候才看得到 */
function groupStateOf(g: TraderExperienceGroup, members: TraderExperience[]): string {
  if (g.shown) return 'on';
  if (g.kind === 'GAP') return 'gap';
  return members.some(m => PROMOTABLE.includes(m.slot)) ? 'hyp' : 'stay';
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
 * 配置台的「经验账本」一节（样式见 MyTrader.css .le / .lgp / .lhelp）：三个页签（经验 / 给你的提醒 / 已停用）+ 一块能收起的说明。
 * 有大类时先列大类（点开看下面的条目），再列没归类的。统一复盘后代码记账，这里只管不写——条目正文和大类都来自模型的复盘
 *
 * @param traderId 看的是哪个 trader 的账本（只有主人能看能改）
 */
export function ExperienceLedgerSection({ id, traderId }: { id: string; traderId: number }) {
  const { t } = useTranslation(['ai', 'common']);
  const { toast } = useToast();
  const [rows, setRows] = useState<TraderExperience[] | null>(null);
  const [groups, setGroups] = useState<TraderExperienceGroup[]>([]);
  const [loadError, setLoadError] = useState(false);
  // 正在操作的：条目是 e+编号，大类是 g+编号（两张表的编号会撞）
  const [busy, setBusy] = useState<string | null>(null);
  const [tab, setTab] = useState<Tab>('active');
  const [helpOpen, setHelpOpen] = useState(() => localStorage.getItem(HELP_KEY) !== '1');
  // 正在填停用理由的那一条或那个大类，键同上
  const [retiring, setRetiring] = useState<string | null>(null);
  const [reason, setReason] = useState('');
  // 点开了的大类
  const [opened, setOpened] = useState<Set<number>>(() => new Set());

  const load = useCallback(() => {
    setLoadError(false);
    traderApi.experiences(traderId)
      .then(l => { setRows(l.entries); setGroups(l.groups); })
      .catch(() => setLoadError(true));
  }, [traderId]);
  useEffect(() => { load(); }, [load]);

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
      load();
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

  const all = rows ?? [];
  const byId = new Map(groups.map(g => [g.id, g]));
  const list = all.filter(e => inTab(e, tab, byId));
  // 这一页列的大类：经验页是在用的，已停用页是停用的
  const tabGroups = tab === 'findings' ? [] : groups.filter(g => (g.status === 'ACTIVE') === (tab === 'active'));
  // 挂着大类的列在大类下面：经验页是大类里在用的，已停用页是随大类停用的；自己停用的不挂大类，单列
  const grouped = (e: TraderExperience) => e.groupId != null;
  const singles = list.filter(e => !grouped(e));

  return (
    <section id={id} className="msec">
      <div className="msec-h">
        <h2>{t('ledger.title')}</h2>
        <span className="d">{t('ledger.desc')}</span>
      </div>
      <div className="lg-h">
        <Tabs value={tab} onChange={k => { setTab(k); setRetiring(null); }}
              items={TABS.map(k => ({ value: k, label: t(`ledger.tab.${k}`), count: rows ? all.filter(e => inTab(e, k, byId)).length : undefined }))} />
        <button type="button" className="linkb" aria-expanded={helpOpen} onClick={toggleHelp}>
          {helpOpen ? t('ledger.helpClose') : t('ledger.helpOpen')}
        </button>
      </div>
      <div className={cn('col', helpOpen && 'open')}><div><LedgerHelp /></div></div>

      {loadError ? (
        <div className="empty">
          <b>{t('ledger.loadFailed')}</b>
          <button type="button" className="btn" onClick={load}><RefreshCw className="ic" />{t('ledger.retry')}</button>
        </div>
      ) : rows == null ? (
        <div className="empty"><Loader2 className="ic animate-spin" /></div>
      ) : list.length === 0 && tabGroups.length === 0 ? (
        <div className="empty"><b>{all.length === 0 ? t('ledger.empty') : t(`ledger.emptyTab.${tab}`)}</b></div>
      ) : (
        <div>
          {tabGroups.map(g => {
            const members = list.filter(e => grouped(e) && e.groupId === g.id);
            const open = opened.has(g.id);
            return (
              <div key={g.id} className="lgp">
                <GroupHead g={g} members={members} open={open} onToggle={() => toggleGroup(g.id)} ops={groupOps(g)} />
                <div className={cn('col', open && 'open')}>
                  <div>
                    <div className="lgp-m">
                      {members.map(e => <LedgerRow key={e.id} e={e} member gated={tab === 'retired'} ops={entryOps(e)} />)}
                    </div>
                  </div>
                </div>
              </div>
            );
          })}
          {tabGroups.length > 0 && singles.length > 0 && (
            <h3 className="lgp-u">{t(tab === 'retired' ? 'ledger.retiredAlone' : 'ledger.ungrouped')}</h3>
          )}
          {singles.map(e => <LedgerRow key={e.id} e={e} member={false} gated={false} ops={entryOps(e)} />)}
        </div>
      )}
    </section>
  );
}

/**
 * 一个大类：点开按钮（大类 · 几条）和种类、方向标签一排（右边能点的按钮）→ 类名 → 停用原因 → 合起来的账、它现在看不看得到。
 * 在用的能钉住、停用、拆开；停用的能恢复（下面还有随它停用的条目才行）、删除
 */
function GroupHead({ g, members, open, onToggle, ops }: {
  g: TraderExperienceGroup; members: TraderExperience[]; open: boolean; onToggle: () => void; ops: RowOps;
}) {
  const { t } = useTranslation(['ai', 'common']);
  const retired = g.status === 'RETIRED';
  return (
    <div className="le">
      <div className="le-h">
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
        <span>{retired ? t('ledger.state.off') : t(`ledger.group.state.${groupStateOf(g, members)}`)}</span>
      </div>
      {ops.retiring && <RetireInput ops={ops} />}
    </div>
  );
}

/**
 * 一条经验：标签一排（右边能点的按钮）→ 正文 → 证据 / 停用原因 → 名下单子的账、它用过几次、它现在看不看得到。
 * member：列在大类下面，种类、方向和看不看得到跟着大类，这里不重复，账也只列累计；gated：随大类停用的，没有按钮（去大类上恢复）
 */
function LedgerRow({ e, member, gated, ops }: { e: TraderExperience; member: boolean; gated: boolean; ops: RowOps }) {
  const { t } = useTranslation(['ai', 'common']);
  const retired = e.status === 'RETIRED';
  const finding = e.kind === 'FINDING';
  // 删除只给已停用的和给你的提醒；在用的经验先停用
  const del = (
    <SureButton className="btn sm" idleClassName="plain" sureLabel={t('ledger.deleteSure')} title={t('ledger.deleteConfirm')} onConfirm={ops.onDelete}>
      {t('ledger.delete')}
    </SureButton>
  );
  return (
    <div className="le">
      <div className="le-h">
        {!member && <span className={cn('tag', KIND_TONE[e.kind])} title={t(`ledger.kindTip.${e.kind}`)}>{t(`ledger.kind.${e.kind}`)}</span>}
        {!finding && (
          <>
            <span className="tag" title={t('ledger.slotTip')}>{t(`ledger.slot.${e.slot}`)}</span>
            {!member && <span className="tag" title={t(`ledger.dirTip.${e.direction}`)}>{t(`ledger.dir.${e.direction}`)}</span>}
            <span className="tag">{e.playType ?? t('ledger.general')}</span>
          </>
        )}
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
        {!finding && <Tally kind={e.kind} direction={e.direction} tl={e.tally} seg={!member && e.segmentNo > 0} group={false} />}
        {!finding && e.citedOpen + e.citedHold > 0 && (
          <span>{t('ledger.cited', { open: t('ledger.times', { count: e.citedOpen }), hold: t('ledger.times', { count: e.citedHold }) })}</span>
        )}
        {!member && <span>{t(`ledger.state.${stateOf(e)}`)}</span>}
      </div>
      {ops.retiring && <RetireInput ops={ops} />}
    </div>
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
  kind: TraderExperience['kind']; direction: TraderExperience['direction']; tl: TraderExperienceTally; seg: boolean; group: boolean;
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

/** 说明：有什么用 → 一条经验怎么来的（名下记哪些单子、代码怎么转正降级停用、大类）→ 你要做的 */
function LedgerHelp() {
  const { t } = useTranslation('ai');
  return (
    <div className="lhelp blk">
      <h4>{t('ledger.help.useTitle')}</h4>
      <div className="two">
        <div><b>{t('ledger.help.use1Title')}</b><span>{t('ledger.help.use1')}</span></div>
        <div><b>{t('ledger.help.use2Title')}</b><span>{t('ledger.help.use2')}</span></div>
      </div>
      <h4>{t('ledger.help.flowTitle')}</h4>
      <div className="flow">
        {[1, 2, 3, 4].map(n => (
          <div key={n}><b>{t(`ledger.help.step${n}`)}</b><span>{t(`ledger.help.step${n}Sub`)}</span></div>
        ))}
      </div>
      <p className="mt-3">{t('ledger.help.under')}</p>
      <p className="mt-1.5">{t('ledger.help.auto')}</p>
      <p className="mt-1.5"><span className="tag b sm">{t('ledger.help.groupTag')}</span> {t('ledger.help.group')}</p>
      <p className="mt-1.5">{t('ledger.help.manage')}</p>
      <p className="mt-1.5"><span className="tag w sm">{t('ledger.kind.GAP')}</span> {t('ledger.help.gap')}</p>
      <p className="mt-1.5"><span className="tag o sm">{t('ledger.kind.FINDING')}</span> {t('ledger.help.finding')}</p>
      <h4>{t('ledger.help.todoTitle')}</h4>
      <div className="todo">
        {['finding', 'promoted', 'pin', 'group', 'full', 'delete'].map(k => (
          <div key={k}><b>{t(`ledger.help.todo.${k}Title`)}</b><span>{t(`ledger.help.todo.${k}`)}</span></div>
        ))}
      </div>
      <p className="mt-3.5">{t('ledger.help.foot')}</p>
    </div>
  );
}
