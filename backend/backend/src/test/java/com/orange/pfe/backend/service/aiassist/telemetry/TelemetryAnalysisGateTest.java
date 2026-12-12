package com.orange.pfe.backend.service.aiassist.telemetry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Limite des analyses simultanées : une par utilisateur et trois au total, état en base (plusieurs réplicas). */
@ExtendWith(MockitoExtension.class)
class TelemetryAnalysisGateTest {

    @Mock JdbcTemplate jdbc;

    /** acquire() passe six paramètres SQL : identifiant, jeton, instance, délai, plafond, délai. */
    private void insertReturns(int rows) {
        when(jdbc.update(anyString(), any(), any(), any(), any(), any(), any())).thenReturn(rows);
    }

    @Test
    void limitsAreTheDocumentedOnes() {
        assertEquals(90, TelemetryAnalysisGate.STALE_SECONDS);
        assertEquals(3, TelemetryAnalysisGate.MAX_GLOBAL);
    }

    @Test
    void acquireReturnsAUniqueTokenWhenAPlaceIsTaken() {
        insertReturns(1);
        TelemetryAnalysisGate gate = new TelemetryAnalysisGate(jdbc);
        String first = gate.acquire(5L);
        String second = gate.acquire(6L);
        assertEquals(36, first.length(), "jeton au format UUID");
        assertNotEquals(first, second);
    }

    @Test
    void acquireRefusesWith429WhenTheUserAlreadyHasAnAnalysis() {
        insertReturns(0);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(1);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> new TelemetryAnalysisGate(jdbc).acquire(5L));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS.value(), ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("déjà en cours"));
    }

    @Test
    void acquireRefusesWith429WhenThePlatformCeilingIsReached() {
        insertReturns(0);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(0);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> new TelemetryAnalysisGate(jdbc).acquire(5L));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS.value(), ex.getStatusCode().value());
        assertTrue(ex.getReason().contains("Trop d'analyses"));
    }

    @Test
    void acquireTreatsAMissingCountAsThePlatformCeiling() {
        insertReturns(0);
        when(jdbc.queryForObject(anyString(), eq(Integer.class), any(), any())).thenReturn(null);
        ResponseStatusException ex = assertThrows(ResponseStatusException.class, () -> new TelemetryAnalysisGate(jdbc).acquire(5L));
        assertTrue(ex.getReason().contains("Trop d'analyses"));
    }

    @Test
    void releaseDeletesOnlyTheRowOfThisAnalysis() {
        new TelemetryAnalysisGate(jdbc).release(5L, "jeton-1");
        verify(jdbc).update("delete from telemetry_analysis_inflight where user_id = ? and token = ?", 5L, "jeton-1");
    }
}
