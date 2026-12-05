#!/usr/bin/env bash
# Owner-run: turn on the nightly off-VM copy of the blog's media (sarvaika-blog-media-backup.yaml).
# Needs setup-offsite-backup.sh to have run (Secret aio-validation/aio-backup-offsite). Copies that Secret into the dev
# namespace inside the cluster (nothing leaves the VM or is printed), applies the CronJob, runs it once and shows the log.
# Requires the blog volume (sarvaika-blog.yaml with PVC sarvaika-blog-data) to be applied first.
#   bash ops/oracle/setup-blog-media-backup.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
VM="${VM:-ubuntu@130.210.102.35}"; SSH_KEY="${SSH_KEY:-$HOME/.ssh/aio-oracle}"
remote() { ssh -i "$SSH_KEY" -o ConnectTimeout=20 "$VM" "$@"; }

echo "==> Preconditions"
remote 'sudo k3s kubectl -n dev get pvc sarvaika-blog-data >/dev/null && sudo k3s kubectl -n aio-validation get secret aio-backup-offsite >/dev/null' \
  || { echo "apply sarvaika-blog.yaml and run setup-offsite-backup.sh first" >&2; exit 1; }

echo "==> Secret dev/aio-backup-offsite (copied in-cluster)"
remote 'set -e
  sudo k3s kubectl -n aio-validation get secret aio-backup-offsite -o json \
    | python3 -c "import json,sys; s=json.load(sys.stdin); print(json.dumps({\"apiVersion\":\"v1\",\"kind\":\"Secret\",\"type\":s.get(\"type\",\"Opaque\"),\"metadata\":{\"name\":\"aio-backup-offsite\",\"namespace\":\"dev\"},\"data\":s[\"data\"]}))" \
    | sudo k3s kubectl apply -f - >/dev/null
  echo "secret copied"'

echo "==> CronJob"
remote 'sudo k3s kubectl apply -f -' < "$here/sarvaika-blog-media-backup.yaml"

echo "==> Test run"
job="blog-media-test-$(date +%s)"
remote "sudo k3s kubectl -n dev create job $job --from=cronjob/sarvaika-blog-media-backup >/dev/null &&
  sudo k3s kubectl -n dev wait --for=condition=complete job/$job --timeout=300s >/dev/null || true
  sudo k3s kubectl -n dev logs job/$job --all-containers"
