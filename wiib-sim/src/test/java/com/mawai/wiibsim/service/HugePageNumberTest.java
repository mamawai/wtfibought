package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.dto.RankingDTO;
import com.mawai.wiibsim.mapper.CryptoOrderMapper;
import com.mawai.wiibsim.mapper.FuturesOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import com.mawai.wiibsim.mapper.PredictionBetMapper;
import com.mawai.wiibsim.mapper.PublicTradeMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全站成交和榜单这两个游客能翻的分页：页码传得极大时不许算出负的偏移。
 * 页码 × 每页条数用 int 乘会溢出成负数，负的 OFFSET 或下标当场报错，一个匿名 GET 就能刷 500。
 */
class HugePageNumberTest {

    @Test
    void 全站成交_偏移不为负() {
        PublicTradeMapper mapper = mock(PublicTradeMapper.class);
        when(mapper.selectPage(any(), any(), anyInt(), anyInt())).thenReturn(List.of());
        PublicTradeService service = new PublicTradeService(mapper);

        service.pageAll(null, null, 30_000_000, 100);

        ArgumentCaptor<Integer> offset = ArgumentCaptor.forClass(Integer.class);
        verify(mapper).selectPage(any(), any(), anyInt(), offset.capture());
        assertThat(offset.getValue()).isNotNegative();
    }

    @Test
    void 榜单_翻过头给空页() {
        CacheService cache = mock(CacheService.class);
        when(cache.<RankingDTO>getList(anyString())).thenReturn(List.of(new RankingDTO()));
        RankingService service = new RankingService(mock(UserService.class), mock(CryptoPositionService.class),
                cache, mock(CryptoOrderMapper.class), mock(FuturesPositionMapper.class),
                mock(FuturesOrderMapper.class), mock(PredictionBetMapper.class),
                mock(AssetValuationService.class), mock(PublicTradeMapper.class));

        Page<RankingDTO> page = service.getRankingPage("ASSETS", 30_000_000, 100);

        assertThat(page.getRecords()).isEmpty();
        assertThat(page.getTotal()).isEqualTo(1);
    }
}
