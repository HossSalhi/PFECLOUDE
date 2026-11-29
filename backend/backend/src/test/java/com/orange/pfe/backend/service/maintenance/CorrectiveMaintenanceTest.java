package com.orange.pfe.backend.service.maintenance;

import com.orange.pfe.backend.model.core.Incident;
import com.orange.pfe.backend.model.maintenance.Maintenance;
import com.orange.pfe.backend.model.maintenance.MaintenanceResourceType;
import com.orange.pfe.backend.model.maintenance.MaintenanceStatus;
import com.orange.pfe.backend.model.team.TaskStatus;
import com.orange.pfe.backend.model.team.Team;
import com.orange.pfe.backend.model.team.TeamTask;
import com.orange.pfe.backend.model.user.AppUser;
import com.orange.pfe.backend.repository.AppUserRepository;
import com.orange.pfe.backend.repository.IncidentRepository;
import com.orange.pfe.backend.repository.MaintenanceHistoryRepository;
import com.orange.pfe.backend.repository.MaintenanceRepository;
import com.orange.pfe.backend.repository.MaintenanceSearchRepository;
import com.orange.pfe.backend.repository.TeamRepository;
import com.orange.pfe.backend.repository.TeamTaskRepository;
import com.orange.pfe.backend.service.audit.AuditTrailService;
import com.orange.pfe.backend.service.org.OrgAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Maintenance corrective : créée à la prise en charge, annulée si la tâche est rendue, ferme la tâche à sa fin. */
class CorrectiveMaintenanceTest {

    private MaintenanceRepository repo;
    private IncidentRepository incidents;
    private TeamRepository teams;
    private TeamTaskRepository tasks;
    private MaintenanceResourceCatalog catalog;
    private OrgAccessService access;
    private MaintenanceService service;
    private final AppUser alice = user(1, "alice");

    @BeforeEach
    void setUp() {
        repo = mock(MaintenanceRepository.class);
        incidents = mock(IncidentRepository.class);
        teams = mock(TeamRepository.class);
        tasks = mock(TeamTaskRepository.class);
        catalog = mock(MaintenanceResourceCatalog.class);
        access = mock(OrgAccessService.class);
        service = new MaintenanceService(repo, mock(MaintenanceSearchRepository.class),
                mock(MaintenanceHistoryRepository.class), mock(AppUserRepository.class), teams, incidents,
                catalog, access, mock(AuditTrailService.class), tasks);
        when(catalog.validateAndNormalize(any(), any())).thenAnswer(i -> i.getArgument(1));
        when(repo.findOverlapping(any(), any(), any(), any(), any())).thenReturn(List.of());
        when(repo.findBySourceTaskIdOrderByIdDesc(any())).thenReturn(List.of());
        when(repo.save(any(Maintenance.class))).thenAnswer(i -> {
            Maintenance m = i.getArgument(0);
            if (m.getId() == null) {
                ReflectionTestUtils.setField(m, "id", 100L);
            }
            return m;
        });
        when(teams.findById(10L)).thenReturn(Optional.of(team(10, "Réseau")));
    }

    private static AppUser user(long id, String name) {
        AppUser u = new AppUser();
        ReflectionTestUtils.setField(u, "id", id);
        u.setUsername(name);
        return u;
    }

    private static Team team(long id, String name) {
        Team t = new Team();
        ReflectionTestUtils.setField(t, "id", id);
        t.setName(name);
        t.setActive(true);
        return t;
    }

    private Incident incident(String ns, String app) {
        Incident i = new Incident();
        ReflectionTestUtils.setField(i, "id", 42L);
        i.setNamespace(ns);
        i.setApp(app);
        when(incidents.findById(42L)).thenReturn(Optional.of(i));
        return i;
    }

    private Maintenance saved() {
        org.mockito.ArgumentCaptor<Maintenance> c = org.mockito.ArgumentCaptor.forClass(Maintenance.class);
        verify(repo).save(c.capture());
        return c.getValue();
    }

    @Test
    void priseEnCharge_planifieUneMaintenanceDe4Heures_reliee() {
        incident("k8s-nodes", "k8s-worker1");
        Long id = service.openCorrective(alice, 42L, 7L, 10L);

        assertEquals(100L, id);
        Maintenance m = saved();
        assertEquals(MaintenanceStatus.PLANNED, m.getStatus(), "planifiée : c'est l'équipe qui la démarre");
        assertEquals(MaintenanceResourceType.NODE, m.getResourceType());
        assertEquals("k8s-worker1", m.getResourceName());
        assertEquals(42L, m.getSourceIncidentId());
        assertEquals(7L, m.getSourceTaskId());
        assertEquals("Réseau", m.getTeam().getName());
        assertEquals(Duration.ofHours(4), Duration.between(m.getStartAt(), m.getEndAt()));
    }

    @Test
    void ressourceApplication_nomQualifie() {
        incident("pfe", "backend");
        service.openCorrective(alice, 42L, 7L, 10L);
        Maintenance m = saved();
        assertEquals(MaintenanceResourceType.APPLICATION, m.getResourceType());
        assertEquals("pfe/backend", m.getResourceName());
    }

    @Test
    void machineInfra_typeVm() {
        incident("infra", "k8s-lb2");
        service.openCorrective(alice, 42L, 7L, 10L);
        assertEquals(MaintenanceResourceType.VM, saved().getResourceType());
    }

    @Test
    void idempotent_uneSeuleMaintenanceActiveParTache() {
        Maintenance existing = new Maintenance();
        ReflectionTestUtils.setField(existing, "id", 55L);
        existing.setStatus(MaintenanceStatus.PLANNED);
        when(repo.findBySourceTaskIdOrderByIdDesc(7L)).thenReturn(List.of(existing));

        assertEquals(55L, service.openCorrective(alice, 42L, 7L, 10L));
        verify(repo, never()).save(any());
    }

    @Test
    void conflitDePlanification_neBloquePasLaPriseEnCharge() {
        incident("k8s-nodes", "k8s-worker1");
        Maintenance other = new Maintenance();
        other.setTitle("Autre");
        other.setStartAt(LocalDateTime.now());
        other.setEndAt(LocalDateTime.now().plusHours(1));
        when(repo.findOverlapping(any(), any(), any(), any(), any())).thenReturn(List.of(other));

        assertNull(service.openCorrective(alice, 42L, 7L, 10L), "pas de maintenance, mais aucune exception");
        verify(repo, never()).save(any());
    }

    @Test
    void incidentIntrouvable_ouEquipeInconnue_neLevePasd_erreur() {
        when(incidents.findById(99L)).thenReturn(Optional.empty());
        assertNull(service.openCorrective(alice, 99L, 7L, 10L));
        incident("pfe", "backend");
        assertNull(service.openCorrective(alice, 42L, 7L, 404L));
    }

    @Test
    void tacheRendue_annuleLaMaintenanceSansLaSupprimer() {
        Maintenance m = new Maintenance();
        ReflectionTestUtils.setField(m, "id", 55L);
        m.setStatus(MaintenanceStatus.PLANNED);
        m.setTitle("Maintenance corrective — incident #42");
        when(repo.findBySourceTaskIdOrderByIdDesc(7L)).thenReturn(List.of(m));

        service.cancelCorrective(alice, 7L);

        assertEquals(MaintenanceStatus.CANCELLED, m.getStatus());
        verify(repo, never()).delete(any(Maintenance.class));
    }

    @Test
    void maintenanceTerminee_fermeLaTacheCorrective() {
        Maintenance m = new Maintenance();
        ReflectionTestUtils.setField(m, "id", 55L);
        m.setStatus(MaintenanceStatus.IN_PROGRESS);
        m.markCorrective(42L, 7L);
        when(repo.findById(55L)).thenReturn(Optional.of(m));
        TeamTask task = new TeamTask();
        ReflectionTestUtils.setField(task, "id", 7L);
        task.setTitle("Maintenance corrective");
        task.setStatus(TaskStatus.TODO);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));

        service.complete(alice, 55L);

        assertEquals(MaintenanceStatus.COMPLETED, m.getStatus());
        assertEquals(TaskStatus.DONE, task.getStatus());
        assertNotNull(task.getCompletedAt());
        verify(tasks).save(task);
    }

    @Test
    void maintenanceManuelle_neTouchePasAuxTaches() {
        Maintenance m = new Maintenance();
        ReflectionTestUtils.setField(m, "id", 56L);
        m.setStatus(MaintenanceStatus.IN_PROGRESS);
        when(repo.findById(56L)).thenReturn(Optional.of(m));

        service.complete(alice, 56L);

        assertTrue(m.getStatus() == MaintenanceStatus.COMPLETED);
        verify(tasks, never()).findById(eq(7L));
    }
}
