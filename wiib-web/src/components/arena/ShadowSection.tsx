import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Loader2, RefreshCw } from 'lucide-react';
import { traderApi } from '../../api';
import { cn, fmtDateTime, fmtSigned } from '../../lib/utils';
import type { TraderShadow } from '../../types';
import { px, sideText } from './traderTools';

/** 出了结果的那几张合起来：几张、合计几 R */
function tally(rows: TraderShadow[]): { n: number; r: number } {
  return { n: rows.length, r: rows.reduce((sum, s) => sum + (s.r ?? 0), 0) };
}

/**
 * 配置台的「影子单」一节（样式沿用 MyTrader.css 的 .rl）：它认真考虑过但没真做的单子，和代码按 K 线算出来的结果。
 * 只给主人看，trader 自己看不到这些结果。上面一句合计（出了结果的、做多的、做空的各几张几 R），下面逐张列
 *
 * @param traderId 看的是哪个 trader 的（只有主人能看）
 */
export function ShadowSection({ id, traderId }: { id: string; traderId: number }) {
  const { t } = useTranslation('ai');
  const [rows, setRows] = useState<TraderShadow[] | null>(null);
  const [failed, setFailed] = useState(false);

  const load = useCallback(() => {
    traderApi.shadows(traderId).then(v => { setRows(v); setFailed(false); }).catch(() => setFailed(true));
  }, [traderId]);
  useEffect(() => { load(); }, [load]);
  const retry = () => {
    setFailed(false);
    load();
  };

  const settled = rows?.filter(s => s.status === 'SETTLED') ?? [];
  const all = tally(settled);
  const long = tally(settled.filter(s => s.side === 'LONG'));
  const short = tally(settled.filter(s => s.side === 'SHORT'));

  return (
    <section id={id} className="msec rl">
      <div className="msec-h">
        <h2>{t('shadow.title')}</h2>
        <span className="d">{t('shadow.desc')}</span>
      </div>
      {failed ? (
        <div className="empty">
          <b>{t('shadow.loadFailed')}</b>
          <button type="button" className="btn" onClick={retry}><RefreshCw className="ic" />{t('ledger.retry')}</button>
        </div>
      ) : rows == null ? (
        <div className="empty"><Loader2 className="ic animate-spin" /></div>
      ) : rows.length === 0 ? (
        <div className="empty"><b>{t('shadow.empty')}</b></div>
      ) : (
        <>
          <p className="hint">
            {t('shadow.total', {
              n: all.n, r: fmtSigned(all.r), longN: long.n, longR: fmtSigned(long.r), shortN: short.n, shortR: fmtSigned(short.r),
              open: rows.filter(s => s.status === 'OPEN').length, unfilled: rows.filter(s => s.status === 'UNFILLED').length,
              noData: rows.filter(s => s.status === 'NO_DATA').length,
            })}
          </p>
          <table className="tbl">
            <thead>
              <tr>
                <th>{t('shadow.placed')}</th>
                <th>{t('shadow.order')}</th>
                <th className="r">{t('shadow.entry')}</th>
                <th className="r">{t('shadow.stop')}</th>
                <th className="r">{t('shadow.target')}</th>
                <th>{t('shadow.result')}</th>
                <th className="r">R</th>
              </tr>
            </thead>
            <tbody>
              {rows.map(s => (
                <tr key={s.id}>
                  <td className="nf">{fmtDateTime(s.placedAt)}</td>
                  <td>
                    {s.symbol} {sideText(s.side)}
                    {/* 为什么不真做：它写的原话 */}
                    <span className="sub">
                      {s.whyNot}
                      {s.ledgerRef != null && ` · #${s.ledgerRef}`}
                    </span>
                  </td>
                  <td className="r nf">{s.limitPrice != null ? t('args.limit', { p: px(s.limitPrice) }) : px(s.entryPrice)}</td>
                  <td className="r nf">{px(s.stopPrice)}</td>
                  <td className="r nf">{px(s.targetPrice)}</td>
                  <td>
                    {s.status === 'SETTLED' ? t(`shadow.outcome.${s.outcome}`) : t(`shadow.status.${s.status}`)}
                    {s.exitPrice != null && <span className="sub">@ {px(s.exitPrice)}</span>}
                  </td>
                  <td className={cn('r nf', s.r != null && s.r !== 0 && (s.r > 0 ? 'up' : 'dn'))}>
                    {s.r == null ? '—' : fmtSigned(s.r)}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="hint">{t('shadow.hint')}</p>
        </>
      )}
    </section>
  );
}
