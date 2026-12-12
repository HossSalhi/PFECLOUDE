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
| **Déploiement du frontend par le CD, réussi** | Run CD `48905623557` (statut mesuré sur le cluster : image `pfe-frontend:0.0.0-ci.14-15d11f9`, 3 pods prêts, sonde interne et NodePort `:30880` à 200) |
| **Déploiement du backend par le CD, réussi** | Run CD `48906724631`, statut `success` lu sur l'API GitHub ; image `pfe-backend:ci.19-15d11f9`, 3 pods prêts, santé `UP`, base PostgreSQL à 2/2 |
| **Retour arrière automatique, observé en réel** | Run CD `48904427476` : mise à jour progressive du frontend réussie, sonde de santé en échec, job en échec ; l'image du cluster est revenue à `pfe-frontend:1.11.0-0c04176` (3/3) |

**Défaut trouvé grâce à ce premier échec** : la sonde de santé du frontend interrogeait `localhost`, qui résout en IPv6 (`::1`)
alors que nginx n'écoute qu'en IPv4 (`Connection refused`). Corrigé dans `59787fc` (`127.0.0.1` avec `curl`), puis éprouvé par le
déploiement réussi `48905623557`.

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
| Version affichée du frontend | Le tag de l'image CI indique `0.0.0` (version de `frontend/package.json` non mise à jour) |
| Actions GitHub sur Node 20 | Avertissements de dépréciation pour `checkout`, `setup-*`, `download-artifact` ; aucun effet aujourd'hui |
| Surveillance après déploiement | Prometheus, Grafana et le détecteur HELIOS existent, mais ne sont pas reliés au pipeline |
| Un seul runner | Le runner est sur le nœud maître `.153` : si ce nœud est arrêté, le CD est indisponible (la CI ne l'est pas) |

## Formulation pour le rapport et la soutenance

« Pipeline CI/CD opérationnel : l'intégration continue s'exécute automatiquement à chaque push (tests, construction des images,
rapport de vulnérabilités, archivage) ; le déploiement continu est réalisé par un runner installé dans le réseau du laboratoire,
déclenché manuellement, avec importation de l'image sur les 3 nœuds, mise à jour progressive, contrôle de santé et retour
arrière automatique (observé en conditions réelles). »

À éviter : « déploiement entièrement automatique » (il est volontairement manuel) et « CI/CD sans intervention ».
