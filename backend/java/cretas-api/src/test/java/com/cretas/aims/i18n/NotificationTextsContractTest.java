package com.cretas.aims.i18n;

import com.cretas.aims.service.notification.NotificationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class NotificationTextsContractTest {
    @Test
    void titleAndBodyAssertionsRejectReversedFragments() {
        NotificationService service = mock(NotificationService.class);
        service.notifyRole("F-A", "finance_manager",
                NotificationText.of("return.priceDiff", "RO-17", "产品A"));

        verify(service).notifyRole(eq("F-A"), eq("finance_manager"),
                NotificationTexts.zhHas("销售退货按发货价冲减", "RO-17"));
        assertThatThrownBy(() -> verify(service).notifyRole(eq("F-A"), eq("finance_manager"),
                NotificationTexts.zhHas("RO-17", "销售退货按发货价冲减"))).isInstanceOf(AssertionError.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void noSendAssertionsRejectBothOverloads(boolean localized) {
        NotificationService roles = mock(NotificationService.class);
        NotificationService users = mock(NotificationService.class);
        NotificationTexts.verifyNoRoleNotification(roles);
        NotificationTexts.verifyNoUserNotification(users);
        if (localized) {
            NotificationText text = NotificationText.of("fmr.stuck", 1);
            roles.notifyRole("F-A", "finance_manager", text);
            users.notifyUser("F-A", 37L, text);
        } else {
            roles.notifyRole("F-A", "finance_manager", "标题", "正文");
            users.notifyUser("F-A", 37L, "标题", "正文");
        }
        assertThatThrownBy(() -> NotificationTexts.verifyNoRoleNotification(roles)).isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> NotificationTexts.verifyNoUserNotification(users)).isInstanceOf(AssertionError.class);
    }
}
