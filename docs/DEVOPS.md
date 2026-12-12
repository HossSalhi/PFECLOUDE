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
(`48905623557` frontend, `48906724631` backend) et un retour arrière automatique observé (`48904427476`).

## 3. Réglages à faire dans GitHub (par le propriétaire du dépôt)

Ces réglages ne se font pas depuis le dépôt : ils sont dans l'interface GitHub.

1. **Protéger `main`** : Settings > Branches > *Add branch ruleset* (ou *branch protection rule*) sur `main` :
   - *Require a pull request before merging* ;
   - *Require status checks to pass* : `Build & Test` (Backend CI, Frontend CI) et `Analyse (java-kotlin)` ;
   - *Require conversation resolution before merging* ;
   - interdire les *force pushes*.
2. **Tableau de suivi** : onglet *Projects* > *New project* > modèle *Board* (colonnes À faire / En cours / En revue / Terminé).
   Y rattacher les issues. Créer les étiquettes `bug`, `enhancement`, `dependencies`, `backend`, `frontend`, `ci`.
3. **Sécurité** : Settings > Code security > activer *Dependabot alerts*, *Dependabot security updates* et *Secret scanning*.
4. **Approbation du déploiement** : environnement `production` avec relecteurs obligatoires, si l'offre GitHub le permet
   (ce n'était pas le cas constaté le 12 décembre 2026 : le CD reste donc déclenché à la main).
5. **Itérations** : un *milestone* par itération (objectif, dates, bilan en une demi-page dans la description).

## 4. Ce qui ne peut pas être affirmé aujourd'hui

| Pratique | État |
|---|---|
| Revue de code par un tiers | Non : projet individuel ; l'auto-relecture est tracée par la liste de la PR |
| Historique de pull requests | Non rétroactif : les commits antérieurs sont poussés directement sur `main`. À produire par l'usage à partir de maintenant |
| Sprints et tableau Kanban | Non rétroactifs : à produire par l'usage |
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
