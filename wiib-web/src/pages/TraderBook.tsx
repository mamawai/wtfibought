import { useCallback, useEffect, useState } from 'react';
import { Link, Navigate, useParams, useSearchParams } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import { ChevronLeft, Loader2 } from 'lucide-react';
import { traderApi } from '../api';
import { ReminderPanel } from '../components/arena/ReminderPanel';
import { RulerPanel } from '../components/arena/RulerPanel';
import { ShadowPanel } from '../components/arena/ShadowPanel';
import { Tabs } from '../components/ui/tabs';
import type { TraderOwnerView, TraderShadow } from '../types';
import '../components/arena/traderHead.css';
import './TraderBook.css';

type Tab = 'reminders' | 'shadow' | 'ruler';

/** 地址里的 trader 编号得是正整数，不是就回「我的 trader」 */
export function TraderBookRoute() {
  const { id } = useParams<{ id: string }>();
  if (!/^[1-9]\d*$/.test(id ?? '')) return <Navigate to="/my-trader" replace />;
  return <TraderBook key={id} traderId={Number(id)} />;
}

/**
 * 我的 Trader 的账本页（样式见 TraderBook.css）：页头（返回配置台、名字、去工作台）→ 三个页签：经验提醒、影子单、判断准不准。
 * 只有委托人能进。看哪个页签写在地址里（tab），链接能直接带到位
 *
 * @param traderId 看的是哪个 trader 的
 */
export function TraderBook({ traderId }: { traderId: number }) {
  const { t } = useTranslation('ai');
  const [params, setParams] = useSearchParams();
  // undefined=还在取，null=不在名下
  const [owner, setOwner] = useState<TraderOwnerView | null | undefined>(undefined);
  const [shadows, setShadows] = useState<TraderShadow[] | null>(null);
  const [shadowFailed, setShadowFailed] = useState(false);

  useEffect(() => {
    traderApi.mine().then(l => setOwner(l.find(x => x.pub.id === traderId) ?? null)).catch(() => setOwner(null));
  }, [traderId]);
  const loadShadows = useCallback(() => {
    traderApi.shadows(traderId).then(v => { setShadows(v); setShadowFailed(false); }).catch(() => setShadowFailed(true));
  }, [traderId]);
  useEffect(() => { loadShadows(); }, [loadShadows]);

  const tabParam = params.get('tab');
  const tab: Tab = tabParam === 'shadow' || tabParam === 'ruler' ? tabParam : 'reminders';
  // 换页签落到地址上，后退能回到刚才那个页签
  const go = (next: Tab) => setParams(next === 'reminders' ? {} : { tab: next });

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
        <Tabs className="lg" label={t('book.tabsAria')} value={tab} onChange={go}
              items={[
                { value: 'reminders', label: t('reminders.title') },
                { value: 'shadow', label: t('shadow.title'), count: shadows?.length },
                { value: 'ruler', label: t('ruler.title') },
              ]} />
      </div>
      <p className="bk-d">{t(`${tab}.desc`)}</p>

      {tab === 'reminders' ? (
        <ReminderPanel traderId={traderId} />
      ) : tab === 'shadow' ? (
        <ShadowPanel traderId={traderId} rows={shadows} failed={shadowFailed} onRetry={loadShadows} />
      ) : (
        <RulerPanel traderId={traderId} />
      )}
    </div>
  );
}
