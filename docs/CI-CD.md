# Intégration et déploiement continus de HELIOS

## Vue d'ensemble

```
 push sur main ─► CI (GitHub, machines hébergées) ─► archive d'image (artefact) ─► CD (runner dans le réseau) ─► cluster
                  Backend CI / Frontend CI / Ops tools CI     image-backend / image-frontend      approbation humaine      3 nœuds
```

| Workflow | Fichier | Déclencheur | Rôle |
|---|---|---|---|
| Backend CI | `.github/workflows/backend-ci.yml` | push / PR sur `main` (chemins backend) | Compilation + tests (PostgreSQL de service). Sur `main` : image Jib (sans démon Docker), analyse Trivy, archive `image-backend` |
| Frontend CI | `.github/workflows/frontend-ci.yml` | push / PR sur `main` (chemin `frontend/`) | `npm ci`, build de production, tests Karma. Sur `main` : image nginx, analyse Trivy, archive `image-frontend` |
| Ops tools CI | `.github/workflows/ops-ci.yml` | push / PR (`scripts/helios-ops`, `scripts/ci`) | Tests Python (un processus par fichier) et syntaxe des scripts shell |
| CD | `.github/workflows/cd.yml` | succès de Backend/Frontend CI sur `main`, ou manuel | Importe l'archive sur les 3 nœuds, `kubectl set image`, `rollout status`, santé interne, retour arrière automatique |

Le laboratoire est **isolé et sans registre d'images** : les images circulent sous forme d'archives (`ctr images import`), comme
dans le script de livraison historique (`scripts/helios-ops/build-deploy-backend.sh`). GitHub ne peut pas joindre le
réseau `192.168.148.x` : c'est un **runner auto-hébergé** installé dans ce réseau qui appelle GitHub (aucun port entrant).

## Garde-fous

- **Approbation humaine** : le job de déploiement utilise l'environnement GitHub `production`. Avec des relecteurs obligatoires,
  rien n'est déployé tant qu'une personne n'a pas approuvé.
- **Retour arrière automatique** : si le déploiement progressif ou la santé interne échoue, `kubectl rollout undo` est exécuté
  et le job échoue (diagnostic affiché dans le journal).
- **Aucune action hors catalogue** : `scripts/ci/deploy-k8s.sh` n'accepte que `backend` ou `frontend` et une référence d'image sans caractère shell.
- Permissions minimales (`contents: read`), annulation des exécutions redondantes, délais maximum par job.

## Mise en place (une seule fois, par le propriétaire du dépôt)

1. **Environnement** : GitHub > Settings > Environments > `production` > *Required reviewers* (vous).
2. **Runner auto-hébergé** sur le nœud maître (192.168.148.153) :
   ```bash
   scp scripts/setup-github-runner.sh kube@192.168.148.153:/tmp/
   ssh kube@192.168.148.153 "bash /tmp/setup-github-runner.sh"
   ```
   Le jeton d'enregistrement s'obtient dans Settings > Actions > Runners > *New self-hosted runner* (valable une heure).
   Étiquette attendue : `kubernetes-master`. Le runner consomme environ 150 Mo : à vérifier sur ce laboratoire à mémoire limitée.
3. **Droits sur les nœuds** : l'utilisateur du runner (`kube`) doit pouvoir joindre les 3 nœuds par SSH sans mot de passe et exécuter
   `sudo ctr` : soit `sudo` sans mot de passe pour `ctr`, soit le secret de dépôt `NODE_SUDO_PASS`.
4. **Sécurité des déclencheurs** : n'activez pas l'exécution du runner sur des pull requests de dépôts tiers
   (Settings > Actions > General > *Fork pull request workflows*), car un runner auto-hébergé exécute le code qu'on lui confie.

## Déploiement manuel d'une image déjà construite

Actions > *CD (déploiement HELIOS)* > *Run workflow* : choisir le composant et l'identifiant du run CI (dans l'URL du run).

## Ce qui est prouvé et ce qui ne l'est pas (12 décembre 2026)

| Élément | État |
|---|---|
| Syntaxe YAML des 4 workflows, syntaxe des scripts shell | Vérifiée localement |
| `deploy-k8s.sh` en mode `DRY_RUN=1` (séquence des commandes, refus d'une référence invalide) | Vérifié localement |
| Tests d'exploitation Python | 42 fichiers sur 44 réussis localement ; 2 échecs antérieurs à la CI, déclarés « connus » dans `ops-ci.yml` |
| `npm ci` | Échoue sans `--legacy-peer-deps` (verrou non synchronisé) : option ajoutée au workflow et déjà présente dans le Dockerfile |
| Exécution réelle sur GitHub (runs verts), build Jib/Docker en CI, runner enregistré, déploiement réel par le CD | **Non encore prouvé** : à constater après le premier push et l'enregistrement du runner |

Ne pas écrire « CI/CD en production » avant d'avoir un run vert de chaque workflow et un déploiement par le CD approuvé et réussi.
