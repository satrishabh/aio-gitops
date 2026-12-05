#!/usr/bin/env bash
# Owner-run: turn on the off-VM copy of the nightly PostgreSQL backup (postgres-backup-offsite.yaml).
# Creates a write-only pre-authenticated request on the private, versioned bucket aio-backups (prefix oracle-core/,
# listing denied, expires 2027-12-01), stores it with the backup key in Secret aio-validation/aio-backup-offsite on
# the VM (both piped over SSH, never printed or written elsewhere), applies the CronJob, runs it once and lists what
# arrived in the bucket.
#   bash ops/oracle/setup-offsite-backup.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
VM="${VM:-ubuntu@130.210.102.35}"; SSH_KEY="${SSH_KEY:-$HOME/.ssh/aio-oracle}"
NS_OS="${NS_OS:-bmg6s3ooqtaw}"; BUCKET="${BUCKET:-aio-backups}"; EXPIRES="${EXPIRES:-2027-12-01T00:00:00Z}"
KEY_FILE="${KEY_FILE:-$HOME/.config/aio/backup.key}"
export PATH="$HOME/.local/bin:$PATH" OCI_CLI_SUPPRESS_FILE_PERMISSIONS_WARNING=True SUPPRESS_LABEL_WARNING=True
[ -s "$KEY_FILE" ] || { echo "no backup key at $KEY_FILE" >&2; exit 1; }
remote() { ssh -i "$SSH_KEY" -o ConnectTimeout=20 "$VM" "$@"; }

echo "==> SSH to the VM (checked first, so a failure cannot leave an unused upload link behind)"
remote true || { echo "cannot SSH to $VM: is port 22 allowed from your current IP ($(curl -s -4 --max-time 8 https://checkip.amazonaws.com))?" >&2; exit 1; }

echo "==> Bucket check (must be private and versioned)"
oci os bucket get --namespace "$NS_OS" --bucket-name "$BUCKET" \
  --query 'data.{public:"public-access-type",versioning:versioning}' --output table

echo "==> Write-only upload link (prefix oracle-core/, no listing, expires $EXPIRES)"
par_url="$(oci os preauth-request create --namespace "$NS_OS" --bucket-name "$BUCKET" \
  --name "aio-core-backup-upload-$(date -u +%Y%m%d)" --access-type AnyObjectWrite --object-name 'oracle-core/' \
  --bucket-listing-action Deny --time-expires "$EXPIRES" --query 'data."full-path"' --raw-output)"
[[ "$par_url" == https://* ]] || { echo "unexpected PAR response" >&2; exit 1; }

echo "==> Secret aio-validation/aio-backup-offsite on the VM"
{ printf '%s' "$par_url"; printf '\n--KEY--\n'; cat "$KEY_FILE"; } | remote '
  set -e; umask 077; d=$(mktemp -d); trap "rm -rf $d" EXIT
  awk -v d="$d" "/^--KEY--\$/{k=1; next} { if (k) printf \"%s\", \$0 > (d \"/backup.key\"); else printf \"%s\", \$0 > (d \"/par-url\") }"
  sudo k3s kubectl -n aio-validation create secret generic aio-backup-offsite \
    --from-file=backup.key="$d/backup.key" --from-file=par-url="$d/par-url" --dry-run=client -o yaml \
    | sudo k3s kubectl apply -f - >/dev/null
  echo "secret stored"'
unset par_url

echo "==> CronJob"
remote 'sudo k3s kubectl apply -f -' < "$here/postgres-backup-offsite.yaml"

echo "==> Test run"
job="offsite-test-$(date +%s)"
remote "sudo k3s kubectl -n aio-validation create job $job --from=cronjob/postgres-backup-offsite >/dev/null &&
  sudo k3s kubectl -n aio-validation wait --for=condition=complete job/$job --timeout=300s >/dev/null || true
  sudo k3s kubectl -n aio-validation logs job/$job --all-containers"

echo "==> In the bucket now (your own credentials, read-only listing)"
oci os object list --namespace "$NS_OS" --bucket-name "$BUCKET" --prefix oracle-core/ \
  --query 'data[].{name:name,size:size,time:"time-created"}' --output table
