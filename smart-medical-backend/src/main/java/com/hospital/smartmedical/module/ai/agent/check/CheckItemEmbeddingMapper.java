package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 检查项目检索向量缓存 Mapper。
 */
@Mapper
public interface CheckItemEmbeddingMapper extends BaseMapper<CheckItemEmbedding> {
}
