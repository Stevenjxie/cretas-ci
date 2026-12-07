package com.cretas.aims.repository;

import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.enums.NotificationType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.domain.EntityScan;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * B008-NOTIFY-1207 M1: 工厂用户不传 userId 时落到本人范围, 通知中心的类型 / 已读筛选必须在
 * 「本人 + 广播 + 本人角色」范围内生效: 别人的私信、别的角色的通知、别的类型 / 已读状态都不返回。
 * 真实 JPA 上下文 (DataJpaTest + test profile), 不用 Mockito。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@EntityScan(basePackages = "com.cretas.aims.entity")
@EnableJpaRepositories(basePackages = "com.cretas.aims.repository")
@DisplayName("NotificationRepository — 本人范围内的类型 / 已读筛选")
class NotificationSelfScopeFilterRepositoryQueryValidationTest {

    private static final String F = "F-NSS-1";
    private static final String OTHER_F = "F-NSS-2";

    @Autowired
    private NotificationRepository repo;

    @jakarta.persistence.PersistenceContext
    private jakarta.persistence.EntityManager em;

    private Long me;
    private Long other;

    private void factory(String id) {
        var f = new com.cretas.aims.entity.Factory();
        f.setId(id);
        f.setName(id);
        em.persist(f);
    }

    private Long user(String name, String role) {
        var u = new com.cretas.aims.entity.User();
        u.setFactoryId(F);
        u.setUsername(name);
        u.setPasswordHash("unused");
        u.setIsActive(true);
        u.setRoleCode(role);
        em.persist(u);
        em.flush();
        return u.getId();
    }

    private void row(String factoryId, Long userId, String targetRole, NotificationType type, boolean read, String title) {
        repo.save(Notification.builder().factoryId(factoryId).userId(userId).targetRole(targetRole)
                .title(title).content("c").type(type).source("SYSTEM").isRead(read).build());
    }

    private void seed() {
        factory(F);
        factory(OTHER_F);
        me = user("nss-viewer", "viewer");
        other = user("nss-admin", "factory_super_admin");
        row(F, me, null, NotificationType.WARNING, false, "我的警告-未读");
        row(F, me, null, NotificationType.INFO, true, "我的信息-已读");
        row(F, other, null, NotificationType.WARNING, false, "别人的警告");
        row(F, other, null, NotificationType.INFO, true, "别人的信息-已读");
        row(F, null, null, NotificationType.WARNING, true, "广播警告-已读");
        row(F, null, null, NotificationType.INFO, false, "广播信息-未读");
        row(F, null, "VIEWER", NotificationType.WARNING, false, "我角色的警告");
        row(F, null, "factory_super_admin", NotificationType.WARNING, false, "别的角色的警告");
        row(OTHER_F, me, null, NotificationType.WARNING, false, "别厂同号的警告");
        em.flush();
    }

    private static Set<String> titles(List<Notification> rows) {
        return rows.stream().map(Notification::getTitle).collect(Collectors.toSet());
    }

    @Test
    @DisplayName("type=WARNING 只返回本人可见范围内的 WARNING")
    void typeFilterStaysInsideOwnScope() {
        seed();
        var rows = repo.findForUserByType(F, me, "viewer", NotificationType.WARNING,
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "createdAt"))).getContent();
        assertEquals(Set.of("我的警告-未读", "广播警告-已读", "我角色的警告"), titles(rows));
        assertEquals(3, rows.size());

        var info = repo.findForUserByType(F, me, "viewer", NotificationType.INFO, PageRequest.of(0, 20)).getContent();
        assertEquals(Set.of("我的信息-已读", "广播信息-未读"), titles(info));
    }

    @Test
    @DisplayName("isRead 筛选只返回本人可见范围内对应已读状态的通知")
    void isReadFilterStaysInsideOwnScope() {
        seed();
        var unread = repo.findForUserByIsRead(F, me, "viewer", false,
                PageRequest.of(0, 20, Sort.by(Sort.Direction.DESC, "createdAt"))).getContent();
        assertEquals(Set.of("我的警告-未读", "广播信息-未读", "我角色的警告"), titles(unread));

        var read = repo.findForUserByIsRead(F, me, "viewer", true, PageRequest.of(0, 20)).getContent();
        assertEquals(Set.of("我的信息-已读", "广播警告-已读"), titles(read));
    }

    @Test
    @DisplayName("对照: 不筛选时本人范围共 5 条, 筛选结果是它的子集")
    void unfilteredOwnScopeBaseline() {
        seed();
        var all = repo.findForUserUnreadFirst(F, me, "viewer", PageRequest.of(0, 20)).getContent();
        assertEquals(Set.of("我的警告-未读", "我的信息-已读", "广播警告-已读", "广播信息-未读", "我角色的警告"), titles(all));
    }
}
