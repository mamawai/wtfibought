package com.mawai.wiibsim.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.FuturesFundingPeriod;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

/** 资金费的期 */
@Mapper
public interface FuturesFundingPeriodMapper extends BaseMapper<FuturesFundingPeriod> {

    /** 记下一期：没有就插；有、但之前因为改间隔作废了的，又成了下次结算时刻就重新定上 */
    @Insert("INSERT INTO futures_funding_period (symbol, funding_time, status) VALUES (#{symbol}, #{fundingTime}, 'SCHEDULED') " +
            "ON CONFLICT (symbol, funding_time) DO UPDATE SET status = 'SCHEDULED', updated_at = NOW() " +
            "WHERE futures_funding_period.status = 'CANCELLED'")
    int upsertScheduled(@Param("symbol") String symbol, @Param("fundingTime") long fundingTime);

    @Update("UPDATE futures_funding_period SET status = #{to}, updated_at = NOW() WHERE id = #{id} AND status = #{from}")
    int casStatus(@Param("id") Long id, @Param("from") String from, @Param("to") String to);

    @Update("UPDATE futures_funding_period SET rate = #{rate}, mark_price = #{markPrice}, updated_at = NOW() WHERE id = #{id}")
    int setRecord(@Param("id") Long id, @Param("rate") BigDecimal rate, @Param("markPrice") BigDecimal markPrice);

    @Update("UPDATE futures_funding_period SET attempts = attempts + 1, updated_at = NOW() WHERE id = #{id}")
    int incAttempts(@Param("id") Long id);
}
