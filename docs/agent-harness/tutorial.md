# Agent Harness 阅读指南

`wiib-agent` 有四万多行 Java。这份指南只回答一件事：**按什么顺序读，每一站读它是为了看懂什么。**

这套东西是什么、为什么这么搭，在 [architecture.md](./architecture.md)，先花十分钟看完它。

文里只写类名和方法名，不写行号，要找就搜名字。代码费解的地方，先看它头上的注释，多半写了为什么。

## 阅读顺序

```mermaid
flowchart LR
    A["1 热身"] --> B["2 一次对话"]
    B --> C["3 ReactLoop"]
    C --> D["4 中英文文案"]
    D --> E["5 trader"]
    E --> F["6 整理记忆"]
    F --> G["7 其余三处"]
    G --> H["8 前端"]
    H --> I["9 测试"]
```

每一站读什么：

| 站 | 读什么 |
|---|---|
| 1 热身 | 两个几十行的小文件，熟悉代码风格 |
| 2 一次对话 | 一条消息从发送到出字经过哪些类 |
| 3 ReactLoop | 所有 agent 共用的循环 |
| 4 中英文文案 | 提示词和文案如何区分中英文 |
| 5 trader | 自主下单的 agent |
| 6 整理记忆 | 每天为 trader 总结经验的 agent |
| 7 其余三处 | 行为分析、复盘教练、指令生成器 |
| 8 前端 | 对话界面的状态管理 |
| 9 测试 | 各机制对应哪些测试 |

**为什么先读对话，后读 trader**：trader 的业务最重，对话把循环用得最全。先看懂循环，再看业务，省力。

**只想看懂 trader**：architecture.md 的「trader agent」一节 → 第 3 章 → 第 5 章。

每处装置的代码在哪：

| 装置 | 目录 |
|---|---|
| chat agent | `chat/`，后台子运行在 `chat/run/` |
| trader agent | `trader/` |
| 整理记忆 | `learning/` |
| 指令生成器 | `promptgen/` |
| 行为分析 | `behavior/` |
| 复盘教练 | `replay/` |
| 循环、模型协议、端点库（大家共用） | `llm/` |
| 只读数据工具（大家共用） | `toolkit/` |

## 第 1 章 热身（20 分钟）

先挑两个几十行的小文件，熟悉一下代码风格。

- `AccountGate`：看几轮怎么在同一个账户上排队。第 5 章要用。
- `ToolRunContext`：看工具怎么知道自己在哪个会话里跑。第 2 章要用。

## 第 2 章 一次对话，从点击到出字（3～4 小时）

这是主线。先看清一句话经过哪些类（SSE 是后端往前端逐字推送的那条连接）：

```mermaid
flowchart TB
    A["ChatWorkbenchController<br/>准入"] --> B["ChatAgentFactory<br/>取主 agent"]
    B --> C["ChatTurnStreamer<br/>管 SSE 通道和落库"]
    C --> D["ChatTurnRunner<br/>管这一轮怎么跑"]
    D --> E["ReactLoop<br/>模型和工具来回"]
    E -->|"执行工具前先问"| F["ApprovalGate<br/>要不要弹确认卡"]
    E -->|"派慢活"| G["ChildRunRegistry<br/>后台子运行"]
    G -.->|"报告插回来"| D
```

图上每一格是什么：

| 图上写的 | 是什么 |
|---|---|
| ChatWorkbenchController | 请求入口。先做准入检查：消息是否合规、用户是否配了模型、是否已有一轮在跑 |
| ChatAgentFactory | 按用户的模型配置取得主 agent，全部对话工具挂在它上面 |
| ChatTurnStreamer | 管理向浏览器逐字推送的连接，负责收尾和落库 |
| ChatTurnRunner | 一轮的主流程：读历史、主 agent 作答、保存 |
| ReactLoop | 模型请求工具就执行并交回结果，直到它不再请求 |
| ApprovalGate | 工具执行前的闸门。深研判这类高成本操作先弹确认卡，用户同意后才执行 |
| ChildRunRegistry | 管理后台子运行：派发耗时任务，报告返回后插回对话 |

照这个顺序读，每一站带着问题去看：

| 站 | 从哪读起 | 看懂什么 |
|---|---|---|
| 1 准入 | `ChatWorkbenchController.chat` | 为什么所有检查都要在开流之前做完 |
| 2 配置变模型 | `LlmEndpointService`、`ByokModelBuilder` | 用户填的一条端点，怎么变成四种协议里的一种 |
| 3 取主 agent | `ChatAgentFactory.leavesFor` | 缓存键里为什么必须有用户 id |
| 4 通道 | `ChatTurnStreamer.run` | 停止、断线、正常答完，各自怎么收尾 |
| 5 编排 | `ChatTurnRunner.run` | 一轮就是一条直线：读历史 → 跑 → 存回去 |
| 6 子运行 | `ChildRunRegistry` | 报告回来时，有轮在跑和没轮在跑，各走哪条路 |
| 7 确认卡 | `ApprovalGate.intercept` | 授权为什么要认到具体的币 |
| 8 重新生成 | `ChatTurnRewinder.rewind` | 上下文怎么退回到上一问，什么情况下退不了 |

有三件事，先知道了再读会快很多：

- **准入在开流之前**：流一旦打开，前端就拿不到错误码了，没法把用户引到配置页。
- **用户 id 进缓存键**：主 agent 身上挂着「查我的 trader」这类绑了人的工具。两个人共用一份，就会看到别人的持仓。
- **配置改了不用清缓存**：键是按配置算的，配置一变键就变，自然拿到新的。

**第 6 站最该细读。** 难点只有一个：保存会话是整份覆盖，报告要是自己写库，会被正在跑的那轮结束时盖掉。所以有轮在跑，报告就交给那一轮；没轮在跑，才自己存，并记下「还欠一次回答」，等前端来叫。两条路都在同一把会话锁里。

## 第 3 章 ReactLoop（1 小时）

所有循环共用这一个类。先看类头注释，再对着图读 `run`，它就是全部语义。

```mermaid
flowchart TB
    A["收外面来的消息<br/>子运行报告、插话"] --> B["调模型"]
    B --> C{"要工具吗"}
    C -->|"要"| D{"次数到上限了"}
    D -->|"没到"| E["过闸门，执行工具"]
    E --> A
    D -->|"到了"| S{"还有下一段吗"}
    C -->|"不要"| S
    S -->|"有"| A
    S -->|"没有"| Z(("结束"))
```

图上每一格是什么：

| 图上写的 | 是什么 |
|---|---|
| 收外面来的消息 | 循环运行期间从外部送入的内容：后台子运行的报告、trader 运行中途的新事件。每次调模型前收取一次 |
| 调模型 | 把当前对话发给大模型，等待回复 |
| 要工具吗 | 模型的回复要么是最终回答，要么是工具调用请求 |
| 次数到上限了 | 每轮调用模型的次数有上限，防止无休止地查询 |
| 过闸门，执行工具 | 闸门决定放行、拦截，还是先征求用户同意；放行后才执行 |
| 还有下一段吗 | 部分循环分段运行，一段结束后进入下一段 |

四个地方容易一眼滑过去：

- **先后不能换。** 先记下模型想调什么，再看次数，最后才问闸门。反过来就可能弹了确认卡，模型却已经没次数告诉用户了。
- **同一批工具并发跑，结果按原顺序交回。** 批里有一个动账户的，整批改成一个一个来。
- **「分段」是给 trader 用的。** 模型答完一段，循环会问还有没有下一段，前面说过的都留在对话里。先看盘、后决策就是这么拆的。
- **点停止不是抛异常。** 正在出的字立刻掐断，循环在下一个检查点正常退出，已经说的都留着。

循环每次调模型都经过 `LlmClient`，系统提示词、工具、重试都在那里。

## 第 4 章 中英文文案（20 分钟）

**重点一句话：用 JDK 动态代理给每个文案方法做了增强，语言通过 `ScopedValue` 跟着线程走。**

```java
// 简化过的例子
public interface PresetWords {
    PresetWords PRESET = Texts.of(PresetWords.class);

    @Text(zh = "{{symbol}} 止损移到 {{to}}", en = "{{symbol}} stop moved to {{to}}")
    String movedStop(String symbol, String to);
}

PRESET.movedStop("BTCUSDT", "98000")   // 不用传语言
```

代码里看到 `WAKE.xxx()`、`FLOW.xxx()` 这种，就是在取文案，点进去能看到原文。

- 看 `Texts.of`：方法怎么变成文案。
- 看 `LangScope`：语言在哪定、怎么带到新线程。它不会自己跟过去，忘了带会当场报错，不会悄悄换成中文。

给模型看的写在 `XxxWords` 里，跟 trader 委托人或对话用户的语言。界面上的报错写在 `messages/` 下的 yml 里，跟当次请求的语言。用户自己写的字一律不翻译。

## 第 5 章 trader agent（2～3 小时）

循环用法比对话简单，难在一轮要备多少料，以及几轮怎么同时动一个账户。

先认几个叫法，代码和注释里到处都是：

| 叫法 | 意思 |
|---|---|
| 整盘轮 / 单币轮 | 管整个账户的一轮 / 只处理一个币的一轮 |
| 触发 | 到点之外，把它叫醒的那件事，比如止损被打掉 |
| 插话 | 一轮正跑着又来了事，插进它的对话 |
| 承诺 | 它自己留下、还算数的话：什么情况算错、在盯哪个价 |
| 预案 | 带动作的盯盘条件，到价了代码直接替它做 |
| 影子单 | 想过但没下的单子，在模拟盘里跑出结果 |
| 局 | 重置一次开新的一局，换一个新账户 |

再看清一轮里谁叫谁：

```mermaid
flowchart TB
    S["TraderScheduler<br/>这件事交给哪一轮"] --> R["TraderWakeupRunner<br/>一轮从生到死"]
    R --> B["WakeBriefing<br/>备料"]
    R --> F["WakeFlows<br/>分几段、每段说什么"]
    R --> W["WakeSession<br/>挂工具、跑循环"]
    W --> T["TradeTools<br/>下单、平仓、改止损"]
    T -->|"现在能开仓吗"| F
```

图上每一格是什么：

| 图上写的 | 是什么 |
|---|---|
| TraderScheduler | 调度：定时或事件触发时，决定新起一轮还是交给正在运行的一轮 |
| TraderWakeupRunner | 管理一轮的生命周期：判定爆仓、保存决策记录、记录成败 |
| WakeBriefing | 备料：调模型前取好账户、计划、最近几轮、盯盘条件等事实 |
| WakeFlows | 决定本轮分几段、每段的开场内容，并判断当前是否允许开仓 |
| WakeSession | 给模型挂上工具，在限时内运行循环 |
| TradeTools | 模型可调用的交易工具：开仓、平仓、挂单、改止损 |

| 顺序 | 从哪读起 | 看懂什么 |
|---|---|---|
| 1 | `TraderScheduler.onKlineClosed`、`dispatch` | 到点的和被叫醒的，怎么决定新起一轮还是插进在跑的那轮。登记都在 `Desks` |
| 2 | `TraderWakeupRunner.doWake` | 一轮的骨架。失败的那轮，哪些东西照样要存 |
| 3 | `WakeFlows.Flow` | 走到哪一段、现在能不能开仓，都问它。**最该细读** |
| 4 | `WakeObservation.assemble` | 开场白里每个币那一段怎么拼出来 |
| 5 | `BeforeActing` | 动手前，它先前写的和现在的情况怎么摆在一起 |
| 6 | `TraderPromptAssembler` | 系统提示词有哪几层，为什么一句交易观点都没有 |
| 7 | `TradeTools.closePosition`、`openPosition` | 一次动手要过哪几关。看这两个就够，别的形状一样 |
| 8 | `TradeGuard` | 什么样的开仓会被拒 |
| 9 | `TraderPlanStore.reconcile` | 每轮开头，计划怎么和真实仓位对上 |

读 `TradeTools` 时记住一件事：**「不知道成没成」和「失败」是两回事。** 下单没等到回音，单子可能已经成交。当失败告诉模型，它会再下一单，就成了双份仓位。

想看委托人页面上的实时过程，读 `TraderLiveHub`（推送）和 `WakeTrace`（记录）。

带 `Old`、`held`、`peer` 的方法是发布时新旧实例交接用的，第一遍全部跳过。

## 第 6 章 整理记忆（45 分钟）

```mermaid
flowchart LR
    A["ReviewScheduler<br/>什么时候跑"] --> B["ReviewRunner.review<br/>主流程"]
    B --> C["ReviewMaterialAssembler<br/>备素材"]
    B --> D["ReviewOutputParser<br/>认模型写的改动"]
    B --> E["TraderReminders<br/>改经验提醒"]
```

图上每一格是什么：

| 图上写的 | 是什么 |
|---|---|
| ReviewScheduler | 调度：每天新加坡时间 08:00 为每个 trader 运行一次，委托人（创建这只 trader 的用户）也可手动触发 |
| ReviewRunner.review | 主流程：准备素材、模型写出改动、保存改动 |
| ReviewMaterialAssembler | 准备素材：把本批已平仓的单子整理成事实表，纯代码，不调模型 |
| ReviewOutputParser | 解析模型输出，识别新增、改写、删除了哪些提醒 |
| TraderReminders | 经验提醒的读写：整理记忆写入，trader 唤醒时读取 |

从 `ReviewRunner.review` 读起，主流程都在这一个类里。看懂三件事：

- **素材怎么来**：每笔单子的事实由代码用 K 线算好（`CaseFileBuilder`），模型只负责解读。
- **中途失败会怎样**：改动在一个事务里，出错整篇作废，这批单子第二天还在。
- **经验怎么回到 trader 手里**：`TraderReminders.forWake`，按它刚判的行情挑着给。

## 第 7 章 其余三处（1 小时）

| 装置 | 从哪读起 | 看懂什么 |
|---|---|---|
| 行为分析 | `BehaviorAnalysisWorkflow` | 6 份数据并发拉齐，只调一次模型 |
| 复盘教练 | `ReplayCoachService` | 一次流式问答，不存历史，用户一走就停 |
| 指令生成器 | `PromptGenService` | 又是一个 `ReactLoop`：问一题就收工，等用户答了再起一轮 |

对话里的深研判也值得一看：`DeepAnalysisService`，看多看空并行各写一份，再裁决。

## 第 8 章 前端（1.5 小时）

对话模块在 `wiib-web/src/components/workbench/`，**重头全在 `chatStore.ts`**。它是手写的状态仓库，和组件的生死无关，所以切走页面，回答照样在收。

| 顺序 | 文件 | 看懂什么 |
|---|---|---|
| 1 | `chatStore.ts` 的 `handleEvent` | 后端推来的每种事件，变成屏幕上的什么 |
| 2 | `chatStore.ts` 的 `settle` | 一轮结束后干什么：先发排队的消息，再补欠着的回答，最后盯着没跑完的子运行 |
| 3 | `ChatPanel.tsx`、`ChatMessages.tsx` | 怎么画出来 |
| 4 | `TraderFormCards.tsx` | 模型只弹卡，真正提交的是用户 |

trader 这边看两个页面：`MyTrader.tsx`（配置和操作）、`ArenaDetail.tsx`（公开的详情页，现场卡片只对委托人显示）。

## 第 9 章 拿测试当说明书

想知道某个机制到底怎么表现，看测试往往比看代码快。先看这几个：

| 想弄清 | 看 |
|---|---|
| 循环的规矩 | `ReactLoopTest` |
| 闸门和次数上限在真正的主 agent 上管不管用 | `MainLeafTest` |
| 子运行的报告怎么回到对话 | `ChildRunRegistryTest`、`ChatWakeTest` |
| 一件事交给哪一轮 | `TraderSchedulerTest` |
| 哪一段能开仓、经验什么时候给 | `WakeFlowsTest` |
| 一轮唤醒从头到尾 | `TraderWakeupLoopTest` |
| 几轮抢一个账户 | `TradeToolsTest` |
| 毛病的日期怎么记、怎么过期 | `TraderRemindersTest` |

自己写测试时先问一句：**把它守的那段代码删掉，它会红吗？** 不会红的测试等于没有。

## 附录 A 常用命令

```bash
# wiib-agent 全部单测
mvn -o test -pl wiib-agent -am -DskipTests=false

# 只跑几个测试类，用逗号隔开
mvn -o test -pl wiib-agent -am -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=MainLeafTest,ChatTurnRunnerTest

# 前端（build 自带类型检查）
cd wiib-web && npm run build
```

- 根 pom 默认跳过测试，所以 `-DskipTests=false` 不能省。`-am` 会把它依赖的模块一起编译。
- 第一次跑先去掉 `-o`，它是离线模式，要求依赖已经下好。
- 多个测试类之间只能用逗号。写成 `+` 会一个都不跑，还显示成功，所以跑完看一眼 Tests run 的数字对不对。

## 附录 B 真跑才能验的东西

单测里的模型是假的。模型守不守格式、上游收不收我们的请求，只能真跑。这类测试默认跳过，加上 `WIIB_REAL_RUN=1` 才跑：

```bash
WIIB_REAL_RUN=1 mvn -o test -pl wiib-agent -am -DskipTests=false -Dsurefire.failIfNoSpecifiedTests=false \
    -Dtest=ChatWorkbenchRealRunTest
```

它们会连真的数据库，多数会花真的 token。`PromptGenRealRunTest` 还会覆盖 1 号用户的生成器对话，跑之前先看类头注释。

| 测试 | 验什么 |
|---|---|
| `ChatWorkbenchRealRunTest` | 一轮完整对话走得通 |
| `ContextCompactorRealRunTest` | 长对话整理之后还接得上 |
| `WorkbenchChatContextMapperRealRunTest` | 会话存进库再读出来不走样，不花 token |
| `TraderConclusionFormatRealRunTest` | 模型按不按格式写看法和结论 |
| `ReviewContractRealRunTest` | 模型写的记忆更新认不认得出来 |
| `PromptGenRealRunTest` | 指令生成器能一路问到交稿 |
| `AgyRunnerRealRunTest` | agy 这条路接不接得上，只在服务器上跑 |
