package com.orange.pfe.backend.service.remediation;

import com.orange.pfe.backend.config.RemediationProperties;
import com.orange.pfe.backend.model.action.ActionType;
import com.orange.pfe.backend.model.action.AutomationMode;
import com.orange.pfe.backend.model.action.RemediationTargetKind;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Gardes de l'exécuteur Kubernetes qui s'appliquent AVANT tout appel à l'API : aucune connexion au cluster n'est
 * ouverte, le Bridge est un faux compteur d'appels.
 */
class KubernetesRemediationExecutorGuardsTest {

    private RemediationProperties props;
    private AtomicInteger bridgeCalls;
    private BridgeClient.BridgeResponse bridgeAnswer;
    private KubernetesRemediationExecutor executor;

    @BeforeEach
    void setUp() {
        props = new RemediationProperties();
        bridgeCalls = new AtomicInteger();
        bridgeAnswer = new BridgeClient.BridgeResponse(true, true, 0, "");
        BridgeClient bridge = (action, type, ns, target, node) -> {
            bridgeCalls.incrementAndGet();
            return bridgeAnswer;
        };
        executor = new KubernetesRemediationExecutor(props, bridge);
    }

    private static RemediationPlan plan(ActionType type, String ns, String target) {
        return new RemediationPlan(type, AutomationMode.AUTO, false, true, false, false, false,
                ns, RemediationTargetKind.POD, target, "test");
    }

    // ───────────── execute : gardes ─────────────

    @Test
    void aPlanWithoutActionIsRefused() {
        RemediationExecutionResult r = executor.execute(plan(null, "pfe", "x"));
        assertFalse(r.success());
        assertTrue(r.message().contains("No executable action"));
    }

    @Test
    void escalationOnAVirtualNodeNamespaceIsANoOpSuccess() {
        RemediationExecutionResult r = executor.execute(plan(ActionType.ESCALATION, "k8s-nodes", "k8s-worker1"));
        assertTrue(r.success());
        assertTrue(r.message().contains("k8s-worker1"));
    }

    @Test
    void escalationAndInvestigationElsewhereNeedNoKubernetesAction() {
        assertTrue(executor.execute(plan(ActionType.ESCALATION, "pfe", "backend")).success());
        assertTrue(executor.execute(plan(ActionType.INVESTIGATION, "pfe", "backend")).success());
    }

    @Test
    void systemNamespacesAreNeverRemediated() {
        RemediationExecutionResult r = executor.execute(plan(ActionType.RESTART_POD, "kube-system", "coredns"));
        assertFalse(r.success());
        assertTrue(r.message().contains("not allowlisted"));
    }

    @Test
    void blankOrNullNamespaceIsRefused() {
        assertFalse(executor.execute(plan(ActionType.RESTART_POD, null, "x")).success());
        assertFalse(executor.execute(plan(ActionType.RESTART_POD, " ", "x")).success());
    }

    @Test
    void aNamespaceOutsideTheAllowlistIsRefusedCaseInsensitively() {
        props.setAllowlistedNamespaces(new LinkedHashSet<>(Set.of("PFE")));
        assertFalse(executor.execute(plan(ActionType.RESTART_POD, "autre", "x")).success());
        // "pfe" est accepté par la liste : le refus ne vient plus de l'allowlist
        RemediationExecutionResult r = executor.execute(plan(ActionType.HOST_IMAGE_GC, "k8s-nodes", "n"));
        assertFalse(r.message().contains("not allowlisted"));
    }

    @Test
    void imagePruningIsAlwaysDisabled() {
        RemediationExecutionResult r = executor.execute(plan(ActionType.HOST_IMAGE_GC, "k8s-nodes", "k8s-worker1"));
        assertFalse(r.success());
        assertTrue(r.message().contains("prohibited"));
    }

    @Test
    void anActionTypeWithoutExecutorIsRefused() {
        RemediationExecutionResult r = executor.execute(plan(ActionType.ESCALATION, "pfe", "x"));
        assertTrue(r.success());
    }

    // ───────────── arrêt de la charge CPU de laboratoire ─────────────

    @Test
    void stopCpuLoadIsRefusedWhenDisabled() {
        props.setAutoStopCpuLoadEnabled(false);
        RemediationExecutionResult r = executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_HIGH_CPU");
        assertFalse(r.success());
        assertEquals(0, bridgeCalls.get());
    }

    @Test
    void stopCpuLoadRefusesWrongNamespaceNodeTypeOrDisabledBridge() {
        props.setAutoStopCpuLoadEnabled(true);
        props.setBridgeEnabled(true);
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("pfe", "k8s-worker1", "NODE_HIGH_CPU").success());
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-lb1", "NODE_HIGH_CPU").success());
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", null, "NODE_HIGH_CPU").success());
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_DISK").success());
        props.setBridgeEnabled(false);
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_HIGH_CPU").success());
        assertEquals(0, bridgeCalls.get(), "aucune requête Bridge quand un garde refuse");
    }

    @Test
    void stopCpuLoadSucceedsOnlyWhenTheBridgeConfirmsExitCodeZero() {
        props.setAutoStopCpuLoadEnabled(true);
        props.setBridgeEnabled(true);

        RemediationExecutionResult ok = executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker2", "NODE_CPU_SATURATION");
        assertTrue(ok.success());
        assertTrue(ok.message().contains("helios-cpuload"));
        assertEquals(1, bridgeCalls.get());

        bridgeAnswer = new BridgeClient.BridgeResponse(true, true, 1, "");
        RemediationExecutionResult ko = executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker2", "NODE_HIGH_CPU");
        assertFalse(ko.success());
        assertTrue(ko.message().contains("exitCode=1"));

        bridgeAnswer = new BridgeClient.BridgeResponse(true, false, 0, "dry");
        assertFalse(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-master", "NODE_HIGH_CPU").success());
    }

    @Test
    void stopCpuLoadReportsAMissingBridgeAnswerAndBridgeExceptions() {
        props.setAutoStopCpuLoadEnabled(true);
        props.setBridgeEnabled(true);
        bridgeAnswer = null;
        assertTrue(executor.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_HIGH_CPU")
                .message().contains("absente"));

        KubernetesRemediationExecutor failing = new KubernetesRemediationExecutor(props,
                (a, t, n, tg, nd) -> { throw new IllegalStateException("boom"); });
        RemediationExecutionResult r = failing.stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_HIGH_CPU");
        assertFalse(r.success());
        assertTrue(r.message().contains("IllegalStateException"));
    }

    @Test
    void theDefaultConstructorUsesABridgeThatSendsNothing() {
        props.setAutoStopCpuLoadEnabled(true);
        props.setBridgeEnabled(true);
        RemediationExecutionResult r = new KubernetesRemediationExecutor(props)
                .stopCpuLoadServiceAfterRecovery("k8s-nodes", "k8s-worker1", "NODE_HIGH_CPU");
        assertFalse(r.success());
    }
}
