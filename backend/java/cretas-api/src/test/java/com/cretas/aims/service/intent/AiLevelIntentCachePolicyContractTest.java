package com.cretas.aims.service.intent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AiLevelIntentCachePolicyContractTest {
    @SuppressWarnings("unchecked")
    private final ObjectProvider<DataSource> datasource = mock(ObjectProvider.class);
    private final AiLevelIntentCachePolicy policy = new AiLevelIntentCachePolicy(datasource);

    @ParameterizedTest
    @ValueSource(strings = {"08006", "57014", "42P01", "42501"})
    void startupFaultLeavesLegacyPathWithoutRequestIo(String state) throws SQLException {
        var source = mock(DataSource.class);
        when(datasource.getIfAvailable()).thenReturn(source);
        when(source.getConnection()).thenThrow(new SQLException("snapshot unavailable", state));
        assertFalse(policy.bypassLegacyCache("F1"));
        verifyNoInteractions(source);
        policy.refresh();
        assertFalse(policy.bypassLegacyCache("F1"));
        assertFalse(policy.bypassLegacyCache("F2"));
        verify(source, times(1)).getConnection();
    }

    @Test
    void successfulSnapshotRetainedAfterRefreshFails() throws SQLException {
        var source = mock(DataSource.class);
        var connection = mock(Connection.class);
        var query = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(datasource.getIfAvailable()).thenReturn(source);
        when(source.getConnection()).thenReturn(connection).thenThrow(new SQLException("offline", "08006"));
        when(connection.prepareStatement("SELECT factory_id FROM smartbi_ai_level_enrollments()")).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        when(rows.next()).thenReturn(true, false);
        when(rows.getString(1)).thenReturn("F2");
        policy.refresh();
        assertFalse(policy.bypassLegacyCache("F1"));
        assertTrue(policy.bypassLegacyCache("F2"));
        policy.refresh();
        assertFalse(policy.bypassLegacyCache("F1"));
        assertTrue(policy.bypassLegacyCache("F2"));
        verify(source, times(2)).getConnection();
    }

    @Test
    void exhaustedPoolIsBoundedAndLeavesEmptySnapshot() throws SQLException {
        var source = mock(DataSource.class);
        when(datasource.getIfAvailable()).thenReturn(source);
        when(source.getConnection()).thenAnswer(ignored -> {
            new CountDownLatch(1).await();
            throw new AssertionError("latch unexpectedly released");
        });
        assertTimeoutPreemptively(Duration.ofSeconds(4), policy::refresh);
        assertFalse(policy.bypassLegacyCache("F1"));
    }
}
