package com.hospital.smartmedical.module.ai.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 多模态视觉模型配置（读取 application.yml 的 ai.llm.vision.*）。
 *
 * <p>用于检查报告图片解读：qwen4-max（DashScope OpenAI 兼容接口），
 * 图片以 base64 data URI 发送（DashScope 无法访问本机 localhost 图片地址）。
 * API Key 密存于 ai-secret.yml，不提交版本库。</p>
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "ai.llm.vision")
public class VisionConfig {

    /** OpenAI 兼容接口地址（DashScope compatible-mode） */
    private String baseUrl;

    /** 视觉模型 API Key（来自 ai-secret.yml） */
    private String apiKey;

    /** 视觉模型名（qwen4-max） */
    private String model;

    /** 采样温度（报告解读用低温度减少幻觉） */
    private Double temperature = 0.3;

    /** 单次调用超时（秒），图片解读耗时较长 */
    private Integer timeoutSeconds = 90;
}
