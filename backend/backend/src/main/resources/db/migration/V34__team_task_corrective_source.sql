-- V34 : tâche corrective créée automatiquement quand la remédiation d'un incident échoue (RESOLUTION_FAILED).
-- Additive : élargit seulement la liste des étapes autorisées ; aucune donnée existante n'est modifiée.
-- La tâche naît SANS équipe (team_id NULL) : ce sont les équipes qui se la répartissent (prise en charge manuelle).
ALTER TABLE team_task DROP CONSTRAINT ck_team_task_source;
ALTER TABLE team_task ADD CONSTRAINT ck_team_task_source
    CHECK ((source_incident_id IS NULL AND source_event IS NULL)
           OR (source_incident_id IS NOT NULL AND source_event IS NOT NULL
               AND source_event IN ('DECISION', 'FOLLOW_UP', 'RESUME', 'CORRECTIVE')));
