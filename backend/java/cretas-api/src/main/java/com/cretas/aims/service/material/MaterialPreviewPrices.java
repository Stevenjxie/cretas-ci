package com.cretas.aims.service.material;

import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.security.PriceVisibility;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Resolve the authenticated tool actor in the target factory before projecting purchase costs. */
@Component
@RequiredArgsConstructor
public class MaterialPreviewPrices {
    private final UserRepository users;
    private final PriceVisibility visibility;

    public View forActor(String factoryId, Long actor) {
        return new View(actor != null && users.findByIdAndFactoryId(actor, factoryId)
                .map(visibility::canViewPurchasePrices).orElse(false));
    }

    public record View(boolean permitted) {
        public Object display(BigDecimal amount) {
            return permitted ? amount : "PRICE_MASKED";
        }
    }
}
