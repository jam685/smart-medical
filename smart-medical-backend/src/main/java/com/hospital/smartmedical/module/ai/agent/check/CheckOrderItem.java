package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 检查申请单项目明细（sm_check_order_item）。
 *
 * <p>一张申请单可包含多个检查项目，每个项目分别跟踪报告上传状态：
 * PENDING=待上传报告，REPORTED=已上传报告。所有项目都 REPORTED 后申请单才 DONE。</p>
 */
@Data
@TableName("sm_check_order_item")
public class CheckOrderItem implements Serializable {

    /** 项目状态：待上传报告 */
    public static final String STATUS_PENDING = "PENDING";
    /** 项目状态：已上传报告 */
    public static final String STATUS_REPORTED = "REPORTED";

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属检查申请单 */
    private Long orderId;

    /** 检查项目 ID（sm_check_item.id） */
    private Long itemId;

    /** 项目名称快照 */
    private String itemName;

    /** 类别快照 */
    private String category;

    /** 执行科室快照 */
    private String execRoom;

    /** 价格快照 */
    private BigDecimal price;

    /** PENDING / REPORTED */
    private String status;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;
}
