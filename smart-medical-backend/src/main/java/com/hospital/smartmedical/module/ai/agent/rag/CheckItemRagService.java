package com.hospital.smartmedical.module.ai.agent.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hospital.smartmedical.module.ai.agent.check.CheckItem;
import com.hospital.smartmedical.module.ai.agent.check.CheckItemEmbedding;
import com.hospital.smartmedical.module.ai.agent.check.CheckItemEmbeddingMapper;
import com.hospital.smartmedical.module.ai.agent.check.CheckItemMapper;
import dev.langchain4j.data.embedding.Embedding;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 检查项目知识库检索服务。
 *
 * <p>数据源为权威目录 sm_check_item（仅 ACTIVE）。每个项目由「项目名 + 别名 + 类别 +
 * 执行科室 + 适用场景」组成检索文本，交给与指南/科室库相同的向量模型生成向量，并缓存到
 * sm_check_item_embedding；重启时若模型名与文本 hash 未变，直接复用缓存向量，不重复调用
 * embedding 模型。</p>
 *
 * <p>检索采用“向量相似度 + 关键词/别名命中”的混合方式，返回 TopK 候选项目。该服务只负责
 * 召回候选；是否推荐、推荐哪几项仍由检查评估模型在候选内判断，并由后端目录校验与医生确认。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckItemRagService {

    /** 检索文本版本；修改拼接方式时递增，使旧缓存失效 */
    private static final String RETRIEVAL_VERSION = "v1";

    /** 默认返回候选数量上限 */
    private static final int DEFAULT_TOP_K = 20;

    /** 单次最多返回候选数量 */
    private static final int MAX_TOP_K = 50;

    private final CheckItemMapper checkItemMapper;
    private final CheckItemEmbeddingMapper embeddingMapper;
    private final DoctorRagService doctorRagService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 当前内存索引（与指南 RAG 一致，进程内检索；后续可迁移 Milvus） */
    private final CopyOnWriteArrayList<IndexedItem> index = new CopyOnWriteArrayList<>();

    /** 最近一次构建完成时间 */
    private volatile LocalDateTime lastBuiltAt;

    /** 当前向量模型名 */
    private volatile String embeddingModel;

    /**
     * 启动时构建检索索引；缓存命中则直接复用，不调用 embedding 模型。
     */
    @PostConstruct
    public void init() {
        rebuild();
    }

    /**
     * 全量重建索引。管理端修改检查项目后可调用（后续管理页接入）。
     */
    public synchronized void rebuild() {
        long start = System.currentTimeMillis();
        List<CheckItem> items = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE")
                .orderByAsc(CheckItem::getId));
        if (items.isEmpty()) {
            index.clear();
            lastBuiltAt = LocalDateTime.now();
            log.warn("[检查项目RAG] 检查目录为空，检索索引为空（禁止推荐检查）");
            return;
        }

        String modelName = doctorRagService.embeddingModelName();
        this.embeddingModel = modelName;
        Map<Long, CheckItemEmbedding> cache = new LinkedHashMap<>();
        for (CheckItemEmbedding row : embeddingMapper.selectList(null)) {
            cache.put(row.getItemId(), row);
        }

        int cacheHit = 0;
        int embedded = 0;
        int failed = 0;
        int keywordOnly = 0;
        List<IndexedItem> next = new ArrayList<>(items.size());
        Set<Long> activeIds = new LinkedHashSet<>();
        for (CheckItem item : items) {
            activeIds.add(item.getId());
            String retrievalText = buildRetrievalText(item);
            String textHash = sha256(RETRIEVAL_VERSION + "|" + retrievalText);
            CheckItemEmbedding cached = cache.get(item.getId());
            float[] vector = null;
            if (cached != null && modelName.equals(cached.getEmbeddingModel())
                    && textHash.equals(cached.getTextHash())) {
                vector = parseVector(cached.getEmbedding());
                if (vector != null) {
                    cacheHit++;
                }
            }
            if (vector == null) {
                try {
                    Embedding e = doctorRagService.embedText(retrievalText);
                    if (e != null && e.vector() != null && e.vector().length > 0) {
                        vector = e.vector();
                        embedded++;
                        saveEmbedding(item.getId(), cached, modelName, textHash, vector);
                    } else {
                        failed++;
                        keywordOnly++;
                    }
                } catch (Exception ex) {
                    failed++;
                    keywordOnly++;
                    log.warn("[检查项目RAG] 项目向量化失败，将仅支持关键词检索：itemId={}, name={}, msg={}",
                            item.getId(), item.getItemName(), ex.getMessage());
                }
            }
            next.add(new IndexedItem(
                    item.getId(), item.getItemName(), item.getCategory(), item.getExecRoom(),
                    item.getReferencePrice(), item.getScene(), item.getAliases(),
                    vector, buildStrongKeywords(item), buildSceneKeywords(item)));
        }
        index.clear();
        index.addAll(next);
        cleanupStaleCache(activeIds);
        lastBuiltAt = LocalDateTime.now();
        log.info("[检查项目RAG] 索引就绪：active={}, cacheHit={}, embedded={}, failed={}, keywordOnly={}, model={}, costMs={}",
                items.size(), cacheHit, embedded, failed, keywordOnly, modelName, System.currentTimeMillis() - start);
    }

    /**
     * 按查询检索候选检查项目。
     *
     * @param query 患者症状/指南术语等查询文本
     * @param topK  最多返回数量
     * @return 候选项目（按综合得分降序）；索引为空或查询为空时返回空列表
     */
    public List<ItemCandidate> search(String query, int topK) {
        return search(query, topK, 0.0d);
    }

    /**
     * 带最低得分的候选检索。
     *
     * @param query    查询文本
     * @param topK     最多返回数量
     * @param minScore 最低综合得分（含）
     * @return 候选项目列表
     */
    public List<ItemCandidate> search(String query, int topK, double minScore) {
        if (!StringUtils.hasText(query) || index.isEmpty() || topK <= 0) {
            return List.of();
        }
        int limit = Math.min(topK, MAX_TOP_K);
        String q = query.trim();
        float[] qv = embedQuery(q);
        List<ItemCandidate> scored = new ArrayList<>();
        for (IndexedItem item : index) {
            double vectorScore = 0.0d;
            if (qv != null && item.vector() != null) {
                vectorScore = clamp(cosine(qv, item.vector()));
            }
            KeywordResult kw = evaluateKeywords(q, item);
            double score;
            if (qv != null && item.vector() != null) {
                // 语义相似度为主，名称/别名/场景关键词语音命中作为加权 Boost
                score = 0.78d * vectorScore + 0.22d * kw.score();
            } else {
                // 向量模型不可用或该项目未成功向量化：降级为关键词检索
                score = kw.score();
            }
            if (score <= 0.0d || score < minScore) {
                continue;
            }
            scored.add(new ItemCandidate(item.itemId(), item.itemName(), item.category(),
                    item.execRoom(), item.referencePrice(), item.scene(), item.aliases(),
                    round4(score), round4(vectorScore), round4(kw.score()), kw.matchedKeywords()));
        }
        scored.sort(Comparator.comparingDouble(ItemCandidate::score).reversed()
                .thenComparing(ItemCandidate::itemId));
        return scored.size() > limit ? new ArrayList<>(scored.subList(0, limit)) : scored;
    }

    /**
     * 供医生端「手动补选」使用的 ACTIVE 检查项目列表（非候选检索）。
     *
     * <p>按项目名、别名、场景、类别、执行科室做关键词过滤；keyword 为空时返回全部
     * ACTIVE 项目。项目数据始终回表 sm_check_item，不使用内存索引中的旧快照。</p>
     */
    public List<CheckItem> listActiveCheckItems(String keyword) {
        List<CheckItem> items = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getStatus, "ACTIVE")
                .orderByAsc(CheckItem::getId));
        if (!StringUtils.hasText(keyword)) {
            return items;
        }
        String q = keyword.trim().toLowerCase(Locale.ROOT);
        return items.stream().filter(item -> {
            return containsIgnoreCase(item.getItemName(), q)
                    || containsIgnoreCase(item.getAliases(), q)
                    || containsIgnoreCase(item.getScene(), q)
                    || containsIgnoreCase(item.getCategory(), q)
                    || containsIgnoreCase(item.getExecRoom(), q);
        }).collect(Collectors.toList());
    }

    private boolean containsIgnoreCase(String value, String lowerKeyword) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerKeyword);
    }

    /**
     * 当前索引概览（供后续管理端/诊断接口使用）。
     */
    public IndexStatus status() {
        int vectorized = 0;
        for (IndexedItem item : index) {
            if (item.vector() != null && item.vector().length > 0) {
                vectorized++;
            }
        }
        return new IndexStatus(index.size(), vectorized, index.size() - vectorized,
                embeddingModel, lastBuiltAt);
    }

    // ===================== 索引构建 =====================

    private String buildRetrievalText(CheckItem item) {
        StringBuilder sb = new StringBuilder();
        sb.append("检查项目：").append(nullToEmpty(item.getItemName()));
        if (StringUtils.hasText(item.getAliases())) {
            sb.append("。别名：").append(item.getAliases());
        }
        if (StringUtils.hasText(item.getCategory())) {
            sb.append("。类别：").append(item.getCategory());
        }
        if (StringUtils.hasText(item.getExecRoom())) {
            sb.append("。执行科室：").append(item.getExecRoom());
        }
        if (StringUtils.hasText(item.getScene())) {
            sb.append("。适用场景：").append(item.getScene());
        }
        return sb.toString();
    }

    private Set<String> buildStrongKeywords(CheckItem item) {
        Set<String> keywords = new LinkedHashSet<>();
        addKeyword(keywords, item.getItemName());
        if (StringUtils.hasText(item.getAliases())) {
            for (String alias : item.getAliases().split("[,，、;；/|]")) {
                addKeyword(keywords, alias);
            }
        }
        return keywords;
    }

    private Set<String> buildSceneKeywords(CheckItem item) {
        Set<String> keywords = new LinkedHashSet<>();
        if (StringUtils.hasText(item.getScene())) {
            for (String part : item.getScene().split("[、，,；;。\\s]+")) {
                if (part != null && part.trim().length() >= 2) {
                    keywords.add(part.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return keywords;
    }

    private void addKeyword(Set<String> target, String keyword) {
        if (keyword == null) {
            return;
        }
        String k = keyword.trim().toLowerCase(Locale.ROOT);
        if (k.length() >= 2) {
            target.add(k);
        }
    }

    private void saveEmbedding(Long itemId, CheckItemEmbedding existing, String modelName,
                               String textHash, float[] vector) {
        try {
            CheckItemEmbedding row = new CheckItemEmbedding();
            row.setItemId(itemId);
            row.setEmbeddingModel(modelName);
            row.setTextHash(textHash);
            row.setEmbedding(objectMapper.writeValueAsString(vector));
            row.setDimension(vector.length);
            row.setUpdatedAt(LocalDateTime.now());
            if (existing == null) {
                embeddingMapper.insert(row);
            } else {
                embeddingMapper.updateById(row);
            }
        } catch (Exception ex) {
            log.warn("[检查项目RAG] 向量缓存写入失败（不影响本次内存检索）：itemId={}, msg={}", itemId, ex.getMessage());
        }
    }

    private void cleanupStaleCache(Set<Long> activeIds) {
        try {
            List<CheckItemEmbedding> stale = embeddingMapper.selectList(
                    new LambdaQueryWrapper<CheckItemEmbedding>().notIn(CheckItemEmbedding::getItemId, activeIds));
            for (CheckItemEmbedding row : stale) {
                embeddingMapper.deleteById(row.getItemId());
            }
            if (!stale.isEmpty()) {
                log.info("[检查项目RAG] 清理失效向量缓存 {} 条", stale.size());
            }
        } catch (Exception ex) {
            log.warn("[检查项目RAG] 清理失效缓存失败：{}", ex.getMessage());
        }
    }

    private float[] parseVector(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            float[] v = objectMapper.readValue(json, float[].class);
            return v != null && v.length > 0 ? v : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private float[] embedQuery(String query) {
        try {
            Embedding e = doctorRagService.embedText(query);
            return e == null ? null : e.vector();
        } catch (Exception ex) {
            log.warn("[检查项目RAG] 查询向量化失败，降级为关键词检索：{}", ex.getMessage());
            return null;
        }
    }

    // ===================== 关键词匹配 =====================

    private KeywordResult evaluateKeywords(String query, IndexedItem item) {
        String q = query.toLowerCase(Locale.ROOT);
        List<String> matched = new ArrayList<>();
        for (String kw : item.strongKeywords()) {
            if (q.contains(kw)) {
                matched.add(kw);
                if (matched.size() >= 6) {
                    break;
                }
            }
        }
        if (!matched.isEmpty()) {
            return new KeywordResult(1.0d, matched);
        }
        for (String kw : item.sceneKeywords()) {
            if (q.contains(kw)) {
                matched.add(kw);
                if (matched.size() >= 6) {
                    break;
                }
            }
        }
        return new KeywordResult(matched.isEmpty() ? 0.0d : 0.5d, matched);
    }

    // ===================== 数学/工具 =====================

    private double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0d;
        }
        double dot = 0.0d;
        double na = 0.0d;
        double nb = 0.0d;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            na += (double) a[i] * a[i];
            nb += (double) b[i] * b[i];
        }
        if (na <= 0.0d || nb <= 0.0d) {
            return 0.0d;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    private double clamp(double v) {
        return Math.max(0.0d, Math.min(1.0d, v));
    }

    private double round4(double v) {
        return Math.round(v * 10000.0d) / 10000.0d;
    }

    private String sha256(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception ex) {
            throw new IllegalStateException("检查项目检索文本 hash 计算失败", ex);
        }
    }

    private String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 内存索引项 */
    private record IndexedItem(Long itemId, String itemName, String category, String execRoom,
                               BigDecimal referencePrice, String scene, String aliases,
                               float[] vector, Set<String> strongKeywords, Set<String> sceneKeywords) {
    }

    /** 关键词匹配结果 */
    private record KeywordResult(double score, List<String> matchedKeywords) {
    }

    /** 检索返回的候选检查项目 */
    public record ItemCandidate(Long itemId, String itemName, String category, String execRoom,
                                BigDecimal referencePrice, String scene, String aliases,
                                double score, double vectorScore, double keywordScore,
                                List<String> matchedKeywords) {
    }

    /** 索引状态 */
    public record IndexStatus(int total, int vectorized, int keywordOnly,
                              String embeddingModel, LocalDateTime builtAt) {
    }
}
