package com.cretas.aims.service.reports;

import com.cretas.aims.ai.client.PythonLLMClient;
import com.cretas.aims.client.PythonAnalysisIdentity;
import com.cretas.aims.entity.AIAnalysisResult;
import com.cretas.aims.entity.Factory;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryType;
import com.cretas.aims.i18n.AiOutputLanguage;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.SupportedLocale;

import static com.cretas.aims.service.reports.OperatingReportOutputText.message;
import com.cretas.aims.repository.FactoryRepository;
import com.cretas.aims.repository.config.AIReportPromptConfigRepository;
import com.cretas.aims.service.PermissionService;
import com.cretas.aims.service.consent.LlmEgressRedactor;
import com.cretas.aims.service.smartbi.VersionedAiResultCache;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
public class OperatingReportGenerator {
    private final FactoryRepository factories;
    private final PermissionService permissions;
    private final OperatingReportCollector collector;
    private final OperatingReportAssembler assembler;
    private final OperatingReportCodec codec;
    private final OperatingReportStore store;
    private final PythonLLMClient model;
    private final AIReportPromptConfigRepository prompts;
    @org.springframework.beans.factory.annotation.Autowired
    private VersionedAiResultCache resultCache;
    /** 发给模型前脱敏; 单测直接 new 本类时用默认实例。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.consent.LlmEgressGuard llmEgressGuard=com.cretas.aims.service.consent.LlmEgressGuard.standalone();
    static final String EGRESS_SITE="operating-report";
    /** 工艺保密: 发给模型的快照不带当前调用者 (定时任务 = 无权) 无权查看的保密产品的成本/毛利 (Steve 10-29); 单测直接 new 本类时用「没有保密产品」的默认实例。 */
    @org.springframework.beans.factory.annotation.Autowired
    private com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope llmCostScope=com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.standalone();
    public OperatingReportGenerator(FactoryRepository factories,PermissionService permissions,OperatingReportCollector collector,
                                    OperatingReportAssembler assembler,OperatingReportCodec codec,OperatingReportStore store,
                                    PythonLLMClient model,AIReportPromptConfigRepository prompts){
        this.factories=factories;this.permissions=permissions;this.collector=collector;this.assembler=assembler;
        this.codec=codec;this.store=store;this.model=model;this.prompts=prompts;
    }
    public boolean isFactory(String factoryId){return factories.findById(factoryId).map(f->f.getType()==FactoryType.FACTORY).orElse(false);}
    /** Legacy contracts are retained only for an explicitly known non-factory tenant. */
    public boolean usesLegacyReportContract(String factoryId){
        return factories.findById(factoryId).map(f->f.getType()!=null&&f.getType()!=FactoryType.FACTORY).orElse(false);
    }
    /** Only the existing scheduled application entry calls this; no HTTP actor can fall back here. */
    public AIAnalysisResult scheduled(String factoryId,String type,LocalDate start,LocalDate end){
        Factory authorizedFactory=factories.findById(factoryId).orElseThrow(()->new com.cretas.aims.exception.BusinessException(403,"Factory capability unavailable"));
        OperatingReportContext context=OperatingReportContext.scheduled(authorizedFactory,MDC.get("correlationId"));
        validatePeriod(type,start,end);
        AIAnalysisResult report=generate(context,type,start,end,true,null);
        if(codec.decode(report.getAnalysisText()).orElseThrow().status()==OperatingReportSnapshot.Status.FAILED)
            throw new IllegalStateException("Scheduled operating report failed; reason saved in report history");
        return report;
    }
    public AIAnalysisResult manual(String factoryId,User actor,String type,LocalDate start,LocalDate end){
        OperatingReportContext context=OperatingReportContext.manual(factoryId,actor,permissions,MDC.get("correlationId"));
        if(!isFactory(factoryId))throw new com.cretas.aims.exception.BusinessException(403,"Operating report factory scope required");
        validatePeriod(type,start,end);
        return generate(context,type,start,end,false,null);
    }

    public java.util.Optional<Long> busyDailyId(String factoryId, LocalDate day) {
        return store.busyDailyId(factoryId, day);
    }

    public void retryBusyDaily(String factoryId, LocalDate day, long target) {
        var context = OperatingReportContext.scheduled(factories.findById(factoryId).orElseThrow(), MDC.get("correlationId"));
        validatePeriod("daily", day, day);
        var row = generate(context, "daily", day, day, true, target);
        var result = codec.decode(row.getAnalysisText()).orElseThrow();
        log.info("Daily report retry factory={}, id={}, status={}, reason={}", factoryId, row.getId(), result.status(), result.failure());
    }

    private AIAnalysisResult generate(OperatingReportContext context,String type,LocalDate start,LocalDate end,boolean automatic,Long retryId){
        String language = RequestLocaleContext.currentLanguage();
        OperatingReportSnapshot.Failure stage=OperatingReportSnapshot.Failure.SOURCE_UNAVAILABLE;
        try {
            OperatingReportAssembler.Input input=collector.collect(context,type,start,end);
            OperatingReportSnapshot snapshot=assembler.assemble(input);
            boolean collectedLedger = input.receipts().stream()
                    .anyMatch(source -> source.endpoint().startsWith("ar-ap/"));
            if (!collectedLedger) snapshot = OperatingReportProjection.withoutLedger(snapshot);
            // 工艺保密: 给模型的是另一份快照 —— 产品毛利榜去掉保密产品, 毛利汇总只在剩下的产品上重算;
            // 保存/展示的快照不变。取不到保密范围就按取数失败记 (不发)。
            var secret=llmCostScope.forCurrentCaller(context.factoryId());
            // 与页面读取遮挡同一个集合: 保密产品、计划锚点、同计划联产的普通产品
            Map<String,Object> promptHigh=OperatingReportGrossMarginQuery.withoutProducts(input.marginHigh(),secret.withheldProducts(),secret.protectedProductTypeIds(),false);
            Map<String,Object> promptLow=OperatingReportGrossMarginQuery.withoutProducts(input.marginLow(),secret.withheldProducts(),secret.protectedProductTypeIds(),true);
            int excludedRows=((Number)promptHigh.get("excludedRowCount")).intValue();
            int excludedProducts=((Number)promptHigh.get("excludedProtectedProductCount")).intValue();
            // Fetch timestamps are provenance for the saved report. They do not change its AI input.
            var promptReceipts=input.receipts().stream()
                    .map(source->new OperatingReportSnapshot.SourceReceipt(source.endpoint(),null,source.basis())).toList();
            OperatingReportSnapshot promptSnapshot=assembler.assemble(new OperatingReportAssembler.Input(input.type(),input.start(),input.end(),
                    null,promptReceipts,input.sales(),input.previous(),input.lastYear(),input.region(),promptHigh,promptLow,
                    input.aging(),input.income(),input.inventory(),input.inventoryCostCoverage()));
            if (!collectedLedger) promptSnapshot = OperatingReportProjection.withoutLedger(promptSnapshot);
            var modelInput = codec.modelInput(promptSnapshot);
            stage=OperatingReportSnapshot.Failure.MODEL_UNAVAILABLE;
            String system = message(language, "prompt.system", language);
            String prompt = message(language, "prompt.user");
            var config=prompts.findFirstByFactoryIdAndReportTypeAndIsActiveTrueOrderByPriorityDesc(context.factoryId(),type)
                    .orElseGet(()->prompts.findFirstByFactoryIdIsNullAndReportTypeAndIsActiveTrueOrderByPriorityDesc(type).orElse(null));
            system+=llmCostScope.harnessFor(context.factoryId());
            system = AiOutputLanguage.prompt(system, language);
            if(config!=null)prompt+=message(language, "prompt.focus")+config.getPromptTemplate()+"\n";
            if(excludedRows>0)prompt+="产品毛利与毛利汇总"+com.cretas.aims.service.processsecret.ProcessSecretLlmCostScope.note(excludedProducts)+"\n";
            if(modelInput.partial())prompt+=message(language, "prompt.partial")+"\n";
            prompt+=message(language, "prompt.snapshot")+"\n"+modelInput.json();
            // 快照里的指标标签 / 工厂关注方向可能带客户、人名、保密产品名: 换代号再发, 脱敏不了按模型不可用记失败
            var redacted=llmEgressGuard.textsWithRecord(EGRESS_SITE,context.factoryId(),promptSnapshot,java.util.Map.of(),java.util.List.of(system,prompt));
            if(redacted.refused())throw new IllegalStateException("Operating report prompt could not be redacted");
            // Existing configured application model client; no process, credential or provider override.
            stage=OperatingReportSnapshot.Failure.MODEL_OUTPUT_INVALID;
            OperatingReportCodec.Conclusions conclusions;
            if (automatic) {
                var identity = PythonAnalysisIdentity.forJob(context.factoryId());
                conclusions = resultCache == null ? requestInsights(identity, redacted, modelInput, language)
                        : resultCache.reuse("operating-report", identity,
                                List.of(system, prompt, redacted.text(0), redacted.text(1), message(language, "prompt.retry", language),
                                        new java.util.TreeMap<>(modelInput.ids()).toString()),
                                new TypeReference<OperatingReportCodec.Conclusions>() {},
                                () -> requestInsights(identity, redacted, modelInput, language));
            } else {
                conclusions = requestInsights(null, redacted, modelInput, language);
            }
            snapshot=snapshot.withInsights(conclusions.insights()).withOmittedConclusions(conclusions.omitted()).withAudit(context.audit("SUCCESS"));
            stage=OperatingReportSnapshot.Failure.GENERATION_FAILED;
            if (retryId != null) return store.replaceBusyDaily(context.factoryId(), retryId, snapshot);
            return store.save(context.factoryId(),snapshot,automatic);
        } catch(Exception exception){
            if (exception instanceof com.cretas.aims.exception.BusinessException error) {
                if ("LOCAL_MODEL_BUSY".equals(error.getErrorCode())) {
                    stage = OperatingReportSnapshot.Failure.MODEL_BUSY;
                } else if ("LOCAL_MODEL_UNAVAILABLE".equals(error.getErrorCode())) {
                    stage = OperatingReportSnapshot.Failure.MODEL_UNAVAILABLE;
                }
            }
            if (exception instanceof ModelUnavailable) stage=OperatingReportSnapshot.Failure.MODEL_UNAVAILABLE;
            if (exception instanceof OperatingReportCodec.InvalidOutput rejected) {
                log.warn("Operating report retry rejected: check={}", rejectionCode(rejected));
            }
            log.warn("Operating report failed: factory={}, run={}, code={}",context.factoryId(),context.audit("FAILED").runId(),stage);
            if (retryId != null) return store.replaceBusyDaily(context.factoryId(), retryId,
                    OperatingReportStore.failedSnapshot(type, start, end, stage, context.audit("FAILED")));
            return store.failure(context.factoryId(),type,start,end,stage,automatic,context.audit("FAILED"));
        }
    }

    private OperatingReportCodec.Conclusions requestInsights(PythonAnalysisIdentity identity,
            LlmEgressRedactor.Result redacted, OperatingReportModelInput input, String language) {
        String output = modelOutput(identity, redacted, "");
        try {
            return parseInsights(output, input, identity != null, language, redacted);
        } catch (IllegalArgumentException firstReject) {
            log.warn("Operating report output rejected, retrying once: check={}", rejectionCode(firstReject));
            String retry = message(language, "prompt.retry", language);
            return parseInsights(modelOutput(identity, redacted, retry), input, identity != null,
                    language, redacted);
        }
    }

    private OperatingReportCodec.Conclusions parseInsights(String output,
            OperatingReportModelInput input, boolean automatic, String language, LlmEgressRedactor.Result redacted) {
        var conclusions = codec.parseModelOutput(output, input);
        var insights = conclusions.insights();
        if (automatic && insights.isEmpty()) {
            throw new OperatingReportCodec.InvalidOutput("no-insights");
        }
        if (!SupportedLocale.DEFAULT.equals(language)) {
            var names = OperatingReportCodec.businessNames(input.snapshot().sections().stream()
                    .flatMap(section -> section.metrics().stream()).toList());
            for (var insight : insights) {
                if (insight.kind() != OperatingReportSnapshot.InsightKind.NARRATIVE) continue;
                String prose = OperatingReportCodec.withoutNames(redacted.withoutRestoredNames(insight.text()), names);
                if (HAN.matcher(prose.replaceAll("\\{\\{[^{}]+}}", "")).find()
                        || !AiOutputLanguage.valid(prose, language)) {
                    throw new OperatingReportCodec.InvalidOutput("narrative-language");
                }
            }
        }
        return conclusions;
    }

    private static final java.util.regex.Pattern HAN = java.util.regex.Pattern.compile("\\p{IsHan}");

    private static String rejectionCode(IllegalArgumentException rejection) {
        return rejection instanceof OperatingReportCodec.InvalidOutput ? rejection.getMessage() : "invalid-model-output";
    }

    private String modelOutput(PythonAnalysisIdentity identity,
            LlmEgressRedactor.Result redacted, String suffix) {
        if (identity == null) {
            try {
                return redacted.restoreJsonText(model.chat(redacted.text(0), redacted.text(1) + suffix));
            } catch (com.cretas.aims.exception.BusinessException error) {
                if ("LOCAL_MODEL_BUSY".equals(error.getErrorCode())) throw error;
                throw new ModelUnavailable();
            } catch (RuntimeException failure) {
                throw new ModelUnavailable();
            }
        }
        var response = model.chatForAutomaticReport(identity, redacted.text(0), redacted.text(1) + suffix);
        if (response == null || !response.isCompleteText()) {
            throw new ModelUnavailable();
        }
        return redacted.restoreJsonText(response.getContent());
    }

    private static final class ModelUnavailable extends RuntimeException {
    }
    static void validatePeriod(String type,LocalDate start,LocalDate end){
        if(!Set.of("daily","weekly","monthly").contains(type)||start==null||end==null||start.isAfter(end))throw new IllegalArgumentException("Invalid operating report period");
        if(type.equals("daily")&&!start.equals(end))throw new IllegalArgumentException("Daily report requires one date");
        if(type.equals("weekly")&&java.time.temporal.ChronoUnit.DAYS.between(start,end)!=6)throw new IllegalArgumentException("Weekly report requires seven days");
        if(type.equals("monthly")&&(!start.equals(YearMonth.from(start).atDay(1))||!end.equals(YearMonth.from(start).atEndOfMonth())))throw new IllegalArgumentException("Monthly report requires one complete calendar month");
    }
}
