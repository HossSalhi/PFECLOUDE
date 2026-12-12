# Intégration et déploiement continus de HELIOS

## Vue d'ensemble

```
 push sur main ─► CI (GitHub, machines hébergées) ─► archive d'image (artefact) ─► CD (runner dans le réseau) ─► cluster
                  Backend CI / Frontend CI / Ops tools CI     image-backend / image-frontend      déclenchement manuel       3 nœuds
```

| Workflow | Fichier | Déclencheur | Rôle |
|---|---|---|---|
| Backend CI | `.github/workflows/backend-ci.yml` | push / PR sur `main` (chemins backend) | Compilation + tests (base H2 en mémoire). Sur `main` : image Jib (sans démon Docker), rapport Trivy (non bloquant), archive `image-backend` |
| Frontend CI | `.github/workflows/frontend-ci.yml` | push / PR sur `main` (chemin `frontend/`) | `npm ci`, build de production, tests Karma. Sur `main` : image nginx, rapport Trivy (non bloquant), archive `image-frontend` |
| Ops tools CI | `.github/workflows/ops-ci.yml` | push / PR (`scripts/helios-ops`, `scripts/ci`) | Tests Python (un processus par fichier) et syntaxe des scripts shell |
| CD | `.github/workflows/cd.yml` | **manuel uniquement** (`workflow_dispatch`) | Importe l'archive sur les 3 nœuds, `kubectl set image`, `rollout status`, santé interne, retour arrière automatique |

Le laboratoire est **isolé et sans registre d'images** : les images circulent sous forme d'archives (`ctr images import`), comme
dans le script de livraison historique (`scripts/helios-ops/build-deploy-backend.sh`). GitHub ne peut pas joindre le
réseau `192.168.148.x` : c'est un **runner auto-hébergé** installé dans ce réseau qui appelle GitHub (aucun port entrant).

## Garde-fous

- **Déclenchement manuel du CD** : le déclenchement automatique après la CI (`workflow_run`) a été retiré, car
  l'environnement GitHub `production` n'a pas de relecteurs obligatoires (voir « Limites »). Rien n'est déployé sans un clic
  explicite sur *Run workflow*.
- **Retour arrière automatique** : si le déploiement progressif ou la santé interne échoue, `kubectl rollout undo` est exécuté
  et le job échoue (diagnostic affiché dans le journal).
- **Aucune action hors catalogue** : `scripts/ci/deploy-k8s.sh` n'accepte que `backend` ou `frontend` et une référence d'image sans caractère shell.
- **Mise à jour sans surcoût mémoire** : le backend utilise `maxSurge: 0` et `maxUnavailable: 1` ; 2 pods sur 3 restent en service.
- Permissions minimales (`contents: read`), annulation des exécutions redondantes, délais maximum par job.

## Mise en place (une seule fois, par le propriétaire du dépôt)

1. **Runner auto-hébergé** sur le nœud maître (192.168.148.153), service systemd `actions.runner.HossSalhi-PFECLOUDE.kubernetes-master`,
   étiquette `kubernetes-master`. Le jeton d'enregistrement s'obtient dans Settings > Actions > Runners > *New self-hosted runner*
   (valable une heure, usage unique). Script : `scripts/setup-github-runner.sh`.
2. **Droits sur les nœuds** : l'utilisateur du runner (`kube`) exécute `sudo ctr` sans mot de passe sur les 3 nœuds. Le nœud qui porte
   le runner (`.153`) est détecté par le script et importe l'image **directement**, sans SSH vers lui-même ; `.158` et `.155`
   sont atteints par SSH par clé.
3. **Clés d'hôte SSH** : si un nœud est recréé, supprimer l'ancienne entrée dans `~/.ssh/known_hosts` de `.153`
   (`ssh-keygen -R <adresse>`) après avoir vérifié l'empreinte de la clé du nœud.
4. **Sécurité des déclencheurs** : le dépôt est public ; dans Settings > Actions > General, exiger l'approbation des contributeurs
   extérieurs avant toute exécution, car un runner auto-hébergé exécute le code qu'on lui confie.

## Déployer une image déjà construite

Actions > *CD (déploiement HELIOS)* > *Run workflow* : choisir le composant (`backend` ou `frontend`) et l'identifiant du run CI
qui contient l'archive (nombre à la fin de l'adresse du run).

## Preuves d'exécution réelle (11-12 décembre 2026)

| Élément | Preuve |
|---|---|
| CI backend verte (tests, image Jib, archive) | Run Backend CI `48900444215`, commit `15d11f9` |
| CI frontend verte (327 tests Karma, build, image nginx, archive) | Run Frontend CI `48900444162`, commit `15d11f9` |
| CI des outils d'exploitation verte | Run Ops tools CI, commit `df42127` |
| Runner auto-hébergé enregistré et actif | Service systemd actif sur `.153`, étiquette `kubernetes-master` |
| ~~Déploiement du frontend par le CD~~ **déploiement techniquement réussi, mais image défectueuse** | Run CD `48905623557` : image `pfe-frontend:0.0.0-ci.14-15d11f9`, 3 pods prêts, codes HTTP à 200, **mais la page servie était l'accueil par défaut de nginx** (voir « Incident »). Rétabli sur `1.11.0-0c04176` |
| **Déploiement du frontend par le CD, réussi et vérifié sur le contenu** | Déclenché à la main le 12 décembre 2026 avec l'archive du run Frontend CI `48922048459` : image `pfe-frontend:1.11.0-ci.25-39726af`, 3 pods prêts ; le service `:30880` **et chacun des 3 pods** servent le titre « HELIOS — Supervision & Auto-remédiation — Orange Tunisie » (run CD `48922398462`, statut `success` lu sur l'API GitHub, et état mesuré sur le cluster) |
| **Déploiement du backend par le CD, réussi** | Run CD `48906724631`, statut `success` lu sur l'API GitHub ; image `pfe-backend:ci.19-15d11f9`, 3 pods prêts, santé `UP`, base PostgreSQL à 2/2 |
| **Retour arrière automatique, observé en réel** | Run CD `48904427476` : mise à jour progressive du frontend réussie, sonde de santé en échec, job en échec ; l'image du cluster est revenue à `pfe-frontend:1.11.0-0c04176` (3/3) |

**Défaut trouvé grâce à ce premier échec** : la sonde de santé du frontend interrogeait `localhost`, qui résout en IPv6 (`::1`)
alors que nginx n'écoute qu'en IPv4 (`Connection refused`). Corrigé dans `59787fc` (`127.0.0.1` avec `curl`), puis éprouvé par le
déploiement `48905623557` (voir l'incident ci-dessous : ce déploiement n'a prouvé que la sonde, pas la qualité de l'image).

### Incident : image du frontend servant la page par défaut de nginx

| | |
|---|---|
| Constat | Après le déploiement `48905623557`, le service répondait 200 mais servait « Welcome to nginx! » à la place de l'application |
| Cause | Le `Dockerfile` copiait `dist/frontend` ; Angular 22 écrit l'application dans `dist/frontend/browser`, donc `index.html` n'était pas à la racine servie par nginx |
| Pourquoi la CI ne l'a pas vu | La CI vérifiait la construction de l'image, pas son contenu ; la sonde de santé du CD ne vérifiait que le code HTTP |
| Action immédiate | `kubectl rollout undo` vers la révision `1.11.0-0c04176` : le service a de nouveau servi HELIOS (3/3) |
| Correction | PR **#16** : copie de `dist/frontend/browser` ; l'étape « Verify image content » de Frontend CI échoue si `index.html` est la page par défaut de nginx ou ne contient pas « HELIOS » ; elle s'exécute aussi sur les pull requests |
| Preuve de la correction | Contrôle de contenu vert sur la PR #16 (run `48921765287`) puis sur `main` (run `48922048459`), et déploiement vérifié sur le titre de la page (pods et service) |
| Durée du défaut en production | Plusieurs heures : du déploiement `48905623557` (run créé le 12 décembre 2026 à 00:25 UTC) jusqu'au retour arrière, déclenché après une capture de la page d'accueil de nginx faite par l'utilisateur. L'heure exacte du rétablissement n'a pas été relevée |

Leçon : un déploiement doit être validé sur le **contenu servi**, pas seulement sur un code HTTP 200. La PR **#18** ajoute cette
vérification à `scripts/ci/deploy-k8s.sh` : pour le frontend, après la sonde interne, la page servie par le nouveau pod doit contenir
« HELIOS » et ne pas être l'accueil de nginx, sinon le retour arrière automatique existant se déclenche. Ce contrôle a été validé sur des
pages simulées et par une lecture réelle d'un pod ; **son chemin d'échec n'a pas été joué en réel** (il faudrait déployer volontairement
une image fausse).

Autres corrections apportées pendant la mise au point : 16 tests frontend dont la simulation de `TeamService.toDispatchTasks`
manquait ; surcharge PostgreSQL retirée du workflow backend (les tests utilisent H2) ; version inexistante de `trivy-action`
(`v0.33.1` utilisée) ; rapport Trivy rendu non bloquant (la base de vulnérabilités peut être indisponible).

## Limites connues (à ne pas masquer)

| Limite | Détail |
|---|---|
| Pas de relecteurs obligatoires sur `production` | L'environnement existe, mais GitHub indique « aucune protection » ; le CD est donc **manuel** plutôt qu'approuvé par un relecteur |
| Analyse Trivy non bloquante | Elle produit un rapport ; elle n'empêche pas la livraison |
| Tests d'exploitation | 7 modules Python déclarés « connus en échec » dans `ops-ci.yml` (échecs antérieurs à la CI : fichiers non suivis, dates figées, hôte Windows) ; ils produisent un avertissement et ne bloquent pas |
| `npm ci` | Exige `--legacy-peer-deps` (verrou non synchronisé), option présente dans le workflow et le Dockerfile |
| Version affichée du frontend | Corrigée par la PR #10 : le tag de l'image CI indique désormais `1.11.0` |
| Sonde de santé du CD | Code HTTP 200 pour le frontend et le backend ; pour le frontend, le contenu de la page est aussi contrôlé depuis la PR #18. Le contenu des réponses du backend n'est pas contrôlé (seul `/actuator/health` est interrogé) |
| Actions GitHub sur Node 20 | Avertissements de dépréciation pour `checkout`, `setup-*`, `download-artifact` ; aucun effet aujourd'hui |
| Surveillance après déploiement | Depuis la PR #21, le CD ajoute une étape non bloquante qui relève dans Prometheus (`192.168.148.160:9090`) les réplicas disponibles et les cibles actives, et les écrit dans le résumé du run. Elle ne déclenche aucun retour arrière : c'est un rapport. **Éprouvée dans un vrai run** : CD `48929571437` (résumé : 3 / 3 réplicas, 24 cibles actives, 1 inactive : Loki, sans lien avec le déploiement). Ce run redéployait l'image déjà en place : aucun pod n'a été redémarré |
| Couverture de code | Le backend mesure la couverture avec JaCoCo : le résumé du run affiche le nombre de tests exécutés (rapports surefire) et les taux de lignes, de branches et d'instructions, et le rapport HTML est joint au run (artefact `backend-coverage`). Le frontend génère sa couverture avec Karma. **Aucun seuil n'est imposé** : la couverture est affichée, elle ne bloque pas. **Première mesure (Backend CI, run `48934287787`, commit `a3da0bd`)** : 1 131 tests exécutés (0 échec, 0 erreur, 1 ignoré) ; couverture de 61,7 % des lignes (10 621 sur 17 207), 50,7 % des branches et 65,5 % des instructions. **Deuxième mesure (Backend CI, run n° 38, commit `00603b5`, après les PR #25 et #26)** : 1 202 tests exécutés (0 échec, 0 erreur, 1 ignoré) ; 64,0 % des lignes (11 015 sur 17 207), 52,2 % des branches (4 902 sur 9 382) et 67,3 % des instructions : +71 tests et +2,3 points de lignes. L'écart avec la première mesure vient des tests ajoutés sur `AuthController`, `CamundaWorkflowRecoveryService` et les gardes de `KubernetesRemediationExecutor` (les appels à l'API Kubernetes de cette classe ne sont pas testés). L'analyse SonarCloud est préparée (`.github/workflows/sonar.yml`) mais désactivée tant que `SONAR_ENABLED` n'est pas `true`. Ces taux mesurent le code exécuté par les tests, pas la qualité des vérifications. Le backend est testé sur H2 : aucune couverture par des tests d'intégration PostgreSQL n'est comptée ici |
| Scan Trivy du backend | Le même run affiche une erreur « exit code 1 » sous « Image Jib (archive) » alors que le run est réussi et que l'archive est produite : c'est vraisemblablement l'étape Trivy (non bloquante) qui a échoué, mais la cause n'a pas été lue dans les journaux. À vérifier avant de présenter le scan comme fonctionnel |
| Un seul runner | Le runner est sur le nœud maître `.153` : si ce nœud est arrêté, le CD est indisponible (la CI ne l'est pas) |

## Formulation pour le rapport et la soutenance

« Pipeline CI/CD opérationnel : l'intégration continue s'exécute automatiquement à chaque push (tests, construction des images,
rapport de vulnérabilités, archivage) ; le déploiement continu est réalisé par un runner installé dans le réseau du laboratoire,
déclenché manuellement, avec importation de l'image sur les 3 nœuds, mise à jour progressive, contrôle de santé et retour
arrière automatique (observé en conditions réelles). »

À éviter : « déploiement entièrement automatique » (il est volontairement manuel) et « CI/CD sans intervention ».
