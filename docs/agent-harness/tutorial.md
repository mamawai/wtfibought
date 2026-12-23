# Agent Harness 阅读指南

**这份文档解决一个问题**：`wiib-agent` 下有四万行 Java（两门语言的文案也写在里面；测试三万多行，再加前端对话模块约 3900 行），从哪儿开始读、按什么顺序读、读到哪一段该停下来先补背景。

它不是 API 文档，也不重复 [architecture.md](./architecture.md) 已经讲过的架构。那份文档回答"这套东西是什么"，这份文档回答"**我该按什么顺序把它读懂**"。

> **行号会漂。** 全文一律按**方法名 / 常量名**定位，需要找的时候 grep 名字。个别标了行号的只表示"大概在文件哪个位置"。

---

## 第 0 章 · 先建立地图（10 分钟，只读不写代码）

先读同目录的 [Agent Harness 架构](./architecture.md)，只需要记住三件事：

1. **装置之间只经 PostgreSQL 咬合**。没有任何一个直接调用另一个——chat 想知道 trader 干了什么，读的是 trader 自己写下的表。
2. **选型只有一条准则**：固定步骤写死成代码，开放决策才交给模型循环。同一条准则也管形态内部——chat 一轮的**骨架**（读历史 → 主 agent 跑 → 落库）是几行普通 Java（`ChatTurnRunner`），长活不在轮里等、派成后台子运行（`ChildRunRegistry`）；取什么数、派不派子 agent 这类**开放决策**全在主 agent 那一个 `ReactLoop` 里。
3. **模型来源两条轨**：面向用户的全部 BYOK（用户自带 key，AES-GCM 加密存库）；平台自己只剩 `newsTranslation` 一个功能位（外加可空备用位）买单（见 `runtime/AiAgentRuntimeManager`）——行为分析已在 2026-08 切到用户自己的 key。

### 六处装置速查

| 装置 | 形态 | 循环 | 触发 | 代码在 |
|---|---|:---:|---|---|
| **trader agent** | ReAct 循环（26 工具，一轮管整盘或只管一个币，几轮可并行） | ✓ | K 线收盘 / 盯盘条件命中 / 持仓事件 / 波动警报 / 权益回落警报 / 手动 | `trader/`（现场流与轨迹见 5.6） |
| **chat agent** | 单 ReAct 主 agent + 后台子运行 | ✓ | 用户提问 | `chat/`（子运行在 `chat/run/`） |
| **整理记忆 agent** | ReAct 循环（1 个只读工具） | ✓ | 每天新加坡 08:00 / 委托人手动点 | `learning/ReviewRunner` |
| **指令生成器** | ReAct 循环（9 个工具）+ 单次调用的写稿人 | ✓ | 委托人在配置页打开它 | `promptgen/` |
| **behavior workflow** | 单次调用，无工具 | ✗ | 对话里的 `analyze_my_behavior` | `behavior/` |
| **replay coach** | 单次流式调用，无工具 | ✗ | 手动复盘点「AI 提示 / AI 评估」 | `replay/ReplayCoachService` |

（还有一处 `analysis/DeepAnalysisService`：Bull∥Bear + Judge 三次调用的**固定编排**，挂在 chat 主 agent 上当工具用、批准后转后台子运行跑，不是独立装置。）

### 建议的阅读顺序

```mermaid
flowchart LR
    W["① 热身<br/>两个小文件"] --> C["② 主线<br/>chat agent"]
    C --> T["③ ReactLoop 读法<br/>（必须在主线之后）"]
    T --> I["④ i18n<br/>（横跨两条链）"]
    I --> TR["⑤ trader agent"]
    TR --> L["⑥ 整理记忆"]
    L --> ONE["⑦ 三处一次性调用"]
    ONE --> FE["⑧ 前端"]
    FE --> TEST["⑨ 拿测试当说明书"]
```

**为什么从 chat 开始而不是从 trader**：trader 是业务最重的（要动真账本、有护栏、有调度），chat 是**循环用得最深的**（闸门 + 保险丝 + 中断 + 收件箱全在主 agent 那一个叶子上，外带两轮之间的上下文整理和一套后台子运行）。先啃循环、再看业务，比反过来省力——trader 里那些看着奇怪的写法多半在 chat 里也出现过，而且 chat 那边有注释解释过为什么。

**只想读懂 trader 的捷径**：[architecture.md](./architecture.md) 的「一轮从头到尾」那张图 → 第 3 章 → 第 5 章。

**i18n 单开一章插在中间**：它不是"翻译"这么简单，它改了叶子的缓存键、改了旧数据的识别方式（认的时候要遍历全部语言）。不先过一遍，读 trader 的提示词组装会一直卡在"`WAKE.xxx()` 是哪儿来的、它怎么知道该出中文还是英文"。

---

## 第 1 章 · 热身：两个小文件（20 分钟）

目的是熟悉这个仓库的代码风格和注释密度，别一上来就啃几百上千行的大文件（最大的几个是 `TradeTools`、`WakeObservation`、`TraderService`、`TraderPlanStore`）。

| 文件 | 读它干什么 |
|---|---|
| `trader/trade/AccountGate.java` | 一把锁加一份最近动作的记录，几十行。看它怎么让几轮在同一个账户上排队，又怎么让后动的那一轮知道别人做过什么（第 5 章要用） |
| `chat/tools/ToolRunContext.java` | 会话号怎么到工具方法体：`ChatTurnRunner` 把它传给 `ReactLoop.run`，循环执行工具时放进 Spring AI 的 `ToolContext`，工具声明一个 `ToolContext` 参数就读得到（不进 schema，模型看不见）。闸门拿的是同一个会话号，见第 2 章站点 8 |

读完这两个，你应该能感觉到：**这个仓库的注释讲"为什么"不讲"做了什么"**。看到一段费解的代码，先找它头上那句注释，多半解释了它为什么不能写成更直觉的样子。

---

## 第 2 章 · 主线：一次对话从点击到出字（3~4 小时）

这是整份指南的主体。按下面的顺序读，每一站都是上一站的直接下游。

### 站点表

| # | 站点 | 位置 | 看什么 |
|---|---|---|---|
| 1 | 入口与准入 | `ChatWorkbenchController.chat()` | 准入全在建流之前；占线直接拒 |
| 2 | 配置从哪来 | `llm/LlmEndpointService` | 端点库 CRUD、用途绑定、解析、探测 |
| 3 | 配置怎么变模型 | `ChatModelFactory.modelsFor` / `fingerprint` | 指纹缓存 |
| 4 | 叶子怎么建 | `ChatAgentFactory.leavesFor` / `leafKey` / `build` | 模型与语言在建叶子这一刻绑死 |
| 5 | 一轮的骨架 | `ChatTurnStreamer.Turn.run()` | 心跳、三种结局、读数 |
| 6 | 一轮的编排 | `ChatTurnRunner.run()`（先读类 javadoc 的 ASCII 图） | 挂收件箱 → 主 agent 跑 → settle，一条直线 |
| 7 | 子运行与唤醒 | `ChildRunRegistry` / `DeepAnalysisToolkit` / `DelegateToolkit` | 长活派出去跑，报告回灌，欠账唤醒 |
| 8 | HITL | `ApprovalGate.intercept` → `ApprovalRegistry` | 三元组授权 |
| 9 | 重新生成 | `ChatTurnRewinder.rewind` | 上下文回退与它的两个陷阱 |

### 站点 1 · 入口与准入

`chat()` 里的顺序是硬的，不是风格问题：

```text
POST /api/ai/workbench/chat
  ├─ 消息非空 / ≤10000 字
  ├─ leavesFor(userId)         端点一条都没有 → 2201 ／ 建不出模型 → 2202
  ├─ concurrencyGate.acquireOrThrow   该用户已有一轮 → 2203（在生成指令 → 2211）／ 全局 10 满 → 2204 ／ 服务正在更新 → 2212
  │                               （占线直接拒，不排队：前端把消息留在本地队列，这轮结束自动续发）
  ├─ sessionId 绑 "wb-{userId}-" 前缀，防跨用户续聊
  └─ 这之后才 new SseEmitter
```

准入全在 `new SseEmitter` **之前**：一旦返回 SseEmitter，响应就是 `text/event-stream`，再报错只能推 error 事件，前端拿不到结构化错误码、没法自动引导用户去配置。

错误码段位：`2201` 没配置 / `2202` 建不出模型 / `2203` 你已有一轮在跑 / `2204` 全局满了 / `2206` 这条回答重新生成不了 / `2207` 消息超长 / `2208` 会话不欠唤醒 / `2211` 正在生成交易指令 / `2212` 服务正在更新。

> 顺带记一个坑：`ErrorCode` 是 Java 枚举，**不校验 code 重复**。撞号了编译过、测试过，只在运行时错乱。加错误码前先扫一遍已占段位（2200 段是工作台，1600 段是 Crypto）。

三个 SSE 端点（`/chat`、`/wake`、`/regenerate`）做完各自的准入后都汇进 `streamTurn()`。`/wake` 的准入多一条：会话不欠唤醒（`childRuns.state(sessionId).pending()` 为假）就 `2208`——别的标签页先接走了，或后端重启丢了标记。这个方法里看两样：

- **名额泄漏是这套设计里唯一不可恢复的失败模式**——漏满 10 个，服务对所有人永久拒绝。所以 `release` 收在**跑这一轮的虚拟线程的 finally** 里。用户位记在 Redis（部署时新旧两个实例都看得到），全局名额在进程内。
- **名额只管轮，不管子运行**：子运行跑在名额之外（否则一个深研判占着名额几分钟，用户什么都问不了），所以行情配额要另有一道全局闸 `max-concurrent-children`（站点 7）。

### 站点 2~3 · 配置怎么变成模型

`LlmEndpointService` 里有一处值得单看：`create/update` 和 `testConnection` **共用同一份 `toRow` 组装**。不共用就会出现"测通了但存进去的不是它"。同理，连通性探测走的是 `ByokModelBuilder` 的**生产建模路径**，不是另搭一个形似的探针——测什么就得是接下来真跑什么。

顺着 `ByokModelBuilder.build` 往下就是四条协议的分叉（`AiProtocols`）：`openai` 走 Spring AI 的 `OpenAiChatModel`，`responses` / `anthropic` / `gemini` 各是一个自研 `ChatModel`（`llm/` 下三个同名类）。**"能不能服务端搜索"是协议能力与用户勾选的与**——chat-completions 没有标准的服务端搜索，所以 openai 那条永远是 false。这个布尔既进 `ResponsesChatModel` 的构造参数，也决定主 agent 的新闻条款拼哪版，所以它必须进指纹（见站点 4）。

另外**思考档位不设白名单**：`none/low/medium/high` 只是前端的快捷选项，各家还有 `xhigh`/`minimal` 之类，`normalizeEffort` 只抹平大小写空白、只挡列宽（VARCHAR(16)）。认不认只有上游知道。

`ChatModelFactory` 两个点：

- **缓存键是配置指纹，不是 userId**。用户改配置 → 指纹变 → 自然拿到新模型，**不需要任何显式失效逻辑**。但 userId 必须是指纹的第一个分量，理由见站点 4。
- **建模不在锁里做**。写成 `synchronizedMap(...).computeIfAbsent(k, fn)` 的话，mapping 函数整个执行期间持锁，而这条路在准入同步路径（Tomcat 请求线程）上——任何一个用户首次建模期间，其余所有人的 `/chat` 全堵住。所以是 `get` → 锁外建 → `putIfAbsent`。

### 站点 4 · 叶子

`ChatAgentFactory.leavesFor` 的缓存策略与 `ChatModelFactory` 同款（LRU 32、锁外建）。键是 `leafKey` = **配置指纹 + 语言码 + 主模型端点的上下文窗口 + 端点名**（端点名写在展示用的模型标签里）：

- **userId 进指纹不是为了缓存粒度，是数据隔离**：叶子里有按用户烤死的工具（主 agent 的 trader_* 工具读的是"这个人名下的 trader"，子运行按用户计上限），两人共用一份叶子就会看到别人的持仓。隔离要靠键本身，不能指望密文的随机性。
- **语言、上下文窗口只加在叶子这一层，不进模型指纹**：系统提示词与工具描述按语言烤进叶子里，窗口也带在叶子上（`Leaves.contextWindow`，计量条与整理线都按它算），变了叶子必须重建；但模型实例与这两样无关，不该为它们重建 SDK 客户端与连接池。

`build()` 只造一个叶子——主 agent。worker 不缓存，`delegate` 每派一次 `newWorker` 现建一个（账本要独享，循环又是把模型绑死的，只能连循环一起新建）：

| 叶子 | 模型 | 工具 | 特别之处 |
|---|---|---|---|
| `main`（主 agent） | 深 | 25 个（行情 4 + 指标 3 + `derivatives_history` + `news_search` + `econ_calendar` + `whale_positions` + `cross_asset_snapshot` + `fund_flows` + 深研判 + trader 只读 6 + trader 动作 3 + 行为分析 + `delegate`） | `streaming(true)`，带 HITL 闸门、保险丝两样；同批 tool_call 并发；trader 工具与子运行的 userId 建叶子时烤死；不强制 `tool_choice`（Opus 5.5 这类模型不收 any / required），"先取数再答"写在系统提示词里 |
| worker `researcher` | 轻 | `news_search` + 服务端搜索许可（看浅模型那条端点） | 无闸门，任务书是它唯一的用户消息，看不到主对话 |
| worker `analyst` | 轻 | 行情 4 + 指标 3（`klines` / `indicators` / `kline_structure`） | 同上 |

两个 worker 都没有 `delegate`、动作表单与深研判：深度只有一层，派出去的不许再派、不许动手。

叶子还把主 agent 的 `LlmClient` 单独带出来（`Leaves.mainClient`）：两轮之间整理上下文用它发，系统提示词、工具、思考配置与平时一模一样（站点 6）。

**同一个 `runModelCallLimit` 管的是"每个循环各自的上限"而不是"整轮总量"**：主 agent 和每个 worker 各跑各的循环，计数互不相通。一轮对话的模型调用是主 agent 一份加派出去的 worker 各一份，不是 8 次封顶。

### 站点 5 · 一轮的骨架 · `ChatTurnStreamer`

这一层是 2026 年重构出来的，旧指南里的 `ChatWorkbenchController.run()` 已经不存在了。它管的是"一轮在 SSE 通道上的完整过程"：

```text
登记 runRegistry（status 接口 / 拒删会话看它，也是工具推事件的出口；中断信号也登记在这，/cancel 完成它）
  → 开心跳（20s 一帧，nginx 默认 proxy_read_timeout 60s，留 3 倍余量）
  → 落 user 行（重新生成轮与唤醒轮不落）
  → 拼 enriched（时间行 + 提问标记；重新生成靠这两个标记定位本轮提问。唤醒轮换成唤醒指令，答案带【补充回答】标头）
  → turnRunner.run(...)
  → 按结局分流：finishCancelled / finishAnswered，两种 done 都带 pending
```

两个 finish 方法的差别就是这套设计的全部语义，对照着读：

- `finishCancelled`——半截答案照落库（token 已经烧掉了，屏幕上那段也该留得住）。
- `finishAnswered`——落库、（重新生成轮）顶掉旧答案、发 done。**旧答案留到新答案确实落库之后才删**。
- 两种 `done` 都带 `pending`：最后一次模型调用之后又到了子运行报告、这轮没答，前端本地空闲时发 `/wake`（站点 7）。落库必须在 finally 摘运行标记**之前**写完——轮询端不能出现"已结束但查不到答案"的空窗。

还有一个 `turnMeta()`：被中断掐断的在途流 token 未知、账本不可信时**只报耗时不报 token**——宁可不报也不能报错的。meta 里还带这一轮结束时的上下文用量（`context`，底栏计量条用，也随答案行落库），中断的轮不带：工具过程没落库，轮中途测到的偏大。

**断连不中止本轮**：通道关了照样跑完并落历史，只是不再往通道里写帧。前端回来靠 status 接口 + 历史回放补。

### 站点 6 · 编排 · `ChatTurnRunner`

先读类 javadoc 顶上的 ASCII 图，再读 `run()`。一轮是一条直线，没有路由、没有专家派发：

```text
childRuns.attachTurn(sessionId, inbox)   先挂收件箱
  → contextStore.load                   再读历史
  → compactor.shouldCompact ? compact   上一轮用量到窗口 90% 就先整理
  → working = 历史 + 本轮提问 + turnTail
  → streamMain：leaves.main().run(working, sessionId, cancel, listener)
  → childRuns.settle：会话锁里摘收件箱，剩余报告并进终态消息，整体覆盖会话历史
```

五个要点：

- **先挂收件箱再读历史**：挂上之后到的报告进收件箱，`ReactLoop` 下一次调模型前追加到尾部；挂上之前到的已经在库里，随历史读进来。顺序反了就有一个窗口的报告两头都接不到。
- **上下文连同两样东西一起存**（`ChatContextStore.State`）：上一轮结束时的用量读数，和这份历史是在哪套系统提示词与工具、哪条主模型端点下跑出来的（`LlmClient.fingerprint`）。指纹对不上（改了提示词、切了语言、改了联网搜索、换了主模型端点或 key）就把历史里的原始内容（思考块、搜索块）去掉、按文本重建一次——Anthropic 的思考块和这段前缀绑死，Responses 的加密推理和组织绑死，照旧回放会 400。读上下文失败直接报错，不当成空历史跑（跑完会覆盖掉整段上下文）。
- **整理上下文只在两轮之间做**（`ContextCompactor`）：判据是随上下文存的用量读数（中断、出错、回退过的没有，连系统提示词和工具定义一起按字数估），到主模型端点窗口的 90%（`compact-trigger-ratio`）就整理。请求 = 整段历史原样 + 末尾一条整理指令（`CHAT.compactInstruction`），走 `leaves.mainClient()`，请求前缀与上一轮相同、整段命中提示缓存。产物是一条摘要（用户消息）+ 上一问起到末尾的对话：用户消息原样（之后到的子运行报告、唤醒指令都在），回答只留文本，工具过程和原始内容（思考块、搜索密文）丢掉。整理走流式，点停止当场掐断、这次整理作废；整段发出去失败就去掉原始内容、工具回执截到 2000 字再发一次；还不行或模型没给文本就沿用原历史，下一轮再试。工具循环中间不动历史：各家都要求模型输出只往后追加、原样回放。
- **取什么数由主 agent 自己定**：行情、指标、衍生品序列、日历、大户持仓、跨资产、资金流、快讯、trader 只读全是它手里的工具，同一批 tool_call 并发执行（第 3 章）。以前的路由 + 专家那一层没了——路由本身每轮要烧一次浅模型调用，而"要不要查行情"这个判断深模型顺手就做了。
- **`childRuns.settle()` 是每条出路的必经**：正常收尾、用户中断、`streamMain` 抛异常都从它走。剩余报告非空就是这轮没答过的，`TurnResult.pending` 为真，前端空闲时发起唤醒轮。摔了先把 working 落库再抛：用户消息此刻只在内存里，不落库的话下一轮就不知道这句问过。

进模型前垫的最后一条消息（`turnTail`）恒为**用户侧**——整段输入以 assistant 结尾，模型只会补一句"没什么可补充的"。按钮意图（`ChatIntent`）的动作指令也垫在这条里：该做什么已写死，不让模型再猜。这条消息里的**输出语言硬收尾必须排在最后**：用户打的字不翻译，聊天输入随时是另一门语言，而近因权重最高。

`streamMain` 的 `Listener` 做三件事：`chunk` 把 token / 搜索事件 / 收尾帧报的上下文用量交给 SSE 出口，`message` 把模型要调的那批工具推给前端画过程条目，`inbox` 把收件箱里到的报告交给循环。逐帧消费在 `ReactLoop` 里（那边有一条硬规矩：在调用线程上普通迭代消费，不用 `forEachAsync`——后者每个 chunk 叠一层栈帧，长回答会 `StackOverflowError`，真跑实证过）。

### 站点 7 · 子运行与唤醒 · `ChildRunRegistry`（最该细读的一节）

要解决的问题：深研判是三次深模型调用、要跑几分钟；一份调研要读一堆快讯再联网。这些活放在轮里同步等，用户就被名额锁住几分钟什么都问不了；放后台跑，主 agent 先答能答的，报告回来再补。

一套子运行时管两类活（`ChildRun.Kind`），区别只在任务书是谁写的：

- `DEEP_ANALYSIS`：任务书代码写死。`run_deep_analysis` 过了闸门不再同步跑，`spawn` 一个子运行后立刻返回 `{"status":"RUNNING"}`。
- `DELEGATE`：主 agent 现写任务书、选一个 worker 预设（`researcher` / `analyst`），`DelegateToolkit` 建 worker 跑，最后一条有正文的助手消息就是报告。

```text
spawn(spec, body)
  ├─ 用户开关（WorkbenchPrefService，只管 DELEGATE：深研判是用户在确认卡上点过头的）
  ├─ 该用户在跑数 ≥ 上限（默认 3，用户可调到硬上限 5；按用户不按会话，与名额闸同口径）
  ├─ 全局信号量 max-concurrent-children（行情配额按出口 IP 算，子运行在名额之外，得另有一道闸）
  └─ 登记 → 虚拟线程跑 body → orTimeout(child-timeout-seconds) → finish
       拒了：拒因原样回给模型（{"error": ...}），这部分它自己用工具做

finish → 拼报告（用户侧消息 + 【后台任务#id label 状态】标注，正文截 child-report-max-chars）→ deliver
deliver（会话锁内）
  ├─ 会话挂着一轮（attachTurn 过）→ 进收件箱，ReactLoop 下一次调模型前追加到尾部
  └─ 没挂 → load + add + save 直接落进会话上下文，标 pending
pending → done / status 都带着 → 前端本地空闲时 POST /wake → 唤醒轮据报告补充回答
子运行比那轮活得久 → 事件推不出去 → status 报每个子运行的结局与步骤 → 前端空闲时轮询它补过程轨、见 pending 唤醒
```

读的时候盯这几处：

- **为什么要会话锁分两条路**：`ChatContextStore.save` 是整体覆盖。轮进行中直接写库，会被那轮结束时的保存抹掉；所以轮在跑就只能进收件箱，由轮自己落库。轮结束那次保存（`settle`）也在同一把锁里：报告正赶在摘收件箱和落库之间到，锁外就会被这次保存盖掉。
- **报告为什么是用户侧消息**：裸 AssistantMessage 模型会当成"我自己说过的话"，整段输入还以 assistant 结尾，于是倾向于答"没有数据"。标注说明它是谁回来的，唤醒指令（`CHAT.wakeInstruction`）再点一遍"这不是你说过的话"。
- **失败也回灌**：超时、worker 抛异常都拼成一条失败报告（`CHILD_RUN.statusFailed`），主 agent 得知道这件事黄了才能改口；只有**取消**的不回灌。
- **谁取消**：`/cancel`、重新生成、删会话都 `cancelAll` / `purge`。重新生成必须取消：被顶掉那轮派出去的报告回灌到重跑后的上下文里会答非所问。
- **唤醒由前端发起**，后端只标 pending 不偷跑：不欠就 `2208`（别的标签页先接走了，或后端重启丢了标记）。唤醒轮不落 user 行，答案带【补充回答】标头，`ChatRowKind` 把这种行与老的补答行归成一类，不给重新生成。
- **子运行的账单独算**：每个 worker、每次深研判各自现包一个 `UsageTrackingChatModel`，用量只打日志，不进主轮的账本——主轮 done 里报的 token 是主 agent 自己的。子运行跨轮活着，记进主轮那本会串到下一轮（下一轮开头 `leaves.deep().reset()` 换了账本，晚发起的调用就记到新账上）。
- **主体要看取消信号**：`spawn` 的约定。worker 把 `run.cancel()` 交给自己的 `ReactLoop`，在检查点停；深研判在 Bull/Bear 收齐、裁决之前看一眼 `run.cancelled()`，取消了就不烧裁决那次（单次模型调用是阻塞的掐不断，能省的只有这一次）。
- **开关不进叶子缓存键**：每次 `spawn` 现读 `user_workbench_pref`，开关只影响拒不拒，工具表不随它变；关了开关模型照样看得见 `delegate`，调了会收到拒因。
- **行为分析有意不走子运行**：它只有一次模型调用，而且报告卡片事件靠本轮通道推，放后台就没通道可推了。
- 一切都是**进程内存级**：重启丢在跑的子运行与 pending 标记，已落库的报告还在上下文里，重问即可。

### 站点 8 · HITL · `ApprovalGate` / `ApprovalRegistry`

先理解约束：`DeepAnalysisToolkit` 的方法体**从来看不到自己被调用时的 sessionId**——工具方法体拿到的只有 `ToolContext` 里的会话号，没有当次 tool_call 的参数。授权若只绑 sessionId，就会是"卡片上写 BTC、模型改口跑 ETH 照样放行"。

修法不是加校验，是**把判断挪到信息完整的那一层**。`ApprovalGate` 实现 `ReactLoop.ToolGate`，循环执行工具前把会话号和整条 `AssistantMessage`（含每个 tool_call 的名字与参数）交给它，所以授权键能做成 `(sessionId, 工具名, 归一化后的标的)`。

两处当前版本的要点：

- **管辖范围只剩深研判一个工具**（`GUARDED_TOOLS`）。trader 那三个工具只弹表单、真正的执行扳机在用户手指上，再批准一次等于让用户确认两遍。
- **不受管辖的工具原样放行**。工具方法体自己的 sessionId 不经闸门：`ChatTurnRunner` 把它传给 `ReactLoop.run`，循环执行工具时放进 `ToolContext`（`ToolRunContext.SESSION_KEY`）。
- **一批里两个以上贵操作整批不跑**（`HITL.oneAtATime`）。闸门放行是整批放、授权却只对一件事：BTC 已批、模型把 ETH 捎在同一批里，按第一个命中就放行的话 ETH 也跟着烧三次深模型。整批回"一次只能一个"，模型拆开重调，BTC 放行、ETH 弹卡。

再看 `discardApprovals` 那段注释：又要弹卡就说明上一条授权已经用不上了（用户批了 BTC、模型又改口要 ETH），不丢的话它会一直躺到 TTL 结束，之后 10 分钟内模型若又调 BTC 那件事会被它放行，用户以为自己没点过头。

闸门放行之后工具也不同步跑：`runDeepAnalysis` 起一个子运行立刻返回 RUNNING，裁决作为报告回灌、主 agent 被唤醒补答（站点 7）。

### 站点 9 · 重新生成

`ChatTurnRewinder.rewind` 把模型侧上下文回退到"最后一问已在、回答未出"。展示表这里一行不动——旧答案要留到新答案确实落库之后才删。

**它不在 controller 里**：这段跨 `ChatHistoryService` / `ChatContextStore` 的回退逻辑一行 HTTP 都没有，独立成类才立得起来单测。controller 那边只剩一句 `rewinder.rewind(...).orElseThrow(2206)`——回不去的几种原因在 HTTP 上是同一个码，不分型。

两个陷阱都在私有的 `cutAt`：

1. **光靠轮起始标记定位不住**：整理上下文会把上一轮的提问**原样**留在摘要后面，老会话的压缩还把首条用户消息原样放在队首，那几条同样带着标记。所以标记只用来找候选，还要拿它与展示表里那条提问核对。
2. **老会话切在队首且紧跟着摘要（`SystemMessage`）就得拒**：同一句常用问法在一个会话里问两遍就会这样，文本对得上但位置是假的，照切会把整段上下文连摘要清空。新的整理不往历史里写 `SystemMessage`，这条只命中老会话。

两条都交回 `Optional.empty()`，由 controller 一律翻成 `2206` 拒绝，不做半吊子的补偿。另外重新生成前要 `childRuns.cancelAll`：被顶掉那轮派出去的子运行作废，它们的报告回灌到重跑后的上下文里会答非所问。

---

## 第 3 章 · ReactLoop 读法（读完回头看站点 4）

叶子的 ReAct 循环是自己写的，就 `llm/ReactLoop` 一个类：调模型 → 有 tool_call 就执行 → 回执接回历史 → 再调模型，直到模型不再要工具。`run` 那几十行就是全部语义——**先读类头注释（新形态的权威描述在那儿），再对着读 `run`**，比读这一章快。下面四条是容易一眼滑过去、写反了又不报错的地方。

### ① 三条顺序约束是源码顺序

`run` 里那几个 if 的先后不是随手排的：

- **轨迹在保险丝外层**：模型给出 tool_call 就记，被保险丝拦下、根本没执行的那批也记——要看的是"模型想调什么"，trader 的动作轨迹是委托人回看的依据。
- **保险丝在闸门外层**：到上限直接补占位回执收尾，不再问闸门。反过来会出现"逼近上限时闸门先弹了卡，模型已经没配额把这件事告诉用户"。
- **收尾提示贴本轮回执**：倒数第二次调用（最后一次能执行工具）的回执末尾贴一句预算已尽，闸门合成的那条回执同样要贴——下一次模型调用直接收尾，不撞上限硬切。

写反了代码照跑、什么都不报错，只在特定路径上出错。所以顺序钉在 `ReactLoop.run` 的源码里，不是配置项，也没有"注册顺序"这回事。

### ② 可空参数漏传，编译照过

`gate`（HITL 闸门）、`trace`（工具调用轨迹）两个建造参数都可空：忘了传，循环照转，那一样静默哑掉——不弹卡、轨迹空一片。必填的只有 `client` 与 `limiter`，漏了 `build()` 当场抛。

两根钉子守着，都是**建生产叶子真跑**而不是自己搭一个循环自己塞：

- `MainLeafTest.闸门在生产叶子上拦下未授权的深研判`
- `TraderWakeupLoopTest.dataToolCallsTracedIntoActions`

### ③ 中断

`cancel`（一个 `CompletableFuture<Void>`）直接传进 `run`，两头同时管：

- **掐在途流**：`LlmClient.streamingExecute` 用 `takeUntilOther(Mono.fromFuture(cancel, true))` 把整条流水线（含重试）掐断，取消传到 WebClient / SDK 流。`suppressCancel=true` 必须给——缺省会在流正常结束时反向 cancel 这个 future，循环的中断检查点会把一次正常收尾当成用户中断。
- **循环退出**：两个检查点，模型答完之后不再执行工具、工具回执入历史后不再调模型。两处都是正常退出、把已有历史交出去，不抛异常。拉流时每帧还先看一眼 cancel：掐上游那一刻队列里排着的帧也不再上屏。

被掐断那次调用的 token 未知，`markAbandoned` 让本轮的账退化成只报耗时；账本按轮换新（`UsageTrackingChatModel.TokenLedger`），晚到的入账只会落进旧账本。测试：`ChatCancelTest`、`LlmClientTest` 的中断两条。

### ④ 系统提示必填

`LlmClient.builder().systemPrompt()` 空值 `build()` 当场抛，没有"静默换成框架默认提示"的通道。系统提示是每一处模型调用的纪律与格式约定，静默换掉等于整份内容凭空消失，而且不报错。

### ⑤ 同批并发与收件箱

同一条回复里的多个 tool_call 并发执行（虚拟线程），回执仍按 tool_call 顺序配对合成一条——顺序稳定，产出才可复现。批内出现 `serialTools` 里的任一工具（trader 的开平仓那几个），整批退回按原顺序串行，不拆成"并行的先跑、串行的排后面"：账户状态类工具不该和同批任何别的调用交错。每次调模型前从 `Listener.inbox()` 取一次外部到达的消息（子运行报告）追加到尾部，只追加不插入。测试：`ReactLoopTest`。

### ⑥ 分段

`stages`（可空）：模型给出纯文本就是这一段答完，循环问它要下一段，有就把那条 user 消息追加进历史接着调模型，前几段的往返全留在上下文里；没有才结束。只剩最后一次调用、或预算在工具边用尽（占位回执收束）时也问，下一段照样追加、带"已用尽"标记让它只收尾，所以模型调用数最多比上限多出段数减一。叫停了就不进下一段。trader 唤醒用它分"看盘写看法 / 交易决策"两段（第 5 章）。测试：`ReactLoopTest` 的三条分段用例。

### 附：其他值得知道的事实

| 事实 | 为什么要知道 |
|---|---|
| `UsageTrackingChatModel.getOptions` 必须原样透传 | 返回自己造的 options 会让 `LlmClient` 挂出去的工具列表变成空数组 |
| `options` 必须从 `model.getOptions().mutate()` 派生 | Spring AI 2.0 的 `OpenAiChatModel` 把 `prompt.getOptions()` 直接硬转 `OpenAiChatOptions`，塞个泛型 builder 造的进去当场 ClassCastException。真跑实证过：那一次调用当场抛，整轮一个工具都没跑 |

---

## 第 4 章 · i18n：文案写在哪儿、语言从哪儿来（40 分钟）

**文案就是方法。** 喂给模型的东西（系统提示词、开场白、工具回执），以及 AI 产出后落库、跟 trader 委托人语言走的话（决策 error、paused_reason），都写在各包的 `XxxWords` 接口里：一条文案一个方法，中英文挨着写在方法头上，占位符按参数名填。

```java
public interface PresetWords {
    PresetWords PRESET = Texts.of(PresetWords.class);

    @Text(zh = "{{symbol}} {{side}} 止损 {{from}}→{{to}}", en = "{{symbol}} {{side}} stop {{from}}→{{to}}")
    String movedStop(String symbol, String side, String from, String to);
}

PRESET.movedStop("BTCUSDT", "LONG", "97000", "98000")   // 用的地方：静态导入 PRESET，不用传语言
```

**语言在入口定一次。** 出中文还是英文，看这一趟活是替谁干的：入口按用户定好（`userLangResolver.runAs(trader.getUserId(), () -> ...)`），里面不管隔几层，取文案都按它。值放在 `ScopedValue` 里，出了那段代码自动失效；没定就取文案当场抛，不回落中文。**它不会自己跟到新线程**，换线程的地方要带过去：执行器用 `LangScope.THREADS` 建线程（同批工具并发、子运行、深研判两路辩论、行为分析采集、教练），或者把活用 `LangScope.carry` 包一下（`BoundedRuns`）；agy 的请求从 HTTP 线程打进来，由 `AgyRun` 在开轮时记下语言。

| 类 | 管什么 |
|---|---|
| `i18n/LangScope` | 这一趟用哪门语言：`run` / `call` 定，`current` 取，`carry` / `THREADS` 带去别的线程 |
| `i18n/Texts`、`i18n/Text` | 让 `XxxWords` 接口能用：调哪个方法就取它头上那条、按当前语言选、填占位符。占位符和参数名对不上，装配时就抛 |
| `i18n/LocalizedToolCallbacks` | `@Tool(description=...)` 是编译期常量换不掉，所以自己拼 ToolCallback：名字与 inputSchema 照旧由注解推导，只把 description 换成工具方法头上的 `@Text`。它还兼了 `FailureAsResult`：**工具失败包成回执回给模型，不抛出**——`ReactLoop` 执行工具不接异常，抛出去整轮就没了。写工具自己都 catch 了，这层兜的是数据工具（K 线首拉失败会原样抛）和参数解析失败 |
| `i18n/UserLangResolver` | 入口处按用户定语言：查他选的 AI 产出语言（lang 列在 sim 的 user 表，走 internal API），再用 `LangScope` 套上。不加缓存——缓存换来的是"刚切完语言还出旧语言" |

三条规矩，读到别的地方会反复撞上：

1. **给模型看的写在 `XxxWords`，给用户看的走 `MessageCatalog`（`messages/{zh,en}/*.yml`）**。两者语言来源不同：前者跟 trader 委托人 / 叶子的语言，后者跟当次请求的界面语言。
2. **读旧数据认全部语言，校验本轮输出只认当前那门**。这条有两面，别用反：
   - 库里的旧数据是写入时那门语言落的，所以 `ChatRowKind.of`、`ChatTurnStreamer.turnLang`（重新生成定位本轮提问、整理上下文找上一问都用它）、`DecisionText.locateConclusion` 全都逐语言各认一遍。认死一门就会静默失配——补充回答行冒出"重新生成"按钮、整段结论被判成"没写结论块"。
   - 反过来，`ReviewOutputParser.parse` 和 `DecisionText.roundViews` 读的是**模型本轮刚交出来的东西**，只认本轮提示词那一门的标记与固定词：提示词刚让它用英文标记、它交回中文标记，那就是没照格式走，按格式失守降级才对。两门都认会把真失守悄悄放过。
3. **用户自己写的字不翻译**：`customPrompt`、`ownerNote` 原样注入，前面垫一句"这段是委托人亲笔、可能是另一门语言、照意思做但输出语言不变"。

`@ToolParam` 的参数描述**不跟语言走**（嵌在自动推导的 inputSchema 里，换语言要在 schema 层逐字段改写，复杂度不值），全仓统一写英文。

---

## 第 5 章 · trader agent（2.5 小时）

业务最重的一套。循环用法比 chat 简单，就一个 `ReactLoop`；难在一轮里要备多少料、几轮怎么同时动一个账户。先看 [architecture.md](./architecture.md) 的「一轮从头到尾」，再按下面的顺序读。

### 先认几个叫法

| 叫法 | 意思 | 代码里 |
|---|---|---|
| 整盘轮 / 单币轮 | 管全部可交易币的一轮 / 只处理把它叫醒的那个币的一轮 | `WakeScope` |
| 触发 | 不是到点醒、而是被一件事叫醒的那件事：波动警报、持仓事件、盯盘命中、权益回落 | `WakeTrigger` 的四个实现 |
| 插话 | 一轮进行中又来了事，作为新消息接进它的对话 | `WakeRound` 收着，`TraderWakeupRunner.interject` 成文 |
| 预案 | 带动作的盯盘条件，命中时代码直接做掉（移止损、平仓、撤单） | `PresetExecutor` |
| 影子单 | 它想过但没真做的单子，在模拟盘里跑出结果 | 工具是 `ShadowTool`，存取是 `TraderShadowStore` |
| 各币记录 | 开场白里账户下面那一大块，一个币一段：现在拿着什么、自己的开平仓和变动、上一轮结论、承诺 | `WakeObservation.assemble` |
| 承诺 | 它自己留下、还算数的事：持仓和挂单的失效条件、在盯的条件 | `WakeObservation.commitments` |
| 破例 | 这笔和它自己先前写的哪里对不上、为什么还做；开仓、加仓、反手必填，都对得上写「无」 | 工具参数 `offPlan`，存在 `PlanEntry` 上 |
| 局 | 重置一次开新的一局，换一个模拟盘子账户 | `round_no` |

### 5.1 谁来敲门 · `TraderScheduler`

5m K 线收盘是唯一的时钟，对齐到各 trader 的心跳档位（1h / 4h）发例行轮。从 `onKlineClosed` 读起：

| 入口 | 方法 | 要点 |
|---|---|---|
| 例行 | `onKlineClosed` → `fireInterval` → `fireRoutine` | 唤醒时段外静默跳过；几个币同一刻收盘只发一次；有整盘轮在跑就插进它 |
| 四种触发 | `onTrigger` → `dispatch` | 重新查库看还在不在运行，再按币交给在跑的轮，没有就起一轮 |
| 手动 | `tryManualWake` | 面板显示的拒因就是真点下去会拿到的那句 |
| 重置 / 删除 | `tryOccupy` / `release` | 有任何一轮在跑就占不上；占着的时候来的触发先放着 |

「有没有轮在跑、这件事交给谁」全在 `Desks` 里判：一个 trader 一份现场，读写都锁它。`Desks` 后半段和调度器里带 `Old`、`held`、`peer` 的方法是部署时新旧实例交接用的，第一遍跳过。

触发从哪来，各看一个类的类注释就够：`VolatilitySentinel`（波动警报）、`WatchSentinel`（盯盘命中）、`TradeEventListener`（止损、强平、限价成交）、`EquityDropSentinel`（权益回落）。

**不做兜底补漏**：断流丢的 K 线就丢了，陈旧信号唤醒没有意义。

### 5.2 一轮的骨架 · `TraderWakeupRunner.doWake`

一轮拆成四个类，各管一段：

```text
TraderWakeupRunner   生命周期：算预算、判出局、落决策行、记成败
  ├─ WakeBriefing    备料：reconcile 取账户并对计划，prepare 取事件、它说过的看法和结论、盯盘条件、行情
  │    ├─ ChangeLog         各币自己的开平仓和变动，带它写过的原因和破例
  │    └─ WakeObservation   开场白里的各个事实块：取数和成文
  ├─ WakeFlows       这一轮分几段、每段说什么、现在能不能开仓（Flow）
  │    └─ BeforeActing      交易决策段的【动手前对照】
  └─ WakeSession     挂工具、跑循环，过程推给现场
```

开场白里的【各币记录】在 `WakeObservation.assemble` 里拼，那个按币的循环就是一段的样子：段头写现在拿着什么 → `ChangeLog.recent` 给的变动行 → 上一轮结论和看法对账 → 承诺。变动行每次都从 sim 的订单、计划的修订史和看法表整段重拼，不记「上次读到哪」，晚到的记录下一轮自己就补上了。

读 `doWake` 时留意四处：

- **先对账再判出局**：出局之后没有下一轮来归档计划了。
- **决策行已经落库就直接 return**：异常出在收尾，改写成 ERROR 是错的，再插一行还会撞主键。
- **成功了才算告诉过它**：盯盘命中和事件行，这一轮成功才标记成「说过了」，失败的下一轮照样报。
- **看法不等成功**：写完看法才断的轮，看法照样存（`recordViews`），它可能已经按这些看法下过单了。

外部停止条件是顶部那几个常量，值和含义见 architecture.md 的「什么时候停」。它们写在代码里不写在提示词里：提示词里的约束模型可以无视，代码里的不行。

### 5.3 分段 · `WakeFlows.Flow`

最该细读的一个类。它是一个小状态机，段只有四种：`VIEWS`（看盘写看法）→ `SEARCH`（只有开了联网的整盘轮）→ `DECISION`（交易决策）→ `FINISH`（次数用完，只许收尾）。

| 方法 | 谁来问 | 什么时候 |
|---|---|---|
| `opening()` | `WakeSession` | 开跑前，拿第一段的开场白 |
| `next()` | `ReactLoop` | 模型纯文本答完一段，或者次数在要工具时用完 |
| `replied()` | `WakeSession` 的监听器 | 每收到一条回复；第一段写的字攒着，看法从里面读 |
| `openingAllowed()` | `TradeTools` | 开仓、反手之前 |
| `dir4h()` | `PositionOpener` | 逐档下单时，把看法块里写的 4h 方向记在单子上 |

第二段的开场白在 `decision()` 里现拼：重取的账户和行情，加 `experience()`，再加【动手前对照】。它先用 `DecisionText.roundViews` 读出每个币的看法（方向、行情类型、写震荡时带的区间、下面那行原因），连同这一刻和标记价记下来，看法落库时用（变动记录按这一刻排先后，原因存进 `ai_trader_view.reason`）；`experience()` 拿这份看法对应成下跌、上涨、震荡，再向 `TraderReminders.forWake` 要那种行情的经验。没读到看法的币会点名说一句，不给它经验。

【动手前对照】单独一个类 `BeforeActing`，把它先前写的、这一轮写的和现在的账户摆在一起，只列事实、不判对错：上次写的等待；写了震荡的，现价在它写的区间里什么位置；还拿着的仓位，下单时、最近一次加仓时写的和这一轮写的，每一档止盈在区间里面还是外面；还挂着的入场单，下单时写的和这一轮写的；近 8 小时 4h 看法怎么改过来的。下单时写的都记在单子上（`PlanEntry`），直接读，不从看法表倒推。没得对照的不列，一样都没有就整块不出，后面跟着的那句问题（`FLOW.contrastQuestion`）也不问。

`bookOpening` 和 `singleOpening` 对着两种轮的第一段。每一块的文字在 `WakeFlowWords`、`WakeWords`、`ChangeLogWords`、`BeforeActingWords`、`TriggerWords` 里，代码只管拼，读到 `FLOW.xxx()` 这种就 Ctrl+左键点进去看原文。

### 5.4 系统提示词 · `TraderPromptAssembler`

所有轮共用一份：平台模板 → 委托人的交易指令 → 固定收尾格式 → 输出语言。类注释里那几条分层是设计文档，对着代码读。两处容易看漏：

- **委托人留言不进系统提示词，进第一段末尾**，而且「注入即消费」：`ownerNoteBlock` 和 `consumeOwnerNote` 写在一起，拆开迟早会变成留言每轮重念，或者减了次数却没念。
- **固定收尾格式是系统强制的**：之后的回注、剔除「不算数」的单子，全靠结论块里 `[BTCUSDT]` 这样的段头来切（`DecisionText.splitSegments`），格式丢了下游都退化。段里的等待行往上、往下两边都要写，【动手前对照】按「等待：」这个标记把它取出来（`WakeObservation.waiting`）。

### 5.5 动手 · `TradeTools`

9 个动账户的工具在这里，记影子单的单独在 `ShadowTool`（不动账户，不用排队）。不用逐个读，挑 `closePosition` 和 `openPosition` 看形状就够。写动作的骨架：

```text
acting：进账户闸排队
  → 本轮超时了没有 → 找到仓位 / 查白名单 → 这个币归不归这一轮管 → 现在能不能开仓
  → 上次看到之后变了没有（changedSince）→ 调模拟盘 → 计划里记一条修订 → 回执
```

- 平仓、反手、移止损、移止盈前面这几步完全一样，收在 `onPosition` 一处，读懂它，这四个工具只剩各自动手的那段。
- 每一步被拦都是把原因回给模型，不抛异常；所有调用（含被拒的）都进动作轨迹 `ActionTrail`，回给模型的话也从它出。
- **结果未知和失败是两回事**：下单重试后还是没问到结果，单子可能已经成交。当失败回，模型会再下一单，那就是双仓。
- 开仓的细活在 `PositionOpener`：护栏、逐档下单、立计划。护栏本身是 `TradeGuard`，全是纯函数。破例（`offPlan`）也在 `validateOpen` 里查，只查写没写；是不是写了「无」由 `PlanEntry.departure` 认，写了「无」的，变动记录那一行就不带破例。
- 动作记录的状态词和读法在 `TradeActions`，读历史决策的几处都从它取。

计划怎么和仓位对上，看 `TraderPlanStore.reconcile` 的方法注释：每轮开头拿持仓和挂单对一遍，了结的归档报结局，限价成交的绑上仓位。

### 5.6 现场与轨迹

| 文件 | 管什么 |
|---|---|
| `trader/wakeup/WakeTrace` | 一轮的过程状态，纯数据。每个变更方法返回要外发的帧，`replay` 合成回放帧，`toJson` 是落库形状 |
| `trader/wakeup/TraderLiveHub` | 订阅、推送、心跳。一轮一个 `Run`，runner 只碰它 |
| `controller/TraderController` | 谁能连 |

- 工具回执只存前 2000 字（`WakeTrace.PREVIEW_CHARS`），联网搜索的留全文。
- 两个接口对非委托人的拒法故意不一样：现场流直接抛；轨迹回 `null`，和「这条没有轨迹」同一个样子，报错反倒把「有这东西」讲了出去。
- 前端的门控必须在父层：`LiveRunCard` 一挂载就建流，卡片内部 `return null` 拦不住。

### 5.7 对外

`TraderActionService` 是三个动作（留言、手动唤醒、立即整理记忆）的唯一实现，入口只有动作面板。`TraderChatService` 是对话读 trader 的唯一入口，只查不写。

---

## 第 6 章 · 整理记忆（45 分钟）

`learning/` 包。它只做一件事：每天看一遍这一批做完的单子和影子单，维护 `ai_trader_reminder` 里的经验提醒。

| 顺序 | 看哪 | 看什么 |
|---|---|---|
| 1 | `ReviewScheduler` | 什么时候跑、占着位子的时候怎么办。带 `Old`、`held` 的方法是部署交接用的，跳过 |
| 2 | `ReviewRunner.review` | 主流程，从头到尾一个方法。落行、落改动、盖编号、写全文在一个事务里：中途出错整篇回滚，这一批第二天还在 |
| 3 | `ReviewMaterialAssembler.assemble` | 六块素材怎么来的。收单子的口径在 `unreviewed` 和 `closedBy` |
| 4 | `CaseFileBuilder` / `CaseFileRenderer` | 一笔单子的事实表：前者用本地 5m K 线算数（在 `trader/trade/`，开场白、战绩、竞技场也用它），后者写成文字 |
| 5 | `ReviewOutputParser` | 逐行认【记忆更新】。认不出的行丢掉；一行都认不出、也没写「本期无更新」，整篇记失败、记忆不动 |
| 6 | `TraderReminders` | `apply` 落改动，`mark` 记毛病的日期段，`forWake` 是 trader 那头来取经验的入口 |

三个为什么：

- **为什么毛病的日期由代码记**：模型每天只判「还有 / 没有 / 没碰到」，代码把它延成「12-01 到 12-10 出现；12-11 到 12-18 正常」。只写一句「止损太窄」，它会天天看到、天天放大止损。
- **为什么等 24 小时**：要看出场之后价格是走回来了，还是接着朝不利方向走。这两种要分开记。
- **为什么失败不计连败**：没有资金风险，不值得把 trader 停掉。

### 顺带：两个共用件

- `TradePairing`：已平仓位和计划怎么配对。整理记忆、竞技场、统计三处用同一套，各配一套会自相矛盾。
- `DecisionText`：决策正文怎么读——结论块定位、按币分段、看法行和下面那行原因、委托人标了「不算数」的段怎么剔。

---

## 第 7 章 · 三处一次性调用（1 小时）

这三处的共同点：没有工具、没有循环，一次调用进去出来。**理由都是"模型在查什么上没有决策自由度"**，套 ReAct 循环只是让它来回跑腿——多花钱、多花时间、多一堆失败模式，换不来任何决策质量。

| 装置 | 入口 | 要点 |
|---|---|---|
| **behavior** | `chat/tools/BehaviorToolkit` → `BehaviorAnalysisService` → `BehaviorAnalysisWorkflow` | 并发拉 sim 的 7 个 internal 端点 → 拼一个 prompt → 调**一次** LLM。**准入层必须经过**（缓存 30min / 失败负缓存 / 并发闸门）——模型一轮里连点三次就是连烧三次。模型由调用方传进来，用的是用户 BYOK 的深模型：平台 behavior 功能位已退休 |
| **replay coach** | `replay/ReplayCoachService` + `replay/ReplayCoachPrompts` | 一次 BYOK 流式调用，SSE 协议与工作台同款。**不进会话历史、不记忆、不排队**，只挡"上一次还没跑完又点"；断连即停（没有落库诉求，用户切走了就别再烧他的 token）。两个硬约束在 `ReplayCoachPrompts`：只依据给定数据（盲测局禁止猜日期）、中性不下单 |
| **deep analysis** | `chat/tools/DeepAnalysisToolkit` → `analysis/DeepAnalysisService` | 严格说是**固定编排**不是单次调用：Bull∥Bear 虚拟线程并行 + Judge 裁决 = 3 次深模型调用，所以它是唯一挂 HITL 闸门的工具。产物落库后由 `analysis/NarrativeVerificationService` 到期（H12）拿真实走势对账——叙事轨也要有战绩 |

behavior、replay coach 和指令生成器的写稿人直接建 `LlmClient` 用（不进 `ReactLoop`），系统提示同样是 builder 必填项，漏了 `build()` 当场抛。

---

## 第 8 章 · 前端（1.5 小时）

对话模块约 3900 行，比后端好读得多，但比旧版复杂——排队/唤醒补答/后台子运行轨/中断/重新生成五件事都要在这里落地。

> 行数会漂，下表只给量级，用来排读的先后。

| 顺序 | 文件 | 行数 | 看什么 |
|---|---|---|---|
| 1 | `components/workbench/chatStore.ts` | 1112 | **手写的外部 store，不是 zustand**（`subscribe`/`getSnapshot` + `useSyncExternalStore`）。状态与 SSE 消费脱离组件生命周期：切页只是面板卸载，流在这里继续收。`handleEvent` 是全部事件的唯一落点：`tool_calls`（主 agent 每批工具调用）落成过程条目，带 runId 的挂进对应子运行的内部；`child_start / child_progress / child_done` 落成子运行条目 |
| 2 | 同上，`settle()` / `runWake()` / `watchChildren()` | — | **唤醒由前端发起**，后端只标 pending 不偷跑。时机只有一条规则：本地没有轮在跑、排队消息也发完了。`wakePending` 只转抄后端 done / status 里的 pending，不自己推断。不欠但还有子运行亮着就轮询 status 盯着它们（那轮结束后它们的事件推不出来），见 pending 再走唤醒 |
| 3 | 同上，`sendQueue` / `queuedId` | — | 后端占线（2203）时消息先上屏排队，本轮结束自动真发。`queuedId` 是气泡与队列条目共用的身份——靠下标对应的话，流式插条目/回放重建/重生成砍尾任一处都会错位 |
| 4 | `components/workbench/chatView.ts` | 40 | 过程条目（进度/工具调用/搜索/后台子运行）归并成"工作过程"块，折叠状态用 `rid` 当键而不是下标（同上，下标会错位）；派发类工具的条目本身不画（屏上另有子运行条目/确认卡/表单卡） |
| 5 | `components/workbench/ChatPanel.tsx` | 423 | 渲染主体：消息流、历史栏、全屏；哪条过程块算"正在跑"（`liveRailKey`）、什么时候出"分析问题中"那行都在这儿定 |
| 6 | `ChatMessages.tsx` / `ChatComposer.tsx` | 395 / 275 | 过程块（工具行、搜索行、可展开的子运行块）、气泡与输入区（排队态、中断按钮、重新生成入口都在这儿） |
| 7 | `ChatDock.tsx` | 593 | 浮球 + 可拖拽面板。`DRAG_THRESHOLD` / `CLICK_SWALLOW_MS` 两个常量的注释解释了"点了没反应"是怎么来的 |
| 8 | `TraderFormCards.tsx` | 320 | 三张表单卡——模型只弹卡，按下按钮打 REST 的是用户 |
| 9 | `BehaviorReportCard.tsx` | 139 | `analyze_my_behavior` 的渲染出口——行为画像报告在对话里长什么样 |
| 10 | `SessionHistory.tsx` | 101 | 会话列表与切换 |
| 11 | `LlmEndpointForm.tsx` / `LlmEndpointSelect.tsx` | — | trader / 对话 / 复盘教练**共用**的端点表单 |

### 一条值得专门跟一遍的链

```text
后端返 2201/2202
  → api/index.ts 抛带 code 的 ApiError
  → chatStore 的 catch 置 needsConfig
  → ChatDock 的 effect 把配置引导顶出来，并立刻清标记
```

**断任何一环，"没配 key 自动跳配置"就退化成一行红字。** 清标记那步不能省：不清的话用户关掉弹窗会被反复顶开。

trader 那条链的前端另在两处：

- `pages/MyTrader.tsx`：一个 trader 一页（`/my-trader/:id`，新建是 `/my-trader/new`），页顶切换条在名下几个之间切；trader 配置 + 动作面板 + 提示词预览。预览用的就是后端那份 `closingFormat`，看到的与真喂的一致；`MAX_SYMBOLS` 与后端 `TraderService.MAX_SYMBOLS` 是同一个 3，`MAX_TRADERS` 与 `TraderService.MAX_PER_USER` 也是同一个 3。
- `pages/ArenaDetail.tsx` + `components/arena/`：记分头 → 六格 `.strip` → 左主栏（净值曲线 / 现场 / 决策时间线）‖ 右侧栏（持仓 / 计划 / 经验提醒）。**现场只给委托人的门控在这一层**（见 5.6），`LiveRunCard.tsx` + `WakeTraceView.tsx` + `hooks/useTraderLive.ts` 是 5.6 那条链的前端一侧。

---

## 第 9 章 · 拿测试当说明书

这个仓库的测试有不少是**建真叶子跑**的，比读代码快。

| 测试 | 它替你回答什么 |
|---|---|
| `ChatTurnRunnerTest` | 一轮编排的分支：历史进得来落得回去、按钮意图垫指令、输出语言硬收尾、作答失败仍落库、主 agent 直接调 trader 只读与 news 工具 |
| `ChatWorkbenchAdmissionTest` | 每道准入被拒时给哪个错误码，以及一轮跑完把名额还回去 |
| `ChatWakeTest` / `ChatCancelTest` / `ChatRegenerateTest` | 唤醒补答（轮内排入 / 轮末 pending / 没轮直接落库）/ 中断 / 重新生成三条链路 |
| `ChildRunRegistryTest` / `DelegateToolkitTest` / `WorkbenchPrefServiceTest` | 子运行的三道派发检查、回灌两条路、取消不回灌、失败回灌、报告截断；delegate 参数错不派、报告是 worker 产出；用户偏好默认值与钳位 |
| `MainLeafTest` / `ChatWorkbenchHitlTest` | 闸门、保险丝在真叶子上真的传上了；后者跑 HITL 端到端 |
| `ContextCompactorTest` | 整理线（读数优先、没有就连系统提示词按字数估）、请求与产物的形状（整段历史 + 指令；摘要 + 上一问起的对话文本）、整段失败精简重发、只回工具调用与中途停止不重发 |
| `ChatAgentFactoryTest` | 主 agent 工具表齐全、两个 worker 预设的工具表与搜索许可（直接调 `newWorker` 真跑，验的才是生产建叶子时挂没挂）、缓存键、提示词随端点能力 |
| `ReactLoopTest` | 同批工具并发且回执保序、串行工具整批串行、收件箱排在下一次调模型前、拼错工具名回错不抛 |
| `AnthropicChatModelTest` / `GeminiChatModelTest` / `ResponsesChatModelTest` | 三条自研协议各自的请求体、流式解析、工具声明（不传 tool_choice） |
| `LlmClientTest` | 韧性分层、options 契约、中断掐流与不反向取消信号（用 mock 模型跑，真到 WebClient 那一段只能真跑验，见附录 B） |
| `TraderLiveHubTest` / `WakeTraceTest` | 现场扇出与轨迹帧、落库形状（见 5.6） |
| `TraderPlanStoreTest` | 计划对账 `reconcile` 的三条规则（了结报结局并归档/续立、限价成交绑仓、无仓无挂单归档）与 `open`/`cover` 写路径 |
| `ReviewMaterialAssemblerTest` / `CaseFileBuilderTest` | 六块素材的数字与成文、收哪些单子；一笔单子的路径和出场之后怎么算 |
| `TraderRemindersTest` | 毛病的日期段怎么延、7 天过期与再犯、按行情挑经验 |
| `ReviewRunnerTest` / `ReviewLoopTest` / `ReviewOutputParserTest` | 整理记忆回路的成败与事务、真素材 + 真记忆 + mock 模型贯通一遍、输出格式认哪些不认哪些 |
| `ReviewSchedulerTest` / `DebriefToolkitTest` | 整理记忆的位子抢不到时怎么办；`round_detail` 和 `trade_history` 的越权拒绝与回执截断 |
| `WakeFlowsTest` | 只有交易决策段能开仓、经验跟在看法后面给、次数用完只给收尾段 |
| `TraderWakeupLoopTest` | mock 模型跑通真 ReactLoop 唤醒回路 |
| `TraderSchedulerTest` | 例行不被跳过、触发交给谁的几种情况、插话没被读到另起一轮、整盘轮不重复、权益回落警报撞上别的轮、占位与手动 |
| `EquityDropSentinelTest` | 参照点怎么记、回落到比例叫一次、叫过之后从当时的权益重新记、休眠时段不报也不重新记 |
| `TradeToolsTest` | 开仓硬校验之外，还有并行那几条：单币轮对别的币被拒、同一个币先动的生效后动的收到提示、重新提交后成交、动作排队 |
| `TraderPromptAssemblerTest` / `WakeInstructionI18nTest` | 注入面成文、收尾标记两处同源 |
| `WordsTest` / `PromptI18nTest` | 全部文案过一遍：占位符对得上参数、每只工具都有说明、英文里没有中文；拼成整段的提示词同样没有中文，中文侧的关键约束一条不丢 |
| `AgentMessageParityTest` | 界面文案两门语言的 key 对齐与占位符校验 |

### 判断一条测试值不值得信

这个仓库反复栽在"测试全绿但功能是坏的"上，几种典型形态：

- **恒真断言**：断 `.contains("模型")`，而兜底文案本身就含"模型"——删掉整条分支照样绿
- **断言点打错层**：在测试里自己 new 一个对象、自己加密、再验尾号——把生产代码改成明文落库照样绿
- **`any()` 吃掉一切**：`when(factory.leavesFor(any()))` 之后，"传给它的是不是本人那份配置"就没人守了
- **mock 遮蔽真跑**：直接调 `intercept` 的用例，对"闸门根本没传给 ReactLoop"完全无感

**看到一条测试，先问：把它守的那段生产代码删掉，它会红吗？**

---

## 附录 A · 常用命令

```bash
# 后端全模块（-am 不能省，根 pom 有 skipTests=true）
mvn -o test -pl wiib-agent -am -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false

# 单个/多个测试类（逗号分隔，不是 +）
mvn -o test -pl wiib-agent -am -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=MainLeafTest,ChatTurnRunnerTest

# 前端
cd wiib-web && npx tsc -b && npm run build
```

**几个会骗你的坑**：

- `-Dtest=A+B+C` 用 `+` 分隔是错的（surefire 认逗号），配上 `failIfNoSpecifiedTests=false` 就是**静默跑 0 个测试报 BUILD SUCCESS**
- 管道到 `grep`/`head` 会因 SIGPIPE 把失败的构建显示成 BUILD SUCCESS，用 `tail` 或不管道；`-q` 会吞掉汇总行
- `target/surefire-reports` 里有已删探针类的残留报告，手工统计 XML 会多算，**以 maven 汇总行为准**
- 本机跑 Binance 请求会返 **451 地域封锁**，行情工具全程 `available=false`——**本地真跑验不了行情链路**，要上服务器

## 附录 B · 真跑才能验的东西

单测覆盖不到的，需要 `WIIB_REAL_RUN=1` + 真实上游。现有七条真跑测试：`ChatWorkbenchRealRunTest`、`ContextCompactorRealRunTest`、`WorkbenchChatContextMapperRealRunTest`、`TraderConclusionFormatRealRunTest`、`PromptGenRealRunTest`、`ReviewContractRealRunTest`、`AgyRunnerRealRunTest`。

它们各自守的、以及仍需手工验的：

- 闸门 / 保险丝在生产叶子上真的传给了 ReactLoop（可空参数漏传不报错，mock 单测已能抓一部分，真跑再兜一层）
- 整理上下文在生产装配下真的通电：整理请求带着工具与思考配置，模型交回的是摘要文本而不是去调工具；整理后的历史落库再读出来上游照收、追问接得上（`ContextCompactorRealRunTest`）
- 点停止后上游是否真的断了（openai 协议靠 Spring AI 2.0.1 的 `sink.onDispose(response::close)`，单测里只能验到 Flux 被取消）
- 批准"深研判 BTCUSDT"后诱导模型去查 ETH，应该**重新弹卡**（验残留授权被丢弃）
- 子运行的真实时序：批准深研判后主 agent 当轮结束，几分钟后前端自动唤醒、补充回答带【补充回答】标头，期间发新消息能正常对话；"开两个子 agent 分别查 X 和 Y"看到两条 child 轨并行、报告各自回灌；关掉开关后模型收到拒因并自己作答
- trader 唤醒里同批数据工具是否真的并发（看工具日志的时间戳）
- 收尾格式的 `[SYMBOL]` 分段模型到底填不填得对（`TraderConclusionFormatRealRunTest` 就是为它建的）
- 整理记忆的输出契约（`ReviewContractRealRunTest`：手造素材，看模型写的【记忆更新】能不能被解析器认出、还在提醒的毛病有没有判一次；两门语言各跑一次）
- 整理上下文后重新生成会不会踩到"原样留下的上一问"那个陷阱
- 思考档位传给不支持的模型会怎样——**模型支不支持这个参数查不到**（OpenAI 标准 `/v1/models` 只回 id/object/created/owned_by），只能真跑
- 两个用户各用各的 key，互相看不到对方会话
