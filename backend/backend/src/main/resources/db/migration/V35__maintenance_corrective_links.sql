-- V35 : maintenance corrective reliée à l'incident d'origine et à la tâche corrective qui l'a fait naître.
-- Additive : deux colonnes nullables (références simples, sans clé étrangère : un incident peut être purgé) et un index.
-- Les maintenances existantes gardent NULL. Une seule maintenance ACTIVE par tâche est garantie par le code.
ALTER TABLE maintenance ADD COLUMN source_incident_id BIGINT;
ALTER TABLE maintenance ADD COLUMN source_task_id BIGINT;
CREATE INDEX idx_maintenance_source_task ON maintenance(source_task_id);
