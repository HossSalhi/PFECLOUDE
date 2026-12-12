# Démarche DevOps du projet HELIOS

Ce document relie chaque phase du cycle DevOps aux éléments **réellement présents** dans le dépôt et le cluster, et
distingue ce qui est en place de ce qui reste à produire par l'usage. Il ne revendique rien qui ne soit vérifiable.

## 1. Cycle DevOps et éléments du projet

| Phase | Élément en place | Où le vérifier |
|---|---|---|
| **Planifier** | Modèles d'issues « Anomalie » et « Évolution » ; tableau de suivi (à créer, voir § 3) | `.github/ISSUE_TEMPLATE/` |
| **Coder** | Git, branches, commits au format *Conventional Commits*, modèle de PR, propriétaires du code | `CONTRIBUTING.md`, `.github/pull_request_template.md`, `.github/CODEOWNERS` |
| **Construire** | Jib (backend), nginx (frontend), archives d'images versionnées par run et par commit | `backend-ci.yml`, `frontend-ci.yml` |
| **Tester** | 327 tests frontend, tests backend sur H2, tests d'exploitation Python ; couverture affichée dans le résumé du run | Actions > Frontend CI > résumé |
| **Sécuriser** | CodeQL (Java, TypeScript, workflows), Trivy (rapport), Dependabot (Maven, npm, actions) | `codeql.yml`, Security > Code scanning |
| **Livrer** | Release par tag `vX.Y.Z`, notes générées | `release.yml` |
| **Déployer** | CD par runner interne, importation sur 3 nœuds, mise à jour progressive, retour arrière automatique | `cd.yml`, `scripts/ci/deploy-k8s.sh` |
| **Exploiter** | Kubernetes à 3 nœuds en haute disponibilité, base PostgreSQL à 2 instances, auto-rallumage | `infra/`, `docs/` |
| **Surveiller** | Prometheus, Grafana, détecteur d'incidents, remédiation automatique par Camunda | supervision HELIOS |
| **Retour d'expérience** | Un incident détecté devient une action corrective, puis une mesure dans la supervision | module incidents |

## 2. Preuves d'exécution du pipeline

Voir `docs/CI-CD.md` (« Preuves d'exécution réelle ») : CI verte backend et frontend, deux déploiements réussis par le CD
(`48906724631` backend ; frontend déployé et vérifié sur le contenu de la page après la correction de l'image, PR #16) et un
retour arrière automatique observé (`48904427476`). Le premier déploiement du frontend (`48905623557`) servait une image défectueuse :
voir l'incident dans `docs/CI-CD.md`.

Preuves du flux de travail DevOps, constatées le 12 décembre 2026 :

| Pratique | Preuve vérifiable |
|---|---|
| Flux par branche et pull request | PR **#10** (version du frontend), **#11** (section du rapport), **#14** (diagnostic de l'image Jib), chacune avec CI verte avant fusion |
| Protection de `main` | Ruleset `protection-main` actif ; un push direct a été **refusé** par GitHub (`GH013 : Changes must be made through a pull request`) |
| Version publiée | Tag annoté `v1.0.0` et release GitHub « HELIOS v1.0.0 », workflow `Release` réussi |
| Suivi automatique des dépendances | 9 PR ouvertes par Dependabot ; 3 correctifs backend fusionnés après CI verte : **#3** et **#1** (`httpcore5`), **#5** (`bcpkix`) |
| Détection d'une régression par la CI | Après la fusion de #1, l'image Jib a échoué sur `main` (tests verts) ; la PR **#14** a rendu la cause lisible ; le run suivant sur `main` était vert : panne passagère, et non défaut de la mise à jour |
| Mise à jour refusée par la CI | Les PR **#9, #7, #8** (Angular, Karma) ont une CI frontend en échec : elles ne sont pas fusionnées |
| Analyse de sécurité | CodeQL (Java, TypeScript, workflows) vert sur les PR ; « No new alerts » sur la PR #14 |
| Planification | Tableau de projet « HELIOS - suivi » ; issues créées avec le modèle « Évolution », dont une fermée après réalisation (alertes de sécurité) |

## 3. Réglages GitHub (état au 12 décembre 2026)

Ces réglages ne se font pas depuis le dépôt : ils sont dans l'interface GitHub.

| Réglage | État |
|---|---|
| Protection de `main` (ruleset `protection-main` : pull request obligatoire, force push et suppression interdits, liste de contournement vide) | **Actif, éprouvé** par le rejet d'un push direct |
| Dependency graph, Dependabot alerts, alertes de logiciels malveillants | **Activés** |
| Push protection (blocage des secrets) | **Activée** |
| CodeQL | **Actif** (workflow `codeql.yml`) |
| Dependabot security updates | Non confirmé : à vérifier dans Settings > Advanced Security |
| Tableau de suivi (Projects) | **Créé**, avec cartes « À faire », « En cours » et « Terminé » |
| Étiquettes `dependencies`, `backend`, `frontend`, `ci` | À créer : Dependabot signale leur absence |
| Contrôles de statut obligatoires avant fusion | Non requis : la CI s'exécute sur chaque PR, mais n'est pas imposée par la règle |
| Relecteurs obligatoires sur l'environnement `production` | Non disponibles : le CD reste déclenché à la main |
| Milestones par itération | Non créés |

## 4. Ce qui ne peut pas être affirmé aujourd'hui

| Pratique | État |
|---|---|
| Revue de code par un tiers | Non : projet individuel ; l'auto-relecture est tracée par la liste de la PR |
| Historique de pull requests | Récent seulement : les pull requests datent du 12 décembre 2026 ; les commits antérieurs ont été poussés directement sur `main` |
| Sprints et tableau Kanban | Tableau créé le 12 décembre 2026, avec peu d'historique ; pas de sprints datés ni de milestones |
| Déploiement entièrement automatique | Non : volontairement manuel |
| GitOps (synchronisation du cluster depuis Git) | Non : trop coûteux en mémoire pour ce laboratoire |
| Infrastructure as code complète (Terraform, Ansible) | Non : scripts et manifestes uniquement |
| Couverture de tests avec seuil bloquant | Non : couverture affichée, sans seuil |
| Analyse Trivy bloquante | Non : rapport informatif |

## 5. Formulation pour la soutenance

« Le projet applique une démarche DevOps : intégration continue automatique à chaque push, analyse de sécurité statique
(CodeQL) et des dépendances (Dependabot), livraison continue par un runner interne avec contrôle de santé et retour arrière
automatique, publication de versions par tag, et boucle de retour par la supervision et la remédiation automatique
des incidents. Le flux de travail par branches et pull requests est documenté et mis en place ; il s'applique aux modifications
à partir de la mise en place. »

À éviter : « méthodologie DevOps complète », « déploiement entièrement automatique », « revue de code systématique ».
