package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;

/**
 * 检查需求评估快照 Mapper（sm_check_assessment）。
 */
@Mapper
public interface CheckAssessmentMapper extends BaseMapper<CheckAssessmentRecord> {
}
