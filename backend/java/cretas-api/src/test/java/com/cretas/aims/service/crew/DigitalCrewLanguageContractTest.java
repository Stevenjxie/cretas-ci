package com.cretas.aims.service.crew;

import com.cretas.aims.ai.capability.*;
import com.cretas.aims.dto.ai.IntentExecuteResponse;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.crew.DigitalCrewDelegationLock;
import com.cretas.aims.entity.crew.DigitalCrewWorkItem;
import com.cretas.aims.entity.FactorySettings;
import com.cretas.aims.entity.config.AIIntentConfig;
import com.cretas.aims.exception.BusinessException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.security.AuthenticatedActor;
import com.cretas.aims.repository.UserRepository;
import com.cretas.aims.repository.crew.*;
import com.cretas.aims.security.AuthenticatedActorType;
import com.cretas.aims.service.*;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DigitalCrewLanguageContractTest {
    private static final String DEFAULT = "这件事是写操作，但系统里没有登记谁有权确认，所以不交办。没有执行任何写操作。";
    private final UserRepository users = mock(UserRepository.class);
    private final IntentExecutorService intents = mock(IntentExecutorService.class);
    private final AIIntentService configs = mock(AIIntentService.class);
    private final DigitalCrewService.Actor actor = new DigitalCrewService.Actor(AuthenticatedActorType.FACTORY_USER, 1L, "operator");
    private final DigitalCrewWorkItemRepository items = mock(DigitalCrewWorkItemRepository.class);
    private final DigitalCrewDelegationLockRepository locks = mock(DigitalCrewDelegationLockRepository.class);
    private final DigitalCrewExecutionGate gate = mock(DigitalCrewExecutionGate.class);
    private final DigitalCrewService service = new DigitalCrewService(items,
                mock(DigitalCrewMemberSettingRepository.class), mock(DigitalCrewRoleMappingRepository.class),
                mock(DigitalCrewSettingLogRepository.class), locks,
                users, mock(PermissionService.class), intents, configs,
                mock(PreviewTokenService.class), mock(FactoryCapabilityPackSelector.class),
                mock(FactoryBusinessTypeResolver.class), gate, mock(PlatformTransactionManager.class));

    private DigitalCrewService.AskView ask() {
        return service.ask("F1", actor, "planner", "test", null);
    }

    private void blockedWrite() {
        when(intents.execute(anyString(), any(), anyLong(), anyString())).thenReturn(
                IntentExecuteResponse.builder().status("READ_MODE_WRITE_BLOCKED").build());
    }

    @Test void unsupportedRequestFallsBackToPersonalPreferenceAtRequestEntry() throws Exception {
        blockedWrite();
        checkRequest("fr-FR", "en-US", "it-IT", "en-US", "cannot be delegated");
        checkRequest("fr-FR", null, "it-IT", "it-IT", "non può essere delegata");
        checkRequest("fr-FR", null, null, "zh-CN", DEFAULT);
        checkRequest("zh-CN", "en-US", "it-IT", "zh-CN", DEFAULT);
    }

    private void checkRequest(String header, String personal, String factory, String expected, String message) throws Exception {
        User user = mock(User.class);
        when(user.getPreferredLanguage()).thenReturn(personal);
        when(users.findByIdAndFactoryId(1L, "F1")).thenReturn(Optional.of(user));
        var settings = mock(FactorySettingsRepository.class);
        var prefs = mock(FactorySettings.class);
        when(prefs.getLanguage()).thenReturn(factory);
        when(settings.findByFactoryId("F1")).thenReturn(Optional.of(prefs));
        var interceptor = new RequestLocaleInterceptor(new FactoryLocaleResolver(users, settings));
        var request = new MockHttpServletRequest();
        request.addHeader("Accept-Language", header);
        request.setAttribute(AuthenticatedActor.REQUEST_ATTRIBUTE,
                new AuthenticatedActor(AuthenticatedActorType.FACTORY_USER, 1L, "F1", "operator"));
        var response = new MockHttpServletResponse();
        interceptor.preHandle(request, response, new Object());
        try {
            var result = ask();
            assertThat(result.kind()).isEqualTo("REFUSED");
            assertThat(result.text()).contains(message);
            assertThat(response.getHeader("Content-Language")).isEqualTo(expected);
        } finally {
            interceptor.afterCompletion(request, response, new Object(), null);
        }
    }

    @Test void missingResultIsLocalizedAndAnswersPassThrough() {
        try (var ignored = RequestLocaleContext.bind("it-IT")) {
            assertThatThrownBy(this::ask).isInstanceOf(BusinessException.class).hasMessageContaining("Nessun risultato");
            when(intents.execute(anyString(), any(), anyLong(), anyString())).thenReturn(
                    IntentExecuteResponse.builder().status("SUCCESS").formattedText("订单 A-123").build());
            assertThat(ask().text()).isEqualTo("订单 A-123");
        }
    }

    @Test void selfServiceAndBadPermissionsRemainRefusals() {
        var intent = mock(AIIntentConfig.class);
        when(configs.getIntentByCode("F1", "TASK")).thenReturn(Optional.of(intent));
        when(intents.execute(anyString(), any(), anyLong(), anyString())).thenReturn(
                IntentExecuteResponse.builder().status("READ_MODE_WRITE_BLOCKED").intentCode("TASK").build());
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            when(intent.getRequiredPermission()).thenReturn("production:read");
            assertThat(ask().text()).contains("yourself");
            when(intent.getRequiredPermission()).thenReturn("invalid");
            assertThat(ask().text()).contains("Invalid approval");
            when(intent.getRequiredPermission()).thenReturn("finance:read");
            var redirected = ask();
            assertThat(redirected.kind()).isEqualTo("OUT_OF_SCOPE");
            assertThat(redirected.text()).contains("outside my scope").doesNotContain("数字成本会计");
        }
    }

    @Test void delegatedNoticeDoesNotTranslateStoredPreviewOrChargeQuota() {
        var intent = mock(AIIntentConfig.class);
        when(intent.getIntentCode()).thenReturn("TASK");
        when(intent.getIntentName()).thenReturn("调整计划");
        when(intent.getRequiredPermission()).thenReturn("production:read_write");
        when(configs.getIntentByCode("F1", "TASK")).thenReturn(Optional.of(intent));
        when(intents.execute(anyString(), any(), anyLong(), anyString())).thenReturn(
                IntentExecuteResponse.builder().status("NO_PERMISSION").intentCode("TASK").build());
        when(users.findById(1L)).thenReturn(Optional.of(mock(User.class)));
        when(gate.supportsWritePreview(intent)).thenReturn(true);
        when(locks.existsById(anyString())).thenReturn(true);
        when(locks.lockForUpdate(anyString(), eq("F1"))).thenReturn(Optional.of(new DigitalCrewDelegationLock()));
        when(items.saveAndFlush(any(DigitalCrewWorkItem.class))).thenAnswer(call -> call.getArgument(0));
        try (var ignored = RequestLocaleContext.bind("en-US")) {
            var result = ask();
            assertThat(result.kind()).isEqualTo("DELEGATED");
            assertThat(result.item().quotaCost()).isZero();
            assertThat(result.item().previewSummary()).startsWith("数字计划员准备办：调整计划。原话：「test」");
            assertThat(result.text()).contains("lack write permission", "awaiting confirmation", "No changes");
        }
    }

    @Test void askRefusalUsesRequestLanguageWithoutCrossTalk() throws Exception {
        blockedWrite();
        assertThat(ask().text()).isEqualTo(DEFAULT);
        var barrier = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> en = pool.submit(() -> concurrentAsk("en-US", barrier));
            Future<String> it = pool.submit(() -> concurrentAsk("it-IT", barrier));
            assertThat(en.get()).contains("cannot be delegated");
            assertThat(it.get()).contains("non può essere delegata");
        } finally {
            pool.shutdownNow();
        }
    }

    private String concurrentAsk(String language, CyclicBarrier barrier) throws Exception {
        try (var ignored = RequestLocaleContext.bind(language)) {
            barrier.await(10, TimeUnit.SECONDS);
            return ask().text();
        }
    }
}
