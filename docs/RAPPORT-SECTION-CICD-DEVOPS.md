# Section du rapport : intégration, livraison continues et démarche DevOps

> Texte prêt à reprendre dans le rapport de PFE. Tous les identifiants cités (runs, pull requests, commits) sont
> vérifiables dans l'onglet *Actions* et *Pull requests* du dépôt `HossSalhi/PFECLOUDE`. Dernière vérification : 12 décembre 2026.

## 1. Objectif

Automatiser la vérification et la livraison de HELIOS pour que chaque modification soit compilée, testée, empaquetée puis
déployable sur le cluster de façon reproductible, avec un retour arrière automatique en cas d'échec.

## 2. Contrainte du laboratoire

Le cluster (`192.168.148.x`) est **isolé d'Internet** et ne dispose d'**aucun registre d'images**. GitHub ne peut donc pas
y déployer directement. Le pipeline est séparé en deux parties :

- **Intégration continue (CI)** sur les machines hébergées par GitHub : compilation, tests, construction de l'image, archivage ;
- **Déploiement continu (CD)** par un **runner auto-hébergé** installé sur le nœud maître : il appelle GitHub (aucun port
  entrant) et importe l'archive de l'image sur les trois nœuds.

## 3. Architecture du pipeline

```
 push / pull request ─► CI (GitHub) ─► archive de l'image ─► CD (runner sur le nœud maître) ─► cluster (3 nœuds)
   Backend CI, Frontend CI,            image-backend /          import sur 3 nœuds, mise à jour progressive,
   Ops tools CI, CodeQL                image-frontend           contrôle de santé, retour arrière automatique
```

| Étape | Outil | Résultat |
|---|---|---|
| Compilation et tests backend | Maven, Java 17, base H2 en mémoire | Run vert |
| Compilation et tests frontend | Angular 22, Karma/Jasmine | 327 tests, run vert |
| Tests des outils d'exploitation | Python (`unittest`, un processus par fichier) | Run vert |
| Construction des images | Jib (backend, sans démon Docker), Docker + nginx (frontend) | Archives `image-backend`, `image-frontend` |
| Sécurité | CodeQL (analyse statique), Trivy (rapport), Dependabot | CodeQL vert sur les pull requests de dépendances |
| Déploiement | `scripts/ci/deploy-k8s.sh` via le workflow `cd.yml` | Voir § 4 |
| Version publiée | Workflow `release.yml` déclenché par un tag `vX.Y.Z` | Prévu, première version à publier |

## 4. Preuves d'exécution réelle

| Constat | Identifiant vérifiable |
|---|---|
| CI backend verte (tests, image Jib, archive) | Backend CI, run `48900444215` |
| CI frontend verte (327 tests, build, image nginx) | Frontend CI, run `48900444162` |
| Déploiement du frontend par le CD, réussi et vérifié sur le contenu de la page | Archive du run Frontend CI `48922048459` ; image `1.11.0-ci.25-39726af`, 3 pods, titre HELIOS servi par chaque pod |
| Premier déploiement du frontend : image défectueuse, rétablie | CD, run `48905623557` (page par défaut de nginx servie) ; rétabli sur `1.11.0-0c04176` ; corrigé par la PR #16 |
| Déploiement du backend par le CD, réussi | CD, run `48906724631` (statut `success`) |
| **Retour arrière automatique observé** | CD, run `48904427476` : la sonde de santé a échoué, l'image du cluster est revenue à la version précédente |
| Flux par pull request | Pull request **#10**, CI verte avant fusion, fusionnée (commit `1893e27`) |
| CI sur `main` après fusion | Frontend CI, run `48911843697`, vert, archive `image-frontend` produite |
| Suivi automatique des dépendances | Pull requests ouvertes par Dependabot (#1 à #9) |

**Un échec instructif.** Le premier déploiement du frontend (`48904427476`) a réussi la mise à jour progressive mais échoué
à la sonde de santé : celle-ci interrogeait `localhost`, qui résolvait en IPv6 (`::1`) alors que nginx n'écoute qu'en IPv4.
Le script a rétabli l'ancienne image, le cluster est resté disponible (3 pods sur 3). La sonde a été corrigée (`127.0.0.1`),
puis le déploiement suivant (`48905623557`) a réussi techniquement. Ce cas montre que le retour arrière et le diagnostic fonctionnent.

**Un défaut découvert après coup.** Ce déploiement servait en réalité la page d'accueil de nginx : le `Dockerfile` copiait
`dist/frontend` alors qu'Angular 22 écrit l'application dans `dist/frontend/browser`. La sonde de santé ne vérifiait que le code
HTTP (200). Le défaut a été repéré par une capture d'écran, la version `1.11.0` a été rétablie par `kubectl rollout undo`,
puis la PR **#16** a corrigé le `Dockerfile` et ajouté à la CI un contrôle du contenu de l'image (il échoue si la page est celle
de nginx). Le déploiement suivant a été vérifié sur le titre de la page servie par chaque pod. Leçon : valider un déploiement
sur le contenu servi et non sur un simple code 200.

**Une panne de CI détectée et traitée par le flux.** Après la fusion de la mise à jour `httpcore5-h2` (PR #1), la
construction de l'image Jib a échoué sur `main` alors que les tests passaient. La cause n'était pas lisible sans les journaux
bruts : la PR **#14** a fait afficher les erreurs en annotation. Le run suivant sur `main` était vert (image `image-backend`
produite, 221 Mo) : il s'agissait d'une panne passagère, et pas d'un défaut de la dépendance. La mise à jour `bcpkix` (PR #5)
a ensuite été fusionnée après CI verte, y compris l'image Jib.

**Preuves du flux de travail (12 décembre 2026).**

| Constat | Preuve |
|---|---|
| Pull requests fusionnées après CI verte | #10, #11, #14 ; mises à jour de dépendances #3, #1, #5 |
| `main` protégée | Ruleset `protection-main` ; un push direct a été refusé par GitHub (`GH013 : Changes must be made through a pull request`) |
| Version publiée | Tag annoté `v1.0.0` et release GitHub « HELIOS v1.0.0 » |
| Mises à jour risquées bloquées par la CI | PR #9, #7, #8 (Angular, Karma) : CI frontend en échec, non fusionnées |
| Sécurité | CodeQL actif, Dependabot (alertes et mises à jour de version), Dependency graph, blocage des secrets à l'envoi |
| Planification | Tableau « HELIOS - suivi » et issues créées avec les modèles du dépôt |

## 5. Démarche DevOps

| Phase | Mise en œuvre |
|---|---|
| Planifier | Modèles d'issues (anomalie, évolution), tableau de suivi |
| Coder | Git, branches, messages de commit au format *Conventional Commits*, modèle de pull request, `CODEOWNERS` |
| Construire et tester | CI automatique à chaque push et pull request |
| Sécuriser | CodeQL, Dependabot, rapport Trivy |
| Livrer et déployer | Archives versionnées par run et par commit ; CD par runner interne |
| Exploiter | Kubernetes à trois nœuds en haute disponibilité, base PostgreSQL à deux instances |
| Surveiller | Prometheus, Grafana, détecteur d'incidents, remédiation automatique (Camunda) |
| Retour d'expérience | Un incident détecté devient une action corrective, puis une mesure dans la supervision |

## 6. Limites assumées

- **Le déploiement est déclenché à la main** (*continuous delivery* et non *continuous deployment*) : l'environnement
  GitHub `production` n'a pas de relecteurs obligatoires, le déclenchement automatique a donc été retiré par prudence.
- Le projet est **individuel** : la revue de code est une auto-relecture tracée dans la liste de la pull request.
- Le flux par branches et pull requests **s'applique aux modifications faites depuis sa mise en place** ; l'historique
  antérieur a été poussé directement sur `main`.
- L'analyse Trivy est un **rapport informatif**, non bloquant, car la base de vulnérabilités peut être indisponible.
- Il n'y a **ni GitOps ni Terraform** : le coût en mémoire de ces outils dépasse la capacité des nœuds (environ 1 Go libre).
- Le runner est installé sur **un seul nœud** : si le nœud maître est arrêté, le CD est indisponible (la CI ne l'est pas).

## 7. Formulation de conclusion

« Le projet met en œuvre un pipeline d'intégration continue automatique (compilation, 327 tests frontend, tests backend,
construction des images, analyse de sécurité) et un déploiement continu par un runner installé dans le réseau isolé du
laboratoire. Le déploiement, déclenché manuellement, importe les images sur les trois nœuds, effectue une mise à jour
progressive, contrôle la santé de l'application et rétablit automatiquement la version précédente en cas d'échec, ce qui a été
observé en conditions réelles. Ce pipeline s'inscrit dans une démarche DevOps complétée par la supervision et la remédiation
automatique des incidents. »

## 8. Questions probables du jury

**Pourquoi GitHub Actions plutôt que Jenkins ?** Le code est déjà sur GitHub, aucun serveur supplémentaire n'est à héberger,
et le laboratoire manque de mémoire (un serveur Jenkins prendrait 1 à 2 Go). Les étapes sont des scripts réutilisables par
n'importe quel outil.

**Pourquoi le déploiement n'est-il pas automatique ?** L'approbation obligatoire par un relecteur n'était pas disponible sur
le dépôt, et le cluster a une marge mémoire très faible : un déploiement déclenché par erreur peut le déstabiliser.

**Que se passe-t-il si le déploiement échoue ?** Le script restaure l'image précédente (`kubectl rollout undo`) ; cela a été
observé dans le run `48904427476`.

**Comment prouvez-vous que cela fonctionne ?** Par les identifiants de runs ci-dessus, consultables dans GitHub, et par
l'image déployée visible sur le cluster : `kubectl -n pfe get deploy backend frontend -o wide`.
