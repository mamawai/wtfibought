package com.mawai.wiibsim.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.FuturesFundingHolding;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

import java.math.BigDecimal;

/** 资金费快照 */
@Mapper
public interface FuturesFundingHoldingMapper extends BaseMapper<FuturesFundingHolding> {

    /** 认领这一条来收：改得成的那条路径去动钱，和动钱在同一个事务里，回滚了它也回到没收 */
    @Update("UPDATE futures_funding_holding SET status = 'CHARGED' WHERE id = #{id} AND status = 'PENDING'")
    int casCharged(@Param("id") Long id);

    @Update("UPDATE futures_funding_holding SET amount = #{amount} WHERE id = #{id}")
    int setAmount(@Param("id") Long id, @Param("amount") BigDecimal amount);

    /** 账户重置、销户：快照跟着仓位一起清 */
    @Delete("DELETE FROM futures_funding_holding WHERE user_id = #{userId}")
    int deleteByUserId(@Param("userId") long userId);
}
