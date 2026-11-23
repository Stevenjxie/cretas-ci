package com.cretas.aims.i18n;

import com.cretas.aims.service.notification.NotificationService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 测试里匹配「键 + 参数」形式的通知：按键匹配，或把它按 zh-CN 渲染后检查标题/正文
 * （中文文案与改前硬编码逐字一致，旧断言的文字原样保留）。
 */
public final class NotificationTexts {
    private NotificationTexts() {
    }

    public static NotificationText key(String key) {
        return argThat(t -> t != null && key.equals(t.key()));
    }

    /** 分别检查 zh-CN 标题和正文。 */
    public static NotificationText zhHas(String titleFragment, String... bodyFragments) {
        return argThat(t -> {
            if (t == null || !t.title("zh-CN").contains(titleFragment)) return false;
            if (bodyFragments.length == 0) return true;
            String body = t.body("zh-CN");
            for (String fragment : bodyFragments) {
                if (!body.contains(fragment)) return false;
            }
            return true;
        });
    }

    public static void verifyNoRoleNotification(NotificationService service) {
        verify(service, never()).notifyRole(any(), any(), any());
        verify(service, never()).notifyRole(any(), any(), any(), any());
    }

    public static void verifyNoUserNotification(NotificationService service) {
        verify(service, never()).notifyUser(any(), any(), any());
        verify(service, never()).notifyUser(any(), any(), any(), any());
    }
}
