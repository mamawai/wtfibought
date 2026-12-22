package com.mawai.wiibagent.chat.run;

import java.util.Locale;
import java.util.function.Supplier;

import static com.mawai.wiibagent.chat.run.ChildRunWords.CHILD_RUN;

/**
 * delegate 能派的 worker 预设：预设定工具集、模型与护栏，任务书由主 agent 现写。
 * 都是只读的、没有 delegate（深度只有一层）、没有动作表单与 HITL 工具。
 */
public enum WorkerKind {

    /** 浅模型 + 新闻快讯 + 服务端搜索（端点支持时）：读得多、要来源的调研，回摘要 */
    RESEARCHER(CHILD_RUN::researcherPrompt, CHILD_RUN::researcherLabel),
    /** 浅模型 + 行情与指标工具：单币多轮取数分析，回结构化简报 */
    ANALYST(CHILD_RUN::analystPrompt, CHILD_RUN::analystLabel);

    private final Supplier<String> prompt;
    private final Supplier<String> label;

    WorkerKind(Supplier<String> prompt, Supplier<String> label) {
        this.prompt = prompt;
        this.label = label;
    }

    /** 系统提示词 */
    public String prompt() {
        return prompt.get();
    }

    /** 模型没给 label 时过程轨上的默认名字 */
    public String label() {
        return label.get();
    }

    /** 工具参数里的写法，不区分大小写；认不出返回 null */
    public static WorkerKind parse(String name) {
        if (name == null) {
            return null;
        }
        try {
            return valueOf(name.strip().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
