# SonarQube local

1. Démarrer Docker Desktop, puis dans un terminal :
   `wsl -d docker-desktop sysctl -w vm.max_map_count=262144`
2. `docker compose -f infra/sonarqube/docker-compose.yml up -d` ; attendre 1 à 2 minutes ; ouvrir http://localhost:9000
   (admin / admin, à changer immédiatement).
3. Créer le projet : « Create a local project », clé `helios-backend`, puis « Generate a token » (ne jamais le commiter).
4. Analyser (depuis `backend/backend`, après avoir vérifié qu'il reste au moins 2 500 Mo de RAM libre) :
   `bash mvnw -B clean verify org.sonarsource.scanner.maven:sonar-maven-plugin:sonar -Dsonar.host.url=http://localhost:9000 -Dsonar.projectKey=helios-backend -Dsonar.token=<jeton> -Dsonar.coverage.jacoco.xmlReportPaths=target/site/jacoco/jacoco.xml`
5. Arrêt : `docker compose -f infra/sonarqube/docker-compose.yml down` (données conservées).

Un runner GitHub ne peut pas joindre `localhost` : ce serveur sert aux analyses lancées depuis ce poste.
