import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { Markdown } from '../Markdown';

/** 结论分段标记 [BTCUSDT]（独占一行），与后端 DecisionText.SEGMENT_TAG 同一形状 */
const SEG_LINE = /^\s*\[([A-Z0-9]{2,20})\]\s*$/;
/** 块标记：独占一行的方括号，[本轮看法]、[本轮结论] 这种（币码那种不算） */
const MARK_LINE = /^\s*\[[^[\]]+\]\s*$/;
/** 超过这么多字才收起来、给「展开全文」 */
const LONG_CHARS = 84;

interface Block {
  symbol: string | null;
  body: string;
}

/**
 * 按分段标记行切块：标记前的引子（行情铺垫/总评）归 symbol=null 块；无标记时整篇一块。
 * 最后一个块标记后面是本轮结论，币段一直到下一个币码；它前面的币段是第一段末尾的本轮看法块，
 * 一个币只有一小段，空行之后是下一段的正文，不算这个币的
 */
function splitBlocks(text: string): Block[] {
  const lines = text.split('\n');
  let lastMark = -1;
  lines.forEach((l, i) => { if (MARK_LINE.test(l) && !SEG_LINE.test(l)) lastMark = i; });
  const blocks: Block[] = [];
  let symbol: string | null = null;
  let buf: string[] = [];
  const flush = () => {
    if (buf.join('').trim()) blocks.push({ symbol, body: buf.join('\n') });
    buf = [];
  };
  lines.forEach((line, i) => {
    const m = SEG_LINE.exec(line);
    if (m) {
      flush();
      symbol = m[1];
    } else if (symbol != null && i < lastMark && !line.trim() && buf.join('').trim()) {
      flush();
      symbol = null;
    } else {
      buf.push(line);
    }
  });
  flush();
  return blocks;
}

/**
 * 决策推理（样式见 ArenaDetail.css .rs）：长的默认收起，只给「展开全文」，点开是 markdown；短的直接铺。
 * 带币种分段标记的按币分块，每块前面一枚币码。展开/收起和「过程」并排在底下一行链接里
 */
export function ReasoningFold({ reasoning, children }: {
  reasoning: string | null;
  /** 挂在展开/收起旁边的链接（决策卡的「过程」） */
  children?: ReactNode;
}) {
  const { t } = useTranslation(['ai', 'common']);
  const [open, setOpen] = useState(false);
  const text = reasoning?.trim() || '';
  if (!text && !children) return null;
  const long = text.length > LONG_CHARS;
  const blocks = splitBlocks(text);
  return (
    <>
      {text && (!long || open) && (
        <div className="rs">
          {blocks.some(b => b.symbol != null) ? blocks.map((b, i) => (
            <div key={i} className="part">
              {b.symbol != null && <span className="tag sm">{b.symbol}</span>}
              <Markdown content={b.body} />
            </div>
          )) : <Markdown content={text} />}
        </div>
      )}
      {(long || children) && (
        <div className="lk">
          {long && (
            <button type="button" className="linkb" onClick={() => setOpen(!open)}>
              {open ? t('common:collapse') : t('detail.expandFull')}
            </button>
          )}
          {children}
        </div>
      )}
    </>
  );
}
