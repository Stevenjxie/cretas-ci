package com.cretas.aims.i18n;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.factory.FactoryMaterialRequisition;
import com.cretas.aims.event.AlertNotificationListener;
import com.cretas.aims.event.ProductionAlertEvent;
import com.cretas.aims.repository.factory.FactoryMaterialRequisitionRepository;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.scheduler.FmrExpiryScanner;
import com.cretas.aims.service.canvas.ThresholdResolverService;
import com.cretas.aims.service.impl.NotificationServiceImpl;
import com.cretas.aims.service.notification.NotificationTitles;
import com.cretas.aims.service.notification.impl.AliyunSmsNotificationServiceImpl;
import com.cretas.aims.service.notification.impl.DbNotificationServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.test.util.ReflectionTestUtils;
import javax.sql.DataSource;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * I18N-OUTPUTS-EXPORT-NOTIFY（A 通知）：系统自己拼的通知在<b>发送时</b>按收件语言渲染后落库。
 *
 * <p>入口都是真实业务入口（定时任务 {@code scanUnclosedRequisitions}、事件监听 {@code handleAlertEvent}、
 * {@code notifyScheduleDelayed}），用一份内存「通讯录/工厂设置」代替仓库，断言真正落库的通知行，
 * 而不是只测渲染函数。全程不绑定 {@link RequestLocaleContext}（模拟定时任务/异步线程）。
 */
@DisplayName("I18N 通知：发送时按收件语言渲染")
class NotificationLocalizationContractTest {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{(\\d+)}");
    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private final Map<String, String> factoryLanguage = new HashMap<>();
    private final Map<Long, String> userLanguage = new HashMap<>();
    private final Map<String, List<User>> roleDirectory = new HashMap<>();
    private final List<Notification> saved = new ArrayList<>();

    private NotificationRepository notificationRepository;
    private UserRepository userRepository;
    private NotificationLanguageReader languageReader;
    private final NotificationTitles notificationTitles = new NotificationTitles(mock(DataSource.class));
    private RecipientLocale recipientLocale;
    private DbNotificationServiceImpl db;

    @BeforeEach
    void setUp() throws SQLException {
        factoryLanguage.clear();
        userLanguage.clear();
        roleDirectory.clear();
        saved.clear();
        notificationRepository = mock(NotificationRepository.class);
        userRepository = mock(UserRepository.class);
        languageReader = mock(NotificationLanguageReader.class);
        when(languageReader.read(anyString(), nullable(Long.class))).thenAnswer(inv -> {
            String factoryId = inv.getArgument(0);
            Long userId = inv.getArgument(1);
            return new NotificationLanguageReader.Languages(userLanguage.get(userId), factoryLanguage.get(factoryId));
        });
        when(userRepository.findByFactoryIdAndRoleCode(anyString(), anyString())).thenAnswer(inv ->
                new ArrayList<>(roleDirectory.getOrDefault(inv.getArgument(0) + "/" + inv.getArgument(1), List.of())));
        when(userRepository.findByFactoryIdAndRoleCodeIgnoreCase(anyString(), anyString())).thenAnswer(inv ->
                new ArrayList<>(roleDirectory.getOrDefault(inv.getArgument(0) + "/" + inv.getArgument(1), List.of())));
        when(notificationRepository.save(any(Notification.class))).thenAnswer(inv -> {
            saved.add(inv.getArgument(0));
            return inv.getArgument(0);
        });
        when(notificationRepository.saveAll(anyIterable())).thenAnswer(inv -> {
            Iterable<Notification> it = inv.getArgument(0);
            it.forEach(saved::add);
            return inv.getArgument(0);
        });
        recipientLocale = new RecipientLocale(languageReader);
        db = new DbNotificationServiceImpl(notificationRepository, userRepository, recipientLocale, notificationTitles);
    }

    private static User user(long id, String factoryId, String preferredLanguage) {
        User u = new User();
        u.setId(id);
        u.setFactoryId(factoryId);
        u.setPreferredLanguage(preferredLanguage);
        return u;
    }

    private void hire(String factoryId, String role, long id, String preferredLanguage) {
        roleDirectory.computeIfAbsent(factoryId + "/" + role, k -> new ArrayList<>())
                .add(user(id, factoryId, preferredLanguage));
        if (preferredLanguage != null) userLanguage.put(id, preferredLanguage);
    }

    // ==================== 目录自身 ====================

    @Test
    @DisplayName("三语目录同键、占位符一致，并且每个 *.title 都有对应的 *.body")
    void catalogsHaveSameKeysAndPlaceholders() throws IOException {
        String prefix = NotificationText.BUNDLE + "_";
        Set<String> languages = new HashSet<>();
        for (var catalog : new PathMatchingResourcePatternResolver()
                .getResources("classpath*:i18n/" + prefix + "*.properties")) {
            String filename = catalog.getFilename();
            String lang = filename.substring(prefix.length(), filename.length() - ".properties".length());
            assertThat(SupportedLocale.canonical(lang)).as("configured language for " + filename).isEqualTo(lang);
            languages.add(lang);
        }
        assertThat(languages).contains("zh-CN", "en-US", "it-IT");
        Set<String> zhKeys = OutputMessages.keys(NotificationText.BUNDLE, SupportedLocale.DEFAULT);
        assertThat(zhKeys).isNotEmpty();
        for (String lang : languages) {
            assertThat(OutputMessages.keys(NotificationText.BUNDLE, lang))
                    .as("keys of " + lang).isEqualTo(zhKeys);
        }
        for (String key : zhKeys) {
            Set<String> zhPlaceholders = placeholders(OutputMessages.template(NotificationText.BUNDLE, "zh-CN", key));
            for (String lang : languages) {
                assertThat(placeholders(OutputMessages.template(NotificationText.BUNDLE, lang, key)))
                        .as(key + " placeholders in " + lang).isEqualTo(zhPlaceholders);
            }
            if (key.endsWith(".title")) {
                assertThat(zhKeys).contains(key.substring(0, key.length() - ".title".length()) + ".body");
            }
        }
    }

    @Test
    @DisplayName("英文与意大利语目录里没有中文字符（产品名等自由文本只作参数传入）")
    void nonChineseCatalogsContainNoChinese() {
        for (String lang : new String[]{"en-US", "it-IT"}) {
            for (String key : OutputMessages.keys(NotificationText.BUNDLE, lang)) {
                assertThat(CJK.matcher(OutputMessages.template(NotificationText.BUNDLE, lang, key)).find())
                        .as(lang + " " + key).isFalse();
            }
        }
    }

    @Test
    @DisplayName("中文渲染与改前硬编码文案逐字一致")
    void chineseRenderingIsByteIdenticalToLegacyText() {
        NotificationText fmr = NotificationText.of("fmr.stuck", 3);
        assertThat(fmr.title("zh-CN")).isEqualTo("[鲜棉仓清仓] 跨天未关单领料单");
        assertThat(fmr.body("zh-CN")).isEqualTo(
                String.format("发现 %d 条跨天未关单领料单, 请检查是否需要手动 close 或追加退料流水.", 3));

        NotificationText delayed = NotificationText.of("schedule.delayed", "S1", "原因X",
                String.format(Locale.CHINA, "%.1f", 0.456 * 100));
        assertThat(delayed.body("zh-CN")).isEqualTo(String.format(Locale.CHINA,
                "调度计划 %s 出现延期风险。\n原因: %s\n当前效率: %.1f%%\n请及时采取措施。", "S1", "原因X", 0.456 * 100));
        assertThat(NotificationText.of("schedule.confirmed", "S1", null).body("zh-CN"))
                .isEqualTo(String.format("调度计划 %s 已由 %s 确认执行。", "S1", null));

        NotificationText overdue = NotificationText.of("purchase.variance.over", "PO1", "RC1", "面粉",
                "10", "kg", "12", "+", "2");
        assertThat(overdue.title("zh-CN")).isEqualTo("入库超收提醒 — 面粉");
        assertThat(overdue.body("zh-CN")).isEqualTo(
                "采购单 PO1 入库单 RC1 存在超收差异。\n品名: 面粉\n采购量: 10 kg\n实收量: 12 kg\n差异: +2 kg");

        NotificationText cold = NotificationText.of("coldchain.deviation", "⛔", "C1", "冷库1", "F1", "FREEZER", "-",
                "-20", "-18", "C", "-10", "-5", 30, "CRITICAL", 7L);
        assertThat(cold.body("zh-CN")).isEqualTo(
                "冷链温度偏离报警 (factory=F1)\n设备: C1 (冷库1, FREEZER)\n位置: -\n目标温度: -20 ~ -18C\n"
                        + "偏离极值: -10 ~ -5C\n持续: 30 min\n严重等级: CRITICAL\n报警 id: 7\n\n⛔ 请立即检查设备并确认报警原因");
    }

    @Test
    @DisplayName("带前导空格的片段键三种语言都渲染出空格（properties 转义）")
    void leadingSpaceFragmentSurvives() {
        for (String lang : new String[]{"en-US", "it-IT"}) {
            assertThat(OutputMessages.render(NotificationText.BUNDLE, lang, "arPosting.failed.amount", "9"))
                    .startsWith(" (");
        }
        assertThat(OutputMessages.render(NotificationText.BUNDLE, "zh-CN", "arPosting.failed.amount", "9"))
                .isEqualTo("(应挂金额 9)");
    }

    // ==================== 真实入口：定时任务 ====================

    private FmrExpiryScanner scannerWithStuckRequisitionsIn(String... factoryIds) {
        FactoryMaterialRequisitionRepository repo = mock(FactoryMaterialRequisitionRepository.class);
        List<FactoryMaterialRequisition> rows = new ArrayList<>();
        for (String f : factoryIds) {
            FactoryMaterialRequisition mr = new FactoryMaterialRequisition();
            mr.setFactoryId(f);
            mr.setRequisitionNo("MR-" + f);
            rows.add(mr);
        }
        when(repo.findByStatusInAndCreatedAtBeforeAndDeletedAtIsNull(anyList(), any())).thenReturn(rows);
        return new FmrExpiryScanner(repo, db);
    }

    private Notification forFactory(String factoryId) {
        return saved.stream().filter(n -> factoryId.equals(n.getFactoryId())).findFirst().orElseThrow();
    }

    @Test
    @DisplayName("定时任务无请求上下文：一次扫描给意语厂和中文厂发，两条各用各的语言，不串")
    void scheduledScanTwoFactoriesDoNotLeakLanguages() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        factoryLanguage.put("F-ZH", "zh-CN");
        hire("FOOD_0000_001", "WORKSHOP_SUPERVISOR", 1L, null);
        hire("F-ZH", "WORKSHOP_SUPERVISOR", 2L, null);
        assertThat(RequestLocaleContext.isBound()).isFalse();

        scannerWithStuckRequisitionsIn("FOOD_0000_001", "F-ZH").scanUnclosedRequisitions();

        assertThat(saved).hasSize(2);
        Notification it = forFactory("FOOD_0000_001");
        assertThat(it.getTitle()).isEqualTo(
                OutputMessages.render(NotificationText.BUNDLE, "it-IT", "fmr.stuck.title"));
        assertThat(it.getContent()).startsWith("Trovate 1 richieste");
        assertThat(CJK.matcher(it.getTitle() + it.getContent()).find()).isFalse();
        Notification zh = forFactory("F-ZH");
        assertThat(zh.getTitle()).isEqualTo("[鲜棉仓清仓] 跨天未关单领料单");
        assertThat(zh.getContent()).isEqualTo("发现 1 条跨天未关单领料单, 请检查是否需要手动 close 或追加退料流水.");
    }

    @Test
    @DisplayName("调用线程恰好绑着 en-US（别人的请求残留）时，定时任务仍按收件工厂语言，不落回发起人/线程语言")
    void scheduledScanIgnoresAmbientRequestLanguage() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        hire("FOOD_0000_001", "WORKSHOP_SUPERVISOR", 1L, null);
        try (RequestLocaleContext.Scope ignored = RequestLocaleContext.bind("en-US")) {
            scannerWithStuckRequisitionsIn("FOOD_0000_001").scanUnclosedRequisitions();
        }
        assertThat(forFactory("FOOD_0000_001").getContent()).startsWith("Trovate");
    }

    @Test
    @DisplayName("没有工厂设置（语言未配置）→ 中文，保持改前行为")
    void unconfiguredFactoryStaysChinese() {
        hire("F-NONE", "WORKSHOP_SUPERVISOR", 3L, null);
        scannerWithStuckRequisitionsIn("F-NONE").scanUnclosedRequisitions();
        assertThat(forFactory("F-NONE").getTitle()).isEqualTo("[鲜棉仓清仓] 跨天未关单领料单");
    }

    @Test
    @DisplayName("角色没有人转发厂长：广播只能一种语言（工厂默认），转发说明也本地化")
    void roleBroadcastUsesFactoryLanguageAndLocalizedForwardNote() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        // WORKSHOP_SUPERVISOR 没人 → 改发厂长
        scannerWithStuckRequisitionsIn("FOOD_0000_001").scanUnclosedRequisitions();
        Notification n = forFactory("FOOD_0000_001");
        assertThat(n.getTargetRole()).isEqualTo(FactoryUserRole.factory_super_admin.name());
        assertThat(n.getContent()).contains("Il ruolo destinatario WORKSHOP_SUPERVISOR non ha utenti");
        assertThat(CJK.matcher(n.getTitle() + n.getContent()).find()).isFalse();
    }

    @Test
    @DisplayName("短信网关委托落库时转发说明也按工厂语言，默认中文保持旧文案")
    void smsGatewayRoleFallbackUsesFactoryLanguage() {
        factoryLanguage.put("F-IT", "it-IT");
        var gateway = new AliyunSmsNotificationServiceImpl(db, userRepository);
        var text = NotificationText.of("fmr.stuck", 1);

        gateway.notifyRole("F-IT", "WORKSHOP_SUPERVISOR", text);
        gateway.notifyRole("F-NONE", "WORKSHOP_SUPERVISOR", text);

        assertThat(saved).hasSize(2);
        assertThat(forFactory("F-IT").getContent())
                .contains("Il ruolo destinatario WORKSHOP_SUPERVISOR non ha utenti");
        assertThat(forFactory("F-NONE").getTitle()).isEqualTo("[鲜棉仓清仓] 跨天未关单领料单");
        assertThat(forFactory("F-NONE").getContent())
                .isEqualTo("发现 1 条跨天未关单领料单, 请检查是否需要手动 close 或追加退料流水.\n"
                        + "(原定接收岗位 WORKSHOP_SUPERVISOR 没有人, 已转发给厂长)");
    }

    // ==================== 真实入口：有具体收件人 ====================

    @Test
    @DisplayName("有具体收件人：个人语言优先于工厂默认；没有个人语言用工厂默认")
    void userNotificationPrefersPersonalLanguage() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        userLanguage.put(10L, "en-US");
        userLanguage.put(11L, "zh-CN");
        db.notifyUser("FOOD_0000_001", 10L, NotificationText.of("reminder.paymentDue", "SO-1", "2026-12-01"));
        db.notifyUser("FOOD_0000_001", 11L, NotificationText.of("reminder.paymentDue", "SO-1", "2026-12-01"));
        db.notifyUser("FOOD_0000_001", 12L, NotificationText.of("reminder.paymentDue", "SO-1", "2026-12-01"));

        assertThat(saved).extracting(Notification::getTitle).containsExactly(
                "[Payment reminder] Sales order SO-1",
                "[收款提醒] 销售订单 SO-1",
                "[Promemoria incasso] Ordine di vendita SO-1");
        assertThat(saved.get(1).getContent()).isEqualTo("订单 SO-1 未结清, 交货日期 2026-12-01. 请跟进客户回款.");
        // 订单号这类自由文本原样
        assertThat(saved.get(2).getContent()).contains("SO-1");
    }

    @Test
    @DisplayName("调度延期通知：同一角色三个收件人，三个人三种语言，各一条记录")
    void scheduleDelayedRendersPerRecipient() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        hire("FOOD_0000_001", FactoryUserRole.dispatcher.name(), 21L, "zh-CN");
        hire("FOOD_0000_001", FactoryUserRole.factory_super_admin.name(), 22L, "en-US");
        hire("FOOD_0000_001", FactoryUserRole.workshop_supervisor.name(), 23L, null);
        ThresholdResolverService thresholds = mock(ThresholdResolverService.class);
        when(thresholds.getString(anyString(), anyString(), any())).thenReturn(null);
        NotificationServiceImpl service = new NotificationServiceImpl(
                notificationRepository, userRepository, thresholds, recipientLocale, notificationTitles);

        service.notifyScheduleDelayed("FOOD_0000_001", "SCH-9", "Linea 3 ferma", 0.5);

        assertThat(saved).hasSize(3);
        Map<Long, Notification> byUser = new HashMap<>();
        saved.forEach(n -> byUser.put(n.getUserId(), n));
        assertThat(byUser.get(21L).getTitle()).isEqualTo("调度计划延期预警");
        assertThat(byUser.get(21L).getContent())
                .isEqualTo("调度计划 SCH-9 出现延期风险。\n原因: Linea 3 ferma\n当前效率: 50.0%\n请及时采取措施。");
        assertThat(byUser.get(22L).getTitle()).isEqualTo("Schedule plan delay warning");
        assertThat(byUser.get(22L).getContent()).contains("Current efficiency: 50.0%");
        assertThat(byUser.get(23L).getTitle()).isEqualTo("Avviso di ritardo del piano di pianificazione");
        assertThat(byUser.get(23L).getContent()).contains("50,0%");
        // 用户自由文本(原因)三种语言里都原样
        saved.forEach(n -> assertThat(n.getContent()).contains("Linea 3 ferma"));
    }

    @Test
    @DisplayName("生产告警事件监听：每个收件人按自己的语言，标签词本地化，告警描述原样")
    void productionAlertListenerLocalizesLabelsPerUser() {
        factoryLanguage.put("FOOD_0000_001", "it-IT");
        hire("FOOD_0000_001", "factory_super_admin", 31L, "zh-CN");
        hire("FOOD_0000_001", "workshop_supervisor", 32L, null);
        AlertNotificationListener listener = new AlertNotificationListener();
        ReflectionTestUtils.setField(listener, "recipientLocale", recipientLocale);
        ReflectionTestUtils.setField(listener, "notificationTitles", notificationTitles);
        ReflectionTestUtils.setField(listener, "notificationRepository", notificationRepository);
        ReflectionTestUtils.setField(listener, "userRepository", userRepository);

        listener.handleAlertEvent(new ProductionAlertEvent(this, 5L, "FOOD_0000_001",
                "YIELD_DROP", "CRITICAL", "Resa linea 2 sotto soglia"));

        Map<Long, Notification> byUser = new HashMap<>();
        saved.forEach(n -> byUser.put(n.getUserId(), n));
        assertThat(byUser.get(31L).getTitle()).isEqualTo("[严重] 良率下降");
        assertThat(byUser.get(32L).getTitle()).isEqualTo("[Critico] Calo della resa");
        assertThat(byUser.get(31L).getContent()).isEqualTo("Resa linea 2 sotto soglia");
        assertThat(byUser.get(32L).getContent()).isEqualTo("Resa linea 2 sotto soglia");
    }

    @Test
    void missingCatalogFallsBackToChineseBeforeUsingIndependentBody() {
        assertThat(OutputMessages.render("output_fallback_test", "en-US", "order.body", "SO-17"))
                .isEqualTo("订单 SO-17 待处理");
        assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.body", "SO-17"))
                .isEqualTo("订单 SO-17 待处理");
        Logger logger = (Logger) LoggerFactory.getLogger(OutputMessages.class);
        ListAppender<ILoggingEvent> events = new ListAppender<>();
        events.start();
        logger.addAppender(events);
        try {
            assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.unknown", "SO-17"))
                    .contains("order.unknown", "SO-17");
            assertThat(events.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("output_fallback_test", "order.unknown", "zh-CN");
            });
        } finally {
            logger.detachAppender(events);
            events.stop();
        }
    }

    @Test
    void unicodeSpaceOnlyOutputUsesChineseOrIncludesBusinessDetails() {
        assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.blank", "SO-17"))
                .isEqualTo("订单 SO-17 待处理");
        assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.empty", "SO-17"))
                .contains("order.empty", "SO-17");
    }

    @Test
    void invalidInterpolationFallsBackFromTargetToChineseAndThenToBusinessDetails() {
        java.util.function.Function<String, String> value = language -> {
            if ("it-IT".equals(language)) throw new IllegalArgumentException("broken translation");
            return "SO-17";
        };
        assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.value", value))
                .isEqualTo("订单 SO-17 待处理");
        assertThat(OutputMessages.render("output_fallback_test", "it-IT", "order.broken", "SO-17"))
                .contains("order.broken", "SO-17");
    }

    @Test
    void userFromAnotherFactoryCannotSupplyPersonalLanguage() {
        factoryLanguage.put("F-A", "it-IT");
        assertThat(recipientLocale.forRecipients("F-A", List.of(user(21L, "F-B", "en-US"))))
                .containsEntry(21L, "it-IT");
        assertThat(recipientLocale.forRecipients("F-A", List.of(user(21L, "F-A", "en-US"))))
                .containsEntry(21L, "en-US");
        assertThat(recipientLocale.forRecipients(null, List.of(user(21L, null, "en-US"))))
                .containsEntry(21L, "zh-CN");
    }

    @Test
    void fmrSendsToFaultingAndHealthyFactories() throws SQLException {
        when(languageReader.read("F-A", null)).thenThrow(new SQLException("language lookup failed"));
        factoryLanguage.put("F-B", "it-IT");
        FactoryMaterialRequisitionRepository requisitions = mock(FactoryMaterialRequisitionRepository.class);
        FactoryMaterialRequisition first = new FactoryMaterialRequisition();
        first.setFactoryId("F-A");
        FactoryMaterialRequisition second = new FactoryMaterialRequisition();
        second.setFactoryId("F-B");
        when(requisitions.findByStatusInAndCreatedAtBeforeAndDeletedAtIsNull(anyList(), any()))
                .thenReturn(List.of(first, second));

        new FmrExpiryScanner(requisitions, db).scanUnclosedRequisitions();

        assertThat(saved).hasSize(2);
        assertThat(saved).filteredOn(n -> n.getFactoryId().equals("F-A")).singleElement()
                .satisfies(n -> assertThat(n.getContent()).isEqualTo(
                        NotificationText.of("fmr.stuck", 1).body("zh-CN")
                                + "\n(原定接收岗位 WORKSHOP_SUPERVISOR 没有人, 已转发给厂长)"));
        assertThat(saved).filteredOn(n -> n.getFactoryId().equals("F-B")).singleElement()
                .satisfies(n -> assertThat(n.getTitle()).isEqualTo(NotificationText.of("fmr.stuck", 1).title("it-IT")));
    }

    @Test
    void fmrContinuesWhenOneFactoryCannotPersistANotification() {
        FactoryMaterialRequisitionRepository requisitions = mock(FactoryMaterialRequisitionRepository.class);
        FactoryMaterialRequisition first = new FactoryMaterialRequisition();
        first.setFactoryId("F-A");
        FactoryMaterialRequisition next = new FactoryMaterialRequisition();
        next.setFactoryId("F-B");
        when(requisitions.findByStatusInAndCreatedAtBeforeAndDeletedAtIsNull(anyList(), any()))
                .thenReturn(List.of(first, next));
        when(notificationRepository.save(any(Notification.class))).thenAnswer(call -> {
            Notification row = call.getArgument(0);
            if ("F-A".equals(row.getFactoryId())) throw new IllegalStateException("factory A insert failed");
            saved.add(row);
            return row;
        });

        new FmrExpiryScanner(requisitions, db).scanUnclosedRequisitions();

        assertThat(saved).extracting(Notification::getFactoryId).containsExactly("F-B");
    }

    @Test
    void schedulingKeepsBothRecipientsWhenFactoryLanguageLookupFails() throws SQLException {
        when(languageReader.read("F-A", null)).thenThrow(new SQLException("language lookup failed"));
        hire("F-A", "dispatcher", 21L, null);
        hire("F-A", "factory_super_admin", 22L, "en-US");
        NotificationServiceImpl service = scheduleService();

        service.notifyScheduleDelayed("F-A", "S-17", "Linea 3 ferma", 0.5);

        assertThat(saved).extracting(Notification::getTitle)
                .containsExactly("调度计划延期预警", "Schedule plan delay warning");
        assertThat(saved).allSatisfy(n -> assertThat(n.getContent()).contains("S-17", "Linea 3 ferma"));
    }

    @Test
    void schedulingPrefetchesFactoryLanguageOnceForSeventeenRoleHits() throws SQLException {
        factoryLanguage.put("F-BATCH", "it-IT");
        for (long id = 1; id <= 16; id++) {
            hire("F-BATCH", "dispatcher", id, id == 2 ? "en-US" : null);
        }
        hire("F-BATCH", "factory_super_admin", 1L, null);

        scheduleService().notifyScheduleDelayed("F-BATCH", "S-17", "Linea 3 ferma", 0.5);

        assertThat(saved).hasSize(16).extracting(Notification::getUserId).doesNotHaveDuplicates();
        assertThat(saved).filteredOn(n -> n.getUserId() == 2L).singleElement()
                .satisfies(n -> assertThat(n.getTitle()).isEqualTo("Schedule plan delay warning"));
        assertThat(saved).filteredOn(n -> n.getUserId() != 2L).hasSize(15).allSatisfy(n ->
                assertThat(n.getTitle()).isEqualTo("Avviso di ritardo del piano di pianificazione"));
        saved.clear();
        scheduleService().notifyScheduleDelayed("F-BATCH", "S-18", "Linea 4 ferma", 0.5);
        assertThat(saved).hasSize(16);
        verify(languageReader, times(1)).read("F-BATCH", null);
    }

    @Test
    void blankScheduleCopyFallsBackToChineseAndIndependentBusinessDetails() {
        hire("F-A", "dispatcher", 21L, "it-IT");
        hire("F-A", "factory_super_admin", 22L, "en-US");
        String title = "schedule.delayed.title";
        String body = "schedule.delayed.body";
        Properties italian = catalog("it-IT");
        Properties chinese = catalog("zh-CN");
        String originalItalianTitle = (String) italian.setProperty(title, "");
        String originalItalianBody = (String) italian.setProperty(body, " \t\n");
        String originalChineseBody = chinese.getProperty(body);
        try {
            var service = scheduleService();
            service.notifyScheduleDelayed("F-A", "S-BLANK", "Linea 3 ferma", 0.455);
            assertThat(saved).hasSize(2);
            assertThat(saved.get(0).getTitle()).isEqualTo("调度计划延期预警");
            assertThat(saved.get(0).getContent()).contains("调度计划 S-BLANK", "Linea 3 ferma", "45.5%");
            assertThat(saved.get(1).getTitle()).isEqualTo("Schedule plan delay warning");

            chinese.setProperty(body, " \t");
            saved.clear();
            service.notifyScheduleDelayed("F-A", "S-DOUBLE", "Linea 4 ferma", 0.455);
            assertThat(saved).hasSize(2);
            assertThat(saved.get(0).getContent()).contains("S-DOUBLE", "Linea 4 ferma", "45.5");
            assertThat(saved.get(1).getContent()).contains("S-DOUBLE", "Linea 4 ferma", "45.5%");
        } finally {
            italian.setProperty(title, originalItalianTitle);
            italian.setProperty(body, originalItalianBody);
            chinese.setProperty(body, originalChineseBody);
        }
    }

    @Test
    void scheduleCreationKeepsEachBusinessFieldWhenBothProductFragmentsFail() {
        hire("F-A", "dispatcher", 21L, "it-IT");
        hire("F-A", "factory_super_admin", 22L, "en-US");
        String key = "schedule.created.productName";
        Properties italian = catalog("it-IT");
        Properties chinese = catalog("zh-CN");
        String originalItalian = (String) italian.setProperty(key, "Prodotto: {19}");
        String originalChinese = (String) chinese.remove(key);
        try {
            scheduleService().notifyScheduleCreated("F-A", "S-CREATE-17",
                    Map.of("productName", "PRODUCT-17", "quantity", 321, "deadline", "2026-12-01T19:45"));

            assertThat(saved).hasSize(2);
            assertThat(saved.get(0).getContent()).contains("S-CREATE-17", "产品: PRODUCT-17", "计划产量: 321",
                    "截止时间: 2026-12-01T19:45");
            assertThat(saved.get(1).getContent()).contains("Product: PRODUCT-17", "Planned quantity: 321",
                    "Deadline: 2026-12-01T19:45");
        } finally {
            italian.setProperty(key, originalItalian);
            chinese.setProperty(key, originalChinese);
        }
    }

    private NotificationServiceImpl scheduleService() {
        return new NotificationServiceImpl(
                notificationRepository, userRepository, mock(ThresholdResolverService.class), recipientLocale,
                notificationTitles);
    }

    private static Properties catalog(String language) {
        OutputMessages.keys(NotificationText.BUNDLE, language);
        Map<?, ?> cache = (Map<?, ?>) ReflectionTestUtils.getField(OutputMessages.class, "CACHE");
        return (Properties) cache.get(NotificationText.BUNDLE + "_" + language);
    }

    @Test
    void alertListenerSavesBothRecipientsWhenFactoryLanguageLookupFails() throws SQLException {
        when(languageReader.read("F-A", null)).thenThrow(new SQLException("language lookup failed"));
        hire("F-A", "factory_super_admin", 31L, null);
        hire("F-A", "workshop_supervisor", 32L, "it-IT");
        hire("F-A", "dispatcher", 33L, null);
        AlertNotificationListener listener = new AlertNotificationListener();
        ReflectionTestUtils.setField(listener, "recipientLocale", recipientLocale);
        ReflectionTestUtils.setField(listener, "notificationTitles", notificationTitles);
        ReflectionTestUtils.setField(listener, "notificationRepository", notificationRepository);
        ReflectionTestUtils.setField(listener, "userRepository", userRepository);

        listener.handleAlertEvent(new ProductionAlertEvent(this, 5L, "F-A",
                "YIELD_DROP", "CRITICAL", "Resa linea 2 sotto soglia"));

        assertThat(saved).extracting(Notification::getTitle)
                .containsExactlyInAnyOrder("[严重] 良率下降", "[Critico] Calo della resa", "[严重] 良率下降");
        assertThat(saved).allSatisfy(n -> assertThat(n.getContent()).isEqualTo("Resa linea 2 sotto soglia"));
        verify(languageReader, times(1)).read("F-A", null);
    }

    private static Set<String> placeholders(String template) {
        Set<String> out = new HashSet<>();
        Matcher m = PLACEHOLDER.matcher(template == null ? "" : template);
        while (m.find()) out.add(m.group(1));
        return out;
    }
}
