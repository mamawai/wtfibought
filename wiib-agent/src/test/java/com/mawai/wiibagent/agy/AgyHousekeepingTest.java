package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.mapper.AiTraderMapper;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgyHousekeepingTest {

    private final AgyCli cli = mock(AgyCli.class);
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final AgyHousekeeping housekeeping = new AgyHousekeeping(cli, traderMapper);

    /** 默认的环境没装 agy，也没有 trader 用它：到点什么都不做 */
    @Test
    void 没有trader用agy时不去清() throws Exception {
        when(traderMapper.exists(any())).thenReturn(false);

        housekeeping.cleanConversations();

        verify(cli, never()).cleanConversations();
    }

    @Test
    void 有trader用agy时清一次() throws Exception {
        when(traderMapper.exists(any())).thenReturn(true);

        housekeeping.cleanConversations();

        verify(cli).cleanConversations();
    }
}
