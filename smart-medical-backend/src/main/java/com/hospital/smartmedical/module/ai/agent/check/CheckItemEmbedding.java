package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 检查项目检索向量缓存（sm_check_item_embedding）。
 *
 * <p>按 item_id 缓存检查项目检索文本的向量；启动时若模型与文本 hash 一致则直接复用，
 * 避免每次重启重新调用 embedding 模型。项目检索文本只由项目名、别名、场景、类别、
 * 执行科室组成，数据变更后重新计算。</p>
 */
@Data
@TableName("sm_check_item_embedding")
public class CheckItemEmbedding implements Serializable {

    /** 检查项目 ID（sm_check_item.id），主键 */
    @TableId(type = IdType.INPUT)
    private Long itemId;

    /** 生成向量的模型名 */
    private String embeddingModel;

    /** 检索文本 SHA-256 */
    private String textHash;

    /** 向量 JSON 浮点数组 */
    private String embedding;

    /** 向量维度 */
    private Integer dimension;

    /** 更新时间 */
    private LocalDateTime updatedAt;
}
