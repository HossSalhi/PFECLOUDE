package com.orange.pfe.backend.service;

import com.orange.pfe.backend.model.core.Incident;
import com.orange.pfe.backend.model.core.IncidentHistory;
import com.orange.pfe.backend.model.enums.IncidentStatus;
import com.orange.pfe.backend.repository.IncidentHistoryRepository;
import com.orange.pfe.backend.repository.IncidentRepository;
import com.orange.pfe.backend.service.team.CorrectiveTaskService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional
public class IncidentHistoryService {

    private final IncidentRepository incidentRepo;
    private final IncidentHistoryRepository historyRepo;
    private final CorrectiveTaskService correctiveTasks;

    public IncidentHistoryService(IncidentRepository incidentRepo, IncidentHistoryRepository historyRepo,
                                  CorrectiveTaskService correctiveTasks) {
        this.incidentRepo = incidentRepo;
        this.historyRepo = historyRepo;
        this.correctiveTasks = correctiveTasks;
    }

    public void record(Incident incident, IncidentStatus status, String comment) {
        IncidentHistory h = new IncidentHistory();
        // getReferenceById creates a proxy without loading the entity or its lazy collections.
        // Writing the FK directly avoids LazyInitializationException when the caller holds
        // a detached Incident (e.g. Camunda job workers running outside a JPA session).
        h.setIncident(incidentRepo.getReferenceById(incident.getId()));
        h.setStatus(status);
        h.setComment(comment);
        historyRepo.save(h);
        // Échec de la remédiation automatique : une tâche corrective (sans équipe) est créée ; la répartition reste humaine.
        if (status == IncidentStatus.RESOLUTION_FAILED) {
            correctiveTasks.createFor(incident);
        }
    }
}
