package com.cretas.aims.i18n;

import com.cretas.aims.entity.User;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.IntSupplier;

/** 通知只用收件人的个人语言、收件工厂默认语言或 zh-CN。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RecipientLocale {
    private static final Duration REUSE_WINDOW = Duration.ofSeconds(5);

    private static final ThreadLocal<BatchReadState> BATCH_READ = new ThreadLocal<>();

    /** A pool timeout suppresses further cache misses for the current synchronous notification batch. */
    public static int inReadBatch(IntSupplier action) {
        if (BATCH_READ.get() != null) return action.getAsInt();
        BATCH_READ.set(new BatchReadState());
        try {
            return action.getAsInt();
        } finally {
            BATCH_READ.remove();
        }
    }

    private final NotificationLanguageReader reader;
    private final Cache<String, String> factoryLanguages = Caffeine.newBuilder()
            .expireAfterWrite(REUSE_WINDOW).maximumSize(1_024).build();
    private final Cache<Recipient, String> userLanguages = Caffeine.newBuilder()
            .expireAfterWrite(REUSE_WINDOW).maximumSize(8_192).build();

    public String forFactory(String factoryId) {
        if (factoryId == null) return SupportedLocale.DEFAULT;
        String cached = factoryLanguages.getIfPresent(factoryId);
        if (cached != null) return cached;
        if (batchReadTimedOut()) return SupportedLocale.DEFAULT;
        try {
            String language = SupportedLocale.factoryDefault(reader.read(factoryId, null).factory());
            factoryLanguages.put(factoryId, language);
            return language;
        } catch (SQLException e) {
            noteTimeout(e);
            log.warn("通知工厂语言读取失败: factoryId={}", factoryId, e);
            return SupportedLocale.DEFAULT;
        }
    }

    public String forUser(String factoryId, Long userId) {
        if (userId == null || factoryId == null) return forFactory(factoryId);
        var recipient = new Recipient(factoryId, userId);
        String cached = userLanguages.getIfPresent(recipient);
        if (cached != null) return cached;
        if (batchReadTimedOut()) return SupportedLocale.DEFAULT;
        try {
            var languages = reader.read(factoryId, userId);
            String personal = SupportedLocale.canonical(languages.personal());
            String factory = SupportedLocale.factoryDefault(languages.factory());
            factoryLanguages.put(factoryId, factory);
            String language = personal == null ? factory : personal;
            userLanguages.put(recipient, language);
            return language;
        } catch (SQLException e) {
            log.warn("通知收件人语言读取失败: factoryId={}, userId={}", factoryId, userId, e);
            return noteTimeout(e) ? SupportedLocale.DEFAULT : forFactory(factoryId);
        }
    }

    /** The role lookup already loaded personal preferences. Fetch the shared default at most once. */
    public Map<Long, String> forRecipients(String factoryId, Collection<User> users) {
        Map<Long, String> languages = new HashMap<>();
        String factoryLanguage = null;
        for (User user : users) {
            String language = personalLanguage(factoryId, user);
            if (language == null) {
                if (factoryLanguage == null) factoryLanguage = forFactory(factoryId);
                language = factoryLanguage;
            }
            languages.put(user.getId(), language);
        }
        return languages;
    }

    private static String personalLanguage(String factoryId, User user) {
        if (factoryId == null || !factoryId.equals(user.getFactoryId())) return null;
        return SupportedLocale.canonical(user.getPreferredLanguage());
    }

    private static boolean batchReadTimedOut() {
        BatchReadState batch = BATCH_READ.get();
        return batch != null && batch.timedOut;
    }

    private static boolean noteTimeout(SQLException error) {
        String state = error.getSQLState();
        boolean timeout = error instanceof SQLTimeoutException || error instanceof SQLTransientConnectionException
                || "57014".equals(state) || (state != null && state.startsWith("08"));
        BatchReadState batch = BATCH_READ.get();
        if (timeout && batch != null) batch.timedOut = true;
        return timeout;
    }

    private static final class BatchReadState {
        private boolean timedOut;
    }

    private record Recipient(String factoryId, Long userId) {}
}
