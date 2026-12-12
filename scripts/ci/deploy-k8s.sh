#!/usr/bin/env bash
# =============================================================================
# HELIOS - Déploiement continu d'une image (backend ou frontend) sur le cluster, SANS registre
# =============================================================================
# Appelé par .github/workflows/cd.yml sur un runner auto-hébergé installé dans le réseau du laboratoire
# (le runner se connecte vers GitHub : aucun port entrant). Reprend la méthode éprouvée du laboratoire :
#   archive d'image -> `ctr images import` sur les 3 nœuds -> `kubectl set image` -> `rollout status`
#   -> santé INTERNE d'un pod -> retour arrière automatique (`rollout undo`) en cas d'échec.
#
# Variables :
#   COMPONENT  backend | frontend                              (obligatoire)
#   IMAGE_TAR  chemin de l'archive (docker save / Jib buildTar) (obligatoire)
#   IMAGE_REF  référence de l'image, ex. pfe-backend:ci.12-ab12cd3 (obligatoire)
#   NS         namespace Kubernetes                             (défaut : pfe)
#   NODES      adresses des nœuds, séparées par des espaces     (défaut : les 3 nœuds du laboratoire)
#   SSH_USER   utilisateur SSH des nœuds                        (défaut : kube)
#   SUDO_PASS  mot de passe sudo des nœuds ; vide = `sudo -n` (sudo sans mot de passe pour ctr)
#   ROLLOUT_TIMEOUT  délai du déploiement progressif            (défaut : 240s)
#   DRY_RUN=1  affiche les commandes sans rien exécuter
# =============================================================================
set -euo pipefail
# Toute erreur non gérée apparaît comme annotation du run GitHub (lisible sans télécharger les journaux).
trap 'echo "::error title=deploy-k8s.sh::échec à la ligne $LINENO (code $?)"' ERR

COMPONENT="${COMPONENT:?COMPONENT (backend|frontend) requis}"
IMAGE_TAR="${IMAGE_TAR:?IMAGE_TAR requis}"
IMAGE_REF="${IMAGE_REF:?IMAGE_REF requis}"
NS="${NS:-pfe}"
NODES="${NODES:-192.168.148.153 192.168.148.158 192.168.148.155}"
SSH_USER="${SSH_USER:-kube}"
ROLLOUT_TIMEOUT="${ROLLOUT_TIMEOUT:-240s}"
DRY_RUN="${DRY_RUN:-0}"

case "$COMPONENT" in
  backend|frontend) ;;
  *) echo "COMPONENT invalide : $COMPONENT (backend ou frontend)" >&2; exit 2 ;;
esac
# Une référence d'image ne contient ni espace ni caractère shell : on refuse tout le reste.
if ! [[ "$IMAGE_REF" =~ ^[A-Za-z0-9._/:@-]+$ ]]; then
  echo "IMAGE_REF invalide : $IMAGE_REF" >&2; exit 2
fi

log() { echo "[$(date +%H:%M:%S)] $*"; }
run() { if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> $*"; else "$@"; fi; }

SSH_OPTS=(-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)

remote_sudo_ctr() { # $1 = nœud
  local node="$1" cmd
  if [ -n "${SUDO_PASS:-}" ]; then
    cmd="sudo -S ctr -n k8s.io images import /tmp/${COMPONENT}-image.tar"
  else
    cmd="sudo -n ctr -n k8s.io images import /tmp/${COMPONENT}-image.tar"
  fi
  if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> ssh ${SSH_USER}@${node} '${cmd}; rm -f /tmp/${COMPONENT}-image.tar'"; return 0; fi
  if [ -n "${SUDO_PASS:-}" ]; then
    printf '%s\n' "$SUDO_PASS" | ssh "${SSH_OPTS[@]}" "${SSH_USER}@${node}" "${cmd}; rm -f /tmp/${COMPONENT}-image.tar" 2>&1 | grep -i -E "unpacking|error" || true
  else
    ssh "${SSH_OPTS[@]}" "${SSH_USER}@${node}" "${cmd}; rm -f /tmp/${COMPONENT}-image.tar" 2>&1 | grep -i -E "unpacking|error" || true
  fi
}

[ "$DRY_RUN" = "1" ] || [ -s "$IMAGE_TAR" ] || { log "archive absente ou vide : $IMAGE_TAR"; exit 1; }

is_local() { [[ " $(hostname -I 2>/dev/null) " == *" $1 "* ]]; }

local_import() { # nœud sur lequel s'exécute le runner : import direct, sans SSH vers soi-même
  if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> sudo -n ctr -n k8s.io images import $IMAGE_TAR (local)"; return 0; fi
  if [ -n "${SUDO_PASS:-}" ]; then
    printf '%s\n' "$SUDO_PASS" | sudo -S ctr -n k8s.io images import "$IMAGE_TAR" 2>&1 | grep -i -E "unpacking|error" || true
  else
    sudo -n ctr -n k8s.io images import "$IMAGE_TAR" 2>&1 | grep -i -E "unpacking|error" || true
  fi
}

log "1) Import de $IMAGE_REF sur les nœuds : $NODES"
for node in $NODES; do
  if is_local "$node"; then
    local_import
  else
    run scp "${SSH_OPTS[@]}" "$IMAGE_TAR" "${SSH_USER}@${node}:/tmp/${COMPONENT}-image.tar"
    remote_sudo_ctr "$node"
  fi
done

log "2) Image actuelle (pour le retour arrière)"
if [ "$DRY_RUN" = "1" ]; then
  PREV="(dry-run)"
else
  PREV="$(kubectl get deploy "$COMPONENT" -n "$NS" -o jsonpath='{.spec.template.spec.containers[0].image}')"
fi
log "   image actuelle = $PREV"

log "3) Mise à jour progressive -> $IMAGE_REF"
run kubectl set image "deployment/${COMPONENT}" "${COMPONENT}=${IMAGE_REF}" -n "$NS"

log "4) Attente du déploiement ($ROLLOUT_TIMEOUT)"
ok=1
if [ "$DRY_RUN" = "1" ]; then
  echo "DRY_RUN> kubectl rollout status deployment/${COMPONENT} -n ${NS} --timeout=${ROLLOUT_TIMEOUT}"; ok=0
elif kubectl rollout status "deployment/${COMPONENT}" -n "$NS" --timeout="$ROLLOUT_TIMEOUT"; then
  ok=0
fi

why=""
if [ $ok -eq 0 ] && [ "$DRY_RUN" != "1" ]; then
  log "5) Santé interne d'un pod de la nouvelle image"
  # Pods de la nouvelle image et non en cours d'arrêt (les anciens restent listés quelques dizaines de secondes).
  POD="$(kubectl get pods -n "$NS" -l "app=${COMPONENT}" -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{(index .spec.containers 0).image}} {{.metadata.name}}{{"\n"}}{{end}}{{end}}' \
        | awk -v img="$IMAGE_REF" '$1==img{print $2; exit}')"
  if [ -z "$POD" ]; then
    ok=1; why="aucun pod de la nouvelle image"
  else
    # curl est présent dans les deux images. 127.0.0.1 et non localhost : dans le conteneur,
    # localhost résout en IPv6 (::1) alors que nginx n'écoute qu'en IPv4 (« Connection refused »).
    if [ "$COMPONENT" = "backend" ]; then
      PROBE="curl -s -m 8 -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/actuator/health"
    else
      PROBE="curl -s -m 8 -o /dev/null -w '%{http_code}' http://127.0.0.1:8080/"
    fi
    code=""
    for _ in $(seq 1 12); do
      code="$(kubectl exec -n "$NS" "$POD" -- sh -c "$PROBE" 2>/dev/null || true)"
      [ "$code" = "200" ] && break
      sleep 10
    done
    log "   santé interne de $POD : HTTP ${code:-aucune réponse}"
    [ "$code" = "200" ] || { ok=1; why="santé interne de $POD = ${code:-aucune réponse}"; }

    # Un code 200 ne prouve pas que la bonne application est servie (incident du 12 décembre 2026 : image
    # copiée au mauvais endroit, nginx servait sa page d'accueil avec un 200). On vérifie donc le contenu.
    if [ $ok -eq 0 ] && [ "$COMPONENT" = "frontend" ]; then
      page="$(kubectl exec -n "$NS" "$POD" -- sh -c "curl -s -m 8 http://127.0.0.1:8080/" 2>/dev/null || true)"
      if printf '%s' "$page" | grep -q "Welcome to nginx"; then
        ok=1; why="$POD sert la page d'accueil par défaut de nginx (et non l'application)"
      elif ! printf '%s' "$page" | grep -q "HELIOS"; then
        ok=1; why="la page servie par $POD ne contient pas « HELIOS »"
      else
        log "   contenu de la page de $POD : application HELIOS"
      fi
    fi
  fi
else
  [ $ok -eq 0 ] || why="déploiement non terminé dans le délai"
fi

if [ $ok -eq 0 ]; then
  log "OK : $COMPONENT déployé ($IMAGE_REF)"
  [ "$DRY_RUN" = "1" ] || kubectl get pods -n "$NS" -l "app=${COMPONENT}" -o wide
  exit 0
fi

log "ÉCHEC : ${why}. Preuves puis retour arrière vers $PREV"
kubectl get pods -n "$NS" -l "app=${COMPONENT}" -o wide || true
kubectl describe deploy "$COMPONENT" -n "$NS" | tail -n 40 || true
kubectl get events -n "$NS" --sort-by=.lastTimestamp | tail -n 25 || true
kubectl rollout undo "deployment/${COMPONENT}" -n "$NS"
kubectl rollout status "deployment/${COMPONENT}" -n "$NS" --timeout=180s
log "retour arrière effectué"
exit 1
