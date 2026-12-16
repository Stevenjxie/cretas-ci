package com.cretas.aims.security;

import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.enums.NotificationType;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.i18n.SupportedLocale;
import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Apply only to response values, never to the stored message or its lazy associations. */
public final class NotificationAmountMask {
    private NotificationAmountMask() {}

    // Stored titles are rendered in the recipient's language, independent of the current request.
    private static final Set<String> SALES_TITLES = SupportedLocale.languages().stream()
            .map(lang -> NotificationText.of("return.priceDiff").title(lang))
            .collect(Collectors.toUnmodifiableSet());
    private static final List<Pattern> AR_AP_TITLES = SupportedLocale.languages().stream()
            .flatMap(lang -> Stream.of("arPosting.failed", "reminder.paymentDue", "invoiceChase", "invoiceChaseEscalated")
                    .map(key -> NotificationText.of(key, "{0}").title(lang)))
            .filter(title -> !fallback(title))
            .map(title -> Pattern.compile(Pattern.quote(title).replace("{0}", "\\E[\\p{L}\\p{N}._/-]+\\Q")))
            .toList();

    static String permissionFor(String title) {
        if (title != null && SALES_TITLES.contains(title) && !fallback(title)) return PriceSensitive.SALES;
        if (title != null && AR_AP_TITLES.stream().anyMatch(pattern -> pattern.matcher(title).matches())) {
            return PriceSensitive.AR_AP_FINANCE;
        }
        // All other catalog entries and unknown historical rows retain the purchase-price gate.
        return PriceSensitive.PURCHASE;
    }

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
        var grants = new HashMap<String, Boolean>();
        return rows.stream().map(row -> {
            if (!systemInfo(row)) return row;
            String permission = permissionFor(row.getTitle());
            if (grants.computeIfAbsent(permission, spec ->
                    visibility != null && visibility.canView(viewer.orElse(null), spec))) return row;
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
            } else if (!PriceSensitive.PURCHASE.equals(permission)) {
                copy.setContent(AmountTextMask.maskNotificationAmounts(row.getContent()));
            } else {
                copy.setContent(AmountTextMask.maskCurrencyAmounts(row.getContent()));
            }
            return copy;
        }).toList();
    }
}
