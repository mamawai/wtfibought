package com.mawai.wiibagent.agy;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibcommon.entity.AiTrader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;

/** agy 的日常打扫：每天清一次它自己存的历史会话 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AgyHousekeeping {

    private final AgyCli cli;
    private final AiTraderMapper traderMapper;

    /** 每天凌晨 4:40。没有 trader 配成用 agy 跑的不清：那样的环境多半连 agy 都没装 */
    @Scheduled(cron = "0 40 4 * * *")
    public void cleanConversations() {
        if (!traderMapper.exists(new LambdaQueryWrapper<AiTrader>().isNotNull(AiTrader::getAgyModel))) {
            return;
        }
        try {
            cli.cleanConversations();
            log.info("[Agy] 历史会话清过了");
        } catch (IOException e) {
            log.warn("[Agy] 历史会话没清成 msg={}", e.getMessage());
        }
    }
}
