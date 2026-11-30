package com.cretas.aims.security;

import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.service.TempTokenService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.PropertiesLoaderUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** Nothing here opens phone registration: the shared configuration and the code default must keep it closed. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AccountSecurityTomcatSupport.Harness.class,
        properties = {
                "cretas.jwt.secret=embedded-tomcat-test-secret-0123456789-0123456789-0123456789",
                "spring.main.banner-mode=off"
        })
@DisplayName("Phone self-registration is closed unless a deployment opens it")
class PhoneRegistrationSwitchEmbeddedTomcatContractTest extends AccountSecurityTomcatSupport {

    @Autowired private TempTokenService tokens;

    @Test
    void closedRegistrationRejectsAuthorizedInvitationImport() {
        account(1L, "F001", "invite-admin", null, "factory_super_admin");
        Reply login = login("F001", "invite-admin", PASSWORD);
        assertThat(login.status()).isEqualTo(200);

        Reply imported = importInvitations(login.data().path("token").asText(),
                "手机号,姓名,部门,职位\n13800138121,样例员工,质检,质检员");

        assertThat(imported.status()).as(imported.raw()).isEqualTo(409);
        assertThat(imported.raw()).contains("PHONE_REGISTRATION_CLOSED");
        verify(whitelistRepository, never()).save(any());
    }

    @Test
    void closedRegistrationRejectsAuthorizedBatchInvitation() {
        account(1L, "F001", "invite-admin", null, "factory_super_admin");
        Reply login = login("F001", "invite-admin", PASSWORD);
        assertThat(login.status()).isEqualTo(200);

        Reply added = send("POST", "/F001/whitelist/batch", login.data().path("token").asText(),
                Map.of("entries", java.util.List.of(Map.of("phoneNumber", "13800138122", "name", "样例员工"))));

        assertThat(added.status()).as(added.raw()).isEqualTo(409);
        assertThat(added.raw()).contains("PHONE_REGISTRATION_CLOSED");
        verify(whitelistRepository, never()).save(any());
        verify(whitelistRepository, never()).saveAll(any());
    }

    @Test
    void bothPhasesAreClosedAndAnswerEveryPhoneAlike() {
        invitation("F001", "13800138101", FactoryUserRole.factory_super_admin);
        Reply invited = post("/auth/register-phase-one", null, Map.of("phoneNumber", "13800138101"));
        Reply unknown = post("/auth/register-phase-one", null, Map.of("phoneNumber", "13800138199"));
        assertThat(invited.status()).isEqualTo(403);
        assertThat(invited.observable()).isEqualTo(unknown.observable());
        assertThat(invited.raw()).contains("账号由工厂管理员直接创建", "已收到邀请", "PHONE_REGISTRATION_CLOSED");

        String token = tokens.issue(TempTokenService.Grant.registration("13800138101", "F001"), 30);
        assertThat(post("/auth/register-phase-two", null, Map.of("tempToken", token, "username", "13800138101",
                "password", "New-Pass-456", "realName", "自填姓名", "factoryId", "F001")).status()).isEqualTo(403);
        assertThat(users).isEmpty();
    }

    @Test
    void administratorCreatedAccountSignsInWhileRegistrationIsClosed() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        String boss = login("F001", "boss", PASSWORD).data().path("token").asText();
        Reply created = send("POST", "/F001/users", boss, Map.of("username", "worker", "fullName", "新员工",
                "password", PASSWORD, "phone", "13800138120", "roleCode", "operator", "isActive", true));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(users).as("INSTRUMENT DEAD: the account was not created through the endpoint").hasSize(2);
        Reply session = login("F001", "worker", PASSWORD);
        assertThat(session.status()).isEqualTo(200);
        assertThat(me(session.data().path("token").asText())).isEqualTo(200);
        assertThat(refresh(session.data().path("refreshToken").asText()).status()).isEqualTo(200);
    }

    @Test
    void hrCreatesTheAccountAndTheFactoryAdministratorResetsItsInitialPassword() {
        account(1L, "F001", "factory-boss", null, "factory_super_admin");
        account(2L, "F001", "hr-supervisor", null, "hr_admin");
        Reply hr = login("F001", "hr-supervisor", PASSWORD);
        Reply boss = login("F001", "factory-boss", PASSWORD);
        assertThat(hr.status()).isEqualTo(200);
        assertThat(boss.status()).isEqualTo(200);
        Reply created = post("/F001/users", hr.data().path("token").asText(),
                Map.of("username", "created_employee", "fullName", "新员工", "password", PASSWORD,
                        "roleCode", "operator", "isActive", true));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);

        String resetPassword = "Temporary-Pass-456";
        Reply reset = post("/auth/reset-password?factoryId=F001&username=created_employee"
                + "&newPassword=" + query(resetPassword), boss.data().path("token").asText(), null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(200);
        assertThat(login("F001", "created_employee", resetPassword).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("closed in the shared configuration; no profile, slot or test environment says otherwise")
    void everyProfileSharesTheClosedDefault() throws Exception {
        String key = "cretas.auth.phone-registration-enabled";
        assertThat(PropertiesLoaderUtils.loadProperties(new ClassPathResource("application.properties")))
                .containsEntry(key, "${CRETAS_PHONE_REGISTRATION_ENABLED:false}");
        for (String profile : List.of("pg-prod", "pg", "prod")) {
            assertThat(PropertiesLoaderUtils.loadProperties(
                    new ClassPathResource("application-" + profile + ".properties"))).doesNotContainKey(key);
        }
    }
}
