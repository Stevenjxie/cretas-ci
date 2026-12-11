package com.cretas.aims.repository.intent;

import com.cretas.aims.entity.intent.IntentFlywheelTurn;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/** 意图飞轮记录 (Flyway V20261114_87)。只有飞轮写入在用; 导出 / 缺口汇总走只读脚本。 */
public interface IntentFlywheelTurnRepository extends JpaRepository<IntentFlywheelTurn, Long> {

    /** 同一会话最近几轮 (新的在前): 上下文摘要 + 回填上一轮的反应。 */
    List<IntentFlywheelTurn> findTop3ByFactoryIdAndUserIdAndSessionIdAndCreatedAtAfterOrderByIdDesc(
            String factoryId, Long userId, String sessionId, LocalDateTime after);

    /**
     * 确认入口: 本厂出过这张确认卡的那一轮 (新的在前)。还没判过, 或者只因为中间插了一句被判成 {@code :skipped}
     * (CONFIRM_SKIPPED) 的才算 —— 用户后来真的点了确认, 「跳过」就是错标 (B600 N7)。别的反应不改。
     */
    @Query("SELECT t FROM IntentFlywheelTurn t WHERE t.factoryId = :factoryId AND t.confirmDigest = :confirmDigest " +
            "AND (t.reaction IS NULL OR t.reaction = :skipped) ORDER BY t.id DESC")
    List<IntentFlywheelTurn> findConfirmableByDigest(@Param("factoryId") String factoryId,
                                                     @Param("confirmDigest") String confirmDigest,
                                                     @Param("skipped") IntentFlywheelTurn.Reaction skipped,
                                                     Pageable firstOnly);

    /**
     * 确认入口 (流式卡片引用): 引用由客户端带回, 所以只认「本人本厂、当时确实出了确认卡 ({@code :confirmStatuses})、
     * 且卡片意图与令牌意图一致」的那一轮 (B600 N8: 否则用户能把自己任一未判定轮次标成 CONFIRMED)。
     * 反应条件同 {@link #findConfirmableByDigest}。
     */
    @Modifying
    @Transactional
    @Query("UPDATE IntentFlywheelTurn t SET t.reaction = :reaction, t.reactedAt = :at, t.reactionTurnId = NULL, " +
            "t.confirmDigest = COALESCE(t.confirmDigest, :digest) " +
            "WHERE t.turnId = :turnId AND t.factoryId = :factoryId AND t.userId = :userId " +
            "AND (t.reaction IS NULL OR t.reaction = :skipped) " +
            "AND t.finalStatus IN :confirmStatuses " +
            "AND COALESCE(t.responseIntentCode, t.decidedIntentCode) = :intentCode")
    int confirmSourceTurn(@Param("turnId") String turnId, @Param("factoryId") String factoryId,
                          @Param("userId") Long userId, @Param("intentCode") String intentCode,
                          @Param("confirmStatuses") Collection<String> confirmStatuses,
                          @Param("skipped") IntentFlywheelTurn.Reaction skipped,
                          @Param("reaction") IntentFlywheelTurn.Reaction reaction,
                          @Param("digest") String digest,
                          @Param("at") LocalDateTime at);

    /**
     * 确认入口 (令牌没带卡片引用, B684): 本人本厂、出过确认卡、卡片意图与令牌意图一致、还没判过 (或只被判「跳过」),
     * 且在铸票时间窗口内的卡片轮, 新的在前。命中后仍走 {@link #confirmSourceTurn} 的同一组条件落标。
     */
    @Query("SELECT t FROM IntentFlywheelTurn t WHERE t.factoryId = :factoryId AND t.userId = :userId " +
            "AND t.finalStatus IN :confirmStatuses " +
            "AND COALESCE(t.responseIntentCode, t.decidedIntentCode) = :intentCode " +
            "AND (t.reaction IS NULL OR t.reaction = :skipped) " +
            "AND t.createdAt >= :from AND t.createdAt <= :to ORDER BY t.createdAt DESC, t.id DESC")
    List<IntentFlywheelTurn> findCardsForUnreferencedToken(@Param("factoryId") String factoryId,
                                                           @Param("userId") Long userId,
                                                           @Param("intentCode") String intentCode,
                                                           @Param("confirmStatuses") Collection<String> confirmStatuses,
                                                           @Param("skipped") IntentFlywheelTurn.Reaction skipped,
                                                           @Param("from") LocalDateTime from,
                                                           @Param("to") LocalDateTime to,
                                                           Pageable firstOnly);
}
