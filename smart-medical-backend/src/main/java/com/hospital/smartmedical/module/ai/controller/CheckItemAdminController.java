package com.hospital.smartmedical.module.ai.controller;

import com.hospital.smartmedical.common.result.Result;
import com.hospital.smartmedical.module.ai.agent.check.CheckItem;
import com.hospital.smartmedical.module.ai.agent.check.CheckItemAdminService;
import com.hospital.smartmedical.module.ai.agent.rag.CheckItemRagService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * 管理端「检查项目知识库」接口（/admin/check-items）。
 *
 * <p>/admin/ 前缀由 AuthInterceptor 做管理员角色校验；本控制器只维护权威目录
 * sm_check_item，并在每次变更后刷新检查项目检索索引。项目不物理删除，通过
 * ACTIVE/DISABLED 启停。</p>
 */
@RestController
@RequestMapping("/admin/check-items")
@RequiredArgsConstructor
public class CheckItemAdminController {

    private final CheckItemAdminService checkItemAdminService;

    /** 检查项目列表；支持关键字和状态过滤（含停用项目，供管理端查看）。 */
    @GetMapping
    public Result<List<CheckItem>> list(@RequestParam(required = false) String keyword,
                                         @RequestParam(required = false) String status) {
        return Result.ok(checkItemAdminService.list(keyword, status));
    }

    /** 新增检查项目并刷新索引。 */
    @PostMapping
    public Result<CheckItem> create(@RequestBody CheckItem body) {
        return Result.ok(checkItemAdminService.create(body));
    }

    /** 编辑检查项目并刷新索引。 */
    @PutMapping("/{id}")
    public Result<CheckItem> update(@PathVariable Long id, @RequestBody CheckItem body) {
        return Result.ok(checkItemAdminService.update(id, body));
    }

    /** 启用/停用检查项目并刷新索引；请求体形如 {"status":"ACTIVE"}。 */
    @PatchMapping("/{id}/status")
    public Result<CheckItem> updateStatus(@PathVariable Long id, @RequestBody Map<String, String> body) {
        return Result.ok(checkItemAdminService.updateStatus(id, body == null ? null : body.get("status")));
    }

    /** 手动重建检查项目检索索引。 */
    @PostMapping("/rebuild")
    public Result<CheckItemRagService.IndexStatus> rebuild() {
        return Result.ok(checkItemAdminService.rebuild());
    }

    /** 当前索引状态。 */
    @GetMapping("/index-status")
    public Result<CheckItemRagService.IndexStatus> indexStatus() {
        return Result.ok(checkItemAdminService.status());
    }
}
