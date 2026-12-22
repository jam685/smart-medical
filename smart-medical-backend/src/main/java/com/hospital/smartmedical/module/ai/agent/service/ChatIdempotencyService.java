package com.hospital.smartmedical.module.ai.agent.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * AI 对话幂等服务（第一道防线）。
 *
 * <p>基于客户端传来的 {@code requestId} 做请求级去重：</p>
 * <ul>
 *   <li>命中：直接回放上次的响应体，不再执行图流转与 LLM 调用；</li>
 *   <li>未命中：请求正常执行，成功后把响应体写入缓存（10 分钟 TTL）。</li>
 * </ul>
 *
 * <p>与数据库层的 {@code uk_session_request_sender} 唯一索引形成双层保护：
 * Redis 负责"快速返回原响应"，MySQL 负责"绝不重复落库"。
 * Redis 不可用时本服务自动降级为"无幂等"（宁可重复，不可不可用）。</p>
 *
 * <p><b>为什么必须由客户端生成 requestId</b>：服务端生成的话，每次重试都是新 ID，
 * 幂等就失效了。前端需保证「同一次用户点击」的重试复用同一个 requestId。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatIdempotencyService {

    /** 幂等键前缀 */
    private static final String KEY_PREFIX = "ai:idem:";

    /** 幂等窗口：10 分钟（覆盖网络重试与用户手抖连点的合理范围） */
    private static final Duration TTL = Duration.ofMinutes(10);

    /** Redis 故障冷却时长（毫秒） */
    private static final long COOLDOWN_MS = 30_000L;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    /** 熔断截止时间戳；0 表示可用 */
    private volatile long downUntilMs = 0L;

    /**
     * 查询该请求是否已处理过。
     *
     * @param sessionId 会话 ID（可为空：新会话时按 requestId 单独去重）
     * @param requestId 客户端幂等键
     * @return 上次的响应体；未命中/降级/参数缺失时返回 empty
     */
    public Optional<Map<String, Object>> findResponse(String sessionId, String requestId) {
        if (requestId == null || requestId.isBlank() || isCoolingDown()) {
            return Optional.empty();
        }
        try {
            String json = redisTemplate.opsForValue().get(key(sessionId, requestId));
            if (json == null || json.isBlank()) {
                return Optional.empty();
            }
            Map<String, Object> cached = objectMapper.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {
            });
            return Optional.ofNullable(cached);
        } catch (Exception e) {
            markDown("get", e);
            return Optional.empty();
        }
    }

    /**
     * 保存本次响应（供重试时回放）。
     *
     * @param sessionId 会话 ID（可为空）
     * @param requestId 客户端幂等键
     * @param response  响应体
     */
    public void saveResponse(String sessionId, String requestId, Map<String, Object> response) {
        if (requestId == null || requestId.isBlank() || response == null || isCoolingDown()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(key(sessionId, requestId), objectMapper.writeValueAsString(response), TTL);
        } catch (Exception e) {
            markDown("set", e);
        }
    }

    /**
     * 幂等键：sessionId 为空时退化为仅按 requestId 去重（新会话场景）。
     */
    private String key(String sessionId, String requestId) {
        return KEY_PREFIX + (sessionId == null || sessionId.isBlank() ? "_" : sessionId) + ":" + requestId;
    }

    private boolean isCoolingDown() {
        return System.currentTimeMillis() < downUntilMs;
    }

    private void markDown(String op, Exception e) {
        boolean first = !isCoolingDown();
        downUntilMs = System.currentTimeMillis() + COOLDOWN_MS;
        if (first) {
            log.warn("对话幂等缓存（Redis）不可用，{} 秒内降级为无幂等：op={}，原因={}",
                    COOLDOWN_MS / 1000, op, e.getMessage());
        } else {
            log.debug("对话幂等缓存（Redis）仍不可用（op={}）：{}", op, e.getMessage());
        }
    }
}
