package com.hospital.smartmedical.module.report.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

@Data
@TableName("sm_report")
public class Report implements Serializable {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long patientId;

    /** 关联在线问诊记录（检查闭环） */
    private Long consultId;

    /** 关联检查申请单（检查闭环） */
    private Long checkOrderId;

    /** 关联检查申请单项目明细（检查闭环，按项目跟踪报告） */
    private Long checkOrderItemId;

    private String reportType;

    private String imageUrl;

    private String imageMeta;

    /** AI 多模态解读文本（检查闭环） */
    private String analyzeText;

    /** 解读状态：UPLOADED=已上传 / ANALYZED=AI已解读 / SIGNED=医生确认 */
    private String analyzeStatus;

    private Long uploadedBy;

    private String status;

    private LocalDateTime createdAt;
}
