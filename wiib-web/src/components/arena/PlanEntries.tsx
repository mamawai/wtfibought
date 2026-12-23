import { Fragment, useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import { cn } from '../../lib/utils';
import { entryStatus, offPlanText, planEntries } from './traderTools';

/** 价和量：有几位小数就显示几位，最多 8 位 */
const num = (v: number) => v.toLocaleString('en-US', { maximumFractionDigits: 8 });

/** 计划里的逐档入场安排（持仓卡和做完的交易共用，样式见 ArenaDetail.css .ents）：价 × 量、加仓、成交状态、成交价、理由；一次下单的破例单占一行，写在它那几档下面 */
export function PlanEntries({ json }: { json: string | null }) {
  const { t } = useTranslation('ai');
  const entries = useMemo(() => planEntries(json), [json]);
  if (!entries.length) return null;
  return (
    <div className="ents">
      <span>{t('plan.entries')}</span>
      <ul>
        {entries.map((entry, index) => (
          <Fragment key={entry.orderId ?? index}>
            <li>
              <b>{entry.limitPrice == null ? t('plan.marketEntry') : num(entry.limitPrice)} × {num(entry.quantity)}</b>
              {entry.add && <span>{t('plan.addEntry')}</span>}
              <span className={cn(entry.status === 'UNKNOWN' && 'wn')}>{entryStatus(entry.status)}</span>
              {entry.filledPrice != null && <span>{t('plan.filledAt', { price: num(entry.filledPrice) })}</span>}
              {entry.reason && <span>{entry.reason}</span>}
            </li>
            {/* 一次下单的几档存着同一句，后一档不是这句了才写 */}
            {offPlanText(entry.offPlan) && entries[index + 1]?.offPlan !== entry.offPlan
              && <li><b>{t('plan.offPlan')}</b><span>{entry.offPlan}</span></li>}
          </Fragment>
        ))}
      </ul>
    </div>
  );
}
