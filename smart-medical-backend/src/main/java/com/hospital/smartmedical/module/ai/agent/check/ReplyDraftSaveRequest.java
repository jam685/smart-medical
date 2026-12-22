package com.hospital.smartmedical.module.ai.agent.check;

import lombok.Data;

/**
 * 保存医生编辑中的患者回复草稿请求。
 */
@Data
public class ReplyDraftSaveRequest {

    /** 医生当前编辑的草稿文本；空字符串表示清空草稿 */
    private String draft;
}
