package com.cretas.aims.exception;

import com.cretas.aims.entity.LineSchedule;
import com.cretas.aims.i18n.FactoryLocaleResolver;
import com.cretas.aims.i18n.RequestLocaleContext;
import com.cretas.aims.i18n.RequestLocaleInterceptor;
import com.cretas.aims.repository.FactorySettingsRepository;
import com.cretas.aims.repository.UserRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.i18n.FixedLocaleResolver;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Real MVC requests (real {@link RequestLocaleInterceptor}, real {@link GlobalExceptionHandler}) in three languages.
 * The language reaches the error body only if {@link RequestLocaleContext} is still bound while the advice runs,
 * i.e. before the interceptor's afterCompletion clears it. Expected strings are literals, not catalog lookups.
 */
class GlobalExceptionHandlerLocaleMvcContractTest {
    private static final Pattern CJK = Pattern.compile("[\\u3400-\\u9fff\\uff00-\\uffef\\u3000-\\u303f]");
    private static final String UNIQUE_PG = "could not execute statement [ERROR: duplicate key value violates unique "
            + "constraint \"uk_x\"\n  Detail: Key (factory_id, name)=(F1, a) already exists.]";
    private static final String FK_DELETE_PG = "could not execute statement [ERROR: update or delete on table \"x\" "
            + "violates foreign key constraint \"fk_y\" on table \"customers\"\n  Detail: Key (id)=(1) is still referenced "
            + "from table \"customers\".]";

    private final ObjectMapper json = new ObjectMapper();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        RequestLocaleInterceptor interceptor = new RequestLocaleInterceptor(new FactoryLocaleResolver(
                mock(UserRepository.class), mock(FactorySettingsRepository.class)));
        mvc = MockMvcBuilders.standaloneSetup(new Probe())
                .setControllerAdvice(new GlobalExceptionHandler())
                .addInterceptors(interceptor)
                // Pin Bean Validation's own default text so only the catalog language varies.
                .setLocaleResolver(new FixedLocaleResolver(Locale.ENGLISH))
                .build();
    }

    @AfterEach
    void threadIsClean() {
        assertThat(RequestLocaleContext.isBound()).as("no language leaks out of the request").isFalse();
    }

    // ---------- 400 validation ----------

    @Test
    void validation400() throws Exception {
        expect(() -> post("/api/t/validate").contentType("application/json").content("{}"), 400, null,
                "字段 'qty' 不能为空", "请检查「qty」字段",
                "Field 'qty' must not be empty", "Please check the \"qty\" field.",
                "Il campo 'qty' non può essere vuoto", "Controllare il campo \"qty\".");
    }

    @Test
    void missingParameter400() throws Exception {
        expect(() -> get("/api/t/need"), 400, null,
                "缺少必要参数: needed", null,
                "Required parameter missing: needed", null,
                "Parametro obbligatorio mancante: needed", null);
    }

    @Test
    void unreadableBody400() throws Exception {
        expect(() -> post("/api/t/validate").contentType("application/json").content("{bad"), 400, null,
                "请求格式不正确，请检查JSON格式", null,
                "Invalid request format. Please check the JSON.", null,
                "Formato della richiesta non valido. Controllare il JSON.", null);
    }

    @Test
    void badDate400() throws Exception {
        expect(() -> get("/api/t/date"), 400, "VALIDATION",
                "日期格式不正确（值: \"2023-02-29\"）",
                "日期值无效, 请检查月份/日期是否合法 (例: 2023-02-29 不是有效日期, 2023 非闰年)",
                "Invalid date format (value: \"2023-02-29\")",
                "The date value is invalid. Please check that the month/day is valid (e.g. 2023-02-29 is not a valid date; 2023 is not a leap year).",
                "Formato data non valido (valore: \"2023-02-29\")",
                "Il valore della data non è valido. Controllare che mese e giorno siano corretti (es. 2023-02-29 non è una data valida; il 2023 non è bisestile).");
    }

    // ---------- 403 / 404 ----------

    @Test
    void forbidden403() throws Exception {
        expect(() -> get("/api/t/forbidden"), 403, null,
                "您没有执行此操作的权限", null,
                "You do not have permission to perform this action.", null,
                "Non si dispone dell'autorizzazione per eseguire questa operazione.", null);
    }

    @Test
    void notFound404() throws Exception {
        expect(() -> get("/api/t/no-route"), 404, null,
                "请求的接口不存在", null,
                "The requested endpoint does not exist", null,
                "L'endpoint richiesto non esiste", null);
        expect(() -> get("/api/t/no-resource"), 404, null,
                "请求的资源不存在", null,
                "The requested resource does not exist", null,
                "La risorsa richiesta non esiste", null);
    }

    @Test
    void businessLayerFreeTextIsLeftAsWritten() throws Exception {
        // Out of scope by design: the text is whatever the business layer threw, in any language.
        for (String lang : new String[]{null, "en-US", "it-IT"}) {
            JsonNode body = call(() -> get("/api/t/business-404"), lang, 404);
            assertThat(body.path("message").asText()).as(String.valueOf(lang)).isEqualTo("批次不存在");
        }
    }

    // ---------- 409 optimistic lock / duplicate / FK ----------

    @Test
    void optimisticLock409() throws Exception {
        expect(() -> get("/api/t/lock"), 409, "OPTIMISTIC_LOCK_CONFLICT",
                "数据已被其他用户修改，请刷新后重试", "请刷新页面查看最新数据后再编辑",
                "The data was modified by another user. Please refresh and try again.",
                "Please refresh the page to see the latest data before editing.",
                "I dati sono stati modificati da un altro utente. Aggiornare la pagina e riprovare.",
                "Aggiornare la pagina per vedere i dati più recenti prima di modificare.");
    }

    @Test
    void lineScheduleOptimisticLock409() throws Exception {
        expect(() -> get("/api/t/lock-line"), 409, "OPTIMISTIC_LOCK_CONFLICT",
                "排程已被别人修改，请刷新后再改", "请刷新排程，看过别人的修改后再改",
                "The schedule was changed by someone else. Please refresh and try again.",
                "Please refresh the schedule and review the other changes before editing.",
                "Il programma è stato modificato da un altro utente. Aggiornare e riprovare.",
                "Aggiornare il programma e controllare le modifiche degli altri prima di modificare.");
    }

    @Test
    void duplicateSubmit409() throws Exception {
        expect(() -> post("/api/t/dup-pg"), 409, null,
                "数据已存在，请勿重复提交", "请检查「名称」是否已存在，或返回列表查看已存在记录",
                "The data already exists. Please do not submit it again.",
                "Please check whether the \"Name\" value already exists, or go back to the list to see the existing record.",
                "I dati esistono già. Non inviarli di nuovo.",
                "Controllare se il valore di «Nome» esiste già oppure tornare all'elenco per vedere il record esistente.");
        // Spring's DuplicateKeyException with an unsafe (SQL-bearing) message is replaced by the fixed text.
        expect(() -> post("/api/t/dup-key"), 409, null,
                "数据已存在，请勿重复提交", "请检查表单内容,或返回列表查看已存在记录",
                "The data already exists. Please do not submit it again.",
                "Please check the form, or go back to the list to see the existing record.",
                "I dati esistono già. Non inviarli di nuovo.",
                "Controllare il modulo oppure tornare all'elenco per vedere il record esistente.");
    }

    @Test
    void foreignKeyBlocksDelete409() throws Exception {
        expect(() -> delete("/api/t/fk"), 409, "FK_BLOCK",
                "无法删除: 该数据被「客户管理」引用，请先处理相关数据", "前往「客户管理」处理引用后再删除",
                "Cannot delete: this data is referenced by \"Customer management\". Please handle the related data first.",
                "Go to \"Customer management\", handle the references, then delete again.",
                "Impossibile eliminare: questi dati sono usati da «Gestione clienti». Gestire prima i dati collegati.",
                "Andare in «Gestione clienti», gestire i riferimenti ed eliminare di nuovo.");
    }

    // ---------- 500 sanitised ----------

    @Test
    void internalError500IsSanitisedInEveryLanguage() throws Exception {
        String secret = "jdbc:postgresql://localhost/prod password=hunter2";
        String[][] expectedPrefix = {
                {null, "系统处理异常，请稍后重试 (追踪码: "},
                {"en-US", "A system error occurred. Please try again later. (trace ID: "},
                {"it-IT", "Errore di sistema. Riprovare più tardi. (codice di tracciamento: "}};
        for (String[] e : expectedPrefix) {
            JsonNode body = call(() -> get("/api/t/boom"), e[0], 500);
            String message = body.path("message").asText();
            assertThat(message).as(String.valueOf(e[0])).startsWith(e[1]).endsWith(")");
            assertThat(message).doesNotContain("hunter2").doesNotContain("jdbc").doesNotContain("localhost");
            assertThat(body.toString()).doesNotContain(secret);
        }
    }

    // ---------- language selection ----------

    @Test
    void noLanguageHeaderIsChineseVerbatim() throws Exception {
        JsonNode body = call(() -> get("/api/t/forbidden"), null, 403);
        assertThat(body.path("message").asText()).isEqualTo("您没有执行此操作的权限");
    }

    @Test
    void italianResponsesContainNoChinese() throws Exception {
        String[][] routes = {{"GET", "/api/t/need"}, {"GET", "/api/t/forbidden"}, {"GET", "/api/t/no-route"},
                {"GET", "/api/t/no-resource"}, {"GET", "/api/t/lock"}, {"GET", "/api/t/lock-line"},
                {"GET", "/api/t/date"}, {"POST", "/api/t/dup-pg"}, {"POST", "/api/t/dup-key"},
                {"DELETE", "/api/t/fk"}, {"GET", "/api/t/boom"}};
        for (String[] r : routes) {
            for (String lang : new String[]{"it-IT", "en-US"}) {
                MockHttpServletRequestBuilder req = switch (r[0]) {
                    case "POST" -> post(r[1]);
                    case "DELETE" -> delete(r[1]);
                    default -> get(r[1]);
                };
                MvcResult result = mvc.perform(req.header(HttpHeaders.ACCEPT_LANGUAGE, lang)).andReturn();
                String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
                assertThat(CJK.matcher(body).find()).as(lang + " " + r[1] + " -> " + body).isFalse();
                assertThat(result.getResponse().getHeader(HttpHeaders.CONTENT_LANGUAGE)).isEqualTo(lang);
            }
        }
    }

    @Test
    void handlerOutsideAnyRequestKeepsTheChineseText() {
        assertThat(RequestLocaleContext.isBound()).isFalse();
        var body = new GlobalExceptionHandler().handleOptimisticLockException(
                new ObjectOptimisticLockingFailureException("x.Y", 1L));
        assertThat(body.getMessage()).isEqualTo("数据已被其他用户修改，请刷新后重试");
        assertThat(body.getActionHint()).isEqualTo("请刷新页面查看最新数据后再编辑");
    }

    @Test
    void structureIsIdenticalInAllLanguages() throws Exception {
        JsonNode zh = call(() -> get("/api/t/lock"), null, 409);
        for (String lang : new String[]{"en-US", "it-IT"}) {
            JsonNode other = call(() -> get("/api/t/lock"), lang, 409);
            for (String field : new String[]{"code", "success", "errorCode", "severity"}) {
                assertThat(other.path(field)).as(lang + " " + field).isEqualTo(zh.path(field));
            }
        }
    }

    // ---------- helpers ----------

    private void expect(Supplier<MockHttpServletRequestBuilder> request, int status, String errorCode,
                        String zhMessage, String zhHint, String enMessage, String enHint,
                        String itMessage, String itHint) throws Exception {
        String[][] cases = {{null, zhMessage, zhHint}, {"zh-CN", zhMessage, zhHint},
                {"en-US", enMessage, enHint}, {"it-IT", itMessage, itHint}};
        for (String[] c : cases) {
            JsonNode body = call(request, c[0], status);
            assertThat(body.path("message").asText()).as("message " + c[0]).isEqualTo(c[1]);
            if (c[2] != null) assertThat(body.path("actionHint").asText()).as("actionHint " + c[0]).isEqualTo(c[2]);
            if (errorCode != null) assertThat(body.path("errorCode").asText()).isEqualTo(errorCode);
            assertThat(body.path("success").asBoolean()).isFalse();
        }
    }

    private JsonNode call(Supplier<MockHttpServletRequestBuilder> request, String language, int status) throws Exception {
        MockHttpServletRequestBuilder fresh = request.get();
        MockHttpServletRequestBuilder req = language == null ? fresh : fresh.header(HttpHeaders.ACCEPT_LANGUAGE, language);
        MvcResult result = mvc.perform(req).andReturn();
        assertThat(result.getResponse().getStatus()).as("http status " + language).isEqualTo(status);
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    record Body(@NotNull Integer qty) {
    }

    @RestController
    @RequestMapping("/api/t")
    static class Probe {
        @PostMapping("/validate")
        String validate(@Valid @RequestBody Body body) {
            return "ok";
        }

        @GetMapping("/need")
        String need(@RequestParam String needed) {
            return needed;
        }

        @GetMapping("/forbidden")
        void forbidden() {
            throw new AccessDeniedException("policy detail that must not leak");
        }

        @GetMapping("/no-route")
        void noRoute() throws Exception {
            throw new org.springframework.web.servlet.NoHandlerFoundException("GET", "/api/t/x", new HttpHeaders());
        }

        @GetMapping("/no-resource")
        void noResource() throws Exception {
            throw new NoResourceFoundException(org.springframework.http.HttpMethod.GET, "/api/t/y");
        }

        @GetMapping("/business-404")
        void business404() {
            throw new ResourceNotFoundException("批次不存在");
        }

        @GetMapping("/lock")
        void lock() {
            throw new ObjectOptimisticLockingFailureException("com.example.Other", 1L);
        }

        @GetMapping("/lock-line")
        void lockLine() {
            throw new ObjectOptimisticLockingFailureException(LineSchedule.class.getName(), 1L);
        }

        @GetMapping("/date")
        void date() {
            java.time.LocalDate.parse("2023-02-29");
        }

        @PostMapping("/dup-pg")
        void dupPg() {
            throw new DataIntegrityViolationException(UNIQUE_PG);
        }

        @PostMapping("/dup-key")
        void dupKey() {
            throw new DuplicateKeyException("PreparedStatementCallback; SQL [insert into t] duplicate key");
        }

        @DeleteMapping("/fk")
        void fk() {
            throw new DataIntegrityViolationException(FK_DELETE_PG);
        }

        @GetMapping("/boom")
        void boom() {
            throw new NullPointerException("jdbc:postgresql://localhost/prod password=hunter2");
        }
    }
}
