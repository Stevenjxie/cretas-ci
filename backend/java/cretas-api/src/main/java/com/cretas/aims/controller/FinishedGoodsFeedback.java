package com.cretas.aims.controller;

import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.inventory.HeldBatchNotice;
import com.cretas.aims.entity.inventory.FinishedGoodsBatch;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.FinishedGoodsBatchRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.sales.HeldFinishedGoods;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;

/** Attach links only at the HTTP boundary, never to a stored settlement or a cached stock row. */
@RestControllerAdvice
@RequiredArgsConstructor
public class FinishedGoodsFeedback implements ResponseBodyAdvice<ApiResponse<?>> {
    private final FinishedGoodsBatchRepository batches;
    private final UserRepository users;
    private final PermissionService permissions;

    @Override
    public boolean supports(MethodParameter method, Class<? extends HttpMessageConverter<?>> converter) {
        return ApiResponse.class.isAssignableFrom(method.getParameterType())
                || "handleBusinessException".equals(method.getMethod() == null ? null : method.getMethod().getName());
    }

    @Override
    public ApiResponse<?> beforeBodyWrite(ApiResponse<?> body, MethodParameter method, MediaType type,
            Class<? extends HttpMessageConverter<?>> converter, ServerHttpRequest request, ServerHttpResponse response) {
        if (body == null) return null;
        var notices = body.getHeldBatches();
        if (notices == null || notices.isEmpty()) return body;
        var actor = AuthenticatedActor.fromCurrentRequest().orElse(null);
        if (actor == null) return body;
        boolean allowed = actor.isPlatformAdmin() ? actor.hasFactoryBypass()
                : actor.factoryId() != null && users.findByIdAndFactoryId(actor.id(), actor.factoryId())
                        .filter(u -> permissions.hasAnyPermission(u, "quality:read_write")).isPresent();
        if (allowed) body.setHeldBatches(notices.stream().map(this::withLink).toList());
        return body;
    }

    private HeldBatchNotice withLink(HeldBatchNotice row) {
        if (!FinishedGoodsBatch.Status.PENDING_INSPECTION.equals(row.status())) return row;
        String path = UriComponentsBuilder.fromPath("/quality/release").queryParam("batchId", "{id}")
                .encode().buildAndExpand(row.batchId()).toUriString();
        return new HeldBatchNotice(row.batchId(), row.batchNumber(), row.status(), row.quantity(), row.unit(),
                row.reason(), path);
    }

    public static <T> ApiResponse<T> stock(ApiResponse<T> response, List<FinishedGoodsBatch> rows) {
        if (rows != null) response.setHeldBatches(rows.stream().filter(HeldFinishedGoods::isHeld)
                .map(HeldFinishedGoods::notice).toList());
        return response;
    }

    public <T> ApiResponse<T> completed(ApiResponse<T> response, String factoryId, String planId) {
        var pending = batches.findByFactoryIdAndProductionPlanIdAndDeletedAtIsNull(factoryId, planId).stream()
                .filter(b -> FinishedGoodsBatch.Status.PENDING_INSPECTION.equals(b.getStatus()))
                .filter(b -> b.physicalBalance().signum() > 0).toList();
        if (!pending.isEmpty()) {
            stock(response, pending);
            response.setMessage(pending.stream().map(batch -> ErrorMessages.text("inventory.heldReceived",
                    "stock", HeldFinishedGoods.label(batch))).collect(java.util.stream.Collectors.joining(" ")));
        }
        return response;
    }
}
