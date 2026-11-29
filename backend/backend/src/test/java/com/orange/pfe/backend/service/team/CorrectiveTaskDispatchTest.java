package com.orange.pfe.backend.service.team;

import com.orange.pfe.backend.model.core.Incident;
import com.orange.pfe.backend.model.enums.IncidentSeverity;
import com.orange.pfe.backend.model.team.TaskPriority;
import com.orange.pfe.backend.model.team.TaskSourceEvent;
import com.orange.pfe.backend.model.team.TaskStatus;
import com.orange.pfe.backend.model.team.Team;
import com.orange.pfe.backend.model.team.TeamTask;
import com.orange.pfe.backend.model.user.AppUser;
import com.orange.pfe.backend.repository.AppUserRepository;
import com.orange.pfe.backend.repository.TeamMemberRepository;
import com.orange.pfe.backend.repository.TeamRepository;
import com.orange.pfe.backend.repository.TeamTaskRepository;
import com.orange.pfe.backend.repository.TeamTaskSearchRepository;
import com.orange.pfe.backend.service.audit.AuditTrailService;
import com.orange.pfe.backend.service.maintenance.MaintenanceService;
import com.orange.pfe.backend.service.org.OrgAccessService;
import com.orange.pfe.backend.service.org.OrgPermission;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Création automatique de la tâche corrective + répartition HUMAINE (prise en charge / restitution) par les équipes. */
class CorrectiveTaskDispatchTest {

    private TeamTaskRepository tasks;
    private TeamRepository teams;
    private TeamMemberRepository members;
    private OrgAccessService access;
    private AuditTrailService audit;
    private MaintenanceService maintenance;
    private CorrectiveTaskService creator;
    private TeamTaskService service;

    @BeforeEach
    void setUp() {
        tasks = mock(TeamTaskRepository.class);
        teams = mock(TeamRepository.class);
        members = mock(TeamMemberRepository.class);
        access = mock(OrgAccessService.class);
        audit = mock(AuditTrailService.class);
        maintenance = mock(MaintenanceService.class);
        creator = new CorrectiveTaskService(tasks, audit);
        service = new TeamTaskService(tasks, mock(TeamTaskSearchRepository.class), teams, members,
                mock(AppUserRepository.class), access, audit, maintenance);
        when(tasks.save(any(TeamTask.class))).thenAnswer(i -> i.getArgument(0));
        when(tasks.saveAndFlush(any(TeamTask.class))).thenAnswer(i -> i.getArgument(0));
    }

    private static Incident incident(long id, IncidentSeverity sev) {
        Incident i = new Incident();
        ReflectionTestUtils.setField(i, "id", id);
        i.setSeverity(sev);
        i.setIncidentType("HOST_CPU");
        i.setApp("k8s-worker1");
        return i;
    }

    private static AppUser user(long id, String name) {
        AppUser u = new AppUser();
        ReflectionTestUtils.setField(u, "id", id);
        u.setUsername(name);
        return u;
    }

    private static Team team(long id, String name, AppUser lead) {
        Team t = new Team();
        ReflectionTestUtils.setField(t, "id", id);
        t.setName(name);
        t.setActive(true);
        t.setLead(lead);
        return t;
    }

    private static TeamTask correctiveTask(Team team) {
        TeamTask t = new TeamTask();
        ReflectionTestUtils.setField(t, "id", 7L);
        t.setTitle("Maintenance corrective");
        t.setStatus(TaskStatus.TODO);
        t.setTeam(team);
        t.markFromIncident(42L, TaskSourceEvent.CORRECTIVE);
        return t;
    }

    @Test
    void creationAutomatique_sansEquipe_prioriteSelonGravite() {
        TeamTask t = creator.createFor(incident(42, IncidentSeverity.CRITICAL));
        assertNotNull(t);
        assertNull(t.getTeam(), "la tâche naît SANS équipe : la répartition est humaine");
        assertNull(t.getAssignee());
        assertEquals(TaskPriority.CRITICAL, t.getPriority());
        assertEquals(TaskSourceEvent.CORRECTIVE, t.getSourceEvent());
        assertEquals(42L, t.getSourceIncidentId());
        assertEquals("system", t.getCreatedByUsername());
    }

    @Test
    void creationIdempotente_uneSeuleTacheParIncident() {
        when(tasks.existsBySourceIncidentIdAndSourceEvent(42L, TaskSourceEvent.CORRECTIVE)).thenReturn(true);
        assertNull(creator.createFor(incident(42, IncidentSeverity.HIGH)));
        verify(tasks, never()).saveAndFlush(any());
    }

    @Test
    void creation_neLeveJamaisUneErreur() {
        when(tasks.saveAndFlush(any(TeamTask.class))).thenThrow(new IllegalStateException("base indisponible"));
        assertNull(creator.createFor(incident(42, IncidentSeverity.LOW)));
    }

    @Test
    void priorite_parDefautMoyenne() {
        assertEquals(TaskPriority.MEDIUM, CorrectiveTaskService.priorityOf(null));
    }

    @Test
    void claim_parUnMembre_affecteLEquipe() {
        AppUser alice = user(1, "alice");
        Team reseau = team(10, "Réseau", user(2, "chef"));
        TeamTask task = correctiveTask(null);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));
        when(teams.findById(10L)).thenReturn(Optional.of(reseau));
        when(members.existsByTeamIdAndUserId(10L, 1L)).thenReturn(true);

        service.claim(alice, 7L, 10L);

        assertEquals(reseau, task.getTeam());
        verify(maintenance).openCorrective(alice, 42L, 7L, 10L);
    }

    @Test
    void claim_parUnEtranger_refuse() {
        AppUser bob = user(3, "bob");
        Team reseau = team(10, "Réseau", user(2, "chef"));
        TeamTask task = correctiveTask(null);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));
        when(teams.findById(10L)).thenReturn(Optional.of(reseau));
        when(members.existsByTeamIdAndUserId(10L, 3L)).thenReturn(false);
        when(access.has(bob, OrgPermission.TASKS_ASSIGN)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.claim(bob, 7L, 10L));
        assertNull(task.getTeam());
        verify(maintenance, never()).openCorrective(any(), any(), any(), any());
    }

    @Test
    void claim_dejaPrise_refuse_premierArriveGagne() {
        AppUser alice = user(1, "alice");
        Team reseau = team(10, "Réseau", null);
        TeamTask task = correctiveTask(reseau);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));
        assertThrows(IllegalStateException.class, () -> service.claim(alice, 7L, 10L));
    }

    @Test
    void claim_tacheManuelle_refuse() {
        AppUser alice = user(1, "alice");
        TeamTask manual = new TeamTask();
        manual.setTitle("manuelle");
        manual.setStatus(TaskStatus.TODO);
        ReflectionTestUtils.setField(manual, "id", 8L);
        when(tasks.findById(8L)).thenReturn(Optional.of(manual));
        assertThrows(IllegalStateException.class, () -> service.claim(alice, 8L, 10L));
    }

    @Test
    void release_parLeChef_remetLaTacheARepartir() {
        AppUser chef = user(2, "chef");
        Team reseau = team(10, "Réseau", chef);
        TeamTask task = correctiveTask(reseau);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));

        service.release(chef, 7L);

        assertNull(task.getTeam());
        assertNull(task.getAssignee());
        verify(maintenance).cancelCorrective(chef, 7L);
    }

    @Test
    void release_parUnSimpleMembre_refuse() {
        AppUser alice = user(1, "alice");
        Team reseau = team(10, "Réseau", user(2, "chef"));
        TeamTask task = correctiveTask(reseau);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));
        when(access.has(alice, OrgPermission.TASKS_ASSIGN)).thenReturn(false);
        assertThrows(AccessDeniedException.class, () -> service.release(alice, 7L));
        assertEquals(reseau, task.getTeam());
    }

    @Test
    void release_tacheDejaDemarree_refuse() {
        AppUser chef = user(2, "chef");
        Team reseau = team(10, "Réseau", chef);
        TeamTask task = correctiveTask(reseau);
        task.setStatus(TaskStatus.IN_PROGRESS);
        when(tasks.findById(7L)).thenReturn(Optional.of(task));
        assertThrows(IllegalStateException.class, () -> service.release(chef, 7L));
    }
}
