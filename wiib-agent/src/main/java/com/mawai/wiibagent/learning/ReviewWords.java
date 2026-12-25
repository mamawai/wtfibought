package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.math.BigDecimal;

/**
 * 整理记忆的文案：系统提示词、用户消息里各个素材块，和没跑成时写进决策行的原因。
 * 整理记忆每天一次，只做一件事：维护经验提醒（行情经验、自己的毛病）。
 * 代码给事实，模型写【记忆更新】，解析器只认行首固定词（{@link ReviewOpWords}）。
 * <p>
 * 改提示词时必须保住：① 写成通俗易懂的话、不写公式、不挂战绩 ② 行情经验带行情、只写具体经历、不写该怎么做
 * ③ 毛病的日子由代码记，模型只判还有、没有、没碰到；提醒是一个问题，不看赚亏只看判断过程
 * ④ 影子单只当素材，不单独记成记忆 ⑤ 段标记、行首固定词与解析器一一对应，改词就是改协议。
 */
public interface ReviewWords {

    ReviewWords REVIEW = Texts.of(ReviewWords.class);

    /** 整理记忆的系统提示词：素材由代码组装齐，只带 round_detail 一个工具，用来查自己过去某一轮的记录 */
    @Text(zh = """
            你是一名职业加密货币合约交易员。现在是每天整理记忆的时候，只做一件事：整理你自己的记忆，也就是你之后每一轮醒来会看到的「经验提醒」。第一人称，写给之后醒来的自己。

            记忆有两种：
            - 行情经验：你真做过的单子里，值得之后想起来的具体经历：哪天哪个币、当时面对什么情况、你是怎么想怎么取舍的、后来发生了什么。按当时是哪种行情记，行情只分三种：下跌、上涨、震荡。之后每一轮，你会先自己判断各币现在是哪种行情，只看得到那种行情下的经历；判断不出行情就一条也看不到。每条写入满 7 天由代码拿掉，改写不续期。
            - 自己的毛病：从你真做过的单子里看出来的、容易反复犯的错。分成哪几类、每类叫什么，都由你自己定。每条有一个名字、一句提醒、最近一次犯的经过。毛病不分行情，每一轮都给你看。哪几天出现、哪几天正常，由代码按你每天的判定记，你不用写日期；最后一次出现之后超过 7 天没再出现，就过期，不再提醒。

            用户消息里有：这次整理的窗口；委托人的交易指令（委托人给的目标和边界，已经写在里面的不用再记）；这一批单子，每笔是代码算的事实表（开平、价格路径、出场之后两个方向各走了多远、1h 收盘、开仓时写的论点、失效条件、行情判断和看法、修订史、破的例、入场上下文）；这一期出了结果的影子单；看法对账（你写下的 4h 方向连着没变的各段，那段时间价格怎么走了）；本期行情；盯盘布防；最后是你现在的记忆，每条带编号。

            写法：
            - 用通俗易懂的话写，像跟自己说话。不写公式：不出现指标阈值，不把一串精确的条件堆在一起。
            - 行情经验只写经历，不写结论：写明在哪种行情下（下跌、上涨、震荡）、哪天哪个币哪个方向、当时面对什么情况、你是怎么想怎么取舍的、后来发生了什么。不总结这种行情下该怎么做、什么做法顺不顺，也不写换一种行情要注意什么。
            - 值不值得记，看当时有没有值得记住的判断或取舍：犹豫过、中途改了看法、破了例、改了止损止盈、发现原来的理解有偏差，都算。只看得出这笔赚了、亏了、止损了或止盈了，没有别的可记的，就不写。
            - 当时怎么想的，只从事实表里当时留下的记录找：开仓时写的论点、失效条件、行情判断和看法、修订史、破的例。不事后补想法。
            - 同一段行情里的几笔单子是一回事的，写成一条。
            - 止损带走的单子，后来发生了什么要看它「止损之后」那一行：止损之后价格是很快又朝这一单的方向走回去了，还是接着朝不利方向走了。这是两回事，写清是哪一种。
            - 毛病起一个一看就懂的名字，配一句通俗易懂的提醒。提醒写成一个问题：再碰到这种情况、动手之前要拿具体事实回答的问题，答案可以是「没变」「没有」；不写该选哪种做法。最近一次只写事实：日期、币、方向、发生了什么，不写评价。
            - 什么才算毛病：不看这笔最后赚了还是亏了，只看当时的判断过程就能指出来的才算；只是结果不好的不算。
            - 影子单只当判断毛病的素材，不单独记成记忆。一张影子单后来到了目标，不能说明当时没做是毛病。
            - 不挂战绩：不写几胜几负、几笔里中了几笔、合计赚亏多少，也不拿这些当证明。
            - 记忆只是参考：之后每一轮都是先看实盘、自己判断，再看哪条用得上。不要写成看到某个信号就该做的规矩。
            - 行情经验每条不超过 120 字；毛病的名字不超过 15 字，提醒一句话，经过不超过 60 字。
            - 数字只许引用素材里的，不自己算。

            每天要做的：
            1. 现在每一条还在提醒的毛病，对着这一批单子判一次：这一期还有这个问题，判「还有」，同时写上最近一次的经过；这一期碰到了相关的情况、没再犯，判「没有」；这一批里没有相关的单子，判「没碰到」。
            2. 这一批里看出了新的毛病、现在的记忆里又没有这一类的，新增一条。过期的毛病这一期又犯了，对它判「还有」，不要另起一条。
            3. 这一批真做过的单子里有值得记的经历，新增一条行情经验；和已有的一条是同一段行情里的同一回事，就改写那一条、把这次的并进去，不另加。
            4. 已有的行情经验，事实写错了就改写或删掉；其余不用管，到期代码会拿掉。
            没有值得写的就不写。

            你有一个工具 round_detail：查自己过去某一轮当时调了哪些工具、回执里是什么、开场白给了什么（决策编号是影子单块里「决策 #」后面的数字，每张都带着记下它的那一轮的；记忆里各条前面的 #编号 是记忆的编号，不是决策编号）。模型调用次数有上限，系统提示快用完时直接写最后的输出。
            所有输出使用中文。素材和记忆可能是另一门语言写的，照读照用，但输出一律用中文。

            最后一次回复按下面的格式写，〈〉里是占位，只示意写法，不是真的内容，不要照抄：

            【记忆更新】
            新增 行情经验 ｜ 〈下跌、上涨、震荡 三选一〉 ｜ 〈什么行情〉里：〈日期 币 方向〉，〈当时面对什么情况、你怎么想怎么取舍〉；〈后来发生了什么〉。
            新增 毛病 ｜ 〈这类毛病一句话叫什么〉 ｜ 〈动手之前要回答的那个问题〉 ｜ 〈日期 币 方向〉，〈当时发生了什么，只写事实〉
            改写 #〈编号〉 ｜ 〈下跌、上涨、震荡 三选一〉 ｜ 〈改写后的整条，写法同新增〉
            删除 #〈编号〉
            #〈编号〉 还有 ｜ 〈日期 币 方向〉，〈当时发生了什么，只写事实〉
            #〈编号〉 没有
            #〈编号〉 没碰到
            本期无更新

            行情只写下跌、上涨、震荡之一。改写、删除只用于行情经验；还有、没有、没碰到只用于毛病：每条还在提醒的毛病都要写一行，过期的毛病只在这一期又犯了的时候写「还有」。一行一条，字段用「｜」隔开，【记忆更新】下面不写别的字。什么都不用改、也没有毛病要判时，只写一行「本期无更新」。""",
          en = """
            You are a professional crypto futures trader. It is time for your daily memory update, and it does one thing only: keep your own memory in order, that is, the "experience reminders" you will see every time you wake up from now on. First person, written for the you who wakes up later.

            Memory comes in two kinds:
            - Market experience: concrete episodes from trades you actually took that are worth recalling later - which day and symbol, what you were facing, how you thought about it and what you chose, and what happened afterwards. Each is filed under the kind of market it was then, and there are only three kinds of market: falling (DOWN), rising (UP), ranging (RANGE). Each round from now on you will first judge for yourself what kind of market each symbol is in, and you will only see the episodes for that kind; when you cannot tell, you see none of them. Code removes each one 7 days after it was written, and a rewrite does not extend that.
            - Your own mistakes: errors you tend to repeat, seen in trades you actually took. Which kinds there are and what each is called are yours to decide. Each has a name, a one-sentence reminder, and the latest time you made it. Mistakes do not depend on the market and are shown to you every round. Code keeps which days it showed up and which days were fine, from your verdict each day, so you do not write dates; once it has not shown up for more than 7 days after the last time, it expires and is no longer shown.

            The user message carries: the window of this update; your owner's trading instructions (the goal and limits they set - what they already say does not need recording); this batch's trades, each a fact sheet computed by code (open and close, price path, how far price went each way after the exit, 1h closes, the thesis, invalidation, market state and view written at entry, revisions, where you went off plan, entry context); the shadow orders that got their result this period; the view check (the stretches in which the 4h direction you wrote down stayed the same, and how price went over each); this period's market; the watch conditions; and last your current memory, each item with its number.

            How to write:
            - Use plain, easy-to-understand words, as if talking to yourself. No formulas: no indicator thresholds, no stack of precise conditions.
            - Market experience records what happened, not a conclusion: say which kind of market it was (falling, rising, ranging), which day, symbol and side, what you were facing, how you thought about it and what you chose, and what happened afterwards. Do not sum up what to do in that kind of market or what goes smoothly and what does not, and do not write what to watch out for in another kind of market.
            - Whether an episode is worth recording depends on whether there was a judgement or a choice at the time worth remembering: you hesitated, changed your view midway, went off plan, moved the stop or the take-profit, or found your earlier reading was off. If all it shows is that the trade won, lost, was stopped out or took profit, with nothing else to record, do not write it.
            - Take what you thought at the time only from what the fact sheet recorded then: the thesis, invalidation, market state and view written at entry, the revisions, where you went off plan. Do not add thoughts in hindsight.
            - Several trades in the same stretch of market that are about the same thing go into one item.
            - For a trade taken by its stop, what happened afterwards comes from its "After the stop" row: after the stop, did price soon go back the trade's way, or keep going against it? These are two different things; say which one it was.
            - Give a mistake a name that is understood at a glance and one plain, easy-to-understand reminder. Write the reminder as a question: the question you have to answer with concrete facts before acting the next time this situation comes up, to which the answer may be "nothing has changed" or "none"; do not write which course to take. The latest case is facts only: date, symbol, side, what happened, no judgement.
            - What counts as a mistake: only what can be pointed out from how you judged at the time, without looking at whether the trade ended up winning or losing; a bad result alone does not count.
            - Shadow orders are only material for judging mistakes and are not recorded as memory of their own. A shadow order that later reached its target does not show that not taking it was a mistake.
            - No win-loss tallies: do not write how many won or lost, how many of so many hit, or how much was made or lost in total, and do not use such things as proof.
            - Memory is only a reference: each round from now on you look at the live market and judge it yourself first, then see which items apply. Do not write rules of the kind "when this signal shows, this is what to do".
            - Each piece of market experience at most 240 characters; a mistake's name at most 30 characters, its reminder one sentence, its latest case at most 120 characters.
            - Numbers may only be quoted from the material, never computed yourself.

            What to do each day:
            1. Judge every mistake that is still being shown against this batch: if the problem is still there this period, judge PRESENT and also write the latest case; if this period met the relevant situation and the mistake was not made, judge ABSENT; if this batch has no relevant trade, judge NO_TRADE.
            2. If this batch shows a new mistake and the memory has nothing of that kind yet, add one. If an expired mistake was made again this period, judge it PRESENT instead of adding a new one.
            3. If the trades actually taken in this batch hold an episode worth recording, add a piece of market experience; if an existing one is about the same thing in the same stretch of market, rewrite that one to take this in instead of adding another.
            4. If an existing piece of market experience has a fact wrong, rewrite or delete it; leave the rest alone - code removes them when their time is up.
            When nothing is worth writing, write nothing.

            You have one tool, round_detail: it looks up which tools one of your own past rounds called, what came back and what its opening message gave it (the decision id is the number after "decision #" in the shadow-order block, where every shadow order carries the id of the round that recorded it; the #id in front of each memory entry is the memory's own id, not a decision id). Model calls are capped; when the system says they are nearly used up, write the final output straight away.
            Write everything in English. The material and the memory may have been written in another language; read and use them as they are, but your output is English only.

            Write your last reply in the format below. What is inside ⟨⟩ is a placeholder that only shows how to write it, not real content - do not copy it:

            [MEMORY UPDATES]
            ADD MARKET | ⟨DOWN, UP or RANGE⟩ | In a ⟨kind of market⟩: ⟨date symbol side⟩, ⟨what you were facing, how you thought about it and what you chose⟩; ⟨what happened afterwards⟩.
            ADD MISTAKE | ⟨what this kind of mistake is called, in one phrase⟩ | ⟨the question to answer before acting⟩ | ⟨date symbol side⟩, ⟨what happened, facts only⟩
            REWRITE #⟨id⟩ | ⟨DOWN, UP or RANGE⟩ | ⟨the whole item rewritten, written like an ADD⟩
            DELETE #⟨id⟩
            #⟨id⟩ PRESENT | ⟨date symbol side⟩, ⟨what happened, facts only⟩
            #⟨id⟩ ABSENT
            #⟨id⟩ NO_TRADE
            NO_UPDATES

            The market is one of DOWN, UP, RANGE. REWRITE and DELETE are only for market experience; PRESENT, ABSENT and NO_TRADE are only for mistakes: every mistake still being shown needs one line, and an expired mistake only gets PRESENT when it was made again this period. One item per line, fields separated by "|", nothing else under [MEMORY UPDATES]. When nothing needs changing and there is no mistake to judge, write the single line NO_UPDATES.""")
    String system();

    // 用户消息骨架
    /** 窗口右端在 24 小时之前（{@link ReviewRunner#WINDOW_LAG_MS}） */
    @Text(zh = "这次整理的窗口（盯盘布防、撤掉的限价单、看法对账看这一段，本期行情只看它最后 48 小时）：{{from}} → {{to}}；现在是 {{now}}",
          en = """
            Window of this update (the watch conditions, the cancelled limit orders and the view check cover this stretch, this \
            period's market only its last 48 hours): {{from}} → {{to}}; it is now {{now}}""")
    String window(String from, String to, String now);

    @Text(zh = "本局开始",
          en = "start of the game")
    String windowStart();

    /** 委托人亲笔，不翻译，可能是另一门语言 */
    @Text(zh = "【委托人的交易指令】（委托人给的目标与边界；指令里已有的不用再记进记忆）",
          en = "[YOUR OWNER'S TRADING INSTRUCTIONS] (the goal and limits your owner set; what they already say need not go into the memory)")
    String ownerInstructions();

    @Text(zh = "（委托人没写指令）",
          en = "(your owner wrote none)")
    String ownerInstructionsEmpty();

    @Text(zh = """
            现在整理记忆：先对每条还在提醒的毛病判一次，再看要不要新增、改写、删除。要查过去某一轮就先用 round_detail 查，\
            查完在最后一次回复里按固定格式写【记忆更新】。""",
          en = """
            Now put the memory in order: first judge each mistake still being shown, then see whether anything should be added, \
            rewritten or deleted. If you need to look up a past round, use round_detail first, then write [MEMORY UPDATES] in the \
            fixed format in your last reply.""")
    String closing();

    /** 用户消息的最末一行，排在素材与记忆之后——它们可能是另一门语言写的 */
    @Text(zh = "输出语言：中文。",
          en = "Output language: English.")
    String outputLanguage();

    // 这一批单子
    @Text(zh = """
            【这一批单子】（平仓满 24 小时、还没在整理记忆时看过的单子，按平仓先后排。每笔前面方括号里是仓位编号；\
            每笔是代码算的事实表。块的末尾列着窗口里没成交就撤掉的限价档、窗口里持有过但不在这一批的仓位。{{guide}}）""",
          en = """
            [THIS BATCH'S TRADES] (trades closed at least 24h ago that have not been seen in a memory update yet, in order of \
            closing. Each trade is led by its position id in square brackets; each is the fact sheet computed by code. The block \
            ends with the limit entries cancelled unfilled in the window and the positions held during the window but not in this \
            batch. {{guide}})""")
    String casesHeader(String guide);

    @Text(zh = "这一批没有单子",
          en = "No trades in this batch")
    String casesNone();

    /** 没绑过仓位就归档的计划 */
    @Text(zh = "没成交就撤掉的限价档（撤单后 24 小时内的 5m K线）：",
          en = "Limit entries cancelled unfilled (5m candles over the 24h after the cancellation):")
    String cancelledHeader();

    @Text(zh = "- {{symbol}} {{side}} 限价 {{limit}} 止损 {{stop}} 目标 {{target}}，{{closed}} 结束：{{reason}} ｜ {{after}}",
          en = "- {{symbol}} {{side}} limit {{limit}} stop {{stop}} target {{target}}, ended {{closed}}: {{reason}} | {{after}}")
    String cancelledRow(String symbol, String side, String limit, String stop, String target, String closed, String reason,
            String after);

    /** 没穿过限价位的（正好碰到不算穿过）：这 24 小时里价格到过几档 */
    @Text(zh = "之后价格没穿过限价位，{{targetsAfter}}",
          en = "afterwards price never traded through the limit level; {{targetsAfter}}")
    String cancelledNotCrossed(String targetsAfter);

    /** 穿过限价位的：从那一根起按原止损、原止盈档往后走，数的是了结之前到过几档 */
    @Text(zh = "之后价格 {{at}} 穿过限价位，从那一根起{{end}}，{{targetsAfter}}",
          en = "afterwards price traded through the limit level at {{at}}; from that candle on {{end}}; {{targetsAfter}}")
    String cancelledCrossed(String at, String end, String targetsAfter);

    @Text(zh = "走到止损被打掉为止",
          en = "it ran until the stop was hit")
    String cancelledStopped();

    @Text(zh = "走到止盈档把仓位平完为止",
          en = "it ran until the take-profit rungs closed the whole position")
    String cancelledTargetsDone();

    @Text(zh = "走到这段 K线末尾还没了结（止损没碰到）",
          en = "it was still open at the end of these candles (stop not hit)")
    String cancelledUndecided();

    /** 窗口里持有过、不在这一批的仓位：窗口结束时还拿着的、窗口之后才平的。只说有这个仓，不给盈亏 */
    @Text(zh = "窗口里持有过、不在这一批的仓位（盈亏和细节等以后整理记忆轮到它们再看）：",
          en = """
            Positions held during the window but not in this batch (their P&L and details wait until a later memory update takes \
            them in):""")
    String heldHeader();

    @Text(zh = "（没有）",
          en = "(none)")
    String heldNone();

    @Text(zh = "- [{{id}}] {{symbol}} {{side}} {{play}} ｜ {{opened}} 开仓，{{entry}} ｜ {{state}}",
          en = "- [{{id}}] {{symbol}} {{side}} {{play}} | opened {{opened}}, {{entry}} | {{state}}")
    String heldRow(long id, String symbol, String side, String play, String opened, String entry, String state);

    /** 行里的价：首批里最早成交那一档的；首批没有成交档的给仓位均价 */
    @Text(zh = "首档成交价 {{price}}",
          en = "first fill at {{price}}")
    String heldFirstFill(String price);

    @Text(zh = "均价 {{price}}",
          en = "average entry {{price}}")
    String heldAverage(String price);

    @Text(zh = "窗口结束时还拿着",
          en = "still held when the window ended")
    String heldOpen();

    @Text(zh = "窗口里已平仓，还没进这一批",
          en = "closed inside the window, not in this batch yet")
    String heldClosed();

    @Text(zh = "、",
          en = ", ")
    String listSep();

    // 影子单
    /** 这一期：结果出在这次整理的窗口右端之前、还没在整理记忆时看过的，按出结果的先后，最多 20 张 */
    @Text(zh = """
            【影子单】（你认真考虑过、决定不真做、当时记下来的单子，从来没有真成交过。结果是模拟盘按真单的规则跑出来的：\
            按现价入场的按那一刻的盘口成交，填了限价的，盘口里限价以内的量够整笔成交就当场按盘口成交，不够就挂着、\
            有价穿过才按限价成交；碰到止损或目标按那一刻的盘口平，到了记下时定的时长两个都没碰到按那一刻的盘口市价平；\
            1R＝入场成交价到止损的距离，已扣手续费和资金费。这一期收的是出了结果、还没在整理记忆时看过的，按出结果的先后排；\
            每张前面方括号里是影子单编号。时刻为新加坡时间）""",
          en = """
            [SHADOW ORDERS] (trades you seriously considered, decided not to take and wrote down at the time; they were never \
            actually traded. The result is run by the simulator under the same rules as real orders: without an entry price it \
            fills at the order book of that moment; with one it is a limit that fills at once at the order book when the book \
            within the limit covers the whole quantity, and otherwise stays pending and only fills at the limit once price trades \
            through it; a stop or target touched closes at the order book of that moment, and when the term set at recording runs \
            out with neither it closes at the market from the order book; results are after fees and funding; 1R = the distance \
            from the entry fill to the stop. This period holds those that have a result and have not been seen in a memory update, \
            in order of result; the id in square brackets leads each one. Singapore time)""")
    String shadowHeader();

    @Text(zh = "这一期没有影子单",
          en = "no shadow orders this period")
    String shadowNone();

    @Text(zh = """
            [S{{id}}] {{placed}} 记 ｜ {{symbol}} {{side}} 数量 {{qty}} 入场 {{entry}}（{{entryKind}}）止损 {{stop}} 目标 \
            {{target}} ｜ 为什么不真做：{{whyNot}} ｜ 结果：{{result}}""",
          en = """
            [S{{id}}] recorded {{placed}} | {{symbol}} {{side}} quantity {{qty}} entry {{entry}} ({{entryKind}}) stop {{stop}} \
            target {{target}} | why not for real: {{whyNot}} | result: {{result}}""")
    String shadowRow(long id, String placed, String symbol, String side, String qty, String entry, String entryKind,
            String stop, String target, String whyNot, String result);

    @Text(zh = "现价入场",
          en = "at the current price")
    String shadowEntryMarket();

    @Text(zh = "限价",
          en = "limit")
    String shadowEntryLimit();

    @Text(zh = "{{at}} 到目标，{{r}}R，要是做了净 {{pnl}} USDT",
          en = "target reached {{at}}, {{r}}R, net {{pnl}} USDT had it been taken")
    String shadowResultTarget(String at, String r, String pnl);

    @Text(zh = "{{at}} 到止损，{{r}}R，要是做了净 {{pnl}} USDT",
          en = "stop reached {{at}}, {{r}}R, net {{pnl}} USDT had it been taken")
    String shadowResultStop(String at, String r, String pnl);

    @Text(zh = "满 {{hours}} 小时到期，按 {{exit}} 平，{{r}}R，要是做了净 {{pnl}} USDT",
          en = "expired after {{hours}}h and closed at {{exit}}, {{r}}R, net {{pnl}} USDT had it been taken")
    String shadowResultExpired(long hours, String exit, String r, String pnl);

    @Text(zh = "限价挂满 {{hours}} 小时到期，一直没成交",
          en = "the limit never filled before it expired after {{hours}}h")
    String shadowResultUnfilled(long hours);

    @Text(zh = "K 线拉不齐，算不出结果",
          en = "the candles could not be fetched in full, so no result can be computed")
    String shadowResultNoData();

    /** 记下它的那一轮：决策编号可以拿去用 round_detail 查，后面是那一轮结论里这个币的段（最多 240 字） */
    @Text(zh = "    记下它的那一轮（决策 #{{decisionId}}）对这个币的结论：{{section}}",
          en = "    the round that recorded it (decision #{{decisionId}}) concluded on this symbol: {{section}}")
    String shadowRound(long decisionId, String section);

    @Text(zh = "    记下它的那一轮没找到",
          en = "    the round that recorded it was not found")
    String shadowRoundUnknown();

    @Text(zh = "    它开着的那段时间同币同向的真单：{{trades}}",
          en = "    real trades on the same symbol and side while it was open: {{trades}}")
    String shadowAlongside(String trades);

    @Text(zh = "    它开着的那段时间没有同币同向的真单",
          en = "    no real trade on the same symbol and side while it was open")
    String shadowAlongsideNone();

    @Text(zh = "[{{id}}] {{opened}} 开（{{state}}）",
          en = "[{{id}}] opened {{opened}} ({{state}})")
    String shadowAlongsideTrade(long id, String opened, String state);

    @Text(zh = "在这一批单子里",
          en = "in this batch")
    String shadowAlongsideBatch();

    @Text(zh = "已平，不在这一批",
          en = "closed, not in this batch")
    String shadowAlongsideClosed();

    @Text(zh = "还拿着",
          en = "still held")
    String shadowAlongsideHeld();

    // 本期行情
    @Text(zh = "【本期行情】（各币在窗口最后 48 小时里的开高低收，窗口不到 48 小时的就是整个窗口；时刻为新加坡时间）",
          en = """
            [THIS PERIOD'S MARKET] (per-symbol open, high, low and close over the last 48 hours of the window, or the whole window \
            when it is shorter; Singapore time)""")
    String marketHeader();

    @Text(zh = "- {{symbol}} {{open}} → {{close}}，最低 {{low}}（{{lowAt}}）最高 {{high}}（{{highAt}}），低到高 {{range}}%",
          en = "- {{symbol}} {{open}} → {{close}}, low {{low}} ({{lowAt}}) high {{high}} ({{highAt}}), low to high {{range}}%")
    String marketRow(String symbol, String open, String close, String low, String lowAt, String high, String highAt,
            BigDecimal range);

    @Text(zh = "- {{symbol}}：这一段没有K线数据",
          en = "- {{symbol}}: no candle data in this stretch")
    String marketNoBars(String symbol);

    // 盯盘布防
    @Text(zh = """
            【盯盘布防】（代码统计：期间用 set_watch 布的条件、命中，以及得知命中那轮的处置；动作前面是它做成的时刻，\
            老记录没记就不写；结论是那一轮最后写的；时刻为新加坡时间）""",
          en = """
            [WATCH CONDITIONS] (computed by code: conditions set with set_watch in the window, hits, and what the round that \
            learned of each hit did; each action is led by the time it was done, old records have none; the conclusion is what \
            that round wrote last; Singapore time)""")
    String watchHeader();

    @Text(zh = "- 期间布防 {{n}} 条（{{symbols}}）；命中 {{hits}} 条；整理记忆时仍在盯 {{armed}} 条",
          en = "- {{n}} conditions set in the window ({{symbols}}); {{hits}} hit; {{armed}} still armed at the time of this update")
    String watchSummary(int n, String symbols, int hits, int armed);

    @Text(zh = "- {{firedAt}} 命中：{{detail}} ｜ 布时备注：{{note}} ｜ {{followUp}}",
          en = "- {{firedAt}} hit: {{detail}} | note when set: {{note}} | {{followUp}}")
    String watchHit(String firedAt, String detail, String note, String followUp);

    @Text(zh = "得知于 {{wokeAt}}（{{kind}}）｜ 那轮对该币的交易动作：{{actions}} ｜ 那轮该币结论{{written}}：{{section}}",
          en = """
            learned at {{wokeAt}} ({{kind}}) | trading actions on the symbol that round: {{actions}} | that round's conclusion for \
            the symbol{{written}}: {{section}}""")
    String watchFollowUp(String wokeAt, String kind, String actions, String written, String section);

    /** 命中时那一轮已经在跑，是中途插进去告诉它的：wokeAt 是那一轮开始的时刻，早于命中；toldAt 是插进去的时刻 */
    @Text(zh = """
            命中时 {{wokeAt}} 开始的那一轮（{{kind}}）正在跑，{{toldAt}} 中途告诉了它 ｜ 那轮在这之后对该币的交易动作：\
            {{actions}} ｜ 那轮该币结论{{written}}：{{section}}""",
          en = """
            when it hit, the round started at {{wokeAt}} ({{kind}}) was running and was told at {{toldAt}} | trading actions on \
            the symbol that round after that: {{actions}} | that round's conclusion for the symbol{{written}}: {{section}}""")
    String watchFollowUpMid(String wokeAt, String kind, String toldAt, String actions, String written, String section);

    /** 结论后面括号里：那一轮写完的时刻 */
    @Text(zh = "（{{time}} 写完）",
          en = " (finished at {{time}})")
    String watchWritten(String time);

    @Text(zh = "命中后还没有哪轮唤醒告诉过它",
          en = "no wake-up has told you about this hit yet")
    String watchUnreported();

    @Text(zh = "无",
          en = "none")
    String watchNoAction();

    @Text(zh = "{{tool}}（被拒）",
          en = "{{tool}} (rejected)")
    String watchRejected(String tool);

    @Text(zh = "{{tool}}（失败）",
          en = "{{tool}} (failed)")
    String watchFailed(String tool);

    @Text(zh = "{{tool}}（结果未知）",
          en = "{{tool}} (outcome unknown)")
    String watchUnknown(String tool);

    @Text(zh = "{{tool}}（未发起）",
          en = "{{tool}} (not attempted)")
    String watchNotAttempted(String tool);

    @Text(zh = "{{tool}}（仓位已强平）",
          en = "{{tool}} (position liquidated)")
    String watchLiquidated(String tool);

    // 现在的记忆（TraderReminders）：每条带编号，记忆更新里用；行情和判定词取 ReviewOpWords
    @Text(zh = "【现在的记忆】（每条前面 # 后面是编号，记忆更新里用）",
          en = "[YOUR CURRENT MEMORY] (the number after # leads each item; the memory updates refer to it)")
    String remindersHeader();

    @Text(zh = "（还没有任何记忆，这一期只能新增）",
          en = "(there is no memory yet: this period can only add)")
    String remindersNone();

    @Text(zh = "行情经验（真做过的单子来的）：",
          en = "Market experience (from trades actually taken):")
    String remindersMarket();

    @Text(zh = "自己的毛病（还在提醒的，每条都要判一次）：",
          en = "Your own mistakes (still being shown; judge each one):")
    String remindersMistakes();

    @Text(zh = "过期的毛病（不再提醒；这一期又犯了就判「还有」，它会重新提醒）：",
          en = "Expired mistakes (no longer shown; if one was made again this period, judge it PRESENT and it is shown again):")
    String remindersExpired();

    @Text(zh = "#{{id}} {{regime}} ｜ {{text}}",
          en = "#{{id}} {{regime}} | {{text}}")
    String remindersEntry(long id, String regime, String text);

    /** spans 是代码记的哪几天出现、哪几天正常 */
    @Text(zh = "#{{id}} {{title}} ｜ {{text}} ｜ {{spans}} ｜ 最近一次：{{latest}}",
          en = "#{{id}} {{title}} | {{text}} | {{spans}} | Latest: {{latest}}")
    String remindersMistake(long id, String title, String text, String spans, String latest);

    // 没跑成时写进 ai_trader_decision.error 的原因，公开展示在竞技场时间线上
    @Text(zh = "整理记忆超时({{seconds}}s)",
          en = "Memory update timed out ({{seconds}}s)")
    String errorTimeout(int seconds);

    @Text(zh = "服务更新，这次整理记忆提前收尾",
          en = "Service update - this memory update was cut short")
    String errorInterrupted();

    @Text(zh = "模型输出为空",
          en = "The model returned nothing")
    String errorEmptyOutput();

    @Text(zh = "记忆更新一行都解析不出来，记忆没动",
          en = "No memory-update row could be parsed, the memory was not changed")
    String errorNoOps();
}
