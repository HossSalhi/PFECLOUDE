package com.orange.pfe.backend.service;

import com.orange.pfe.backend.config.RemediationProperties;
import com.orange.pfe.backend.model.action.ActionStatus;
import com.orange.pfe.backend.model.action.IncidentAction;
import com.orange.pfe.backend.model.core.Incident;
import com.orange.pfe.backend.model.enums.IncidentStatus;
import com.orange.pfe.backend.model.human.TaskDecision;
import com.orange.pfe.backend.model.workflow.WorkflowInstance;
import com.orange.pfe.backend.model.workflow.WorkflowOrchestrationState;
import com.orange.pfe.backend.model.workflow.WorkflowStatus;
import com.orange.pfe.backend.repository.HumanTaskRepository;
import com.orange.pfe.backend.repository.IncidentActionRepository;
import com.orange.pfe.backend.repository.WorkflowRepository;
import com.orange.pfe.backend.service.remediation.RecoveryVerificationResult;
import com.orange.pfe.backend.service.remediation.RecoveryVerificationService;
import com.orange.pfe.backend.service.remediation.RemediationMetricsService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Reprise des workflows de remédiation bloqués : seul le réplica leader agit, une exécution terminée est vérifiée,
 * une exécution échouée est escaladée, et une panne prolongée de Camunda parque les workflows qui ne progresseront plus.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CamundaWorkflowRecoveryServiceTest {

    @Mock WorkflowRepository workflows;
    @Mock IncidentActionRepository actions;
    @Mock WorkflowService workflowService;
    @Mock CamundaWorkflowService camundaService;
    @Mock RecoveryVerificationService verification;
    @Mock HumanTaskRepository humanTasks;
    @Mock IncidentHistoryService history;
    @Mock RemediationMetricsService metrics;
    @Mock RemediationProperties properties;
    @Mock LeaderElectionService leader;

    private CamundaWorkflowRecoveryService service;
    private HttpServer server;
    private final AtomicInteger healthStatus = new AtomicInteger(200);

    @BeforeEach
    void setUp() {
        service = new CamundaWorkflowRecoveryService(workflows, actions, workflowService, camundaService, verification,
                humanTasks, history, metrics, properties, leader);
        when(leader.isLeader()).thenReturn(true);
        when(properties.getVerifyDelaySeconds()).thenReturn(30);
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    // ───────────────────────────── aides ─────────────────────────────

    private WorkflowInstance workflow(long id, long incidentId, LocalDateTime startedAt) {
        WorkflowInstance wf = mock(WorkflowInstance.class);
        Incident incident = mock(Incident.class);
        when(incident.getId()).thenReturn(incidentId);
        when(wf.getId()).thenReturn(id);
        when(wf.getIncident()).thenReturn(incident);
        when(wf.getStartedAt()).thenReturn(startedAt);
        when(wf.getStatus()).thenReturn(WorkflowStatus.RUNNING);
        return wf;
    }

    private IncidentAction action(long id, ActionStatus status, LocalDateTime executedAt, String failedReason) {
        IncidentAction a = mock(IncidentAction.class);
        when(a.getId()).thenReturn(id);
        when(a.getStatus()).thenReturn(status);
        when(a.getExecutedAt()).thenReturn(executedAt);
        when(a.getFailedReason()).thenReturn(failedReason);
        when(a.getTargetNamespace()).thenReturn("pfe");
        when(a.getTargetName()).thenReturn("backend");
        return a;
    }

    private void pending(WorkflowOrchestrationState state, WorkflowInstance... wfs) {
        when(workflows.findByStatusAndOrchestrationState(WorkflowStatus.RUNNING, state)).thenReturn(List.of(wfs));
    }

    private void latestAction(long incidentId, IncidentAction a) {
        when(actions.findTopByIncidentIdOrderByCreatedAtDesc(incidentId)).thenReturn(Optional.ofNullable(a));
    }

    private static final LocalDateTime LONG_AGO = LocalDateTime.now().minusMinutes(30);

    // ───────────────────────────── EXECUTION_PENDING ─────────────────────────────

    @Test
    void aReplicaThatIsNotTheLeaderDoesNothing() {
        when(leader.isLeader()).thenReturn(false);
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(workflows, actions, workflowService);
    }

    @Test
    void executionPendingWithoutAnyActionIsLeftAlone() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, null);
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(workflowService, verification);
    }

    @Test
    void executionPendingWhoseActionHasNotRunYetIsLeftAlone() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.COMPLETED, null, null));
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(workflowService, verification);
    }

    @Test
    void executionPendingStillInsideTheGracePeriodIsLeftAlone() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.COMPLETED, LocalDateTime.now().minusSeconds(10), null));
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(workflowService, verification);
    }

    @Test
    void aCompletedActionIsVerifiedAndTheWorkflowCompletedWhenTheFaultIsGone() throws Exception {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.COMPLETED, LONG_AGO, null));
        when(verification.verify("pfe", "backend")).thenReturn(new RecoveryVerificationResult(true, false, "sain"));

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).updateOrchestrationState(eq(wf), eq(WorkflowOrchestrationState.VERIFYING),
                eq(IncidentStatus.IN_PROGRESS), any());
        verify(metrics).verification(true);
        verify(metrics).remediationSucceeded();
        verify(history).record(any(), eq(IncidentStatus.RESOLVED), contains("sain"));
        verify(workflowService).completeWorkflow(1L);
        verify(workflowService, never()).finalizeWorkflow(any(), any(), any(), any(), any());
    }

    @Test
    void aCompletedActionWhoseVerificationFailsIsEscalated() throws Exception {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.COMPLETED, LONG_AGO, null));
        when(verification.verify("pfe", "backend")).thenReturn(new RecoveryVerificationResult(false, true, "toujours en panne"));
        when(workflowService.getWorkflowInstance(1L)).thenReturn(wf);

        service.recoverExecutionPendingWorkflows();

        verify(metrics).verification(false);
        verify(metrics).remediationFailed();
        verify(history).record(any(), eq(IncidentStatus.RESOLUTION_FAILED), contains("toujours en panne"));
        verify(workflowService).finalizeWorkflow(eq(wf), eq(WorkflowOrchestrationState.ESCALATED), eq(WorkflowStatus.FAILED),
                eq(IncidentStatus.RESOLUTION_FAILED), contains("toujours en panne"));
        verify(workflowService, never()).completeWorkflow(anyLong());
    }

    @Test
    void aFailedActionEscalatesTheWorkflowWithTheFailureReason() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.FAILED, LONG_AGO, "pod introuvable"));
        when(workflowService.getWorkflowInstance(1L)).thenReturn(wf);

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).finalizeWorkflow(eq(wf), eq(WorkflowOrchestrationState.ESCALATED), eq(WorkflowStatus.FAILED),
                eq(IncidentStatus.RESOLUTION_FAILED), contains("pod introuvable"));
        verifyNoInteractions(verification);
    }

    @Test
    void aFailedActionWithoutReasonUsesTheDefaultText() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, wf);
        latestAction(10, action(5, ActionStatus.FAILED, LONG_AGO, "  "));
        when(workflowService.getWorkflowInstance(1L)).thenReturn(wf);

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).finalizeWorkflow(any(), any(), any(), any(), contains("unknown reason"));
    }

    @Test
    void aWorkflowAlreadyFinishedIsNotFinalizedTwice() {
        WorkflowInstance stale = workflow(1, 10, LONG_AGO);
        WorkflowInstance fresh = workflow(1, 10, LONG_AGO);
        when(fresh.getStatus()).thenReturn(WorkflowStatus.COMPLETED);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, stale);
        latestAction(10, action(5, ActionStatus.FAILED, LONG_AGO, "x"));
        when(workflowService.getWorkflowInstance(1L)).thenReturn(fresh);

        service.recoverExecutionPendingWorkflows();

        verify(workflowService, never()).finalizeWorkflow(any(), any(), any(), any(), any());
    }

    @Test
    void aFailureOnOneWorkflowDoesNotStopTheOthers() throws Exception {
        WorkflowInstance broken = workflow(1, 10, LONG_AGO);
        WorkflowInstance healthy = workflow(2, 20, LONG_AGO);
        pending(WorkflowOrchestrationState.EXECUTION_PENDING, broken, healthy);
        when(actions.findTopByIncidentIdOrderByCreatedAtDesc(10L)).thenThrow(new IllegalStateException("base indisponible"));
        latestAction(20, action(6, ActionStatus.COMPLETED, LONG_AGO, null));
        when(verification.verify("pfe", "backend")).thenReturn(new RecoveryVerificationResult(true, false, "ok"));

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).completeWorkflow(2L);
    }

    // ───────────────────────────── APPROVED ─────────────────────────────

    @Test
    void approvedWithoutStartDateOrStillRecentIsLeftAlone() {
        WorkflowInstance noDate = workflow(1, 10, null);
        WorkflowInstance recent = workflow(2, 20, LocalDateTime.now().minusSeconds(5));
        pending(WorkflowOrchestrationState.APPROVED, noDate, recent);
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(actions, workflowService);
    }

    @Test
    void approvedWithAPendingHumanTaskIsLeftAlone() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.APPROVED, wf);
        when(humanTasks.existsByWorkflowInstanceIdAndDecision(1L, TaskDecision.PENDING)).thenReturn(true);
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(actions, workflowService);
    }

    @Test
    void approvedWithoutAnyActionIsLeftAlone() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.APPROVED, wf);
        latestAction(10, null);
        service.recoverExecutionPendingWorkflows();
        verifyNoInteractions(workflowService);
    }

    @Test
    void approvedWithACompletedActionIsVerified() throws Exception {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.APPROVED, wf);
        latestAction(10, action(5, ActionStatus.COMPLETED, LONG_AGO, null));
        when(verification.verify("pfe", "backend")).thenReturn(new RecoveryVerificationResult(true, false, "sain"));

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).completeWorkflow(1L);
    }

    @Test
    void approvedWithAFailedActionIsEscalatedWithAnApprovedWorkflowMessage() {
        WorkflowInstance wf = workflow(1, 10, LONG_AGO);
        pending(WorkflowOrchestrationState.APPROVED, wf);
        latestAction(10, action(5, ActionStatus.FAILED, LONG_AGO, "quota"));
        when(workflowService.getWorkflowInstance(1L)).thenReturn(wf);

        service.recoverExecutionPendingWorkflows();

        verify(workflowService).finalizeWorkflow(eq(wf), eq(WorkflowOrchestrationState.ESCALATED), eq(WorkflowStatus.FAILED),
                eq(IncidentStatus.RESOLUTION_FAILED), contains("quota"));
    }

    @Test
    void approvedWithAPendingOrRunningActionRepublishesTheApprovalToCamunda() {
        for (ActionStatus status : new ActionStatus[]{ActionStatus.PENDING, ActionStatus.IN_PROGRESS}) {
            reset(workflowService, camundaService);
            WorkflowInstance wf = workflow(1, 10, LONG_AGO);
            pending(WorkflowOrchestrationState.APPROVED, wf);
            latestAction(10, action(5, status, null, null));

            service.recoverExecutionPendingWorkflows();

            verify(workflowService).updateOrchestrationState(eq(wf), eq(WorkflowOrchestrationState.EXECUTION_PENDING),
                    eq(IncidentStatus.IN_PROGRESS), contains("republishing"));
            verify(camundaService).publishDecision(wf, TaskDecision.APPROVED, 5L);
        }
    }

    // ───────────────────────────── santé de Camunda ─────────────────────────────

    private void startCamunda(int status) throws Exception {
        healthStatus.set(status);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health", ex -> {
            ex.sendResponseHeaders(healthStatus.get(), -1);
            ex.close();
        });
        server.start();
        setAddress("http://127.0.0.1:" + server.getAddress().getPort());
    }

    private void setAddress(String url) throws Exception {
        Field f = CamundaWorkflowRecoveryService.class.getDeclaredField("camundaRestAddress");
        f.setAccessible(true);
        f.set(service, url);
    }

    @Test
    void healthCheckDoesNothingOnAReplicaThatIsNotTheLeader() {
        when(leader.isLeader()).thenReturn(false);
        service.checkCamundaHealthAndParkStuckWorkflows();
        verifyNoInteractions(workflows, workflowService);
    }

    @Test
    void aReachableCamundaParksNothing() throws Exception {
        startCamunda(200);
        service.checkCamundaHealthAndParkStuckWorkflows();
        verifyNoInteractions(workflows, workflowService);
    }

    @Test
    void aClientErrorStillCountsAsReachable() throws Exception {
        startCamunda(404);
        for (int i = 0; i < 4; i++) {
            service.checkCamundaHealthAndParkStuckWorkflows();
        }
        verifyNoInteractions(workflows, workflowService);
    }

    @Test
    void camundaDownParksOldCreatedWorkflowsOnlyAfterThreeConsecutiveFailures() throws Exception {
        startCamunda(503);
        WorkflowInstance old = workflow(1, 10, LocalDateTime.now().minusMinutes(20));
        WorkflowInstance recent = workflow(2, 20, LocalDateTime.now().minusMinutes(1));
        WorkflowInstance undated = workflow(3, 30, null);
        pending(WorkflowOrchestrationState.CREATED, old, recent, undated);

        service.checkCamundaHealthAndParkStuckWorkflows();
        service.checkCamundaHealthAndParkStuckWorkflows();
        verifyNoInteractions(workflowService);

        service.checkCamundaHealthAndParkStuckWorkflows();

        verify(workflowService).finalizeWorkflow(eq(old), eq(WorkflowOrchestrationState.ESCALATED), eq(WorkflowStatus.FAILED),
                eq(IncidentStatus.RESOLUTION_FAILED), contains("Camunda inaccessible"));
        verify(workflowService).finalizeWorkflow(eq(undated), any(), any(), any(), any());
        verify(workflowService, never()).finalizeWorkflow(eq(recent), any(), any(), any(), any());
    }

    @Test
    void aRecoveryOfCamundaResetsTheFailureCounter() throws Exception {
        startCamunda(503);
        pending(WorkflowOrchestrationState.CREATED, workflow(1, 10, LocalDateTime.now().minusMinutes(20)));
        service.checkCamundaHealthAndParkStuckWorkflows();
        service.checkCamundaHealthAndParkStuckWorkflows();

        healthStatus.set(200);
        service.checkCamundaHealthAndParkStuckWorkflows();
        healthStatus.set(503);
        service.checkCamundaHealthAndParkStuckWorkflows();
        service.checkCamundaHealthAndParkStuckWorkflows();

        verifyNoInteractions(workflowService);
    }

    @Test
    void anUnreachableCamundaIsTreatedAsDown() throws Exception {
        setAddress("http://127.0.0.1:1");
        WorkflowInstance old = workflow(1, 10, LocalDateTime.now().minusMinutes(20));
        pending(WorkflowOrchestrationState.CREATED, old);
        for (int i = 0; i < 3; i++) {
            service.checkCamundaHealthAndParkStuckWorkflows();
        }
        verify(workflowService).finalizeWorkflow(eq(old), any(), any(), any(), any());
    }

    @Test
    void aFailureWhileParkingOneWorkflowDoesNotStopTheNext() throws Exception {
        startCamunda(503);
        WorkflowInstance a = workflow(1, 10, LocalDateTime.now().minusMinutes(20));
        WorkflowInstance b = workflow(2, 20, LocalDateTime.now().minusMinutes(20));
        pending(WorkflowOrchestrationState.CREATED, a, b);
        when(workflowService.finalizeWorkflow(eq(a), any(), any(), any(), any())).thenThrow(new IllegalStateException("verrou"));

        for (int i = 0; i < 3; i++) {
            service.checkCamundaHealthAndParkStuckWorkflows();
        }

        verify(workflowService).finalizeWorkflow(eq(b), any(), any(), any(), any());
    }
}
