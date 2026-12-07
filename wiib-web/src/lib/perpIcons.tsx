import type { ComponentType } from 'react';
import type { LucideProps } from 'lucide-react';
import { Ant, Crcl, Googl, Mstr, Mu, Nvda, Qqq, Skhynix, Sndk, Soxl, Spcx } from './stockIcons';

/**
 * TradFi 永续合约的图标：公司官方 logo + 右上角一颗圆形 PF 角标（PF = 永续合约）。
 * 角标画在同一个 svg 里，图标走到哪（行情行、交易页页头、点行过渡、持仓）角标就跟到哪。
 * 角标填墨、字用底色，外圈一道底色描边把它跟 logo 隔开，亮暗主题自动反过来
 */
function PerpIcon({ logo: Logo, className, ...rest }: LucideProps & { logo: ComponentType<LucideProps> }) {
  return (
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" className={className} {...rest}>
      {/* logo 缩到 21 靠左下，右上角让给角标，角标压一点在 logo 上 */}
      <Logo x="0" y="3" width="21" height="21" />
      <circle cx="18.6" cy="5.4" r="5.4" fill="var(--color-foreground)" stroke="var(--color-background)" strokeWidth="1.1" />
      <text x="18.6" y="5.6" textAnchor="middle" dominantBaseline="central" fill="var(--color-background)"
            fontSize="5.4" fontWeight="800" letterSpacing="-.2" style={{ fontFamily: 'var(--font-sans)' }}>PF</text>
    </svg>
  );
}

export const SndkPerp = (p: LucideProps) => <PerpIcon logo={Sndk} {...p} />;
export const SoxlPerp = (p: LucideProps) => <PerpIcon logo={Soxl} {...p} />;
export const SkhynixPerp = (p: LucideProps) => <PerpIcon logo={Skhynix} {...p} />;
export const MuPerp = (p: LucideProps) => <PerpIcon logo={Mu} {...p} />;
// KORU（韩国 3 倍做多 ETF）跟 SOXL 同是 Direxion 发行，用同一个 Direxion 的 x
export const KoruPerp = (p: LucideProps) => <PerpIcon logo={Soxl} {...p} />;
export const SpcxPerp = (p: LucideProps) => <PerpIcon logo={Spcx} {...p} />;
export const NvdaPerp = (p: LucideProps) => <PerpIcon logo={Nvda} {...p} />;
export const AntPerp = (p: LucideProps) => <PerpIcon logo={Ant} {...p} />;
export const MstrPerp = (p: LucideProps) => <PerpIcon logo={Mstr} {...p} />;
export const QqqPerp = (p: LucideProps) => <PerpIcon logo={Qqq} {...p} />;
export const CrclPerp = (p: LucideProps) => <PerpIcon logo={Crcl} {...p} />;
export const GooglPerp = (p: LucideProps) => <PerpIcon logo={Googl} {...p} />;

// 大宗商品没有官方 logo，照币种图标的路数画：纯色圆底 + 白色图形。颜色写死，不跟 currentColor

/** 黄金：金色圆底，三块金条码成两层 */
const Xau = ({ className, ...rest }: LucideProps) => (
  <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" className={className} {...rest}>
    <circle cx="12" cy="12" r="12" fill="#E8A92A" />
    <g fill="#fff">
      <path d="M4.6 17.4l1.1-3.2h4.6l1.1 3.2z" />
      <path d="M12.6 17.4l1.1-3.2h4.6l1.1 3.2z" />
      <path d="M8.6 13.2l1.1-3.2h4.6l1.1 3.2z" />
    </g>
  </svg>
);

/** 原油：石板灰圆底（亮暗两种底色上都看得出圆），白色油滴，左下一道反光 */
const Cl = ({ className, ...rest }: LucideProps) => (
  <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" className={className} {...rest}>
    <circle cx="12" cy="12" r="12" fill="#4A5160" />
    <path d="M12 5.2s-4.8 5.3-4.8 8.6a4.8 4.8 0 0 0 9.6 0c0-3.3-4.8-8.6-4.8-8.6z" fill="#fff" />
    <path d="M9.9 14.1a2.2 2.2 0 0 0 1.6 2.3" stroke="#4A5160" strokeWidth="1.1" fill="none" strokeLinecap="round" />
  </svg>
);

export const XauPerp = (p: LucideProps) => <PerpIcon logo={Xau} {...p} />;
export const ClPerp = (p: LucideProps) => <PerpIcon logo={Cl} {...p} />;
