import { useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { CoinMarketGrid } from '../components/CoinMarketGrid';
import { Seg } from '../components/ui/seg';
import { TRADFI_LIST, TRADFI_SUBS, tradfiListOf } from '../lib/coinConfig';

/** 子标签：全部 + 各子类，顺序就是页签顺序 */
const TABS = ['all', ...TRADFI_SUBS] as const;
type Tab = typeof TABS[number];

/**
 * TradFi 列表：子标签（全部 / 美股 / ETF / 大宗商品 / 亚股）记在地址 ?sub= 里，没带或带错就是全部。
 * 全部里每行名字后面挂个小标签说明是哪一类
 */
export function TradFiSelect() {
  const { t } = useTranslation('market');
  const [params, setParams] = useSearchParams();
  const raw = params.get('sub');
  const tab: Tab = TABS.find(s => s === raw) ?? 'all';

  return (
    <>
      <Seg className="tf-sub" label={t('select.tradfiLabel')} value={tab}
           onChange={v => setParams(v === 'all' ? {} : { sub: v }, { replace: true })}
           options={TABS.map(s => ({ value: s, label: t(`select.tradfi.${s}.tab`) }))} />
      {tab === 'all'
        ? <CoinMarketGrid list={TRADFI_LIST} sub={t('select.tradfi.all.sub')}
                          tagOf={c => t(`select.tradfi.${c.tradfiSub}.tag`)} />
        : <CoinMarketGrid list={tradfiListOf(tab)} sub={t(`select.tradfi.${tab}.sub`)} />}
    </>
  );
}
