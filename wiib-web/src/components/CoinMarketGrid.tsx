import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { ArrowDown, ArrowUp, ArrowUpDown } from 'lucide-react';
import { COIN_LIST, type CoinCfg } from '../lib/coinConfig';
import { fmtVolume } from '../lib/utils';
import { useQuoteVolumes } from '../hooks/useQuoteVolumes';
import { CoinMarketRow } from './MarketRow';

/** 成交额排序，点一下换下一档：不排（按配置顺序）→ 从高到低 → 从低到高 → 不排 */
type VolSort = 'none' | 'desc' | 'asc';
const NEXT_SORT: Record<VolSort, VolSort> = { none: 'desc', desc: 'asc', asc: 'none' };

/**
 * 币种行情表：一行说明 + 表头 + 列表。实时价（STOMP）+24h涨跌+迷你走势线 + 24h 成交额，点行进交易页。/coin、/tradfi 两个市场共用。
 * 表头的"名称 / 24h成交额"点了按成交额排；tagOf 给了就在每行名字下面挂个小标签（TradFi 全部里标分类）
 */
export function CoinMarketGrid({ list = COIN_LIST, sub, tagOf }: {
  list?: CoinCfg[];
  sub?: string;
  tagOf?: (c: CoinCfg) => string;
}) {
  const { t } = useTranslation('market');
  const vols = useQuoteVolumes();
  const [sort, setSort] = useState<VolSort>('none');
  // 排序按点表头那一刻的成交额来：行里的数照常刷新，先后不跟着跳，免得点下去的那一刻两行换了位置。
  // 点的时候成交额还没拉到（快照是空的）就先按实时的排
  const [snap, setSnap] = useState<Record<string, number>>({});
  const by = Object.keys(snap).length ? snap : vols;

  // 还没成交额的不管升降都排最后
  const rows = sort === 'none' ? list : [...list].sort((a, b) => {
    const va = by[a.symbol], vb = by[b.symbol];
    if (va == null) return vb == null ? 0 : 1;
    if (vb == null) return -1;
    return sort === 'desc' ? vb - va : va - vb;
  });
  const SortIcon = sort === 'desc' ? ArrowDown : sort === 'asc' ? ArrowUp : ArrowUpDown;

  return (
    <>
      <p className="sub">{sub}</p>
      <div className="mhead">
        <button type="button" className={sort === 'none' ? undefined : 'on'} title={t('list.sortVol')}
                onClick={() => { setSort(NEXT_SORT[sort]); setSnap(vols); }}>
          {t('list.nameVol')}<SortIcon className="ic" />
        </button>
        <span>{t('list.price')}</span>
        <span>{t('list.change')}</span>
      </div>
      <div className="list">
        {rows.map(c => (
          <CoinMarketRow key={c.symbol} cfg={c} tag={tagOf?.(c)}
                         vol={vols[c.symbol] == null ? '—' : fmtVolume(vols[c.symbol])} />
        ))}
      </div>
    </>
  );
}
