package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;

import java.util.concurrent.ThreadFactory;

/**
 * 这一趟活用哪门语言：在入口定一次（多半经 {@link UserLangResolver}，按用户定），里面不管隔几层，取文案都按它。
 * <p>
 * <b>没定就取文案当场抛</b>，不回落中文：漏定是编码错误，回落的话英文用户的提示词里混进一段中文，模型跟着混，还没人看得出来。
 * <p>
 * <b>不会自己跟到新线程</b>：值绑在线程上。要在新线程里取文案，线程用 {@link #THREADS} 建，或者把活用 {@link #carry} 包一下。
 * <p>
 * 界面语言（报错、校验提示）是另一回事，跟当次请求走，见 {@code RequestLang}。
 */
public final class LangScope {

    private static final ScopedValue<AgentLang> CURRENT = ScopedValue.newInstance();

    /** 建出来的虚拟线程，语言跟着建它的那个线程 */
    public static final ThreadFactory THREADS = task -> Thread.ofVirtual().unstarted(carry(task));

    private LangScope() {
    }

    public static AgentLang current() {
        return CURRENT.orElseThrow(() -> new IllegalStateException("取文案之前没定语言：入口处要先定这一趟用哪门语言"));
    }

    public static void run(AgentLang lang, Runnable body) {
        ScopedValue.where(CURRENT, lang).run(body);
    }

    public static <T, X extends Throwable> T call(AgentLang lang, ScopedValue.CallableOp<T, X> body) throws X {
        return ScopedValue.where(CURRENT, lang).call(body);
    }

    /** 包一下交给别的线程跑，语言跟过去 */
    public static Runnable carry(Runnable task) {
        AgentLang lang = current();
        return () -> run(lang, task);
    }
}
