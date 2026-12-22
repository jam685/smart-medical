package com.hospital.smartmedical.module.ai.agent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.module.ai.agent.entity.AiSession;
import com.hospital.smartmedical.module.ai.agent.mapper.AiSessionMapper;
import com.hospital.smartmedical.module.ai.agent.state.ChatMessage;
import com.hospital.smartmedical.module.ai.agent.state.MedicalGraphState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * MySQL 版会话存储（{@code ai.state-store=mysql}，方案 B）。
 *
 * <p>核心变化：MySQL 的 {@code sm_ai_session} 是会话状态的<b>唯一事实源</b>，
 * Redis 降级为纯读缓存（Cache-Aside）。因此：</p>
 * <ul>
 *   <li>Redis 宕机只会导致读变慢（回源 MySQL），不会丢会话、不会出现"两边数据不一致"；</li>
 *   <li>写入失败会随外层事务整体回滚（快照与 sm_pre_consult 消息行同事务）；</li>
 *   <li>不再需要 {@link ResilientAiStateStore} 的熔断降级——降级退化为"缓存未命中"。</li>
 * </ul>
 *
 * <p>缓存故障隔离：连续失败后进入 30 秒冷却，冷却期内跳过缓存直接走 MySQL，
 * 避免每次请求都卡在 Redis 连接超时上。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "ai.state-store", havingValue = "mysql")
public class MysqlAiStateStore implements AiStateStore {

    /** 会话缓存 key 前缀（与旧 Redis 实现保持一致，便于回滚） */
    private static final String CACHE_PREFIX = "ai:session:";

    /**
     * 缓存 TTL：1 小时。
     *
     * <p>缩短 TTL 是 Cache-Aside 的兜底手段：afterCommit 删缓存能消除绝大部分脏缓存，
     * 但「读回填」与「写删缓存」之间仍有毫秒级竞态窗口（读线程先查到旧值、写线程后删缓存，
     * 读线程再把旧值回填），短 TTL 可限制极端情况下脏数据的存活时间。
     * MySQL 是唯一事实源，缓存过期只会多一次回源查询，不影响正确性。</p>
     */
    private static final Duration CACHE_TTL = Duration.ofHours(1);

    /** 缓存故障冷却时长（毫秒） */
    private static final long CACHE_COOLDOWN_MS = 30_000L;

    /** last_content 最大长度（与表字段一致） */
    private static final int MAX_LAST_CONTENT = 200;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final AiSessionMapper sessionMapper;
    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redisTemplate;

    /** 缓存冷却截止时间戳；0 表示缓存可用 */
    private volatile long cacheDownUntilMs = 0L;

    public MysqlAiStateStore(AiSessionMapper sessionMapper, ObjectMapper objectMapper,
                             StringRedisTemplate redisTemplate) {
        this.sessionMapper = sessionMapper;
        this.objectMapper = objectMapper;
        this.redisTemplate = redisTemplate;
    }

    /**
     * 读取会话状态：缓存优先，未命中回源 MySQL 并回填缓存。
     */
    @Override
    public Optional<MedicalGraphState> get(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        // 1) 读缓存
        String cached = cacheGet(sessionId);
        if (cached != null) {
            Optional<MedicalGraphState> parsed = deserialize(sessionId, cached);
            if (parsed.isPresent()) {
                return parsed;
            }
            // 缓存内容损坏：删除后回源，避免持续命中坏数据
            cacheEvict(sessionId);
        }
        // 2) 回源 MySQL（唯一事实源）
        AiSession row = sessionMapper.selectById(sessionId);
        if (row == null || row.getStateJson() == null || row.getStateJson().isBlank()) {
            return Optional.empty();
        }
        Optional<MedicalGraphState> parsed = deserialize(sessionId, row.getStateJson());
        parsed.ifPresent(g -> cachePut(sessionId, row.getStateJson()));
        return parsed;
    }

    /**
     * 保存会话状态：写 MySQL（参与外层事务），事务提交后失效缓存。
     */
    @Override
    public void save(String sessionId, MedicalGraphState state) {
        String json = serialize(sessionId, state);
        AiSession row = buildRow(sessionId, state, json);
        int updated = sessionMapper.updateSnapshot(row);
        if (updated == 0) {
            row.setVersion(0);
            try {
                sessionMapper.insert(row);
            } catch (DuplicateKeyException e) {
                // 并发插入竞争：对方已插入，退化为更新
                sessionMapper.updateSnapshot(row);
            }
        }
        evictCacheAfterCommit(sessionId);
    }

    /**
     * 删除会话：删 MySQL 后失效缓存。
     */
    @Override
    public void delete(String sessionId) {
        sessionMapper.deleteById(sessionId);
        evictCacheAfterCommit(sessionId);
    }

    /**
     * 按患者列出会话（MySQL 索引查询，按最后活动时间倒序）。
     */
    @Override
    public List<MedicalGraphState> listByPatient(Long patientId) {
        if (patientId == null) {
            return new ArrayList<>();
        }
        List<AiSession> rows = sessionMapper.selectByPatientId(patientId);
        List<MedicalGraphState> result = new ArrayList<>(rows.size());
        for (AiSession row : rows) {
            deserialize(row.getSessionId(), row.getStateJson()).ifPresent(result::add);
        }
        return result;
    }

    // ===================== 内部：快照 <-> 行 =====================

    /**
     * 组装落库行（列表展示字段与归属字段冗余存储，避免每次解析 JSON）。
     */
    private AiSession buildRow(String sessionId, MedicalGraphState state, String json) {
        AiSession row = new AiSession();
        row.setSessionId(sessionId);
        row.setPatientId(state.getPatientId());
        row.setDoctorId(state.getDoctorId());
        row.setRole(state.getRole() == null ? "PATIENT" : state.getRole().name());
        row.setCurrentStage(state.getCurrentStage() == null ? "PRE_CONSULT" : state.getCurrentStage().name());
        row.setAssistantSession(state.isAssistantSession());
        row.setStateJson(json);
        row.setLastContent(buildLastContent(state));
        row.setLastTime(buildLastTime(state));
        return row;
    }

    /**
     * 取最后一条消息摘要（图片消息显示为 [图片]）。
     */
    private String buildLastContent(MedicalGraphState state) {
        List<ChatMessage> history = state.getChatHistory();
        if (history == null || history.isEmpty()) {
            return "";
        }
        ChatMessage last = history.get(history.size() - 1);
        if (last == null) {
            return "";
        }
        String content = last.getContent();
        if (content == null || content.isBlank()) {
            return "IMAGE".equalsIgnoreCase(last.getMessageType()) ? "[图片]" : "";
        }
        return content.length() > MAX_LAST_CONTENT ? content.substring(0, MAX_LAST_CONTENT) : content;
    }

    /**
     * 取最后一条消息时间（解析失败时退化为当前时间）。
     */
    private LocalDateTime buildLastTime(MedicalGraphState state) {
        List<ChatMessage> history = state.getChatHistory();
        if (history == null || history.isEmpty()) {
            return LocalDateTime.now();
        }
        ChatMessage last = history.get(history.size() - 1);
        String at = last == null ? null : last.getCreatedAt();
        if (at == null || at.isBlank()) {
            return LocalDateTime.now();
        }
        try {
            return LocalDateTime.parse(at, TIME_FMT);
        } catch (Exception e) {
            return LocalDateTime.now();
        }
    }

    /**
     * 序列化会话状态（失败时抛异常：宁可让事务回滚，也不写入坏数据）。
     */
    private String serialize(String sessionId, MedicalGraphState state) {
        try {
            return objectMapper.writeValueAsString(state);
        } catch (Exception e) {
            throw new IllegalStateException("会话状态序列化失败：" + sessionId, e);
        }
    }

    /**
     * 反序列化会话状态（失败返回 empty，按"会话不存在"处理并记录错误）。
     */
    private Optional<MedicalGraphState> deserialize(String sessionId, String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.ofNullable(objectMapper.readValue(json, MedicalGraphState.class));
        } catch (Exception e) {
            log.error("会话快照反序列化失败 sessionId={}：{}", sessionId, e.getMessage());
            return Optional.empty();
        }
    }

    // ===================== 内部：缓存（全部容错，失败不影响正确性） =====================

    /**
     * 读缓存；缓存不可用或处于冷却期时返回 null（调用方回源 MySQL）。
     */
    private String cacheGet(String sessionId) {
        if (isCacheCoolingDown()) {
            return null;
        }
        try {
            return redisTemplate.opsForValue().get(CACHE_PREFIX + sessionId);
        } catch (Exception e) {
            markCacheDown("get", e);
            return null;
        }
    }

    /**
     * 回填缓存（失败仅记日志，不影响读结果）。
     */
    private void cachePut(String sessionId, String json) {
        if (isCacheCoolingDown()) {
            return;
        }
        try {
            redisTemplate.opsForValue().set(CACHE_PREFIX + sessionId, json, CACHE_TTL);
        } catch (Exception e) {
            markCacheDown("put", e);
        }
    }

    /**
     * 失效缓存（失败仅记日志；缓存有 TTL 兜底，最坏情况是短暂读到旧快照）。
     */
    private void cacheEvict(String sessionId) {
        if (isCacheCoolingDown()) {
            return;
        }
        try {
            redisTemplate.delete(CACHE_PREFIX + sessionId);
        } catch (Exception e) {
            markCacheDown("evict", e);
        }
    }

    /**
     * 事务提交后再失效缓存（Cache-Aside 的标准写法）。
     *
     * <p>为什么必须「提交后」而不是「写库前」：若在事务提交前就删缓存，并发读请求会因为
     * 读不到未提交的新数据而回源出<b>旧值</b>，并把它回填进缓存；等事务提交后，
     * 缓存里就留下了过期数据，且要等 TTL 过期才自愈。</p>
     *
     * <p>事务回滚时本方法注册的回调不会触发，缓存保持有效（因为数据本身也没变），
     * 这正好符合「缓存反映已提交数据」的语义。</p>
     */
    private void evictCacheAfterCommit(String sessionId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cacheEvict(sessionId);
                }
            });
        } else {
            cacheEvict(sessionId);
        }
    }

    private boolean isCacheCoolingDown() {
        return System.currentTimeMillis() < cacheDownUntilMs;
    }

    /**
     * 标记缓存故障并进入冷却期（避免每个请求都等 Redis 连接超时）。
     */
    private void markCacheDown(String op, Exception e) {
        boolean firstFailure = !isCacheCoolingDown();
        cacheDownUntilMs = System.currentTimeMillis() + CACHE_COOLDOWN_MS;
        if (firstFailure) {
            log.warn("会话缓存（Redis）不可用，{} 秒内跳过缓存直接读 MySQL：op={}，原因={}",
                    CACHE_COOLDOWN_MS / 1000, op, e.getMessage());
        } else {
            log.debug("会话缓存（Redis）仍不可用（op={}）：{}", op, e.getMessage());
        }
    }
}
