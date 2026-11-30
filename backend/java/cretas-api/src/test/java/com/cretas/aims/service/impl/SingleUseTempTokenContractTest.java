package com.cretas.aims.service.impl;

import com.cretas.aims.service.TempTokenService.Grant;
import com.cretas.aims.service.TempTokenService.Purpose;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SingleUseTempTokenContractTest {

    private final InMemoryTempTokenServiceImpl tokens = new InMemoryTempTokenServiceImpl();
    private final Grant reset = Grant.passwordReset("13800138101", "F001", 7L, "fixture-fingerprint");

    @Test
    void otherPurposeSeesNothingAndDoesNotConsume() {
        String token = tokens.issue(reset, 30);
        assertThat(tokens.peek(token, Purpose.REGISTRATION)).isEmpty();
        assertThat(tokens.consume(token, Purpose.REGISTRATION)).isEmpty();
        assertThat(tokens.consume(token, Purpose.PASSWORD_RESET)).contains(reset);
    }

    @Test
    void expiredTokenIsRefused() {
        assertThat(tokens.peek(tokens.issue(reset, 30), Purpose.PASSWORD_RESET)).as("positive control").isPresent();
        String expired = tokens.issue(reset, -1);
        assertThat(tokens.peek(expired, Purpose.PASSWORD_RESET)).isEmpty();
        assertThat(tokens.consume(expired, Purpose.PASSWORD_RESET)).isEmpty();
    }

    @Test
    void concurrentConsumersShareOneSuccess() {
        for (int round = 0; round < 200; round++) {
            String token = tokens.issue(reset, 30);
            AtomicInteger won = new AtomicInteger();
            IntStream.range(0, 8).parallel().forEach(i ->
                    tokens.consume(token, Purpose.PASSWORD_RESET).ifPresent(grant -> won.incrementAndGet()));
            assertThat(won.get()).isEqualTo(1);
        }
    }

    @Test
    void resetMustNameAnAccountAndRegistrationMustNot() {
        assertThatThrownBy(() -> Grant.passwordReset("13800138101", "F001", null, "fixture-fingerprint"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Grant.passwordReset("13800138101", "F001", 7L, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Grant(Purpose.REGISTRATION, "13800138101", "F001", 7L, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
