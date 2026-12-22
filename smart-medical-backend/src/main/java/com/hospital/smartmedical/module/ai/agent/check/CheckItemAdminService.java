package com.hospital.smartmedical.module.ai.agent.check;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.hospital.smartmedical.common.exception.BizException;
import com.hospital.smartmedical.common.result.ErrorCode;
import com.hospital.smartmedical.module.ai.agent.rag.CheckItemRagService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * 管理端「检查项目知识库」维护服务。
 *
 * <p>权威数据仍是 sm_check_item；本服务只做项目维护与索引刷新：
 * 新增/编辑/启停后立即调用 CheckItemRagService.rebuild()，未变更项目复用
 * sm_check_item_embedding 缓存，变更项目重新向量化。项目不做物理删除，
 * 通过 ACTIVE/DISABLED 状态控制是否可被检索和开单，避免历史申请单/报告失去引用。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class CheckItemAdminService {

    private final CheckItemMapper checkItemMapper;
    private final CheckItemRagService checkItemRagService;

    /** 管理端列表：可按关键字（名称/别名/场景/类别/科室）与状态过滤。 */
    public List<CheckItem> list(String keyword, String status) {
        LambdaQueryWrapper<CheckItem> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(status)) {
            wrapper.eq(CheckItem::getStatus, status.trim().toUpperCase(Locale.ROOT));
        }
        if (StringUtils.hasText(keyword)) {
            String k = keyword.trim();
            wrapper.and(w -> w.like(CheckItem::getItemName, k)
                    .or().like(CheckItem::getAliases, k)
                    .or().like(CheckItem::getScene, k)
                    .or().like(CheckItem::getCategory, k)
                    .or().like(CheckItem::getExecRoom, k));
        }
        wrapper.orderByAsc(CheckItem::getId);
        return checkItemMapper.selectList(wrapper);
    }

    /** 新增检查项目，保存后刷新检索索引。 */
    public CheckItem create(CheckItem request) {
        CheckItem item = validateAndCopy(request, null);
        ensureNameUnique(item.getItemName(), null);
        item.setCreatedAt(LocalDateTime.now());
        item.setUpdatedAt(LocalDateTime.now());
        checkItemMapper.insert(item);
        checkItemRagService.rebuild();
        log.info("[检查项目知识库] 新增项目：id={}, name={}", item.getId(), item.getItemName());
        return checkItemMapper.selectById(item.getId());
    }

    /** 编辑检查项目，保存后刷新检索索引。 */
    public CheckItem update(Long id, CheckItem request) {
        CheckItem existing = checkItemMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "检查项目不存在");
        }
        CheckItem item = validateAndCopy(request, existing);
        ensureNameUnique(item.getItemName(), id);
        item.setUpdatedAt(LocalDateTime.now());
        checkItemMapper.updateById(item);
        checkItemRagService.rebuild();
        log.info("[检查项目知识库] 编辑项目：id={}, name={}, status={}", id, item.getItemName(), item.getStatus());
        return checkItemMapper.selectById(id);
    }

    /** 启用/停用检查项目；停用后不再被检索/开单，历史申请单保留。 */
    public CheckItem updateStatus(Long id, String status) {
        String normalized = status == null ? "" : status.trim().toUpperCase(Locale.ROOT);
        if (!"ACTIVE".equals(normalized) && !"DISABLED".equals(normalized)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "状态只能是 ACTIVE 或 DISABLED");
        }
        CheckItem existing = checkItemMapper.selectById(id);
        if (existing == null) {
            throw new BizException(ErrorCode.NOT_FOUND, "检查项目不存在");
        }
        CheckItem update = new CheckItem();
        update.setId(id);
        update.setStatus(normalized);
        update.setUpdatedAt(LocalDateTime.now());
        checkItemMapper.updateById(update);
        checkItemRagService.rebuild();
        log.info("[检查项目知识库] 状态变更：id={}, name={}, status={}", id, existing.getItemName(), normalized);
        return checkItemMapper.selectById(id);
    }

    /** 手动重建检索索引。 */
    public CheckItemRagService.IndexStatus rebuild() {
        checkItemRagService.rebuild();
        return checkItemRagService.status();
    }

    /** 当前索引状态。 */
    public CheckItemRagService.IndexStatus status() {
        return checkItemRagService.status();
    }

    /**
     * 校验并构造实体。update 时保留现有审计字段；create 时状态默认 ACTIVE。
     */
    private CheckItem validateAndCopy(CheckItem req, CheckItem existing) {
        if (req == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "请求体不能为空");
        }
        String name = trim(req.getItemName());
        if (!StringUtils.hasText(name)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "项目名称不能为空");
        }
        if (name.length() > 50) {
            throw new BizException(ErrorCode.PARAM_ERROR, "项目名称不能超过 50 个字符");
        }
        String category = trim(req.getCategory());
        if (!StringUtils.hasText(category)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "项目类别不能为空");
        }
        String execRoom = trim(req.getExecRoom());
        if (!StringUtils.hasText(execRoom)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "执行科室不能为空");
        }
        String scene = trim(req.getScene());
        if (!StringUtils.hasText(scene)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "适用场景不能为空");
        }
        if (scene.length() > 500) {
            throw new BizException(ErrorCode.PARAM_ERROR, "适用场景不能超过 500 个字符");
        }
        BigDecimal price = req.getReferencePrice();
        if (price == null) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参考价格不能为空");
        }
        if (price.compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException(ErrorCode.PARAM_ERROR, "参考价格不能为负数");
        }
        String aliases = trim(req.getAliases());
        if (aliases != null && aliases.length() > 500) {
            throw new BizException(ErrorCode.PARAM_ERROR, "别名不能超过 500 个字符");
        }
        String status = StringUtils.hasText(req.getStatus())
                ? req.getStatus().trim().toUpperCase(Locale.ROOT) : (existing == null ? "ACTIVE" : existing.getStatus());
        if (!"ACTIVE".equals(status) && !"DISABLED".equals(status)) {
            throw new BizException(ErrorCode.PARAM_ERROR, "状态只能是 ACTIVE 或 DISABLED");
        }
        CheckItem item = new CheckItem();
        if (existing != null) {
            item.setId(existing.getId());
            item.setCreatedAt(existing.getCreatedAt());
        }
        item.setItemName(name);
        item.setCategory(category);
        item.setExecRoom(execRoom);
        item.setScene(scene);
        item.setAliases(aliases);
        item.setReferencePrice(price);
        item.setStatus(status);
        return item;
    }

    private void ensureNameUnique(String name, Long excludeId) {
        List<CheckItem> duplicates = checkItemMapper.selectList(new LambdaQueryWrapper<CheckItem>()
                .eq(CheckItem::getItemName, name));
        for (CheckItem item : duplicates) {
            if (!Objects.equals(item.getId(), excludeId)) {
                throw new BizException(ErrorCode.PARAM_ERROR, "检查项目名称已存在：" + name);
            }
        }
    }

    private String trim(String s) {
        return s == null ? null : s.trim();
    }
}
