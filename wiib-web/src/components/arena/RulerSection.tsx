import { useCallback, useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Loader2, RefreshCw } from 'lucide-react';
import { traderApi } from '../../api';
import { cn, fmtDateTime, fmtNum, fmtSigned } from '../../lib/utils';
import type { TraderRuler, TraderRulerBucket, TraderRulerDirection, TraderViewHorizon, TraderViewSummary } from '../../types';

/** 一个比例写成「几 / 几」，分母是 0 写破折号 */
function frac(part: number, whole: number): string {
  return whole === 0 ? '—' : `${part} / ${whole}`;
}

/** 百分数一位小数；没有写破折号 */
function pct(v: number | null): string {
  return v == null ? '—' : `${v.toFixed(1)}%`;
}

/** 正负着色：正的绿、负的红 */
function tone(v: number | null): string {
  return v == null || v === 0 ? '' : v > 0 ? 'up' : 'dn';
}

/**
 * 配置台的「尺子」一节（样式见 MyTrader.css .rl）：代码按本局已平的单子量的几样，只给主人看，trader 看不到。
 * 方向（4h、24h 各一张表，扣掉同样多空比例随便选的期望）→ 行情三档 → 止损和亏损离场之后 → 盯盘按方向 → 亏损后再开
 * → 它的看法对完的账（每个例行轮每个币算一次）
 *
 * @param traderId 看的是哪个 trader 的（只有主人能看）
 */
export function RulerSection({ id, traderId }: { id: string; traderId: number }) {
  const { t } = useTranslation('ai');
  const [r, setR] = useState<TraderRuler | null>(null);
  const [failed, setFailed] = useState(false);

  const load = useCallback(() => {
    traderApi.ruler(traderId).then(v => { setR(v); setFailed(false); }).catch(() => setFailed(true));
  }, [traderId]);
  useEffect(() => { load(); }, [load]);
  const retry = () => {
    setFailed(false);
    load();
  };

  return (
    <section id={id} className="msec rl">
      <div className="msec-h">
        <h2>{t('ruler.title')}</h2>
        <span className="d">{t('ruler.desc')}</span>
      </div>
      {failed ? (
        <div className="empty">
          <b>{t('ruler.loadFailed')}</b>
          <button type="button" className="btn" onClick={retry}><RefreshCw className="ic" />{t('ledger.retry')}</button>
        </div>
      ) : r == null ? (
        <div className="empty"><Loader2 className="ic animate-spin" /></div>
      ) : r.trades === 0 ? (
        <>
          <div className="empty"><b>{t('ruler.empty')}</b></div>
          {r.views.views > 0 && <ViewsPart v={r.views} />}
        </>
      ) : (
        <>
          <p className="hint">{t('ruler.sample', { n: r.trades })}</p>

          <h3>{t('ruler.direction.title')}</h3>
          <p className="hint">{t('ruler.direction.hint')}</p>
          <div className="rl-two">
            {r.direction.map(h => (
              <div key={h.hours} className="blk">
                <b className="rl-cap">{t('ruler.direction.horizon', { h: h.hours })}</b>
                <table className="tbl">
                  <thead>
                    <tr>
                      <th />
                      <th className="r">{t('ruler.direction.n')}</th>
                      <th className="r">{t('ruler.direction.hit')}</th>
                      <th className="r">{t('ruler.direction.base')}</th>
                      <th className="r">{t('ruler.direction.skill')}</th>
                    </tr>
                  </thead>
                  <tbody>
                    {h.rows.map(row => <DirectionRow key={row.side} row={row} />)}
                  </tbody>
                </table>
              </div>
            ))}
          </div>

          <h3>{t('ruler.regime.title')}</h3>
          <p className="hint">{t('ruler.regime.hint')}</p>
          <table className="tbl">
            <thead>
              <tr>
                <th>{t('ruler.regime.tier')}</th>
                <th className="r">{t('ruler.regime.range')}</th>
                <th className="r">{t('ruler.n')}</th>
                <th className="r">{t('ruler.regime.wins')}</th>
                <th className="r">{t('ruler.net')}</th>
              </tr>
            </thead>
            <tbody>
              {r.regime.tiers.map((tier, i) => (
                <tr key={i}>
                  <td>{t(`ruler.regime.name${i}`)}</td>
                  <td className="r">{tier.from == null || tier.to == null ? '—' : `${tier.from.toFixed(2)} – ${tier.to.toFixed(2)}`}</td>
                  <td className="r nf">{tier.n}</td>
                  <td className="r nf">{frac(tier.wins, tier.n)}</td>
                  <td className={cn('r nf', tone(tier.net))}>{tier.n === 0 ? '—' : fmtSigned(tier.net)}</td>
                </tr>
              ))}
            </tbody>
          </table>
          {r.regime.unknown > 0 && <p className="hint">{t('ruler.regime.unknown', { n: r.regime.unknown })}</p>}

          <h3>{t('ruler.stops.title')}</h3>
          <div className="rl-facts blk">
            <div><span>{t('ruler.stops.touched4h')}</span><b className="nf">{frac(r.stops.touched4h, r.stops.n4h)}</b></div>
            <div><span>{t('ruler.stops.touched24h')}</span><b className="nf">{frac(r.stops.touched24h, r.stops.n24h)}</b></div>
            <div><span>{t('ruler.stops.back4h')}</span><b className="nf">{frac(r.stops.back4h, r.stops.lossExits)}</b></div>
            <div><span>{t('ruler.stops.back24h')}</span><b className="nf">{frac(r.stops.back24h, r.stops.lossExits)}</b></div>
            <div><span>{t('ruler.stops.oneR4h')}</span><b className="nf">{frac(r.stops.oneR4h, r.stops.oneRBase)}</b></div>
            <div><span>{t('ruler.stops.oneR24h')}</span><b className="nf">{frac(r.stops.oneR24h, r.stops.oneRBase)}</b></div>
          </div>
          <p className="hint">{t('ruler.stops.hint')}</p>

          <h3>{t('ruler.watches.title')}</h3>
          <table className="tbl">
            <thead>
              <tr>
                <th />
                <th className="r">{t('ruler.watches.set')}</th>
                <th className="r">{t('ruler.watches.fired')}</th>
                <th className="r">{t('ruler.watches.opened')}</th>
                <th className="r">{t('ruler.watches.moved')}</th>
              </tr>
            </thead>
            <tbody>
              {r.watches.map(w => (
                <tr key={w.direction}>
                  <td>{t(`ruler.watches.dir.${w.direction}`)}</td>
                  <td className="r nf">{w.set}</td>
                  <td className="r nf">{w.fired}</td>
                  <td className="r nf">{w.openedRounds}</td>
                  <td className="r nf">{w.movedRounds}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <p className="hint">{t('ruler.watches.hint')}</p>

          <h3>{t('ruler.reentry.title')}</h3>
          <table className="tbl">
            <thead>
              <tr>
                <th />
                <th className="r">{t('ruler.n')}</th>
                <th className="r">{t('ruler.reentry.wins')}</th>
                <th className="r">{t('ruler.net')}</th>
              </tr>
            </thead>
            <tbody>
              <ReentryRow label={t('ruler.reentry.same')} b={r.reentry.same} />
              <ReentryRow label={t('ruler.reentry.reverse')} b={r.reentry.reverse} />
            </tbody>
          </table>

          {r.views.views > 0 ? <ViewsPart v={r.views} /> : (
            <>
              <h3>{t('ruler.views.title')}</h3>
              <p className="hint">{t('ruler.views.none')}</p>
            </>
          )}
        </>
      )}
    </section>
  );
}

/** 看法对账：4h、24h 预判各一行（扣掉同样多空比例随便选的期望），行情类型三等分对账，4h 看法连着同一个方向写得最久的一段 */
function ViewsPart({ v }: { v: TraderViewSummary }) {
  const { t } = useTranslation('ai');
  const g = v.regime;
  const regimeWritten = g.trending + g.ranging + g.unsure;
  return (
    <>
      <h3>{t('ruler.views.title')}</h3>
      <p className="hint">{t('ruler.views.hint', { n: v.views })}</p>
      <table className="tbl">
        <thead>
          <tr>
            <th />
            <th className="r">{t('ruler.views.calls')}</th>
            <th className="r">{t('ruler.views.unsure')}</th>
            <th className="r">{t('ruler.views.hit')}</th>
            <th className="r">{t('ruler.direction.base')}</th>
            <th className="r">{t('ruler.direction.skill')}</th>
          </tr>
        </thead>
        <tbody>
          {v.horizons.map(h => <ViewRow key={h.hours} h={h} />)}
        </tbody>
      </table>
      <div className="rl-facts blk">
        <div><span>{t('ruler.views.trending', { n: g.trending })}</span><b className="nf">{frac(g.trendingHits, g.trendingDue)}</b></div>
        <div><span>{t('ruler.views.ranging', { n: g.ranging })}</span><b className="nf">{frac(g.rangingHits, g.rangingDue)}</b></div>
        <div><span>{t('ruler.views.regimeUnsure')}</span><b className="nf">{frac(g.unsure, regimeWritten)}</b></div>
      </div>
      <p className="hint">{t('ruler.views.regimeHint', {
        low: g.choppyTo == null ? '—' : g.choppyTo.toFixed(2), high: g.trendingFrom == null ? '—' : g.trendingFrom.toFixed(2),
      })}</p>
      {v.longest && (
        <p className="hint">{t('ruler.views.longest', {
          symbol: v.longest.symbol, dir: t(`ruler.views.dir.${v.longest.dir}`), n: v.longest.count,
          from: fmtDateTime(v.longest.from), to: fmtDateTime(v.longest.to),
        })}</p>
      )}
    </>
  );
}

/** 一行预判：看涨 / 看跌各几次、不确定几次（占比）、到期里对了几次（比例）、基准、差几个百分点（后面跟标准误） */
function ViewRow({ h }: { h: TraderViewHorizon }) {
  const { t } = useTranslation('ai');
  const written = h.up + h.down + h.unsure;
  return (
    <tr>
      <td>{t('ruler.views.horizon', { h: h.hours })}</td>
      <td className="r nf">{t('ruler.views.upDown', { up: h.up, down: h.down })}</td>
      <td className="r nf">{written === 0 ? '—' : `${h.unsure} · ${pct(h.unsure * 100 / written)}`}</td>
      <td className="r nf">{h.due === 0 ? '—' : `${h.hits} / ${h.due} · ${pct(h.hitPct)}`}</td>
      <td className="r nf">{pct(h.basePct)}</td>
      <td className={cn('r nf', tone(h.skillPct))}>
        {h.skillPct == null ? '—' : fmtSigned(h.skillPct, 1)}
        {h.sePct != null && <span className="sub">±{fmtNum(h.sePct, 1)}</span>}
      </td>
    </tr>
  );
}

/** 一行方向：笔数、方向对几笔（比例）、基准、差几个百分点（后面跟标准误） */
function DirectionRow({ row }: { row: TraderRulerDirection }) {
  const { t } = useTranslation('ai');
  return (
    <tr>
      <td>{t(`ruler.direction.side.${row.side}`)}</td>
      <td className="r nf">{row.n}</td>
      <td className="r nf">{row.n === 0 ? '—' : `${row.hits} · ${pct(row.hitPct)}`}</td>
      <td className="r nf">{pct(row.basePct)}</td>
      <td className={cn('r nf', tone(row.skillPct))}>
        {row.skillPct == null ? '—' : fmtSigned(row.skillPct, 1)}
        {row.sePct != null && <span className="sub">±{fmtNum(row.sePct, 1)}</span>}
      </td>
    </tr>
  );
}

function ReentryRow({ label, b }: { label: string; b: TraderRulerBucket }) {
  return (
    <tr>
      <td>{label}</td>
      <td className="r nf">{b.n}</td>
      <td className="r nf">{frac(b.wins, b.n)}</td>
      <td className={cn('r nf', tone(b.net))}>{b.n === 0 ? '—' : fmtSigned(b.net)}</td>
    </tr>
  );
}
