# 系统架构

后端就三个 Java 进程：一个收行情，一个管账和撮合，一个跑 AI 和策略。行情走 Redis，账记在 PostgreSQL。

AI 部分怎么搭另有一篇：[Agent Harness 架构](./agent-harness/architecture.md)。怎么跑起来看 [部署](./deploy.md)。

## 三个进程

```mermaid
flowchart LR
    BN["Binance"] -->|"实时行情"| FEED["wiib-feed<br/>收行情"]
    FEED --> REDIS[("Redis<br/>行情总线")]
    FEED -->|"K 线"| DB[("PostgreSQL")]
    REDIS --> SIM["wiib-sim<br/>撮合 · 账本"]
    REDIS --> AGENT["wiib-agent<br/>AI · 策略"]
    AGENT -->|"下单 · 查账"| SIM
    SIM --> DB
    AGENT --> DB
    SIM <--> WEB["网页"]
    AGENT <--> WEB
```

| 进程 | 干什么 | 谁会连它 |
|---|---|---|
| **wiib-feed** `8081` | 唯一订阅交易所实时行情的进程。收到什么写什么，不做交易判断 | 只有内部 |
| **wiib-sim** `8080` | 用户、下单、撮合、强平、账单。网页上跳动的价格也从它这里推 | 网页 |
| **wiib-agent** `8082` | AI 交易员、对话、策略信号。仓位和钱不归它管，要下单就请 sim 下 | 网页 |

图上另外四格：

| 图上写的 | 是什么 |
|---|---|
| Binance | 行情来源，真实的交易所 |
| Redis | 内存数据库，行情的中转站：feed 写，sim 和 agent 读 |
| PostgreSQL | 持久化数据库：用户、订单、仓位、流水、K 线历史、AI 决策记录 |
| 网页 | 前端界面，同时连接 sim 和 agent |

**行情只经 Redis 传，谁也不用等谁。** 例子：重新部署 agent 的时候，网页照样看价、照样下单。

这三个进程之间直接调接口的只有两处，都要带内部令牌：agent 找 sim 下单、查账；sim 找 feed 问行情连接好不好，给监控面板用。

**网页同时连着 sim 和 agent，按路径分。** `/api/ai`、`/api/testnet`、`/api/admin/ai-agent` 去 agent，其余的 `/api` 和 `/ws` 去 sim。本地由 Vite 转发，线上由反向代理转发，两边的规则要改一起改，不然本地是好的，上线就 404。

## 实时数据怎么走

**feed 把 Binance 的行情分门别类写进 Redis，谁要哪类就读哪类。** 图上是最要紧的几类：

```mermaid
flowchart LR
    binance["Binance"] --> feed["wiib-feed"]
    subgraph redis["Redis"]
        priceAndBook["最新价 · 盘口"]
        trades["逐笔成交"]
        priceBroadcast["价格广播"]
        klineClose["5 分钟 K 线收盘"]
        webQuotes["给网页看的行情"]
    end
    subgraph sim["wiib-sim"]
        marketFill["市价单成交"]
        triggerOrders["触发限价 · 止损 · 止盈"]
        liquidation["强平"]
        relayToWeb["转推"]
    end
    subgraph agent["wiib-agent"]
        watchPrice["盯价位 · 抓急涨急跌"]
        wakeTrader["叫醒 AI 交易员 · 跑策略"]
    end
    feed --> priceAndBook --> marketFill
    feed --> trades --> triggerOrders
    feed --> priceBroadcast --> liquidation
    priceBroadcast --> watchPrice
    feed --> klineClose --> wakeTrader
    feed --> webQuotes --> relayToWeb --> web["网页"]
```

图上每一格是什么：

| 图上写的 | 是什么 | 谁拿它干什么 |
|---|---|---|
| 最新价 · 盘口 | 各币的最新价格，和买卖两边的挂单 | sim 给市价单计算成交价 |
| 逐笔成交 | Binance 上的每一笔真实成交 | sim 据此触发限价单、止损、止盈 |
| 价格广播 | 价格变动的实时通知 | sim 判断是否强平（保证金不足时强制平仓）；agent 检查 AI 交易员设的价位和持仓币的急涨急跌，命中就唤醒它 |
| 5 分钟 K 线收盘 | 每根 5 分钟 K 线结束的事件 | agent 让策略计算信号；到 1 小时或 4 小时 K 线收盘时唤醒 AI 交易员 |
| 给网页看的行情 | 面向浏览器的价格、K 线、盘口 | sim 原样转推给网页 |

- **漏一条会出错的，排队存着；漏一条不要紧的，直接广播。** 逐笔成交和 K 线收盘存在 Redis Stream 里（一种能按顺序读、记得住读到哪的队列），重启了接着读。价格每秒都有新的，漏一条等下一条就行，所以用广播。
- **网页的实时行情只从 sim 来。** feed 发到 Redis，sim 原样转给浏览器。agent 直接推给网页的只有 AI 的输出。
- **5 分钟 K 线收盘还会存进数据库**，回测和策略要的历史就从这里读。

要更早的历史，sim 和 agent 会自己去问 Binance 的 REST 接口，不走这张图。

## 一笔单子怎么成交

```mermaid
flowchart LR
    U["真人"] --> CHK{"校验<br/>钱 · 杠杆 · 数量"}
    A["AI · 策略"] --> CHK
    CHK -->|"不过"| REJ["拒单"]
    CHK -->|"过"| NOW{"现在能成交吗"}
    NOW -->|"能"| TX["按盘口算价<br/>动余额 · 改仓位 · 记流水"]
    NOW -->|"不能"| WAIT["占住钱或币<br/>挂着等"]
    WAIT -->|"有成交穿过挂单价"| TX2["按挂单价成交<br/>动余额 · 改仓位 · 记流水"]
```

图上每一格是什么：

| 图上写的 | 是什么 |
|---|---|
| 校验 | 下单前检查余额、杠杆范围、最小下单量。真人和 AI 用同一套 |
| 拒单 | 校验不通过，订单不创建，资金不变 |
| 现在能成交吗 | 市价单立即成交；限价单价格未到就挂单等待 |
| 按盘口算价 | 按 Binance 当前盘口（买卖两边的挂单）逐档吃单，取成交均价 |
| 占住钱或币，挂着等 | 买单冻结资金，卖单冻结持仓，防止挂单期间被其他订单占用 |
| 按挂单价成交 | Binance 出现穿过挂单价的真实成交时触发，成交价为挂单价 |
| 动余额 · 改仓位 · 记流水 | 三步在同一个数据库事务里，全部成功或全部撤回 |

例子：BTC 现价 64,000，你挂 63,500 买。单子先挂着，钱占住。后来 Binance 上真出现一笔 63,499 的成交，sim 从成交队列里读到它，你的单子就按 63,500 成交。

成交之后，止损、止盈、强平也是同样的路数：等行情碰到那个价，再触发一笔平仓。止损止盈看成交价，强平看标记价（交易所算出来的公允价，比成交价平稳）。

AI 交易员的止损被打，或者被强平，sim 会往 Redis 发一条消息，agent 读到就叫醒它。

三条规矩：

- **数据库说了算，Redis 只管找得快。** 挂单价、止损价按价格排好序放在 Redis 里，行情一来马上知道碰到了谁。Redis 里的丢了也不怕，每小时会按数据库补一遍。
- **同一张单只会成交一次。** 一张单可能同时被几条路触发，数据库只让第一个把它从「挂单」改成「已触发」，后来的都落空。
- **钱和流水一起动。** 余额一变，切面（`LedgerAspect`，自动插在每次改余额之后的一段代码）就在同一个事务里记一笔流水。流水记不上，整笔交易撤回。

## 断了怎么办

| 出了什么事 | 会怎样 |
|---|---|
| 和 Binance 断线 | 自动重连。行情停了超过 30 秒，不接新的买入和开仓；手里的照样能市价卖掉、平掉 |
| 断线那段错过了行情 | 连上后拉 1 分钟 K 线，把该触发的补上。断了超过 1 小时就不补 |
| 广播漏了价格 | 每 30 秒把仓位和挂单全查一遍 |
| 发新版 | 每个服务有 a、b 两个槽位，前面一个网关。新的先在空槽位起好，再切过去，旧的做完手上的活才停 |

发版脚本在 `deploy/`，新旧交接的公共代码在 `wiib-common` 的 `handover/`。

## AI 和策略

**AI**：用到大模型的有六处，交易员、整理记忆、对话、指令生成器、行为分析、复盘教练。它们互不调用，只经数据库交换数据。交易员在 sim 里有自己的子账户，和真人过同一套校验。细节看 [Agent Harness 架构](./agent-harness/architecture.md)。

**策略**：斐波回撤、挤压动量、海龟突破三套，每根 5 分钟 K 线收盘算一次信号。默认在 sim 里各开一个账户跑，填了 Testnet 的 key 也可以换到 Binance Testnet 上跑。回测和实时跑用的是同一份策略代码。

## 代码在哪

| 目录 | 是什么 |
|---|---|
| `wiib-feed` | 收行情。每条行情流一个类，在 `stream/` |
| `wiib-sim` | 模拟盘。撮合和结算在 `service/`，记账在 `ledger/` |
| `wiib-agent` | AI。每处用大模型的地方一个目录，按 [阅读指南](./agent-harness/tutorial.md) 读 |
| `wiib-quant` | 库，跑在 agent 进程里：行情取数、指标、策略、回测 |
| `wiib-common` | 库，大家共用：Redis 通道、数据库实体、Binance 客户端 |
| `wiib-web` | 网页，React |
| `wiib-intro` | 介绍站，纯静态页面 |
| `wiib-alpha` | 因子挖掘，Python，只给管理员用。单独部署，占 `/alpha` 和 `/api/alpha` 两个路径，不起它不影响别的 |
| `sql/` | 建库脚本 |
