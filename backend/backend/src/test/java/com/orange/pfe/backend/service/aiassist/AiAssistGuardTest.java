package com.orange.pfe.backend.service.aiassist;

import com.orange.pfe.backend.dto.aiassist.AiAssistDtos.Narrative;
import com.orange.pfe.backend.exception.ResourceNotFoundException;
import com.orange.pfe.backend.model.team.Team;
import com.orange.pfe.backend.model.user.AppUser;
import com.orange.pfe.backend.repository.TeamRepository;
import com.orange.pfe.backend.service.org.OrgAccessService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** Règle d'accès et appel IA : l'IA n'est appelée qu'après vérification du droit, et une panne ne bloque rien. */
@ExtendWith(MockitoExtension.class)
class AiAssistGuardTest {

    @Mock OrgAccessService access;
    @Mock TeamRepository teams;
    @Mock AiCompletionClient client;
    @Mock AppUser actor;
    @Mock Team team;

    private AiAssistGuard guard() {
        return new AiAssistGuard(access, teams, client);
    }

    @Test
    void authorizeWithoutTeamChecksTheRightAndReturnsNull() {
        assertNull(guard().authorize(actor, null));
        verify(access).requireUser(actor);
        verify(access).requireAiAssistFor(actor, null);
        verifyNoInteractions(teams);
    }

    @Test
    void authorizeWithExistingTeamReturnsItAfterTheAccessCheck() {
        when(teams.findById(7L)).thenReturn(Optional.of(team));
        assertSame(team, guard().authorize(actor, 7L));
        verify(access).requireAiAssistFor(actor, team);
    }

    @Test
    void authorizeWithUnknownTeamFailsBeforeAnyAccessDecision() {
        when(teams.findById(99L)).thenReturn(Optional.empty());
        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class, () -> guard().authorize(actor, 99L));
        assertTrue(ex.getMessage().contains("99"));
        verify(access, never()).requireAiAssistFor(any(), any());
    }

    @Test
    void authorizePropagatesARefusalFromTheAccessRule() {
        doThrow(new IllegalStateException("refus")).when(access).requireAiAssistFor(actor, null);
        assertThrows(IllegalStateException.class, () -> guard().authorize(actor, null));
    }

    @Test
    void isAdminDelegatesToTheAccessService() {
        when(access.isAdminRole(actor)).thenReturn(true);
        assertTrue(guard().isAdmin(actor));
    }

    @Test
    void disabledIsTrueOnlyForTheDisabledReason() {
        when(client.notReadyReason(AiFeature.REPORTS_SUMMARY)).thenReturn(AiCompletionResult.Reason.DISABLED);
        when(client.notReadyReason(AiFeature.AUDIT_ANOMALIES)).thenReturn(AiCompletionResult.Reason.NOT_CONFIGURED);
        when(client.notReadyReason(AiFeature.TASK_ASSIGNMENT)).thenReturn(null);
        AiAssistGuard g = guard();
        assertTrue(g.disabled(AiFeature.REPORTS_SUMMARY));
        assertFalse(g.disabled(AiFeature.AUDIT_ANOMALIES));
        assertFalse(g.disabled(AiFeature.TASK_ASSIGNMENT));
    }

    @Test
    void disabledNarrativeCarriesTheDisabledStatusAndNoText() {
        Narrative n = guard().disabledNarrative();
        assertEquals("DISABLED", n.status());
        assertNull(n.text());
        assertNotNull(n.message());
    }

    @Test
    void narrateRestoresRealNamesInASuccessfulAnswer() {
        AiNames names = new AiNames();
        names.alias("Alice");
        Instant at = Instant.parse("2026-12-12T10:00:00Z");
        when(client.complete(AiFeature.TASK_ASSIGNMENT, "sys", "usr"))
                .thenReturn(new AiCompletionResult.Success("Technicien A est disponible", "modele-x", at));
        Narrative n = guard().narrate(AiFeature.TASK_ASSIGNMENT, "sys", "usr", names);
        assertEquals("OK", n.status());
        assertEquals("Alice est disponible", n.text());
        assertEquals("modele-x", n.model());
        assertEquals(at, n.generatedAt());
    }

    @Test
    void narrateKeepsTheTextWhenNoNamesAreGiven() {
        when(client.complete(AiFeature.REPORTS_SUMMARY, "sys", "usr"))
                .thenReturn(new AiCompletionResult.Success("synthèse", "m", Instant.EPOCH));
        Narrative n = guard().narrate(AiFeature.REPORTS_SUMMARY, "sys", "usr", null);
        assertEquals("OK", n.status());
        assertEquals("synthèse", n.text());
    }

    @Test
    void narrateTurnsAProviderFailureIntoAnUnavailableStateWithoutThrowing() {
        when(client.complete(AiFeature.AUDIT_ANOMALIES, "sys", "usr"))
                .thenReturn(new AiCompletionResult.Unavailable(AiCompletionResult.Reason.TIMEOUT, Instant.EPOCH));
        Narrative n = guard().narrate(AiFeature.AUDIT_ANOMALIES, "sys", "usr", new AiNames());
        assertEquals("UNAVAILABLE", n.status());
        assertNull(n.text());
    }

    @Test
    void narrateKeepsTheNotConfiguredStatus() {
        when(client.complete(AiFeature.MAINTENANCE_WINDOW, "s", "u"))
                .thenReturn(new AiCompletionResult.Unavailable(AiCompletionResult.Reason.NOT_CONFIGURED, Instant.EPOCH));
        assertEquals("NOT_CONFIGURED", guard().narrate(AiFeature.MAINTENANCE_WINDOW, "s", "u", null).status());
    }

    @Test
    void systemInstructionForbidsInventingDataAndTakingDecisions() {
        assertTrue(AiAssistGuard.SYSTEM.contains("n'inventes aucune donnée"));
        assertTrue(AiAssistGuard.SYSTEM.contains("Tu ne prends aucune décision"));
    }
}
