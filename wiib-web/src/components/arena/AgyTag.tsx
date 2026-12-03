import { Workflow } from 'lucide-react';
import { useTranslation } from 'react-i18next';

/** 名字旁边的小标：这只 trader 由 agy 跑，工具经 MCP 给它 */
export function AgyTag() {
  const { t } = useTranslation('ai');
  return <span className="tag sm b" title={t('term.agyMcpTip')}><Workflow className="ic" />agy &amp; MCP</span>;
}
