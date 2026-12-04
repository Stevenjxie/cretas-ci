package com.cretas.aims.service.impl;

import com.cretas.aims.dto.common.PageRequest;
import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.common.ImportResult;
import com.cretas.aims.dto.customer.CustomerExportDTO;
import com.cretas.aims.dto.customer.CreateCustomerRequest;
import com.cretas.aims.dto.customer.UpdateCustomerRequest;
import com.cretas.aims.dto.customer.CustomerDTO;
import com.cretas.aims.entity.Customer;
import com.cretas.aims.entity.CustomerSalesUserHistory;
import com.cretas.aims.enums.ErrorCode;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.exception.EntityNotFoundException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.mapper.CustomerMapper;
import com.cretas.aims.repository.CustomerRepository;
import com.cretas.aims.security.ArApAmountAccess;
import com.cretas.aims.security.CounterpartyAmountWriteGate;
import com.cretas.aims.security.DataScopeContext;
import com.cretas.aims.security.DataScopeResolver;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.service.CustomerService;
import com.cretas.aims.annotation.DataScope;
import com.cretas.aims.utils.ExcelUtil.ExcelRow;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;
/**
 * 客户服务实现
 *
 * @author Cretas Team
 * @version 1.0.0
 * @since 2025-01-09
 */
@Service
public class CustomerServiceImpl implements CustomerService {
    private static final Logger log = LoggerFactory.getLogger(CustomerServiceImpl.class);

    private final CustomerRepository customerRepository;
    private final CustomerMapper customerMapper;
    private final com.cretas.aims.utils.ExcelUtil excelUtil;

    /** Canvas V2: DB-driven validation rules */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.engine.ValidationRuleEvaluator validationRuleEvaluator;

    /** Sprint 4 W1 S-CUSTOMER-TAB-1: tab 20 业务员变更 history (field injection — constructor manual) */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.CustomerSalesUserHistoryRepository salesUserHistoryRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cretas.aims.service.inventory.CounterpartyLedgerSummaryService ledgerSummaryService;

    /** Sprint 6 W2-B: 数据权限解析器 (optional — 模块未部署时 fallback ALL behavior). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DataScopeResolver dataScopeResolver;

    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.security.BusinessRowScope businessRowScope;

    /** SEC-CUST-ASSIGN-SALES-1202: 改业务员时校验新业务员属本厂且在职。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.repository.UserRepository userRepository;

    /**
     * SEC-CREDIT-WRITE-AMOUNT-1202: credit limit / balance / credit status writes go through
     * {@link CounterpartyAmountWriteGate} with the same decision the read projection uses. Missing ⇒ every
     * write of those fields is refused (fail closed); requests that do not write them are unaffected.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ArApAmountAccess arApAmountAccess;

    /** Create: a value that is not the create default (credit limit 0/absent, status NORMAL) is a write. */
    private void requireCreateAmountWrites(String factoryId, CreateCustomerRequest request) {
        CounterpartyAmountWriteGate.require(arApAmountAccess, factoryId,
                CounterpartyAmountWriteGate.change(CounterpartyAmountWriteGate.CREDIT_LIMIT,
                        request.getCreditLimit(), BigDecimal.ZERO),
                CounterpartyAmountWriteGate.change(CounterpartyAmountWriteGate.CREDIT_STATUS,
                        request.getCreditStatus(), com.cretas.aims.entity.enums.CreditStatus.NORMAL));
    }

    // Manual constructor (Lombok @RequiredArgsConstructor not working)
    public CustomerServiceImpl(CustomerRepository customerRepository, CustomerMapper customerMapper,
                              com.cretas.aims.utils.ExcelUtil excelUtil) {
        this.customerRepository = customerRepository;
        this.customerMapper = customerMapper;
        this.excelUtil = excelUtil;
    }

    private void runConfiguredValidation(String factoryId, String operation, java.util.Map<String, Object> context) {
        if (validationRuleEvaluator == null) return;
        try {
            validationRuleEvaluator.validate(factoryId, "customer", operation, context);
        } catch (com.cretas.aims.exception.BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Canvas validation non-blocking error: {}", e.getMessage());
        }
    }

    @Override
    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "customerList", key = "#factoryId"),
        @CacheEvict(value = "customerStats", key = "#factoryId")
    })
    public CustomerDTO createCustomer(String factoryId, CreateCustomerRequest request, Long userId) {
        requireCreateAmountWrites(factoryId, request);
        runConfiguredValidation(factoryId, "CREATE", java.util.Map.of(
            "customerName", request.getName() != null ? request.getName() : ""));
        log.info("创建客户: factoryId={}, name={}", factoryId, request.getName());
        // 检查客户名称是否重复
        if (customerRepository.existsByFactoryIdAndName(factoryId, request.getName())) {
            throw new BusinessException(409, "客户名称已存在")
                    .withHint("请使用其他客户名称").withHintTarget("customerName");
        }
        // 创建客户实体
        Customer customer = customerMapper.toEntity(request, factoryId, userId);
        // 生成UUID作为ID
        //customer.setId(java.util.UUID.randomUUID().toString());
        // 确保客户代码唯一
        String baseCode = "CUS";//customer.getCustomerCode();
        int counter = 0;
        while (customerRepository.existsByCustomerCode(customer.getCustomerCode())) {
            counter++;
            customer.setCustomerCode(baseCode + "-" + counter);
        }
        // 保存客户
        customer = customerRepository.save(customer);
        log.info("客户创建成功: id={}, code={}", customer.getId(), customer.getCustomerCode());
        return customerMapper.toDTO(customer);
    }

    @Override
    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "customerList", key = "#factoryId"),
        @CacheEvict(value = "customerStats", key = "#factoryId")
    })
    public CustomerDTO updateCustomer(String factoryId, String customerId, UpdateCustomerRequest request) {
        runConfiguredValidation(factoryId, "UPDATE", java.util.Map.of(
            "customerId", customerId,
            "customerName", request.getName() != null ? request.getName() : ""));
        log.info("更新客户: factoryId={}, customerId={}", factoryId, customerId);
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, customer.getCreatedBy(), "customers");
        // SEC-CREDIT-WRITE-AMOUNT-1202: one amount write without the amount view rejects the whole request.
        // P2-3: a credit limit sent as 0 by a caller without the view (old App echo) is dropped, stored value stays;
        // credit status is not an amount and keeps the plain rule.
        CounterpartyAmountWriteGate.require(arApAmountAccess, factoryId,
                CounterpartyAmountWriteGate.savedAmount(CounterpartyAmountWriteGate.CREDIT_LIMIT,
                        request.getCreditLimit(), customer.getCreditLimit(), () -> request.setCreditLimit(null)),
                CounterpartyAmountWriteGate.change(CounterpartyAmountWriteGate.CREDIT_STATUS,
                        request.getCreditStatus(), customer.getCreditStatus()));
        // Optimistic lock: compare client-supplied version against DB version.
        // Note: we can't just setVersion() on the managed entity — Hibernate locks its
        // dirty-check against the version observed at findById time, so setVersion()
        // is silently ignored for UPDATE conflict detection. Manual compare instead.
        if (request.getVersion() != null && !request.getVersion().equals(customer.getVersion())) {
            throw new org.springframework.orm.ObjectOptimisticLockingFailureException(
                Customer.class, customerId);
        }
        // 检查名称是否与其他客户重复
        if (request.getName() != null && !request.getName().equals(customer.getName())) {
            if (customerRepository.existsByFactoryIdAndNameAndIdNot(factoryId, request.getName(), customerId)) {
                throw new BusinessException(409, "客户名称已存在")
                    .withHint("请使用其他客户名称").withHintTarget("customerName");
            }
        }
        // 更新客户信息
        customerMapper.updateEntity(customer, request);
        customer = customerRepository.save(customer);
        log.info("客户更新成功: id={}", customer.getId());
        return customerMapper.toDTO(customer);
    }

    @Override
    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "customerList", key = "#factoryId"),
        @CacheEvict(value = "customerStats", key = "#factoryId")
    })
    public void deleteCustomer(String factoryId, String customerId) {
        log.info("删除客户: factoryId={}, customerId={}", factoryId, customerId);
        Customer customer = customerRepository.findForDeletion(factoryId, customerId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, customer.getCreatedBy(), "customers");
        List<String> references = customerRepository.findDeletionReferences(factoryId, customerId).stream()
                .map(ref -> deletionReference(ref.getDocumentKey(), ref.getQuantity()))
                .collect(Collectors.toCollection(ArrayList::new));
        if (customerRepository.hasLegacyPrepaymentTable()) {
            long count = customerRepository.countLegacyPrepayments(factoryId, customerId);
            if (count > 0) {
                references.add(deletionReference("legacyPrepayment", count));
            }
        }
        if (!references.isEmpty()) {
            throw new BusinessException(409, ErrorMessages.text("customer.delete.references",
                    "references", String.join(ErrorMessages.text("customer.delete.separator"), references)))
                    .withHint(ErrorMessages.text("customer.delete.hint"));
        }
        customer.setDeletedAt(LocalDateTime.now());
        log.info("客户删除成功: id={}", customerId);
    }

    private String deletionReference(String documentKey, long count) {
        return ErrorMessages.text("customer.delete.referenceCount",
                "document", ErrorMessages.text("customer.delete.document." + documentKey),
                "count", Long.toString(count));
    }

    @Override
    public CustomerDTO getCustomerById(String factoryId, String customerId) {
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        DataScopeResolver.requireRecordAccess(dataScopeResolver, factoryId, customer.getCreatedBy(), "customers");
        return customerMapper.toDTO(customer);
    }

    @Override
    public PageResponse<CustomerDTO> getCustomerList(String factoryId, PageRequest pageRequest) {
        return getCustomerList(factoryId, pageRequest, null);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<CustomerDTO> getCustomerListInActorScope(String factoryId, PageRequest request) {
        List<Long> owners = trustedCustomerOwners(factoryId);
        Pageable pageable = org.springframework.data.domain.PageRequest.of(request.getPage() - 1, request.getSize(),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Customer> rows = customerRowsForOwners(factoryId, null, pageable, owners);
        return PageResponse.of(rows.getContent().stream().map(customerMapper::toDTO).toList(),
                request.getPage(), request.getSize(), rows.getTotalElements());
    }

    @Override
    public PageResponse<CustomerDTO> getCustomerList(String factoryId, PageRequest pageRequest, String keyword) {
        return getCustomerList(factoryId, pageRequest, keyword, null, null, null);
    }

    @Override
    @DataScope("created_by")  // Sprint 6 W2-B — RBAC 第 2 维 (数据权限) sweep
    public PageResponse<CustomerDTO> getCustomerList(String factoryId, PageRequest pageRequest, String keyword,
                                                     com.cretas.aims.entity.enums.CustomerStatus customerStatus,
                                                     com.cretas.aims.entity.enums.CustomerImportance importance,
                                                     com.cretas.aims.entity.enums.CustomerSource source) {
        org.springframework.data.domain.PageRequest pageable = org.springframework.data.domain.PageRequest.of(
                pageRequest.getPage() - 1,
                pageRequest.getSize(),
                Sort.by(Sort.Direction.DESC, "createdAt")
        );
        // Sprint 4 W2 S-CRM-FULL-1: keyword 为空时传 null 给 repository (走 IS NULL 分支).
        String escapedKeyword = (keyword != null && !keyword.trim().isEmpty())
                ? com.cretas.aims.util.SqlLikeEscaper.escape(keyword.trim())
                : null;

        // Sprint 6 W2-B: 应用 DataScope filter — SELF / SELF_AND_BELOW / DEPT_AND_BELOW.
        // ALL scope (默认 / factory_super_admin) 走原 path. DB-side filter, 无 in-memory.
        DataScopeContext dsCtx = DataScopeContext.current();
        Page<Customer> customerPage = dispatchByScope(dsCtx, factoryId, escapedKeyword,
                customerStatus, importance, source, pageable);

        List<CustomerDTO> customerDTOs = customerPage.getContent().stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
        PageResponse<CustomerDTO> response = new PageResponse<>();
        response.setContent(customerDTOs);
        response.setPage(pageRequest.getPage());
        response.setSize(pageRequest.getSize());
        response.setTotalElements(customerPage.getTotalElements());
        response.setTotalPages(customerPage.getTotalPages());
        response.setFirst(customerPage.isFirst());
        response.setLast(customerPage.isLast());
        return response;
    }

    /**
     * Sprint 6 W2-B — dispatch query based on {@link DataScopeContext} scope:
     * <ul>
     *   <li>SELF                → searchByFiltersPagedAndCreatedBy (single createdBy)</li>
     *   <li>SELF_AND_BELOW /
     *       DEPT_AND_BELOW      → searchByFiltersPagedAndCreatedByIn (chain)</li>
     *   <li>ALL / CUSTOM / null → searchByFiltersPaged (legacy 行为)</li>
     * </ul>
     */
    private Page<Customer> dispatchByScope(DataScopeContext dsCtx,
                                            String factoryId,
                                            String escapedKeyword,
                                            com.cretas.aims.entity.enums.CustomerStatus customerStatus,
                                            com.cretas.aims.entity.enums.CustomerImportance importance,
                                            com.cretas.aims.entity.enums.CustomerSource source,
                                            Pageable pageable) {
        if (dsCtx == null || !dsCtx.isFiltered() || dsCtx.getUserId() == null) {
            return customerRepository.searchByFiltersPaged(
                    factoryId, escapedKeyword, customerStatus, importance, source, pageable);
        }
        com.cretas.aims.entity.enums.DataScope scope = dsCtx.getScope();
        if (scope == com.cretas.aims.entity.enums.DataScope.SELF) {
            log.debug("DataScope SELF for customers: created_by={}", dsCtx.getUserId());
            return customerRepository.searchByFiltersPagedAndCreatedBy(
                    factoryId, escapedKeyword, customerStatus, importance, source,
                    dsCtx.getUserId(), pageable);
        }
        if (scope == com.cretas.aims.entity.enums.DataScope.SELF_AND_BELOW
                || scope == com.cretas.aims.entity.enums.DataScope.DEPT_AND_BELOW) {
            List<Long> chain = dataScopeResolver != null
                    ? dataScopeResolver.resolveCreatedByChain(dsCtx)
                    : List.of(dsCtx.getUserId());
            if (chain == null || chain.isEmpty()) {
                chain = List.of(dsCtx.getUserId());
            }
            log.debug("DataScope {} for customers: chain size={}", scope, chain.size());
            return customerRepository.searchByFiltersPagedAndCreatedByIn(
                    factoryId, escapedKeyword, customerStatus, importance, source,
                    chain, pageable);
        }
        // CUSTOM defer Sprint 7 (whitelist 配置) → 暂 fallback ALL
        return customerRepository.searchByFiltersPaged(
                factoryId, escapedKeyword, customerStatus, importance, source, pageable);
    }

    @Override
    @Cacheable(value = "customerList", key = "#factoryId")
    public List<CustomerDTO> getActiveCustomers(String factoryId) {
        List<Customer> customers = customerRepository.findByFactoryIdAndIsActive(factoryId, true);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<CustomerDTO> searchCustomersByName(String factoryId, String keyword) {
        String safeKeyword = com.cretas.aims.util.SqlLikeEscaper.escape(keyword);
        List<Customer> customers = customerRepository.searchByName(factoryId, safeKeyword);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public List<CustomerDTO> searchCustomersInActorScope(String factoryId, String keyword) {
        List<Long> owners = trustedCustomerOwners(factoryId);
        if (owners == null && keyword != null) {
            return searchCustomersByName(factoryId, keyword);
        }
        String escaped = keyword == null ? null : com.cretas.aims.util.SqlLikeEscaper.escape(keyword);
        Page<Customer> rows = customerRowsForOwners(factoryId, escaped, Pageable.unpaged(), owners);
        // The list query also searches contacts. Keep the legacy AI search restricted to name and code.
        return rows.stream().filter(row -> keyword == null || row.getName().contains(keyword)
                        || (row.getCustomerCode() != null && row.getCustomerCode().startsWith(keyword)))
                .map(customerMapper::toDTO).toList();
    }

    private List<Long> trustedCustomerOwners(String factoryId) {
        AuthenticatedActor actor = AuthenticatedActor.fromCurrentExecution()
                .orElseThrow(() -> new BusinessException(401, "缺少已认证数据访问身份"));
        return businessRowScope.recordAccessForExecution(factoryId, actor.id(), null).creatorIds();
    }

    private Page<Customer> customerRowsForOwners(String factoryId, String keyword, Pageable pageable, List<Long> owners) {
        if (owners == null) return customerRepository.searchByFiltersPaged(factoryId, keyword, null, null, null, pageable);
        if (owners.size() == 1) return customerRepository.searchByFiltersPagedAndCreatedBy(factoryId, keyword, null, null, null, owners.get(0), pageable);
        // Empty scope must stay empty; the sentinel cannot be a valid user id.
        List<Long> queryOwners = owners.isEmpty() ? List.of(-1L) : owners;
        return customerRepository.searchByFiltersPagedAndCreatedByIn(factoryId, keyword, null, null, null, queryOwners, pageable);
    }

    @Override
    public List<CustomerDTO> getCustomersByType(String factoryId, String type) {
        List<Customer> customers = customerRepository.findByFactoryIdAndType(factoryId, type);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<CustomerDTO> getCustomersByIndustry(String factoryId, String industry) {
        List<Customer> customers = customerRepository.findByFactoryIdAndIndustry(factoryId, industry);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional
    @Caching(evict = {
        @CacheEvict(value = "customerList", key = "#factoryId"),
        @CacheEvict(value = "customerStats", key = "#factoryId")
    })
    public CustomerDTO toggleCustomerStatus(String factoryId, String customerId, Boolean isActive) {
        log.info("切换客户状态: factoryId={}, customerId={}, isActive={}",
                factoryId, customerId, isActive);
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        customer.setIsActive(isActive);
        customer.setUpdatedAt(LocalDateTime.now());
        customer = customerRepository.save(customer);
        log.info("客户状态更新成功: id={}, isActive={}", customer.getId(), isActive);
        return customerMapper.toDTO(customer);
    }

    @Override
    @Transactional
    @CacheEvict(value = "customerStats", key = "#factoryId")
    public CustomerDTO updateCustomerRating(String factoryId, String customerId,
                                           Integer rating, String notes) {
        log.info("更新客户评级: factoryId={}, customerId={}, rating={}",
                factoryId, customerId, rating);
        if (rating < 1 || rating > 5) {
            throw new BusinessException(400, "评级必须在1-5之间")
                    .withHint("请输入 1 到 5 的整数").withHintTarget("rating");
        }
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        customer.setRating(rating);
        customer.setRatingNotes(notes);
        customer = customerRepository.save(customer);
        log.info("客户评级更新成功: id={}, rating={}", customer.getId(), rating);
        return customerMapper.toDTO(customer);
    }

    @Override
    @Transactional
    @CacheEvict(value = "customerStats", key = "#factoryId")
    public CustomerDTO updateCreditLimit(String factoryId, String customerId, BigDecimal creditLimit) {
        log.info("更新客户信用额度: factoryId={}, customerId={}, creditLimit={}",
                factoryId, customerId, creditLimit);
        if (creditLimit.compareTo(BigDecimal.ZERO) < 0) {
            throw new BusinessException(400, "信用额度不能为负数")
                    .withHint("请输入大于等于 0 的金额").withHintTarget("creditLimit");
        }
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        CounterpartyAmountWriteGate.require(arApAmountAccess, factoryId, CounterpartyAmountWriteGate.change(
                CounterpartyAmountWriteGate.CREDIT_LIMIT, creditLimit, customer.getCreditLimit()));
        customer.setCreditLimit(creditLimit);
        customer = customerRepository.save(customer);
        log.info("客户信用额度更新成功: id={}, creditLimit={}", customer.getId(), creditLimit);
        return customerMapper.toDTO(customer);
    }

    @Override
    @Transactional
    @CacheEvict(value = "customerStats", key = "#factoryId")
    public CustomerDTO updateCurrentBalance(String factoryId, String customerId, BigDecimal balance) {
        throw new BusinessException(400, "不支持直接修改客户余额，请使用余额调整申请（需审批并生成账务记录）")
                .withCode("CUSTOMER_BALANCE_DIRECT_WRITE_DISABLED");
    }

    @Override
    public Map<String, Object> getCustomerStatistics(String factoryId, String customerId) {
        Customer customer = customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new EntityNotFoundException("Customer", customerId));
        Map<String, Object> statistics = new HashMap<>();
        statistics.put("customerId", customer.getId());
        statistics.put("customerName", customer.getName());
        statistics.put("type", customer.getType());
        statistics.put("industry", customer.getIndustry());
        statistics.put("rating", customer.getRating());
        statistics.put("creditLimit", customer.getCreditLimit());
        statistics.put("currentBalance", customer.getCurrentBalance());

        // P2修复: 处理null值，避免NullPointerException
        BigDecimal creditLimit = customer.getCreditLimit() != null ? customer.getCreditLimit() : BigDecimal.ZERO;
        BigDecimal currentBalance = customer.getCurrentBalance() != null ? customer.getCurrentBalance() : BigDecimal.ZERO;
        statistics.put("creditAvailable", creditLimit.subtract(currentBalance));

        statistics.put("isActive", customer.getIsActive());
        if (ledgerSummaryService == null) {
            throw new com.cretas.aims.exception.BusinessException(503, "账本汇总服务不可用");
        }
        Map<String, Object> ledger = ledgerSummaryService.customerSummary(factoryId, customerId);
        statistics.putAll(ledger);
        // 兼容旧键
        statistics.put("totalOrders", ledger.get("committedOrderCount"));
        statistics.put("totalSales", ledger.get("contractAmount"));
        return statistics;
    }

    @Override
    public List<Map<String, Object>> getCustomerPurchaseHistory(String factoryId, String customerId) {
        customerRepository.findByIdAndFactoryId(customerId, factoryId)
                .orElseThrow(() -> new com.cretas.aims.exception.EntityNotFoundException("Customer", customerId));
        if (ledgerSummaryService == null) {
            throw new com.cretas.aims.exception.BusinessException(503, "购买历史服务不可用");
        }
        List<Map<String, Object>> history = ledgerSummaryService.customerPurchaseHistory(factoryId, customerId);
        return history;
    }

    @Override
    public boolean checkCustomerCodeExists(String factoryId, String customerCode) {
        return customerRepository.existsByFactoryIdAndCustomerCode(factoryId, customerCode);
    }

    @Override
    public byte[] exportCustomerList(String factoryId, boolean maskPrice) {
        log.info("导出客户列表: factoryId={}, maskPrice={}", factoryId, maskPrice);

        // 查询所有客户
        List<Customer> customers = customerRepository.findByFactoryId(factoryId);

        // 转换为DTO
        List<CustomerDTO> customerDTOs = customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());

        // RBAC defense-in-depth (P0-C sweep, 2026-05-12): warehouse_manager 等无
        // procurement:price:view 权限的角色, 信用额度 / 当前余额 列以 "—" 占位 (mirrors
        // PR #450 PDF strip pattern, parallel to PriceFieldResponseAdvice JSON strip).
        byte[] excelBytes;
        if (maskPrice) {
            List<com.cretas.aims.dto.customer.CustomerMaskedExportDTO> maskedDTOs = customerDTOs.stream()
                    .map(com.cretas.aims.dto.customer.CustomerMaskedExportDTO::fromCustomerDTO)
                    .collect(Collectors.toList());
            excelBytes = excelUtil.exportToExcel(
                    maskedDTOs,
                    com.cretas.aims.dto.customer.CustomerMaskedExportDTO.class,
                    "客户列表"
            );
        } else {
            List<com.cretas.aims.dto.customer.CustomerExportDTO> exportDTOs = customerDTOs.stream()
                    .map(com.cretas.aims.dto.customer.CustomerExportDTO::fromCustomerDTO)
                    .collect(Collectors.toList());
            excelBytes = excelUtil.exportToExcel(
                    exportDTOs,
                    com.cretas.aims.dto.customer.CustomerExportDTO.class,
                    "客户列表"
            );
        }

        log.info("客户列表导出成功: factoryId={}, count={}, maskPrice={}",
                factoryId, customers.size(), maskPrice);
        return excelBytes;
    }

    @Override
    public byte[] generateImportTemplate() {
        log.info("生成客户导入模板");

        // 使用ExcelUtil生成空模板
        byte[] templateBytes = excelUtil.generateTemplate(
                com.cretas.aims.dto.customer.CustomerImportTemplateDTO.class,
                "客户导入模板"
        );

        log.info("客户导入模板生成成功");
        return templateBytes;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @Caching(evict = {
        @CacheEvict(value = "customerList", key = "#factoryId"),
        @CacheEvict(value = "customerStats", key = "#factoryId")
    })
    public ImportResult<CustomerDTO> importCustomersFromExcel(String factoryId, InputStream inputStream, Long userId) {
        log.info("开始从Excel批量导入客户: factoryId={}", factoryId);

        List<ExcelRow<CustomerExportDTO>> rows;
        try {
            rows = excelUtil.importRowsFromExcel(inputStream, CustomerExportDTO.class);
        } catch (RuntimeException failure) {
            // A non-numeric balance fails conversion before the DTO pre-check; report its row too.
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof com.alibaba.excel.exception.ExcelDataConvertException conversion
                        && conversion.getColumnIndex() == 10) {
                    throw new BusinessException(400, "第" + (conversion.getRowIndex() + 1)
                            + "行：当前余额必须留空，请使用余额调整申请")
                            .withCode("CUSTOMER_BALANCE_DIRECT_WRITE_DISABLED");
                }
            }
            throw failure;
        }
        // Check the entire file before any independent row commit: a denied amount must reject the request.
        for (ExcelRow<CustomerExportDTO> row : rows) {
            CustomerExportDTO dto = row.data();
            if (dto.getCurrentBalance() != null) {
                throw new BusinessException(400, "第" + row.number() + "行：当前余额必须留空，请使用余额调整申请")
                        .withCode("CUSTOMER_BALANCE_DIRECT_WRITE_DISABLED");
            }
            CounterpartyAmountWriteGate.require(arApAmountAccess, factoryId,
                    CounterpartyAmountWriteGate.change(CounterpartyAmountWriteGate.CREDIT_LIMIT,
                            dto.getCreditLimit(), BigDecimal.ZERO),
                    CounterpartyAmountWriteGate.change(CounterpartyAmountWriteGate.CURRENT_BALANCE,
                            dto.getCurrentBalance(), BigDecimal.ZERO));
        }
        ImportResult<CustomerDTO> result = ImportResult.create(rows.size());

        for (ExcelRow<CustomerExportDTO> row : rows) {
            CustomerExportDTO exportDTO = row.data();
            int rowNumber = row.number();
            String code = exportDTO.getCustomerCode();
            try {
                if (exportDTO.getName() == null || exportDTO.getName().trim().isEmpty()) {
                    result.addFailure(rowNumber, "客户名称不能为空", toJsonString(exportDTO));
                    continue;
                }

                if (code != null && !code.isBlank() && customerRepository.existsReservedImportCode(factoryId, code)) {
                    result.addFailure(rowNumber, importCodeConflict(rowNumber, code), toJsonString(exportDTO));
                    continue;
                }

                if (customerRepository.existsByFactoryIdAndName(factoryId, exportDTO.getName())) {
                    result.addFailure(rowNumber, "客户名称已存在: " + exportDTO.getName(), toJsonString(exportDTO));
                    continue;
                }

                Customer customer = convertFromExportDTO(exportDTO, factoryId, userId);
                // The repository commits this row before returning. A rejected row cannot poison the next one.
                Customer saved = customerRepository.saveAndFlush(customer);
                result.addSuccess(customerMapper.toDTO(saved));
            } catch (DataIntegrityViolationException e) {
                // A concurrent insert may reserve the code after the precheck.
                String reason = code != null && !code.isBlank() && customerRepository.existsReservedImportCode(factoryId, code)
                        ? importCodeConflict(rowNumber, code) : ErrorCode.DATA_WRITE_ERROR.getUserMessage();
                log.warn("客户导入行违反数据约束: factoryId={}, row={}", factoryId, rowNumber);
                result.addFailure(rowNumber, reason, toJsonString(exportDTO));
            } catch (BusinessException denied) {
                result.addFailure(rowNumber, ErrorMessages.text("validation.row", "row", Integer.toString(rowNumber),
                        "message", denied.getMessage()), toJsonString(exportDTO));
            } catch (RuntimeException e) {
                log.error("客户导入行失败: factoryId={}, row={}", factoryId, rowNumber, e);
                result.addFailure(rowNumber, ErrorCode.DATA_WRITE_ERROR.getUserMessage(), toJsonString(exportDTO));
            }
        }

        log.info("客户批量导入完成: factoryId={}, total={}, success={}, failure={}",
                factoryId, result.getTotalCount(), result.getSuccessCount(), result.getFailureCount());
        return result;
    }

    private String importCodeConflict(int rowNumber, String code) {
        return ErrorMessages.text("validation.row", "row", Integer.toString(rowNumber), "message",
                ErrorMessages.text("customer.import.codeReserved", "code", code));
    }

    /**
     * 从ExportDTO转换为Entity
     */
    private Customer convertFromExportDTO(CustomerExportDTO dto, String factoryId, Long userId) {
        Customer customer = new Customer();
        customer.setId(java.util.UUID.randomUUID().toString());  // 生成UUID作为ID
        customer.setFactoryId(factoryId);
        customer.setCreatedBy(userId);
        customer.setCustomerCode(dto.getCustomerCode());
        customer.setCode(dto.getCustomerCode());  // code字段也使用customerCode
        customer.setName(dto.getName());
        customer.setType(dto.getType());  // Customer实体字段名是type
        customer.setIndustry(dto.getIndustry());
        customer.setContactPerson(dto.getContactPerson());
        customer.setPhone(dto.getPhone());  // Customer实体字段名是phone
        customer.setEmail(dto.getEmail());
        customer.setShippingAddress(dto.getShippingAddress());
        customer.setPaymentTerms(dto.getPaymentTerms());
        customer.setCreditLimit(dto.getCreditLimit());
        customer.setRating(dto.getRating());
        customer.setIsActive("启用".equals(dto.getStatus()));
        return customer;
    }

    /**
     * JSON序列化辅助方法（简单实现）
     */
    private String toJsonString(Object obj) {
        // 简单的字符串表示，生产环境可使用Jackson
        return obj != null ? obj.toString() : "null";
    }

    @Override
    @Transactional
    public List<CustomerDTO> importCustomers(String factoryId, List<CreateCustomerRequest> requests,
                                            Long userId) {
        log.info("批量导入客户: factoryId={}, count={}", factoryId, requests.size());
        // SEC-CREDIT-WRITE-AMOUNT-1202: this loop drops failed rows without telling the caller, so an amount
        // write without the amount view rejects the whole batch (403) before any row is created.
        for (CreateCustomerRequest request : requests) {
            requireCreateAmountWrites(factoryId, request);
        }
        List<CustomerDTO> importedCustomers = new ArrayList<>();
        for (CreateCustomerRequest request : requests) {
            try {
                CustomerDTO customer = createCustomer(factoryId, request, userId);
                importedCustomers.add(customer);
            } catch (Exception e) {
                log.error("导入客户失败: name={}, error={}", request.getName(), e.getMessage());
            }
        }
        log.info("批量导入完成，成功导入 {} 个客户", importedCustomers.size());
        return importedCustomers;
    }

    @Override
    public Map<Integer, Long> getCustomerRatingDistribution(String factoryId) {
        List<Object[]> distribution = customerRepository.getCustomerRatingDistribution(factoryId);
        Map<Integer, Long> result = new HashMap<>();
        for (Object[] row : distribution) {
            Integer rating = (Integer) row[0];
            Long count = (Long) row[1];
            // 修复: 过滤null rating，避免JSON序列化失败
            if (rating != null) {
                result.put(rating, count);
            } else {
                // 将null rating归类为"未评级"（rating=0）
                log.warn("发现未评级的客户，数量: {}", count);
                result.put(0, result.getOrDefault(0, 0L) + count);
            }
        }
        // 确保所有评级都有值（0-5分，0表示未评级）
        for (int i = 0; i <= 5; i++) {
            result.putIfAbsent(i, 0L);
        }
        return result;
    }

    @Override
    public List<CustomerDTO> getCustomersWithOutstandingBalance(String factoryId) {
        List<Customer> customers = customerRepository.findCustomersWithOutstandingBalance(factoryId);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public List<CustomerDTO> getVIPCustomers(String factoryId, Integer limit) {
        org.springframework.data.domain.PageRequest pageable = org.springframework.data.domain.PageRequest.of(0, limit);
        List<Customer> customers = customerRepository.findTopCustomersByCreditLimit(factoryId, pageable);
        return customers.stream()
                .map(customerMapper::toDTO)
                .collect(Collectors.toList());
    }

    @Override
    public Map<String, Long> getCustomerTypeDistribution(String factoryId) {
        List<Object[]> distribution = customerRepository.countByType(factoryId);
        Map<String, Long> result = new HashMap<>();
        for (Object[] row : distribution) {
            String type = (String) row[0];
            Long count = (Long) row[1];
            if (type != null) {
                result.put(type, count);
            } else {
                result.put("未分类", count);
            }
        }
        return result;
    }

    @Override
    public Map<String, Long> getCustomerIndustryDistribution(String factoryId) {
        List<Object[]> distribution = customerRepository.countByIndustry(factoryId);
        Map<String, Long> result = new HashMap<>();
        for (Object[] row : distribution) {
            String industry = (String) row[0];
            Long count = (Long) row[1];
            if (industry != null) {
                result.put(industry, count);
            } else {
                result.put("未分类", count);
            }
        }
        return result;
    }

    @Override
    @Cacheable(value = "customerStats", key = "#factoryId")
    public Map<String, Object> getOverallCustomerStatistics(String factoryId) {
        Map<String, Object> statistics = new HashMap<>();
        // 客户总数
        long totalCustomers = customerRepository.countByFactoryId(factoryId);
        statistics.put("totalCustomers", totalCustomers);
        // 活跃客户数
        long activeCustomers = customerRepository.countByFactoryIdAndIsActive(factoryId, true);
        statistics.put("activeCustomers", activeCustomers);
        // 平均评级
        Double averageRating = customerRepository.calculateAverageRating(factoryId);
        statistics.put("averageRating", averageRating != null ? averageRating : 0.0);
        // 总欠款
        BigDecimal totalOutstanding = customerRepository.calculateTotalOutstandingBalance(factoryId);
        statistics.put("totalOutstandingBalance", totalOutstanding != null ? totalOutstanding : BigDecimal.ZERO);
        // 总信用额度
        BigDecimal totalCredit = customerRepository.calculateTotalCreditLimit(factoryId);
        statistics.put("totalCreditLimit", totalCredit != null ? totalCredit : BigDecimal.ZERO);
        // 客户类型分布
        statistics.put("typeDistribution", getCustomerTypeDistribution(factoryId));
        // 客户行业分布
        statistics.put("industryDistribution", getCustomerIndustryDistribution(factoryId));
        // 客户评级分布
        statistics.put("ratingDistribution", getCustomerRatingDistribution(factoryId));
        return statistics;
    }

    /**
     * Sprint 4 W1 S-CUSTOMER-TAB-1 (tab 20): 变更客户当前业务员 + 记录 history.
     * 防呆 R4 idempotent: 5min 内同 (factoryId, customerId, newSalesUserId) 二次调用
     * 抛 BusinessException(409).withHint(跳转 history 详情).
     */
    @Override
    @Transactional
    @CacheEvict(value = {"customer", "customerStats"}, allEntries = true)
    public CustomerDTO updateAssignedSalesUser(String factoryId, String customerId,
                                               Long newSalesUserId, String reason, Long changedBy) {
        Customer customer = customerRepository.findById(customerId)
            .orElseThrow(() -> new EntityNotFoundException("客户不存在: " + customerId));

        if (!factoryId.equals(customer.getFactoryId())) {
            throw new BusinessException(403, "无权操作此客户 (跨工厂访问被拒)");
        }
        // SEC-CUST-ASSIGN-SALES-1202: SELF/部门范围只能改自己范围内的客户 (与客户详情/PUT 同一措辞 403)。
        if (!com.cretas.aims.security.BusinessRowScope.isCustomerVisible(factoryId, customer,
                businessRowScope.recordCreatorIds(factoryId))) {
            throw new BusinessException(403, "该记录不在当前账号的数据范围内");
        }
        // 新业务员必须是本厂、在职 (未删除由 User @Where 保证) 的账号; 跨厂 / 不存在 / 已停用 -> 400 点名。
        if (newSalesUserId == null || userRepository.findByIdAndFactoryId(newSalesUserId, factoryId)
                .filter(u -> Boolean.TRUE.equals(u.getIsActive())).isEmpty()) {
            throw new BusinessException(400, "业务员 id=" + newSalesUserId + " 不是本工厂的在职账号, 请重新选择业务员");
        }

        Long previous = customer.getAssignedSalesUserId();
        LocalDateTime now = LocalDateTime.now();

        // R4 dedup: 5min 窗口检查
        var recent = salesUserHistoryRepository.findRecentChange(
            factoryId, customerId, newSalesUserId, now.minusMinutes(5));
        if (!recent.isEmpty()) {
            String existingId = recent.get(0).getId();
            throw new BusinessException(409,
                "5 分钟内已变更过此客户的业务员 (history " + existingId + "). 请查看已有变更记录, 避免重复提交.")
                .withHint("/sales/customers/" + customerId + "?tab=salesUserHist&highlight=" + existingId);
        }

        // Update customer + insert history
        customer.setAssignedSalesUserId(newSalesUserId);
        customer.setAssignedSalesUserAssignedAt(now);
        customerRepository.save(customer);

        CustomerSalesUserHistory history = new CustomerSalesUserHistory();
        history.setFactoryId(factoryId);
        history.setCustomerId(customerId);
        history.setPreviousSalesUserId(previous);
        history.setNewSalesUserId(newSalesUserId);
        history.setChangedBy(changedBy);
        history.setChangedAt(now);
        history.setReason(reason);
        salesUserHistoryRepository.save(history);

        log.info("Customer {} 业务员变更: {} → {} (by user {})", customerId, previous, newSalesUserId, changedBy);
        return customerMapper.toDTO(customer);
    }
}
