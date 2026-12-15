import { useCallback, useEffect, useMemo, useState } from 'react';
import { Link, Navigate, useParams, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { ChevronLeft, Loader2 } from 'lucide-react';
import { traderApi } from '../api';
import { LedgerPanel } from '../components/arena/LedgerPanel';
import { RulerPanel } from '../components/arena/RulerPanel';
import { ShadowPanel } from '../components/arena/ShadowPanel';
import { Tabs } from '../components/ui/tabs';
import type { TraderLedger, TraderOwnerView, TraderShadow } from '../types';
import '../components/arena/traderHead.css';
import './TraderBook.css';

type Tab = 'ledger' | 'shadow' | 'ruler';

/** 地址里的 trader 编号得是正整数，不是就回「我的 trader」 */
export function TraderBookRoute() {
  const { id } = useParams<{ id: string }>();
  if (!/^[1-9]\d*$/.test(id ?? '')) return <Navigate to="/my-trader" replace />;
  return <TraderBook key={id} traderId={Number(id)} />;
}

/**
 * 我的 Trader 的账本页（样式见 TraderBook.css）：页头（返回配置台、名字、去工作台）→ 三个页签：经验账本、影子单、判断准不准。
 * 只有主人能进。前两个页签互相指着：影子单上的 #编号 点一下回到账本那一条，账本每条后面的影子单半句点一下只看那几张。
 * 看哪个页签、找哪一条、只看哪几条编号都写在地址里（tab / e / refs），链接能直接带到位
 *
 * @param traderId 看的是哪个 trader 的
 */
export function TraderBook({ traderId }: { traderId: number }) {
  const { t } = useTranslation('ai');
  const [params, setParams] = useSearchParams();
  // undefined=还在取，null=不在名下
  const [owner, setOwner] = useState<TraderOwnerView | null | undefined>(undefined);
  const [ledger, setLedger] = useState<TraderLedger | null>(null);
  const [ledgerFailed, setLedgerFailed] = useState(false);
  const [shadows, setShadows] = useState<TraderShadow[] | null>(null);
  const [shadowFailed, setShadowFailed] = useState(false);

  useEffect(() => {
    traderApi.mine().then(l => setOwner(l.find(x => x.pub.id === traderId) ?? null)).catch(() => setOwner(null));
  }, [traderId]);
  const loadLedger = useCallback(() => {
    traderApi.experiences(traderId).then(v => { setLedger(v); setLedgerFailed(false); }).catch(() => setLedgerFailed(true));
  }, [traderId]);
  const loadShadows = useCallback(() => {
    traderApi.shadows(traderId).then(v => { setShadows(v); setShadowFailed(false); }).catch(() => setShadowFailed(true));
  }, [traderId]);
  useEffect(() => { loadLedger(); loadShadows(); }, [loadLedger, loadShadows]);

  const tabParam = params.get('tab');
  const tab: Tab = tabParam === 'shadow' || tabParam === 'ruler' ? tabParam : 'ledger';
  const focus = /^[1-9]\d*$/.test(params.get('e') ?? '') ? Number(params.get('e')) : null;
  const refsText = params.get('refs') ?? '';
  const refs = useMemo(() => /^\d+(,\d+)*$/.test(refsText) ? refsText.split(',').map(Number) : null, [refsText]);
  const entries = useMemo(() => new Map((ledger?.entries ?? []).map(e => [e.id, e])), [ledger]);

  // 换页签、找某一条、只看某几条编号：都落到地址上，后退能回到刚才那一步
  const go = (next: { tab: Tab; e?: number; refs?: number[] | null }) => {
    const p = new URLSearchParams();
    if (next.tab !== 'ledger') p.set('tab', next.tab);
    if (next.e != null) p.set('e', String(next.e));
    if (next.refs?.length) p.set('refs', next.refs.join(','));
    setParams(p);
  };

  if (owner === null) return <Navigate to="/my-trader" replace />;
  if (owner === undefined) {
    return <div className="page-shell p-tb"><div className="empty"><Loader2 className="ic animate-spin" /></div></div>;
  }

  return (
    <div className="page-shell p-tb">
      <section className="trhd">
        <div className="min-w-0">
          <Link to={`/my-trader/${traderId}`} className="back"><ChevronLeft className="ic" />{t('book.back')}</Link>
          <h1>{owner.pub.name}</h1>
          <p className="meta">{t('book.meta', { n: owner.pub.roundNo })}</p>
        </div>
        <Link className="btn" to={`/arena/${traderId}`}>{t('book.workbench')}</Link>
      </section>

      <div className="bk-tabs">
        <Tabs className="lg" label={t('book.tabsAria')} value={tab} onChange={v => go({ tab: v })}
              items={[
                { value: 'ledger', label: t('ledger.title') },
                { value: 'shadow', label: t('shadow.title'), count: shadows?.length },
                { value: 'ruler', label: t('ruler.title') },
              ]} />
      </div>
      <p className="bk-d">{t(`${tab}.desc`)}</p>

      {tab === 'ledger' ? (
        <LedgerPanel traderId={traderId} data={ledger} failed={ledgerFailed} onReload={loadLedger} shadows={shadows}
                     focus={focus} onShadows={r => go({ tab: 'shadow', refs: r })} />
      ) : tab === 'shadow' ? (
        <ShadowPanel traderId={traderId} rows={shadows} failed={shadowFailed} onRetry={loadShadows} entries={entries}
                     refs={refs} onRefs={r => go({ tab: 'shadow', refs: r })} onEntry={e => go({ tab: 'ledger', e })} />
      ) : (
        <RulerPanel traderId={traderId} />
      )}
    </div>
  );
}
