#!/usr/bin/env bash
# Oracle Cloud Always Free core: one Ampere A1 VM (arm64, 4 OCPU, 24 GB) running k3s with everything AIO needs
# except ScaleSafe. Run ON the VM as root (Ubuntu 24.04 aarch64): sudo PUBLIC_IP=... ACME_EMAIL=... bash install-core.sh
# Re-runnable. See docs/ORACLE-CORE-MIGRATION.md for the whole procedure.
set -euo pipefail

K3S_VERSION="${K3S_VERSION:-v1.36.6+k3s1}"          # same Kubernetes minor as AKS (1.36) for the pinned manifests
TRAEFIK_CHART_VERSION="${TRAEFIK_CHART_VERSION:-42.4.0}"
HELM_VERSION="${HELM_VERSION:-v3.16.2}"
: "${PUBLIC_IP:?set PUBLIC_IP to the public IPv4 of the VM}"

step() { printf '\n==> %s\n' "$*"; }
fail() { echo "ERROR: $*" >&2; exit 1; }

[ "$(id -u)" = 0 ] || fail "run as root"
[ "$(uname -m)" = aarch64 ] || fail "expected an arm64 (Ampere A1) VM, got $(uname -m)"

step "Host firewall"
# Oracle's Ubuntu images ship iptables rules that REJECT everything except SSH, in INPUT and FORWARD. The
# OCI security list is the real perimeter; the host rules would block ingress and break pod-to-pod traffic.
if [ -f /etc/iptables/rules.v4 ] && grep -q 'icmp-host-prohibited' /etc/iptables/rules.v4; then
  cp /etc/iptables/rules.v4 /etc/iptables/rules.v4.orig-$(date +%Y%m%d%H%M%S)
  sed -i '/-j REJECT --reject-with icmp-host-prohibited/d' /etc/iptables/rules.v4
  iptables-restore < /etc/iptables/rules.v4
  echo "removed the image's REJECT rules (backup kept next to rules.v4)"
fi
for port in 80 443; do
  iptables -C INPUT -p tcp --dport $port -j ACCEPT 2>/dev/null || iptables -I INPUT -p tcp --dport $port -j ACCEPT
done
command -v netfilter-persistent >/dev/null && netfilter-persistent save >/dev/null || true

step "Swap (4 GiB) and kernel settings"
if ! swapon --show | grep -q /swapfile; then
  fallocate -l 4G /swapfile && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
cat > /etc/sysctl.d/90-aio.conf <<SYS
vm.swappiness = 10
fs.inotify.max_user_instances = 1024
fs.inotify.max_user_watches = 1048576
SYS
sysctl --system >/dev/null

step "k3s ${K3S_VERSION}"
# - bundled Traefik off: AIO installs its own Traefik (IngressClass aio-core, the same chart as on AKS)
# - ServiceLB (klipper) stays on: it binds Traefik's LoadBalancer Service to ports 80/443 on this VM
# - WireGuard flannel: encrypted pod network, so AWS spot workers can join over the internet later
# - API server advertised on the PRIVATE IP: Oracle NATs the public IP at the gateway (it is not on the NIC), so
#   with only --node-external-ip the kubernetes Service endpoint becomes the public IP and every pod's call to
#   10.43.0.1 hairpins out and times out (CoreDNS never ready, local-path and metrics-server crash-loop).
PRIVATE_IP="$(ip -4 route get 1.1.1.1 | awk '{for(i=1;i<=NF;i++) if($i=="src"){print $(i+1); exit}}')"
[ -n "$PRIVATE_IP" ] || fail "could not find the VM's private IP"
mkdir -p /etc/rancher/k3s
want_cfg="$(printf 'node-ip: %s\nadvertise-address: %s\n' "$PRIVATE_IP" "$PRIVATE_IP")"
if [ "$(cat /etc/rancher/k3s/config.yaml 2>/dev/null)" != "$want_cfg" ]; then
  printf '%s\n' "$want_cfg" > /etc/rancher/k3s/config.yaml
  systemctl is-active --quiet k3s && { echo "advertise-address -> $PRIVATE_IP; restarting k3s"; systemctl restart k3s; }
fi
if ! command -v k3s >/dev/null || ! k3s --version | grep -q "${K3S_VERSION}"; then
  apt-get install -y -qq wireguard-tools >/dev/null
  curl -sfL https://get.k3s.io | INSTALL_K3S_VERSION="${K3S_VERSION}" sh -s - server \
    --disable traefik \
    --flannel-backend wireguard-native \
    --node-external-ip "${PUBLIC_IP}" \
    --tls-san "${PUBLIC_IP}" \
    --write-kubeconfig-mode 600 \
    --kubelet-arg max-pods=150
fi
export KUBECONFIG=/etc/rancher/k3s/k3s.yaml
until kubectl get nodes >/dev/null 2>&1; do sleep 3; done
until kubectl get nodes -o name 2>/dev/null | grep -q .; do sleep 3; done   # the node registers a moment after the API answers
kubectl wait --for=condition=Ready node --all --timeout=300s

step "Helm ${HELM_VERSION}"
if ! command -v helm >/dev/null; then
  tmp="$(mktemp -d)"
  curl -fsSL -o "$tmp/helm.tgz" "https://get.helm.sh/helm-${HELM_VERSION}-linux-arm64.tar.gz"
  curl -fsSL -o "$tmp/helm.sha" "https://get.helm.sh/helm-${HELM_VERSION}-linux-arm64.tar.gz.sha256sum"
  want_sum="$(awk '{print $1}' "$tmp/helm.sha")"
  echo "${want_sum}  $tmp/helm.tgz" | sha256sum -c - >/dev/null || fail "helm checksum mismatch"
  tar -xzf "$tmp/helm.tgz" -C "$tmp" && install -m 0755 "$tmp/linux-arm64/helm" /usr/local/bin/helm && rm -rf "$tmp"
fi

echo
echo "Base ready. Kubeconfig: /etc/rancher/k3s/k3s.yaml (copy it to your Mac and replace 127.0.0.1 with ${PUBLIC_IP}"
echo "only if 6443 is open to your IP; otherwise use an SSH tunnel: ssh -L 6443:127.0.0.1:6443 ubuntu@${PUBLIC_IP})."
echo "Next: bash bootstrap-platform.sh from your Mac (docs/ORACLE-CORE-MIGRATION.md, step 3)."
