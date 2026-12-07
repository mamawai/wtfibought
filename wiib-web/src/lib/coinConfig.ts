import { fmtNum } from './utils';
import {type LucideProps} from 'lucide-react';
import type {ComponentType} from "react";
import {Bnb, Btc, Doge, Eth, Hype, Sol, Xrp, Zec} from './coinIcons';
import {
  AntPerp, ClPerp, CrclPerp, GooglPerp, KoruPerp, MstrPerp, MuPerp, NvdaPerp, QqqPerp,
  SkhynixPerp, SndkPerp, SoxlPerp, SpcxPerp, XauPerp,
} from './perpIcons';
import type {MarketId} from './marketSession';

/** TradFi 页的子标签，顺序就是页签顺序 */
export const TRADFI_SUBS = ['us', 'etf', 'commodity', 'asia'] as const;
export type TradfiSub = typeof TRADFI_SUBS[number];

interface CoinBase {
  symbol: string;
  /** 展示名，中英文一样：加密币是币名（BTC），TradFi 是合约代号（NVDAUSDT），认标的靠图标 */
  name: string;
  /** 全称，trader 选币卡上跟代号并排显示；只有加密币有 */
  fullName?: string;
  pair: string;
  tvSymbol: string;
  futuresTvSymbol: string;
  priceDecimals?: number;
  // lucide 内置图标与下方自定义函数组件都满足该形态（React 19 无需 forwardRef）
  icon: ComponentType<LucideProps>;
  colorClass: string;
  bgClass: string;
  hoverBgClass: string;
  gradientClass: string;
  chartColor: string;
  // 实物换算（如 XAU 黄金盎司/克数）
  unitLabel?: string;
  unitFactor?: number;
  // 纯合约标的（无现货）：交易页只出合约，不出现货买卖
  futuresOnly?: boolean;
  // 标的所在的股票市场：填了才在页头显示"当前交易时段"按钮（合约本身 7×24，但流动性跟着标的市场走）
  market?: MarketId;
}

/**
 * 分类：不填 = crypto；tradfi = 传统金融永续（美股 / ETF / 大宗商品 / 亚股，均为纯合约），
 * 这时子类必填，决定落在 TradFi 页哪个子标签——漏了编译就报错
 */
type CoinCategory =
  | { category?: 'crypto'; tradfiSub?: undefined }
  | { category: 'tradfi'; tradfiSub: TradfiSub };

export type CoinCfg = CoinBase & CoinCategory;

export const COIN_MAP: Record<string, CoinCfg> = {
  BTCUSDT: {
    symbol: 'BTCUSDT', name: 'BTC', fullName: 'Bitcoin', pair: 'BTC / USDT', tvSymbol: 'BINANCE:BTCUSD', futuresTvSymbol: 'BINANCE:BTCUSDT.P',
    icon: Btc,
    colorClass: 'text-orange-500', bgClass: 'bg-orange-500/10', hoverBgClass: 'hover:bg-orange-500/20', gradientClass: 'from-orange-500/5',
    chartColor: '#f97316',
  },
  ETHUSDT: {
    symbol: 'ETHUSDT', name: 'ETH', fullName: 'Ethereum', pair: 'ETH / USDT', tvSymbol: 'BINANCE:ETHUSD', futuresTvSymbol: 'BINANCE:ETHUSDT.P',
    icon: Eth,
    colorClass: 'text-indigo-400', bgClass: 'bg-indigo-500/10', hoverBgClass: 'hover:bg-indigo-500/20', gradientClass: 'from-indigo-500/5',
    chartColor: '#818cf8',
  },
  DOGEUSDT: {
    symbol: 'DOGEUSDT', name: 'DOGE', fullName: 'Dogecoin', pair: 'DOGE / USDT', tvSymbol: 'BINANCE:DOGEUSDT', futuresTvSymbol: 'BINANCE:DOGEUSDT.P',
    priceDecimals: 5, icon: Doge,
    colorClass: 'text-amber-500', bgClass: 'bg-amber-500/10', hoverBgClass: 'hover:bg-amber-500/20', gradientClass: 'from-amber-500/5',
    chartColor: '#f59e0b',
  },
  SOLUSDT: {
    symbol: 'SOLUSDT', name: 'SOL', fullName: 'Solana', pair: 'SOL / USDT', tvSymbol: 'BINANCE:SOLUSDT', futuresTvSymbol: 'BINANCE:SOLUSDT.P',
    icon: Sol,
    colorClass: 'text-purple-500', bgClass: 'bg-purple-500/10', hoverBgClass: 'hover:bg-purple-500/20', gradientClass: 'from-purple-500/5',
    chartColor: '#a855f7',
  },
  XRPUSDT: {
    symbol: 'XRPUSDT', name: 'XRP', fullName: 'XRP Ledger', pair: 'XRP / USDT', tvSymbol: 'BINANCE:XRPUSDT', futuresTvSymbol: 'BINANCE:XRPUSDT.P',
    priceDecimals: 4, icon: Xrp,
    // 官方 X 符号是黑/白单色，图标跟前景色走；面板底色/走势线仍用蓝系区分
    colorClass: 'text-foreground', bgClass: 'bg-sky-500/10', hoverBgClass: 'hover:bg-sky-500/20', gradientClass: 'from-sky-500/5',
    chartColor: '#0ea5e9',
  },
  BNBUSDT: {
    symbol: 'BNBUSDT', name: 'BNB', fullName: 'BNB Chain', pair: 'BNB / USDT', tvSymbol: 'BINANCE:BNBUSDT', futuresTvSymbol: 'BINANCE:BNBUSDT.P',
    icon: Bnb,
    colorClass: 'text-yellow-400', bgClass: 'bg-yellow-400/10', hoverBgClass: 'hover:bg-yellow-400/20', gradientClass: 'from-yellow-400/5',
    chartColor: '#f0b90b',
  },
  ZECUSDT: {
    symbol: 'ZECUSDT', name: 'ZEC', fullName: 'Zcash', pair: 'ZEC / USDT', tvSymbol: 'BINANCE:ZECUSDT', futuresTvSymbol: 'BINANCE:ZECUSDT.P',
    icon: Zec,
    colorClass: 'text-amber-400', bgClass: 'bg-amber-400/10', hoverBgClass: 'hover:bg-amber-400/20', gradientClass: 'from-amber-400/5',
    chartColor: '#f4b728',
  },
  // HYPE：Binance 主站只有永续没现货，归 crypto 但按纯合约走
  HYPEUSDT: {
    symbol: 'HYPEUSDT', name: 'HYPE', fullName: 'Hyperliquid', pair: 'HYPE / USDT', tvSymbol: 'BINANCE:HYPEUSDT.P', futuresTvSymbol: 'BINANCE:HYPEUSDT.P',
    priceDecimals: 3, icon: Hype,
    colorClass: 'text-teal-400', bgClass: 'bg-teal-400/10', hoverBgClass: 'hover:bg-teal-400/20', gradientClass: 'from-teal-400/5',
    chartColor: '#50d2c1', futuresOnly: true,
  },
  XAUUSDT: {
    symbol: 'XAUUSDT', name: 'XAUUSDT', pair: 'XAU / USDT', tvSymbol: 'TVC:GOLD', futuresTvSymbol: 'BINANCE:XAUUSDT.P',
    icon: XauPerp,
    colorClass: 'text-foreground', bgClass: 'bg-yellow-500/10', hoverBgClass: 'hover:bg-yellow-500/20', gradientClass: 'from-yellow-500/5',
    chartColor: '#eab308', category: 'tradfi', tradfiSub: 'commodity', futuresOnly: true,
  },
  CLUSDT: {
    symbol: 'CLUSDT', name: 'CLUSDT', pair: 'CL / USDT', tvSymbol: 'TVC:USOIL', futuresTvSymbol: 'BINANCE:CLUSDT.P',
    icon: ClPerp,
    colorClass: 'text-foreground', bgClass: 'bg-stone-500/10', hoverBgClass: 'hover:bg-stone-500/20', gradientClass: 'from-stone-500/5',
    chartColor: '#78716c', category: 'tradfi', tradfiSub: 'commodity', futuresOnly: true,
  },
  // TradFi 同一子类里的先后就是列表里的先后
  NVDAUSDT: {
    symbol: 'NVDAUSDT', name: 'NVDAUSDT', pair: 'NVDA / USDT', tvSymbol: 'NASDAQ:NVDA', futuresTvSymbol: 'BINANCE:NVDAUSDT.P',
    icon: NvdaPerp,
    colorClass: 'text-foreground', bgClass: 'bg-lime-500/10', hoverBgClass: 'hover:bg-lime-500/20', gradientClass: 'from-lime-500/5',
    chartColor: '#76b900', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  SNDKUSDT: {
    symbol: 'SNDKUSDT', name: 'SNDKUSDT', pair: 'SNDK / USDT', tvSymbol: 'NASDAQ:SNDK', futuresTvSymbol: 'BINANCE:SNDKUSDT.P',
    icon: SndkPerp,
    colorClass: 'text-foreground', bgClass: 'bg-red-500/10', hoverBgClass: 'hover:bg-red-500/20', gradientClass: 'from-red-500/5',
    chartColor: '#e10600', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  // ANT：Anthropic pre-IPO 永续，没有上市代码，图表跟 SPCX 一样直接用币安的合约行情
  ANTUSDT: {
    symbol: 'ANTUSDT', name: 'ANTUSDT', pair: 'ANT / USDT', tvSymbol: 'BINANCE:ANTUSDT.P', futuresTvSymbol: 'BINANCE:ANTUSDT.P',
    icon: AntPerp,
    colorClass: 'text-foreground', bgClass: 'bg-orange-400/10', hoverBgClass: 'hover:bg-orange-400/20', gradientClass: 'from-orange-400/5',
    chartColor: '#d97757', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  MSTRUSDT: {
    symbol: 'MSTRUSDT', name: 'MSTRUSDT', pair: 'MSTR / USDT', tvSymbol: 'NASDAQ:MSTR', futuresTvSymbol: 'BINANCE:MSTRUSDT.P',
    icon: MstrPerp,
    colorClass: 'text-foreground', bgClass: 'bg-orange-500/10', hoverBgClass: 'hover:bg-orange-500/20', gradientClass: 'from-orange-500/5',
    chartColor: '#fa660f', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  SOXLUSDT: {
    symbol: 'SOXLUSDT', name: 'SOXLUSDT', pair: 'SOXL / USDT', tvSymbol: 'AMEX:SOXL', futuresTvSymbol: 'BINANCE:SOXLUSDT.P',
    icon: SoxlPerp,
    colorClass: 'text-foreground', bgClass: 'bg-emerald-500/10', hoverBgClass: 'hover:bg-emerald-500/20', gradientClass: 'from-emerald-500/5',
    chartColor: '#0063a6', category: 'tradfi', tradfiSub: 'etf', futuresOnly: true, market: 'US',
  },
  SKHYNIXUSDT: {
    symbol: 'SKHYNIXUSDT', name: 'SKHYNIXUSDT', pair: 'SKHYNIX / USDT', tvSymbol: 'KRX:000660', futuresTvSymbol: 'BINANCE:SKHYNIXUSDT.P',
    icon: SkhynixPerp,
    colorClass: 'text-foreground', bgClass: 'bg-orange-600/10', hoverBgClass: 'hover:bg-orange-600/20', gradientClass: 'from-orange-600/5',
    chartColor: '#ea580c', category: 'tradfi', tradfiSub: 'asia', futuresOnly: true, market: 'KRX',
  },
  MUUSDT: {
    symbol: 'MUUSDT', name: 'MUUSDT', pair: 'MU / USDT', tvSymbol: 'NASDAQ:MU', futuresTvSymbol: 'BINANCE:MUUSDT.P',
    icon: MuPerp,
    colorClass: 'text-foreground', bgClass: 'bg-blue-500/10', hoverBgClass: 'hover:bg-blue-500/20', gradientClass: 'from-blue-500/5',
    chartColor: '#3b82f6', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  KORUUSDT: {
    symbol: 'KORUUSDT', name: 'KORUUSDT', pair: 'KORU / USDT', tvSymbol: 'AMEX:KORU', futuresTvSymbol: 'BINANCE:KORUUSDT.P',
    icon: KoruPerp,
    colorClass: 'text-foreground', bgClass: 'bg-rose-500/10', hoverBgClass: 'hover:bg-rose-500/20', gradientClass: 'from-rose-500/5',
    chartColor: '#f43f5e', category: 'tradfi', tradfiSub: 'etf', futuresOnly: true, market: 'US',
  },
  QQQUSDT: {
    symbol: 'QQQUSDT', name: 'QQQUSDT', pair: 'QQQ / USDT', tvSymbol: 'NASDAQ:QQQ', futuresTvSymbol: 'BINANCE:QQQUSDT.P',
    icon: QqqPerp,
    colorClass: 'text-foreground', bgClass: 'bg-indigo-500/10', hoverBgClass: 'hover:bg-indigo-500/20', gradientClass: 'from-indigo-500/5',
    chartColor: '#3b82f6', category: 'tradfi', tradfiSub: 'etf', futuresOnly: true, market: 'US',
  },
  SPCXUSDT: {
    symbol: 'SPCXUSDT', name: 'SPCXUSDT', pair: 'SPCX / USDT', tvSymbol: 'BINANCE:SPCXUSDT.P', futuresTvSymbol: 'BINANCE:SPCXUSDT.P',
    icon: SpcxPerp,
    colorClass: 'text-foreground', bgClass: 'bg-violet-500/10', hoverBgClass: 'hover:bg-violet-500/20', gradientClass: 'from-violet-500/5',
    chartColor: '#8b5cf6', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  CRCLUSDT: {
    symbol: 'CRCLUSDT', name: 'CRCLUSDT', pair: 'CRCL / USDT', tvSymbol: 'NYSE:CRCL', futuresTvSymbol: 'BINANCE:CRCLUSDT.P',
    icon: CrclPerp,
    colorClass: 'text-foreground', bgClass: 'bg-sky-400/10', hoverBgClass: 'hover:bg-sky-400/20', gradientClass: 'from-sky-400/5',
    chartColor: '#5fbfff', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
  GOOGLUSDT: {
    symbol: 'GOOGLUSDT', name: 'GOOGLUSDT', pair: 'GOOGL / USDT', tvSymbol: 'NASDAQ:GOOGL', futuresTvSymbol: 'BINANCE:GOOGLUSDT.P',
    icon: GooglPerp,
    colorClass: 'text-foreground', bgClass: 'bg-blue-500/10', hoverBgClass: 'hover:bg-blue-500/20', gradientClass: 'from-blue-500/5',
    chartColor: '#4285f4', category: 'tradfi', tradfiSub: 'us', futuresOnly: true, market: 'US',
  },
};

export const COIN_LIST = Object.values(COIN_MAP).filter(c => !c.category);
/** TradFi 全部标的：先按子标签顺序分段（美股、ETF、大宗商品、亚股），同一类里按 COIN_MAP 先后 */
export const TRADFI_LIST = TRADFI_SUBS.flatMap(sub =>
  Object.values(COIN_MAP).filter(c => c.category === 'tradfi' && c.tradfiSub === sub));

/** TradFi 某个子标签下的标的，按 COIN_MAP 里的先后排 */
export function tradfiListOf(sub: TradfiSub): CoinCfg[] {
  return TRADFI_LIST.filter(c => c.tradfiSub === sub);
}
export const DEFAULT_SYMBOL = 'BTCUSDT';

export function getCoin(symbol?: string): CoinCfg {
  return COIN_MAP[symbol ?? ''] ?? COIN_MAP[DEFAULT_SYMBOL];
}

export function getCoinPriceDecimals(symbol?: string): number {
  return getCoin(symbol).priceDecimals ?? 2;
}

/** 最小价格步长（由 priceDecimals 推导）：2 位小数 → 0.01 */
export function getCoinPriceStep(symbol?: string): number {
  const d = getCoinPriceDecimals(symbol);
  return Number((1 / 10 ** d).toFixed(d));
}

export function formatCoinPrice(symbol: string | undefined, value?: number | null): string {
  return fmtNum(value, getCoinPriceDecimals(symbol));
}
