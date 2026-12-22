package com.hospital.smartmedical.module.ai.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hospital.smartmedical.module.ai.agent.entity.AiSession;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * AI 会话快照 Mapper（sm_ai_session）。
 *
 * <p>写入使用「先 UPDATE，未命中再 INSERT」的标准 upsert 模式，避免依赖
 * MySQL 版本相关的 {@code ON DUPLICATE KEY UPDATE} 方言；
 * 会话级并发由 {@code AiAgentService} 的应用层锁串行化。</p>
 */
@Mapper
public interface AiSessionMapper extends BaseMapper<AiSession> {

    /**
     * 覆盖会话快照（版本号自增）。
     *
     * @param session 会话快照（sessionId 必填）
     * @return 影响行数（0 表示会话不存在，需走 insert）
     */
    @Update("""
            UPDATE sm_ai_session SET
                patient_id        = #{s.patientId},
                doctor_id         = #{s.doctorId},
                role              = #{s.role},
                current_stage     = #{s.currentStage},
                assistant_session = #{s.assistantSession},
                state_json        = #{s.stateJson},
                last_content      = #{s.lastContent},
                last_time         = #{s.lastTime},
                version           = version + 1,
                updated_at        = NOW(3)
            WHERE session_id = #{s.sessionId}
            """)
    int updateSnapshot(@Param("s") AiSession session);

    /**
     * 按患者列出会话（按最后活动时间倒序）。
     *
     * @param patientId 患者 ID
     * @return 会话快照列表（含 state_json，调用方按需过滤）
     */
    @Select("""
            SELECT * FROM sm_ai_session
            WHERE patient_id = #{patientId}
            ORDER BY last_time DESC
            """)
    List<AiSession> selectByPatientId(@Param("patientId") Long patientId);
}
