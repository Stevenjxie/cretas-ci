package com.cretas.aims.repository;

import com.cretas.aims.entity.QualityDefectItem;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface QualityDefectItemRepository extends JpaRepository<QualityDefectItem, UUID> {
    List<QualityDefectItem> findByFactoryIdOrderByCode(String factoryId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<QualityDefectItem> findByFactoryIdAndId(String factoryId, UUID id);

    @Lock(LockModeType.PESSIMISTIC_READ)
    List<QualityDefectItem> findByFactoryIdAndIdInOrderById(String factoryId, Collection<UUID> ids);
}
