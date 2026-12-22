package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.Getter;

import java.util.Locale;
import java.util.Map;

/**
 * agy 这一轮没跑成。几种长相（实测）：
 * <ul>
 *   <li>没登录：status=ERROR，error=authentication failed or timed out。有时先在 stderr 打 Authentication required 和登录地址、
 *       等 60 秒才给这个 result；有时当场就退、不读输入，stderr 是 Error: authentication required. Run 'agy' to log in</li>
 *   <li>模型名不认：status=ERROR，error=invalid model selection ...</li>
 *   <li>被杀掉：status=ERROR，error=interrupted</li>
 *   <li>工具没放行：status=SUCCESS 但正文是空的，stderr 里有一句 no output produced</li>
 *   <li>输出没等到 result 就断了：只有退出码</li>
 * </ul>
 */
@Getter
public class AgyFailure extends RuntimeException {

    /** 最后那个 result 的状态；没等到 result 是 null */
    private final String status;
    /** 最后那个 result 给的原因，没有是 null */
    private final String error;
    /** 退出码；等到了 result 就没去等进程退出，是 null */
    private final Integer exitCode;
    private final String stderr;

    AgyFailure(String status, String error, Integer exitCode, String stderr) {
        super("agy 没跑成 status=" + status + " error=" + error + " exit=" + exitCode
                + " stderr=" + (stderr.length() > 500 ? stderr.substring(0, 500) : stderr));
        this.status = status;
        this.error = error;
        this.exitCode = exitCode;
        this.stderr = stderr;
    }

    /** 异常的因果链里有没有它（限时跑的那层会包一层再抛）；没有返回 null */
    public static AgyFailure in(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof AgyFailure failure) {
                return failure;
            }
        }
        return null;
    }

    /** 没登录或登录失效：得管理员到服务器上重新登录。等登录的那 60 秒里被到点杀掉的，result 是 interrupted，只有 stderr 认得出 */
    private boolean loginInvalid() {
        return error != null && error.startsWith("authentication failed")
                || stderr.toLowerCase(Locale.ROOT).contains("authentication required");
    }

    /** 配的模型名 agy 不认：得管理员去改配置 */
    private boolean unknownModel() {
        return error != null && error.startsWith("invalid model selection");
    }

    /** 得管理员去处理的那两种（登录失效、模型名不认）：再跑多少次都一样 */
    public boolean needsOwner() {
        return loginInvalid() || unknownModel();
    }

    /**
     * 给人看的一句话（落库、公开展示，按 trader 委托人的语言）。认不出的那些只带一句短原因：
     * agy 自己给的原因，没有就是退出码，再没有就是正文是空的；stderr 的原文只进日志
     */
    public String describe(PromptCatalog prompts, AgentLang lang) {
        if (loginInvalid()) {
            return prompts.get(lang, "agy.error.login");
        }
        if (unknownModel()) {
            return prompts.get(lang, "agy.error.model");
        }
        String reason = error != null && !error.isBlank() ? (error.length() > 120 ? error.substring(0, 120) : error)
                : exitCode != null ? "exit " + exitCode : "empty reply";
        return prompts.get(lang, "agy.error.failed", Map.of("reason", reason));
    }
}
