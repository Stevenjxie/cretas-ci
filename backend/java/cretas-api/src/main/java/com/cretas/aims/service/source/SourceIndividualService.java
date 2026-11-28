package com.cretas.aims.service.source;

import com.cretas.aims.dto.common.PageResponse;
import com.cretas.aims.dto.source.CreateSourceIndividualRequest;
import com.cretas.aims.dto.source.SourceIndividualDTO;
import com.cretas.aims.dto.source.SourceIndividualLookupResult;
import com.cretas.aims.dto.source.UpdateSourceIndividualRequest;
import com.cretas.aims.entity.source.SourceIndividual;
import com.cretas.aims.exception.BusinessException;
import com.cretas.aims.i18n.ErrorMessages;
import com.cretas.aims.entity.MaterialBatch;
import com.cretas.aims.repository.MaterialBatchRepository;
import com.cretas.aims.repository.datacenter.OperationLogRepository;
import com.cretas.aims.repository.source.SourceIndividualRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.UUID;

/**
 * 源头个体档案服务。
 *
 * <h3>唯一性由库保证, 不由这里保证</h3>
 * {@link #create} 里那次 {@code existsBy…} 预检<b>只为了给一句人话错误</b>。
 * 真正的排他是迁移里那条部分唯一索引 —— 并发下 check-then-insert 补不住,
 * 所以下面还有一个 {@link DataIntegrityViolationException} 的接住点。
 * ⛔ 不要把预检删掉(错误信息会退化成 500), 也⛔ 不要以为有了预检就不需要捕获
 * (那正是本仓记过的「唯一性只编码在应用层」那一类缺陷)。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SourceIndividualService {

    private static final int EXPORT_PAGE_SIZE = 200;
    private static final int EXPORT_ROW_LIMIT = 20_000;

    private final SourceIndividualRepository repository;
    private final OperationLogRepository operationLogRepository;

    @org.springframework.beans.factory.annotation.Autowired
    private MaterialBatchRepository materialBatchRepository;

    // ── 读 ────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public PageResponse<SourceIndividualDTO> list(String factoryId, int page, int size, String keyword) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);
        Page<SourceIndividual> result = search(factoryId, keyword, safePage - 1, safeSize);

        return PageResponse.of(
                result.getContent().stream().map(SourceIndividualService::toDTO).toList(),
                safePage, safeSize, result.getTotalElements());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public byte[] export(String factoryId, String keyword) throws IOException {
        try (var workbook = new SXSSFWorkbook(); var output = new ByteArrayOutputStream()) {
            try {
                var sheet = workbook.createSheet(ErrorMessages.text("sourceIndividual.exportSheet"));
                String[] columns = ErrorMessages.text("sourceIndividual.exportColumns").split("\\|", -1);
                var header = sheet.createRow(0);
                for (int i = 0; i < columns.length; i++) {
                    header.createCell(i).setCellValue(columns[i]);
                }
                int rowNumber = 1;
                Page<SourceIndividual> page = search(factoryId, keyword, 0, EXPORT_PAGE_SIZE);
                if (page.getTotalElements() > EXPORT_ROW_LIMIT) {
                    throw new BusinessException(400, ErrorMessages.text(
                            "sourceIndividual.exportTooLarge", "limit", String.valueOf(EXPORT_ROW_LIMIT)))
                            .withCode("SOURCE_INDIVIDUAL_EXPORT_TOO_LARGE");
                }
                while (true) {
                    for (SourceIndividual individual : page) {
                        var row = sheet.createRow(rowNumber++);
                        Object[] values = {individual.getIndividualCode(), individual.getTagNumber(),
                                individual.getIndividualType(), individual.getSpecies(), individual.getBreed(),
                                individual.getSex(), individual.getBirthDate(), individual.getEntryDate(),
                                individual.getOriginFarm(), individual.getDnaVerificationStatus()};
                        // Explicit text cells preserve leading zeroes and treat formula-like identifiers as text.
                        for (int i = 0; i < values.length; i++) {
                            if (values[i] != null) row.createCell(i).setCellValue(values[i].toString());
                        }
                    }
                    if (!page.hasNext()) break;
                    page = search(factoryId, keyword, page.getNumber() + 1, EXPORT_PAGE_SIZE);
                }
                workbook.write(output);
                return output.toByteArray();
            } finally {
                workbook.dispose();
            }
        }
    }

    private Page<SourceIndividual> search(String factoryId, String keyword, int page, int size) {
        PageRequest pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt", "id"));
        return StringUtils.hasText(keyword)
                ? repository.searchByKeyword(factoryId, keyword.trim(), pageable)
                : repository.findByFactoryId(factoryId, pageable);
    }

    @Transactional(readOnly = true)
    public SourceIndividualDTO getById(String factoryId, String id) {
        return toDTO(require(factoryId, id));
    }

    /**
     * 按物理标识(耳标/脚环号)反查。
     *
     * <p>命中 0 条不是错误 —— 现场扫到一个还没建档的耳标是**正常流程**的第一步,
     * 前端据此跳「登记新个体」。⇒ 这里返回 {@code matchCount = 0} 而不是抛 404。
     */
    @Transactional(readOnly = true)
    public SourceIndividualLookupResult findByTagNumber(String factoryId, String tagNumber) {
        if (!StringUtils.hasText(tagNumber)) {
            throw new BusinessException(400, "耳标号不能为空");
        }
        String normalised = normaliseTag(tagNumber);
        List<SourceIndividual> hits =
                repository.findByFactoryIdAndTagNumberOrderByCreatedAtDesc(factoryId, normalised);
        List<SourceIndividualDTO> all = hits.stream().map(SourceIndividualService::toDTO).toList();

        if (all.size() > 1) {
            // 撞号是真实存在的业务状态, 不是异常 —— 但它必须留痕, 否则没人知道发生过。
            log.warn("耳标号命中多条源头个体: factoryId={}, tagNumber={}, matchCount={}",
                    factoryId, normalised, all.size());
        }
        return SourceIndividualLookupResult.builder()
                .tagNumber(normalised)
                .matchCount(all.size())
                .matched(all.isEmpty() ? null : all.get(0))
                .allMatches(all)
                .build();
    }

    // ── 写 ────────────────────────────────────────────────────────────────

    @Transactional
    public SourceIndividualDTO create(String factoryId, CreateSourceIndividualRequest request) {
        String code = request.getIndividualCode() == null ? null : request.getIndividualCode().trim();
        if (!StringUtils.hasText(code)) {
            throw new BusinessException(400, "档案编号不能为空");
        }
        if (repository.existsByFactoryIdAndIndividualCode(factoryId, code)) {
            throw new BusinessException(409, "档案编号已存在: " + code)
                    .withCode("DUPLICATE")
                    .withHint("换一个档案编号, 或直接打开已有的那份档案");
        }

        String newId = UUID.randomUUID().toString();
        // 新 id 由服务端随机生成, 不可能已有后代 ⇒ 建档不会成环, 不做成环校验;
        // 但父本/母本两行要按 id 有序加锁, 与 update 的有序加锁同序, 避免交叉等待。
        lockInIdOrder(factoryId, java.util.Arrays.asList(
                trimToNull(request.getSireIndividualId()), trimToNull(request.getDamIndividualId())));
        String sireId = requireParentInSameFactory(factoryId, request.getSireIndividualId(), newId, "父本");
        String damId = requireParentInSameFactory(factoryId, request.getDamIndividualId(), newId, "母本");

        SourceIndividual entity = SourceIndividual.builder()
                .id(newId)
                .factoryId(factoryId)
                .individualCode(code)
                .sireIndividualId(sireId)
                .damIndividualId(damId)
                .tagNumber(normaliseTagOrNull(request.getTagNumber()))
                .species(trimToNull(request.getSpecies()))
                .breed(trimToNull(request.getBreed()))
                .sex(trimToNull(request.getSex()))
                .birthDate(request.getBirthDate())
                .individualType(requireValidType(request.getIndividualType()))
                .entryDate(request.getEntryDate())
                .originFarm(trimToNull(request.getOriginFarm()))
                .externalGeneBankId(trimToNull(request.getExternalGeneBankId()))
                .dnaSampleCode(trimToNull(request.getDnaSampleCode()))
                .extAttributes(request.getExtAttributes())
                .notes(trimToNull(request.getNotes()))
                .build();
        // 不传就用实体默认 UNSAMPLED —— ⛔ 不在 DTO 里再写一份默认值(两份会漂)。
        if (request.getDnaVerificationStatus() != null) {
            entity.setDnaVerificationStatus(request.getDnaVerificationStatus());
        }

        try {
            return toDTO(repository.saveAndFlush(entity));
        } catch (DataIntegrityViolationException e) {
            // 🔴 只认**那一条**唯一索引。
            //
            // 2026-09-14 变异对照实测: 第一版这里是无条件 `throw 409 档案编号已存在`。
            // 给实体默认值做变异(dnaVerificationStatus 初始化改成 null)之后, 插入撞的是
            // `NOT NULL` 约束 —— 而这段代码把它翻译成了「档案编号已存在: SI-0001」。
            // 13 条测试全部以这句**完全错误**的业务话术失败, 现场看到的会是
            // 「换个编号再试」, 而真相是数据库列不允许 NULL。
            // ⇒ 认不出来的完整性冲突必须**原样抛出去**(500 + 原始堆栈), ⛔ 不许硬套一个
            //    听起来合理的业务解释 —— 那比没有解释更糟。
            if (isDuplicateIndividualCode(e)) {
                // 并发下 check-then-insert 补不住 —— 排他真正发生在库上那条部分唯一索引。
                log.warn("源头个体建档撞唯一索引: factoryId={}, individualCode={}", factoryId, code);
                throw new BusinessException(409, "档案编号已存在: " + code)
                        .withCode("DUPLICATE")
                        .withHint("换一个档案编号, 或直接打开已有的那份档案");
            }
            log.error("源头个体建档撞到未预期的完整性约束: factoryId={}, individualCode={}",
                    factoryId, code, e);
            throw e;
        }
    }

    @Transactional
    public SourceIndividualDTO update(String factoryId, String id, UpdateSourceIndividualRequest request) {
        if (request.getSireIndividualId() != null || request.getDamIndividualId() != null) {
            // 改系谱: 先按 id 有序锁住「自己 + 新父本/母本 + 它们的全部祖先」, 锁后重读父本指针判成环。
            // ⚠️ 必须排在 require() 之前: 锁查询把自己这一行载入持久化上下文, require 拿到的是加锁时的最新值。
            lockPedigreeAndRejectCycle(factoryId, id,
                    pedigreeParent(request.getSireIndividualId(), id, "父本"),
                    pedigreeParent(request.getDamIndividualId(), id, "母本"));
        }
        SourceIndividual entity = require(factoryId, id);

        // partial body: 只写回非 null 的字段 (语义与 UpdateMaterialBatchRequest 一致)。
        if (request.getTagNumber() != null) {
            entity.setTagNumber(normaliseTagOrNull(request.getTagNumber()));
        }
        if (request.getSpecies() != null) {
            entity.setSpecies(trimToNull(request.getSpecies()));
        }
        if (request.getBreed() != null) {
            entity.setBreed(trimToNull(request.getBreed()));
        }
        if (request.getSex() != null) {
            entity.setSex(trimToNull(request.getSex()));
        }
        if (request.getBirthDate() != null) {
            entity.setBirthDate(request.getBirthDate());
        }
        if (request.getIndividualType() != null) {
            entity.setIndividualType(requireValidType(request.getIndividualType()));
        }
        if (request.getEntryDate() != null) {
            entity.setEntryDate(request.getEntryDate());
        }
        if (request.getOriginFarm() != null) {
            entity.setOriginFarm(trimToNull(request.getOriginFarm()));
        }
        if (request.getExternalGeneBankId() != null) {
            entity.setExternalGeneBankId(trimToNull(request.getExternalGeneBankId()));
        }
        if (request.getDnaSampleCode() != null) {
            entity.setDnaSampleCode(trimToNull(request.getDnaSampleCode()));
        }
        if (request.getDnaVerificationStatus() != null) {
            entity.setDnaVerificationStatus(request.getDnaVerificationStatus());
        }
        if (request.getSireIndividualId() != null) {
            entity.setSireIndividualId(
                    requireParentInSameFactory(factoryId, request.getSireIndividualId(), id, "父本"));
        }
        if (request.getDamIndividualId() != null) {
            entity.setDamIndividualId(
                    requireParentInSameFactory(factoryId, request.getDamIndividualId(), id, "母本"));
        }
        if (request.getExtAttributes() != null) {
            entity.setExtAttributes(request.getExtAttributes());
        }
        if (request.getNotes() != null) {
            entity.setNotes(trimToNull(request.getNotes()));
        }
        return toDTO(repository.saveAndFlush(entity));
    }

    /**
     * 撤销: 必填原因(≤255); 现挂载或曾挂载过原料批次、或已被别的个体当作父本/母本的个体不许撤销
     * (撤销会让它从溯源链/系谱里消失); 先落原因/撤销人/时间再软删, 行保留,
     * 可经 {@link #listRevoked} 查回。
     *
     * <p>🔴 先 {@code FOR UPDATE} 锁住个体行再查引用 —— 挂批次({@link #requireLinkable})和
     * 挂系谱({@code requireParentInSameFactory})也锁同一行, 三者在这一行上串行。
     * ⛔ 这里不再提供不查引用、不留原因的「直接软删」入口。
     */
    @Transactional
    public SourceIndividualDTO revoke(String factoryId, String id, String reason, String revokedBy) {
        String r = reason == null ? null : reason.trim();
        if (!StringUtils.hasText(r)) {
            throw new BusinessException(400, "撤销原因不能为空");
        }
        if (r.length() > 255) {
            throw new BusinessException(400, "撤销原因最长 255 字");
        }
        SourceIndividual entity = repository.lockByIdAndFactoryId(id, factoryId)
                .orElseThrow(() -> new BusinessException(404, "源头个体档案不存在: " + id));
        List<SourceIndividual> offspring = repository.findOffspring(factoryId, id);
        if (!offspring.isEmpty()) {
            String codes = offspring.stream().limit(5).map(SourceIndividual::getIndividualCode)
                    .collect(java.util.stream.Collectors.joining("、"));
            throw new BusinessException(409, "已作为 " + offspring.size() + " 头个体(" + codes
                    + (offspring.size() > 5 ? " 等" : "") + ")的父本/母本，不能撤销")
                    .withCode("IN_USE_PEDIGREE")
                    .withHint("先改正这些后代档案里的父本/母本, 再撤销该个体档案");
        }
        List<MaterialBatch> used = materialBatchRepository
                .findByFactoryIdAndSourceIndividualIdOrderByReceiptDateDesc(factoryId, id);
        if (!used.isEmpty()) {
            String batchNos = used.stream().limit(5).map(MaterialBatch::getBatchNumber)
                    .collect(java.util.stream.Collectors.joining("、"));
            throw new BusinessException(409, "已被批次 " + batchNos
                    + (used.size() > 5 ? " 等 " + used.size() + " 个批次" : "") + " 使用，不能撤销")
                    .withCode("IN_USE")
                    .withHint("可在个体谱系查看当前挂载的批次");
        }
        // 先查现挂载，再查解除日志。解除在同一事务内清除挂载并写日志。
        if (!operationLogRepository.findMaterialBatchUnlinksByIndividual(factoryId, id).isEmpty()) {
            throw new BusinessException(409, "该个体曾挂载原料批次，档案需保留以供追溯和召回")
                    .withCode("IN_USE_HISTORY")
                    .withHint("可在个体谱系的「曾挂载」分组查看批次及下游去向");
        }
        entity.setRevokeReason(r);
        entity.setRevokedBy(revokedBy);
        entity.setRevokedAt(java.time.LocalDateTime.now());
        SourceIndividualDTO dto = toDTO(repository.saveAndFlush(entity));
        repository.delete(entity);
        return dto;
    }

    /** 已撤销档案(只读), 带 factory_id。 */
    @Transactional(readOnly = true)
    public List<SourceIndividualDTO> listRevoked(String factoryId) {
        return repository.findRevokedByFactoryId(factoryId).stream()
                .map(SourceIndividualService::toDTO).toList();
    }

    /**
     * 原料批次要挂这头个体前的校验: 必须是<b>本厂、未撤销</b>的档案, 否则拒绝。
     *
     * <p>库上 {@code material_batches.source_individual_id} 没有 FK(V20261101_42 刻意不加),
     * 所以这是唯一一道闸。⚠️ 必须在调用方的写事务里调用 —— 这里对个体行加的
     * {@code FOR UPDATE} 要一直持有到批次落库提交, 才能和 {@link #revoke} 串行。
     *
     * @return 归一化后的 id(空/空白 = 不挂个体, 返回 {@code null})
     * @throws BusinessException 409 已撤销 / 400 不存在或不属于本工厂
     */
    @Transactional
    public String requireLinkable(String factoryId, String rawId) {
        String id = trimToNull(rawId);
        if (id == null) {
            return null;
        }
        if (repository.lockByIdAndFactoryId(id, factoryId).isPresent()) {
            return id;
        }
        if (repository.countDeletedByIdAndFactoryId(id, factoryId) > 0) {
            throw new BusinessException(409, "源头个体档案已撤销, 不能再挂到批次上: " + id)
                    .withCode("SOURCE_INDIVIDUAL_REVOKED")
                    .withHint("刷新个体列表, 选一个有效的个体档案");
        }
        throw new BusinessException(400, "源头个体档案不存在或不属于本工厂: " + id)
                .withCode("SOURCE_INDIVIDUAL_NOT_FOUND")
                .withHintTarget("sourceIndividualId");
    }

    private static String requireValidType(String raw) {
        String t = trimToNull(raw);
        if (t == null) {
            return null;
        }
        String upper = t.toUpperCase();
        if (!upper.equals("LIVE") && !upper.equals("CARCASS")) {
            throw new BusinessException(400, "个体类型只能是 LIVE(活体) 或 CARCASS(胴体): " + raw);
        }
        return upper;
    }

    // ── 内部 ──────────────────────────────────────────────────────────────

    /**
     * 这次完整性冲突是不是<b>档案编号撞了</b>?
     *
     * <p>判据是索引名 {@code uk_source_individual_code} —— 它由迁移
     * {@code V20261101_42} 创建, 是这张表上唯一一条业务唯一索引。
     * ⚠️ 这是个<b>代理判据</b>: 它依赖驱动把约束名放进异常消息里(PG 会, H2 也会)。
     * 认不出来时<b>宁可放过</b>(原样抛出 ⇒ 500 + 完整堆栈), ⛔ 也不要猜 ——
     * 猜错的代价是给用户一句自信而错误的业务话术。
     */
    private static boolean isDuplicateIndividualCode(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && message.toLowerCase().contains("uk_source_individual_code")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 系谱引用校验 —— 空串当「没填」, 其余一律要能在<b>同一个工厂</b>里查得到。
     *
     * <p>三条规则, 每条各自 422 并说清是哪一条:
     * <ol>
     *   <li>不能指向自己(一头个体不可能是自己的父本)</li>
     *   <li>必须是本厂已存在的活档案 —— <b>查不到就报错</b>, ⛔ 不静默置空:
     *       静默置空会让用户以为系谱记上了, 而库里那一格是空的。</li>
     *   <li>别厂的个体也算查不到 —— 库上那条 FK 只保证「这个 id 存在」,
     *       保证不了「它是本厂的」(PK 里没有 factory_id)。两道各管一半, 都不能省。</li>
     * </ol>
     *
     * @param selfId 正在建/改的那一条自己的 id, 用来判「指向自己」
     * @return 归一化后的父本 id(没填时为 {@code null})
     */
    private String requireParentInSameFactory(String factoryId, String rawParentId,
                                              String selfId, String role) {
        String parentId = trimToNull(rawParentId);
        if (parentId == null) {
            return null;
        }
        if (parentId.equals(selfId)) {
            throw new BusinessException(422, role + "不能指向个体自己")
                    .withCode("INVALID_PEDIGREE");
        }
        // 锁父本行: 与 revoke 的 FOR UPDATE 串行, 防止「刚通过校验, 父本就被撤销」。
        if (repository.lockByIdAndFactoryId(parentId, factoryId).isEmpty()) {
            throw new BusinessException(422,
                    role + "个体档案不存在或不属于本工厂: " + parentId)
                    .withCode("INVALID_PEDIGREE")
                    .withHint("先建立" + role + "的个体档案, 再回来填这一栏");
        }
        return parentId;
    }

    /** 一条系谱边的上限保护: 祖先超过这么多仍没走完, 视为数据异常, 拒绝而不是放行。 */
    private static final int MAX_PEDIGREE_NODES = 10_000;
    /** 加锁后祖先集合仍在变(别人同时改系谱)的重试轮数; 用尽就拒绝, ⛔ 不在没锁全的情况下放行。 */
    private static final int MAX_PEDIGREE_LOCK_ROUNDS = 3;

    /** 请求里的父本/母本: null = 不改, 空白 = 清空(都不需要成环校验); 指向自己直接 422。 */
    private static String pedigreeParent(String raw, String selfId, String role) {
        String parentId = trimToNull(raw);
        if (parentId != null && parentId.equals(selfId)) {
            throw new BusinessException(422, role + "不能指向个体自己")
                    .withCode("INVALID_PEDIGREE");
        }
        return parentId;
    }

    /**
     * 系谱成环校验 (#1844 终审 L-a)。
     *
     * <p>把 {@code selfId} 的父本/母本设成 P 时, 如果 P 的祖先链(父本、母本两条都走)里已经有 selfId,
     * 写进去就成环 —— 409 {@code PEDIGREE_CYCLE}, 说清是哪一头。
     *
     * <p>🔴 并发: 两人同时把 X、A 设成对方的父本时, 只「各锁父本行」会交叉等待(PG 40P01 → 500)。
     * 这里把「自己 + 新父本 + 新父本的全部祖先」<b>按 id 排序</b>后逐行 {@code FOR UPDATE}:
     * 两边锁序一致, 后到的一方等先到的一方提交, 然后在<b>锁后</b>重读父本指针(标量查询, 不吃持久化上下文缓存),
     * 看到对方刚写的那条边 ⇒ 稳定得到 409, 而不是死锁。
     * 写系谱的一方总会锁住被改的那一行(自己), 而校验方锁住了它看到的整条祖先链, 所以任何一条会补成环的边
     * 都要和校验方在某一行上串行。锁后祖先集合变大(加锁前后有人改了链)时: 新增的 id 全部排在已锁最大 id
     * 之后才补锁再查(锁序仍单调), 否则直接 409 {@code PEDIGREE_BUSY} —— ⛔ 不乱序补锁 (#1968 L-1);
     * 最多 {@link #MAX_PEDIGREE_LOCK_ROUNDS} 轮。
     */
    private void lockPedigreeAndRejectCycle(String factoryId, String selfId, String sireId, String damId) {
        List<String> parents = java.util.stream.Stream.of(sireId, damId)
                .filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Set<String> want = new java.util.TreeSet<>();
        want.add(selfId);
        want.addAll(ancestorsIncluding(factoryId, parents));
        java.util.Set<String> locked = new java.util.HashSet<>();
        java.util.Map<String, String> codes = new java.util.HashMap<>();
        for (int round = 0; round < MAX_PEDIGREE_LOCK_ROUNDS; round++) {
            for (String lockId : want) {
                if (locked.add(lockId)) {
                    repository.lockByIdAndFactoryId(lockId, factoryId)
                            .ifPresent(si -> codes.put(si.getId(), si.getIndividualCode()));
                }
            }
            if (!codes.containsKey(selfId)) {
                throw new BusinessException(404, "源头个体档案不存在: " + selfId);
            }
            // 锁后重读: 逐个父本判, 才能说清是父本还是母本那一侧成环。
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String parentId : parents) {
                java.util.Set<String> chain = ancestorsIncluding(factoryId, List.of(parentId));
                if (chain.contains(selfId)) {
                    String role = parentId.equals(sireId) ? "父本" : "母本";
                    String parentCode = codes.getOrDefault(parentId, parentId);
                    throw new BusinessException(409, role + "「" + parentCode + "」是「" + codes.get(selfId)
                            + "」的后代, 设为" + role + "会让系谱成环")
                            .withCode("PEDIGREE_CYCLE")
                            .withHint("核对耳标/档案编号, 一头个体不能同时是另一头的祖先和后代")
                            .withHintTarget(role.equals("父本") ? "sireIndividualId" : "damIndividualId");
                }
                seen.addAll(chain);
            }
            java.util.TreeSet<String> missing = new java.util.TreeSet<>(seen);
            missing.removeAll(locked);
            if (missing.isEmpty()) {
                return;
            }
            // #1968 L-1: 补锁只许「全部排在已锁最大 id 之后」—— 否则就是乱序加锁, 能和按序加锁的事务交叉等待
            // (PG 40P01 → 500)。⛔ 不乱序补锁, 直接 409 让用户重试。
            if (missing.first().compareTo(java.util.Collections.max(locked)) < 0) {
                throw pedigreeBusy();
            }
            want = missing;
        }
        throw pedigreeBusy();
    }

    private static BusinessException pedigreeBusy() {
        return new BusinessException(409, "系谱正在被同时修改, 本次未保存")
                .withCode("PEDIGREE_BUSY")
                .withHint("稍后重试");
    }

    /** {@code starts} 本身 + 沿父本、母本两条链向上的全部祖先(本厂、未撤销)。 */
    private java.util.Set<String> ancestorsIncluding(String factoryId, java.util.Collection<String> starts) {
        java.util.Set<String> seen = new java.util.LinkedHashSet<>(starts);
        java.util.List<String> frontier = new java.util.ArrayList<>(starts);
        while (!frontier.isEmpty()) {
            if (seen.size() > MAX_PEDIGREE_NODES) {
                throw new BusinessException(409, "系谱层级过多, 无法完成成环校验, 本次未保存")
                        .withCode("PEDIGREE_TOO_DEEP");
            }
            java.util.List<String> next = new java.util.ArrayList<>();
            for (Object[] row : repository.findParentLinks(factoryId, frontier)) {
                for (int i = 1; i <= 2; i++) {
                    Object parent = row[i];
                    if (parent != null && seen.add(parent.toString())) {
                        next.add(parent.toString());
                    }
                }
            }
            frontier = next;
        }
        return seen;
    }

    /** 按 id 排序逐行 {@code FOR UPDATE}(跳过 null); 与 {@link #lockPedigreeAndRejectCycle} 同一锁序。 */
    private void lockInIdOrder(String factoryId, java.util.Collection<String> ids) {
        ids.stream().filter(java.util.Objects::nonNull).distinct().sorted()
                .forEach(lockId -> repository.lockByIdAndFactoryId(lockId, factoryId));
    }

    private SourceIndividual require(String factoryId, String id) {
        return repository.findByIdAndFactoryId(id, factoryId)
                .orElseThrow(() -> new BusinessException(404, "源头个体档案不存在: " + id));
    }

    /**
     * 耳标号归一化: 去掉空白与常见分隔符, 只留字母数字。
     *
     * <p>与 {@code VisionVerifyService} 对 VL 读出来的 tagNumber 做的处理<b>是同一个方法</b> ——
     * ⛔ 两边各写一份归一化, 迟早会出现「拍照查得到、手输查不到」。
     */
    public static String normaliseTag(String raw) {
        return raw == null ? null : raw.replaceAll("[^A-Za-z0-9]", "").toUpperCase();
    }

    private static String normaliseTagOrNull(String raw) {
        String n = normaliseTag(raw);
        return StringUtils.hasText(n) ? n : null;
    }

    private static String trimToNull(String s) {
        return StringUtils.hasText(s) ? s.trim() : null;
    }

    public static SourceIndividualDTO toDTO(SourceIndividual e) {
        if (e == null) {
            return null;
        }
        return SourceIndividualDTO.builder()
                .id(e.getId())
                .factoryId(e.getFactoryId())
                .individualCode(e.getIndividualCode())
                .tagNumber(e.getTagNumber())
                .species(e.getSpecies())
                .breed(e.getBreed())
                .sex(e.getSex())
                .birthDate(e.getBirthDate())
                .originFarm(e.getOriginFarm())
                .externalGeneBankId(e.getExternalGeneBankId())
                .dnaSampleCode(e.getDnaSampleCode())
                .dnaVerificationStatus(e.getDnaVerificationStatus())
                // 读不到状态就让它是 null —— ⛔ 不兜底成「未采样」(核心原则 1)。
                .dnaVerificationStatusDisplayName(e.getDnaVerificationStatus() == null
                        ? null : e.getDnaVerificationStatus().getDisplayName())
                .sireIndividualId(e.getSireIndividualId())
                .damIndividualId(e.getDamIndividualId())
                .extAttributes(e.getExtAttributes())
                .notes(e.getNotes())
                .individualType(e.getIndividualType())
                .entryDate(e.getEntryDate())
                .revokeReason(e.getRevokeReason())
                .revokedBy(e.getRevokedBy())
                .revokedAt(e.getRevokedAt())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .version(e.getVersion())
                .build();
    }
}
