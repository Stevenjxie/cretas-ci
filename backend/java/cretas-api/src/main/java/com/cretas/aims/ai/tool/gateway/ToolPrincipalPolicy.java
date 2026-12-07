package com.cretas.aims.ai.tool.gateway;

import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.User;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.PlatformAdminRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.PermissionService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Reloads typed (B397) identity, tenant, business type, role, and permissions from current DB truth. */
@Component
@RequiredArgsConstructor
public class ToolPrincipalPolicy {

    private final UserRepository userRepository;
    private final FactoryRepository factoryRepository;
    private final PermissionService permissionService;

    /** Optional so existing narrow test wirings stay valid; absent means platform principals fail closed. */
    @Autowired(required = false)
    private PlatformAdminRepository platformAdminRepository;

    /**
     * B397: the asserted type decides which table names the principal. FACTORY_USER and
     * SYSTEM_RUN_AS are re-read only from {@code users} bound to the asserted factory;
     * PLATFORM_USER only from {@code platform_admins}. A platform id is never looked up in
     * {@code users}, so a same-numbered factory user can never stand in for it.
     */
    public Optional<RehydratedPrincipal> rehydrate(ExecutionPrincipal asserted) {
        if (asserted == null) {
            return Optional.empty();
        }
        if (asserted.principalType() == PrincipalType.PLATFORM_USER) {
            return rehydratePlatform(asserted);
        }
        if (!asserted.principalType().isFactoryUserBacked()) {
            return Optional.empty();
        }
        Long userId;
        try {
            userId = Long.valueOf(asserted.principalId());
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }

        try {
            Optional<User> userOptional = userRepository.findById(userId);
            if (userOptional.isEmpty()) {
                return Optional.empty();
            }
            User user = userOptional.get();
            if (!Boolean.TRUE.equals(user.getIsActive())
                    || !asserted.tenantId().equals(user.getFactoryId())) {
                return Optional.empty();
            }

            Optional<Factory> factoryOptional = factoryRepository.findById(user.getFactoryId());
            if (factoryOptional.isEmpty()) {
                return Optional.empty();
            }
            Factory factory = factoryOptional.get();
            if (!Boolean.TRUE.equals(factory.getIsActive()) || factory.getType() == null) {
                return Optional.empty();
            }
            String assertedBusinessType = asserted.businessType().trim().toUpperCase(Locale.ROOT);
            String currentBusinessType = factory.getType().name();
            if (!currentBusinessType.equals(assertedBusinessType)) {
                return Optional.empty();
            }
            String currentRole = user.getRoleCode();
            if (currentRole == null || currentRole.isBlank()) {
                return Optional.empty();
            }
            Map<String, String> currentLevels = permissionService.resolveModuleLevelsForAuthorization(user);
            if (currentLevels == null) {
                return Optional.empty();
            }
            Set<String> currentPermissions = moduleLevelPermissions(currentLevels);
            boolean canViewPrices = permissionService.hasPermission(
                    user, "procurement:price:view");
            ExecutionPrincipal current = new ExecutionPrincipal(
                    factory.getId(),
                    currentBusinessType,
                    user.getId().toString(),
                    asserted.principalType(),
                    Set.of(currentRole),
                    currentPermissions,
                    Set.of());

            Map<String, Object> context = new LinkedHashMap<>();
            context.put("factoryId", factory.getId());
            context.put("tenantId", factory.getId());
            context.put("businessType", currentBusinessType);
            context.put("principalType", asserted.principalType().name());
            context.put("userId", user.getId());
            context.put("userRole", currentRole);
            context.put("roleCode", currentRole);
            context.put("permissions", currentPermissions);
            context.put("canViewPrices", canViewPrices);
            // S5-12: 采购价按配置的 procurement 读权限判, 与上面的默认名单口径分开 (同 PriceFieldResponseAdvice)
            com.cretas.aims.security.PriceVisibility visibility =
                    new com.cretas.aims.security.PriceVisibility(permissionService);
            context.put("canViewPurchasePrices", visibility.canView(
                    user, com.cretas.aims.security.PriceSensitive.PURCHASE_PRICE));
            context.put("canViewPurchaseOrFinancePrices", visibility.canView(
                    user, com.cretas.aims.security.PriceSensitive.PURCHASE_OR_FINANCE));
            return Optional.of(new RehydratedPrincipal(current, Map.copyOf(context)));
        } catch (RuntimeException unavailableAuthorizationTruth) {
            return Optional.empty();
        }
    }

    /**
     * Platform principal: an active platform account whose current role may act on factory
     * endpoints ({@link AuthenticatedActor#FACTORY_BYPASS_PLATFORM_ROLES}), on an active target
     * factory. It receives read-level module permissions only and no {@code userId} in the tool
     * context (that key names a {@code users} row). Writes are refused separately by the gateway
     * until platform tool access is migrated; amounts stay visible to platform accounts (#2072).
     */
    private Optional<RehydratedPrincipal> rehydratePlatform(ExecutionPrincipal asserted) {
        if (platformAdminRepository == null) {
            return Optional.empty();
        }
        Long platformId;
        try {
            platformId = Long.valueOf(asserted.principalId());
        } catch (NumberFormatException ignored) {
            return Optional.empty();
        }
        try {
            Optional<PlatformAdmin> adminOptional = platformAdminRepository.findById(platformId);
            if (adminOptional.isEmpty()) {
                return Optional.empty();
            }
            PlatformAdmin admin = adminOptional.get();
            if (!admin.isActive() || admin.getPlatformRole() == null) {
                return Optional.empty();
            }
            String currentRole = admin.getPlatformRole().name().toLowerCase(Locale.ROOT);
            if (!AuthenticatedActor.FACTORY_BYPASS_PLATFORM_ROLES.contains(currentRole)) {
                return Optional.empty();
            }
            Optional<Factory> factoryOptional = factoryRepository.findById(asserted.tenantId());
            if (factoryOptional.isEmpty()) {
                return Optional.empty();
            }
            Factory factory = factoryOptional.get();
            if (!Boolean.TRUE.equals(factory.getIsActive()) || factory.getType() == null) {
                return Optional.empty();
            }
            String currentBusinessType = factory.getType().name();
            if (!currentBusinessType.equals(asserted.businessType().trim().toUpperCase(Locale.ROOT))) {
                return Optional.empty();
            }
            Set<String> readPermissions = new LinkedHashSet<>();
            for (String module : permissionService.knownModuleAxis()) {
                if (module != null && !module.isBlank()) {
                    readPermissions.add(module + ":read");
                }
            }
            ExecutionPrincipal current = new ExecutionPrincipal(
                    factory.getId(),
                    currentBusinessType,
                    admin.getId().toString(),
                    PrincipalType.PLATFORM_USER,
                    Set.of(currentRole),
                    Set.copyOf(readPermissions),
                    Set.of());
            Map<String, Object> context = new LinkedHashMap<>();
            context.put("factoryId", factory.getId());
            context.put("tenantId", factory.getId());
            context.put("businessType", currentBusinessType);
            context.put("principalType", PrincipalType.PLATFORM_USER.name());
            context.put("platformUserId", admin.getId());
            context.put("userRole", currentRole);
            context.put("roleCode", currentRole);
            context.put("permissions", current.permissions());
            context.put("canViewPrices", true);
            context.put("canViewPurchasePrices", true);
            context.put("canViewPurchaseOrFinancePrices", true);
            return Optional.of(new RehydratedPrincipal(current, Map.copyOf(context)));
        } catch (RuntimeException unavailableAuthorizationTruth) {
            return Optional.empty();
        }
    }

    public record RehydratedPrincipal(
            ExecutionPrincipal principal,
            Map<String, Object> executionContext) {
    }

    /**
     * PermissionService emits separate module:read and module:write codes. Runtime policies use
     * the historical module:read_write contract, so derive that composite only from matching,
     * current DB-backed halves. Roles and asserted command permissions never participate.
     */
    static Set<String> withReadWriteComposites(Set<String> currentPermissions) {
        Set<String> source = currentPermissions == null
                ? Set.of()
                : Set.copyOf(currentPermissions);
        Set<String> expanded = new LinkedHashSet<>(source);
        for (String permission : source) {
            if (permission.endsWith(":read")) {
                String module = permission.substring(0, permission.length() - ":read".length());
                if (!module.isBlank() && source.contains(module + ":write")) {
                    expanded.add(module + ":read_write");
                }
            }
        }
        return Set.copyOf(expanded);
    }

    /** Converts the canonical module-level snapshot into the legacy admission permission codes. */
    static Set<String> moduleLevelPermissions(Map<String, String> levels) {
        if (levels == null || levels.isEmpty()) {
            return Set.of();
        }
        Set<String> permissions = new LinkedHashSet<>();
        for (Map.Entry<String, String> entry : levels.entrySet()) {
            String module = entry.getKey();
            String level = entry.getValue();
            if (module == null || module.isBlank() || level == null) {
                continue;
            }
            String normalized = level.trim().toLowerCase(Locale.ROOT);
            if ("r".equals(normalized) || "rw".equals(normalized)) {
                permissions.add(module + ":read");
            }
            if ("w".equals(normalized) || "rw".equals(normalized)) {
                permissions.add(module + ":write");
            }
            if ("rw".equals(normalized)) {
                permissions.add(module + ":read_write");
            }
        }
        return Set.copyOf(permissions);
    }
}
