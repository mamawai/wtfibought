import { Workflow } from 'lucide-react';

/** 名字旁边的小标：这只 trader 由 agy 跑，工具经 MCP 给它 */
export function AgyTag() {
  return <span className="tag sm b"><Workflow className="ic" />agy &amp; MCP</span>;
}
