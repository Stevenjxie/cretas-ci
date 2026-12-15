package com.cretas.aims.security;

import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.enums.NotificationType;
import com.cretas.aims.repository.UserRepository;
import java.util.List;

/** Apply only to response values, never to the stored message or its lazy associations. */
public final class NotificationAmountMask {
    private NotificationAmountMask() {}

    // Historical role broadcasts persisted no template key. Keep the original titles
    // even if translations change. Forwarding to the factory head only appended to the body.
    private static final java.util.Set<String> PURCHASE_APPROVAL_TITLES = java.util.Set.of(
            "采购单待审", "采购单待财审",
            "Purchase order awaiting approval", "Purchase order awaiting finance review",
            "Ordine di acquisto in attesa di approvazione", "Ordine di acquisto in attesa di revisione finanziaria");

    private static boolean fallback(String text) {
        return text != null && (text.startsWith("通知文案暂不可用")
                || text.startsWith("Notification text temporarily unavailable")
                || text.startsWith("Notification temporarily unavailable")
                || text.startsWith("Testo della notifica temporaneamente non disponibile")
                || text.startsWith("Notifica temporaneamente non disponibile")
                || text.contains("[notification/purchase."));
    }

    private static boolean purchaseApproval(Notification row) {
        if (row.getType() != NotificationType.INFO || !"SYSTEM".equals(row.getSource())) return false;
        String title = row.getTitle();
        String body = row.getContent();
        return (title != null && (PURCHASE_APPROVAL_TITLES.stream().anyMatch(title::startsWith)
                || title.contains("[notification/purchase.")))
                || fallback(body);
    }

    public static List<Notification> forViewer(String factoryId, List<Notification> rows,
                                                UserRepository users, PriceVisibility visibility) {
        if (rows.stream().noneMatch(NotificationAmountMask::purchaseApproval)) return rows;
        var viewer = AuthenticatedActor.fromCurrentExecution()
                .flatMap(actor -> ActorIdentityGuard.resolveActingUser(users, actor.id(), factoryId));
        if (visibility != null && visibility.canView(viewer.orElse(null), PriceSensitive.PURCHASE)) {
            return rows;
        }
        return rows.stream().map(row -> {
            if (!purchaseApproval(row)) return row;
            var copy = new Notification();
            org.springframework.beans.BeanUtils.copyProperties(row, copy, "user", "factory");
            // Variant titles and catalog fallbacks can include raw positional arguments.
            if (row.getTitle() == null || !PURCHASE_APPROVAL_TITLES.contains(row.getTitle())) {
                copy.setTitle("按权限不显示");
                copy.setContent("按权限不显示");
            } else if (fallback(row.getContent())) {
                copy.setContent("按权限不显示");
            } else {
                copy.setContent(AmountTextMask.maskPurchaseAmounts(row.getContent()));
            }
            return copy;
        }).toList();
    }
}
