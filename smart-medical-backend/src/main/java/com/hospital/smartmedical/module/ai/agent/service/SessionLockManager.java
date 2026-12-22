package com.hospital.smartmedical.module.ai.agent.service;

import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 会话级锁管理器（分布式锁 + 本地锁降级）。
 *
 * <p><b>为什么需要分布式锁</b>：{@code AiAgentService} 的本地 {@link ReentrantLock} 只在单机内有效。
 * 多实例部署时，同一 sessionId 的两个请求可能落在不同实例上，本地锁形同虚设，
 * 会出现「读-改-写」互相覆盖（丢消息）。</p>
 *
 * <p><b>实现方式</b>：Redis {@code SET key value NX PX lease} + Lua 脚本比对 token 后删除。
 * 不引入 Redisson，避免新增依赖；租期 120 秒（远大于单轮对话耗时），
 * 暂不做自动续期（对话最长约 30 秒，租期有充足余量）。</p>
 *
 * <p><b>降级</b>：Redis 不可用时自动退回本地锁并进入 30 秒冷却，
 * 保证单实例仍能串行（多实例下退化为无分布式互斥，属于可用性优先的取舍）。</p>
 */
@Slf4j
@Component
public class SessionLockManager {

    /** 锁 key 前缀 */
    private static final String LOCK_PREFIX = "lock:session:";

    /** 锁租期：120 秒（覆盖最长单轮对话，避免业务未完成锁就过期） */
    private static final long LEASE_MS = 120_000L;

    /** 获取锁的重试间隔 */
    private static final long RETRY_INTERVAL_MS = 100L;

    /** Redis 故障冷却时长（毫秒） */
    private static final long COOLDOWN_MS = 30_000L;

    /**
     * 释放锁的 Lua 脚本：只有持有者（token 匹配）才能删除，避免误删他人锁。
     */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final StringRedisTemplate redisTemplate;

    /** 本地锁池（Redis 降级时使用） */
    private final ConcurrentHashMap<String, ReentrantLock> localLocks = new ConcurrentHashMap<>();

    /** 熔断截止时间戳；0 表示 Redis 可用 */
    private volatile long downUntilMs = 0L;

    public SessionLockManager(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    /**
     * 获取会话级排他锁。
     *
     * @param sessionId   会话 ID
     * @param waitSeconds 最长等待秒数，超时抛出 CONFLICT
     * @return 锁句柄（必须在 finally 中 close/release）
     */
    public LockHandle acquire(String sessionId, long waitSeconds) {
        if (isCoolingDown()) {
            return acquireLocal(sessionId, waitSeconds);
        }
        String key = LOCK_PREFIX + sessionId;
        String token = UUID.randomUUID().toString();
        long deadline = System.currentTimeMillis() + waitSeconds * 1000L;
        long sleepMs = RETRY_INTERVAL_MS;
        while (true) {
            try {
                Boolean ok = redisTemplate.opsForValue().setIfAbsent(key, token, Duration.ofMillis(LEASE_MS));
                if (Boolean.TRUE.equals(ok)) {
                    return new LockHandle(redisTemplate, key, token, null);
                }
            } catch (Exception e) {
                markDown(e);
                return acquireLocal(sessionId, waitSeconds);
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new BizException(ErrorCode.CONFLICT, "该会话正在处理中，请勿重复提交");
            }
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BizException(ErrorCode.CONFLICT, "会话处理被中断，请重试");
            }
        }
    }

    /**
     * 本地锁降级（Redis 不可用或冷却期内）。
     */
    private LockHandle acquireLocal(String sessionId, long waitSeconds) {
        ReentrantLock lock = localLocks.computeIfAbsent(sessionId, k -> new ReentrantLock());
        boolean locked;
        try {
            locked = lock.tryLock(waitSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BizException(ErrorCode.CONFLICT, "会话处理被中断，请重试");
        }
        if (!locked) {
            throw new BizException(ErrorCode.CONFLICT, "该会话正在处理中，请勿重复提交");
        }
        return new LockHandle(null, null, null, lock);
    }

    private boolean isCoolingDown() {
        return System.currentTimeMillis() < downUntilMs;
    }

    private void markDown(Exception e) {
        boolean first = !isCoolingDown();
        downUntilMs = System.currentTimeMillis() + COOLDOWN_MS;
        if (first) {
            log.warn("会话分布式锁（Redis）不可用，{} 秒内降级为本地锁（多实例互斥失效）：{}",
                    COOLDOWN_MS / 1000, e.getMessage());
        } else {
            log.debug("会话分布式锁（Redis）仍不可用：{}", e.getMessage());
        }
    }

    /**
     * 锁句柄：持 Redis 锁或本地锁，二者其一。
     */
    public static final class LockHandle {

        private final StringRedisTemplate redis;
        private final String key;
        private final String token;
        private final ReentrantLock local;

        private LockHandle(StringRedisTemplate redis, String key, String token, ReentrantLock local) {
            this.redis = redis;
            this.key = key;
            this.token = token;
            this.local = local;
        }

        /**
         * 释放锁：Redis 锁走 Lua 比对 token 后删除；本地锁直接 unlock。
         */
        public void release() {
            if (local != null) {
                local.unlock();
                return;
            }
            try {
                redis.execute(RELEASE_SCRIPT, List.of(key), token);
            } catch (Exception e) {
                // 释放失败不抛异常：租期到期后会自动清除，业务结果已落库
                log.warn("会话分布式锁释放失败（将等待租期自动过期）：key={}，原因={}", key, e.getMessage());
            }
        }

        /**
         * 支持 try-with-resources。
         */
        public void close() {
            release();
        }
    }
}
