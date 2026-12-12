# Contribuer à HELIOS

Ce document décrit le flux de travail du projet : de l'idée au déploiement. Il s'applique à toute modification.

## 1. Flux de travail (de l'idée à la production)

```
ticket (issue) ─► branche ─► commits ─► pull request ─► CI verte ─► relecture ─► fusion dans main
                                                                                      │
                                      release (tag vX.Y.Z) ◄── déploiement (CD, manuel) ◄┘
```

1. **Ticket.** Toute modification part d'une *issue* (modèle « Anomalie » ou « Évolution ») avec des critères d'acceptation.
2. **Branche** depuis `main`, nommée `<type>/<sujet-court>` : `feature/…`, `fix/…`, `ops/…`, `docs/…`, `ci/…`.
3. **Commits** au format *Conventional Commits* (déjà utilisé dans l'historique) :
   `feat(tasks): …`, `fix(cd): …`, `test(frontend): …`, `ci: …`, `docs: …`, `refactor: …`.
   Le corps explique le **pourquoi**. Un commit = un changement logique.
4. **Pull request** vers `main`, avec le modèle fourni (objet, vérifications, impact sur le cluster, retour arrière).
   Référencer le ticket : `closes #N`.
5. **CI verte obligatoire** : Backend CI, Frontend CI, Ops tools CI (selon les fichiers touchés) et CodeQL.
6. **Relecture** par le propriétaire du code (`.github/CODEOWNERS`). Pour un projet à une personne, la relecture est
   une auto-relecture documentée dans la PR (liste « Vérifications »).
7. **Fusion** en *squash* : un commit propre par PR sur `main`.
8. **Déploiement** : Actions > *CD (déploiement HELIOS)* > *Run workflow* (composant + identifiant du run CI).
9. **Version** : `git tag vX.Y.Z && git push origin vX.Y.Z` publie une *release* avec notes générées (`release.yml`).

## 2. Définition de « terminé »

- Tests écrits ou justifiés, CI verte
- Aucun secret dans le diff (mot de passe, jeton, clé)
- Documentation à jour si le comportement change
- Impact sur le cluster et retour arrière indiqués dans la PR
- Après déploiement : santé vérifiée (le script de CD le fait) et supervision sans nouvelle alerte

## 3. Règles de sécurité

- **Jamais de secret dans Git.** Les secrets vivent dans Kubernetes (`Secret`) ou dans les *secrets* GitHub.
- Ne pas désactiver un test pour « faire passer » la CI : corriger la cause, ou déclarer l'échec connu avec une raison écrite.
- Dépendances : les mises à jour arrivent par Dependabot (pull requests hebdomadaires) ; les fusionner seulement CI verte.
- Les modifications de `.github/workflows/` et `scripts/ci/` exigent une relecture attentive : elles s'exécutent sur le runner du nœud maître.

## 4. Contraintes du laboratoire

Les nœuds ont peu de mémoire (environ 1 Go libre). Avant un déploiement : vérifier que le cluster est sain
(`kubectl get nodes`, base PostgreSQL à 2/2) et ne lancer qu'**un** déploiement à la fois.

## 5. Retour arrière

- Déploiement : automatique en cas d'échec de santé (`kubectl rollout undo` dans `scripts/ci/deploy-k8s.sh`).
- Après coup : relancer le CD avec le `run_id` d'une CI précédente, ou `kubectl -n pfe rollout undo deploy/<composant>`.
- Code : `git revert <commit>` via une PR.

Voir aussi `docs/CI-CD.md` (pipeline) et `docs/DEVOPS.md` (démarche DevOps et preuves).
