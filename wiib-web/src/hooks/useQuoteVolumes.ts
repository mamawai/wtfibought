import { useEffect, useState } from 'react';
import { futuresApi } from '../api';

const POLL_MS = 5000;

/**
 * 合约 24h 成交额（USDT，币安自己平台 24h 滚动窗口）：symbol → 成交额。
 * 进页拉一次，之后页面看得见时每 5 秒刷一次；拉失败沿用上一次的
 */
export function useQuoteVolumes(): Record<string, number> {
  const [vols, setVols] = useState<Record<string, number>>({});

  useEffect(() => {
    let cancelled = false;
    const load = () => {
      if (document.visibilityState !== 'visible') return;
      futuresApi.quoteVolumes()
        .then(v => { if (!cancelled) setVols(v); })
        .catch(() => {});
    };
    load();
    const timer = setInterval(load, POLL_MS);
    return () => { cancelled = true; clearInterval(timer); };
  }, []);

  return vols;
}
