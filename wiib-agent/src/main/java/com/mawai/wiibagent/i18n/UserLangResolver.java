package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.external.sim.SimInternalClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 入口处按用户定语言：替哪个用户干活，里面取的文案就用他选的那门 AI 产出语言（{@link LangScope}）。
 * trader 的活按它的委托人定，不看是谁在看——竞技场详情页谁都能打开，文案还是委托人那门。
 * <p>
 * lang 列在 sim 的 user 表，agent 不直连它的库表，走 internal API（与 behavior 取数同一条通道）。
 * 不加缓存：localhost 一跳，相对一次 LLM 调用可以忽略；缓存换来的是"刚切完语言还出旧语言"。
 */
@Component
@RequiredArgsConstructor
public class UserLangResolver {

    private final SimInternalClient simClient;

    public void runAs(long userId, Runnable body) {
        LangScope.run(of(userId), body);
    }

    public <T, X extends Throwable> T callAs(long userId, ScopedValue.CallableOp<T, X> body) throws X {
        return LangScope.call(of(userId), body);
    }

    /** 取不到（sim 挂了 / 列是 NULL / 值认不出）一律 ZH——回落中文即维持存量行为 */
    private AgentLang of(long userId) {
        return AgentLang.of(simClient.getJson("/internal/user/" + userId + "/lang"));
    }
}
