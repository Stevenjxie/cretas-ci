package com.cretas.aims.security;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.cretas.aims.config.JwtAuthInterceptor;
import com.cretas.aims.annotation.RateLimit;
import com.cretas.aims.controller.MobileController;
import com.cretas.aims.controller.UserController;
import com.cretas.aims.exception.GlobalExceptionHandler;
import com.cretas.aims.filter.CorrelationIdFilter;
import com.cretas.aims.service.impl.UserServiceImpl;
import com.cretas.aims.entity.PlatformAdmin;
import com.cretas.aims.entity.User;
import com.cretas.aims.entity.Whitelist;
import com.cretas.aims.entity.enums.FactoryUserRole;
import com.cretas.aims.entity.enums.Status;
import com.cretas.aims.entity.enums.WhitelistStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.web.embedded.tomcat.TomcatWebServer;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.RowCallbackHandler;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = AccountSecurityTomcatSupport.Harness.class,
        properties = {
                "cretas.jwt.secret=embedded-tomcat-test-secret-0123456789-0123456789-0123456789",
                "cretas.auth.phone-registration-enabled=true",
                "spring.main.banner-mode=off"
        })
@DisplayName("Account registration, password recovery and session renewal")
class AccountSecurityEmbeddedTomcatContractTest extends AccountSecurityTomcatSupport {

    private static final String INVITED = "13800138101";
    private static final String SHARED = "13800138102";
    private static final String UNKNOWN = "13800138199";
    private static final DateTimeFormatter INVITATION_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Autowired private ServletWebServerApplicationContext serverContext;

    // ---------- registration ----------

    private enum Renewal {
        EXTEND, ROLELESS_UPDATE
    }

    @ParameterizedTest
    @EnumSource(Renewal.class)
    void hrCannotReopenInvitationsAtOrAboveItsRoleCeiling(Renewal renewal) {
        String hr = invitationAdministrator("hr_admin");
        assertInvitationCannotBeReopened(renewal, hr, FactoryUserRole.permission_admin, null);
        assertInvitationCannotBeReopened(renewal, hr, FactoryUserRole.factory_super_admin, null);
        assertInvitationCannotBeReopened(renewal, hr, FactoryUserRole.operator, "factory_admin");
    }

    @ParameterizedTest
    @EnumSource(Renewal.class)
    void authorizedInvitationRenewalRestoresEligibility(Renewal renewal) {
        String hr = invitationAdministrator("hr_admin");
        String boss = invitationAdministrator("factory_super_admin");
        assertInvitationCanBeReopened(renewal, hr, FactoryUserRole.operator, "包装线班长");
        assertInvitationCanBeReopened(renewal, boss, FactoryUserRole.factory_super_admin, "factory_admin");
    }

    @ParameterizedTest
    @EnumSource(Renewal.class)
    void previousHrTokenCannotRenewAnInvitationAfterTheCallerLosesWhitelistAccess(Renewal renewal) {
        User caller = account(100L, "F001", "hr", null, "hr_admin");
        Reply login = login("F001", "hr", PASSWORD);
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        caller.setRoleCode(FactoryUserRole.workshop_supervisor.name());
        assertThat(FactoryUserRole.workshop_supervisor.getLevel()).isLessThan(FactoryUserRole.operator.getLevel());

        assertInvitationCannotBeReopened(renewal, access(login), FactoryUserRole.operator, null);
    }

    @ParameterizedTest
    @EnumSource(Renewal.class)
    void renewalRequiresAnInvitationInTheRequestedFactory(Renewal renewal) {
        String hr = invitationAdministrator("hr_admin");
        var row = expiredInvitation("F002", FactoryUserRole.operator, null);

        Reply refused = renewInvitation(renewal, row, hr);

        assertThat(refused.status()).as(refused.raw()).isEqualTo(404);
        Mockito.verify(whitelistRepository, never()).save(any(Whitelist.class));
        assertThat(phaseOne(row.getPhoneNumber(), "F002").status()).isEqualTo(403);
    }

    @Test
    void rolelessExpiryUpdateAlsoChecksTheCeilingForAnActiveInvitation() {
        String hr = invitationAdministrator("hr_admin");
        var row = expiredInvitation("F001", FactoryUserRole.factory_super_admin, null);
        row.setStatus(WhitelistStatus.ACTIVE);
        LocalDateTime oldExpiry = row.getExpiresAt();

        Reply refused = send("PUT", "/F001/whitelist/" + row.getId(), hr,
                Map.of("expiresAt", INVITATION_DATE.format(LocalDateTime.now().plusDays(30))));

        assertThat(refused.status()).as(refused.raw()).isEqualTo(403);
        assertThat(refused.body().path("errorCode").asText()).isEqualTo("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN");
        Mockito.verify(whitelistRepository, never()).save(any(Whitelist.class));
        assertThat(row.getExpiresAt()).isEqualTo(oldExpiry);
        assertThat(phaseOne(row.getPhoneNumber(), "F001").status()).isEqualTo(403);
    }

    private String invitationAdministrator(String role) {
        account(100L + users.size(), "F001", role, null, role);
        Reply login = login("F001", role, PASSWORD);
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        return access(login);
    }

    private Whitelist expiredInvitation(String factoryId, FactoryUserRole role, String position) {
        int index = invitations.size() + 1;
        Whitelist row = invitation(factoryId, "1380013820" + index, role);
        row.setId(index);
        row.setPosition(position);
        row.setStatus(WhitelistStatus.EXPIRED);
        row.setExpiresAt(LocalDateTime.now().minusDays(1));
        when(whitelistRepository.findById(index)).thenReturn(java.util.Optional.of(row));
        when(whitelistRepository.save(any(Whitelist.class))).thenAnswer(call -> call.getArgument(0));
        return row;
    }

    private Reply renewInvitation(Renewal renewal, Whitelist row, String accessToken) {
        String path = "/F001/whitelist/" + row.getId();
        return switch (renewal) {
            case EXTEND -> send("PUT", path + "/extend?days=30", accessToken, null);
            case ROLELESS_UPDATE -> send("PUT", path, accessToken,
                    Map.of("status", "ACTIVE", "expiresAt", INVITATION_DATE.format(LocalDateTime.now().plusDays(30))));
        };
    }

    private void assertInvitationCannotBeReopened(Renewal renewal, String accessToken, FactoryUserRole role,
                                                   String position) {
        Whitelist row = expiredInvitation("F001", role, position);
        LocalDateTime oldExpiry = row.getExpiresAt();

        Reply refused = renewInvitation(renewal, row, accessToken);

        assertThat(refused.status()).as(refused.raw()).isEqualTo(403);
        assertThat(refused.body().path("errorCode").asText()).isEqualTo("FACTORY_ROLE_ASSIGNMENT_FORBIDDEN");
        Mockito.verify(whitelistRepository, never()).save(any(Whitelist.class));
        assertThat(row.getStatus()).isEqualTo(WhitelistStatus.EXPIRED);
        assertThat(row.getExpiresAt()).isEqualTo(oldExpiry);
        Reply registration = phaseOne(row.getPhoneNumber(), "F001");
        assertThat(registration.status()).as(registration.raw()).isEqualTo(403);
        assertThat(registration.data().hasNonNull("tempToken")).isFalse();
    }

    private void assertInvitationCanBeReopened(Renewal renewal, String accessToken, FactoryUserRole role,
                                               String position) {
        Whitelist row = expiredInvitation("F001", role, position);
        assertThat(phaseOne(row.getPhoneNumber(), "F001").status()).isEqualTo(403);
        clearInvocations(whitelistRepository);

        Reply restored = renewInvitation(renewal, row, accessToken);

        assertThat(restored.status()).as(restored.raw()).isEqualTo(200);
        Mockito.verify(whitelistRepository).save(row);
        assertThat(restored.data().path("status").asText()).isEqualTo("ACTIVE");
        assertThat(restored.data().path("role").asText()).isEqualTo(role.name());
        assertThat(phaseOne(row.getPhoneNumber(), "F001").status()).isEqualTo(200);
    }

    @Test
    @DisplayName("invitation flow still works and phase one tells an unverified caller neither name nor role")
    void invitedEmployeeRegistersAndPhaseOneIsSilent() {
        assertThat(serverContext.getWebServer())
                .as("INSTRUMENT DEAD: not the real servlet container").isInstanceOf(TomcatWebServer.class);
        invitation("F001", INVITED, FactoryUserRole.quality_inspector);

        Reply one = phaseOne(INVITED, null);
        assertThat(one.status()).isEqualTo(200);
        assertThat(one.raw()).doesNotContain("受邀员工甲", "quality_inspector", "质检", "isNewUser", "invited");

        Reply two = phaseTwo(one.data().path("tempToken").asText(), INVITED, "F001");
        assertThat(two.status()).as(two.raw()).isEqualTo(200);
        assertThat(two.data().path("role").asText()).isEqualTo("quality_inspector");
        assertThat(login("F001", INVITED, "New-Pass-456").status())
                .as("positive control: the new employee can sign in").isEqualTo(200);

        assertThat(phaseTwo(one.data().path("tempToken").asText(), INVITED, "F001").status())
                .as("the token is single use").isEqualTo(401);
    }

    @Test
    @DisplayName("every unusable phone gets the same answer")
    void unusablePhonesAreIndistinguishable() {
        invitation("F001", "13800138111", FactoryUserRole.operator).setExpiresAt(LocalDateTime.now().minusDays(1));
        invitation("F001", "13800138112", FactoryUserRole.operator).setStatus(WhitelistStatus.DISABLED);
        invitation("F001", "13800138113", FactoryUserRole.operator);
        account(1L, "F001", "13800138113", "13800138113", "operator");
        invitation("F001", "13800138114", FactoryUserRole.operator);
        invitation("F002", "13800138114", FactoryUserRole.operator);

        String unknown = phaseOne(UNKNOWN, null).observable();
        assertThat(unknown).startsWith("403 ");
        for (String phone : List.of("13800138111", "13800138112", "13800138113", "13800138114")) {
            assertThat(phaseOne(phone, null).observable()).as(phone).isEqualTo(unknown);
        }
        assertThat(phaseOne("13800138114", "F002").status())
                .as("positive control: naming the factory resolves a phone invited by two").isEqualTo(200);
    }

    @Test
    @DisplayName("a registration token cannot be moved to another factory")
    void registrationTokenIsBoundToItsFactory() {
        invitation("F001", INVITED, FactoryUserRole.operator);
        invitation("F002", INVITED, FactoryUserRole.factory_super_admin);
        String token = phaseOne(INVITED, "F001").data().path("tempToken").asText();

        assertThat(phaseTwo(token, INVITED, "F002").status()).isEqualTo(403);
        assertThat(users).isEmpty();

        assertThat(phaseTwo(token, INVITED, "F001").status()).as("positive control").isEqualTo(200);
        assertThat(users.values()).singleElement().satisfies(user -> {
            assertThat(user.getFactoryId()).isEqualTo("F001");
            assertThat(user.getRoleCode()).isEqualTo("operator");
        });
    }

    // ---------- password recovery ----------

    @Test
    @DisplayName("a registration token is not a password reset token, and the other way round")
    void tokensDoNotCrossPurposes() {
        User other = account(2L, "F002", "worker-f002", INVITED, "operator");
        String before = other.getPasswordHash();
        invitation("F001", INVITED, FactoryUserRole.operator);

        String registration = phaseOne(INVITED, "F001").data().path("tempToken").asText();
        assertThat(registration).as("INSTRUMENT DEAD: no registration token").startsWith("temp_");
        assertThat(forgot(INVITED, registration, "Taken-Over-1").status()).isEqualTo(401);
        assertThat(other.getPasswordHash()).isEqualTo(before);
        assertThat(login("F002", "worker-f002", PASSWORD).status()).isEqualTo(200);

        String reset = resetToken(INVITED, "F002");
        assertThat(phaseTwo(reset, INVITED, "F001").status()).isEqualTo(401);
        assertThat(users).hasSize(1);

        assertThat(phaseTwo(registration, INVITED, "F001").status())
                .as("positive control: the refused use did not burn the token's own purpose").isEqualTo(200);
        assertThat(forgot(INVITED, reset, "Own-Choice-1").status()).as("positive control").isEqualTo(200);
    }

    @Test
    @DisplayName("a reset changes one account in one factory, once, and signs its old sessions out")
    void resetTouchesOnlyTheBoundAccount() {
        User first = account(1L, "F001", "worker-f001", SHARED, "operator");
        User second = account(2L, "F002", "worker-f002", SHARED, "operator");
        String secondHash = second.getPasswordHash();
        Reply firstSession = login("F001", "worker-f001", PASSWORD);
        Reply secondSession = login("F002", "worker-f002", PASSWORD);

        String token = resetToken(SHARED, "F001");
        assertThat(forgot("13800138188", token, "Wrong-Phone-1").status()).isEqualTo(401);
        assertThat(forgot(SHARED, token, "New-Pass-456").status()).isEqualTo(200);

        assertThat(second.getPasswordHash()).isEqualTo(secondHash);
        assertThat(login("F001", "worker-f001", "New-Pass-456").status()).isEqualTo(200);
        assertThat(login("F001", "worker-f001", PASSWORD).status()).isEqualTo(401);
        assertThat(login("F002", "worker-f002", PASSWORD).status()).isEqualTo(200);
        assertThat(me(access(firstSession))).isEqualTo(401);
        assertThat(refresh(refreshOf(firstSession)).status()).isEqualTo(401);
        assertThat(me(access(secondSession))).as("the other factory's account stays signed in").isEqualTo(200);
        assertThat(refresh(refreshOf(secondSession)).status()).isEqualTo(200);

        String after = first.getPasswordHash();
        assertThat(forgot(SHARED, token, "Again-789").status()).as("single use").isEqualTo(401);
        assertThat(first.getPasswordHash()).isEqualTo(after);
    }

    @Test
    @DisplayName("a reset token dies with the binding it was issued for")
    void resetTokenFollowsTheAccount() {
        User moved = account(1L, "F001", "worker-f001", SHARED, "operator");
        String hash = moved.getPasswordHash();
        String token = resetToken(SHARED, null);
        moved.setFactoryId("F002");
        assertThat(forgot(SHARED, token, "New-Pass-456").status()).isEqualTo(401);

        User disabled = account(3L, "F001", "worker-3", "13800138103", "operator");
        String disabledHash = disabled.getPasswordHash();
        String second = resetToken("13800138103", null);
        disabled.setIsActive(false);
        assertThat(forgot("13800138103", second, "New-Pass-456").status()).isEqualTo(401);

        assertThat(moved.getPasswordHash()).isEqualTo(hash);
        assertThat(disabled.getPasswordHash()).isEqualTo(disabledHash);
    }

    @Test
    @DisplayName("recovery answers do not reveal whether a phone has an account")
    void recoveryDoesNotRevealAccounts() {
        account(1L, "F001", "worker-f001", INVITED, "operator");
        account(2L, "F001", "worker-a", SHARED, "operator");
        account(3L, "F002", "worker-b", SHARED, "operator");

        String registered = transcript(INVITED);
        assertThat(registered).contains("200 ", "401 ", "429 ");
        assertThat(transcript(UNKNOWN)).isEqualTo(registered);
        assertThat(transcript(SHARED)).as("two accounts, no factory named: nothing to bind to").isEqualTo(registered);

        assertThat(forgot(INVITED, "temp_x", "New-Pass-456").observable())
                .isEqualTo(forgot(UNKNOWN, "temp_x", "New-Pass-456").observable());
    }

    @Test
    @DisplayName("the correct code of a phone bound to several accounts is still refused")
    void ambiguousPhoneNeverVerifies() {
        account(2L, "F001", "worker-a", SHARED, "operator");
        account(3L, "F002", "worker-b", SHARED, "operator");
        assertThat(sendCode(SHARED, "password_reset", null).status()).isEqualTo(200);
        assertThat(verify(SHARED, codeFor(SHARED)).status()).isEqualTo(401);
    }

    @Test
    @DisplayName("a code sent for another purpose does not open password recovery, and a code works once")
    void codesAreBoundToTheirPurpose() {
        account(1L, "F001", "worker-f001", INVITED, "operator");
        assertThat(sendCode(INVITED, "phone_verify", null).status()).isEqualTo(200);
        assertThat(verify(INVITED, codeFor(INVITED)).status()).isEqualTo(409);

        account(2L, "F001", "worker-f002", SHARED, "operator");
        sendCode(SHARED, "password_reset", null);
        String code = codeFor(SHARED);
        assertThat(verify(SHARED, code).status()).as("positive control").isEqualTo(200);
        assertThat(verify(SHARED, code).status()).isEqualTo(409);
        assertThat(sendCode(SHARED, "anything", null).status()).isEqualTo(400);
    }

    @Test
    @DisplayName("every anonymous account endpoint is rate limited per address")
    void anonymousAccountEndpointsAreRateLimited() {
        for (String name : List.of("sendVerificationCode", "verifyResetCode", "forgotPassword",
                "registerPhaseOne", "registerPhaseTwo")) {
            Method method = Arrays.stream(MobileController.class.getDeclaredMethods())
                    .filter(candidate -> candidate.getName().equals(name)).findFirst().orElseThrow();
            assertThat(method.getAnnotation(RateLimit.class)).as(name).isNotNull();
        }
    }

    // ---------- session renewal ----------

    @Test
    @DisplayName("a disabled platform administrator cannot renew")
    void disabledPlatformAdminCannotRefresh() {
        PlatformAdmin admin = platformAdmin(5L, "platform-probe");
        Reply session = login(null, "platform-probe", PASSWORD);
        assertThat(session.status()).as(session.raw()).isEqualTo(200);
        assertThat(refresh(refreshOf(session)).status()).as("positive control: active").isEqualTo(200);

        admin.setStatus(Status.inactive);
        Reply refused = refresh(refreshOf(session));
        assertThat(refused.status()).isEqualTo(403);
        assertThat(refused.raw()).doesNotContain("\"token\":\"");
    }

    @Test
    @DisplayName("only a refresh token renews, and a refresh token opens nothing else")
    void tokenTypesAreNotInterchangeable() {
        account(7L, "F001", "worker-f001", INVITED, "operator");
        platformAdmin(7L, "platform-probe");
        Reply factory = login("F001", "worker-f001", PASSWORD);
        Reply platform = login(null, "platform-probe", PASSWORD);

        for (Reply session : List.of(factory, platform)) {
            Reply refused = refresh(access(session));
            assertThat(refused.status()).isEqualTo(401);
            assertThat(refused.raw()).doesNotContain("\"token\":\"");
            assertThat(me(refreshOf(session))).isEqualTo(401);
            assertThat(refresh(refreshOf(session)).status()).as("positive control").isEqualTo(200);
        }
        assertThat(me(access(factory))).as("positive control").isEqualTo(200);
        assertThat(me(refresh(refreshOf(factory)).data().path("token").asText())).as("renewed token works").isEqualTo(200);
        assertThat(refresh(jwtUtil.generateRefreshToken("7")).status())
                .as("a long-lived token that cannot prove which password it belongs to").isEqualTo(401);
    }

    @Test
    @DisplayName("changing a password signs out every mobile session of that account and of no other")
    void changePasswordSignsMobileSessionsOut() {
        account(1L, "F001", "worker-f001", null, "operator");
        account(2L, "F002", "worker-f002", null, "operator");
        Reply phoneA = login("F001", "worker-f001", PASSWORD);
        Reply phoneB = login("F001", "worker-f001", PASSWORD);
        Reply other = login("F002", "worker-f002", PASSWORD);
        assertThat(me(access(phoneB))).as("positive control").isEqualTo(200);

        assertThat(post("/auth/change-password?oldPassword=" + query("not-it") + "&newPassword=" + query("New-Pass-456"),
                access(phoneA), null).status()).isEqualTo(401);
        assertThat(me(access(phoneB))).as("a refused change signs nobody out").isEqualTo(200);

        Reply changed = post("/auth/change-password?oldPassword=" + query(PASSWORD) + "&newPassword=" + query("New-Pass-456"),
                access(phoneA), null);
        assertThat(changed.status()).as(changed.raw()).isEqualTo(200);

        for (Reply session : List.of(phoneA, phoneB)) {
            assertThat(me(access(session))).isEqualTo(401);
            assertThat(refresh(refreshOf(session)).status()).isEqualTo(401);
        }
        assertThat(me(access(other))).isEqualTo(200);
        assertThat(refresh(refreshOf(other)).status()).isEqualTo(200);

        Reply again = login("F001", "worker-f001", "New-Pass-456");
        assertThat(again.status()).isEqualTo(200);
        assertThat(me(access(again))).isEqualTo(200);
        assertThat(refresh(refreshOf(again)).status()).isEqualTo(200);
    }

    @Test
    @DisplayName("an administrator's reset signs the target out, not the administrator")
    void adminResetSignsTargetOut() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(2L, "F001", "worker", null, "operator");
        Reply boss = login("F001", "boss", PASSWORD);
        Reply worker = login("F001", "worker", PASSWORD);

        Reply reset = post("/auth/reset-password?factoryId=F001&username=worker&newPassword=" + query("New-Pass-456"),
                access(boss), null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(200);

        assertThat(me(access(worker))).isEqualTo(401);
        assertThat(refresh(refreshOf(worker)).status()).isEqualTo(401);
        assertThat(me(access(boss))).isEqualTo(200);
        assertThat(login("F001", "worker", "New-Pass-456").status()).isEqualTo(200);
    }

    @Test
    void hrCannotResetAHigherRankedAccountPassword() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(2L, "F001", "hr", null, "hr_admin");
        Reply caller = login("F001", "hr", PASSWORD);
        Reply reset = post("/auth/reset-password?factoryId=F001&username=boss&newPassword=" + query("New-Pass-456"),
                access(caller), null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(403);
        assertThat(reset.body().path("errorCode").asText()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN");
        assertThat(login("F001", "boss", PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void hrCannotResetASameRankedPermissionAdminPassword() {
        account(1L, "F001", "permission-account", null, "permission_admin");
        account(2L, "F001", "hr", null, "hr_admin");
        Reply caller = login("F001", "hr", PASSWORD);
        assertThat(caller.status()).isEqualTo(200);
        org.mockito.Mockito.clearInvocations(userRepository);

        Reply reset = post("/auth/reset-password?factoryId=F001&username=permission-account&newPassword="
                + query("New-Pass-456"), access(caller), null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(403);
        assertThat(reset.body().path("errorCode").asText()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN");
        org.mockito.Mockito.verify(userRepository, org.mockito.Mockito.never()).save(org.mockito.ArgumentMatchers.any());
        assertThat(login("F001", "permission-account", PASSWORD).status()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission_admin", "factory_super_admin"})
    void hrCannotChangeEmployeeCodesOfSameOrHigherRanks(String targetRole) {
        var target = account(1L, "F001", "managed-user", null, targetRole);
        target.setEmployeeCode("041");
        account(2L, "F001", "hr", null, "hr_admin");
        String hr = access(login("F001", "hr", PASSWORD));
        clearInvocations(userRepository);

        Reply refused = send("PUT", "/F001/users/1/employee-code?employeeCode=042", hr, null);

        assertThat(refused.status()).as(refused.raw()).isEqualTo(403);
        assertThat(refused.body().path("errorCode").asText()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN");
        Mockito.verify(userRepository, never()).save(any(User.class));
        Reply readBack = send("GET", "/F001/users/1", hr, null);
        assertThat(readBack.status()).as(readBack.raw()).isEqualTo(200);
        assertThat(readBack.data().path("employeeCode").asText()).isEqualTo("041");
    }

    @Test
    void previousHrTokenCannotResetPasswordAfterTheCallerLosesResetAccess() {
        User caller = account(100L, "F001", "hr", null, "hr_admin");
        User target = account(101L, "F001", "worker", null, "operator");
        Reply login = login("F001", "hr", PASSWORD);
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        caller.setRoleCode(FactoryUserRole.workshop_supervisor.name());
        clearInvocations(userRepository);

        Reply refused = post("/auth/reset-password?factoryId=F001&username=worker&newPassword="
                + query("New-Pass-456"), access(login), null);

        assertThat(refused.status()).as(refused.raw()).isEqualTo(403);
        Mockito.verify(userRepository, never()).save(any(User.class));
        assertThat(passwordEncoder.matches(PASSWORD, target.getPasswordHash())).isTrue();
    }

    @Test
    void hrCanChangeAndReadBackALowerRankedEmployeeCode() {
        var target = account(1L, "F001", "managed-user", null, "operator");
        target.setEmployeeCode("041");
        account(2L, "F001", "hr", null, "hr_admin");
        String hr = access(login("F001", "hr", PASSWORD));

        Reply updated = send("PUT", "/F001/users/1/employee-code?employeeCode=042", hr, null);

        assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
        var writes = inOrder(jdbcTemplate, userRepository);
        writes.verify(jdbcTemplate).query(contains("pg_advisory_xact_lock(hashtextextended('user-reporting:'"),
                any(RowCallbackHandler.class), eq("F001"));
        writes.verify(userRepository).findById(1L);
        writes.verify(userRepository).save(target);
        Reply readBack = send("GET", "/F001/users/1", hr, null);
        assertThat(readBack.status()).as(readBack.raw()).isEqualTo(200);
        assertThat(readBack.data().path("employeeCode").asText()).isEqualTo("042");
    }

    @Test
    void genericRoleDemotionLetsHrEditDepartmentAndResetPassword() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(2L, "F001", "hr", null, "hr_admin");
        account(3L, "F001", "managed-user", null, "permission_admin").setPosition("permission_admin");
        String boss = access(login("F001", "boss", PASSWORD));
        String hr = access(login("F001", "hr", PASSWORD));
        String path = "/F001/users/3";
        String newPassword = "New-Pass-456";

        Reply demoted = send("PUT", path, boss, Map.of("roleCode", "operator"));
        assertThat(demoted.status()).as(demoted.raw()).isEqualTo(200);
        Reply readBack = send("GET", path, boss, null);
        assertThat(readBack.status()).as(readBack.raw()).isEqualTo(200);
        assertThat(readBack.data().path("roleCode").asText()).isEqualTo("operator");
        assertThat(readBack.data().path("position").asText()).isEqualTo("operator");

        Reply edited = send("PUT", path, hr, Map.of("department", "包装车间"));
        assertThat(edited.status()).as(edited.raw()).isEqualTo(200);
        assertThat(send("GET", path, hr, null).data().path("departmentCode").asText()).isEqualTo("包装车间");
        Reply reset = post("/auth/reset-password?factoryId=F001&username=managed-user&newPassword="
                + query(newPassword), hr, null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(200);
        assertThat(login("F001", "managed-user", newPassword).status()).isEqualTo(200);
        assertThat(login("F001", "managed-user", PASSWORD).status()).isEqualTo(401);
    }

    @ParameterizedTest
    @ValueSource(strings = {"permission_admin", "包装线班长"})
    void bothRoleChangeEndpointsPreserveJobTitlesAndSyncRolePositions(String position) {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(2L, "F001", "generic-target", null, "permission_admin").setPosition(position);
        account(3L, "F001", "dedicated-target", null, "permission_admin").setPosition(position);
        String boss = access(login("F001", "boss", PASSWORD));
        String expectedPosition = "permission_admin".equals(position) ? "operator" : position;

        Reply generic = send("PUT", "/F001/users/2", boss, Map.of("roleCode", "operator"));
        Reply dedicated = send("PUT", "/F001/users/3/role?newRole=operator", boss, null);
        assertThat(generic.status()).as(generic.raw()).isEqualTo(200);
        assertThat(dedicated.status()).as(dedicated.raw()).isEqualTo(200);
        for (String path : List.of("/F001/users/2", "/F001/users/3")) {
            Reply readBack = send("GET", path, boss, null);
            assertThat(readBack.status()).as(readBack.raw()).isEqualTo(200);
            assertThat(readBack.data().path("roleCode").asText()).isEqualTo("operator");
            assertThat(readBack.data().path("position").asText()).isEqualTo(expectedPosition);
        }
    }

    @Test
    void openRegistrationAllowsAuthorizedInvitationImport() {
        account(1L, "F001", "invite-admin", null, "factory_super_admin");
        Reply session = login("F001", "invite-admin", PASSWORD);
        assertThat(session.status()).isEqualTo(200);

        Reply imported = importInvitations(access(session), "手机号,姓名,部门,职位\n13800138121,样例员工,质检,质检员");

        assertThat(imported.status()).as(imported.raw()).isEqualTo(200);
        assertThat(imported.data().path("successCount").asInt()).isEqualTo(1);
        org.mockito.Mockito.verify(whitelistRepository).save(org.mockito.ArgumentMatchers.argThat(
                row -> row.getFactoryId().equals("F001") && row.getPhoneNumber().equals("13800138121")
                        && row.getAddedBy().equals(1L)));
    }

    @Test
    void ordinaryLoginUpdatesLastLoginWithoutSavingTheUser() {
        account(7L, "F001", "login-time-user", null, "operator");
        Reply loggedIn = login("F001", "login-time-user", PASSWORD);

        assertThat(loggedIn.status()).isEqualTo(200);
        assertThat(loggedIn.data().path("lastLoginTime").asText()).isNotBlank();
        org.mockito.Mockito.verify(userRepository).updateLastLogin(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.any(java.time.LocalDateTime.class));
        org.mockito.Mockito.verify(userRepository, org.mockito.Mockito.never())
                .save(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void authenticatedRequestsLogUserIdWithoutThePhoneBasedUsername() {
        account(7L, "F001", INVITED, INVITED, "operator");
        Reply session = login("F001", INVITED, PASSWORD);
        assertThat(session.status()).isEqualTo(200);
        Logger log = (Logger) LoggerFactory.getLogger(JwtAuthInterceptor.class);
        Level previous = log.getLevel();
        var captured = new ListAppender<ILoggingEvent>();
        captured.start();
        log.addAppender(captured);
        log.setLevel(Level.DEBUG);
        try {
            assertThat(me(access(session))).isEqualTo(200);
            assertThat(captured.list).extracting(ILoggingEvent::getFormattedMessage)
                    .anyMatch(message -> message.contains("userId: 7"))
                    .noneMatch(message -> message.contains(INVITED));
        } finally {
            log.setLevel(previous);
            log.detachAppender(captured);
            captured.stop();
        }
    }

    @Test
    void hrCannotManageAnAccountProtectedByItsHistoricalPosition() {
        account(1L, "F001", "legacy-admin", null, "operator").setPosition("factory_admin");
        account(2L, "F001", "hr", null, "hr_admin");
        String hr = access(login("F001", "hr", PASSWORD));
        clearInvocations(userRepository);

        Reply refused = send("PUT", "/F001/users/1", hr, Map.of("department", "包装车间"));

        assertThat(refused.status()).as(refused.raw()).isEqualTo(403);
        assertThat(refused.body().path("errorCode").asText()).isEqualTo("FACTORY_USER_MANAGEMENT_FORBIDDEN");
        Mockito.verify(userRepository, never()).save(any(User.class));
    }

    @Test
    void dedicatedRoleEndpointCanRepairAnAlreadyDemotedAccount() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(2L, "F001", "legacy-admin", null, "operator").setPosition("permission_admin");
        String boss = access(login("F001", "boss", PASSWORD));

        Reply repaired = send("PUT", "/F001/users/2/role?newRole=operator", boss, null);

        assertThat(repaired.status()).as(repaired.raw()).isEqualTo(200);
        Reply readBack = send("GET", "/F001/users/2", boss, null);
        assertThat(readBack.status()).as(readBack.raw()).isEqualTo(200);
        assertThat(readBack.data().path("roleCode").asText()).isEqualTo("operator");
        assertThat(readBack.data().path("position").asText()).isEqualTo("operator");
    }

    @Test
    void refreshUsesJsonAndNeverLogsTheSyntheticCredential() throws Exception {
        account(7L, "F001", INVITED, INVITED, "operator");
        Reply session = login("F001", INVITED, PASSWORD);
        assertThat(session.status()).isEqualTo(200);
        String fixtureToken = refreshOf(session);
        assertThat(fixtureToken).isNotBlank();

        try (var audit = new LogProbe(CorrelationIdFilter.class);
             var errors = new LogProbe(GlobalExceptionHandler.class)) {
            Reply rejected = post("/auth/refresh?refreshToken=" + query(fixtureToken), null, null);
            assertThat(rejected.status()).isEqualTo(401);
            assertSafeLog(audit.next("route=/api/mobile/auth/refresh"), "status=401", INVITED, fixtureToken);
            assertSafeLog(errors.next("业务异常"), "code=401", INVITED, fixtureToken);

            Reply renewed = refresh(fixtureToken);
            assertThat(renewed.status()).isEqualTo(200);
            assertThat(renewed.data().path("token").asText()).isNotBlank();
            assertSafeLog(audit.next("route=/api/mobile/auth/refresh"), "status=200", INVITED, fixtureToken);
        }
    }

    @Test
    void actualUserCreationAndFailureLogOnlyNonSensitiveDetails() throws Exception {
        account(7L, "F001", INVITED, INVITED, "factory_super_admin");
        Reply admin = login("F001", INVITED, PASSWORD);
        assertThat(admin.status()).isEqualTo(200);
        String newLogin = "13800138168";
        String fixturePassword = "Sample-Account-Pass1";
        Map<String, ?> create = Map.of("username", newLogin, "phone", newLogin, "fullName", "员工样例",
                "password", fixturePassword, "roleCode", "operator");
        try (var audit = new LogProbe(CorrelationIdFilter.class);
             var controller = new LogProbe(UserController.class);
             var service = new LogProbe(UserServiceImpl.class);
             var errors = new LogProbe(GlobalExceptionHandler.class)) {
            Reply created = post("/F001/users", access(admin), create);
            assertThat(created.status()).isEqualTo(200);
            String[] secrets = { INVITED, newLogin, "13800138169", "13800138170", fixturePassword, access(admin) };
            assertSafeLog(audit.next("route=/api/mobile/F001/users"), "userId=7", secrets);
            assertSafeLog(controller.next("创建用户"), "factoryId=F001", secrets);
            assertSafeLog(service.next("创建用户成功"), "userId=", secrets);

            doThrow(new RuntimeException("fixture " + newLogin + " " + fixturePassword))
                    .when(userRepository).save(any(User.class));
            Reply refused = post("/F001/users", access(admin), Map.of("username", "13800138169",
                    "fullName", "另一样例", "password", fixturePassword, "roleCode", "operator"));
            assertThat(refused.status()).isEqualTo(500);
            assertSafeLog(audit.next("route=/api/mobile/F001/users"), "status=500", secrets);
            ILoggingEvent failure = errors.next("运行时异常");
            assertSafeLog(failure, "RuntimeException", secrets);
            assertThat(failure.getThrowableProxy()).isNull();

            doThrow(new org.springframework.transaction.TransactionSystemException("fixture " + fixturePassword))
                    .when(userRepository).save(any(User.class));
            Reply rollback = post("/F001/users", access(admin), Map.of("username", "13800138170",
                    "fullName", "事务样例", "password", fixturePassword, "roleCode", "operator"));
            assertThat(rollback.status()).isEqualTo(409);
            assertSafeLog(audit.next("route=/api/mobile/F001/users"), "status=409", secrets);
            ILoggingEvent transaction = errors.next("事务回滚");
            assertSafeLog(transaction, "[REDACTED]", secrets);
            assertThat(transaction.getThrowableProxy()).isNull();

            var persisted = org.mockito.ArgumentCaptor.forClass(com.cretas.aims.entity.datacenter.OperationLog.class);
            org.mockito.Mockito.verify(operationLogService, times(3)).record(persisted.capture());
            assertThat(persisted.getAllValues()).allSatisfy(event -> {
                assertThat(event.getUserId()).isEqualTo(7L);
                assertThat(event.getUsername()).contains("****").doesNotContain(secrets);
                assertThat(String.valueOf(event.getErrorMessage())).doesNotContain(secrets);
            });
        }
    }

    private static void assertSafeLog(ILoggingEvent event, String required, String... secrets) {
        assertThat(event.getFormattedMessage()).contains(required).doesNotContain(secrets);
    }

    private static final class LogProbe extends ch.qos.logback.core.AppenderBase<ILoggingEvent> implements AutoCloseable {
        private final LinkedBlockingQueue<ILoggingEvent> events = new LinkedBlockingQueue<>();
        private final Logger logger;

        LogProbe(Class<?> type) {
            logger = (Logger) LoggerFactory.getLogger(type);
            start();
            logger.addAppender(this);
        }

        @Override
        protected void append(ILoggingEvent event) {
            event.prepareForDeferredProcessing();
            events.add(event);
        }

        ILoggingEvent next(String marker) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                ILoggingEvent event = events.poll(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (event != null && event.getFormattedMessage().contains(marker)) return event;
            }
            throw new AssertionError("Missing log event for " + marker);
        }

        @Override
        public void close() {
            logger.detachAppender(this);
            stop();
        }
    }

    @Test
    void recoveryGrantExpiresAfterAnAuthenticatedPasswordChange() {
        account(7L, "F001", "worker", INVITED, "operator");
        Reply session = login("F001", "worker", PASSWORD);
        assertThat(session.status()).isEqualTo(200);
        String grant = resetToken(INVITED, "F001");
        String newPassword = "Updated-Pass-456";
        Reply changed = post("/auth/change-password?oldPassword=" + query(PASSWORD)
                + "&newPassword=" + query(newPassword), access(session), null);
        assertThat(changed.status()).as(changed.raw()).isEqualTo(200);

        Reply expired = forgot(INVITED, grant, "Another-Pass-789");

        assertThat(expired.status()).as(expired.raw()).isEqualTo(401);
        // The stale grant is refused before any recovery write, independent of the SQL predicate.
        Mockito.verify(userRepository, never()).updatePasswordAfterRecovery(any(), any(), any(), any(), any(), any());
        assertThat(login("F001", "worker", newPassword).status()).isEqualTo(200);
    }

    @Test
    void recoveryGrantExpiresAfterAnAuthorizedPhoneChange() {
        account(1L, "F001", "boss", null, "factory_super_admin");
        account(7L, "F001", "worker", INVITED, "operator");
        String grant = resetToken(INVITED, "F001");
        Reply boss = login("F001", "boss", PASSWORD);
        assertThat(boss.status()).isEqualTo(200);
        Reply profile = send("PUT", "/F001/users/7", access(boss), Map.of("phone", "13800138145"));
        assertThat(profile.status()).as(profile.raw()).isEqualTo(200);
        assertThat(users.get(7L).getPhone()).isEqualTo("13800138145");

        Reply expired = forgot(INVITED, grant, "Updated-Pass-456");

        assertThat(expired.status()).as(expired.raw()).isEqualTo(401);
        // The grant bound to the old phone is refused before any recovery write, independent of the SQL predicate.
        Mockito.verify(userRepository, never()).updatePasswordAfterRecovery(any(), any(), any(), any(), any(), any());
        assertThat(login("F001", "worker", PASSWORD).status()).isEqualTo(200);
    }

    @Test
    void platformPasswordRotationInvalidatesTheExistingRefreshToken() {
        var admin = platformAdmin(29L, "platform-rotation");
        Reply beforeRotation = login(null, "platform-rotation", PASSWORD);
        assertThat(beforeRotation.status()).isEqualTo(200);
        assertThat(refresh(refreshOf(beforeRotation)).status()).isEqualTo(200);

        admin.setPasswordHash(passwordEncoder.encode("Updated-Pass-456"));

        assertThat(refresh(refreshOf(beforeRotation)).status()).isEqualTo(401);
        Reply afterRotation = login(null, "platform-rotation", "Updated-Pass-456");
        assertThat(afterRotation.status()).isEqualTo(200);
        assertThat(refresh(refreshOf(afterRotation)).status()).isEqualTo(200);
    }

    @Test
    void platformResetInvalidatesTheFactoryEmployeeRefreshToken() {
        platformAdmin(29L, "platform-operator");
        account(7L, "F001", "worker", null, "operator");
        Reply operator = login(null, "platform-operator", PASSWORD);
        Reply employee = login("F001", "worker", PASSWORD);
        assertThat(operator.status()).isEqualTo(200);
        assertThat(employee.status()).isEqualTo(200);
        assertThat(refresh(refreshOf(employee)).status()).isEqualTo(200);

        Reply reset = post("/auth/reset-password?factoryId=F001&username=worker"
                + "&newPassword=" + query("Updated-Pass-456"), access(operator), null);
        assertThat(reset.status()).as(reset.raw()).isEqualTo(200);

        assertThat(refresh(refreshOf(employee)).status()).isEqualTo(401);
        assertThat(refresh(refreshOf(operator)).status()).isEqualTo(200);
        Reply changed = login("F001", "worker", "Updated-Pass-456");
        assertThat(changed.status()).isEqualTo(200);
        assertThat(refresh(refreshOf(changed)).status()).isEqualTo(200);
    }

    // ---------- helpers ----------

    private Reply phaseOne(String phone, String factoryId) {
        return post("/auth/register-phase-one", null, factoryId == null
                ? Map.of("phoneNumber", phone) : Map.of("phoneNumber", phone, "factoryId", factoryId));
    }

    private Reply phaseTwo(String token, String phone, String factoryId) {
        return post("/auth/register-phase-two", null, Map.of("tempToken", token, "username", phone,
                "password", "New-Pass-456", "realName", "自填姓名", "factoryId", factoryId));
    }

    private Reply sendCode(String phone, String type, String factoryId) {
        return post("/auth/send-verification-code", null, factoryId == null
                ? Map.of("phoneNumber", phone, "verificationType", type)
                : Map.of("phoneNumber", phone, "verificationType", type, "factoryId", factoryId));
    }

    private Reply verify(String phone, String code) {
        return post("/auth/verify-reset-code", null, Map.of("phoneNumber", phone, "verificationCode", code));
    }

    private Reply forgot(String phone, String token, String password) {
        return post("/auth/forgot-password", null,
                Map.of("phoneNumber", phone, "resetToken", token, "newPassword", password));
    }

    private String resetToken(String phone, String factoryId) {
        assertThat(sendCode(phone, "password_reset", factoryId).status()).isEqualTo(200);
        Reply verified = verify(phone, codeFor(phone));
        assertThat(verified.status()).as(verified.raw()).isEqualTo(200);
        return verified.data().path("resetToken").asText();
    }

    /** One caller's whole view: request, repeat request, wrong codes until refused. */
    private String transcript(String phone) {
        StringBuilder seen = new StringBuilder();
        seen.append(sendCode(phone, "password_reset", null).observable()).append('\n');
        seen.append(sendCode(phone, "password_reset", null).observable()
                .replaceAll("\"retryAfter\":\\d+", "\"retryAfter\":_")).append('\n');
        String wrong = "000000".equals(codeFor(phone)) ? "000001" : "000000";
        for (int attempt = 0; attempt < 5; attempt++) {
            seen.append(verify(phone, wrong).observable()).append('\n');
        }
        return seen.toString();
    }

    private static String access(Reply login) {
        return login.data().path("token").asText();
    }

    private static String refreshOf(Reply login) {
        return login.data().path("refreshToken").asText();
    }
}
