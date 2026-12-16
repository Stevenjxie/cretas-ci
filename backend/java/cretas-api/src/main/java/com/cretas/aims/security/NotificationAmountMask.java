package com.cretas.aims.security;

import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.enums.NotificationType;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.i18n.SupportedLocale;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Apply only to response values, never to the stored message or its lazy associations. */
public final class NotificationAmountMask {
    private NotificationAmountMask() {}

    // Catalog matches only strengthen redaction. Every SYSTEM info body is checked.
    private static final Set<String> APPROVAL_TITLES = SupportedLocale.languages().stream()
            .flatMap(lang -> Stream.of("purchase.pendingApproval", "purchase.financeReview")
                    .map(key -> NotificationText.of(key).title(lang)))
            .collect(Collectors.toUnmodifiableSet());

    private static boolean fallback(String text) {
        return text != null && (text.startsWith("通知文案暂不可用")
                || text.startsWith("Notification text temporarily unavailable")
                || text.startsWith("Notification temporarily unavailable")
                || text.startsWith("Testo della notifica temporaneamente non disponibile")
                || text.startsWith("Notifica temporaneamente non disponibile")
                || text.contains("[notification/purchase."));
    }

    private static boolean systemInfo(Notification row) {
        return row.getType() == NotificationType.INFO && "SYSTEM".equals(row.getSource());
    }

    public static List<Notification> forViewer(String factoryId, List<Notification> rows,
                                                UserRepository users, PriceVisibility visibility) {
        if (rows.stream().noneMatch(NotificationAmountMask::systemInfo)) return rows;
        var viewer = AuthenticatedActor.fromCurrentExecution()
                .flatMap(actor -> ActorIdentityGuard.resolveActingUser(users, actor.id(), factoryId));
        if (visibility != null && visibility.canView(viewer.orElse(null), PriceSensitive.PURCHASE)) {
            return rows;
        }
        return rows.stream().map(row -> {
            if (!systemInfo(row)) return row;
            var copy = new Notification();
            org.springframework.beans.BeanUtils.copyProperties(row, copy, "user", "factory");
            // Variant titles and catalog fallbacks can include raw positional arguments.
            String title = row.getTitle();
            boolean approval = title != null && APPROVAL_TITLES.contains(title);
            boolean variant = title != null
                    && (title.contains("[notification/purchase.") || APPROVAL_TITLES.stream().anyMatch(title::startsWith));
            if (!approval && (variant || fallback(row.getContent()))) {
                copy.setTitle("按权限不显示");
                copy.setContent("按权限不显示");
            } else if (fallback(row.getContent())) {
                copy.setContent("按权限不显示");
            } else if (approval) {
                copy.setContent(AmountTextMask.maskPurchaseAmounts(row.getContent()));
            } else {
                copy.setContent(AmountTextMask.maskCurrencyAmounts(row.getContent()));
            }
            return copy;
        }).toList();
    }
}
