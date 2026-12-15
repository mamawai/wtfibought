import { BrowserRouter, Routes, Route, Navigate, Outlet } from 'react-router-dom';
import { useMemo, useEffect, lazy, Suspense } from 'react';
import { Loader2 } from 'lucide-react';
import { Layout } from './components/Layout';
import { Home } from './pages/Home';
import { BStockList } from './pages/BStockList';
import { BStockRoute } from './pages/BStockDetail';
import { Portfolio } from './pages/Portfolio';
import { PositionHistory } from './pages/PositionHistory';
import { Ledger } from './pages/Ledger';
import { Trades } from './pages/Trades';
import { UserProfile } from './pages/UserProfile';
import { CoinRoute } from './pages/Coin';
import { CoinSelect } from './pages/CoinSelect';
import { TradFiSelect } from './pages/TradFiSelect';
import { Markets } from './pages/Markets';
import { Ranking } from './pages/Ranking';
import { Comments } from './pages/Comments';
import { Login } from './pages/Login';
import { Admin } from './pages/Admin';
import { Intro } from './pages/Intro';
import { Me } from './pages/Me';
import { Prediction } from './pages/Prediction';
import { AiAgent } from './pages/AiAgent';
import { Arena } from './pages/Arena';
import { ArenaDetail } from './pages/ArenaDetail';
import { MyTrader, MyTraderHome, MyTraderRoute } from './pages/MyTrader';
import { TraderBookRoute } from './pages/TraderBook';
import { Strategies } from './pages/Strategies';
import { Backtest } from './pages/Backtest';
import { TestnetMonitor } from './pages/TestnetMonitor';
import { ForceOrders } from './pages/ForceOrders';
import { EconCalendar } from './pages/EconCalendar';
import { useUserStore } from './stores/userStore';

// 指令生成器单独成 chunk，主包不为它涨
const PromptGen = lazy(() => import('./pages/PromptGen').then(m => ({ default: m.PromptGen })));
const pageLoading = (
  <div className="flex justify-center p-8"><Loader2 className="w-5 h-5 animate-spin text-muted-foreground" /></div>
);

declare global {
  interface Window {
    /** 开屏动画的收尾钩子，定义在 index.html 内联脚本里（那边还有 6s 兜底，漏调不会卡死） */
    __wiibSplashDone?: () => void;
  }
}

/**
 * 登录守卫，作为无路径的分组路由套住"本人账户/操作"那批页面，游客直接去登录。
 * 判 token 不判 user，这么写为了刷新不闪登录页（token 同步恢复、user 异步）；
 * 页面内要用 user 的自己判 null 等它到（见 Portfolio）
 */
function RequireAuth() {
  const token = useUserStore(s => s.token);
  return token ? <Outlet /> : <Navigate to="/login" replace />;
}

function App() {
  const { token, fetchUser } = useUserStore();
  const fetchKey = useMemo(() => (token ? `auth:current:${token}` : null), [token]);

  // 开屏一直遮到用户信息就位，顺带把顶栏"登录→用户名"那一下闪烁盖掉。
  // 游客没 token 不发请求，直接放行，否则开屏要一路等到 6s 兜底。
  // 拉完还是"有 token 没 user"（5xx/超时/断网）就退避重拉：2s 起翻倍、封顶 30s，网络恢复立刻补一次；
  // 401 时 fetchUser 会清 token，key 一变这一轮就收了
  useEffect(() => {
    if (fetchKey == null) { window.__wiibSplashDone?.(); return; }
    let alive = true;
    let busy = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let delay = 2000;
    const stuck = () => { const s = useUserStore.getState(); return !!s.token && !s.user; };
    const load = async () => {
      busy = true;
      await fetchUser();
      busy = false;
      if (!alive || !stuck()) return;
      timer = setTimeout(() => { if (stuck()) void load(); }, delay);
      delay = Math.min(delay * 2, 30_000);
    };
    // 开屏只等头一次
    void load().finally(() => window.__wiibSplashDone?.());
    const onOnline = () => {
      if (busy || !stuck()) return;
      clearTimeout(timer);
      void load();
    };
    window.addEventListener('online', onOnline);
    return () => {
      alive = false;
      clearTimeout(timer);
      window.removeEventListener('online', onOnline);
    };
  }, [fetchKey, fetchUser]);

  // 别的标签页登录、退出、换号：token 跟本页不一样就整页刷新，本页按旧身份拉的数据一起作废。
  // 刷新前先把内存 token 对齐，不然本页刷新前再 set 一下 persist 会把旧 token 写回去；
  // 对齐时写进去的值跟 storage 里一样，不会再触发别的页
  useEffect(() => {
    const key = useUserStore.persist.getOptions().name;
    const onStorage = (e: StorageEvent) => {
      if (e.key !== key) return;
      const stored = e.newValue ? JSON.parse(e.newValue) as { state?: { token?: string | null } } : null;
      const next = stored?.state?.token ?? null;
      if (next === useUserStore.getState().token) return;
      useUserStore.setState({ token: next });
      window.location.reload();
    };
    window.addEventListener('storage', onStorage);
    return () => window.removeEventListener('storage', onStorage);
  }, []);

  return (
    <BrowserRouter>
      <Routes>
        <Route path="/login" element={<Login />} />
        <Route
          path="/*"
          element={
            <Layout>
              <Routes>
                {/* 游客能看的页：行情、榜单、竞技场、全站成交、留言板、爆仓。
                    页里要登录的接口自己按 token 判，游客不发；游客误发的 401 拦截器不弹人 */}
                <Route path="/" element={<Home />} />
                <Route path="/intro" element={<Intro />} />
                {/* 三个市场列表共用一层页签，切市场时那一层不重挂 */}
                <Route element={<Markets />}>
                  <Route path="/bstock" element={<BStockList />} />
                  <Route path="/coin" element={<CoinSelect />} />
                  <Route path="/tradfi" element={<TradFiSelect />} />
                </Route>
                {/* 旧的大宗商品列表地址（书签、intro 页还链着），落到 TradFi 的大宗子标签 */}
                <Route path="/commodity" element={<Navigate to="/tradfi?sub=commodity" replace />} />
                <Route path="/bstock/:symbol" element={<BStockRoute />} />
                <Route path="/trades" element={<Trades />} />
                <Route path="/coin/:symbol" element={<CoinRoute />} />
                <Route path="/ranking" element={<Ranking />} />
                <Route path="/comments" element={<Comments />} />
                <Route path="/arena" element={<Arena />} />
                <Route path="/arena/:id" element={<ArenaDetail />} />
                <Route path="/force-orders" element={<ForceOrders />} />
                <Route path="/calendar" element={<EconCalendar />} />
                {/* 本人账户/操作页，没登录没意义 */}
                <Route element={<RequireAuth />}>
                  <Route path="/portfolio" element={<Portfolio />} />
                  <Route path="/portfolio/history" element={<PositionHistory />} />
                  <Route path="/ledger" element={<Ledger />} />
                  <Route path="/user/:id" element={<UserProfile />} />
                  <Route path="/admin" element={<Admin />} />
                  <Route path="/me" element={<Me />} />
                  <Route path="/prediction" element={<Prediction />} />
                  <Route path="/ai" element={<AiAgent />} />
                  {/* /my-trader 跳到名下第一个，一个都没有跳新建 */}
                  <Route path="/my-trader" element={<MyTraderHome />} />
                  <Route path="/my-trader/new" element={<MyTrader traderId={null} />} />
                  <Route path="/my-trader/:id" element={<MyTraderRoute />} />
                  <Route path="/my-trader/:id/ledger" element={<TraderBookRoute />} />
                  <Route path="/prompt-gen" element={<Suspense fallback={pageLoading}><PromptGen /></Suspense>} />
                  <Route path="/strategies" element={<Strategies />} />
                  <Route path="/backtest" element={<Backtest />} />
                  <Route path="/testnet" element={<TestnetMonitor />} />
                </Route>
                <Route path="*" element={<Navigate to="/" replace />} />
              </Routes>
            </Layout>
          }
        />
      </Routes>
    </BrowserRouter>
  );
}

export default App;
