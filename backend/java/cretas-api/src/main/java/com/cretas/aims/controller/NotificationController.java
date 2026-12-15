package com.cretas.aims.controller;

import com.cretas.aims.config.RequireRole;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.notification.CreateNotificationRequest;
import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.enums.NotificationType;
import com.cretas.aims.exception.AuthorizationException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.security.AmountTextMask;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import io.swagger.v3.oas.annotations.tags.Tag;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 通知管理控制器
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-12-26
 */
@RestController
@RequestMapping("/api/mobile/{factoryId}/notifications")
@Tag(name = "通知管理", description = "通知管理相关接口，包括通知列表查询、未读数量统计、最近通知获取、通知详情查看、已读标记（单条/全部）、通知创建和删除等功能")
public class NotificationController {

    private static final Logger log = LoggerFactory.getLogger(NotificationController.class);

    private final NotificationRepository notificationRepository;

    private final UserRepository userRepository;

    @org.springframework.beans.factory.annotation.Autowired
    private PriceVisibility priceVisibility;

    // Historical role broadcasts persisted no template key. Keep the original titles
    // even if translations change. Forwarding to the factory head only appended to the body.
    private static final java.util.Set<String> PURCHASE_APPROVAL_TITLES = java.util.Set.of(
            "采购单待审", "采购单待财审",
            "Purchase order awaiting approval", "Purchase order awaiting finance review",
            "Ordine di acquisto in attesa di approvazione", "Ordine di acquisto in attesa di revisione finanziaria");

    private static boolean purchaseApproval(Notification row) {
        return row.getType() == NotificationType.INFO && "SYSTEM".equals(row.getSource())
                && row.getTitle() != null && (PURCHASE_APPROVAL_TITLES.contains(row.getTitle())
                || row.getTitle().startsWith("通知文案暂不可用 [notification/purchase.pendingApproval.title]")
                || row.getTitle().startsWith("通知文案暂不可用 [notification/purchase.financeReview.title]"));
    }

    private List<Notification> forViewer(String factoryId, List<Notification> rows) {
        if (rows.stream().noneMatch(NotificationController::purchaseApproval)) return rows;
        var viewer = ActorIdentityGuard.resolveActingUser(userRepository, requireActor().id(), factoryId);
        if (priceVisibility != null && priceVisibility.canView(viewer.orElse(null), PriceSensitive.PURCHASE)) {
            return rows;
        }
        return rows.stream().map(row -> {
            if (!purchaseApproval(row)) return row;
            // Never mutate managed entities or copy lazy associations into the response.
            var copy = new Notification();
            org.springframework.beans.BeanUtils.copyProperties(row, copy, "user", "factory");
            // OutputMessages fallback dumps the raw argument list, including unlabeled totals.
            if (!PURCHASE_APPROVAL_TITLES.contains(row.getTitle())) {
                copy.setTitle("按权限不显示");
                copy.setContent("按权限不显示");
            } else {
                copy.setContent(AmountTextMask.maskPurchaseAmounts(row.getContent()));
            }
            return copy;
        }).toList();
    }

    public NotificationController(NotificationRepository notificationRepository,
                                  UserRepository userRepository) {
        this.notificationRepository = notificationRepository;
        this.userRepository = userRepository;
    }

    /**
     * 该用户在本工厂的角色码, 用来过滤「发给某个角色」的通知 (userId 为空且 targetRole 有值的行)。
     * 身份不匹配或账号不存在时隐藏角色定向通知，不能借用同号账号的角色。
     */
    private String roleCodeOf(String factoryId, Long userId) {
        var actor = com.cretas.aims.security.AuthenticatedActor.fromCurrentExecution().orElse(null);
        if (actor == null || actor.type() != com.cretas.aims.security.AuthenticatedActorType.FACTORY_USER
                || userId == null || !userId.equals(actor.id()) || factoryId == null
                || !factoryId.equals(actor.factoryId())) {
            return "";
        }
        return userRepository.findByIdAndFactoryId(userId, factoryId)
                .map(u -> u.getRoleCode() == null ? "" : u.getRoleCode())
                .orElse("");
    }

    /*
     * B008-NOTIFY-1207: 通知按「登录身份」取范围, 不信请求参数里的 userId。
     *   - 工厂用户 (FACTORY_USER): 只能读写本人的通知 + 本人能看的广播/角色通知。
     *     传别人的 userId -> 403; 不传 -> 本人; 详情/已读/删除别人的通知 -> 404 (不暴露是否存在)。
     *     「全部已读」(mark-all-read) 只作用于本人可见范围, 不再改全厂。
     *   - 平台账号 (PLATFORM_ADMIN, 能进到这里的只有带工厂旁路的平台角色): 行为不变,
     *     不传 userId 仍是全厂视图 (平台运维/排查用), 传 userId 时不借用工厂角色。
     *   - 没有认证主体: 拒绝 (生产上 JwtAuthInterceptor 必定写入主体, 缺失即异常)。
     * 跨厂由 JwtAuthInterceptor 拦, 这里对工厂用户再核一次 factoryId, 不放宽。
     */

    private static AuthenticatedActor requireActor() {
        return AuthenticatedActor.fromCurrentExecution()
                .orElseThrow(() -> new AuthorizationException("未识别登录身份，不能访问通知"));
    }

    private static boolean isFactoryUser(AuthenticatedActor actor) {
        return actor.type() == AuthenticatedActorType.FACTORY_USER;
    }

    /**
     * 解析本次请求可作用的 userId。工厂用户恒为本人 (传了别人的直接 403);
     * 平台账号原样返回请求值 (null = 全厂视图)。
     */
    private static Long resolveUserScope(String factoryId, Long requestedUserId) {
        AuthenticatedActor actor = requireActor();
        if (!isFactoryUser(actor)) {
            return requestedUserId;
        }
        if (factoryId == null || !factoryId.equals(actor.factoryId())) {
            throw new AuthorizationException("无权访问其他工厂的通知");
        }
        if (requestedUserId != null && !requestedUserId.equals(actor.id())) {
            throw new AuthorizationException("只能查看本人的通知");
        }
        return actor.id();
    }

    /**
     * 单条通知: 工厂用户只能动发给本人的, 或本人能看的广播/角色通知 (与 findForUserUnreadFirst 的条件一致)。
     * 看不到的一律按不存在处理。
     */
    private Notification loadVisibleNotification(String factoryId, Long id) {
        AuthenticatedActor actor = requireActor();
        // 工厂用户先核工厂 (resolveUserScope 对别厂直接 403), 再查库, 不给跨厂探测留 404/403 差异
        Long self = isFactoryUser(actor) ? resolveUserScope(factoryId, null) : null;
        Notification notification = notificationRepository.findByFactoryIdAndId(factoryId, id)
                .orElseThrow(() -> new ResourceNotFoundException("通知不存在: " + id));
        if (!isFactoryUser(actor)) {
            return notification;
        }
        if (!visibleToUser(notification, self, roleCodeOf(factoryId, self))) {
            throw new ResourceNotFoundException("通知不存在: " + id);
        }
        return notification;
    }

    private static boolean visibleToUser(Notification n, Long userId, String roleCode) {
        if (n.getUserId() != null) {
            return n.getUserId().equals(userId);
        }
        String target = n.getTargetRole();
        return target == null || target.equalsIgnoreCase(roleCode == null ? "" : roleCode);
    }

    /**
     * 获取通知列表
     * <p>When userId is supplied, returns notifications targeted at that user
     * plus broadcast notifications (userId=null), sorted unread-first.
     */
    @GetMapping
    @Operation(summary = "获取通知列表", description = "分页获取工厂的通知列表，支持按用户、通知类型和已读状态筛选。提供 userId 时返回该用户的通知+广播通知，未读优先排序")
    public ApiResponse<PageResponse<Notification>> getNotifications(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @RequestParam(required = false) @Parameter(description = "用户ID，提供时返回该用户+广播通知", example = "22") Long userId,
            @RequestParam(defaultValue = "1") @Parameter(description = "页码（1-based）", example = "1") Integer page,
            @RequestParam(defaultValue = "20") @Parameter(description = "每页大小", example = "20") Integer size,
            @RequestParam(required = false) @Parameter(description = "通知类型: INFO/WARNING/ERROR/SUCCESS", example = "INFO") NotificationType type,
            @RequestParam(required = false) @Parameter(description = "是否已读", example = "false") Boolean isRead) {

        log.debug("获取通知列表: factoryId={}, userId={}, page={}, size={}, type={}, isRead={}",
                  factoryId, userId, page, size, type, isRead);

        userId = resolveUserScope(factoryId, userId);
        Pageable pageable = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));

        Page<Notification> pageResult;
        boolean factoryScoped = isFactoryUser(requireActor());
        if (userId != null && factoryScoped && type != null) {
            // 工厂用户: 本人可见范围内再按类型筛 (NotificationCenter 的类型标签)
            pageResult = notificationRepository.findForUserByType(factoryId, userId, roleCodeOf(factoryId, userId), type, pageable);
        } else if (userId != null && factoryScoped && isRead != null) {
            pageResult = notificationRepository.findForUserByIsRead(factoryId, userId, roleCodeOf(factoryId, userId), isRead, pageable);
        } else if (userId != null) {
            // User-scoped: their own notifications + broadcasts, unread first (平台账号传 userId 时维持原行为)
            pageResult = notificationRepository.findForUserUnreadFirst(factoryId, userId, roleCodeOf(factoryId, userId), pageable);
        } else if (type != null) {
            pageResult = notificationRepository.findByFactoryIdAndTypeOrderByCreatedAtDesc(factoryId, type, pageable);
        } else if (isRead != null) {
            pageResult = notificationRepository.findByFactoryIdAndIsReadOrderByCreatedAtDesc(factoryId, isRead, pageable);
        } else {
            pageResult = notificationRepository.findByFactoryIdOrderByCreatedAtDesc(factoryId, pageable);
        }

        PageResponse<Notification> response = PageResponse.of(
                forViewer(factoryId, pageResult.getContent()),
                page,
                size,
                pageResult.getTotalElements()
        );

        return ApiResponse.success(response);
    }

    /**
     * 获取未读通知数量
     */
    @GetMapping("/unread-count")
    @Operation(summary = "获取未读通知数量", description = "获取未读通知总数。提供 userId 时返回该用户+广播通知的未读数")
    public ApiResponse<Map<String, Long>> getUnreadCount(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @RequestParam(required = false) @Parameter(description = "用户ID", example = "22") Long userId) {

        log.debug("获取未读通知数量: factoryId={}, userId={}", factoryId, userId);

        userId = resolveUserScope(factoryId, userId);
        long count;
        if (userId != null) {
            count = notificationRepository.countUnreadForUser(factoryId, userId, roleCodeOf(factoryId, userId));
        } else {
            count = notificationRepository.countByFactoryIdAndIsReadFalse(factoryId);
        }

        Map<String, Long> result = new HashMap<>();
        result.put("count", count);

        return ApiResponse.success(result);
    }

    /**
     * 获取最近通知
     */
    @GetMapping("/recent")
    @Operation(summary = "获取最近10条通知", description = "获取工厂最新的10条通知，用于快速预览通知消息，按创建时间倒序排列")
    public ApiResponse<List<Notification>> getRecentNotifications(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId) {

        log.debug("获取最近通知: factoryId={}", factoryId);

        Long self = resolveUserScope(factoryId, null);
        List<Notification> notifications = self != null
                ? notificationRepository.findForUserUnreadFirst(
                        factoryId, self, roleCodeOf(factoryId, self), PageRequest.of(0, 10)).getContent()
                : notificationRepository.findTop10ByFactoryIdOrderByCreatedAtDesc(factoryId);

        return ApiResponse.success(forViewer(factoryId, notifications));
    }

    /**
     * 获取单个通知详情
     */
    @GetMapping("/{id}")
    @Operation(summary = "获取通知详情", description = "根据通知ID获取单个通知的详细信息，包括标题、内容、类型、已读状态等")
    public ApiResponse<Notification> getNotificationById(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @PathVariable @Parameter(description = "通知ID", example = "1") Long id) {

        log.debug("获取通知详情: factoryId={}, id={}", factoryId, id);

        Notification notification = loadVisibleNotification(factoryId, id);

        return ApiResponse.success(forViewer(factoryId, List.of(notification)).get(0));
    }

    /**
     * 标记单个通知为已读
     */
    @PutMapping("/{id}/read")
    @Operation(summary = "标记通知为已读", description = "将指定通知标记为已读状态，同时记录阅读时间。如果通知已经是已读状态则不做处理")
    @Transactional
    public ApiResponse<Notification> markAsRead(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @PathVariable @Parameter(description = "通知ID", example = "1") Long id) {

        log.info("标记通知为已读: factoryId={}, id={}", factoryId, id);

        Notification notification = loadVisibleNotification(factoryId, id);

        if (!notification.getIsRead()) {
            notification.setIsRead(true);
            notification.setReadAt(LocalDateTime.now());
            notification = notificationRepository.save(notification);
        }

        return ApiResponse.success(notification);
    }

    /**
     * 标记所有通知为已读 (factory-wide)
     */
    @PutMapping("/mark-all-read")
    @Operation(summary = "标记所有通知为已读", description = "一键将工厂所有未读通知标记为已读状态，返回更新的通知数量")
    @Transactional
    public ApiResponse<Map<String, Integer>> markAllAsRead(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId) {

        log.info("标记所有通知为已读: factoryId={}", factoryId);

        Long self = resolveUserScope(factoryId, null);
        int count = self != null
                ? notificationRepository.markAllAsReadForUser(factoryId, self, roleCodeOf(factoryId, self), LocalDateTime.now())
                : notificationRepository.markAllAsRead(factoryId, LocalDateTime.now());

        Map<String, Integer> result = new HashMap<>();
        result.put("updatedCount", count);

        return ApiResponse.success(result);
    }

    /**
     * 标记用户的所有通知为已读 (含广播通知)
     */
    @PutMapping("/read-all")
    @Operation(summary = "标记用户所有通知为已读", description = "将指定用户的所有未读通知(含广播)标记为已读")
    @Transactional
    public ApiResponse<Map<String, Integer>> markAllAsReadForUser(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @RequestParam @Parameter(description = "用户ID", example = "22") Long userId) {

        log.info("标记用户所有通知为已读: factoryId={}, userId={}", factoryId, userId);

        userId = resolveUserScope(factoryId, userId);

        int count = notificationRepository.markAllAsReadForUser(factoryId, userId, roleCodeOf(factoryId, userId), LocalDateTime.now());

        Map<String, Integer> result = new HashMap<>();
        result.put("updatedCount", count);

        return ApiResponse.success(result);
    }

    /**
     * 创建通知（系统内部使用）
     *
     * Issue #718 (2026-05-17): @RequireRole added — prevent any auth user from
     * spamming notifications to all factory users. Comment said 系统内部使用 but
     * had zero gating. Restricted to factory_super_admin + permission_admin +
     * platform admins (system-level operations).
     */
    @PostMapping
    @RequireRole({"factory_super_admin", "permission_admin", "platform_admin", "super_admin"})
    @Operation(summary = "创建通知", description = "创建新的通知消息，系统内部使用。默认通知类型为INFO，默认未读状态")
    public ApiResponse<Notification> createNotification(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @Valid @RequestBody @Parameter(description = "通知信息，包含标题、内容、类型等")
                CreateNotificationRequest request) {

        log.info("创建通知: factoryId={}, title={}", factoryId, request.getTitle());

        Notification notification = toNotification(request);
        notification.setFactoryId(factoryId);
        // Apply service-owned defaults when caller omits (Rule 17.1: defaults live in
        // a single source-of-truth — this controller, NOT @Builder.Default leaking
        // through Jackson @NoArgsConstructor field initializers).
        if (notification.getType() == null) {
            notification.setType(NotificationType.INFO);
        }
        if (notification.getIsRead() == null) {
            notification.setIsRead(false);
        }

        Notification saved = notificationRepository.save(notification);

        return ApiResponse.success(saved);
    }

    // ===================================================================
    // Rule 17.1 — wire→entity mappers (Issue #384 batch 6 final).
    // Mapper deliberately does NOT replicate service-owned defaults:
    //   - factoryId from @PathVariable (set after mapping)
    //   - type default NotificationType.INFO (controller-owned)
    //   - isRead default false (controller-owned)
    //   - id, readAt, audit timestamps managed by JPA / BaseEntity
    // ===================================================================

    /**
     * Map {@link CreateNotificationRequest} → {@link Notification}.
     *
     * <p>Auto-managed by controller after mapping: {@code factoryId} (path var),
     * {@code type} INFO-fallback, {@code isRead} false-fallback. Auto-managed by
     * JPA / BaseEntity: {@code id}, {@code readAt}, {@code createdAt},
     * {@code updatedAt}, {@code deletedAt}.
     */
    private static Notification toNotification(CreateNotificationRequest r) {
        Notification n = new Notification();
        n.setUserId(r.getUserId());
        n.setTitle(r.getTitle());
        n.setContent(r.getContent());
        n.setType(r.getType());
        n.setIsRead(r.getIsRead());
        n.setTargetRole(r.getTargetRole());
        n.setSource(r.getSource());
        n.setSourceId(r.getSourceId());
        n.setActionUrl(r.getActionUrl());
        return n;
    }

    /**
     * 删除通知
     *
     * Issue #718 (2026-05-17): @RequireRole added — prevent any auth user from
     * permanently deleting factory notifications. Restricted to admin roles.
     */
    @DeleteMapping("/{id}")
    @RequireRole({"factory_super_admin", "permission_admin", "platform_admin", "super_admin"})
    @Operation(summary = "删除通知", description = "永久删除指定的通知记录，此操作不可逆")
    @Transactional
    public ApiResponse<Void> deleteNotification(
            @PathVariable @Parameter(description = "工厂ID", example = "F001") String factoryId,
            @PathVariable @Parameter(description = "通知ID", example = "1") Long id) {

        log.info("删除通知: factoryId={}, id={}", factoryId, id);

        Notification notification = loadVisibleNotification(factoryId, id);

        notificationRepository.delete(notification);

        return ApiResponse.success(null);
    }
}
