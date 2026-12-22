package com.mawai.wiibagent.config;

import com.mawai.wiibcommon.config.BaseSaTokenConfig;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Sa-Token 配置：白名单制，放行清单之外的接口一律需要登录。
 * 本进程自己不签发登录（token 由 sim 签发，两进程共享同一份 Redis）。
 * 放行的是 swagger/error 这些静态门面、/internal/**（走 InternalApiFilter 的 token 校验）、
 * /agy/**（本机的 agy 进程打进来的，自己认本轮令牌，见 AgyRuns）和下面几个游客只读的 GET。
 */
@Configuration
public class SaTokenConfig extends BaseSaTokenConfig {

    public SaTokenConfig(StringRedisTemplate stringRedisTemplate) {
        super(stringRedisTemplate);
    }

    @Override
    protected List<String> getExcludePaths() {
        List<String> paths = new ArrayList<>(getDefaultExcludePaths());
        paths.add("/internal/**");
        paths.add("/agy/**");
        return paths;
    }

    /**
     * 游客只读：快讯/财经日历、大户持仓、竞技场。
     * /api/ai/trader/* 单段通配连 GET /mine、/action-panel 也会放进来，它们形参是 @CurrentUserId long，游客照样 401；
     * /{id}/live 和 trace 不放，只有委托人能看
     */
    @Override
    protected List<String> getAnonymousGetPaths() {
        return List.of(
                "/api/ai/quant/news",
                "/api/ai/quant/econ-calendar",
                "/api/ai/quant/econ-calendar/events",
                "/api/ai/quant/econ-calendar/series",
                "/api/ai/quant/whale/*",
                "/api/ai/trader/arena",
                "/api/ai/trader/*",
                "/api/ai/trader/*/decisions",
                "/api/ai/trader/*/trades",
                "/api/ai/trader/*/ledger",
                "/api/ai/trader/*/position-history",
                "/api/ai/trader/*/equity-curve",
                "/api/ai/trader/*/token-usage"
        );
    }
}
