package com.cretas.aims.controller.platform;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.entity.permission.PlatformRolePermission;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.security.AuthenticatedActor;
import jakarta.servlet.http.HttpServletRequest;
import com.cretas.aims.service.permission.PlatformRolePermissionWriteService;
import com.cretas.aims.repository.permission.PlatformRolePermissionRepository;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Set;

/**
 * Layer 1 (Platform global default) permission matrix management API.
 *
 * See: docs/superpowers/specs/2026-04-18-permission-matrix-ai-driven-design.md §5.1.4
 */
/**
 * L1 API:
 * - GET /api/admin/role-permissions — any authenticated factory admin can read (to build matrix view)
 * - PUT /api/platform/role-permissions/{role}/{module} — platform_admin only (global edits)
 *
 * Split paths because JwtAuthInterceptor:
 *   /api/admin/** → any authenticated user
 *   /api/platform/** → only platform_admin role
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@Tag(name = "Platform Role Permissions", description = "L1 global permission matrix management")
public class PlatformRolePermissionController {

    private static final Set<String> ALLOWED_MODULES = Set.of(
        "dashboard","production","warehouse","quality","procurement","sales",
        "hr","equipment","finance","system","analytics","scheduling",
        "work_report","inventory","report","rd","production_report_correction",
        // 纪律排查 B1–B3/B11/B15 审批权限码 (Steve 2026-11-10): 各厂可改授给哪些岗位; 默认见 PermissionServiceImpl.APPROVAL_*
        "approval_report_reversal","approval_stocktake","approval_quality_disposition",
        "approval_price_adjustment","approval_refund","approval_bom_price_adjustment",
        // 2026-09-07 清单收敛刀 B (owner: 以 L1 模块码为准): prod L1 有 5 行 operations, 写白名单却没有它 ⇒
        // step-2 页面上 operations 列写不进去 (400 无效模块)。⚠️ 与 FactoryRoleModuleOverrideController 那份逐字相同, 闸钉着。
        "operations");
    private static final Set<String> ALLOWED_LEVELS = Set.of("rw","r","w","-");

    public static void assertModuleAllowed(String module) {
        if (!ALLOWED_MODULES.contains(module)) {
            throw new IllegalArgumentException("无效模块: " + module + ". 允许: " + ALLOWED_MODULES);
        }
    }

    private final PlatformRolePermissionRepository repo;
    /** step-2: L1 的唯一写入口 (校验 / 守卫 / 审计 / 缓存失效都在它里面). */
    private final PlatformRolePermissionWriteService writeService;
    private final PlatformAdminRepository platformAdmins;

    @GetMapping("/api/admin/role-permissions")
    @Operation(summary = "获取全平台 role × module 权限矩阵 (L1) — 所有认证用户可读")
    public ApiResponse<List<PlatformRolePermission>> getAll() {
        return ApiResponse.success(repo.findByDeletedAtIsNull());
    }

    @PutMapping("/api/platform/role-permissions/{role}/{module}")
    @Operation(summary = "更新 L1 权限级别 (platform_admin only via path interceptor)")
    @RequirePermission({"system:read_write"})
    public ApiResponse<PlatformRolePermission> update(
            @PathVariable String role,
            @PathVariable String module,
            @RequestParam String level,
            @RequestHeader("Authorization") String authorization,
            HttpServletRequest request) {

        AuthenticatedActor principal = AuthenticatedActor.current(request)
                .filter(AuthenticatedActor::isPlatformAdmin)
                .orElseThrow(() -> new BusinessException(403, "无法确认平台操作人, 拒绝写入权限"));
        var admin = platformAdmins.findById(principal.id())
                .filter(a -> a.isActive() && a.getPlatformRole() != null)
                .orElseThrow(() -> new BusinessException(403, "无法确认平台操作人, 拒绝写入权限"));
        var currentActor = new AuthenticatedActor(principal.type(), principal.id(), principal.factoryId(),
                admin.getPlatformRole().name());
        if (!currentActor.hasFactoryBypass()) {
            throw new BusinessException(403, "平台账号当前角色无权修改权限");
        }
        // The audit table has no actor name/type columns; this endpoint has no user-supplied reason.
        // Persist the typed identity in its existing text field, within the same transaction.
        String name = admin.getRealName() == null || admin.getRealName().isBlank()
                ? admin.getUsername() : admin.getRealName();
        String auditIdentity = "PLATFORM_ADMIN:" + principal.id() + ":" + name;
        PlatformRolePermissionWriteService.WriteResult result =
                writeService.writePlatform(currentActor, role, module, level, auditIdentity);
        return ApiResponse.success(result.row());
    }

    private void validateModule(String module) {
        assertModuleAllowed(module);
    }

    private void validateLevel(String level) {
        if (!ALLOWED_LEVELS.contains(level)) {
            throw new IllegalArgumentException("无效权限级别: " + level + ". 允许: rw/r/w/-");
        }
    }
}
