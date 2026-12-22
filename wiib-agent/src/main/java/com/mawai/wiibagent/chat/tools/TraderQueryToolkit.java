package com.mawai.wiibagent.chat.tools;

import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.trader.TraderChatService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.function.Function;

/**
 * 主 agent 手里的 trader 只读工具集：纯查库，一个字都不写。动手的三个在 {@link TraderActionToolkit}。
 * <p>
 * <b>userId 是建叶子时烤死的</b>，不是工具参数——工具方法体拿不到用户身份，
 * 做成参数则等于让模型自己填要看谁的
 * trader，模型填错或被诱导就是跨用户越权。叶子按含 userId 的配置指纹缓存，见
 * {@link com.mawai.wiibagent.chat.ChatModelFactory#fingerprint}。
 * <p>
 * 一个人可以有几个 trader：五个查询都能带 trader（名字），查哪个由传进来的 {@link TraderLocator} 定——
 * 对话里按会话规则（{@link SessionTraderLocator}），指令生成器里固定一个。名字只在烤死的 userId 名下找。
 */
public class TraderQueryToolkit {

    /** 五个查询共用的 trader 参数说明：对话和指令生成器两边都成立，不写不传时怎么定 */
    private static final String TRADER_PARAM = "Name of the user's trader, as listed by trader_list (case-insensitive)";

    private final TraderChatService traderChatService;
    private final long userId;
    private final TraderLocator locator;

    public TraderQueryToolkit(TraderChatService traderChatService, long userId, TraderLocator locator) {
        this.traderChatService = traderChatService;
        this.userId = userId;
        this.locator = locator;
    }

    @Tool(name = "trader_list")
    @Text(zh = """
            列出当前用户名下全部 AI 交易员的简表：名字、状态（RUNNING/PAUSED/LIQUIDATED）、本局收益率（pnlPct，%）、
            心跳周期、交易标的、所用模型。用户还没创建交易员时返回 hasTrader=false。""",
          en = """
            List all of the current user's AI traders in brief: name, status (RUNNING/PAUSED/LIQUIDATED),
            return of the current game (pnlPct, %), heartbeat interval, traded symbols and the model it runs on.
            Returns hasTrader=false when the user has not created a trader yet.""")
    public String traderList() {
        return traderChatService.list(userId);
    }

    @Tool(name = "trader_overview")
    @Text(zh = """
            获取当前用户 AI 交易员的概况：状态（RUNNING/PAUSED/LIQUIDATED 及原因）、权益与初始资金、
            局次、交易标的、唤醒周期、仓位规格、上次/下次唤醒时刻与当前不能唤醒的原因（能唤醒为 null），
            以及完整的经验提醒（整理记忆时写下的，它至今学到了什么）。
            用户还没创建交易员时返回 hasTrader=false。
            可选参数 trader 是交易员名字（见 trader_list，不分大小写）；返回里的 trader 是这份数据所属交易员的名字。""",
          en = """
            Get the current user's AI trader profile: status (RUNNING/PAUSED/LIQUIDATED and why),
            equity vs initial balance, game number, traded symbols, wake interval, risk spec,
            last / next wake-up time and why it cannot be woken right now (null when it can),
            and the FULL experience reminders (written in its memory updates: what it has learned so far).
            Returns hasTrader=false when the user has not created a trader yet.
            The optional trader is a trader name (see trader_list, case-insensitive); trader in the result names the trader this data belongs to.""")
    public String traderOverview(@ToolParam(required = false, description = TRADER_PARAM) String trader,
                                 ToolContext context) {
        return read(trader, context, traderChatService::overview);
    }

    @Tool(name = "trader_positions")
    @Text(zh = """
            获取当前用户 AI 交易员的在场持仓：标的、方向、数量、开仓价、杠杆、未实现盈亏，
            以及当前生效的止损/止盈单。用户还没创建交易员时返回 hasTrader=false。
            可选参数 trader 是交易员名字（见 trader_list，不分大小写）；返回里的 trader 是这份数据所属交易员的名字。""",
          en = """
            Get the current open positions of the user's AI trader: symbol, side, quantity,
            entry price, leverage, unrealized PnL and the currently active stop-loss/take-profit orders.
            Returns hasTrader=false when the user has not created a trader yet.
            The optional trader is a trader name (see trader_list, case-insensitive); trader in the result names the trader this data belongs to.""")
    public String traderPositions(@ToolParam(required = false, description = TRADER_PARAM) String trader,
                                  ToolContext context) {
        return read(trader, context, traderChatService::positions);
    }

    @Tool(name = "trader_decisions")
    @Text(zh = """
            获取当前用户 AI 交易员最近的决策时间线，新的在前。每条含 kind（TRADE=例行唤醒 /
            ALERT=波动警报唤醒 / MANUAL=委托人手动唤醒 / EVENT=持仓事件唤醒 / WATCH=盯盘条件命中 / DRAWDOWN=权益回落警报唤醒 / REVIEW=整理记忆）、状态、权益、调过的工具，
            以及完整的推理全文。交易动作没做成的，工具名后面带括号注明结果，如 open_position(rejected)、close_position(not_attempted)。可按 kind 只取一类。
            回答"它那笔为什么这么做"就用它——推理全文就是答案。
            可选参数 trader 是交易员名字（见 trader_list，不分大小写）；返回里的 trader 是这份数据所属交易员的名字。""",
          en = """
            Get the recent decision timeline of the user's AI trader, newest first. Each entry has
            kind (TRADE=scheduled wake / ALERT=volatility wake / MANUAL=owner's manual wake / EVENT=position-event wake / WATCH=watch-condition hit / DRAWDOWN=equity-drawdown wake / REVIEW=memory update),
            status, equity, the tools it called, and its FULL reasoning text. A trade action that did not go through
            carries its outcome in brackets after the tool name, e.g. open_position(rejected), close_position(not_attempted).
            Can be narrowed to one kind.
            Use this to answer "why did it do that trade" - the reasoning text is the answer.
            The optional trader is a trader name (see trader_list, case-insensitive); trader in the result names the trader this data belongs to.""")
    public String traderDecisions(
            @ToolParam(required = false, description = "How many decisions to return, 1-20, default 5") Integer limit,
            @ToolParam(required = false, description = "Only this kind: TRADE, ALERT, MANUAL or REVIEW. Omit for all kinds")
            String kind,
            @ToolParam(required = false, description = TRADER_PARAM) String trader,
            ToolContext context) {
        return read(trader, context, t -> traderChatService.decisions(t, limit, kind));
    }

    @Tool(name = "trader_plans")
    @Text(zh = """
            获取当前用户 AI 交易员的交易计划：全部在场计划外加最近归档的几条。每条计划带论点
            （playType）、引用的数据（signalsUsed）、失效条件、开仓时写的行情判断（marketState / marketView / targetBasis）、
            开仓/止损/目标价，以及止损移动的修订史。
            可选参数 trader 是交易员名字（见 trader_list，不分大小写）；返回里的 trader 是这份数据所属交易员的名字。""",
          en = """
            Get the trading plans of the user's AI trader: all live plans plus the recently closed ones.
            Each plan carries the thesis (playType), the data it cited (signalsUsed), the invalidation
            condition, the market read it wrote at entry (marketState / marketView / targetBasis),
            entry/stop/target prices and the revision history of stop-loss moves.
            The optional trader is a trader name (see trader_list, case-insensitive); trader in the result names the trader this data belongs to.""")
    public String traderPlans(@ToolParam(required = false, description = TRADER_PARAM) String trader,
                              ToolContext context) {
        return read(trader, context, traderChatService::plans);
    }

    @Tool(name = "trader_trades")
    @Text(zh = """
            获取当前用户 AI 交易员已了结的交易，新的在前：标的、方向、杠杆、开仓价/平仓价、已实现盈亏、
            开平时刻、了结方式（closeManner：stopLoss/takeProfit/manual/liquidated）、背后的计划（论点 playType、
            引用的数据、失效条件、开仓时写的行情判断、原始止损与目标价），主动平仓的还带平仓理由：它调工具平的是它写的那句话，
            它布的预案平的（closedByPreset=true）是那条预案的条件、备注和执行结果。
            另给本次返回这几笔的笔数、盈利笔数与盈亏合计。用户还没创建交易员时返回 hasTrader=false。
            可选参数 trader 是交易员名字（见 trader_list，不分大小写）；返回里的 trader 是这份数据所属交易员的名字。""",
          en = """
            Get the closed trades of the user's AI trader, newest first: symbol, side, leverage, entry and
            close price, realized PnL, open/close time, how it was closed (closeManner: stopLoss / takeProfit /
            manual / liquidated), the plan behind it (playType, signalsUsed, invalidation condition, the market read
            written at entry, original stop and target) and, for a manual close, the close reason: the line it wrote when it closed with a
            tool, or, when one of its standing orders closed it (closedByPreset=true), that order's condition,
            note and result. Also count, wins and total
            realized PnL over the returned trades. Returns hasTrader=false when the user has not created a trader yet.
            The optional trader is a trader name (see trader_list, case-insensitive); trader in the result names the trader this data belongs to.""")
    public String traderTrades(
            @ToolParam(required = false, description = "How many trades to return, 1-50, default 10") Integer limit,
            @ToolParam(required = false, description = TRADER_PARAM) String trader,
            ToolContext context) {
        return read(trader, context, t -> traderChatService.trades(t, limit));
    }

    /** 先定位再查；定不到就把定位那句原样回给模型 */
    private String read(String trader, ToolContext context, Function<AiTrader, String> query) {
        TraderLocator.Located at = locator.locate(trader, context);
        return at.trader() == null ? at.reply() : query.apply(at.trader());
    }
}
