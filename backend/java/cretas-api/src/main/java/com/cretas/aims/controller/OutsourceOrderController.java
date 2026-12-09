package com.cretas.aims.controller;

import com.cretas.aims.annotation.RequireModule;
import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.outsource.OutsourceDtos.*;
import com.cretas.aims.service.outsource.OutsourceOrderExport;
import com.cretas.aims.service.outsource.OutsourceService;
import com.cretas.aims.security.PriceMaskResolver;
import com.cretas.aims.security.AuthenticatedActor;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 委外单 (原生委外闭环)。设计见 {@code docs/specs/outsource-closed-loop-design.md}。
 * 权限沿用生产模块 (D11): 读 production:read_write / production:read, 写 production:read_write。
 * 数据按路径 factoryId 隔离; 跨厂的单一律 404。
 */
@RestController
@RequestMapping("/api/mobile/{factoryId}/outsource-orders")
@RequiredArgsConstructor
@RequireModule("production_plan")
@Tag(name = "委外单", description = "委外单 + 任务行 + 发料/退料/收货/退货/损耗/结单")
public class OutsourceOrderController {


    private final OutsourceService service;
    private final OutsourceOrderExport orderExport;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PriceMaskResolver priceMaskResolver;

    @GetMapping
    @RequirePermission({"production:read_write", "production:read"})
    @Operation(summary = "委外单列表 (服务端按委外厂 / 状态 / 单号筛选)")
    public ApiResponse<Map<String, Object>> list(@PathVariable String factoryId,
                                                 @RequestParam(required = false) String supplierId,
                                                 @RequestParam(required = false) List<String> status,
                                                 @RequestParam(required = false) String keyword,
                                                 @RequestParam(defaultValue = "1") int page,
                                                 @RequestParam(defaultValue = "20") int size,
                                                 @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        Page<OrderSummary> p = service.list(factoryId, supplierId, status, keyword, page, size);
        Map<String, Object> data = new LinkedHashMap<>();
        boolean mask = maskFee(factoryId, authorization);
        data.put("content", mask ? p.getContent().stream().map(o -> new OrderSummary(o.id(), o.orderNo(), o.supplierId(),
                o.supplierName(), o.status(), o.expectedReturnDate(), o.lineCount(), o.plannedQuantity(),
                o.receivedGoodQuantity(), o.outsourceBalance(), null, o.createdAt())).toList() : p.getContent());
        data.put("totalElements", p.getTotalElements());
        data.put("totalPages", p.getTotalPages());
        data.put("page", page);
        data.put("size", size);
        return ApiResponse.success(data);
    }

    @GetMapping("/export")
    @RequirePermission({"production:read_write", "production:read"})
    @Operation(summary = "导出筛选后的委外单列表")
    public ResponseEntity<byte[]> export(@PathVariable String factoryId,
                                         @RequestParam(required = false) String supplierId,
                                         @RequestParam(required = false) List<String> status,
                                         @RequestParam(required = false) String keyword,
                                         @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        boolean mask = priceMaskResolver == null || priceMaskResolver.shouldMaskPrice(authorization);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename("outsource-orders.xlsx").build().toString())
                .body(orderExport.export(factoryId, supplierId, status, keyword, mask));
    }

    @GetMapping("/{orderId}")
    @RequirePermission({"production:read_write", "production:read"})
    public ApiResponse<OrderDetail> detail(@PathVariable String factoryId, @PathVariable String orderId,
                                           @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        OrderDetail o = service.detail(factoryId, orderId);
        if (!maskFee(factoryId, authorization)) return ApiResponse.success(o);
        var lines = o.lines().stream().map(l -> new LineView(l.id(), l.lineNo(), l.outsourceType(), l.productionPlanId(),
                l.productionPlanNumber(), l.workProcessTaskId(), l.processName(), l.outputKind(), l.productTypeId(),
                l.outputName(), l.unit(), l.plannedQuantity(), l.unitFee(), l.taxRate(), l.receivedGoodQuantity(),
                l.receivedDefectQuantity(), l.returnedGoodsQuantity(), l.reworkPendingQuantity(), l.remainingToReceive(),
                null, l.outsourceBalance(), l.status())).toList();
        return ApiResponse.success(new OrderDetail(o.id(), o.orderNo(), o.supplierId(), o.supplierName(), o.status(),
                o.outsourceWarehouseId(), o.expectedReturnDate(), o.remark(), o.releasedAt(), o.closedAt(), o.createdAt(),
                null, lines, o.balances(), o.movements()));
    }

    private boolean maskFee(String factoryId, String authorization) {
        var actor = AuthenticatedActor.fromCurrentExecution();
        return actor.filter(a -> !a.isPlatformAdmin() && !factoryId.equals(a.factoryId())).isPresent()
                || priceMaskResolver == null || priceMaskResolver.shouldMaskPrice(authorization);
    }

    @GetMapping("/process-links")
    @RequirePermission({"production:read_write", "production:read"})
    @Operation(summary = "工单下的委外工序 (工单详情用)")
    public ApiResponse<List<ProcessLink>> processLinks(@PathVariable String factoryId,
                                                       @RequestParam String productionPlanId) {
        return ApiResponse.success(service.processLinks(factoryId, productionPlanId));
    }

    @GetMapping("/{orderId}/lines/{lineId}/receive-suggestion")
    @RequirePermission({"production:read_write", "production:read"})
    public ApiResponse<ReceiveSuggestion> receiveSuggestion(@PathVariable String factoryId,
                                                            @PathVariable String orderId,
                                                            @PathVariable String lineId,
                                                            @RequestParam(required = false) BigDecimal goodQuantity,
                                                            @RequestParam(required = false) BigDecimal defectQuantity) {
        return ApiResponse.success(service.suggestReceive(factoryId, orderId, lineId, goodQuantity, defectQuantity));
    }

    @PostMapping
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> create(@PathVariable String factoryId, @RequestBody CreateOrderRequest body,
                                           @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("委外单已创建", service.create(factoryId, body, userId));
    }

    @PostMapping("/{orderId}/release")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> release(@PathVariable String factoryId, @PathVariable String orderId,
                                            @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("委外单已下达", service.release(factoryId, orderId, userId));
    }

    @PostMapping("/{orderId}/cancel")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> cancel(@PathVariable String factoryId, @PathVariable String orderId,
                                           @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("委外单已取消", service.cancel(factoryId, orderId, userId));
    }

    @PostMapping("/{orderId}/close")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> close(@PathVariable String factoryId, @PathVariable String orderId,
                                          @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("委外单已结单", service.close(factoryId, orderId, userId));
    }

    @PostMapping("/{orderId}/lines/{lineId}/issue")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> issue(@PathVariable String factoryId, @PathVariable String orderId,
                                          @PathVariable String lineId, @RequestBody IssueRequest body,
                                          @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("已发料", service.issue(factoryId, orderId, lineId, body, userId));
    }

    @PostMapping("/{orderId}/lines/{lineId}/material-return")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> materialReturn(@PathVariable String factoryId, @PathVariable String orderId,
                                                   @PathVariable String lineId, @RequestBody MaterialReturnRequest body,
                                                   @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("已退料", service.returnMaterial(factoryId, orderId, lineId, body, userId));
    }

    @PostMapping("/{orderId}/lines/{lineId}/receive")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> receive(@PathVariable String factoryId, @PathVariable String orderId,
                                            @PathVariable String lineId, @RequestBody ReceiveRequest body,
                                            @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("已收货", service.receive(factoryId, orderId, lineId, body, userId));
    }

    @PostMapping("/{orderId}/lines/{lineId}/goods-return")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> goodsReturn(@PathVariable String factoryId, @PathVariable String orderId,
                                                @PathVariable String lineId, @RequestBody GoodsReturnRequest body,
                                                @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("已退货返工", service.returnGoods(factoryId, orderId, lineId, body, userId, null));
    }

    @PostMapping("/{orderId}/lines/{lineId}/loss")
    @RequirePermission({"production:read_write"})
    public ApiResponse<OrderDetail> loss(@PathVariable String factoryId, @PathVariable String orderId,
                                         @PathVariable String lineId, @RequestBody LossRequest body,
                                         @RequestAttribute("userId") @Parameter(hidden = true) Long userId) {
        return ApiResponse.success("已登记损耗", service.registerLoss(factoryId, orderId, lineId, body, userId));
    }
}
