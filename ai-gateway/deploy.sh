#!/usr/bin/env bash
# Déploiement de la passerelle IA (sans registre) : import de l'archive sur les 3 nœuds, `kubectl apply`,
# attente du déploiement, santé interne, puis retour arrière. N'accède PAS au secret : il doit exister.
# Variables : IMAGE_TAR, IMAGE_REF (obligatoires) ; NS (pfe) ; NODES ; SSH_USER (kube) ; SUDO_PASS ; DRY_RUN=1
set -euo pipefail
trap 'echo "::error title=ai-gateway deploy::échec à la ligne $LINENO (code $?)"' ERR
IMAGE_TAR="${IMAGE_TAR:?}"; IMAGE_REF="${IMAGE_REF:?}"
NS="${NS:-pfe}"; NODES="${NODES:-192.168.148.153 192.168.148.158 192.168.148.155}"; SSH_USER="${SSH_USER:-kube}"
DRY_RUN="${DRY_RUN:-0}"
[[ "$IMAGE_REF" =~ ^[A-Za-z0-9._/:@-]+$ ]] || { echo "IMAGE_REF invalide" >&2; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
log() { echo "[$(date +%H:%M:%S)] $*"; }
run() { if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> $*"; else "$@"; fi; }
SSH_OPTS=(-o BatchMode=yes -o StrictHostKeyChecking=accept-new -o ConnectTimeout=10)
sudo_ctr() { if [ -n "${SUDO_PASS:-}" ]; then printf '%s\n' "$SUDO_PASS" | sudo -S "$@"; else sudo -n "$@"; fi; }
is_local() { [[ " $(hostname -I 2>/dev/null) " == *" $1 "* ]]; }

if [ "$DRY_RUN" != "1" ]; then
  [ -s "$IMAGE_TAR" ] || { log "archive absente : $IMAGE_TAR"; exit 1; }
  kubectl -n "$NS" get secret ai-gateway-secret >/dev/null 2>&1 \
    || { log "secret ai-gateway-secret absent : créez-le d'abord (voir ai-gateway/k8s/ai-gateway.yaml)"; exit 1; }
fi

log "1) Import de $IMAGE_REF sur : $NODES"
for node in $NODES; do
  if is_local "$node"; then
    [ "$DRY_RUN" = "1" ] && echo "DRY_RUN> ctr import (local)" || sudo_ctr ctr -n k8s.io images import "$IMAGE_TAR" 2>&1 | grep -iE "unpacking|error" || true
  else
    run scp "${SSH_OPTS[@]}" "$IMAGE_TAR" "${SSH_USER}@${node}:/tmp/ai-gateway-image.tar"
    if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> ssh $node ctr import"; else
      if [ -n "${SUDO_PASS:-}" ]; then
        printf '%s\n' "$SUDO_PASS" | ssh "${SSH_OPTS[@]}" "${SSH_USER}@${node}" "sudo -S ctr -n k8s.io images import /tmp/ai-gateway-image.tar; rm -f /tmp/ai-gateway-image.tar" 2>&1 | grep -iE "unpacking|error" || true
      else
        ssh "${SSH_OPTS[@]}" "${SSH_USER}@${node}" "sudo -n ctr -n k8s.io images import /tmp/ai-gateway-image.tar; rm -f /tmp/ai-gateway-image.tar" 2>&1 | grep -iE "unpacking|error" || true
      fi
    fi
  fi
done

if [ "$DRY_RUN" = "1" ]; then echo "DRY_RUN> kubectl apply + rollout status + santé"; exit 0; fi
EXISTED=0; kubectl -n "$NS" get deploy ai-gateway >/dev/null 2>&1 && EXISTED=1

log "2) kubectl apply ($IMAGE_REF)"
sed "s|image: pfe-ai-gateway:.*|image: ${IMAGE_REF}|" "$HERE/k8s/ai-gateway.yaml" | kubectl apply -f -

log "3) Attente du déploiement"
ok=1
kubectl rollout status deploy/ai-gateway -n "$NS" --timeout=180s && ok=0
if [ $ok -eq 0 ]; then
  # Avec plusieurs répliques, la liste contient aussi d'anciens pods en cours d'arrêt : on ne teste QUE les pods
  # de la nouvelle image qui ne sont pas en cours de suppression, et TOUS doivent répondre 200.
  PODS="$(kubectl get pods -n "$NS" -l app=ai-gateway -o go-template='{{range .items}}{{if not .metadata.deletionTimestamp}}{{if eq (index .spec.containers 0).image "'"${IMAGE_REF}"'"}}{{.metadata.name}} {{end}}{{end}}{{end}}')"
  [ -n "$PODS" ] || { log "   aucun pod de la nouvelle image"; ok=1; }
  for POD in $PODS; do
    code="$(kubectl exec -n "$NS" "$POD" -- python -c "import urllib.request as u;print(u.urlopen(u.Request('http://127.0.0.1:8000/healthz',headers={'Host':'localhost'}),timeout=5).status)" 2>/dev/null || true)"
    log "   santé interne de $POD : HTTP ${code:-aucune réponse}"
    [ "$code" = "200" ] || ok=1
  done
fi
if [ $ok -eq 0 ]; then log "OK : ai-gateway déployée ($IMAGE_REF)"; kubectl get pods -n "$NS" -l app=ai-gateway -o wide; exit 0; fi

log "ÉCHEC : retour arrière"
kubectl get pods -n "$NS" -l app=ai-gateway -o wide || true
kubectl describe deploy ai-gateway -n "$NS" | tail -n 30 || true
if [ $EXISTED -eq 1 ]; then kubectl rollout undo deploy/ai-gateway -n "$NS"; kubectl rollout status deploy/ai-gateway -n "$NS" --timeout=120s
else kubectl delete deploy/ai-gateway svc/ai-gateway -n "$NS" --ignore-not-found; fi
exit 1
