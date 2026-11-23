package com.cretas.aims.service.impl;

import com.cretas.aims.entity.BatchRelation;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.repository.BatchRelationRepository;
import com.cretas.aims.service.BatchRelationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 批次关联服务实现类
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2026-01-02
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BatchRelationServiceImpl implements BatchRelationService {

    private final BatchRelationRepository batchRelationRepository;

    /** 按编号取本厂关联; 别的厂的编号和不存在的编号一样是 404。 */
    private BatchRelation requireInFactory(String factoryId, String id) {
        return batchRelationRepository.findByIdAndFactoryIdAndDeletedAtIsNull(id, factoryId)
                .orElseThrow(() -> new BusinessException(404, "批次关联不存在: " + id)
                        .withHint("请刷新列表后重新选择"));
    }

    @Override
    public Page<BatchRelation> getBatchRelations(String factoryId, Pageable pageable) {
        return batchRelationRepository.findByFactoryIdAndDeletedAtIsNull(factoryId, pageable);
    }

    @Override
    public Optional<BatchRelation> getBatchRelationById(String factoryId, String id) {
        return batchRelationRepository.findByIdAndFactoryIdAndDeletedAtIsNull(id, factoryId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchRelation createBatchRelation(BatchRelation batchRelation) {
        // 检查是否已存在相同的关联
        if (existsRelation(batchRelation.getFactoryId(),
                batchRelation.getProductionBatchId(), batchRelation.getMaterialBatchId())) {
            throw new RuntimeException("批次关联已存在");
        }

        if (batchRelation.getId() == null || batchRelation.getId().isEmpty()) {
            batchRelation.setId(UUID.randomUUID().toString());
        } else if (batchRelationRepository.existsById(batchRelation.getId())) {
            // 编号来自请求体: save 遇到已有编号会改写那一行 (可能是别的厂的), 新建只能落新行
            throw new RuntimeException("批次关联已存在");
        }
        if (batchRelation.getRelationType() == null) {
            batchRelation.setRelationType("INPUT");
        }
        if (batchRelation.getVerified() == null) {
            batchRelation.setVerified(false);
        }
        if (batchRelation.getUsedAt() == null) {
            batchRelation.setUsedAt(LocalDateTime.now());
        }

        log.info("创建批次关联: productionBatchId={}, materialBatchId={}",
                batchRelation.getProductionBatchId(), batchRelation.getMaterialBatchId());
        return batchRelationRepository.save(batchRelation);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchRelation updateBatchRelation(String factoryId, String id, BatchRelation updateData) {
        BatchRelation existing = requireInFactory(factoryId, id);

        if (updateData.getQuantityUsed() != null) existing.setQuantityUsed(updateData.getQuantityUsed());
        if (updateData.getUnit() != null) existing.setUnit(updateData.getUnit());
        if (updateData.getStage() != null) existing.setStage(updateData.getStage());
        if (updateData.getRemarks() != null) existing.setRemarks(updateData.getRemarks());

        return batchRelationRepository.save(existing);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void deleteBatchRelation(String factoryId, String id) {
        BatchRelation relation = requireInFactory(factoryId, id);
        relation.setDeletedAt(LocalDateTime.now());
        batchRelationRepository.save(relation);
        log.info("删除批次关联: id={}", id);
    }

    @Override
    public List<BatchRelation> getByProductionBatchId(String factoryId, Long productionBatchId) {
        return batchRelationRepository.findByFactoryIdAndProductionBatchIdAndDeletedAtIsNull(factoryId, productionBatchId);
    }

    @Override
    public List<BatchRelation> getByMaterialBatchId(String factoryId, String materialBatchId) {
        return batchRelationRepository.findByFactoryIdAndMaterialBatchIdAndDeletedAtIsNull(factoryId, materialBatchId);
    }

    @Override
    public List<BatchRelation> traceForward(String factoryId, String materialBatchId) {
        log.info("正向追溯: materialBatchId={}", materialBatchId);
        return batchRelationRepository.traceForward(factoryId, materialBatchId);
    }

    @Override
    public List<BatchRelation> traceBackward(String factoryId, Long productionBatchId) {
        log.info("反向追溯: productionBatchId={}", productionBatchId);
        return batchRelationRepository.traceBackward(factoryId, productionBatchId);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public BatchRelation verifyRelation(String factoryId, String id, Long verifiedBy) {
        BatchRelation relation = requireInFactory(factoryId, id);
        relation.setVerified(true);
        relation.setVerifiedAt(LocalDateTime.now());
        relation.setVerifiedBy(verifiedBy);
        log.info("验证批次关联: id={}, verifiedBy={}", id, verifiedBy);
        return batchRelationRepository.save(relation);
    }

    @Override
    public boolean existsRelation(String factoryId, Long productionBatchId, String materialBatchId) {
        return batchRelationRepository.existsByFactoryIdAndProductionBatchIdAndMaterialBatchIdAndDeletedAtIsNull(
                factoryId, productionBatchId, materialBatchId);
    }

    @Override
    public List<BatchRelation> getUnverifiedRelations(String factoryId) {
        return batchRelationRepository.findByFactoryIdAndVerifiedFalseAndDeletedAtIsNull(factoryId);
    }
}
