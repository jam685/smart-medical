package com.hospital.smartmedical.module.payment.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 挂号支付单（sm_payment_order）。
 *
 * <p>一期为模拟支付：创建待支付挂号单时生成 UNPAID 支付单，患者在支付页点击确认支付后
 * 置为 PAID；15 分钟未支付由定时任务关闭并释放号源。</p>
 */
@Data
@TableName("sm_payment_order")
public class PaymentOrder implements Serializable {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 支付单号 */
    private String orderNo;

    /** 关联挂号单 ID */
    private Long appointmentId;

    /** 患者 ID */
    private Long patientId;

    /** 支付金额（元） */
    private Integer amount;

    /** UNPAID 待支付 / PAID 已支付 / CLOSED 已关闭 / REFUNDED 已退款 */
    private String status;

    /** 支付方式：MOCK 模拟支付 / TRANSFER 改约转入 */
    private String payMethod;

    /** 支付截止时间 */
    private LocalDateTime expiredAt;

    /** 支付完成时间 */
    private LocalDateTime paidAt;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
