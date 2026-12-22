import { useCallback, useEffect, useState, type ReactNode } from 'react';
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
 * 账本页的「判断准不准」页签（样式见 TraderBook.css .rb）：代码按本局已平的单子量它判断得准不准，只给委托人看，trader 看不到。
 * 一块回答一个问题：方向准不准 → 震荡和单边里各是赚是亏 → 止损是不是太近 → 提醒有没有用 → 亏完马上再开的结果 → 写下的看法对了多少。
 * 每块的排法一样：问句当标题、一句话说看什么、数字、怎么看、怎么算的（收着）
 *
 * @param traderId 看的是哪个 trader 的（只有委托人能看）
 */
export function RulerPanel({ traderId }: { traderId: number }) {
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

  if (failed) {
    return (
      <div className="empty">
        <b>{t('ruler.loadFailed')}</b>
        <button type="button" className="btn" onClick={retry}><RefreshCw className="ic" />{t('book.retry')}</button>
      </div>
    );
  }
  if (r == null) return <div className="empty"><Loader2 className="ic animate-spin" /></div>;
  if (r.trades === 0) {
    return (
      <div>
        <div className="empty"><b>{t('ruler.empty')}</b></div>
        {r.views.views > 0 && <ViewsBlock v={r.views} />}
      </div>
    );
  }

  return (
    <div>
      <p className="hint">{t('ruler.sample', { n: r.trades })}</p>

      <Block title={t('ruler.direction.title')} lead={t('ruler.direction.lead')} read={t('ruler.direction.read')} how={t('ruler.direction.how')}>
        <div className="rl-two">
          {r.direction.map(h => (
            <div key={h.hours} className="blk">
              <b className="rl-cap">{t('ruler.direction.horizon', { h: h.hours })}</b>
              <table className="tbl">
                <thead>
                  <tr>
                    <th />
                    <th className="r">{t('ruler.n')}</th>
                    <th className="r">{t('ruler.direction.hit')}</th>
                    <th className="r">{t('ruler.base')}</th>
                    <th className="r">{t('ruler.skill')}</th>
                  </tr>
                </thead>
                <tbody>
                  {h.rows.map(row => <DirectionRow key={row.side} row={row} />)}
                </tbody>
              </table>
            </div>
          ))}
        </div>
      </Block>

      <Block title={t('ruler.regime.title')} lead={t('ruler.regime.lead')} read={t('ruler.regime.read')} how={t('ruler.regime.how')}>
        <table className="tbl">
          <thead>
            <tr>
              <th>{t('ruler.regime.tier')}</th>
              <th className="r">{t('ruler.regime.range')}</th>
              <th className="r">{t('ruler.n')}</th>
              <th className="r">{t('ruler.wins')}</th>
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
      </Block>

      <Block title={t('ruler.stops.title')} lead={t('ruler.stops.lead')} read={t('ruler.stops.read')} how={t('ruler.stops.how')}>
        <div className="rl-facts blk">
          <div><span>{t('ruler.stops.touched', { h: 4 })}</span><b className="nf">{frac(r.stops.touched4h, r.stops.n4h)}</b></div>
          <div><span>{t('ruler.stops.touched', { h: 24 })}</span><b className="nf">{frac(r.stops.touched24h, r.stops.n24h)}</b></div>
          <div><span>{t('ruler.stops.back', { h: 4 })}</span><b className="nf">{frac(r.stops.back4h, r.stops.lossExits)}</b></div>
          <div><span>{t('ruler.stops.back', { h: 24 })}</span><b className="nf">{frac(r.stops.back24h, r.stops.lossExits)}</b></div>
          <div><span>{t('ruler.stops.oneR', { h: 4 })}</span><b className="nf">{frac(r.stops.oneR4h, r.stops.oneRBase)}</b></div>
          <div><span>{t('ruler.stops.oneR', { h: 24 })}</span><b className="nf">{frac(r.stops.oneR24h, r.stops.oneRBase)}</b></div>
        </div>
      </Block>

      <Block title={t('ruler.watches.title')} lead={t('ruler.watches.lead')} read={t('ruler.watches.read')} how={t('ruler.watches.how')}>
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
      </Block>

      <Block title={t('ruler.reentry.title')} lead={t('ruler.reentry.lead')} read={t('ruler.reentry.read')}>
        <table className="tbl">
          <thead>
            <tr>
              <th />
              <th className="r">{t('ruler.n')}</th>
              <th className="r">{t('ruler.wins')}</th>
              <th className="r">{t('ruler.net')}</th>
            </tr>
          </thead>
          <tbody>
            <ReentryRow label={t('ruler.reentry.same')} b={r.reentry.same} />
            <ReentryRow label={t('ruler.reentry.reverse')} b={r.reentry.reverse} />
          </tbody>
        </table>
      </Block>

      {r.views.views > 0 ? <ViewsBlock v={r.views} /> : (
        <Block title={t('ruler.views.title')} lead={t('ruler.views.none')}>{null}</Block>
      )}
    </div>
  );
}

/** 一块：问句当标题 → 一句话说这块看什么 → 表或几行数 → 怎么看 → 怎么算的（收着，点开才看） */
function Block({ title, lead, read, how, children }: {
  title: string; lead: string; read?: string; how?: ReactNode; children: ReactNode;
}) {
  const { t } = useTranslation('ai');
  return (
    <section className="rb">
      <h3>{title}</h3>
      <p className="lead">{lead}</p>
      {children}
      {read && <p className="read"><b>{t('ruler.read')}</b>{read}</p>}
      {how && (
        <details className="how">
          <summary>{t('ruler.how')}</summary>
          <div>{how}</div>
        </details>
      )}
    </section>
  );
}

/** 看法对账：4h、24h 看法各一行（和瞎选比），它说的单边、震荡事后对不对，同一个看法连着写得最久的一次 */
function ViewsBlock({ v }: { v: TraderViewSummary }) {
  const { t } = useTranslation('ai');
  const g = v.regime;
  const regimeWritten = g.trending + g.ranging + g.unsure;
  const how = (
    <>
      <p>{t('ruler.views.how', { n: v.views })}</p>
      <p>{t('ruler.views.howRegime', {
        low: g.choppyTo == null ? '—' : g.choppyTo.toFixed(2), high: g.trendingFrom == null ? '—' : g.trendingFrom.toFixed(2),
      })}</p>
    </>
  );
  return (
    <Block title={t('ruler.views.title')} lead={t('ruler.views.lead')} read={t('ruler.views.read')} how={how}>
      <table className="tbl">
        <thead>
          <tr>
            <th />
            <th className="r">{t('ruler.views.calls')}</th>
            <th className="r">{t('ruler.views.unsure')}</th>
            <th className="r">{t('ruler.views.hit')}</th>
            <th className="r">{t('ruler.base')}</th>
            <th className="r">{t('ruler.skill')}</th>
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
      {v.longest && (
        <p className="hint">{t('ruler.views.longest', {
          symbol: v.longest.symbol, dir: t(`ruler.views.dir.${v.longest.dir}`), n: v.longest.count,
          from: fmtDateTime(v.longest.from), to: fmtDateTime(v.longest.to),
        })}</p>
      )}
    </Block>
  );
}

/** 一行看法：看涨 / 看跌各几次、不确定几次（占比）、到期里对了几次（比例）、瞎选能对几成、比瞎选高多少（后面跟误差） */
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

/** 一行方向：笔数、方向对了几笔（比例）、瞎选能对几成、比瞎选高多少（后面跟误差） */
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
