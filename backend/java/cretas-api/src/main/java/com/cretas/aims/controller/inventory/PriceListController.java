package com.cretas.aims.controller.inventory;

import com.cretas.aims.annotation.RequirePermission;
import com.cretas.aims.dto.common.ApiResponse;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.inventory.CreatePriceListRequest;
import com.cretas.aims.dto.inventory.UpdatePriceListRequest;
import com.cretas.aims.entity.inventory.PriceList;
import com.cretas.aims.entity.inventory.PriceListItem;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.ProductTypeRepository;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.inventory.PriceListItemRepository;
import com.cretas.aims.repository.inventory.PriceListRepository;
import com.cretas.aims.security.PriceScope;
import com.cretas.aims.security.PriceSensitive;
import com.cretas.aims.service.MobileService;
import com.cretas.aims.utils.TokenUtils;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bug #318 fix: method-level @RequirePermission on write methods (定价敏感影响订单金额).
 */
@Slf4j
@RestController
@RequestMapping("/api/mobile/{factoryId}/price-lists")
@RequiredArgsConstructor
@RequirePermission(value = {PriceSensitive.PURCHASE, PriceSensitive.SALES}, configuredPriceRead = true)
@Tag(name = "价格表管理", description = "总部统一定价管理")
public class PriceListController {

    private final PriceListRepository priceListRepository;
    private final PriceListItemRepository priceListItemRepository;
    private final MobileService mobileService;
    private final RawMaterialTypeRepository rawMaterialTypes;
    private final ProductTypeRepository productTypes;

    // 🔴 2026-08-22: 加 procurement:read_write。这一页挂在**采购管理**组下、
    //   管的就是**采购价目表**(F006 现存那条 price_type=PURCHASE_PRICE),
    //   而写方法只认 sales|finance ⇒ 采购主管**能用纯粹是因为他碰巧有 finance**。
    //   owner 要求把财务菜单从采购主管身上砍掉, 砍之前必须先把这里声明对,
    //   否则就是砍出一个新的「看得见点不开」。
    // ⚠️ **登记一处放宽**(⛔ 非豁免): 本控制器同时管销售价目表, 所以采购主管
    //   理论上也能建/删**销售**价目表。⚠️ 但这不是新增风险 —— 他此前靠 finance
    //   就已经能做同样的事; 本改动只是把「靠什么能做」换成了正确的那个。
    //   要真正收窄得按 price_type 分权, 那是另一件事。
    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @PostMapping
    @Operation(summary = "创建价格表")
    public ApiResponse<PriceList> createPriceList(
            @PathVariable @NotBlank String factoryId,
            @RequestHeader("Authorization") String authorization,
            @Valid @RequestBody CreatePriceListRequest request) {
        String token = TokenUtils.extractToken(authorization);
        Long userId = mobileService.getUserFromToken(token).getId();

        PriceList priceList = new PriceList();
        priceList.setFactoryId(factoryId);
        priceList.setName(request.getName());
        priceList.setCustomerId(request.getCustomerId());
        priceList.setPriceType(request.getPriceType());
        priceList.setEffectiveFrom(request.getEffectiveFrom());
        priceList.setEffectiveTo(request.getEffectiveTo());
        priceList.setCreatedBy(userId);
        priceList.setRemark(request.getRemark());

        priceList = priceListRepository.save(priceList);

        for (CreatePriceListRequest.PriceItemDTO itemDTO : request.getItems()) {
            PriceListItem item = new PriceListItem();
            item.setPriceListId(priceList.getId());
            item.setMaterialTypeId(itemDTO.getMaterialTypeId());
            item.setProductTypeId(itemDTO.getProductTypeId());
            item.setItemName(itemDTO.getItemName());
            item.setUnit(itemDTO.getUnit());
            item.setStandardPrice(itemDTO.getStandardPrice());
            item.setMinPrice(itemDTO.getMinPrice());
            item.setMaxPrice(itemDTO.getMaxPrice());
            item.setRemark(itemDTO.getRemark());
            priceList.getItems().add(item);
        }

        priceList = priceListRepository.save(priceList);
        log.info("创建价格表: factoryId={}, name={}, items={}", factoryId, request.getName(), request.getItems().size());
        return ApiResponse.success("价格表创建成功", priceList);
    }

    @GetMapping
    @Operation(summary = "价格表列表")
    public ApiResponse<PageResponse<PriceList>> listPriceLists(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        PageRequest pageRequest = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<PriceList> result = priceListRepository.findByFactoryIdOrderByCreatedAtDesc(factoryId, pageRequest);
        return ApiResponse.success("查询成功", PageResponse.of(result.getContent(), page, size, result.getTotalElements()));
    }

    @GetMapping("/effective")
    @Operation(summary = "查询当前生效的价格表")
    public ApiResponse<List<PriceList>> getEffective(
            @PathVariable @NotBlank String factoryId) {
        List<PriceList> result = priceListRepository.findEffective(factoryId, LocalDate.now());
        return ApiResponse.success("查询成功", result);
    }

    @GetMapping("/{priceListId}")
    @Operation(summary = "价格表详情")
    public ApiResponse<PriceList> getPriceList(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId) {
        PriceList priceList = requireFactoryPriceList(factoryId, priceListId);
        return ApiResponse.success("查询成功", priceList);
    }

    /**
     * 价格查询：选了客户+产品后自动填价
     * 优先级: 客户专属价格 → 全局价格 → null
     */
    @RequirePermission(value = PriceSensitive.SALES, configuredPriceRead = true)
    @PriceScope(PriceSensitive.SALES)
    @GetMapping("/lookup")
    @Operation(summary = "查询产品售价（客户专属→全局）")
    public ApiResponse<com.cretas.aims.dto.inventory.PriceLookupResult> lookupPrice(
            @PathVariable @NotBlank String factoryId,
            @RequestParam(required = false) String customerId,
            @RequestParam String productTypeId) {
        LocalDate today = LocalDate.now();

        // 1. 先查客户专属价格
        BigDecimal price = null;
        String source = null;
        String priceListName = null;

        if (customerId != null && !customerId.isBlank()) {
            List<PriceList> customerLists = priceListRepository.findEffectiveForCustomer(
                    factoryId, customerId, "SELLING_PRICE", today);
            for (PriceList pl : customerLists) {
                PriceListItem match = findItemByProduct(pl.getId(), productTypeId);
                if (match != null) {
                    price = match.getStandardPrice();
                    source = "CUSTOMER";
                    priceListName = pl.getName();
                    break;
                }
            }
        }

        // 2. 没有客户专属 → 查全局价格
        if (price == null) {
            List<PriceList> globalLists = priceListRepository.findEffectiveGlobal(
                    factoryId, "SELLING_PRICE", today);
            for (PriceList pl : globalLists) {
                PriceListItem match = findItemByProduct(pl.getId(), productTypeId);
                if (match != null) {
                    price = match.getStandardPrice();
                    source = "GLOBAL";
                    priceListName = pl.getName();
                    break;
                }
            }
        }

        return ApiResponse.success("查询成功", new com.cretas.aims.dto.inventory.PriceLookupResult(
                price != null, price, source, priceListName));
    }

    private PriceListItem findItemByProduct(String priceListId, String productTypeId) {
        List<PriceListItem> items = priceListItemRepository.findByPriceListIdAndProductTypeId(priceListId, productTypeId);
        return items.isEmpty() ? null : items.get(0);
    }

    // 🔴 2026-08-22: 加 procurement:read_write。这一页挂在**采购管理**组下、
    //   管的就是**采购价目表**(F006 现存那条 price_type=PURCHASE_PRICE),
    //   而写方法只认 sales|finance ⇒ 采购主管**能用纯粹是因为他碰巧有 finance**。
    //   owner 要求把财务菜单从采购主管身上砍掉, 砍之前必须先把这里声明对,
    //   否则就是砍出一个新的「看得见点不开」。
    // ⚠️ **登记一处放宽**(⛔ 非豁免): 本控制器同时管销售价目表, 所以采购主管
    //   理论上也能建/删**销售**价目表。⚠️ 但这不是新增风险 —— 他此前靠 finance
    //   就已经能做同样的事; 本改动只是把「靠什么能做」换成了正确的那个。
    //   要真正收窄得按 price_type 分权, 那是另一件事。
    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @DeleteMapping("/{priceListId}")
    @Operation(summary = "删除价格表")
    public ApiResponse<Void> deletePriceList(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId) {
        PriceList priceList = requireFactoryPriceList(factoryId, priceListId);
        priceListRepository.delete(priceList);
        log.info("删除价格表: priceListId={}", priceListId);
        return ApiResponse.success("价格表删除成功", null);
    }

    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @PutMapping("/{priceListId}")
    @Operation(summary = "更新价格表表头(名称/生效期/备注)")
    public ApiResponse<PriceList> updatePriceList(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId,
            @Valid @RequestBody UpdatePriceListRequest request) {
        PriceList priceList = requireEditablePriceList(factoryId, priceListId);
        if (request.getEffectiveTo() != null && request.getEffectiveTo().isBefore(request.getEffectiveFrom())) {
            throw new BusinessException(400, "失效日期不能早于生效日期");
        }
        priceList.setName(request.getName());
        priceList.setEffectiveFrom(request.getEffectiveFrom());
        priceList.setEffectiveTo(request.getEffectiveTo());
        priceList.setRemark(request.getRemark());
        priceList = priceListRepository.save(priceList);
        log.info("更新价格表: priceListId={}", priceListId);
        return ApiResponse.success("价格表更新成功", priceList);
    }

    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @PatchMapping("/{priceListId}/active")
    @Operation(summary = "启用/停用价格表")
    public ApiResponse<PriceList> setActive(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId,
            @RequestBody Map<String, Boolean> body) {
        Boolean active = body == null ? null : body.get("active");
        if (active == null) {
            throw new BusinessException(400, "active 不能为空");
        }
        PriceList priceList = requireEditablePriceList(factoryId, priceListId);
        priceList.setIsActive(active);
        priceList = priceListRepository.save(priceList);
        log.info("价格表启停: priceListId={}, active={}", priceListId, active);
        return ApiResponse.success(active ? "价格表已启用" : "价格表已停用", priceList);
    }

    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @PostMapping("/{priceListId}/items")
    @Operation(summary = "新增价格条目")
    public ApiResponse<PriceListItem> addItem(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId,
            @Valid @RequestBody CreatePriceListRequest.PriceItemDTO dto) {
        requireEditablePriceList(factoryId, priceListId);
        PriceListItem item = new PriceListItem();
        item.setPriceListId(priceListId);
        applyItem(factoryId, item, dto);
        return ApiResponse.success("价格条目已新增", priceListItemRepository.save(item));
    }

    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @PutMapping("/{priceListId}/items/{itemId}")
    @Operation(summary = "修改价格条目")
    public ApiResponse<PriceListItem> updateItem(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId,
            @PathVariable Long itemId,
            @Valid @RequestBody CreatePriceListRequest.PriceItemDTO dto) {
        requireEditablePriceList(factoryId, priceListId);
        PriceListItem item = requireItem(factoryId, priceListId, itemId);
        applyItem(factoryId, item, dto);
        return ApiResponse.success("价格条目已更新", priceListItemRepository.save(item));
    }

    @RequirePermission({"sales:read_write", "finance:read_write", "procurement:read_write"})
    @DeleteMapping("/{priceListId}/items/{itemId}")
    @Operation(summary = "删除价格条目")
    public ApiResponse<Void> deleteItem(
            @PathVariable @NotBlank String factoryId,
            @PathVariable @NotBlank String priceListId,
            @PathVariable Long itemId) {
        requireFactoryPriceList(factoryId, priceListId);
        priceListItemRepository.delete(requireItem(factoryId, priceListId, itemId));
        return ApiResponse.success("价格条目已删除", null);
    }

    private PriceListItem requireItem(String factoryId, String priceListId, Long itemId) {
        return priceListItemRepository.findByIdAndPriceListIdAndPriceList_FactoryId(itemId, priceListId, factoryId)
                .orElseThrow(() -> new ResourceNotFoundException("价格条目不存在"));
    }

    private PriceList requireEditablePriceList(String factoryId, String priceListId) {
        PriceList list = requireFactoryPriceList(factoryId, priceListId);
        if (list.priceSpecOverride() != null
                && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            attributes.getRequest().setAttribute(PriceScope.REQUEST_ATTRIBUTE, list.priceSpecOverride());
        }
        return list;
    }

    private void applyItem(String factoryId, PriceListItem item, CreatePriceListRequest.PriceItemDTO dto) {
        if (dto.getRemark() != null && dto.getRemark().length() > 500) {
            throw new BusinessException(400, "条目备注长度不能超过500个字符");
        }
        if (dto.getMaterialTypeId() != null
                && rawMaterialTypes.findByIdAndFactoryId(dto.getMaterialTypeId(), factoryId).isEmpty()) {
            throw new ResourceNotFoundException("原料不存在");
        }
        if (dto.getProductTypeId() != null && !productTypes.existsByIdAndFactoryId(dto.getProductTypeId(), factoryId)) {
            throw new ResourceNotFoundException("产品不存在");
        }
        if (dto.getStandardPrice().signum() < 0
                || (dto.getMinPrice() != null && dto.getMinPrice().signum() < 0)
                || (dto.getMaxPrice() != null && dto.getMaxPrice().signum() < 0)) {
            throw new BusinessException(400, "价格不能为负数");
        }
        if (dto.getMinPrice() != null && dto.getMaxPrice() != null && dto.getMinPrice().compareTo(dto.getMaxPrice()) > 0) {
            throw new BusinessException(400, "最低限价不能高于最高限价");
        }
        item.setMaterialTypeId(dto.getMaterialTypeId());
        item.setProductTypeId(dto.getProductTypeId());
        item.setItemName(dto.getItemName());
        item.setUnit(dto.getUnit());
        item.setStandardPrice(dto.getStandardPrice());
        item.setMinPrice(dto.getMinPrice());
        item.setMaxPrice(dto.getMaxPrice());
        item.setRemark(dto.getRemark());
    }

    private PriceList requireFactoryPriceList(String factoryId, String priceListId) {
        return priceListRepository.findByIdAndFactoryId(priceListId, factoryId)
                .filter(priceList -> factoryId.equals(priceList.getFactoryId()))
                .orElseThrow(() -> new ResourceNotFoundException("价格表不存在"));
    }
}
