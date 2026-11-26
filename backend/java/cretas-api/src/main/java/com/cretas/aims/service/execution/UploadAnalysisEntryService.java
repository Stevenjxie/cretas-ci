package com.cretas.aims.service.execution;

import com.cretas.aims.client.PythonSmartBIClient;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.conversation.ConversationContext;
import com.cretas.aims.dto.conversation.ConversationMessage;
import com.cretas.aims.service.ClarificationChoiceMatcher;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.ConversationService;
import com.cretas.aims.dto.intent.IntentMatchResult;
import com.cretas.aims.entity.smartbi.enums.UploadStatus;
import com.cretas.aims.entity.smartbi.postgres.SmartBiPgExcelUpload;
import com.cretas.aims.repository.smartbi.postgres.SmartBiPgExcelUploadRepository;
import com.cretas.aims.service.canvas.ThresholdKeys;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 「问数据」单一入口第一片 (B355-S1A): 已选上传表是正常识别那一次请求里的一个能力候选 ({@value #CODE})。
 *
 * <p>结构 (organizer 第 1 轮返修后): 本类不再单独调决策。流程由 SseStreamingService 在<b>正常识别处</b>驱动:
 * <ol>
 *   <li>{@link #applies}: 新契约 + uploadId + 非 system + 无客户端 intentCode + 本厂开关;</li>
 *   <li>{@link #verify}: 归属 (按路径工厂) + 状态, 失败 = 同一句拒绝、零模型请求;</li>
 *   <li>通过后 id 放进 {@link UploadRecognitionScope}, 由 AIIntentServiceImpl 并进那一次识别请求的 uploadSource
 *       (同一口径的出站脱敏、同一熔断/计量, 带上传源的请求不碰按原话缓存);</li>
 *   <li>识别结果 {@link #choseUpload} 才调 {@link #stream}: 执行前再验一次归属, 逐块转发上传流事件, 恰好一个终态;
 *       选系统能力 / 先问 / 没答出来由原流程用这一次结果继续, 本类不再识别第二遍。</li>
 * </ol>
 * 客户端传的 intentCode 一律不算决策; 本类没有任何写执行依赖。金额遮蔽由 Python 上传流按转发的可信身份执行。
 */
@Slf4j
@Service
public class UploadAnalysisEntryService {

    public static final String CODE = "UPLOAD_ANALYSIS";
    public static final int CONTRACT_VERSION = 1;
    static final String FAILURE_MESSAGE = "表格分析中断了，没有得到完整结果，请重新提问。";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ThresholdResolverService thresholds;
    /** smartbi.postgres.enabled=false 的部署里没有这个库: 取不到就按「找不到表」拒绝, 不让整个应用起不来。 */
    private final ObjectProvider<SmartBiPgExcelUploadRepository> uploads;
    private final PythonSmartBIClient smartBi;
    /** 对话记忆: 记下「这一轮问的是哪张表」, 换表后只带同一张表的历史。缺席时上传流不带历史。 */
    @Autowired(required = false)
    private ConversationMemoryService memory;

    /** 澄清选项里「分析已选的表」: 展示名固定; 会话里存的意图码带 uploadId, 点选时服务端按它重验。 */
    public static final String CHOICE_NAME = "分析已选的表";
    static final String CHOICE_PREFIX = CODE + ":";
    static final String UPLOAD_ID_KEY = "uploadId";

    @Autowired
    public UploadAnalysisEntryService(ThresholdResolverService thresholds,
                                      ObjectProvider<SmartBiPgExcelUploadRepository> uploads,
                                      PythonSmartBIClient smartBi) {
        this.thresholds = thresholds;
        this.uploads = uploads;
        this.smartBi = smartBi;
    }

    /** 上传流事件转给客户端的出口 (SseStreamingService 里是 sendSseEvent(emitter, ...))。 */
    @FunctionalInterface
    public interface Sink {
        void emit(String event, Object data) throws IOException;
    }

    /** 验证结果: 要么是已验证的 uploadId, 要么是一个拒绝终态。 */
    public record Verification(Long uploadId, IntentExecuteResponse denial) {
        public boolean ok() {
            return denial == null;
        }
    }

    public boolean applies(String factoryId, IntentExecuteRequest request) {
        if (request == null || factoryId == null) return false;
        Integer version = request.getContractVersion();
        if (version == null || version < CONTRACT_VERSION || request.getUploadId() == null) return false;
        if ("system".equalsIgnoreCase(request.getSourceScope())) return false;
        if (request.getIntentCode() != null && !request.getIntentCode().isBlank()) return false;
        if (request.getUserInput() == null || request.getUserInput().isBlank()) return false;
        return enabledFor(factoryId);
    }

    /**
     * 新契约请求明确要求「按所选上传表分析」(contractVersion>=1 + uploadId + sourceScope=current_upload, 无客户端 intentCode)。
     * 这样的请求而入口不可用 (开关关 / 阈值读失败 / 能力包受限 / 非可信身份) 时, 调用方要回 {@link #entryOff} 终态,
     * 不能照常识别后由系统能力静默作答; 旧契约 (无版本) 不受影响。
     */
    public boolean wantsUploadEntry(IntentExecuteRequest request) {
        if (request == null) return false;
        Integer version = request.getContractVersion();
        return version != null && version >= CONTRACT_VERSION && request.getUploadId() != null
                && "current_upload".equalsIgnoreCase(request.getSourceScope())
                && (request.getIntentCode() == null || request.getIntentCode().isBlank())
                && request.getUserInput() != null && !request.getUserInput().isBlank();
    }

    public static final String ENTRY_OFF_CODE = "UPLOAD_ENTRY_OFF";

    /** 入口设置已变化: 一个终态, 不识别、不调模型、不写会话。前端按 intentCode 显示三语固定文案并重读开关。 */
    public static IntentExecuteResponse entryOff() {
        IntentExecuteResponse base = failure(ENTRY_OFF_CODE, "问数据入口设置已变化，请刷新页面后重新提问。");
        base.setIntentCode(ENTRY_OFF_CODE);
        return base;
    }

    boolean enabledFor(String factoryId) {
        return isEnabled(thresholds, factoryId);
    }

    /** 本厂开关的唯一判定 (服务端流入口与 feature-config 下发共用, 读失败 = 关)。 */
    public static boolean isEnabled(ThresholdResolverService thresholds, String factoryId) {
        try {
            return "true".equalsIgnoreCase(
                    thresholds.getString(factoryId, ThresholdKeys.AI_UPLOAD_ENTRY_ENABLED, "false").trim());
        } catch (RuntimeException e) {
            log.warn("上传入口开关读取失败, 按关闭处理: factoryId={} err={}", factoryId, e.getClass().getSimpleName());
            return false;
        }
    }

    /** 发任何模型请求之前: 归属 + 状态。他人 / 他厂 / 不存在 / 没处理完, 对外同一句话。 */
    public Verification verify(String factoryId, Long uploadId) {
        SmartBiPgExcelUpload source = ownedUsable(factoryId, uploadId);
        return source == null ? new Verification(null, denied()) : new Verification(source.getId(), null);
    }

    /** 这次识别结果是不是「选了上传表且不需要先问」。 */
    public static boolean choseUpload(IntentMatchResult result) {
        return result != null
                && result.getBestMatch() != null
                && CODE.equals(result.getBestMatch().getIntentCode())
                && !Boolean.TRUE.equals(result.getRequiresConfirmation());
    }

    /**
     * 执行上传流: 先再验一次归属, 然后边收边转, 返回恰好一个终态 (成功或失败)。
     * 失败 / 断流 / 上游 error / done.success=false 都是一个失败终态, 不重试、不补发别的分析请求。
     */
    public IntentExecuteResponse stream(String factoryId, IntentExecuteRequest request, Long userId,
                                        String userRole, Long uploadId, Sink sink) {
        SmartBiPgExcelUpload source = ownedUsable(factoryId, uploadId);
        if (source == null || userId == null) {
            return denied();
        }
        JsonNode[] done = new JsonNode[1];
        try {
            PythonSmartBIClient.GeneralAnalysisCall call = new PythonSmartBIClient.GeneralAnalysisCall(
                    request.getUserInput(), null, null, null, request.getSessionId(),
                    Boolean.FALSE, null, Boolean.FALSE, historyContext(factoryId, userId, request, source.getId()),
                    String.valueOf(source.getId()), Boolean.TRUE);
            smartBi.streamGeneralAnalysis(factoryId, String.valueOf(userId), userRole, call, event -> {
                JsonNode data = event.data();
                switch (event.event()) {
                    case "status" -> sink.emit("progress", Map.of("stage", "upload_analysis",
                            "message", data != null && data.isTextual() ? data.asText() : ""));
                    case "chunk", "data_source", "charts" -> sink.emit(event.event(), data);
                    case "done" -> done[0] = data;
                    default -> { /* ai_turn 等内部事件不转给客户端 */ }
                }
            });
        } catch (IOException | RuntimeException e) {
            log.warn("上传分析流失败: factoryId={} uploadId={} err={}", factoryId, uploadId, e.getClass().getSimpleName());
            return failure("UPLOAD_STREAM_FAILED", FAILURE_MESSAGE);
        }
        if (done[0] == null || !done[0].path("answer").isTextual() || done[0].path("answer").asText().isBlank()
                || (done[0].has("success") && !done[0].path("success").asBoolean(false))) {
            return failure("UPLOAD_STREAM_FAILED", FAILURE_MESSAGE);
        }
        String answer = done[0].path("answer").asText();
        Map<String, Object> payload = JSON.convertValue(done[0], new TypeReference<LinkedHashMap<String, Object>>() { });
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("source", "upload");
        metadata.put("uploadId", source.getId());
        return IntentExecuteResponse.builder()
                .intentRecognized(true)
                .intentCode(CODE)
                .status("COMPLETED")
                .message(answer)
                .formattedText(answer)
                .resultData(payload)
                .metadata(metadata)
                .sessionId(request.getSessionId())
                .executedAt(LocalDateTime.now())
                .build();
    }

    /**
     * 同一张表的追问带服务端记得的历史: 只取本人本会话里<b>记过 uploadId 且等于这张表</b>的用户话 (没有记录的旧回合不带,
     * 换表后旧表的话不会进新表的分析); 取完把这一轮的用户话连同 uploadId 记进去。历史只含用户自己说过的话。
     */
    private Map<String, Object> historyContext(String factoryId, Long userId, IntentExecuteRequest request,
                                               Long uploadId) {
        String sessionId = request.getSessionId();
        if (memory == null || sessionId == null || sessionId.isBlank() || userId == null) return null;
        List<Map<String, Object>> history = new ArrayList<>();
        try {
            ConversationContext owner = memory.getContext(sessionId);
            if (owner != null && Objects.equals(factoryId, owner.getFactoryId())
                    && Objects.equals(userId, owner.getUserId()) && Objects.equals(sessionId, owner.getSessionId())
                    && owner.getRecentMessages() != null) {
                LocalDateTime cutoff = LocalDateTime.now().minus(RecognitionHistoryResolver.SERVER_MEMORY_WINDOW);
                for (ConversationMessage m : owner.getRecentMessages()) {
                    if (m == null || m.getRole() != ConversationMessage.Role.USER || m.getContent() == null
                            || m.getContent().isBlank() || m.getTimestamp() == null || m.getTimestamp().isBefore(cutoff)
                            || m.getMetadata() == null
                            || !String.valueOf(uploadId).equals(String.valueOf(m.getMetadata().get(UPLOAD_ID_KEY)))) {
                        continue;
                    }
                    String text = m.getContent().strip();
                    // upload_id (整数) 是 Python _selected_upload_context 认的标记: 没有它历史到不了模型
                    history.add(Map.of("role", "user", "content", text.length() > RecognitionHistoryResolver.MAX_TURN_CHARS
                            ? text.substring(0, RecognitionHistoryResolver.MAX_TURN_CHARS) : text,
                            "upload_id", uploadId));
                }
            }
            ConversationMessage turn = ConversationMessage.user(request.getUserInput());
            turn.setMetadata(new LinkedHashMap<>(Map.of(UPLOAD_ID_KEY, uploadId)));
            memory.addMessage(sessionId, turn);
        } catch (RuntimeException e) {
            log.warn("上传分析历史读写失败, 本轮不带历史: failureType={}", e.getClass().getSimpleName());
        }
        if (history.size() > RecognitionHistoryResolver.MAX_RECENT_TURNS) {
            history = new ArrayList<>(history.subList(
                    history.size() - RecognitionHistoryResolver.MAX_RECENT_TURNS, history.size()));
        }
        return history.isEmpty() ? null : Map.of("history", history);
    }

    /** 点选的是「分析已选的表」: 会话里存的 uploadId (不是客户端传的) + 这次回复的文字。 */
    public record Pick(Long uploadId, String reply) { }

    /**
     * 只看不改: 这次请求是不是在点澄清选项里的「分析已选的表」。按钮点选 (客户端 intentCode 以 UPLOAD_ANALYSIS 开头,
     * 其后的 id 一概不看) 与文字回复 (「1」/名称, 无 intentCode) 都按<b>选项会话</b>里存的码判断;
     * 会话找不到 / 别人的 / 没选中这一项 → null, 请求原样走原流程。
     */
    public Pick peekPick(ConversationService conversations, IntentExecuteRequest request, String factoryId, Long userId) {
        if (conversations == null || request == null || userId == null
                || request.getSessionId() == null || request.getSessionId().isBlank()) {
            return null;
        }
        String code = request.getIntentCode();
        boolean button = code != null && code.startsWith(CODE);
        String reply;
        if (button) {
            reply = CHOICE_NAME;
        } else if ((code == null || code.isBlank()) && request.getUserInput() != null
                && !request.getUserInput().isBlank()
                && request.getUserInput().strip().length() <= ClarificationChoiceMatcher.MAX_REPLY_CHARS) {
            reply = request.getUserInput();
        } else {
            return null;
        }
        Optional<String> chosen;
        try {
            chosen = conversations.peekClarificationChoice(factoryId, userId, request.getSessionId(), reply);
        } catch (RuntimeException e) {
            return null;
        }
        if (chosen == null || chosen.isEmpty() || !chosen.get().startsWith(CHOICE_PREFIX)) return null;
        try {
            return new Pick(Long.valueOf(chosen.get().substring(CHOICE_PREFIX.length())), reply);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 点选时重验: 先比对请求带的 uploadId 与选项会话里存的 uploadId —— 请求带了且不一致 (用户在等待选择期间切了表)
     * = 选择失效终态 {@link #expiredChoice()}, 绝不流出会话里那张旧表的分析 (按钮与文字回复同一处堵住, B473)。
     * 请求没带 uploadId (旧契约客户端) 不比对。之后: 开关仍开 + 归属 + 状态; 不过 = 同一句拒绝。
     */
    public Verification verifyPick(String factoryId, Pick pick, IntentExecuteRequest request) {
        if (pick == null) return new Verification(null, expiredChoice());
        Long requested = request == null ? null : request.getUploadId();
        if (requested != null && !requested.equals(pick.uploadId())) {
            return new Verification(null, expiredChoice());
        }
        return enabledFor(factoryId) ? verify(factoryId, pick.uploadId()) : new Verification(null, denied());
    }

    /** 澄清选项里「分析已选的表」: 按钮文案 / intentCode 带 uploadId, 点选时服务端按会话里存的码重验。 */
    static IntentExecuteResponse.SuggestedAction choiceAction(String factoryId, Long uploadId, Double confidence) {
        return ClarificationCandidateService.toSelectAction(
                factoryId, CHOICE_PREFIX + uploadId, CHOICE_NAME, null, confidence);
    }

    /** 客户端 intentCode 是不是「分析已选的表」按钮 (其后的 id 一概不看)。 */
    public static boolean isChoiceCode(String intentCode) {
        return intentCode != null && intentCode.startsWith(CODE);
    }

    /** 按钮对应的选项会话已用掉 / 过期 / 作废: 一个终态, 不落识别、不续办、不开流。 */
    public static IntentExecuteResponse expiredChoice() {
        return failure("UPLOAD_CHOICE_EXPIRED", "上一轮的选择已失效，请重新提问。");
    }

    private SmartBiPgExcelUpload ownedUsable(String factoryId, Long uploadId) {
        try {
            SmartBiPgExcelUploadRepository repository = uploads.getIfAvailable();
            if (repository == null || uploadId == null || factoryId == null) {
                return null;
            }
            return repository.findById(uploadId)
                    .filter(u -> factoryId.equals(u.getFactoryId()))
                    .filter(u -> u.getUploadStatus() == UploadStatus.COMPLETED)
                    .orElse(null);
        } catch (RuntimeException e) {
            log.warn("上传归属校验失败, 按拒绝处理: factoryId={}", factoryId);
            return null;
        }
    }

    /** 他人 / 他厂 / 不存在 / 不可用 对外同一句话, 不泄露某个 id 是否存在。 */
    private static IntentExecuteResponse denied() {
        return failure("UPLOAD_SOURCE_DENIED", "找不到这张表，或当前账号无权使用它。请重新选择表格。");
    }

    private static IntentExecuteResponse failure(String code, String message) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("reasonCode", code);
        return IntentExecuteResponse.builder()
                .intentRecognized(false)
                .status("FAILED")
                .message(message)
                .formattedText(message)
                .metadata(metadata)
                .executedAt(LocalDateTime.now())
                .build();
    }
}
