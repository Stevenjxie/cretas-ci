package com.cretas.aims.service.notification;

import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.i18n.SupportedLocale;

/**
 * P1-5 通用通知服务 — 可扩展到钉钉/企业微信/email/RN push 等.
 *
 * <p>当前实现仅 log (LoggingNotificationServiceImpl), 未接真实通道.
 * 业务代码调用此 service 不需要关心具体渠道, 未来切换 impl 即可.
 */
public interface NotificationService {

    /**
     * 发送通知给特定角色 (工厂内广播给该角色所有人).
     *
     * @param factoryId 工厂ID
     * @param roleCode 角色代码 (e.g. WORKSHOP_SUPERVISOR / FACTORY_ADMIN)
     * @param title 通知标题 (短)
     * @param body 通知正文 (可长)
     */
    void notifyRole(String factoryId, String roleCode, String title, String body);

    /**
     * 发送通知给特定用户.
     */
    void notifyUser(String factoryId, Long userId, String title, String body);

    /**
     * 系统级广播 (所有用户, 谨慎使用).
     */
    void broadcastFactory(String factoryId, String title, String body);

    /**
     * 系统自拼通知（键 + 参数）：发送时按收件语言渲染后落库。
     * 默认实现只在没有语言解析能力的实现（测试替身）里用 zh-CN 渲染；
     * {@code DbNotificationServiceImpl} 覆盖为按收件语言渲染。
     */
    default void notifyRole(String factoryId, String roleCode, NotificationText text) {
        notifyRole(factoryId, roleCode, text.title(SupportedLocale.DEFAULT), text.body(SupportedLocale.DEFAULT));
    }

    default void notifyUser(String factoryId, Long userId, NotificationText text) {
        notifyUser(factoryId, userId, text.title(SupportedLocale.DEFAULT), text.body(SupportedLocale.DEFAULT));
    }

    default void broadcastFactory(String factoryId, NotificationText text) {
        broadcastFactory(factoryId, text.title(SupportedLocale.DEFAULT), text.body(SupportedLocale.DEFAULT));
    }

    /**
     * 当前 impl 是否真的能发短信 (凭证 + 签名 + 模板都配置完整).
     *
     * <p>{@code false} 时调用 {@link #notifyRole} / {@link #notifyUser} 仍会
     * 正常持久化站内通知, 只是不会真发短信 — 调用方 (如
     * {@code AlertEventNotificationListener}) 用此方法判断是否需要额外记一条
     * "短信网关未配置" 的 honest 审计日志, 而不是假装发送成功.
     *
     * <p>默认 {@code false} (logging-only impl). {@code AliyunSmsNotificationServiceImpl}
     * 覆盖为真实 smsEnabled 状态.
     *
     * @since 2026-07-11 (餐饮经营体检预警推送)
     */
    default boolean isSmsAvailable() {
        return false;
    }
}
