package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.ModelCallLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 正在让 agy 跑的那几轮，按令牌登记。agy 进程打进来的请求（MCP、钩子）靠令牌找到自己那一轮。
 */
@Component
public class AgyRuns {

    private static final String BEARER = "Bearer ";

    private final Map<String, AgyRun> byToken = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();

    /** 开一轮：发一个随机令牌并登记 */
    public AgyRun open(List<ToolCallback> tools, ModelCallLimiter limiter, AgyRun.Listener listener) {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        AgyRun run = new AgyRun(HexFormat.of().formatHex(bytes), tools, limiter, listener);
        byToken.put(run.token(), run);
        return run;
    }

    /** 收尾：令牌作废，等在途的工具调用做完（最多等 wait） */
    public void close(AgyRun run, Duration wait) {
        byToken.remove(run.token());
        run.close(wait);
    }

    /**
     * 打进来的请求是哪一轮的。只认本机回环地址来的（agy 和本进程在同一个容器里），再按 Authorization 里的令牌找；
     * 不认返回 null。没开转发头，对端地址就是 TCP 连接的另一头：经网关进来的是网关容器的地址，过不了这一关。
     */
    public AgyRun caller(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || !authorization.startsWith(BEARER)
                || !InetAddress.ofLiteral(request.getRemoteAddr()).isLoopbackAddress()) {
            return null;
        }
        return byToken.get(authorization.substring(BEARER.length()));
    }
}
