package com.cretas.aims.ai.kbanswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 通用问答新路径 (大模型 + 知识库检索) 的开关、调用和影子对比。
 *
 * <ul>
 *   <li>on: {@link #ask} 返回新答案; 出错 / 超时返回空，调用方拒绝凭记忆回答;</li>
 *   <li>shadow: 旧路径答完后 {@link #shadow} 在单线程有界队列里跑新路径 (不与旧路径抢本地模型, 队列满直接丢),
 *       用户只看旧答案, 差异写一行 {@code KB_ANSWER_SHADOW} 日志;</li>
 *   <li>off: 什么都不做。</li>
 * </ul>
 * 「是不是知识类问题」不在这里判: 调用点只在决策层已判成通用问答之后才进来。
 */
@Component
public class KbAnswerPath {
    private static final Logger log = LoggerFactory.getLogger(KbAnswerPath.class);

    private final KbAnswerSwitch kbSwitch;
    private final KbAnswerClient client;
    private final ObjectMapper mapper;
    private final ExecutorService shadowPool = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(8), r -> {
                Thread t = new Thread(r, "kb-answer-shadow");
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.DiscardPolicy());

    @Autowired
    public KbAnswerPath(KbAnswerSwitch kbSwitch, KbAnswerClient client, ObjectMapper mapper) {
        this.kbSwitch = kbSwitch;
        this.client = client;
        this.mapper = mapper;
    }

    /** 影子日志里的旧答案只留前 500 字, 不落整段原文。 */
    static final int LEGACY_LOG_CHARS = 500;

    static String truncate(String text) {
        return text == null || text.length() <= LEGACY_LOG_CHARS ? text : text.substring(0, LEGACY_LOG_CHARS);
    }

    public KbAnswerMode mode(String factoryId, String entry) {
        return kbSwitch.mode(factoryId, entry);
    }

    /** on 模式: 新答案，任何失败返回空，调用方不得回旧路径。 */
    public Optional<KbAnswerClient.Result> ask(String factoryId, Long userId, String role, String question) {
        try {
            return Optional.of(client.ask(factoryId, userId, role, question));
        } catch (Exception e) {
            String message = e.getMessage();
            String status = message != null && message.matches("kb answer unavailable: [1-5][0-9]{2}")
                    ? message : "unavailable";
            log.warn("KB_ANSWER_UNAVAILABLE outcome=cannot_confirm factory={} reason={} detail={}",
                    factoryId, e.getClass().getSimpleName(), status);
            return Optional.empty();
        }
    }

    /** shadow 模式: 排队跑新路径并记录差异; 永不抛、永不影响用户。 */
    public void shadow(String factoryId, String entry, Long userId, String role, String question,
                       String legacyAnswer) {
        shadowPool.execute(() -> {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("factoryId", factoryId);
            line.put("entry", entry);
            line.put("question", question);
            line.put("legacyAnswer", truncate(legacyAnswer));
            long t0 = System.currentTimeMillis();
            try {
                KbAnswerClient.Result r = client.askShadow(factoryId, userId, role, question);
                line.put("outcome", "ok");
                line.put("newAnswer", r.answer());
                line.put("citations", r.citations() == null ? List.of() : r.citations());
                line.put("hit", r.hit());
                line.put("grounded", r.grounded());
                line.put("reason", r.reason());
                line.put("provider", r.provider());
                line.put("model", r.model());
                line.put("inputTokens", r.inputTokens());
                line.put("outputTokens", r.outputTokens());
            } catch (KbAnswerClient.ShadowNotRun e) {
                line.put("outcome", e.outcome());
            } catch (Exception e) {
                line.put("outcome", "error");
                line.put("error", e.getClass().getSimpleName());
            }
            line.put("elapsedMs", System.currentTimeMillis() - t0);
            try {
                log.info("KB_ANSWER_SHADOW {}", mapper.writeValueAsString(line));
            } catch (Exception e) {
                log.warn("KB_ANSWER_SHADOW unserializable: {}", e.getClass().getSimpleName());
            }
        });
    }
}
