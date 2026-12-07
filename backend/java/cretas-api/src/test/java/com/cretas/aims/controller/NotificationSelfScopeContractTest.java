package com.cretas.aims.controller;

import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.NotificationType;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.TokenBlacklistService;
import com.cretas.aims.utils.JwtUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * B008-NOTIFY-1207: 线上 F006 查看者 (1561) 调 GET /notifications?userId=1309 拿到 f006_admin 的 90 条通知。
 * 工厂用户的通知范围必须取自登录身份: 别人的 userId 403, 不传只给本人, 单条操作不能动别人的通知;
 * 平台账号行为不变。
 */
class NotificationSelfScopeContractTest {

    private static final String F = "F006";
    private static final long VIEWER = 1561L;
    private static final long ADMIN = 1309L;
    private static final long FACTORY_ADMIN = 1600L;

    private NotificationRepository notifications;
    private UserRepository users;
    private MockMvc mvc;

    private final AuthenticatedActor viewer =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, VIEWER, F, "viewer");
    private final AuthenticatedActor factoryAdmin =
            new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, FACTORY_ADMIN, F, "factory_super_admin");
    private final AuthenticatedActor platform =
            new AuthenticatedActor(AuthenticatedActorType.PLATFORM_ADMIN, 7L, F, "platform_admin");

    private Notification own, adminOwn, broadcast, roleViewer, roleOther;

    private static Notification n(long id, Long userId, String targetRole) {
        Notification x = new Notification();
        x.setId(id);
        x.setFactoryId(F);
        x.setUserId(userId);
        x.setTargetRole(targetRole);
        x.setTitle("t" + id);
        x.setIsRead(false);
        return x;
    }

    private static User user(long id, String role) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(F);
        u.setIsActive(true);
        u.setRoleCode(role);
        return u;
    }

    @BeforeEach
    void setUp() {
        notifications = mock(NotificationRepository.class);
        users = mock(UserRepository.class);
        when(users.findByIdAndFactoryId(VIEWER, F)).thenReturn(Optional.of(user(VIEWER, "viewer")));
        when(users.findById(VIEWER)).thenReturn(Optional.of(user(VIEWER, "viewer")));
        when(users.findByIdAndFactoryId(FACTORY_ADMIN, F)).thenReturn(Optional.of(user(FACTORY_ADMIN, "factory_super_admin")));

        own = n(10L, VIEWER, null);
        adminOwn = n(20L, ADMIN, null);
        broadcast = n(30L, null, null);
        roleViewer = n(40L, null, "VIEWER");
        roleOther = n(50L, null, "factory_super_admin");
        for (Notification x : List.of(own, adminOwn, broadcast, roleViewer, roleOther)) {
            when(notifications.findByFactoryIdAndId(F, x.getId())).thenReturn(Optional.of(x));
        }
        when(notifications.save(any(Notification.class))).thenAnswer(inv -> inv.getArgument(0));
        when(notifications.findForUserUnreadFirst(eq(F), eq(VIEWER), eq("viewer"), any()))
                .thenReturn(new PageImpl<>(List.of(own, broadcast, roleViewer)));
        when(notifications.findForUserUnreadFirst(eq(F), eq(ADMIN), anyString(), any()))
                .thenReturn(new PageImpl<>(List.of(adminOwn, broadcast)));
        when(notifications.findByFactoryIdOrderByCreatedAtDesc(eq(F), any()))
                .thenReturn(new PageImpl<>(List.of(own, adminOwn, broadcast, roleViewer, roleOther)));
        when(notifications.countUnreadForUser(F, VIEWER, "viewer")).thenReturn(3L);
        when(notifications.countByFactoryIdAndIsReadFalse(F)).thenReturn(95L);

        mvc = MockMvcBuilders.standaloneSetup(new NotificationController(notifications, users))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, AuthenticatedActor a) {
        return b.requestAttr(AuthenticatedActor.REQUEST_ATTRIBUTE, a);
    }

    @Test
    void factoryUserPassingAnotherUsersIdIsForbiddenOnEveryUserScopedEndpoint() throws Exception {
        mvc.perform(as(get("/api/mobile/F006/notifications").param("userId", String.valueOf(ADMIN)), viewer))
                .andExpect(status().isForbidden());
        mvc.perform(as(get("/api/mobile/F006/notifications/unread-count").param("userId", String.valueOf(ADMIN)), viewer))
                .andExpect(status().isForbidden());
        mvc.perform(as(put("/api/mobile/F006/notifications/read-all").param("userId", String.valueOf(ADMIN)), viewer))
                .andExpect(status().isForbidden());

        verify(notifications, never()).findForUserUnreadFirst(anyString(), eq(ADMIN), anyString(), any());
        verify(notifications, never()).countUnreadForUser(anyString(), eq(ADMIN), anyString());
        verify(notifications, never()).markAllAsReadForUser(anyString(), anyLong(), anyString(), any());
        verify(notifications, never()).findByFactoryIdOrderByCreatedAtDesc(anyString(), any());
    }

    @Test
    void factoryUserReadsOwnAndBroadcastAndOmittedUserIdMeansSelfNotWholeFactory() throws Exception {
        mvc.perform(as(get("/api/mobile/F006/notifications").param("userId", String.valueOf(VIEWER)), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(3))
                .andExpect(jsonPath("$.data.content[0].id").value(10))
                .andExpect(jsonPath("$.data.content[1].id").value(30));

        // 不传 userId, 带 type / isRead (前端 NotificationCenter 的筛选) 都只能落到本人范围
        mvc.perform(as(get("/api/mobile/F006/notifications"), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(3))
                .andExpect(jsonPath("$.data.content[?(@.id == 20)]").isEmpty())
                .andExpect(jsonPath("$.data.content[?(@.id == 50)]").isEmpty());
        when(notifications.findForUserByType(eq(F), eq(VIEWER), eq("viewer"), eq(NotificationType.WARNING), any()))
                .thenReturn(new PageImpl<>(List.of(broadcast)));
        when(notifications.findForUserByIsRead(eq(F), eq(VIEWER), eq("viewer"), eq(false), any()))
                .thenReturn(new PageImpl<>(List.of(own, roleViewer)));
        mvc.perform(as(get("/api/mobile/F006/notifications").param("type", "WARNING"), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(1))
                .andExpect(jsonPath("$.data.content[0].id").value(30));
        mvc.perform(as(get("/api/mobile/F006/notifications").param("isRead", "false"), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content.length()").value(2))
                .andExpect(jsonPath("$.data.content[?(@.id == 20)]").isEmpty());
        verify(notifications).findForUserByType(eq(F), eq(VIEWER), eq("viewer"), eq(NotificationType.WARNING), any());
        verify(notifications).findForUserByIsRead(eq(F), eq(VIEWER), eq("viewer"), eq(false), any());
        mvc.perform(as(get("/api/mobile/F006/notifications/unread-count"), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.count").value(3));
        mvc.perform(as(get("/api/mobile/F006/notifications/recent"), viewer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[?(@.id == 20)]").isEmpty());

        verify(notifications, times(3)).findForUserUnreadFirst(eq(F), eq(VIEWER), eq("viewer"), any());
        verify(notifications).countUnreadForUser(F, VIEWER, "viewer");
        verify(notifications, never()).findByFactoryIdOrderByCreatedAtDesc(anyString(), any());
        verify(notifications, never()).findByFactoryIdAndTypeOrderByCreatedAtDesc(anyString(), any(), any());
        verify(notifications, never()).findByFactoryIdAndIsReadOrderByCreatedAtDesc(anyString(), any(), any());
        verify(notifications, never()).countByFactoryIdAndIsReadFalse(anyString());
        verify(notifications, never()).findTop10ByFactoryIdOrderByCreatedAtDesc(anyString());
    }

    @Test
    void detailAndMarkReadCannotTouchOtherUsersOrOtherRolesNotifications() throws Exception {
        mvc.perform(as(get("/api/mobile/F006/notifications/20"), viewer)).andExpect(status().isNotFound());
        mvc.perform(as(get("/api/mobile/F006/notifications/50"), viewer)).andExpect(status().isNotFound());
        mvc.perform(as(put("/api/mobile/F006/notifications/20/read"), viewer)).andExpect(status().isNotFound());
        mvc.perform(as(put("/api/mobile/F006/notifications/50/read"), viewer)).andExpect(status().isNotFound());
        verify(notifications, never()).save(any());

        mvc.perform(as(get("/api/mobile/F006/notifications/10"), viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(10));
        mvc.perform(as(get("/api/mobile/F006/notifications/30"), viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(30));
        mvc.perform(as(get("/api/mobile/F006/notifications/40"), viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(40));
        mvc.perform(as(put("/api/mobile/F006/notifications/10/read"), viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.isRead").value(true));
        verify(notifications).save(own);
    }

    @Test
    void markAllReadAndDeleteStayWithinTheCallersOwnScope() throws Exception {
        when(notifications.markAllAsReadForUser(eq(F), eq(VIEWER), eq("viewer"), any())).thenReturn(3);
        mvc.perform(as(put("/api/mobile/F006/notifications/mark-all-read"), viewer))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.updatedCount").value(3));
        mvc.perform(as(put("/api/mobile/F006/notifications/read-all").param("userId", String.valueOf(VIEWER)), viewer))
                .andExpect(status().isOk());
        verify(notifications, times(2)).markAllAsReadForUser(eq(F), eq(VIEWER), eq("viewer"), any());
        verify(notifications, never()).markAllAsRead(anyString(), any());

        // 工厂管理员也只能删自己可见的: 别人的私信 404, 自己角色的通知可删
        mvc.perform(as(delete("/api/mobile/F006/notifications/20"), factoryAdmin)).andExpect(status().isNotFound());
        verify(notifications, never()).delete(any(Notification.class));
        mvc.perform(as(delete("/api/mobile/F006/notifications/50"), factoryAdmin)).andExpect(status().isOk());
        verify(notifications).delete(roleOther);
    }

    @Test
    void platformAccountBehaviourUnchanged() throws Exception {
        mvc.perform(as(get("/api/mobile/F006/notifications"), platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content.length()").value(5));
        mvc.perform(as(get("/api/mobile/F006/notifications").param("userId", String.valueOf(ADMIN)), platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.content[0].id").value(20));
        mvc.perform(as(get("/api/mobile/F006/notifications/unread-count"), platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.count").value(95));
        mvc.perform(as(get("/api/mobile/F006/notifications/20"), platform))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value(20));
        mvc.perform(as(put("/api/mobile/F006/notifications/mark-all-read"), platform)).andExpect(status().isOk());
        mvc.perform(as(get("/api/mobile/F006/notifications").param("userId", String.valueOf(ADMIN))
                .param("type", "WARNING"), platform)).andExpect(status().isOk());
        verify(notifications, never()).findForUserByType(anyString(), anyLong(), anyString(), any(), any());
        verify(notifications).markAllAsRead(eq(F), any());
        verify(notifications, times(2)).findForUserUnreadFirst(eq(F), eq(ADMIN), eq(""), any());
    }

    @Test
    void factoryUserFromAnotherFactoryIsRejectedBeforeAnyLookup() throws Exception {
        var outsider = new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, VIEWER, "F999", "viewer");
        mvc.perform(as(get("/api/mobile/F006/notifications/20"), outsider)).andExpect(status().isForbidden());
        mvc.perform(as(get("/api/mobile/F006/notifications/999"), outsider)).andExpect(status().isForbidden());
        verify(notifications, never()).findByFactoryIdAndId(anyString(), anyLong());
    }

    @Test
    void missingActorIsRejected() throws Exception {
        mvc.perform(get("/api/mobile/F006/notifications")).andExpect(status().isForbidden());
        mvc.perform(get("/api/mobile/F006/notifications/10")).andExpect(status().isForbidden());
        verify(notifications, never()).findByFactoryIdOrderByCreatedAtDesc(anyString(), any());
    }

    /** 线上复现形态: 真实 JWT 经 JwtAuthInterceptor 写入主体, 查看者带 userId=1309 -> 403。 */
    @Test
    void realJwtViewerAskingForAdminNotificationsIsForbidden() throws Exception {
        var jwt = new JwtUtil();
        ReflectionTestUtils.setField(jwt, "secret", "nonproduction-notification-self-scope-secret-20261207");
        ReflectionTestUtils.setField(jwt, "expiration", 3600000L);
        var auth = new JwtAuthInterceptor();
        ReflectionTestUtils.setField(auth, "jwtUtil", jwt);
        ReflectionTestUtils.setField(auth, "userRepository", users);
        ReflectionTestUtils.setField(auth, "factoryRepository", mock(FactoryRepository.class));
        ReflectionTestUtils.setField(auth, "tokenBlacklistService", mock(TokenBlacklistService.class));
        var jwtMvc = MockMvcBuilders.standaloneSetup(new NotificationController(notifications, users))
                .setControllerAdvice(new GlobalExceptionHandler()).addInterceptors(auth).build();
        String token = jwt.generateToken(VIEWER, F, "viewer1561", "viewer");

        jwtMvc.perform(get("/api/mobile/F006/notifications").param("userId", String.valueOf(ADMIN))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
        jwtMvc.perform(get("/api/mobile/F006/notifications").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.content[?(@.id == 20)]").isEmpty());
        verify(notifications, never()).findForUserUnreadFirst(anyString(), eq(ADMIN), anyString(), any());
        verify(notifications, never()).findByFactoryIdOrderByCreatedAtDesc(anyString(), any());
    }
}
