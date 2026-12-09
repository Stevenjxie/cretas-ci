package com.cretas.aims.service.finance;

import com.cretas.aims.i18n.NotificationText;
import com.cretas.aims.entity.enums.ArApTransactionType;
import com.cretas.aims.entity.finance.ArPostingPending;
import com.cretas.aims.entity.finance.ArPostingPendingStatus;
import com.cretas.aims.repository.finance.ArApTransactionRepository;
import com.cretas.aims.repository.finance.ArPostingPendingRepository;
import com.cretas.aims.service.notification.NotificationService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.List;
import java.util.function.Supplier;

/**
 * 发货后应收自动挂账失败的「待补账」处理 (D-S3, Steve 2026-11-15 裁决: 发货成功 + 写待补账 + 告警, 不回滚)。
 *
 * <h2>为什么挂账放在发货事务【提交之后】、独立事务里</h2>
 * 第一版把挂账留在发货事务内, 靠 {@code noRollbackFor} 防 doom, 独立审查指出三个洞:
 * ① 只覆盖 BusinessException, {@code persistReceivable} 里的 ArithmeticException / DB 异常照样穿过事务代理
 * 把共享事务标 rollback-only, 发货与待补账记录一起回滚; ② PG 上语句失败后事务 aborted, catch 里再查库也会抛;
 * ③ 挂账里 {@code lockFactory} 与发货事务自锁风险, 所以也不能简单用 REQUIRES_NEW 内联。
 * 现在: 发货事务提交 → afterCommit 里用 REQUIRES_NEW 跑挂账; 失败再开新事务写待补账, 再开新事务发告警。
 * 发货事务从头到尾碰不到挂账的任何异常。没有事务同步(单测直调)时立即执行。
 *
 * <h2>崩溃保护: 发货事务内同步写「意图行」</h2>
 * afterCommit 回调在内存里, 进程在「发货已提交、回调未执行」之间被杀(蓝绿切换/OOM)就会无痕丢失。
 * 所以 {@link #postAfterShipCommit} 先在<b>调用方(发货)事务内</b>写一行 PENDING(原因「挂账进行中」),
 * 与发货同提交/同回滚; 挂账成功后独立事务把它置 RESOLVED(自动关闭), 失败则更新原因并告警, 崩溃则保留「可见但不主动告警」(没有超时扫描, 要靠财务打开列表; 列表默认只看 PENDING)。
 * 仍可能无痕的只剩「记录失败本身又失败」(DB 持续不可用), 此时仅有 log.error。
 *
 * <p>人工补账动作本期不做。
 */
@Slf4j
@Service
public class ArPostingPendingService {

    static final String ALERT_ROLE = "finance_manager";
    static final String IN_FLIGHT_REASON = "挂账进行中(尚未确认结果; 若长时间停留在此说明进程中断, 需人工核查)";

    /** 挂账并发冲突时的总尝试次数(含首次)与退避基数; 见 {@link #postWithConcurrencyRetry}。 */
    static final int POSTING_MAX_ATTEMPTS = 5;
    static final long POSTING_RETRY_BACKOFF_MS = 40L;

    private final ArPostingPendingRepository repository;
    private final PlatformTransactionManager transactionManager;
    @Autowired(required = false)
    private NotificationService notificationService;
    @Autowired(required = false)
    private ArApTransactionRepository arApTransactionRepository;
    @Autowired(required = false)
    private FinanceRowScopeQuery financeRowScopeQuery;

    public ArPostingPendingService(ArPostingPendingRepository repository,
                                   PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.transactionManager = transactionManager;
    }

    private TransactionTemplate newTx() {
        TransactionTemplate t = new TransactionTemplate(transactionManager);
        t.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return t;
    }

    /**
     * 发货事务提交后执行挂账; 任何失败(含准备阶段已失败的 prepFailure)落待补账 + 告警。本方法绝不向调用方抛异常。
     *
     * @param prepFailure 发货事务内算金额/查订单阶段已发生的失败(非 null 则不再尝试挂账)
     * @param poster      挂账动作(调 ArApService.recordReceivableIfAbsent); prepFailure 非 null 时可为 null
     */
    public void postAfterShipCommit(String factoryId, String deliveryId, String deliveryNumber,
                                    String salesOrderId, String customerId, Long ownerId, BigDecimal amount,
                                    Long operatedBy, RuntimeException prepFailure,
                                    Supplier<?> poster) {
        // 发货事务内同步写意图行(与发货同事务): 崩溃/回调丢失时仍留有 PENDING 线索
        openIntent(factoryId, deliveryId, deliveryNumber, salesOrderId, customerId, ownerId, amount, operatedBy);
        Runnable task = () -> {
            try {
                runPosting(factoryId, deliveryId, deliveryNumber, salesOrderId, customerId, ownerId, amount,
                        operatedBy, prepFailure, poster);
            } catch (Throwable t) {
                // afterCommit 回调里抛出会冲到发货调用方, 而发货此时已提交: 只能响亮地记日志
                log.error("应收自动挂账后处理异常(发货已提交): factoryId={}, deliveryId={}", factoryId, deliveryId, t);
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void runPosting(String factoryId, String deliveryId, String deliveryNumber, String salesOrderId,
                            String customerId, Long ownerId, BigDecimal amount, Long operatedBy,
                            RuntimeException prepFailure, Supplier<?> poster) {
        Throwable failure = prepFailure;
        if (failure == null && poster != null) {
            failure = postWithConcurrencyRetry(factoryId, deliveryId, poster);
        }
        if (failure == null) {
            closeIntent(factoryId, deliveryId, "自动挂账成功, 意图行自动关闭");
            return;
        }
        // 区分「已挂过(幂等/并发)」与「真正失败」。复查本身失败则按真正失败处理: 宁可多一条待补账。
        boolean posted = false;
        try {
            posted = Boolean.TRUE.equals(newTx().execute(s ->
                    receivableAlreadyPosted(factoryId, "SALES_DELIVERY", deliveryId)));
        } catch (RuntimeException e) {
            log.warn("应收挂账复查失败, 按真正失败处理: deliveryId={}", deliveryId, e);
        }
        if (posted) {
            log.info("应收自动挂账幂等命中(异常后复查已存在, 不算失败): deliveryId={}", deliveryId);
            closeIntent(factoryId, deliveryId, "应收已存在(幂等命中), 意图行自动关闭");
            return;
        }
        recordFailure(factoryId, deliveryId, deliveryNumber, salesOrderId, customerId, ownerId, amount,
                operatedBy, failure);
    }

    /**
     * 挂账并在「并发冲突」时重试; 返回 null = 挂上了(或幂等命中), 否则返回最后一次的失败。
     *
     * <p>为什么要重试(B172 并发验证, 2026-12-09): 挂账会改客户余额, {@code Customer} 带 {@code @Version}。
     * 同一客户的两张发运单同时确认发货(或挂账时有人在改客户资料)时, 后提交的那笔挂账必然
     * 乐观锁失败 —— 这不是「真正没挂上」, 只是撞车; 不重试就会落一条待补账并发「挂账失败」告警,
     * 而人工补账动作本期没有, 这笔应收就一直缺着。每次重试都是全新的 REQUIRES_NEW 事务, 重新读客户余额;
     * 挂账动作本身按 (SALES_DELIVERY, deliveryId) 幂等, 重跑不会重复挂。
     *
     * <p>只重试并发类失败({@link #isConcurrencyFailure}); 权限/金额/客户不存在等业务失败一次就落待补账,
     * 重试次数用完仍冲突也照旧落待补账 + 告警。
     */
    private Throwable postWithConcurrencyRetry(String factoryId, String deliveryId, Supplier<?> poster) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= POSTING_MAX_ATTEMPTS; attempt++) {
            try {
                newTx().executeWithoutResult(s -> poster.get());
                if (attempt > 1) {
                    log.info("应收自动挂账并发冲突后重试成功: factoryId={}, deliveryId={}, attempt={}",
                            factoryId, deliveryId, attempt);
                }
                return null;
            } catch (RuntimeException e) {
                last = e;
                if (attempt == POSTING_MAX_ATTEMPTS || !isConcurrencyFailure(e)) {
                    return e;
                }
                log.warn("应收自动挂账并发冲突, 将重试: factoryId={}, deliveryId={}, attempt={}/{}, cause={}",
                        factoryId, deliveryId, attempt, POSTING_MAX_ATTEMPTS, e.toString());
                try {
                    Thread.sleep(POSTING_RETRY_BACKOFF_MS * attempt);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return e;
                }
            }
        }
        return last;
    }

    /** 并发类失败: 乐观锁/悲观锁/死锁/序列化失败(Spring 已翻译的, 或提交阶段未翻译而留在 cause 链里的)。 */
    static boolean isConcurrencyFailure(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof org.springframework.dao.ConcurrencyFailureException
                    || t instanceof jakarta.persistence.OptimisticLockException
                    || t instanceof jakarta.persistence.PessimisticLockException
                    || t instanceof org.hibernate.StaleStateException) {
                return true;
            }
        }
        return false;
    }

    /** 在当前(发货)事务内写/复用该发运单的 PENDING 意图行; 本方法的异常会随发货事务一起失败(同库同事务, 概率极低)。 */
    private void openIntent(String factoryId, String deliveryId, String deliveryNumber, String salesOrderId,
                            String customerId, Long ownerId, BigDecimal amount, Long operatedBy) {
        ArPostingPending r = repository
                .findFirstByFactoryIdAndDeliveryIdAndStatus(factoryId, deliveryId, ArPostingPendingStatus.PENDING)
                .orElseGet(ArPostingPending::new);
        r.setFactoryId(factoryId);
        r.setDeliveryId(deliveryId);
        r.setDeliveryNumber(deliveryNumber);
        r.setSalesOrderId(salesOrderId);
        r.setCustomerId(customerId);
        r.setOwnerId(ownerId);
        r.setAmount(amount);
        r.setFailureReason(IN_FLIGHT_REASON);
        r.setStatus(ArPostingPendingStatus.PENDING);
        r.setOperatedBy(operatedBy);
        repository.save(r);
    }

    /**
     * 「无需挂账」的追溯行(如零金额发货): 在调用方(发货)事务内写一行 RESOLVED, 原因 = reasonCode + 说明,
     * 不告警、不进默认的待处理(PENDING)列表; 同一发运单同一 reasonCode 只留一行(幂等)。
     *
     * <p>幂等判定在库里按 factoryId + deliveryId + status=RESOLVED + failure_reason LIKE '{reasonCode}:%' 查,
     * 存在即不插。⛔ 不能「取任意一行 RESOLVED 再在内存里比原因」: 同一发运单已有别的 RESOLVED 行
     * (如挂账成功后关闭的意图行)时会取到那一行而漏判, 再插一行。
     *
     * <p><b>并发幂等依赖调用方</b>: 本方法自己不加锁, 也⛔ 不靠唯一索引兜底(唯一冲突会让整个发货事务回滚,
     * 一张追溯行不值得拖垮发货)。唯一调用方 {@code SalesServiceImpl#shipDelivery} 在同一事务里先持有该发运单的
     * 行锁({@code findByIdAndFactoryIdForUpdate}), 同一发运单的两次确认在锁上串行, 后者能看到前者已提交的行。
     * 新增调用方必须同样先持有发运单行锁。本方法的任何异常都随调用方事务抛出(发货一起回滚), 不在这里吞掉。
     */
    public void recordNoPostingNeeded(String factoryId, String deliveryId, String deliveryNumber,
                                      String salesOrderId, String customerId, Long ownerId, BigDecimal amount,
                                      Long operatedBy, String reasonCode, String note) {
        boolean exists = repository.existsByFactoryIdAndDeliveryIdAndStatusAndFailureReasonStartingWith(
                factoryId, deliveryId, ArPostingPendingStatus.RESOLVED, reasonCode + ":");
        if (exists) {
            return;
        }
        ArPostingPending r = new ArPostingPending();
        r.setFactoryId(factoryId);
        r.setDeliveryId(deliveryId);
        r.setDeliveryNumber(deliveryNumber);
        r.setSalesOrderId(salesOrderId);
        r.setCustomerId(customerId);
        r.setOwnerId(ownerId);
        r.setAmount(amount);
        r.setFailureReason(reasonCode + ": " + note);
        r.setStatus(ArPostingPendingStatus.RESOLVED);
        r.setOperatedBy(operatedBy);
        r.setResolvedAt(java.time.LocalDateTime.now());
        repository.save(r);
    }

    /** 挂账成功(或幂等命中)后把意图行置 RESOLVED; 关闭失败只记日志(行保持 PENDING, 可见可查)。 */
    private void closeIntent(String factoryId, String deliveryId, String note) {
        try {
            newTx().executeWithoutResult(s ->
                    repository.findFirstByFactoryIdAndDeliveryIdAndStatus(
                            factoryId, deliveryId, ArPostingPendingStatus.PENDING).ifPresent(r -> {
                        r.setStatus(ArPostingPendingStatus.RESOLVED);
                        r.setFailureReason(note);
                        r.setResolvedAt(java.time.LocalDateTime.now());
                        repository.save(r);
                    }));
        } catch (RuntimeException e) {
            log.error("待补账意图行关闭失败(保持 PENDING): deliveryId={}", deliveryId, e);
        }
    }

    /**
     * 该发运单应收是否已存在。判不了(没有仓库)返回 false, 即按真正失败处理。
     */
    public boolean receivableAlreadyPosted(String factoryId, String sourceType, String deliveryId) {
        if (arApTransactionRepository == null) {
            return false;
        }
        return arApTransactionRepository
                .findFirstByFactoryIdAndSourceTypeAndSourceIdAndTransactionTypeAndDeletedAtIsNull(
                        factoryId, sourceType, deliveryId, ArApTransactionType.AR_INVOICE)
                .isPresent();
    }

    /** 写待补账(独立事务, 同发运单未处理的只更新不堆叠), 再在另一个独立事务里发告警。 */
    public ArPostingPending recordFailure(String factoryId, String deliveryId, String deliveryNumber,
                                          String salesOrderId, String customerId, Long ownerId, BigDecimal amount,
                                          Long operatedBy, Throwable cause) {
        String reason = describe(cause);
        ArPostingPending row = newTx().execute(s -> {
            ArPostingPending r = repository
                    .findFirstByFactoryIdAndDeliveryIdAndStatus(factoryId, deliveryId, ArPostingPendingStatus.PENDING)
                    .orElseGet(ArPostingPending::new);
            r.setFactoryId(factoryId);
            r.setDeliveryId(deliveryId);
            r.setDeliveryNumber(deliveryNumber);
            r.setSalesOrderId(salesOrderId);
            r.setCustomerId(customerId);
            r.setOwnerId(ownerId);
            r.setAmount(amount);
            r.setFailureReason(reason);
            r.setStatus(ArPostingPendingStatus.PENDING);
            r.setOperatedBy(operatedBy);
            return repository.save(r);
        });
        log.error("应收自动挂账失败已转入待补账: factoryId={}, deliveryId={}, pendingId={}, reason={}",
                factoryId, deliveryId, row.getId(), reason);
        alert(row);
        return row;
    }

    /** 列表按工厂过滤; 财务行范围受限的账号只看到本人名下销售订单产生的待补账。 */
    public Page<ArPostingPending> list(String factoryId, ArPostingPendingStatus status, int page, int size) {
        PageRequest pr = PageRequest.of(Math.max(page, 1) - 1, Math.min(Math.max(size, 1), 200));
        List<Long> owners = financeRowScopeQuery == null ? null : financeRowScopeQuery.creators(factoryId);
        if (owners != null && owners.isEmpty()) {
            return new PageImpl<>(List.of(), pr, 0);
        }
        if (owners != null) {
            return status == null
                    ? repository.findByFactoryIdAndOwnerIdInOrderByCreatedAtDesc(factoryId, owners, pr)
                    : repository.findByFactoryIdAndStatusAndOwnerIdInOrderByCreatedAtDesc(factoryId, status, owners, pr);
        }
        return status == null
                ? repository.findByFactoryIdOrderByCreatedAtDesc(factoryId, pr)
                : repository.findByFactoryIdAndStatusOrderByCreatedAtDesc(factoryId, status, pr);
    }

    private void alert(ArPostingPending row) {
        if (notificationService == null) {
            log.error("待补账告警未发出(通知服务不可用), 仅有待补账记录: pendingId={}", row.getId());
            return;
        }
        try {
            // 告警自己一个事务: notifyRole 是 @Transactional, 它抛异常不能牵连待补账记录
            newTx().executeWithoutResult(s -> notificationService.notifyRole(row.getFactoryId(), ALERT_ROLE,
                    NotificationText.of("arPosting.failed",
                            row.getDeliveryNumber() != null ? row.getDeliveryNumber() : row.getDeliveryId(),
                            row.getAmount() != null
                                    ? NotificationText.lazy("arPosting.failed.amount", row.getAmount().toPlainString())
                                    : "",
                            row.getFailureReason(), row.getId())));
        } catch (RuntimeException e) {
            log.error("待补账告警发送失败(记录已保存): pendingId={}", row.getId(), e);
        }
    }

    private static String describe(Throwable cause) {
        String msg = cause == null ? "未知原因"
                : cause.getClass().getSimpleName() + ": " + (cause.getMessage() == null ? "" : cause.getMessage());
        return msg.length() > 1000 ? msg.substring(0, 1000) : msg;
    }
}
