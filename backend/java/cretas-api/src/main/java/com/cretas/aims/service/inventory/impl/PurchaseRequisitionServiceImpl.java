package com.cretas.aims.service.inventory.impl;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.inventory.CreatePurchaseOrderRequest;
import com.cretas.aims.dto.inventory.CreatePurchaseRequisitionRequest;
import com.cretas.aims.dto.inventory.ConvertPurchaseRequisitionRequest;
import com.cretas.aims.dto.inventory.OrderLineQuantity;
import com.cretas.aims.entity.enums.PurchaseRequisitionStatus;
import com.cretas.aims.entity.inventory.PurchaseOrder;
import com.cretas.aims.entity.inventory.PurchaseRequisition;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.ResourceNotFoundException;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.inventory.PurchaseRequisitionRepository;
import com.cretas.aims.service.inventory.PurchaseRequisitionService;
import com.cretas.aims.service.inventory.PurchaseService;
import com.cretas.aims.entity.inventory.PurchaseRequisitionApprovalRecord;
import com.cretas.aims.repository.inventory.PurchaseRequisitionApprovalRecordRepository;
import com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository;
import com.cretas.aims.entity.SupplierMaterialPurchaseSpec;
import com.cretas.aims.service.unit.UnitContractService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 请购单 Service 实现 — Sprint 5 Track D.
 *
 * <p>convertToPO 通过组装 {@link CreatePurchaseOrderRequest} 复用
 * {@link PurchaseService#createPurchaseOrder} — 不重写采购单创建逻辑.
 *
 * @since 2026-05-19
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PurchaseRequisitionServiceImpl implements PurchaseRequisitionService {

    private final PurchaseRequisitionRepository requisitionRepository;
    private final PurchaseService purchaseService;
    private final UserRepository userRepository;
    private final PurchaseRequisitionApprovalRecordRepository approvalRecordRepository;
    private final SupplierMaterialPurchaseSpecRepository purchaseSpecRepository;
    private final UnitContractService unitContractService;

    @Override
    @Transactional
    public PurchaseRequisition createRequisition(String factoryId, Long requesterId,
                                                  CreatePurchaseRequisitionRequest request) {
        if (request.getRequestedItems() == null || request.getRequestedItems().isEmpty()) {
            throw new BusinessException(400, "请购行项目不能为空")
                    .withHint("请添加至少 1 行请购物料");
        }
        OrderLineQuantity.requireRequisitionQuantities(request.getRequestedItems());
        PurchaseRequisition pr = new PurchaseRequisition();
        pr.setFactoryId(factoryId);
        pr.setRequisitionNumber(generateRequisitionNumber(factoryId));
        pr.setRequesterId(requesterId);
        pr.setRequesterDeptId(resolveRequesterDept(requesterId, request.getRequesterDeptId()));
        pr.setRequestedItems(new ArrayList<>(request.getRequestedItems()));
        pr.setStatus(PurchaseRequisitionStatus.DRAFT);
        pr.setExpectedDate(request.getExpectedDate());
        pr.setReason(request.getReason());
        pr.setRemark(request.getRemark());
        pr = requisitionRepository.save(pr);
        log.info("创建请购单: factoryId={}, requisitionNumber={}, items={}",
                factoryId, pr.getRequisitionNumber(), pr.getRequestedItems().size());
        return pr;
    }

    /**
     * 缺陷 15 — 请购单详情的「请购部门」恒为空。
     *
     * <h2>是「没投影」不是「真没值」</h2>
     *
     * <p>这个字段此前<b>只</b>从请求体里取, 而<b>没有任何前端表单会送它</b>
     * (全仓 {@code requesterDeptId} 的写入方只有这一处; web-admin 侧只有详情页在<b>读</b>)。
     * ⇒ 它永远是 null, 详情页永远显示 {@code -}。
     * 而部门信息是<b>存在</b>的 —— 就挂在请购人自己的账号上(实测 lsm003 = {@code procurement})。
     *
     * <p>所以修法是「把已经存在的值投影过来」, 不是「让用户多填一个字段」:
     * 请购部门本来就该跟着请购人走, 让人在下单时再选一次部门只会引入不一致。
     *
     * <p>⚠️ 存量单据仍然是 null, 本方法只作用于新建。⛔ 刻意不在读取时用请购人的
     * <b>当前</b>部门回填历史单据 —— 那是另一个语义(下单时的部门 vs 今天的部门),
     * 把它们混成一个字段, 人事调动之后历史单据的部门就会静默改写。
     *
     * @param requesterId 请购人
     * @param explicitDeptId 请求体里显式给的部门(目前没有调用方会给, 但给了就以它为准)
     */
    private String resolveRequesterDept(Long requesterId, String explicitDeptId) {
        if (explicitDeptId != null && !explicitDeptId.isBlank()) {
            return explicitDeptId;
        }
        if (requesterId == null) {
            return null;
        }
        return userRepository.findById(requesterId)
                .map(u -> u.getDepartment())
                .filter(d -> d != null && !d.isBlank())
                .orElse(null);
    }

    @Override
    @Transactional
    public PurchaseRequisition submitRequisition(String factoryId, String requisitionId, Long currentUserId) {
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        // 仅 requester 本人可提审 (MVP — 后续扩 delegate 场景)
        if (!pr.getRequesterId().equals(currentUserId)) {
            throw new BusinessException(403, "仅请购人本人可提交审批")
                    .withHint("当前用户非请购人, 无法提交此请购单审批");
        }
        transitionStatus(pr, PurchaseRequisitionStatus.PENDING_APPROVAL);
        // 新一轮提交: 清掉上一轮的审批结论(历史在 approval_records 里), 轮次 +1
        pr.setSubmitRound((pr.getSubmitRound() == null ? 0 : pr.getSubmitRound()) + 1);
        pr.setApproverId(null);
        pr.setApprovedAt(null);
        pr.setRejectionReason(null);
        PurchaseRequisition saved = requisitionRepository.save(pr);
        requisitionRepository.flush();
        appendRecord(pr, PurchaseRequisitionApprovalRecord.Action.SUBMITTED, currentUserId, null,
                snapshotItems(pr.getRequestedItems()), pr.getExpectedDate());
        return saved;
    }

    @Override
    @Transactional
    public PurchaseRequisition reopenRequisition(String factoryId, String requisitionId, Long currentUserId) {
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        requireRequester(pr, currentUserId, "重开");
        if (pr.getStatus() == PurchaseRequisitionStatus.REJECTED
                && (pr.getSubmitRound() == null || pr.getSubmitRound() == 0)
                && approvalRecordRepository.countByFactoryIdAndRequisitionId(factoryId, requisitionId) == 0) {
            // 存量驳回单(机制上线前就被驳回, 终态): 驳回信息只在单据上, 提交时会被清掉 ⇒ 先补写第 1 轮的驳回流水
            ensureRoundForLegacy(pr);
            appendRecord(pr, PurchaseRequisitionApprovalRecord.Action.REJECTED, pr.getApproverId(),
                    pr.getRejectionReason(), null, null, pr.getApprovedAt());
        }
        transitionStatus(pr, PurchaseRequisitionStatus.DRAFT);
        PurchaseRequisition saved = requisitionRepository.save(pr);
        requisitionRepository.flush(); // 先吃 @Version, 并发败者在这里失败, 不留下流水
        appendRecord(pr, PurchaseRequisitionApprovalRecord.Action.REOPENED, currentUserId, null, null, null);
        log.info("请购单驳回后重开: id={}, round={}, requesterId={}", requisitionId, pr.getSubmitRound(), currentUserId);
        return saved;
    }

    @Override
    @Transactional
    public PurchaseRequisition updateDraft(String factoryId, String requisitionId, Long currentUserId,
                                           CreatePurchaseRequisitionRequest request) {
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        requireRequester(pr, currentUserId, "修改草稿");
        if (pr.getStatus() != PurchaseRequisitionStatus.DRAFT) {
            throw new BusinessException(400,
                    "仅 DRAFT 状态可修改 (当前状态: " + pr.getStatus().getDisplayName() + ")")
                    .withHint("被驳回的请购单请先重开(reopen)再修改");
        }
        if (request.getRequestedItems() == null || request.getRequestedItems().isEmpty()) {
            throw new BusinessException(400, "请购行项目不能为空")
                    .withHint("请添加至少 1 行请购物料");
        }
        OrderLineQuantity.requireRequisitionQuantities(request.getRequestedItems());
        pr.setRequestedItems(new ArrayList<>(request.getRequestedItems()));
        pr.setExpectedDate(request.getExpectedDate());
        pr.setReason(request.getReason());
        pr.setRemark(request.getRemark());
        return requisitionRepository.save(pr);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PurchaseRequisitionApprovalRecord> getApprovalHistory(String factoryId, String requisitionId) {
        loadAndCheckFactory(factoryId, requisitionId);
        return approvalRecordRepository.findByFactoryIdAndRequisitionIdOrderBySeqAsc(factoryId, requisitionId);
    }

    @Override
    @Transactional
    public PurchaseRequisition approveRequisition(String factoryId, String requisitionId, Long approverId) {
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        transitionStatus(pr, PurchaseRequisitionStatus.APPROVED);
        pr.setApproverId(approverId);
        pr.setApprovedAt(LocalDateTime.now());
        ensureRoundForLegacy(pr);
        log.info("审批通过请购单: id={}, approverId={}", requisitionId, approverId);
        PurchaseRequisition saved = requisitionRepository.save(pr);
        requisitionRepository.flush();
        appendRecord(pr, PurchaseRequisitionApprovalRecord.Action.APPROVED, approverId, null, null, null);
        return saved;
    }

    @Override
    @Transactional
    public PurchaseRequisition rejectRequisition(String factoryId, String requisitionId,
                                                  Long approverId, String rejectionReason) {
        if (rejectionReason == null || rejectionReason.isBlank()) {
            throw new BusinessException(400, "驳回原因不能为空")
                    .withHint("请填写驳回原因, 以便请购人了解后整改");
        }
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        transitionStatus(pr, PurchaseRequisitionStatus.REJECTED);
        pr.setApproverId(approverId);
        pr.setApprovedAt(LocalDateTime.now());
        pr.setRejectionReason(rejectionReason);
        ensureRoundForLegacy(pr);
        log.info("驳回请购单: id={}, approverId={}, reason={}", requisitionId, approverId, rejectionReason);
        PurchaseRequisition saved = requisitionRepository.save(pr);
        requisitionRepository.flush();
        appendRecord(pr, PurchaseRequisitionApprovalRecord.Action.REJECTED, approverId, rejectionReason, null, null);
        return saved;
    }

    @Override
    @Transactional
    public PurchaseOrder convertToPO(String factoryId, String requisitionId, Long userId, String supplierId) {
        ConvertPurchaseRequisitionRequest request = new ConvertPurchaseRequisitionRequest();
        request.setSupplierId(supplierId);
        return convertToPO(factoryId, requisitionId, userId, request);
    }

    @Override
    @Transactional
    public PurchaseOrder convertToPO(String factoryId, String requisitionId, Long userId,
                                     ConvertPurchaseRequisitionRequest request) {
        String supplierId = request == null ? null : request.getSupplierId();
        if (supplierId == null || supplierId.isBlank()) {
            throw new BusinessException(400, "供应商不能为空")
                    .withHint("请先选择供应商再确认转单");
        }
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        // 幂等防重: 如果已转单, 直接返已有 PO (而非再次创建)
        if (pr.getStatus() == PurchaseRequisitionStatus.CONVERTED_TO_PO && pr.getConvertedPoId() != null) {
            log.info("请购单已转单, 返已有 PO: requisitionId={}, poId={}", requisitionId, pr.getConvertedPoId());
            return purchaseService.getPurchaseOrderById(factoryId, pr.getConvertedPoId());
        }
        transitionStatus(pr, PurchaseRequisitionStatus.CONVERTED_TO_PO);

        // 组 createPurchaseOrder 请求 — 复用 PurchaseService 逻辑
        CreatePurchaseOrderRequest poRequest = new CreatePurchaseOrderRequest();
        poRequest.setSupplierId(supplierId);
        poRequest.setOrderDate(LocalDate.now());
        poRequest.setExpectedDeliveryDate(pr.getExpectedDate());
        poRequest.setRemark("从请购单转 — " + pr.getRequisitionNumber()
                + (pr.getRemark() == null ? "" : " | " + pr.getRemark()));
        poRequest.setItems(mapItemsToPoItems(factoryId, supplierId, pr.getRequestedItems(),
                request == null ? List.of() : request.getItemSelections()));

        PurchaseOrder newPo = purchaseService.createPurchaseOrder(factoryId, poRequest, userId);

        pr.setConvertedPoId(newPo.getId());
        pr.setConvertedAt(LocalDateTime.now());
        requisitionRepository.save(pr);

        log.info("请购单转 PO 成功: requisitionId={}, poId={}, poNumber={}",
                requisitionId, newPo.getId(), newPo.getOrderNumber());
        return newPo;
    }

    @Override
    @Transactional
    public void deleteDraft(String factoryId, String requisitionId, Long currentUserId) {
        PurchaseRequisition pr = loadAndCheckFactory(factoryId, requisitionId);
        // 状态机约束: 仅 DRAFT 可删 (Bug #7 — 避免 "提交+驳回" workaround 产生虚假审批历史)
        if (pr.getStatus() != PurchaseRequisitionStatus.DRAFT) {
            throw new BusinessException(400,
                    "仅 DRAFT 状态可删除 (当前状态: " + pr.getStatus().getDisplayName() + ")")
                    .withHint("如需取消已提交的请购单, 请使用 reject (驳回) 操作");
        }
        // 提交/驳回过的单据(submit_round>0)带审批历史, 软删后历史接口会找不到单据 ⇒ 不许删
        if (pr.getSubmitRound() != null && pr.getSubmitRound() > 0) {
            throw new BusinessException(400, "该请购单已有审批历史, 不能删除")
                    .withHint("驳回后重开的单据请修改后重新提交");
        }
        // 仅 requester 本人可删 (MVP — 一致于 submitRequisition)
        if (!pr.getRequesterId().equals(currentUserId)) {
            throw new BusinessException(403, "仅请购人本人可删除草稿")
                    .withHint("当前用户非请购人, 无法删除此请购单");
        }
        // 软删除 via BaseEntity @SQLDelete (UPDATE deleted_at = NOW())
        requisitionRepository.delete(pr);
        log.info("删除请购单草稿: requisitionId={}, requisitionNumber={}, requesterId={}",
                requisitionId, pr.getRequisitionNumber(), currentUserId);
    }

    @Override
    @Transactional(readOnly = true)
    public PurchaseRequisition getById(String factoryId, String requisitionId) {
        return loadAndCheckFactory(factoryId, requisitionId);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PurchaseRequisition> list(String factoryId, PurchaseRequisitionStatus status,
                                                   Long requesterId, int page, int size) {
        PageRequest pageRequest = PageRequest.of(page - 1, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<PurchaseRequisition> result;
        if (status != null && requesterId != null) {
            // 「我的 + 状态」必须同时生效, 否则选了状态后会列出全厂的单
            result = requisitionRepository.findByFactoryIdAndStatusAndRequesterIdOrderByCreatedAtDesc(
                    factoryId, status, requesterId, pageRequest);
        } else if (status != null) {
            result = requisitionRepository.findByFactoryIdAndStatusOrderByCreatedAtDesc(factoryId, status, pageRequest);
        } else if (requesterId != null) {
            result = requisitionRepository.findByFactoryIdAndRequesterIdOrderByCreatedAtDesc(factoryId, requesterId, pageRequest);
        } else {
            result = requisitionRepository.findByFactoryIdOrderByCreatedAtDesc(factoryId, pageRequest);
        }
        return PageResponse.of(result.getContent(), page, size, result.getTotalElements());
    }

    // ==================== Private helpers ====================

    private PurchaseRequisition loadAndCheckFactory(String factoryId, String requisitionId) {
        PurchaseRequisition pr = requisitionRepository.findById(requisitionId)
                .orElseThrow(() -> new ResourceNotFoundException("请购单不存在: " + requisitionId));
        if (!pr.getFactoryId().equals(factoryId)) {
            throw new BusinessException(403, "无权访问该请购单")
                    .withHint("当前请购单不属于该工厂, 无法访问");
        }
        return pr;
    }

    private void requireRequester(PurchaseRequisition pr, Long currentUserId, String what) {
        if (pr.getRequesterId() == null || !pr.getRequesterId().equals(currentUserId)) {
            throw new BusinessException(403, "仅请购人本人可" + what)
                    .withHint("当前用户非请购人, 无法" + what + "此请购单");
        }
    }

    /** 存量单据(submit_round=0)在审批流水机制之前就已提交: 首次通过/驳回时按第 1 轮记入。 */
    private void ensureRoundForLegacy(PurchaseRequisition pr) {
        if (pr.getSubmitRound() == null || pr.getSubmitRound() == 0) {
            pr.setSubmitRound(1);
        }
    }

    private void appendRecord(PurchaseRequisition pr, PurchaseRequisitionApprovalRecord.Action action,
                              Long actorId, String reason, List<Map<String, Object>> itemsSnapshot,
                              LocalDate expectedDate) {
        appendRecord(pr, action, actorId, reason, itemsSnapshot, expectedDate, null);
    }

    private void appendRecord(PurchaseRequisition pr, PurchaseRequisitionApprovalRecord.Action action,
                              Long actorId, String reason, List<Map<String, Object>> itemsSnapshot,
                              LocalDate expectedDate, LocalDateTime actedAt) {
        PurchaseRequisitionApprovalRecord r = new PurchaseRequisitionApprovalRecord();
        r.setFactoryId(pr.getFactoryId());
        r.setRequisitionId(pr.getId());
        r.setRound(pr.getSubmitRound() == null || pr.getSubmitRound() == 0 ? 1 : pr.getSubmitRound());
        r.setSeq(approvalRecordRepository
                .findTopByFactoryIdAndRequisitionIdOrderBySeqDesc(pr.getFactoryId(), pr.getId())
                .map(last -> last.getSeq() + 1).orElse(1));
        r.setAction(action);
        r.setActorId(actorId);
        r.setActedAt(actedAt != null ? actedAt : LocalDateTime.now());
        r.setReason(reason);
        r.setItemsSnapshot(itemsSnapshot);
        r.setExpectedDateSnapshot(expectedDate);
        approvalRecordRepository.save(r);
    }

    /** 深拷贝行项目: 快照不能随之后的改量被一起改掉。 */
    private static List<Map<String, Object>> snapshotItems(List<Map<String, Object>> items) {
        List<Map<String, Object>> copy = new ArrayList<>();
        if (items != null) {
            for (Map<String, Object> m : items) {
                copy.add(m == null ? null : new java.util.LinkedHashMap<>(m));
            }
        }
        return copy;
    }

    private void transitionStatus(PurchaseRequisition pr, PurchaseRequisitionStatus target) {
        try {
            pr.assertCanTransitionTo(target);
        } catch (IllegalStateException e) {
            throw new BusinessException(400, e.getMessage())
                    .withHint("请购单状态非法, 请刷新后重试");
        }
        pr.setStatus(target);
    }

    private String generateRequisitionNumber(String factoryId) {
        String today = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        long count = requisitionRepository.countByFactoryIdAndDate(factoryId, LocalDate.now());
        return String.format("PR-%s-%03d", today, count + 1);
    }

    /**
     * 把 PR.requestedItems (JSONB Map) → PO items DTO list.
     * 防呆: 跳过 quantity null/0 行.
     */
    private List<CreatePurchaseOrderRequest.PurchaseOrderItemDTO> mapItemsToPoItems(
            String factoryId, String supplierId, List<Map<String, Object>> items,
            List<ConvertPurchaseRequisitionRequest.LineSelection> selections) {
        if (items == null || items.isEmpty()) {
            throw new BusinessException(400, "请购单无可转 PO 的行项目")
                    .withHint("请购单 requestedItems 为空");
        }
        List<CreatePurchaseOrderRequest.PurchaseOrderItemDTO> result = new ArrayList<>(items.size());
        for (int itemIndex = 0; itemIndex < items.size(); itemIndex++) {
            Map<String, Object> item = items.get(itemIndex);
            String materialTypeId = stringOrNull(item.get("materialTypeId"));
            if (materialTypeId == null || materialTypeId.isBlank()) {
                throw new BusinessException(400, "请购行 materialTypeId 缺失")
                        .withHint("请检查请购单行项目数据完整性");
            }
            BigDecimal quantity = toBigDecimal(item.get("quantity"));
            if (quantity == null || quantity.compareTo(BigDecimal.ZERO) <= 0) continue;
            String unit = stringOrNull(item.get("unit"));
            if (unit == null || unit.isBlank()) unit = "件";  // 默认单位兜底

            CreatePurchaseOrderRequest.PurchaseOrderItemDTO dto =
                    new CreatePurchaseOrderRequest.PurchaseOrderItemDTO();
            dto.setMaterialTypeId(materialTypeId);
            // 请购转单必须保留采购员在供应关系下选择的身份和包装规格。
            // PurchaseService 依赖这两个 ID 校验规格归属，并在创建 PO 行时冻结
            // 实际采购单位、库存基本单位和包装换算快照；丢失后会错误地要求再次选规格。
            dto.setSupplierMaterialId(stringOrNull(item.get("supplierMaterialId")));
            dto.setPurchasePackagingSpecId(stringOrNull(item.get("purchasePackagingSpecId")));
            dto.setMaterialPackagingSpecId(stringOrNull(item.get("materialPackagingSpecId")));
            dto.setMaterialName(stringOrNull(item.get("materialName")));
            dto.setQuantity(quantity);
            dto.setUnit(unit);
            dto.setQuantityUnit(stringOrNull(item.get("quantityUnit")));
            dto.setPriceUnit(stringOrNull(item.get("priceUnit")));
            dto.setUnitPrice(toBigDecimal(item.get("unitPrice")));
            dto.setTaxRate(toBigDecimal(item.get("taxRate")));
            dto.setRemark(stringOrNull(item.get("remark")));
            dto.setSpecification(stringOrNull(item.get("specification")));
            ConvertPurchaseRequisitionRequest.LineSelection selection = selectionFor(
                    selections, itemIndex, materialTypeId);
            if (selection != null) {
                if (selection.getPurchasePackagingSpecId() == null
                        || selection.getPurchasePackagingSpecId().isBlank()) {
                    throw new BusinessException(400, "已选择供应关系时必须指定采购包装规格")
                            .withCode("PURCHASE_PACKAGING_SPEC_REQUIRED")
                            .withHintTarget("purchasePackagingSpecId");
                }
                SupplierMaterialPurchaseSpec spec = purchaseSpecRepository
                        .findByIdAndFactoryId(selection.getPurchasePackagingSpecId(), factoryId)
                        .orElseThrow(() -> new BusinessException(409, "采购包装规格不存在或不属于当前工厂").withHint("请重新选择当前工厂的有效采购规格")
                                .withCode("PURCHASE_PACKAGING_SPEC_IDENTITY_MISMATCH")
                                .withHintTarget("purchasePackagingSpecId"));
                String selectedRelationId = selection.getSupplierMaterialId();
                if (selectedRelationId != null && !selectedRelationId.isBlank()
                        && !selectedRelationId.equals(spec.getSupplierMaterialId())) {
                    throw new BusinessException(409, "供应关系与采购包装规格不匹配").withHint("请先选择供应商，再选择该供应关系的采购规格")
                            .withCode("SUPPLIER_MATERIAL_IDENTITY_MISMATCH");
                }
                if (!materialTypeId.equals(spec.getMaterialTypeId())) {
                    throw new BusinessException(409, "采购包装规格与请购物料不匹配").withHint("请为该请购物料重新选择采购规格")
                            .withCode("PURCHASE_PACKAGING_SPEC_IDENTITY_MISMATCH");
                }
                dto.setSupplierMaterialId(spec.getSupplierMaterialId());
                dto.setPurchasePackagingSpecId(selection.getPurchasePackagingSpecId());
                dto.setMaterialPackagingSpecId(selection.getMaterialPackagingSpecId());
                if (!Boolean.TRUE.equals(spec.getActive())) {
                    throw new BusinessException(409, "采购包装规格已停用或与供应关系不匹配").withHint("请刷新后选择启用的采购包装规格")
                            .withCode("PURCHASE_PACKAGING_SPEC_INACTIVE")
                            .withHintTarget("purchasePackagingSpecId");
                }
                // Unit and conversion are authoritative master data, never client input.
                dto.setUnit(spec.getPurchasePackageUnit());
                dto.setQuantityUnit(spec.getPurchasePackageUnit());
                dto.setPriceUnit(spec.getPurchasePackageUnit());
                String quantityUnit = stringOrNull(item.get("quantityUnit"));
                if (quantityUnit == null || quantityUnit.isBlank()) quantityUnit = stringOrNull(item.get("unit"));
                boolean baseUnit = equivalentUnit(factoryId, quantityUnit, spec.getInventoryBaseUnit());
                boolean packageUnit = equivalentUnit(factoryId, quantityUnit, spec.getPurchasePackageUnit());
                if (!baseUnit && !packageUnit) {
                    throw new BusinessException(409, "请购数量单位与当前采购包装规格不匹配").withHint("请选择与请购数量单位一致的包装或基本单位")
                            .withCode("PURCHASE_REQUISITION_UNIT_MISMATCH");
                }
                BigDecimal factor = spec.getConversionFactor();
                if (factor == null || factor.signum() <= 0) {
                    throw new BusinessException(409, "采购包装规格缺少有效换算系数").withHint("请在供应关系中维护大于零的换算系数")
                            .withCode("PURCHASE_PACKAGING_SPEC_INVALID");
                }
                try {
                    dto.setQuantity(quantity.divide(packageUnit ? BigDecimal.ONE : factor, 4,
                            java.math.RoundingMode.UNNECESSARY));
                } catch (ArithmeticException ex) {
                    throw new BusinessException(409, "请购数量不能按包装规格精确换算，不能安全转单").withHint("请选择可整除的包装规格，或调整请购数量后重新审批")
                            .withCode("PURCHASE_REQUISITION_QUANTITY_NOT_EXACT");
                }
                if (dto.getUnitPrice() != null) {
                    String priceUnit = stringOrNull(item.get("priceUnit"));
                    if (priceUnit == null || priceUnit.isBlank()) priceUnit = quantityUnit;
                    boolean packagePrice = equivalentUnit(factoryId, priceUnit, spec.getPurchasePackageUnit());
                    if (!packagePrice && !equivalentUnit(factoryId, priceUnit, spec.getInventoryBaseUnit())) {
                        throw new BusinessException(409, "请购计价单位与当前采购包装规格不匹配").withHint("请核对请购计价单位和采购包装规格")
                                .withCode("PURCHASE_REQUISITION_PRICE_UNIT_MISMATCH");
                    }
                    try {
                        dto.setUnitPrice(dto.getUnitPrice().multiply(packagePrice ? BigDecimal.ONE : factor)
                                .setScale(4, java.math.RoundingMode.UNNECESSARY));
                    } catch (ArithmeticException ex) {
                        throw new BusinessException(409, "请购单价换算后超过采购金额精度，不能安全转单").withHint("请选择可精确计价的包装规格，或调整请购单价后重新审批")
                                .withCode("PURCHASE_REQUISITION_PRICE_NOT_EXACT");
                    }
                }
            }
            result.add(dto);
        }
        if (result.isEmpty()) {
            throw new BusinessException(400, "请购单无有效行项目 (数量必须 > 0)")
                    .withHint("请检查请购单数量字段");
        }
        return result;
    }

    private boolean equivalentUnit(String factoryId, String left, String right) {
        return left != null && right != null && !left.isBlank() && !right.isBlank()
                && unitContractService != null && unitContractService.areEquivalent(factoryId, left, right);
    }

    private static ConvertPurchaseRequisitionRequest.LineSelection selectionFor(
            List<ConvertPurchaseRequisitionRequest.LineSelection> selections,
            int itemIndex, String materialTypeId) {
        if (selections == null || selections.isEmpty()) return null;
        ConvertPurchaseRequisitionRequest.LineSelection found = null;
        for (ConvertPurchaseRequisitionRequest.LineSelection s : selections) {
            if (s == null) continue;
            boolean indexMatches = s.getItemIndex() == null || s.getItemIndex().equals(itemIndex);
            if (!indexMatches) continue;
            if (!materialTypeId.equals(s.getMaterialTypeId())) {
                // An explicit index is a hard identity check. For the legacy
                // frontend items[] shape, materialTypeId alone is accepted only
                // when it identifies one line.
                if (s.getItemIndex() == null) continue;
                throw new BusinessException(400, "转单规格选择与请购物料不一致")
                        .withCode("PURCHASE_REQUISITION_LINE_MISMATCH");
            }
            if (found != null) {
                throw new BusinessException(400, "同一请购行不能重复选择采购包装规格")
                        .withCode("PURCHASE_REQUISITION_LINE_DUPLICATE");
            }
            found = s;
        }
        if (found != null
                && (found.getPurchasePackagingSpecId() == null
                    || found.getPurchasePackagingSpecId().isBlank())
                && (found.getSupplierMaterialId() == null
                    || found.getSupplierMaterialId().isBlank())) {
            return null;
        }
        return found;
    }

    private static String stringOrNull(Object v) {
        return v == null ? null : v.toString();
    }

    private static BigDecimal toBigDecimal(Object v) {
        if (v == null) return null;
        if (v instanceof BigDecimal) return (BigDecimal) v;
        if (v instanceof Number) return BigDecimal.valueOf(((Number) v).doubleValue());
        try {
            return new BigDecimal(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
