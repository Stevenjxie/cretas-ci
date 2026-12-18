package com.cretas.aims.service.supplier;

import com.cretas.aims.dto.supplier.SupplierMaterialPurchaseSpecDTO;
import com.cretas.aims.dto.supplier.SupplierMaterialPurchaseSpecRequest;
import com.cretas.aims.entity.RawMaterialType;
import com.cretas.aims.entity.SupplierMaterial;
import com.cretas.aims.entity.SupplierMaterialPurchaseSpec;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.RawMaterialTypeRepository;
import com.cretas.aims.repository.SupplierMaterialPurchaseSpecRepository;
import com.cretas.aims.repository.SupplierMaterialRepository;
import com.cretas.aims.service.unit.UnitContractService;
import com.cretas.aims.service.unit.UnitUsageScope;
import com.cretas.aims.service.material.MaterialReferenceWriteGuard;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;

@Service
@RequiredArgsConstructor
public class SupplierMaterialPurchaseSpecServiceImpl implements SupplierMaterialPurchaseSpecService {
    private final SupplierMaterialPurchaseSpecRepository repository;
    private final SupplierMaterialRepository relationRepository;
    private final RawMaterialTypeRepository materialRepository;
    private final UnitContractService unitContractService;
    private final MaterialReferenceWriteGuard materialReferenceWriteGuard;
    private final EntityManager entityManager;

    @Override @Transactional(readOnly = true)
    public List<SupplierMaterialPurchaseSpecDTO> list(String factoryId, String supplierId, String relationId) {
        SupplierMaterial relation = ownedRelation(factoryId, supplierId, relationId);
        return repository.findByFactoryIdAndSupplierMaterialIdOrderByActiveDescDefaultSpecDescCreatedAtDesc(factoryId, relationId)
                .stream().map(spec -> withDerivedPrice(toDto(spec), spec, relation)).toList();
    }

    /**
     * 规格没有自己的报价时, 用**本规格行自己声明的换算系数**把供应关系上的采购价折到该规格的包装单位。
     *
     * <p>客户 2026-07-30 表格第 38 行: 配了采购规格后计价单位变成「箱」, 而供应关系价是「元/kg」,
     * 前端 {@code applyRelationPrice} 单位不等就把价清空 —— 于是「设完换算规格反而不带价了」。
     *
     * <p>刻意只认两种情形, 跨不过去就留 null:
     * <ul>
     *   <li>关系价单位 == 规格包装单位 → 原样带过来 (<b>不能再乘一次系数</b>)</li>
     *   <li>关系价单位 == 规格库存基本单位 → 价 × 本规格的 conversionFactor</li>
     * </ul>
     * 不引入通用单位引擎: 换算依据必须是这一行自己写着的「1 箱 = N kg」, 否则就是替用户猜价格。
     */
    private SupplierMaterialPurchaseSpecDTO withDerivedPrice(SupplierMaterialPurchaseSpecDTO dto,
                                                             SupplierMaterialPurchaseSpec spec,
                                                             SupplierMaterial relation) {
        if (spec.getQuotedPrice() != null) return dto;          // 有自己的报价, 不推导

        // ⚠️ 推导本身在 PurchasePriceDerivation —— 物料侧包装换算走的是另一条读取路径,
        // 两边必须是同一份定义, 否则一定漂 (物料侧那条 2026-08-19 才补上)。
        PurchasePriceDerivation.Derived derived = PurchasePriceDerivation.derive(
                relation.getDefaultPurchasePrice(),
                relation.getPurchaseUnit(),
                spec.getPurchasePackageUnit(),
                spec.getInventoryBaseUnit(),
                spec.getConversionFactor());
        if (derived != null) {
            dto.setDerivedPrice(derived.price());
            dto.setDerivedPriceUnit(derived.unit());
            dto.setDerivedPriceSource(derived.source());
        }
        return dto;
    }

    @Override @Transactional
    public SupplierMaterialPurchaseSpecDTO create(String factoryId, String supplierId, String relationId,
                                                   SupplierMaterialPurchaseSpecRequest request) {
        SupplierMaterial relation = ownedRelation(factoryId, supplierId, relationId);
        if (!Boolean.TRUE.equals(relation.getActive())) throw new BusinessException(409, "供应关系已停用，不能新增采购包装规格");
        String materialTypeId = relation.getMaterialTypeId();
        requireMaterialReference(materialTypeId);
        materialReferenceWriteGuard.lockActive(factoryId, List.of(materialTypeId));
        refreshRelation(relation);
        verifyRelationUnchanged(factoryId, supplierId, materialTypeId, relation);
        RawMaterialType material = ownedMaterial(factoryId, relation.getMaterialTypeId());
        SupplierMaterialPurchaseSpec spec = new SupplierMaterialPurchaseSpec();
        spec.setFactoryId(factoryId);
        spec.setSupplierMaterialId(relationId);
        spec.setMaterialTypeId(material.getId());
        apply(factoryId, material, spec, request);
        String name = spec.getName();
        boolean activeNameExists = repository.findByFactoryIdAndSupplierMaterialIdAndActiveTrue(factoryId, relationId)
                .stream().anyMatch(existing -> name.equals(existing.getName()));
        if (activeNameExists) {
            throw new BusinessException(409, "该供应关系下已存在同名采购包装规格").withHint("请更换规格名称或启用已有规格").withHintTarget("name");
        }
        var archived = repository.findByIdentityIncludingArchived(factoryId, relationId, name);
        if (archived.isPresent() && (archived.get().isDeleted()
                || !Boolean.TRUE.equals(archived.get().getActive()))) {
            SupplierMaterialPurchaseSpec restored = archived.get();
            restored.restore();
            restored.setActive(true);
            restored.setFactoryId(factoryId);
            restored.setSupplierMaterialId(relationId);
            restored.setMaterialTypeId(material.getId());
            apply(factoryId, material, restored, request);
            enforceDefault(factoryId, relationId, restored);
            return toDto(repository.saveAndFlush(restored));
        }
        enforceDefault(factoryId, relationId, spec);
        return toDto(repository.saveAndFlush(spec));
    }

    @Override @Transactional
    public SupplierMaterialPurchaseSpecDTO update(String factoryId, String supplierId, String relationId, String specId,
                                                   SupplierMaterialPurchaseSpecRequest request) {
        SupplierMaterial relation = ownedRelation(factoryId, supplierId, relationId);
        String materialTypeId = relation.getMaterialTypeId();
        requireMaterialReference(materialTypeId);
        materialReferenceWriteGuard.lockActive(factoryId, List.of(materialTypeId));
        refreshRelation(relation);
        verifyRelationUnchanged(factoryId, supplierId, materialTypeId, relation);
        SupplierMaterialPurchaseSpec spec = ownedSpec(factoryId, relationId, specId);
        if (!materialTypeId.equals(spec.getMaterialTypeId())) throw materialReferenceConflict();
        if (request.getVersion() != null && !request.getVersion().equals(spec.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(SupplierMaterialPurchaseSpec.class, specId);
        }
        apply(factoryId, ownedMaterial(factoryId, relation.getMaterialTypeId()), spec, request);
        enforceDefault(factoryId, relationId, spec);
        return toDto(repository.saveAndFlush(spec));
    }

    @Override @Transactional
    public SupplierMaterialPurchaseSpecDTO deactivate(String factoryId, String supplierId, String relationId,
                                                       String specId, Long version) {
        ownedRelation(factoryId, supplierId, relationId);
        SupplierMaterialPurchaseSpec spec = ownedSpec(factoryId, relationId, specId);
        if (version != null && !version.equals(spec.getVersion())) {
            throw new ObjectOptimisticLockingFailureException(SupplierMaterialPurchaseSpec.class, specId);
        }
        if (!Boolean.TRUE.equals(spec.getActive())) return toDto(spec);
        spec.setActive(false);
        spec.setDefaultSpec(false);
        return toDto(repository.save(spec));
    }

    private void apply(String factoryId, RawMaterialType material, SupplierMaterialPurchaseSpec spec,
                       SupplierMaterialPurchaseSpecRequest request) {
        String packageUnit = canonical(factoryId, request.getPurchasePackageUnit(),
                UnitUsageScope.PURCHASE_QUANTITY, "purchasePackageUnit");
        String inventoryUnit = canonical(factoryId, request.getInventoryBaseUnit(),
                UnitUsageScope.INVENTORY_QUANTITY, "inventoryBaseUnit");
        String materialUnit = canonical(factoryId, material.getUnit(),
                UnitUsageScope.INVENTORY_QUANTITY, "materialTypeId");
        if (!materialUnit.equals(inventoryUnit)) {
            throw new BusinessException(400, "库存基本单位必须与物料主数据单位一致")
                    .withCode("PURCHASE_SPEC_BASE_UNIT_MISMATCH").withHintTarget("inventoryBaseUnit");
        }
        spec.setName(request.getName().trim());
        spec.setPurchasePackageUnit(packageUnit);
        spec.setInventoryBaseUnit(inventoryUnit);
        if (request.getFactor() == null || request.getFactor().compareTo(java.math.BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "采购包装换算系数必须大于0")
                    .withCode("PURCHASE_SPEC_FACTOR_INVALID")
                    .withHintTarget("factor");
        }
        if (request.getQuotedPrice() != null
                && request.getQuotedPrice().compareTo(java.math.BigDecimal.ZERO) <= 0) {
            throw new BusinessException(400, "采购规格报价必须大于0")
                    .withCode("PURCHASE_SPEC_PRICE_INVALID")
                    .withHintTarget("quotedPrice");
        }
        spec.setConversionFactor(request.getFactor());
        // 19②: 含税是人填的权威值, 未税由物料税率派生。
        if (request.getTaxIncludedQuotedPrice() != null) {
            spec.setTaxIncludedQuotedPrice(request.getTaxIncludedQuotedPrice());
            java.math.BigDecimal derived = SupplierTaxInclusivePricing.deriveUntaxed(
                    request.getTaxIncludedQuotedPrice(), material);
            if (derived != null) {
                spec.setQuotedPrice(derived);
            }
            // derived == null ⇒ 物料无税率, 算不出未税 ⇒ ⛔ 不动既有未税值。
        } else {
            // ⚠️ 这里保持**既有语义**: 规格侧的 quotedPrice 一直是无条件赋值,
            //    null 即清空(见 #457 把这条钉住的那两个用例)。⛔ 本批次不改它 ——
            //    「null 到底是不修改还是清空」是 #457 登记的独立契约问题, 那是另一条线。
            spec.setQuotedPrice(request.getQuotedPrice());
        }
        // 🔒 见 SupplierMaterialServiceImpl.SUPPLIER_MATERIAL_CURRENCY 的裁定说明 (缺陷 21)。
        //    ⚠️ 这两处是同一条口径的两个承载点, ⛔ 不要只改一处。
        spec.setCurrency(SupplierMaterialServiceImpl.SUPPLIER_MATERIAL_CURRENCY);
        // 🔒 缺陷 16 phase 1: minOrderQuantity/leadTimeDays 已从规格移除 —— 见实体注释。
        if (request.getDefaultSpec() != null) spec.setDefaultSpec(request.getDefaultSpec());
        else if (spec.getDefaultSpec() == null) spec.setDefaultSpec(false);
        if (request.getActive() != null) spec.setActive(request.getActive());
        else if (spec.getActive() == null) spec.setActive(true);
        if (!Boolean.TRUE.equals(spec.getActive())) spec.setDefaultSpec(false);
    }

    private void enforceDefault(String factoryId, String relationId, SupplierMaterialPurchaseSpec target) {
        if (!Boolean.TRUE.equals(target.getDefaultSpec()) || !Boolean.TRUE.equals(target.getActive())) return;
        List<SupplierMaterialPurchaseSpec> active = repository
                .findByFactoryIdAndSupplierMaterialIdAndActiveTrueOrderByCreatedAtAsc(factoryId, relationId);
        active.stream().filter(x -> !java.util.Objects.equals(x.getId(), target.getId()))
                .filter(x -> Boolean.TRUE.equals(x.getDefaultSpec())).forEach(x -> x.setDefaultSpec(false));
        repository.saveAll(active);
    }

    private SupplierMaterial ownedRelation(String factoryId, String supplierId, String relationId) {
        SupplierMaterial relation = relationRepository.findByIdAndFactoryId(relationId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "供应关系不存在"));
        if (!supplierId.equals(relation.getSupplierId())) throw new BusinessException(403, "供应关系不属于该供应商");
        return relation;
    }
    private void verifyRelationUnchanged(String factoryId, String supplierId, String materialTypeId,
                                         SupplierMaterial relation) {
        if (!factoryId.equals(relation.getFactoryId()) || !supplierId.equals(relation.getSupplierId())
                || !Boolean.TRUE.equals(relation.getActive()) || relation.getDeletedAt() != null
                || !materialTypeId.equals(relation.getMaterialTypeId())) {
            throw materialReferenceConflict();
        }
    }
    private void requireMaterialReference(String materialTypeId) {
        if (materialTypeId == null || materialTypeId.isBlank()) throw materialReferenceConflict();
    }
    private void refreshRelation(SupplierMaterial relation) {
        try {
            entityManager.refresh(relation, LockModeType.PESSIMISTIC_WRITE);
        } catch (EntityNotFoundException error) {
            throw materialReferenceConflict();
        }
    }
    private BusinessException materialReferenceConflict() {
        return new BusinessException(409, "供应物料引用在写入期间发生变化")
                .withCode("MATERIAL_REFERENCE_CONFLICT")
                .withHint("请刷新供应物料列表，重新选择有效的供应物料后再保存采购规格");
    }
    private RawMaterialType ownedMaterial(String factoryId, String materialTypeId) {
        RawMaterialType material = materialRepository.findById(materialTypeId)
                .orElseThrow(() -> new BusinessException(404, "物料不存在"));
        if (!factoryId.equals(material.getFactoryId())) throw new BusinessException(403, "物料不属于当前工厂");
        return material;
    }
    private SupplierMaterialPurchaseSpec ownedSpec(String factoryId, String relationId, String specId) {
        SupplierMaterialPurchaseSpec spec = repository.findByIdAndFactoryId(specId, factoryId)
                .orElseThrow(() -> new BusinessException(404, "采购包装规格不存在"));
        if (!relationId.equals(spec.getSupplierMaterialId())) throw new BusinessException(403, "采购包装规格不属于该供应关系");
        return spec;
    }
    private String canonical(String factoryId, String unit, UnitUsageScope usageScope, String hintTarget) {
        var normalized = unitContractService.normalize(factoryId, unit);
        if (!normalized.recognized()) throw new BusinessException(400, "未登记的计量单位: " + unit);
        if (!unitContractService.supportsUsage(factoryId, normalized.code(), usageScope)) {
            throw new BusinessException(400, "该计量单位不允许用于当前采购规格字段: " + normalized.code())
                    .withCode("PURCHASE_SPEC_UNIT_SCOPE_INVALID")
                    .withHintTarget(hintTarget);
        }
        return normalized.code();
    }
    private SupplierMaterialPurchaseSpecDTO toDto(SupplierMaterialPurchaseSpec s) {
        return SupplierMaterialPurchaseSpecDTO.builder().id(s.getId()).supplierMaterialId(s.getSupplierMaterialId())
                .materialTypeId(s.getMaterialTypeId()).name(s.getName()).purchasePackageUnit(s.getPurchasePackageUnit())
                .inventoryBaseUnit(s.getInventoryBaseUnit()).factor(s.getConversionFactor()).quotedPrice(s.getQuotedPrice())
                .taxIncludedQuotedPrice(s.getTaxIncludedQuotedPrice())
                .quotedPriceUnit(s.getPurchasePackageUnit())
                .currency(s.getCurrency())
                .defaultSpec(s.getDefaultSpec()).active(s.getActive()).version(s.getVersion()).build();
    }
}
