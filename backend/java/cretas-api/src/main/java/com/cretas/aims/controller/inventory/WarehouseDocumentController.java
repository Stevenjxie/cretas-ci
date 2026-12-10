package com.cretas.aims.controller.inventory;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.factory.FactoryWarehouseRepository;
import com.cretas.aims.security.ActorIdentityGuard;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.security.PriceFieldResponseAdvice;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.security.PriceVisibility;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery;
import com.cretas.aims.service.inventory.WarehouseDocumentQuery.DocumentPage;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/mobile/{factoryId}/inventory/documents")
@RequirePermission({"inventory:read"})
public class WarehouseDocumentController {
    private final WarehouseDocumentQuery query;
    private final FactoryWarehouseRepository warehouses;
    private final UserRepository users;
    private final PriceVisibility prices;

    @GetMapping
    public ApiResponse<DocumentPage> list(
            @PathVariable String factoryId,
            @RequestParam(required = false) String warehouseId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            HttpServletRequest request, HttpServletResponse response) {
        var actor = AuthenticatedActor.current(request)
                .orElseThrow(() -> new BusinessException(401, "无法获取已认证操作者"));
        String tenant = actor.factoryId();
        if (actor.isPlatformAdmin() || tenant == null || !tenant.equals(factoryId)) {
            throw new BusinessException(403, "只能查询本工厂单据");
        }
        if (request.getParameter("targetFactoryId") != null
                && !tenant.equals(request.getParameter("targetFactoryId"))) {
            throw new BusinessException(403, "只能查询本工厂单据");
        }
        if (warehouseId != null && warehouses.findByIdAndFactoryIdAndDeletedAtIsNull(warehouseId, tenant).isEmpty()) {
            throw new BusinessException(404, "本工厂仓库不存在");
        }
        if (page < 0 || size < 1 || size > 200 || (from != null && to != null && from.isAfter(to))) {
            throw new BusinessException(400, "日期范围或分页参数无效");
        }
        var user = ActorIdentityGuard.resolveFactoryUser(users, actor.id(), actor)
                .filter(u -> Boolean.TRUE.equals(u.getIsActive()) && u.getDeletedAt() == null
                        && actor.role() != null && actor.role().equalsIgnoreCase(u.getRoleCode()))
                .orElseThrow(() -> new BusinessException(403, "当前工厂账号不可用"));
        boolean inventoryPrice = prices.canView(user, PriceFieldResponseAdvice.PRICE_VIEW_PERMISSION);
        boolean purchasePrice = inventoryPrice && prices.canView(user, PriceSensitive.PURCHASE);
        response.setHeader("Cache-Control", "no-store");
        return ApiResponse.success(query.documents(tenant, warehouseId, from, to, page, size,
                inventoryPrice, purchasePrice));
    }
}
