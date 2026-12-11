package com.cretas.aims.service.execution;

import com.cretas.aims.ai.tool.gateway.ConfirmationProof;
import com.cretas.aims.dto.ai.IntentExecuteRequest;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.dto.intent.MultiIntentResult;
import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import com.cretas.aims.entity.intent.IntentPreviewToken.TokenStatus;
import com.cretas.aims.service.AIIntentService;
import com.cretas.aims.service.ConversationMemoryService;
import com.cretas.aims.service.intent.IntentConfigManagementService;
import com.cretas.aims.service.intent.flywheel.FlywheelTextProtector;
import com.cretas.aims.service.intent.flywheel.IntentFlywheelRecorder;
import com.cretas.aims.service.impl.IntentExecutorServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B684: 生产 545 张写确认卡 0 张记成 CONFIRMED。卡片轮由流式 / JSON 入口写 (不带 confirm_digest: 令牌是之后
 * /preview 才铸的, 预览轮不进飞轮), 客户端又不把卡片引用带回 (web-admin 从不带, 生产 0 张令牌有 source_turn_id),
 * 两条确认回填路径都接不上。修复: 令牌没带引用时由服务端按令牌自己持有的 工厂+本人+意图+铸票时间 找卡片轮;
 * /execute/multi 的 NEED_CONFIRMATION 卡带意图与引用。只改记标, 不改准入 / 权限 / 确认语义。
 *
 * <p>全链真实: 卡片轮经真实 {@link IntentFlywheelRecorder#recordTurn} (流式 / JSON 两种入口形状) 或真实
 * /execute/multi 门面写入 → 真实 {@link ToolDispatchService} 预览铸票 → 真实 {@link IntentExecutorServiceImpl#confirm}。
 * 设了 {@code CRETAS_WORKFLOW_PG_URL} 时跑真实 PostgreSQL, 否则 H2 (继承父类配置)。</p>
 */
class FlywheelConfirmLabelWiringContractTest extends WriteOutcomeUnknownRealToolPostgresContractTest {

    private static final String ROLE = "FACTORY_ADMIN";
    private IntentFlywheelRecorder recorder;

    @BeforeEach
    void wireRecorder() {
        var protector = mock(FlywheelTextProtector.class);
        when(protector.protect(anyString(), any(), any())).thenReturn(new FlywheelTextProtector.Protected(
                IntentFlywheelTurn.SecrecyMode.TEXT_DROPPED, null, null, null, Map.of(), null));
        recorder = new IntentFlywheelRecorder(flywheelTurns, protector, mapper);
        ReflectionTestUtils.invokeMethod(recorder, "setSynchronous", true);
        ReflectionTestUtils.setField(recorder, "previewTokens", repository);
        ReflectionTestUtils.setField(confirmEntry, "flywheelRecorder", recorder);
    }

    @Test
    void streamAndJsonCardsWithoutClientReferenceAreLabelledConfirmedWithDigest() {
        for (var entry : List.of(IntentFlywheelTurn.Entry.STREAM, IntentFlywheelTurn.Entry.NORMAL)) {
            flywheelTurns.deleteAll();
            // 流式卡带服务端发的引用 (SseStreamingService.sendSseEvent), JSON 卡不带; 客户端都没把引用带回预览
            IntentFlywheelTurn card = card(entry, FACTORY, USER,
                    entry == IntentFlywheelTurn.Entry.STREAM ? UUID.randomUUID().toString() : null);
            assertThat(card.getConfirmDigest()).as("卡片轮出卡时没有令牌, 不会有摘要").isNull();

            ConfirmationProof proof = preview(null);
            assertThat(repository.findByToken(proof.proofToken()).orElseThrow().getSourceTurnId()).isNull();
            assertThat(confirmEntry.confirm(FACTORY, proof, USER, ROLE).getStatus()).isEqualTo("SUCCESS");

            IntentFlywheelTurn after = flywheelTurns.findById(card.getId()).orElseThrow();
            assertThat(after.getReaction()).as(entry.name()).isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
            assertThat(after.getConfirmDigest()).as(entry.name()).isEqualTo(proof.commandDigest());
        }
    }

    @Test
    void twoPendingSameIntentCardsWithoutReferenceLabelNeither() {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        ReflectionTestUtils.setField(recorder, "meterRegistry", meters);
        // 同厂同人同意图、都在窗口内、都还没判: 服务端分不出是哪张卡 → 一张都不标 (错标会进训练 / 评测数据)
        IntentFlywheelTurn older = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        IntentFlywheelTurn newer = card(IntentFlywheelTurn.Entry.NORMAL, FACTORY, USER, null);
        for (var row : List.of(older, newer)) {
            assertThat(flywheelTurns.findById(row.getId()).orElseThrow().getReaction()).as("确认前两张卡都还没判").isNull();
        }

        ConfirmationProof proof = preview(null);
        assertThat(confirmEntry.confirm(FACTORY, proof, USER, ROLE).getStatus()).as("确认本身照常成功").isEqualTo("SUCCESS");

        for (var row : List.of(older, newer)) {
            IntentFlywheelTurn after = flywheelTurns.findById(row.getId()).orElseThrow();
            assertThat(after.getReaction()).isNull();
            assertThat(after.getConfirmDigest()).isNull();
        }
        assertThat(meters.counter("cretas.ai.flywheel.confirm_unreferenced", "outcome", "ambiguous").count()).isEqualTo(1.0);
        assertThat(meters.counter("cretas.ai.flywheel.confirm_unreferenced", "outcome", "labelled").count()).isZero();

        // 阳性对照: 同样的流程只有一张候选时会落标并计 labelled
        flywheelTurns.deleteAll();
        IntentFlywheelTurn only = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        ConfirmationProof single = preview(null);
        assertThat(confirmEntry.confirm(FACTORY, single, USER, ROLE).getStatus()).isEqualTo("SUCCESS");
        IntentFlywheelTurn labelled = flywheelTurns.findById(only.getId()).orElseThrow();
        assertThat(labelled.getReaction()).isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        assertThat(labelled.getConfirmDigest()).isEqualTo(single.commandDigest());
        assertThat(meters.counter("cretas.ai.flywheel.confirm_unreferenced", "outcome", "labelled").count()).isEqualTo(1.0);
    }

    /** 复审 nit 1: 用户早先没理的旧卡 (铸票前 15 分钟, 超出回看) 不因同意图的另一次确认被记成 CONFIRMED; 同时刻的新卡照常记。 */
    @Test
    void staleCardOutsideTheLookbackIsNotLabelled() {
        IntentFlywheelTurn stale = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        stale.setCreatedAt(java.time.LocalDateTime.now().minusMinutes(15));
        flywheelTurns.save(stale);
        ConfirmationProof proof = preview(null);
        IntentExecuteResponse response = confirmEntry.confirm(FACTORY, proof, USER, ROLE);
        assertThat(response.getStatus()).isEqualTo("SUCCESS");
        IntentFlywheelTurn after = flywheelTurns.findById(stale.getId()).orElseThrow();
        assertThat(after.getReaction()).isNull();
        assertThat(after.getConfirmDigest()).isNull();
    }

    @Test
    void cancelledConfirmationDoesNotLabelTheCard() {
        IntentFlywheelTurn card = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        ConfirmationProof proof = preview(null);
        assertThat(previewTokens.cancelToken(proof.proofToken(), FACTORY, USER, "test")).isTrue();
        IntentExecuteResponse response = confirmEntry.confirm(FACTORY, proof, USER, ROLE);
        assertThat(response.getStatus()).isEqualTo("FAILED");
        assertThat(repository.findByToken(proof.proofToken()).orElseThrow().getStatus()).isEqualTo(TokenStatus.CANCELLED);
        IntentFlywheelTurn after = flywheelTurns.findById(card.getId()).orElseThrow();
        assertThat(after.getReaction()).isNull();
        assertThat(after.getConfirmDigest()).isNull();
    }

    @Test
    void unreferencedTokenLabelsOnlyTheConfirmingUsersOwnCard() {
        // 先写本人的卡, 再写别人 / 别厂的同意图卡 (更新): 只按时间挑卡就会挑错
        IntentFlywheelTurn own = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        IntentFlywheelTurn otherUser = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER + 1, null);
        IntentFlywheelTurn otherFactory = card(IntentFlywheelTurn.Entry.NORMAL, "F002", USER, null);

        ConfirmationProof proof = preview(null);
        assertThat(confirmEntry.confirm(FACTORY, proof, USER, ROLE).getStatus()).isEqualTo("SUCCESS");

        assertThat(flywheelTurns.findById(own.getId()).orElseThrow().getReaction())
                .isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        for (var foreign : List.of(otherUser, otherFactory)) {
            IntentFlywheelTurn after = flywheelTurns.findById(foreign.getId()).orElseThrow();
            assertThat(after.getReaction()).isNull();
            assertThat(after.getConfirmDigest()).isNull();
        }
    }

    @Test
    void anotherUsersTokenCannotLabelMyCard() {
        IntentFlywheelTurn mine = card(IntentFlywheelTurn.Entry.STREAM, FACTORY, USER, null);
        ConfirmationProof proof = preview(null);     // 令牌属于 USER
        // 别的用户拿着这张票去确认: 认领被拒 (返回失败或抛出都算), 不落标
        String foreignStatus;
        try {
            foreignStatus = confirmEntry.confirm(FACTORY, proof, USER + 1, ROLE).getStatus();
        } catch (RuntimeException rejected) {
            foreignStatus = "REJECTED";
        }
        assertThat(foreignStatus).isNotEqualTo("SUCCESS");
        // 直接打记标入口 (另一用户 / 另一工厂身份) 也不落标
        recorder.recordConfirm(FACTORY, USER + 1, proof.commandDigest(), proof.proofToken());
        recorder.recordConfirm("F002", USER, proof.commandDigest(), proof.proofToken());
        assertThat(flywheelTurns.findById(mine.getId()).orElseThrow().getReaction()).isNull();
        // 阳性对照: 本人重新预览、确认才落标 (同一记标入口、同一张卡)
        ConfirmationProof own = preview(null);
        assertThat(confirmEntry.confirm(FACTORY, own, USER, ROLE).getStatus()).isEqualTo("SUCCESS");
        assertThat(flywheelTurns.findById(mine.getId()).orElseThrow().getReaction())
                .isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
    }

    @Test
    void executeMultiConfirmationCardCarriesIntentAndReferenceThatConfirmCanLabel() {
        AIIntentService aiIntents = mock(AIIntentService.class);
        when(aiIntents.recognizeMultiIntent(anyString(), anyString())).thenReturn(MultiIntentResult.builder()
                .isMultiIntent(true)
                .executionStrategy(MultiIntentResult.ExecutionStrategy.USER_CONFIRM)
                .overallConfidence(0.9)
                .intents(List.of(
                        MultiIntentResult.SingleIntentMatch.builder().intentCode("STOCK_OUT").intentName("批次出库")
                                .confidence(0.9).executionOrder(1).build(),
                        MultiIntentResult.SingleIntentMatch.builder().intentCode("STOCK_OUT_OTHER").intentName("其他出库")
                                .confidence(0.8).executionOrder(2).build()))
                .build());
        IntentConfigManagementService config = mock(IntentConfigManagementService.class);
        when(config.resolveBusinessDomain(FACTORY)).thenReturn("FACTORY");
        var multi = new MultiIntentExecutionService(aiIntents, mock(IntentExecutionOrchestrator.class),
                mock(SseStreamingService.class), config);
        ReflectionTestUtils.setField(multi, "multiIntentEnabled", true);
        var facade = new IntentExecutorServiceImpl(mock(IntentExecutionOrchestrator.class),
                mock(SseStreamingService.class), multi, mock(ConversationMemoryService.class));
        ReflectionTestUtils.setField(facade, "flywheelRecorder", recorder);

        IntentExecuteResponse card = facade.executeMultiIntent(FACTORY, IntentExecuteRequest.builder()
                .userInput("批次 MB-1 出库, 另外再出一笔").sessionId("multi-session").build(), USER, ROLE);

        assertThat(card.getStatus()).isEqualTo("NEED_CONFIRMATION");
        assertThat(card.getIntentCode()).isEqualTo("STOCK_OUT");
        assertThat(card.getMetadata()).containsEntry("intentCodes", List.of("STOCK_OUT", "STOCK_OUT_OTHER"));
        UUID reference = UUID.fromString(card.getSourceTurnId());
        IntentFlywheelTurn row = flywheelTurns.findAll().stream()
                .filter(t -> reference.toString().equals(t.getTurnId())).findFirst().orElseThrow();
        assertThat(row.getResponseIntentCode()).isEqualTo("STOCK_OUT");

        ConfirmationProof proof = preview(reference);
        assertThat(confirmEntry.confirm(FACTORY, proof, USER, ROLE).getStatus()).isEqualTo("SUCCESS");
        IntentFlywheelTurn after = flywheelTurns.findById(row.getId()).orElseThrow();
        assertThat(after.getReaction()).isEqualTo(IntentFlywheelTurn.Reaction.CONFIRMED);
        assertThat(after.getConfirmDigest()).isEqualTo(proof.commandDigest());
    }

    /** 经真实 recordTurn 写一张写确认卡片轮 (入口形状同 SseStreamingService / IntentExecutorServiceImpl)。 */
    private IntentFlywheelTurn card(IntentFlywheelTurn.Entry entry, String factory, long user, String sourceTurnId) {
        long before = recorder.recordedCount();
        // 每张卡各自一个会话: 同会话里下一张卡会把上一张判成 CONFIRM_SKIPPED (persist 的回填), 那不是确认入口写的
        String session = "card-session-" + UUID.randomUUID();
        IntentExecuteRequest request = IntentExecuteRequest.builder()
                .userInput("批次 MB-1 出库").sessionId(session).build();
        IntentExecuteResponse response = IntentExecuteResponse.builder()
                .status("WRITE_CONFIRM_REQUIRED").intentCode("STOCK_OUT").sessionId(session)
                .sourceTurnId(sourceTurnId).build();
        recorder.recordTurn(entry, factory, user, request, response, null, 5);
        assertThat(recorder.recordedCount()).as("卡片轮必须真的写进去").isEqualTo(before + 1);
        return flywheelTurns.findAll().stream()
                .filter(t -> factory.equals(t.getFactoryId()) && Long.valueOf(user).equals(t.getUserId())
                        && t.getEntry() == entry)
                .max(java.util.Comparator.comparing(IntentFlywheelTurn::getId)).orElseThrow();
    }
}
