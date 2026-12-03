package com.mawai.wiibagent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mawai.wiibcommon.entity.AiTrader;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AiTraderMapper extends BaseMapper<AiTrader> {

    /**
     * 连败数加一，返回加完之后的数。在库里加：同一个 trader 的几轮可能同时失败，各自拿调度时读到的旧数加一会少算。
     * 写法同 sim 那边的 @Select + UPDATE...RETURNING
     */
    @Select("""
            UPDATE ai_trader SET consecutive_failures = consecutive_failures + 1, updated_at = NOW()
            WHERE id = #{id}
            RETURNING consecutive_failures
            """)
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    int addFailure(@Param("id") long id);
}
