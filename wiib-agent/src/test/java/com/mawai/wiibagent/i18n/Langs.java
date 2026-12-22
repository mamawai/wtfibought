package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.external.sim.SimInternalClient;

import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/** 测试里点名一门语言：单独包一句用 zh / en，整个类用 {@link InLang} */
public final class Langs {

    private Langs() {
    }

    public static <T, X extends Throwable> T zh(ScopedValue.CallableOp<T, X> body) throws X {
        return LangScope.call(AgentLang.ZH, body);
    }

    public static <T, X extends Throwable> T en(ScopedValue.CallableOp<T, X> body) throws X {
        return LangScope.call(AgentLang.EN, body);
    }

    /** 只认这几个用户，选的都是这门语言；入口拿别的 id 来问（比如 trader 的 id）当场抛 */
    public static UserLangResolver speaks(AgentLang lang, long... userIds) {
        SimInternalClient sim = mock(SimInternalClient.class, call -> {
            throw new IllegalStateException("问错了用户：" + call);
        });
        for (long userId : userIds) {
            doReturn(lang.code()).when(sim).getJson("/internal/user/" + userId + "/lang");
        }
        return new UserLangResolver(sim);
    }
}
