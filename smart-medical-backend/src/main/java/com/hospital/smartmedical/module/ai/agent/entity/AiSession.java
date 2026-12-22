package com.hospital.smartmedical.module.ai.agent.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * AI 会话状态快照（sm_ai_session）。
 *
 * <p>方案 B 的核心表：{@code MedicalGraphState} 序列化为 {@code state_json} 落 MySQL，
 * 作为会话状态的<b>唯一事实源</b>；Redis 仅作为读缓存，缓存丢失可从本表重建。</p>
 *
 * <p>与旧架构的区别：旧架构 Redis 存唯一副本、MySQL sm_pre_consult 存消息行，
 * 两者跨存储双写无原子性；本表把"整包快照"与"消息行"放进同一个 MySQL 事务，
 * 从结构上消除不一致的可能。</p>
 */
@Data
@TableName("sm_ai_session")
public class AiSession implements Serializable {

    /** 会话 ID（ai_ / cs_ / ds_ 前缀） */
    @TableId(type = IdType.INPUT)
    private String sessionId;

    /** 患者 ID（医生会话为 null） */
    private Long patientId;

    /** 医生 ID（患者会话为 null） */
    private Long doctorId;

    /** 会话归属角色：PATIENT / DOCTOR */
    private String role;

    /** 当前阶段：PRE_CONSULT / DOCTOR_RECEIVE / FINISHED */
    private String currentStage;

    /** 是否数字医生小林会话（不进预问诊历史列表） */
    private Boolean assistantSession;

    /** MedicalGraphState 全量 JSON 快照 */
    private String stateJson;

    /** 最后一条消息摘要（列表页展示用，避免解析 JSON） */
    private String lastContent;

    /** 最后一条消息时间 */
    private LocalDateTime lastTime;

    /** 写入版本号（每次覆盖 +1，便于对账与排查并发） */
    private Integer version;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
