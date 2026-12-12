# Indicateurs DORA de HELIOS (mesurés le 12 décembre 2026)

Source : historique réel du dépôt (`git log`) et du workflow `cd.yml` (API GitHub, runs `workflow_dispatch`).
**L'échantillon est très petit (une journée, un seul développeur)** : ces chiffres décrivent ce qui s'est passé, ils ne permettent pas de se comparer aux seuils « élite » des études DORA.

## Les quatre indicateurs

| Indicateur | Mesure | Détail et source |
|---|---|---|
| **Fréquence de déploiement** | 4 exécutions réussies du CD le 12 décembre 2026, dont 3 ont changé l'image du cluster | CD `48905623557` (frontend, image défectueuse), `48906724631` (backend), `48922398462` (frontend corrigé), et `48929571437` (même image que le précédent : aucun pod redémarré, utilisé pour éprouver le rapport de supervision). Le lancement `48904427476` a échoué et a été annulé automatiquement |
| **Délai de mise en production** | Environ 5 minutes pour la correction de l'image du frontend | Fusion de la PR #16 à 03:55 (heure locale), déploiement démarré à 03:58 et terminé à 04:00. Inclut la CI de `main` (environ 3 minutes) et le déclenchement manuel |
| **Taux d'échec des changements** | 2 déploiements sur 4 ont causé un problème | `48904427476` : sonde en échec, retour arrière automatique, sans effet visible. `48905623557` : exécution « réussie » mais image servant la page de nginx, détectée tardivement. Les deux premiers lancements automatiques (`48900669646`, `48900754275`) ont échoué avant tout déploiement (accès SSH) |
| **Temps de rétablissement** | Non mesuré avec précision | Incident de l'image nginx : déploiement créé à 00:25 UTC, rétabli par `kubectl rollout undo` après la capture d'écran de l'utilisateur. L'heure exacte du rétablissement n'a pas été relevée ; l'ordre de grandeur est de plusieurs heures |

## Ce que ces chiffres montrent

- Le défaut le plus coûteux (l'image défectueuse) a été détecté **par un humain** et non par le pipeline : le temps de rétablissement est mauvais. Les PR #16 et #18 ferment cette faille : la CI vérifie maintenant le contenu de l'image, et le script de déploiement vérifie la page servie.
- Depuis ces corrections, un déploiement du frontend (`48922398462`) a réussi et a été vérifié sur le titre de la page (service et 3 pods).
- Les échecs des deux premiers lancements ont été corrigés en quelques heures (sonde, accès SSH) : le pipeline a été mis au point par itérations, avec ses échecs conservés dans l'historique.

## Limites de la mesure

- Une seule journée : aucune tendance ne peut être tirée.
- Le déploiement est déclenché à la main : la fréquence dépend de la décision du développeur, pas d'un flux automatique.
- Le délai commence à la fusion de la PR, pas au premier commit de la branche.
- Le temps de rétablissement n'est pas chiffré : il faudrait relever l'heure du retour arrière à chaque incident.

## Pour mesurer correctement à l'avenir

1. Relever l'heure de détection et l'heure de rétablissement de chaque incident (dans l'issue correspondante).
2. Recalculer ces indicateurs une fois par itération (milestone).
3. Ne comparer qu'avec ses propres mesures précédentes.
