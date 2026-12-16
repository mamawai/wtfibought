import { useState } from 'react';
import { Link } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { Loader2, RefreshCw, X } from 'lucide-react';
import { Select } from '../ui/select';
import { cn, fmtDateTime, fmtSigned, fmtSignedUsd } from '../../lib/utils';
import type { TraderExperience, TraderShadow } from '../../types';
import { px, sideText } from './traderTools';

type SideFilter = 'all' | TraderShadow['side'];
/** VOID＝没有结果可算的：限价没成交，或 K 线不全算不出 */
type StateFilter = 'all' | 'SETTLED' | 'OPEN' | 'VOID';

/** 「为什么不做」超过这么多字才收成两行、给一个展开 */
const WHY_FOLD = 64;

/** 几张、赚的几张、亏的几张、合计几 R；有钱的几张、合计净多少（早期没填数量的没有钱）；只数出了结果的 */
interface Sum { n: number; win: number; loss: number; r: number; priced: number; pnl: number }

function sum(rows: TraderShadow[]): Sum {
  return rows.reduce((acc, s) => {
    const r = s.r ?? 0;
    return {
      n: acc.n + 1, win: acc.win + (r > 0 ? 1 : 0), loss: acc.loss + (r < 0 ? 1 : 0), r: acc.r + r,
      priced: acc.priced + (s.pnl != null ? 1 : 0), pnl: acc.pnl + (s.pnl ?? 0),
    };
  }, { n: 0, win: 0, loss: 0, r: 0, priced: 0, pnl: 0 });
}

function stateOf(s: TraderShadow): Exclude<StateFilter, 'all'> {
  return s.status === 'SETTLED' ? 'SETTLED' : s.status === 'OPEN' ? 'OPEN' : 'VOID';
}

/** 它填的账本编号：这一条还在本局账本里就能点过去，不在了只是个号 */
function RefLink({ id, known, onEntry }: { id: number; known: boolean; onEntry: (id: number) => void }) {
  const { t } = useTranslation('ai');
  if (!known) return <span className="ref nf">#{id}</span>;
  return <button type="button" className="linkb ref nf" title={t('shadow.rule.toEntry')} onClick={() => onEntry(id)}>#{id}</button>;
}

/**
 * 账本页的「影子单」页签（样式见 TraderBook.css .st / .sh）：它认真考虑过但没真做的单子，和模拟盘按真单规则跑出来的结果。
 * 只给主人看，trader 自己看不到逐张的结果。几格合计 → 按它填的规矩编号合起来的小表 → 筛选 → 逐张列（窄屏一张一张叠着排）。
 * 每张标着是哪一轮记的（点时间去工作台那一轮）、进没进过每日反思
 *
 * @param rows    本局的影子单，新的在前；null=还没取到
 * @param entries 本局账本的条目，按编号查正文用
 * @param refs    只看填了这几条编号的；null=不限
 * @param onEntry 去经验账本页签找这一条
 */
export function ShadowPanel({ traderId, rows, failed, onRetry, entries, refs, onRefs, onEntry }: {
  traderId: number;
  rows: TraderShadow[] | null;
  failed: boolean;
  onRetry: () => void;
  entries: Map<number, TraderExperience>;
  refs: number[] | null;
  onRefs: (refs: number[] | null) => void;
  onEntry: (id: number) => void;
}) {
  const { t } = useTranslation('ai');
  const [side, setSide] = useState<SideFilter>('all');
  const [state, setState] = useState<StateFilter>('all');
  const [symbol, setSymbol] = useState('all');
  // 「为什么不做」点开看全文的那几张
  const [unfolded, setUnfolded] = useState<Set<number>>(() => new Set());

  if (failed) {
    return (
      <div className="empty">
        <b>{t('shadow.loadFailed')}</b>
        <button type="button" className="btn" onClick={onRetry}><RefreshCw className="ic" />{t('ledger.retry')}</button>
      </div>
    );
  }
  if (rows == null) return <div className="empty"><Loader2 className="ic animate-spin" /></div>;
  if (rows.length === 0) return <div className="empty"><b>{t('shadow.empty')}</b><span>{t('shadow.emptySub')}</span></div>;

  const settled = rows.filter(s => s.status === 'SETTLED');
  const all = sum(settled);
  const long = sum(settled.filter(s => s.side === 'LONG'));
  const short = sum(settled.filter(s => s.side === 'SHORT'));
  const open = rows.filter(s => s.status === 'OPEN').length;
  const voided = rows.length - settled.length - open;

  // 按它填的编号合起来：填过的每个编号一行，张数多的在前；没填编号的垫底
  const byRule = new Map<number, TraderShadow[]>();
  for (const s of settled) {
    if (s.ledgerRef != null) byRule.set(s.ledgerRef, [...(byRule.get(s.ledgerRef) ?? []), s]);
  }
  const rules = [...byRule.entries()].map(([ref, list]) => ({ ref, ...sum(list) })).sort((a, b) => b.n - a.n || a.ref - b.ref);
  const unfiled = sum(settled.filter(s => s.ledgerRef == null));

  const symbols = [...new Set(rows.map(s => s.symbol))].sort();
  const shown = rows.filter(s => (refs == null || (s.ledgerRef != null && refs.includes(s.ledgerRef)))
    && (side === 'all' || s.side === side)
    && (state === 'all' || stateOf(s) === state)
    && (symbol === 'all' || s.symbol === symbol));
  const toggleFold = (id: number) => setUnfolded(prev => {
    const next = new Set(prev);
    if (!next.delete(id)) next.add(id);
    return next;
  });
  const tone = (r: number) => r > 0 ? 'up' : r < 0 ? 'dn' : undefined;

  return (
    <div>
      <div className="st blk">
        <div>
          <div className="k">{t('shadow.stat.settled')}</div>
          <div className={cn('v nf', tone(all.r))}>{fmtSigned(all.r)}R</div>
          <div className="s">
            {all.priced > 0 ? t('shadow.stat.money', { count: all.n, pnl: fmtSignedUsd(all.pnl) }) : t('shadow.stat.cards', { count: all.n })}
          </div>
        </div>
        <div>
          <div className="k">{t('shadow.stat.long')}</div>
          <div className={cn('v nf', tone(long.r))}>{fmtSigned(long.r)}R</div>
          <div className="s">{t('shadow.stat.cards', { count: long.n })}</div>
        </div>
        <div>
          <div className="k">{t('shadow.stat.short')}</div>
          <div className={cn('v nf', tone(short.r))}>{fmtSigned(short.r)}R</div>
          <div className="s">{t('shadow.stat.cards', { count: short.n })}</div>
        </div>
        <div>
          <div className="k">{t('shadow.stat.open')}</div>
          <div className="v nf">{open}</div>
          <div className="s">{t('shadow.stat.openSub')}</div>
        </div>
        <div>
          <div className="k">{t('shadow.stat.void')}</div>
          <div className="v nf">{voided}</div>
          <div className="s">{t('shadow.stat.voidSub')}</div>
        </div>
      </div>
      <p className="hint">{t('shadow.rHelp')}</p>

      {settled.length > 0 && (
        <>
          <h3 className="sh3">{t('shadow.rule.title')}</h3>
          <p className="hint">{t('shadow.rule.hint')}</p>
          <table className="tbl rule">
            <thead>
              <tr>
                <th>{t('shadow.rule.ref')}</th>
                <th className="r">{t('shadow.rule.n')}</th>
                <th className="r">{t('shadow.rule.win')}</th>
                <th className="r">{t('shadow.rule.loss')}</th>
                <th className="r">{t('shadow.rule.r')}</th>
              </tr>
            </thead>
            <tbody>
              {rules.map(x => (
                <tr key={x.ref}>
                  <td>
                    <div className="tx">
                      <RefLink id={x.ref} known={entries.has(x.ref)} onEntry={onEntry} />
                      <span>{entries.get(x.ref)?.text ?? t('shadow.rule.gone')}</span>
                    </div>
                  </td>
                  <td className="r nf">
                    <button type="button" className="linkb" title={t('shadow.rule.toCards')} onClick={() => onRefs([x.ref])}>{x.n}</button>
                  </td>
                  <td className="r nf">{x.win}</td>
                  <td className="r nf">{x.loss}</td>
                  <td className={cn('r nf', tone(x.r))}>{fmtSigned(x.r)}</td>
                </tr>
              ))}
              {unfiled.n > 0 && (
                <tr>
                  <td><div className="tx"><span>{t('shadow.rule.unfiled')}</span></div></td>
                  <td className="r nf">{unfiled.n}</td>
                  <td className="r nf">{unfiled.win}</td>
                  <td className="r nf">{unfiled.loss}</td>
                  <td className={cn('r nf', tone(unfiled.r))}>{fmtSigned(unfiled.r)}</td>
                </tr>
              )}
            </tbody>
          </table>
        </>
      )}

      <h3 className="sh3">{t('shadow.list.title')}</h3>
      <div className="bkf">
        <Select className="sm" label={t('shadow.filter.side')} value={side} onChange={setSide}
                options={(['all', 'LONG', 'SHORT'] as const).map(k => ({ value: k, label: k === 'all' ? t('shadow.filter.sideAll') : sideText(k) }))} />
        <Select className="sm" label={t('shadow.filter.state')} value={state} onChange={setState}
                options={(['all', 'SETTLED', 'OPEN', 'VOID'] as const).map(k => ({ value: k, label: t(`shadow.filter.state_${k}`) }))} />
        {symbols.length > 1 && (
          <Select className="sm" label={t('shadow.filter.symbol')} value={symbol} onChange={setSymbol}
                  options={[{ value: 'all', label: t('shadow.filter.symbolAll') }, ...symbols.map(s => ({ value: s, label: s }))]} />
        )}
        {refs != null && (
          <button type="button" className="tag ink" onClick={() => onRefs(null)}>
            {t('shadow.filter.refs', { refs: refs.map(r => `#${r}`).join(' ') })}<X className="ic" aria-label={t('shadow.filter.refsClear')} />
          </button>
        )}
      </div>

      {shown.length === 0 ? (
        <div className="empty"><b>{t('shadow.filter.none')}</b></div>
      ) : (
        <div>
          <div className="sh h" aria-hidden="true">
            <span>{t('shadow.placed')}</span>
            <span>{t('shadow.order')}</span>
            <span className="r">{t('shadow.entry')}</span>
            <span className="r">{t('shadow.stop')}</span>
            <span className="r">{t('shadow.target')}</span>
            <span>{t('shadow.result')}</span>
            <span className="r">R</span>
          </div>
          {shown.map(s => {
            const wordy = s.whyNot.length > WHY_FOLD;
            const folded = wordy && !unfolded.has(s.id);
            return (
              <div key={s.id} className="sh">
                <div className="c-when nf">
                  {/* 时间点一下去工作台：记下它的那一轮 */}
                  <Link className="linkb" to={`/arena/${traderId}?at=${s.wakeTime}&sym=${s.symbol}`} title={t('shadow.toRound')}>
                    {fmtDateTime(s.placedAt)}
                  </Link>
                </div>
                <div className="c-ord">
                  <b>{s.symbol} {sideText(s.side)}</b>
                  <span className="qty nf">{s.quantity != null ? t('shadow.qty', { qty: px(s.quantity) }) : t('shadow.noQty')}</span>
                  {s.ledgerRef != null && <RefLink id={s.ledgerRef} known={entries.has(s.ledgerRef)} onEntry={onEntry} />}
                  {/* 为什么不真做：它写的原话 */}
                  <p className={cn('why', folded && 'clamp')}>{s.whyNot}</p>
                  {wordy && (
                    <button type="button" className="linkb more" aria-expanded={!folded} onClick={() => toggleFold(s.id)}>
                      {folded ? t('shadow.whyMore') : t('shadow.whyLess')}
                    </button>
                  )}
                </div>
                <div className="c-px r nf" data-k={t('shadow.entry')}>{s.limitPrice != null ? t('args.limit', { p: px(s.limitPrice) }) : px(s.entryPrice)}</div>
                <div className="c-px r nf" data-k={t('shadow.stop')}>{px(s.stopPrice)}</div>
                <div className="c-px r nf" data-k={t('shadow.target')}>{px(s.targetPrice)}</div>
                <div className="c-res">
                  {s.status === 'SETTLED' ? t(`shadow.outcome.${s.outcome}`) : t(`shadow.status.${s.status}`)}
                  {s.exitPrice != null && <span className="nf"> @ {px(s.exitPrice)}</span>}
                  {s.pnl != null && (
                    <span className={cn('pnl nf', tone(s.pnl))}>{t('shadow.pnl', { pnl: fmtSignedUsd(s.pnl) })}</span>
                  )}
                  {s.status === 'SETTLED' && (
                    <span className="sub">
                      {s.settledAt != null && <span className="nf">{fmtDateTime(s.settledAt)}</span>}
                      {s.settledAt != null && ' '}
                      {t(s.reviewId != null ? 'shadow.reviewed' : 'shadow.notReviewed')}
                    </span>
                  )}
                </div>
                <div className={cn('c-r r nf', s.r != null && tone(s.r))}>{s.r == null ? '—' : fmtSigned(s.r)}</div>
              </div>
            );
          })}
        </div>
      )}
      <details className="how">
        <summary>{t('shadow.howTitle')}</summary>
        <div><p>{t('shadow.hint')}</p></div>
      </details>
    </div>
  );
}
