package com.cretas.aims.i18n;

import com.cretas.aims.entity.Notification;
import com.cretas.aims.entity.Reminder;
import com.cretas.aims.entity.foodsafety.ColdChainAlert;
import com.cretas.aims.entity.foodsafety.ColdChainEquipment;
import com.cretas.aims.entity.foodsafety.ColdChainTempReading;
import com.cretas.aims.entity.inventory.SalesOrder;
import com.cretas.aims.repository.NotificationRepository;
import com.cretas.aims.repository.ReminderRepository;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.foodsafety.ColdChainAlertRepository;
import com.cretas.aims.repository.foodsafety.ColdChainEquipmentRepository;
import com.cretas.aims.repository.foodsafety.ColdChainTempReadingRepository;
import com.cretas.aims.repository.inventory.SalesOrderRepository;
import com.cretas.aims.scheduler.ColdChainMonitoringScheduler;
import com.cretas.aims.scheduler.ReminderScanService;
import com.cretas.aims.service.notification.NotificationTitles;
import com.cretas.aims.service.notification.impl.DbNotificationServiceImpl;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NotificationPersistenceContractTest {
    private static final String FACTORY = "F-PERSIST";

    private final UserRepository users = mock(UserRepository.class);
    private final NotificationRepository notifications = mock(NotificationRepository.class);
    private DataSourceTransactionManager manager;
    private JdbcTemplate sql;
    private DbNotificationServiceImpl db;
    private NotificationLanguageReader languageReader;

    @BeforeEach
    void setUp() {
        JdbcDataSource dataSource = new JdbcDataSource();
        String jdbcUrl = "jdbc:h2:mem:notify-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1";
        dataSource.setURL(jdbcUrl);
        dataSource.setUser("sa");
        useDatabase(dataSource, jdbcUrl);
    }

    private void useDatabase(DataSource dataSource, String jdbcUrl) {
        manager = new DataSourceTransactionManager(dataSource);
        sql = new JdbcTemplate(dataSource);
        var properties = new DataSourceProperties();
        properties.setUrl(jdbcUrl);
        properties.setUsername("sa");
        languageReader = new NotificationLanguageReader(properties);
        db = transactionalProxy(new DbNotificationServiceImpl(notifications, users,
                new RecipientLocale(languageReader), new NotificationTitles(dataSource)), DbNotificationServiceImpl.class);
        sql.execute("create table users (id bigint, factory_id varchar(50), preferred_language varchar(10), deleted_at timestamp)");
        sql.execute("create table factory_settings (factory_id varchar(50), language varchar(10), deleted_at timestamp)");
        when(notifications.save(any(Notification.class))).thenAnswer(call -> {
            Notification row = call.getArgument(0);
            sql.update("insert into notifications (recipient, title, body) values (?, ?, ?)",
                    row.getUserId(), row.getTitle(), row.getContent());
            return row;
        });
    }

    @AfterEach
    void shutDownDatabase() {
        languageReader.close();
        if (sql != null) sql.execute("SHUTDOWN");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realReminderScanCommitsBusinessAndNotificationDespiteLanguageSqlFailure(boolean factoryAlsoFails) {
        createNotifications(255);
        sql.execute("create table reminders (source_order varchar(80))");
        ReminderRepository reminders = mock(ReminderRepository.class);
        when(reminders.save(any(Reminder.class))).thenAnswer(call -> {
            Reminder reminder = call.getArgument(0);
            sql.update("insert into reminders values (?)", reminder.getSourceId());
            return reminder;
        });
        SalesOrderRepository sales = mock(SalesOrderRepository.class);
        SalesOrder order = new SalesOrder();
        order.setId("SO-17");
        order.setFactoryId(FACTORY);
        order.setOrderNumber("SO-17");
        order.setSalespersonId(37L);
        LocalDate today = LocalDate.now();
        order.setRequiredDeliveryDate(today);
        when(sales.findUnpaidForReminderScan(eq(FACTORY), any(), any())).thenReturn(List.of(order));
        sql.execute("drop table users");
        if (factoryAlsoFails) {
            sql.execute("drop table factory_settings");
        } else {
            factoryLanguage("it-IT");
        }
        var scanner = transactionalProxy(new ReminderScanService(sales, reminders, db), ReminderScanService.class);

        assertThat(scanner.scanFactory(FACTORY, today)).isEqualTo(1);

        assertThat(sql.queryForList("select source_order from reminders", String.class)).containsExactly("SO-17");
        assertThat(sql.queryForList("select recipient from notifications", Long.class)).containsExactly(37L);
        assertThat(sql.queryForList("select title from notifications", String.class)).containsExactly(factoryAlsoFails
                ? "[收款提醒] 销售订单 SO-17" : "[Promemoria incasso] Ordine di vendita SO-17");
    }

    @Test
    void concurrentReminderScansKeepLanguagesWhenBothBusinessConnectionsAreOccupied() throws Exception {
        var config = new HikariConfig();
        String jdbcUrl = "jdbc:h2:mem:notify-pool-" + UUID.randomUUID();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername("sa");
        config.setMaximumPoolSize(2);
        config.setConnectionTimeout(1_500);
        shutDownDatabase();
        try (var pool = new HikariDataSource(config)) {
            useDatabase(pool, jdbcUrl);
            createNotifications(255);
            sql.execute("create table reminders (source_order varchar(80))");
            var sales = mock(SalesOrderRepository.class);
            var reminders = mock(ReminderRepository.class);
            when(reminders.save(any(Reminder.class))).thenAnswer(call -> {
                Reminder reminder = call.getArgument(0);
                sql.update("insert into reminders values (?)", reminder.getSourceId());
                return reminder;
            });
            LocalDate today = LocalDate.now();
            for (String factory : List.of("F-LEFT", "F-RIGHT")) {
                var order = new SalesOrder();
                order.setId(factory);
                order.setOrderNumber(factory);
                order.setFactoryId(factory);
                order.setSalespersonId(37L);
                order.setRequiredDeliveryDate(today);
                when(sales.findUnpaidForReminderScan(eq(factory), any(), any())).thenReturn(List.of(order));
                sql.update("insert into users values (?, ?, ?, null)", 37L, factory,
                        factory.equals("F-LEFT") ? "en-US" : "it-IT");
            }
            var scanner = transactionalProxy(new ReminderScanService(sales, reminders, db), ReminderScanService.class);
            // Check before either transaction can leave the rendezvous, both before and after scanning.
            var barrier = new CyclicBarrier(2, () ->
                    assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isEqualTo(2));
            var workers = Executors.newFixedThreadPool(2);
            try {
                // Deadlock guards only. Scheduling time on a busy runner is not a latency contract.
                var first = workers.submit(() -> scanWithOccupiedPool(scanner, barrier, "F-LEFT", today));
                var second = workers.submit(() -> scanWithOccupiedPool(scanner, barrier, "F-RIGHT", today));
                assertThat(first.get(15, TimeUnit.SECONDS)).isEqualTo(1);
                assertThat(second.get(15, TimeUnit.SECONDS)).isEqualTo(1);
            } finally {
                workers.shutdownNow();
            }
            assertThat(sql.queryForList("select source_order from reminders", String.class))
                    .containsExactlyInAnyOrder("F-LEFT", "F-RIGHT");
            assertThat(sql.queryForList("select title from notifications", String.class))
                    .containsExactlyInAnyOrder("[Payment reminder] Sales order F-LEFT",
                            "[Promemoria incasso] Ordine di vendita F-RIGHT");
        } finally {
            sql = null;
        }
    }

    @Test
    void exhaustedLanguagePoolTimesOutOnceAndBusinessTransactionStillCommits() throws Exception {
        createNotifications(255);
        sql.execute("create table reminders (source_order varchar(80))");
        factoryLanguage("it-IT");
        var pool = (HikariDataSource) ReflectionTestUtils.getField(languageReader, "dataSource");
        try (var first = pool.getConnection(); var second = pool.getConnection()) {
            long start = System.nanoTime();
            new TransactionTemplate(manager).executeWithoutResult(status -> {
                sql.update("insert into reminders values (?)", "SO-TIMEOUT");
                db.notifyUser(FACTORY, 37L, NotificationText.of("reminder.paymentDue", "SO-TIMEOUT", "2026-12-01"));
            });
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            System.out.printf("R3 language pool timeout: 2 read connections, 1 commit, elapsedMs=%d%n", elapsed);
            assertThat(elapsed).isBetween(175L, 475L);
        }
        assertThat(sql.queryForList("select source_order from reminders", String.class)).containsExactly("SO-TIMEOUT");
        assertThat(sql.queryForList("select title from notifications", String.class))
                .containsExactly("[收款提醒] 销售订单 SO-TIMEOUT");
        db.notifyUser(FACTORY, 37L, NotificationText.of("reminder.paymentDue", "SO-RECOVERED", "2026-12-01"));
        assertThat(sql.queryForList("select title from notifications order by id", String.class)).last().asString()
                .isEqualTo("[Promemoria incasso] Ordine di vendita SO-RECOVERED");
    }

    @Test
    void exhaustedLanguagePoolStopsWaitingForFurtherRecipientsInTheSameScan() throws Exception {
        createNotifications(255);
        factoryLanguage("it-IT");
        sql.execute("create table reminders (source_order varchar(80) primary key)");
        var sales = mock(SalesOrderRepository.class);
        var reminders = mock(ReminderRepository.class);
        when(reminders.save(any(Reminder.class))).thenAnswer(call -> {
            Reminder reminder = call.getArgument(0);
            sql.update("insert into reminders values (?)", reminder.getSourceId());
            return reminder;
        });
        LocalDate today = LocalDate.now();
        List<SalesOrder> orders = java.util.stream.LongStream.rangeClosed(1, 8).mapToObj(id -> {
            var order = new SalesOrder();
            order.setId("SO-" + id);
            order.setOrderNumber(order.getId());
            order.setFactoryId(id <= 4 ? FACTORY : "F-OTHER");
            order.setSalespersonId(id);
            order.setRequiredDeliveryDate(today);
            return order;
        }).toList();
        when(sales.findDistinctFactoryIds()).thenReturn(List.of(FACTORY, "F-OTHER"));
        when(sales.findUnpaidForReminderScan(eq(FACTORY), any(), any())).thenReturn(orders.subList(0, 4));
        when(sales.findUnpaidForReminderScan(eq("F-OTHER"), any(), any())).thenReturn(orders.subList(4, 8));
        var observedReader = org.mockito.Mockito.spy(languageReader);
        var observedDb = transactionalProxy(new DbNotificationServiceImpl(notifications, users,
                new RecipientLocale(observedReader), new NotificationTitles(manager.getDataSource())),
                DbNotificationServiceImpl.class);
        var scanner = transactionalProxy(new ReminderScanService(sales, reminders, observedDb), ReminderScanService.class);
        var pool = (HikariDataSource) ReflectionTestUtils.getField(languageReader, "dataSource");
        try (var first = pool.getConnection(); var second = pool.getConnection()) {
            long start = System.nanoTime();
            scanner.scanPaymentDue();
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            System.out.printf("Language-pool saturation: 8 recipients, elapsedMs=%d%n", elapsed);
            assertThat(elapsed).isLessThan(1_500);
        }
        org.mockito.Mockito.verify(observedReader).read(any(String.class), any(Long.class));
        assertThat(sql.queryForList("select source_order from reminders order by source_order", String.class))
                .containsExactlyElementsOf(orders.stream().map(SalesOrder::getId).toList());
        assertThat(sql.queryForList("select recipient from notifications order by id", Long.class))
                .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(sql.queryForList("select title from notifications order by id", String.class))
                .containsExactlyElementsOf(orders.stream().map(order -> "[收款提醒] 销售订单 " + order.getId()).toList());

        var nextOrder = new SalesOrder();
        nextOrder.setId("SO-NEXT");
        nextOrder.setOrderNumber("SO-NEXT");
        nextOrder.setFactoryId(FACTORY);
        nextOrder.setSalespersonId(9L);
        nextOrder.setRequiredDeliveryDate(today);
        when(sales.findUnpaidForReminderScan(eq(FACTORY), any(), any())).thenReturn(List.of(nextOrder));

        assertThat(scanner.scanFactory(FACTORY, today)).isEqualTo(1);
        assertThat(sql.queryForList("select title from notifications order by id", String.class)).last().asString()
                .isEqualTo("[Promemoria incasso] Ordine di vendita SO-NEXT");
        assertThat(sql.queryForObject("select count(*) from reminders", Long.class)).isEqualTo(9L);
    }

    private int scanWithOccupiedPool(ReminderScanService scanner, CyclicBarrier barrier,
                                     String factory, LocalDate today) {
        return new TransactionTemplate(manager).execute(status -> {
            awaitBothScans(barrier);
            int created = scanner.scanFactory(factory, today);
            awaitBothScans(barrier); // Neither connection can return to the pool during the other scan.
            return created;
        });
    }

    private static void awaitBothScans(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        } catch (java.util.concurrent.BrokenBarrierException | java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 255})
    void coldChainPersistsBoundedTitleAndCompleteBodyAndContinuesScanning(int columnWidth) {
        createNotifications(columnWidth);
        factoryLanguage("it-IT");
        var equipment = mock(ColdChainEquipmentRepository.class);
        var readings = mock(ColdChainTempReadingRepository.class);
        var alerts = mock(ColdChainAlertRepository.class);
        String longName = "冷".repeat(240);
        var first = equipment(1L, "FREEZER-000000000001", longName);
        var next = equipment(2L, "FREEZER-000000000002", "Freezer B");
        var following = equipment(3L, "FREEZER-000000000003", "Freezer C");
        var openAlerts = new HashMap<Long, ColdChainAlert>();
        when(equipment.findByActiveTrue()).thenReturn(List.of(first, next), List.of(first, next, following));
        for (var item : List.of(first, next, following)) {
            LocalDateTime now = LocalDateTime.now();
            when(readings.findByEquipmentIdAndRecordedAtAfterOrderByRecordedAtAsc(eq(item.getId()), any()))
                    .thenReturn(List.of(reading(now.minusMinutes(32)), reading(now)));
            when(alerts.findByEquipmentIdAndStatusInOrderByAlertTimeDesc(eq(item.getId()), any()))
                    .thenAnswer(call -> Optional.ofNullable(openAlerts.get(item.getId())).stream().toList());
        }
        when(alerts.save(any(ColdChainAlert.class))).thenAnswer(call -> {
            ColdChainAlert alert = call.getArgument(0);
            alert.setId(alert.getEquipmentId());
            openAlerts.put(alert.getEquipmentId(), alert);
            return alert;
        });
        var scanner = new ColdChainMonitoringScheduler(equipment, readings, alerts, db);
        ReflectionTestUtils.setField(scanner, "enabled", true);

        scanner.deviationCheck();

        List<String> titles = sql.queryForList("select title from notifications order by id", String.class);
        assertThat(titles).hasSize(2);
        assertThat(titles.get(0)).contains(first.getEquipmentCode()).endsWith("…");
        assertThat(titles.get(0).codePointCount(0, titles.get(0).length())).isEqualTo(columnWidth);
        assertThat(titles.get(1)).contains(next.getEquipmentCode(), next.getEquipmentName());
        assertThat(sql.queryForList("select body from notifications order by id", String.class).get(0))
                .contains(first.getEquipmentCode(), longName);

        scanner.deviationCheck();

        assertThat(sql.queryForList("select title from notifications order by id", String.class))
                .hasSize(3).startsWith(titles.toArray(String[]::new)).last().asString()
                .contains(following.getEquipmentCode());
    }

    @Test
    void titleAtHistoricalLimitStaysIntactAndOneMoreCharacterMovesTheFullTitleToBody() {
        createNotifications(200);
        String title = "BZ-17 " + "x".repeat(194);
        db.notifyUser(FACTORY, 37L, title, "正文");
        db.notifyUser(FACTORY, 37L, title + "y", "正文");

        assertThat(sql.queryForList("select title from notifications order by id", String.class))
                .containsExactly(title, title.substring(0, 199) + "…");
        assertThat(sql.queryForList("select body from notifications order by id", String.class))
                .containsExactly("正文", "正文\n\n" + title + "y");
    }

    @Test
    void legacyChineseTitleAndBusinessIdStayInThe255Column() {
        createNotifications(255);
        String title = "冷链告警" + "甲".repeat(211) + "END-ID-73";
        db.notifyRole(FACTORY, "factory_super_admin", title, "旧正文");
        String boundary = "冷".repeat(255);
        db.notifyUser(FACTORY, 37L, boundary, "正文");
        String overflow = "冷".repeat(254) + "🧊甲";
        db.notifyUser(FACTORY, 37L, overflow, "正文");

        assertThat(sql.queryForList("select title from notifications order by id", String.class))
                .containsExactly(title, boundary, "冷".repeat(254) + "…");
        assertThat(sql.queryForList("select body from notifications order by id", String.class))
                .containsExactly("旧正文", "正文", "正文\n\n" + overflow);
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 255})
    void overWidthAsciiPaddingPreservesTheBusinessIdentifierAtTheColumnLimit(int width) {
        createNotifications(width);
        String title = "冷".repeat(width - 9) + "END-ID-73";

        db.notifyUser(FACTORY, 37L, title + "   ", "正文");
        db.notifyUser(FACTORY, 37L, title + " X ", "正文");

        assertThat(sql.queryForList("select title from notifications order by id", String.class))
                .containsExactly(title, title.substring(0, width - 1) + "…");
        assertThat(sql.queryForList("select body from notifications order by id", String.class))
                .containsExactly("正文", "正文\n\n" + title + " X ");
    }

    private void createNotifications(int width) {
        sql.execute("create table notifications (id bigint generated always as identity, recipient bigint, "
                + "title varchar(" + width + "), body text)");
    }

    private void factoryLanguage(String language) {
        sql.update("insert into factory_settings values (?, ?, null)", FACTORY, language);
    }

    private <T> T transactionalProxy(T service, Class<T> type) {
        ProxyFactory factory = new ProxyFactory(service);
        factory.setProxyTargetClass(true);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return type.cast(factory.getProxy());
    }

    private static ColdChainEquipment equipment(long id, String code, String name) {
        var equipment = new ColdChainEquipment();
        equipment.setId(id);
        equipment.setFactoryId(FACTORY);
        equipment.setEquipmentCode(code);
        equipment.setEquipmentName(name);
        equipment.setType("FREEZER");
        equipment.setUnit("C");
        equipment.setTargetTempMin(new BigDecimal("-20"));
        equipment.setTargetTempMax(new BigDecimal("-18"));
        equipment.setToleranceMinutes(30);
        return equipment;
    }

    private static ColdChainTempReading reading(LocalDateTime time) {
        var reading = new ColdChainTempReading();
        reading.setTemperature(new BigDecimal("-5"));
        reading.setRecordedAt(time);
        return reading;
    }
}
