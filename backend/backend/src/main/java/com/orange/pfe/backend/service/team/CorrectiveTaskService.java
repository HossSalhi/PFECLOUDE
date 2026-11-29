package com.orange.pfe.backend.service.team;

import com.orange.pfe.backend.model.audit.AuditAction;
import com.orange.pfe.backend.model.audit.AuditModule;
import com.orange.pfe.backend.model.core.Incident;
import com.orange.pfe.backend.model.enums.IncidentSeverity;
import com.orange.pfe.backend.model.team.TaskPriority;
import com.orange.pfe.backend.model.team.TaskSourceEvent;
import com.orange.pfe.backend.model.team.TaskStatus;
import com.orange.pfe.backend.model.team.TeamTask;
import com.orange.pfe.backend.repository.TeamTaskRepository;
import com.orange.pfe.backend.service.audit.AuditEvent;
import com.orange.pfe.backend.service.audit.AuditTrailService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Crée la tâche corrective d'un incident dont la remédiation automatique a échoué (statut RESOLUTION_FAILED).
 *
 * <p>Seule la CRÉATION est automatique. La tâche naît sans équipe : la répartition (qui la prend) est une décision
 * humaine, prise par les équipes via {@link TeamTaskService#claim} et {@link TeamTaskService#release}. Idempotent :
 * une seule tâche corrective par incident (index unique sur incident + étape).</p>
 */
@Service
public class CorrectiveTaskService {

    private static final Logger log = LoggerFactory.getLogger(CorrectiveTaskService.class);
    static final String SYSTEM = "system";

    private final TeamTaskRepository tasks;
    private final AuditTrailService audit;

    public CorrectiveTaskService(TeamTaskRepository tasks, AuditTrailService audit) {
        this.tasks = tasks;
        this.audit = audit;
    }

    /**
     * Ne lève JAMAIS : un échec ici ne doit pas perturber la chaîne de remédiation. Transaction propre, pour qu'une
     * erreur de cette création n'annule pas l'historique de l'incident en cours d'écriture.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public TeamTask createFor(Incident incident) {
        try {
            if (incident == null || incident.getId() == null
                    || tasks.existsBySourceIncidentIdAndSourceEvent(incident.getId(), TaskSourceEvent.CORRECTIVE)) {
                return null;
            }
            TeamTask task = new TeamTask();
            task.setTitle(titleOf(incident));
            task.setDescription(descriptionOf(incident));
            task.setPriority(priorityOf(incident.getSeverity()));
            task.setStatus(TaskStatus.TODO);
            task.setDueDate(LocalDate.now());
            task.setCreatedByUsername(SYSTEM);
            task.markFromIncident(incident.getId(), TaskSourceEvent.CORRECTIVE);
            task = tasks.saveAndFlush(task);

            Map<String, Object> values = new LinkedHashMap<>();
            values.put("title", task.getTitle());
            values.put("team", null);
            values.put("sourceIncidentId", incident.getId());
            values.put("sourceEvent", TaskSourceEvent.CORRECTIVE.name());
            audit.record(AuditEvent.of(AuditModule.TASKS, AuditAction.CREATE).actorUsername(SYSTEM)
                    .object("TeamTask", task.getId())
                    .summary("Tâche corrective créée automatiquement (incident #" + incident.getId()
                            + ", remédiation échouée) : à répartir entre les équipes")
                    .newValues(values));
            return task;
        } catch (RuntimeException e) {
            log.error("Tâche corrective non créée pour l'incident {} : {}",
                    incident == null ? null : incident.getId(), e.toString());
            return null;
        }
    }

    static String titleOf(Incident i) {
        String t = "Maintenance corrective — incident #" + i.getId();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    static String descriptionOf(Incident i) {
        StringBuilder sb = new StringBuilder("La remédiation automatique de l'incident #").append(i.getId())
                .append(" a échoué : une intervention humaine est nécessaire.");
        if (i.getIncidentType() != null) {
            sb.append(" Type : ").append(i.getIncidentType()).append('.');
        }
        if (i.getApp() != null) {
            sb.append(" Ressource : ").append(i.getApp()).append('.');
        }
        sb.append(" Les équipes se répartissent cette tâche : chacune peut la prendre en charge.");
        return sb.toString();
    }

    static TaskPriority priorityOf(IncidentSeverity severity) {
        if (severity == null) {
            return TaskPriority.MEDIUM;
        }
        return switch (severity) {
            case CRITICAL -> TaskPriority.CRITICAL;
            case HIGH -> TaskPriority.HIGH;
            case MEDIUM -> TaskPriority.MEDIUM;
            case LOW -> TaskPriority.LOW;
        };
    }
}
