package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 检查申请单实体（sm_check_order）。
 *
 * <p>按申请单维度闭环：PENDING_CONFIRM=AI 建议待医生签发 → ISSUED=已签发 →
 * DONE=报告已上传。itemIds 存 JSON 明细（itemId/itemName/price）；items 为按项目
 * 跟踪的明细（来自 sm_check_order_item），所有项目都有报告后申请单才 DONE。</p>
 */
@Data
@TableName("sm_check_order")
public class CheckOrder implements Serializable {

    /** 主键 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属在线问诊记录 */
    private Long consultId;

    /** 患者 ID */
    private Long patientId;

    /** 签发医生 ID */
    private Long doctorId;

    /** 检查项目明细 JSON：[{"itemId":1,"itemName":"血常规","price":25.00}] */
    private String itemIds;

    /** AI 建议理由（为什么查） */
    private String aiReason;

    /** 状态：PENDING_CONFIRM / ISSUED / DONE */
    private String status;

    /** 创建时间（AI 建议时间） */
    private LocalDateTime createdAt;

    /** 医生签发时间 */
    private LocalDateTime issuedAt;

    /** 报告上传完成时间 */
    private LocalDateTime doneAt;

    /** 按项目跟踪的检查项目明细（非表字段，查询时从 sm_check_order_item 填充） */
    @TableField(exist = false)
    private List<CheckOrderItem> items;
}
