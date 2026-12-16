package com.mawai.wiibsim.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.FuturesPaperOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;
import java.util.List;

/** 纸面单。改状态一律带条件：同一时刻几条路径进来，只有一条改得成 */
@Mapper
public interface FuturesPaperOrderMapper extends BaseMapper<FuturesPaperOrder> {

    /** 挂着的成交了 */
    @Update("UPDATE futures_paper_order SET status = 'OPEN', entry_price = #{price}, entry_fee = #{fee}, " +
            "entry_maker = #{maker}, filled_at_ms = #{at} WHERE id = #{id} AND status = 'PENDING'")
    int casFill(@Param("id") Long id, @Param("price") BigDecimal price, @Param("fee") BigDecimal fee,
                @Param("maker") boolean maker, @Param("at") long at);

    /** 拿着的平掉了 */
    @Update("UPDATE futures_paper_order SET status = 'CLOSED', outcome = #{outcome}, exit_price = #{price}, " +
            "exit_fee = #{fee}, closed_at_ms = #{at} WHERE id = #{id} AND status = 'OPEN'")
    int casClose(@Param("id") Long id, @Param("outcome") String outcome, @Param("price") BigDecimal price,
                 @Param("fee") BigDecimal fee, @Param("at") long at);

    /** 到期一直没成交 */
    @Update("UPDATE futures_paper_order SET status = 'UNFILLED', closed_at_ms = #{at} " +
            "WHERE id = #{id} AND status = 'PENDING'")
    int casUnfilled(@Param("id") Long id, @Param("at") long at);

    /** 恢复时 K 线一直拉不齐，算不出 */
    @Update("UPDATE futures_paper_order SET status = 'NO_DATA', closed_at_ms = #{at} " +
            "WHERE id = #{id} AND status IN ('PENDING', 'OPEN')")
    int casNoData(@Param("id") Long id, @Param("at") long at);

    @Update("UPDATE futures_paper_order SET funding_total = funding_total + #{amount} WHERE id = #{id}")
    int addFunding(@Param("id") Long id, @Param("amount") BigDecimal amount);

    /** 恢复没拉齐 K 线：次数加一，返回加完的次数 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("UPDATE futures_paper_order SET attempts = attempts + 1 WHERE id = #{id} RETURNING attempts")
    Integer incAttempts(@Param("id") Long id);

    /** 还在跑的纸面单都在哪些币上 */
    @Select("SELECT DISTINCT symbol FROM futures_paper_order WHERE status IN ('PENDING', 'OPEN')")
    List<String> liveSymbols();
}
