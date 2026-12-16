package com.mawai.wiibagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface AiTraderShadowMapper extends BaseMapper<AiTraderShadow> {

    /** 接上 sim 里的纸面单：只在还没接上时写，两个实例同时转换、同时确认也不会接两张 */
    @Update("UPDATE ai_trader_shadow SET paper_order_id = #{paperOrderId} WHERE id = #{id} AND paper_order_id IS NULL")
    int attachPaper(@Param("id") Long id, @Param("paperOrderId") Long paperOrderId);
}
