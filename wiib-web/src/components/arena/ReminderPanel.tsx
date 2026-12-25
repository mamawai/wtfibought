import { useCallback, useEffect, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Info, Loader2, MoveHorizontal, RefreshCw, TrendingDown, TrendingUp } from 'lucide-react';
import { traderApi } from '../../api';
import { useToast } from '../ui/use-toast';
import { SureButton } from '../SureButton';
import { cn } from '../../lib/utils';
import { noReminders } from './traderTools';
import type { TraderMistakeReminder, TraderRegime, TraderRegimeReminder, TraderReminders } from '../../types';
import './ReminderPanel.css';

/** 按行情分组的顺序和图标 */
const REGIMES: { key: TraderRegime; icon: typeof TrendingDown }[] = [
  { key: 'DOWN', icon: TrendingDown },
  { key: 'UP', icon: TrendingUp },
  { key: 'RANGE', icon: MoveHorizontal },
];

/** yyyy-MM-dd（后面带不带时刻都行）只留月-日 */
const md = (d: string) => d.slice(5, 10);

/**
 * 账本页的「经验提醒」页签：委托人看自己 trader 的三类经验提醒（含过期的毛病），每条都能删，也能一次清空。
 *
 * @param traderId 看的是哪个 trader 的
 */
export function ReminderPanel({ traderId }: { traderId: number }) {
  const { t } = useTranslation('ai');
  const { toast } = useToast();
  const [data, setData] = useState<TraderReminders | null>(null);
  const [failed, setFailed] = useState(false);
  // 正在删的那一条
  const [busy, setBusy] = useState<number | null>(null);
  const [clearing, setClearing] = useState(false);

  const load = useCallback(() => traderApi.reminders(traderId)
    .then(v => { setData(v); setFailed(false); })
    .catch(() => setFailed(true)), [traderId]);
  useEffect(() => { void load(); }, [load]);

  // 删完重拉，拉回来之前那一条一直转圈
  const remove = (id: number) => {
    setBusy(id);
    traderApi.deleteReminder(traderId, id)
      .then(load)
      .catch((e: Error) => toast(e.message || t('toast.actionFailed'), 'error'))
      .finally(() => setBusy(null));
  };

  // 清空完重拉，拉回来之前按钮那儿一直转圈
  const clear = () => {
    setClearing(true);
    traderApi.clearReminders(traderId)
      .then(load)
      .catch((e: Error) => toast(e.message || t('toast.actionFailed'), 'error'))
      .finally(() => setClearing(false));
  };

  if (failed) {
    return (
      <div className="empty">
        <b>{t('reminders.loadFailed')}</b>
        <button type="button" className="btn" onClick={() => { setFailed(false); void load(); }}><RefreshCw className="ic" />{t('book.retry')}</button>
      </div>
    );
  }
  if (data == null) return <div className="empty"><Loader2 className="ic animate-spin" /></div>;
  if (noReminders(data)) {
    return <div className="empty"><b>{t('reminders.empty')}</b><span>{t('reminders.emptySub')}</span></div>;
  }
  return (
    <>
      <div className="flex justify-end mb-2">
        {clearing ? <Loader2 className="ic animate-spin mute" /> : (
          <SureButton className="btn sm" idleClassName="plain" sureLabel={t('reminders.clearSure')} title={t('reminders.clearTip')}
                      onConfirm={clear}>
            {t('reminders.clear')}
          </SureButton>
        )}
      </div>
      <ReminderList data={data} busy={busy} onDelete={remove} />
    </>
  );
}

/**
 * 经验提醒的三类列出来（样式见 ReminderPanel.css）：行情经验 → 自己的毛病（过期的收在后面，点开才看）→
 * 没做的单子（影子单来的，分量低，上面一句话写明）。行情经验和没做的单子都按行情分组列。
 * 账本页给委托人看、能删；竞技场详情页谁都能看、只看不删
 *
 * @param busy     正在删的那一条
 * @param onDelete 给了每条才有删除
 */
export function ReminderList({ data, busy = null, onDelete }: {
  data: TraderReminders; busy?: number | null; onDelete?: (id: number) => void;
}) {
  const { t } = useTranslation('ai');
  const [expiredOpen, setExpiredOpen] = useState(false);
  const active = data.mistakes.filter(m => m.status === 'ACTIVE');
  const expired = data.mistakes.filter(m => m.status === 'EXPIRED');
  const mistake = (m: TraderMistakeReminder) => (
    <MistakeRow key={m.id} m={m} busy={busy === m.id} onDelete={onDelete && (() => onDelete(m.id))} />
  );

  return (
    <div className="rml">
      {data.market.length > 0 && (
        <section className="rm-s">
          <h3 className="sh3">{t('reminders.market.title')}</h3>
          <p className="hint">{t('reminders.market.hint')}</p>
          <ByRegime rows={data.market} busy={busy} onDelete={onDelete} />
        </section>
      )}
      {data.mistakes.length > 0 && (
        <section className="rm-s">
          <h3 className="sh3">{t('reminders.mistakes.title')}</h3>
          <p className="hint">{t('reminders.mistakes.hint')}</p>
          {active.map(mistake)}
          {expired.length > 0 && (
            <>
              <button type="button" className="linkb rm-x" aria-expanded={expiredOpen} onClick={() => setExpiredOpen(o => !o)}>
                {expiredOpen ? t('reminders.mistakes.hideExpired') : t('reminders.mistakes.showExpired', { count: expired.length })}
              </button>
              <div className={cn('col', expiredOpen && 'open')}>
                <div>{expired.map(mistake)}</div>
              </div>
            </>
          )}
        </section>
      )}
      {data.untaken.length > 0 && (
        <section className="rm-s">
          <h3 className="sh3">{t('reminders.untaken.title')}</h3>
          <div className="note rm-n"><Info className="ic" /><div>{t('reminders.untaken.note')}</div></div>
          <ByRegime rows={data.untaken} busy={busy} onDelete={onDelete} />
        </section>
      )}
    </div>
  );
}

/** 按行情分组列：下跌、上涨、震荡，哪一种没有就不出那一组 */
function ByRegime({ rows, busy, onDelete }: { rows: TraderRegimeReminder[]; busy: number | null; onDelete?: (id: number) => void }) {
  const { t } = useTranslation('ai');
  return (
    <>
      {REGIMES.map(({ key, icon: Icon }) => {
        const of = rows.filter(r => r.regime === key);
        return of.length > 0 && (
          <div key={key} className="rm-g">
            <span className="tag"><Icon className="ic" />{t(`reminders.regime.${key}`)}</span>
            {of.map(r => (
              <Row key={r.id} updatedAt={r.updatedAt} busy={busy === r.id} onDelete={onDelete && (() => onDelete(r.id))}>
                <p className="tx">{r.text}</p>
              </Row>
            ))}
          </div>
        );
      })}
    </>
  );
}

/** 一条毛病：名字（过期的带个标）→ 提醒 → 哪几天出现、哪几天正常 → 最近一次 */
function MistakeRow({ m, busy, onDelete }: { m: TraderMistakeReminder; busy: boolean; onDelete?: () => void }) {
  const { t } = useTranslation('ai');
  const expired = m.status === 'EXPIRED';
  // 一段只有一天就只写那一天
  const when = (s: TraderMistakeReminder['spans'][number]) =>
    s.from === s.to ? md(s.from) : t('reminders.mistakes.range', { from: md(s.from), to: md(s.to) });
  return (
    <Row updatedAt={m.updatedAt} busy={busy} onDelete={onDelete} off={expired}>
      <div className="ti">{m.title}{expired && <span className="tag sm">{t('reminders.mistakes.expired')}</span>}</div>
      <p className="tx">{m.text}</p>
      <p className="sub">{m.spans.map(s => t(`reminders.mistakes.${s.state}`, { when: when(s) })).join(t('reminders.mistakes.sep'))}</p>
      {m.latestCase && <p className="sub">{t('reminders.mistakes.latest', { v: m.latestCase })}</p>}
    </Row>
  );
}

/** 一行：左边内容和「几号更新」；能删的右边有删除（点两下才删） */
function Row({ updatedAt, busy, onDelete, off, children }: {
  updatedAt: string; busy: boolean; onDelete?: () => void; off?: boolean; children: ReactNode;
}) {
  const { t } = useTranslation('ai');
  return (
    <div className={cn('rm', off && 'off')}>
      <div className="min-w-0">
        {children}
        <p className="ft">{t('reminders.updated', { d: md(updatedAt) })}</p>
      </div>
      {onDelete && (busy ? <Loader2 className="ic animate-spin mute" /> : (
        <SureButton className="btn sm" idleClassName="plain" sureLabel={t('reminders.deleteSure')} title={t('reminders.deleteTip')}
                    onConfirm={onDelete}>
          {t('reminders.delete')}
        </SureButton>
      ))}
    </div>
  );
}
