package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 检查项目字典实体（sm_check_item）。
 *
 * <p>结构化字典（MySQL 单轨，不向量化）：AI 检查建议时读表注入候选，
 * 从字典中选项目（防幻觉），选中后回表取检查室与参考价格。</p>
 */
@Data
@TableName("sm_check_item")
public class CheckItem implements Serializable {

    /** 主键 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 检查项目名（血常规/胸片/CT…） */
    private String itemName;

    /** 类别：检验 / 影像 / 功能检查 */
    private String category;

    /** 执行科室/检查室（检验科/放射科/功能检查科） */
    private String execRoom;

    /** 适用场景（AI 匹配检查项目的依据） */
    private String scene;

    /** 别名/同义词（英文逗号分隔，用于检查项目检索） */
    private String aliases;

    /** 参考价格（演示值） */
    private BigDecimal referencePrice;

    /** 状态：ACTIVE / DISABLED */
    private String status;

    /** 创建时间 */
    private LocalDateTime createdAt;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}
