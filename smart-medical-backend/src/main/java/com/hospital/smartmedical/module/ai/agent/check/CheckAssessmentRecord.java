package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 检查需求评估快照（sm_check_assessment）。
 *
 * <p>每次 assess 的结果都会落库；医生确认建议检查后，直接签发申请单并回写 issuedOrderId。
 * 后续“按项目报告 + 多轮检查”可在本表基础上继续扩展。</p>
 */
@Data
@TableName("sm_check_assessment")
public class CheckAssessmentRecord implements Serializable {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属在线问诊记录 */
    private Long consultId;

    /** 执行评估的接诊医生 */
    private Long doctorId;

    /** 评估阶段 */
    private String stage;

    /** 是否检索到达到阈值的临床指南片段 */
    private Boolean guidelineAvailable;

    /** 本次评估时最后一条患者消息 ID */
    private Long lastPatientMessageId;

    /** CheckAssessmentResult 完整 JSON 快照 */
    private String resultJson;

    /** 评估输入上下文签名（用于判断最新评估是否过期，见 CheckAssessmentSignature） */
    private String contextSignature;

    /** 医生编辑中的患者回复草稿；null=未编辑（使用 resultJson 中的模型草稿），空串=医生清空 */
    private String replyDraftText;

    /** 回复草稿最后保存时间 */
    private LocalDateTime replyDraftUpdatedAt;

    /** 医生确认后签发的申请单 ID（未签发为 null） */
    private Long issuedOrderId;

    /** 医生确认签发时间 */
    private LocalDateTime issuedAt;

    private LocalDateTime createdAt;
}
