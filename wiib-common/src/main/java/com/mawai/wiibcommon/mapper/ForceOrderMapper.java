package com.mawai.wiibcommon.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.ForceOrder;
import lombok.Data;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface ForceOrderMapper extends BaseMapper<ForceOrder> {

    /** since 之后的强平额和笔数，每个方向一行；那个方向没有记录就没有那一行 */
    @Select("SELECT side, SUM(amount) AS amount, COUNT(*) AS count FROM force_order " +
            "WHERE trade_time >= #{since} GROUP BY side")
    List<SideTotal> totalsBySideSince(@Param("since") LocalDateTime since);

    /** 同上，只算一个币 */
    @Select("SELECT side, SUM(amount) AS amount, COUNT(*) AS count FROM force_order " +
            "WHERE symbol = #{symbol} AND trade_time >= #{since} GROUP BY side")
    List<SideTotal> symbolTotalsBySideSince(@Param("symbol") String symbol, @Param("since") LocalDateTime since);

    @Data
    class SideTotal {
        /** SELL=多头被强平，BUY=空头被强平 */
        private String side;
        private BigDecimal amount;
        private long count;
    }
}
