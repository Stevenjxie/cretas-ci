package com.cretas.aims.controller.finance;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.security.RowScopeSupported;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.finance.ArPostingPendingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.constraints.NotBlank;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.beans.BeanUtils;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 发货应收挂账失败的待补账记录 —— 只读。补账动作本期未做。 */
@RestController
@RequestMapping("/api/mobile/{factoryId}/finance/ar-posting-pending")
@RequiredArgsConstructor
@Tag(name = "待补账记录", description = "发货成功但应收自动挂账失败的记录(只读)")
@RequirePermission({"finance:read_write", "finance:read"})
@RowScopeSupported
public class ArPostingPendingController {

    private final ArPostingPendingService service;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ArApAmountAccess amountAccess;

    @GetMapping
    @Operation(summary = "待补账记录列表(默认只看未处理 PENDING; 看已自动关闭/已处理的传 status=RESOLVED)")
    @RequireModule("finance_ar")
    public ApiResponse<PageResponse<PendingView>> list(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(defaultValue = "PENDING") ArPostingPendingStatus status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        Page<ArPostingPending> result = service.list(factoryId, status, page, size);
        boolean visible = ArApAmountAccess.currentOrDenied(amountAccess, factoryId).visible();
        var rows = result.getContent().stream().map(row -> {
            var view = new PendingView();
            BeanUtils.copyProperties(row, view);
            if (!visible) view.setAmount(null);
            return view;
        }).toList();
        return ApiResponse.success("查询成功", PageResponse.of(
                rows, Math.max(page, 1), result.getSize(), result.getTotalElements()));
    }

    /** Detached response: masking must never mutate a managed ledger entity. */
    @lombok.Data
    public static class PendingView {
        private LocalDateTime createdAt, updatedAt, deletedAt;
        private boolean deleted;
        private String id, factoryId, deliveryId, deliveryNumber, salesOrderId, customerId;
        @PriceSensitive private BigDecimal amount;
        private String failureReason;
        private ArPostingPendingStatus status;
        private Long operatedBy, ownerId;
        private LocalDateTime resolvedAt;
        private Long resolvedBy;
    }
}
