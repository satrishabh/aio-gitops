#!/usr/bin/env bash
# Installs the platform on the Oracle core from your Mac, after install-core.sh ran on the VM.
#   KUBECONFIG=~/.kube/oracle-core.yaml PUBLIC_IP=... AIO_DIGEST=sha256:... BACKUP=~/aio-azure-backup-2026-12-02 \
#     bash ops/oracle/bootstrap-platform.sh
# Order: guards -> priority class + namespaces + network policies -> cert-manager, Argo CD, Tekton (pinned and
# checksum-verified) -> Traefik -> issuers -> restored Secrets/ConfigMaps -> PostgreSQL -> CI and platform RBAC,
# Tekton tasks and pipelines, Argo projects -> AIO -> routes. Re-runnable. Data restore is restore-postgres.sh.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"; root="$(cd "$here/../.." && pwd)"
: "${PUBLIC_IP:?set PUBLIC_IP}"; : "${AIO_DIGEST:?set AIO_DIGEST (aio-platform line of images.lock)}"; : "${BACKUP:?set BACKUP}"
step() { printf '\n==> %s\n' "$*"; }
fail() { echo "ERROR: $*" >&2; exit 1; }

step "Guards: this must be the Oracle core, never AKS"
archs="$(kubectl get nodes -o jsonpath='{range .items[*]}{.status.nodeInfo.architecture}{"\n"}{end}' | sort -u)"
[ "$archs" = arm64 ] || fail "expected only arm64 nodes, got: $archs"
kubectl get nodes -o jsonpath='{.items[*].metadata.name}' | grep -q '^aks-' && fail "this looks like AKS"
kubectl get nodes -o jsonpath='{.items[0].status.nodeInfo.kubeletVersion}' | grep -q k3s || fail "expected a k3s node"
[[ "$AIO_DIGEST" =~ ^sha256:[a-f0-9]{64}$ ]] || fail "AIO_DIGEST must be sha256:<64 hex>"

apply_locked() {   # name: download the pinned manifest, verify its sha256, apply server-side
  local name="$1" url sum tmp
  url="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]]['url'])" "$root/ops/portable/controllers.lock.json" "$name")"
  sum="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))[sys.argv[2]]['sha256'])" "$root/ops/portable/controllers.lock.json" "$name")"
  tmp="$(mktemp)"; curl -fsSL "$url" -o "$tmp"
  echo "$sum  $tmp" | shasum -a 256 -c - >/dev/null || fail "$name manifest checksum mismatch"
  kubectl apply --server-side --force-conflicts ${2:+-n "$2"} -f "$tmp" >/dev/null; rm -f "$tmp"; echo "applied $name"
}

step "Priority class, namespaces, network policies"
kubectl apply -f "$root/ops/portable/azure-priorityclass.yaml"
for ns in aio-ingress aio-platform aio-validation argocd ci dev staging prod; do
  kubectl create namespace "$ns" --dry-run=client -o yaml | kubectl apply -f - >/dev/null
done
for ns in dev staging prod; do
  kubectl label namespace "$ns" aio.platform/managed=true aio.platform/env="$ns" \
    pod-security.kubernetes.io/enforce=baseline pod-security.kubernetes.io/warn=restricted --overwrite >/dev/null
done
kubectl apply -f "$root/ops/portable/azure-network-policies.yaml"

step "cert-manager, Argo CD, Tekton (pinned)"
apply_locked cert-manager
kubectl -n cert-manager rollout status deploy/cert-manager-webhook --timeout=300s
apply_locked argocd argocd
apply_locked tekton

step "Traefik (IngressClass aio-core)"
helm upgrade --install aio-ingress traefik --repo https://traefik.github.io/charts --version 42.4.0 \
  -n aio-ingress -f "$here/ingress-values.yaml" --wait --timeout 5m
kubectl apply -f "$here/cluster-issuer.yaml"

step "Secrets and ConfigMaps from the AKS backup (ScaleSafe excluded)"
python3 -I "$here/restore-state.py" "$BACKUP" | kubectl apply --server-side --force-conflicts -f - >/dev/null
kubectl -n argocd rollout restart deploy/argocd-server deploy/argocd-repo-server >/dev/null 2>&1 || true

step "PostgreSQL"
kubectl apply -f "$here/postgres.yaml"
kubectl -n aio-validation rollout status statefulset/postgres-rehearsal --timeout=600s
kubectl apply -f "$here/postgres-backup.yaml"

step "CI and platform RBAC, Tekton tasks and pipelines, Argo projects"
kubectl apply -f "$root/tekton/rbac/"
kubectl apply -n ci -f "$root/tekton/tasks/"
kubectl apply -n ci -f "$root/tekton/pipelines/"
kubectl apply -f "$root/platform/deploy/rbac.yaml"
kubectl apply -f "$root/argocd/projects/"
# AIO names its Argo CD destination after the cluster (APP_CLUSTERS_0_NAME=oracle); Argo only knows "in-cluster"
# until this registers the local cluster under that name (as bootstrap did for "azure" on AKS).
bash "$root/bootstrap/register-incluster-cluster.sh" oracle dev,staging,prod

step "AIO platform ($AIO_DIGEST)"
helm upgrade --install aio-platform "$root/helm/aio-platform" -n aio-platform -f "$here/aio-values.yaml" \
  --set image.digest="$AIO_DIGEST" \
  --set config.APP_CLUSTERS_0_BASEDOMAIN="$PUBLIC_IP.nip.io" --set config.APP_CLUSTERS_0_INGRESSIP="$PUBLIC_IP" \
  --wait --timeout 10m

step "Hand-managed apps (not AIO projects)"
blog_digest="$(awk -F'\t' '$1=="sarvaika-blog"{print $3}' "$here/images.lock" 2>/dev/null)"
[[ "$blog_digest" =~ ^sha256:[a-f0-9]{64}$ ]] || fail "no sarvaika-blog digest in images.lock; run rebuild-multiarch.sh sarvaika-blog"
sed "s#__IMAGE__#ghcr.io/satrishabh/sarvaika-blog@$blog_digest#" "$here/sarvaika-blog.yaml" | kubectl apply -f -
ai_digest="$(awk -F'\t' '$1=="sarvaikam-ai"{print $3}' "$here/images.lock" 2>/dev/null)"
if [[ "$ai_digest" =~ ^sha256:[a-f0-9]{64}$ ]]; then        # optional: ai.sarvaikam.com (Sarvaikam assistant)
  sed "s#__IMAGE__#ghcr.io/satrishabh/sarvaikam-assistant@$ai_digest#" "$here/sarvaikam-ai.yaml" | kubectl apply -f -
fi

step "Public routes"
kubectl apply -f "$here/routes.yaml"
kubectl -n argocd annotate service argocd-server --overwrite \
  traefik.ingress.kubernetes.io/service.serversscheme=https \
  traefik.ingress.kubernetes.io/service.serverstransport=argocd-argocd-server-tls@kubernetescrd >/dev/null

echo
echo "Platform installed. Next: restore-postgres.sh, then the checks in docs/ORACLE-CORE-MIGRATION.md (step 5)."
