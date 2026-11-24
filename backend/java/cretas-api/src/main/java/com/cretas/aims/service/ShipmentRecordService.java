package com.cretas.aims.service;

import com.cretas.aims.entity.ShipmentRecord;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.repository.ShipmentRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 出货记录服务层
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Service
@RequiredArgsConstructor
public class ShipmentRecordService {

    private final ShipmentRecordRepository shipmentRecordRepository;
    private final CustomerRepository customerRepository;

    /**
     * 分页查询工厂出货记录
     */
    public Page<ShipmentRecord> getByFactoryId(String factoryId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size);
        Page<ShipmentRecord> result = shipmentRecordRepository
                .findByFactoryIdOrderByShipmentDateDesc(factoryId, pageable);
        fillCustomerNames(factoryId, result.getContent());
        return result;
    }

    /**
     * 按状态分页查询
     */
    /**
     * 按客户 / 状态 / 出货日期筛选 (每个可选, null = 不限), 在分页之前由数据库过滤; page 从 0 开始。
     */
    public Page<ShipmentRecord> searchFiltered(String factoryId, String customerId, String status,
                                               LocalDate shipmentDateFrom, LocalDate shipmentDateTo,
                                               int page, int size) {
        if (shipmentDateFrom != null && shipmentDateTo != null && shipmentDateFrom.isAfter(shipmentDateTo)) {
            throw new com.cretas.aims.exception.BusinessException(400,
                    "出货日期范围不成立: 开始 " + shipmentDateFrom + " 晚于结束 " + shipmentDateTo)
                    .withHint("请把开始日期改成不晚于结束日期");
        }
        Page<ShipmentRecord> result = shipmentRecordRepository.searchFiltered(factoryId, customerId, status,
                shipmentDateFrom, shipmentDateTo, PageRequest.of(page, size));
        fillCustomerNames(factoryId, result.getContent());
        return result;
    }

    public Page<ShipmentRecord> getByFactoryIdAndStatus(String factoryId, String status, int page, int size) {
        Pageable pageable = PageRequest.of(page, size);
        Page<ShipmentRecord> result = shipmentRecordRepository
                .findByFactoryIdAndStatusOrderByShipmentDateDesc(factoryId, status, pageable);
        fillCustomerNames(factoryId, result.getContent());
        return result;
    }

    /**
     * 批量补本厂客户名（含已删除的历史客户），查不到时留空。
     */
    private void fillCustomerNames(String factoryId, List<ShipmentRecord> records) {
        var ids = records.stream()
                .map(ShipmentRecord::getCustomerId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return;
        }
        var nameById = customerRepository.findDocumentCustomerNames(factoryId, ids).stream()
                .collect(Collectors.toMap(CustomerRepository.DocumentCustomerName::getId,
                        CustomerRepository.DocumentCustomerName::getName));
        records.forEach(r -> r.setCustomerName(nameById.get(r.getCustomerId())));
    }


    /**
     * 按客户查询
     */
    public List<ShipmentRecord> getByCustomer(String factoryId, String customerId) {
        List<ShipmentRecord> result = shipmentRecordRepository.findByFactoryIdAndCustomerIdOrderByShipmentDateDesc(factoryId, customerId);
        fillCustomerNames(factoryId, result);
        return result;
    }

    /**
     * 按日期范围查询
     */
    public List<ShipmentRecord> getByDateRange(String factoryId, LocalDate startDate, LocalDate endDate) {
        List<ShipmentRecord> result = shipmentRecordRepository.findByFactoryIdAndDateRange(factoryId, startDate, endDate);
        fillCustomerNames(factoryId, result);
        return result;
    }

    /**
     * 统计出货数量
     */
    public long countByFactoryId(String factoryId) {
        return shipmentRecordRepository.countByFactoryId(factoryId);
    }

    /**
     * 统计指定状态的出货数量
     */
    public long countByStatus(String factoryId, String status) {
        return shipmentRecordRepository.countByFactoryIdAndStatus(factoryId, status);
    }

    /**
     * 根据ID和工厂ID获取出货记录（工厂隔离）
     */
    public Optional<ShipmentRecord> getByIdAndFactoryId(String id, String factoryId) {
        Optional<ShipmentRecord> found = shipmentRecordRepository.findByIdAndFactoryId(id, factoryId);
        found.ifPresent(r -> fillCustomerNames(factoryId, List.of(r)));
        return found;
    }

    /**
     * 根据出货单号和工厂ID获取（工厂隔离）
     */
    public Optional<ShipmentRecord> getByShipmentNumberAndFactoryId(String shipmentNumber, String factoryId) {
        return shipmentRecordRepository.findByShipmentNumberAndFactoryId(shipmentNumber, factoryId);
    }

    /**
     * 根据物流单号和工厂ID获取（工厂隔离）
     */
    public Optional<ShipmentRecord> getByTrackingNumberAndFactoryId(String trackingNumber, String factoryId) {
        return shipmentRecordRepository.findByTrackingNumberAndFactoryId(trackingNumber, factoryId);
    }
}
