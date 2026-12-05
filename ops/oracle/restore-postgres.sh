#!/usr/bin/env bash
# Restore the AKS PostgreSQL dump into the Oracle core, then point AIO at the new cluster and drop ScaleSafe's
# projects from the NEW database only (the AKS database and the dump keep them for ScaleSafe's later move).
#   KUBECONFIG=~/.kube/oracle-core.yaml DUMP=~/aio-azure-backup-2026-12-02/aio-postgres-dumpall.sql.gz \
#     PUBLIC_IP=... bash ops/oracle/restore-postgres.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
: "${DUMP:?set DUMP}"; : "${PUBLIC_IP:?set PUBLIC_IP}"
pod=postgres-rehearsal-0; ns=aio-validation
kubectl get nodes -o jsonpath='{.items[*].status.nodeInfo.architecture}' | grep -qv amd64 || { echo "refusing: not the arm64 core" >&2; exit 1; }
gunzip -t "$DUMP"
gunzip -c "$DUMP" | grep -q '^-- PostgreSQL database cluster dump complete' || { echo "dump is incomplete" >&2; exit 1; }

echo "==> Restoring (errors about the connected admin role already existing are expected)"
gunzip -c "$DUMP" | kubectl -n $ns exec -i $pod -- psql -U rehearsal_admin -d postgres -q -v ON_ERROR_STOP=0 \
  2> >(grep -vE 'role "rehearsal_admin" (already exists|cannot be dropped)|current user cannot be dropped|database "(rehearsal|postgres)" (already exists|is being accessed)' >&2) >/dev/null

echo "==> Row counts per schema (compare with AKS: same command there)"
kubectl -n $ns exec $pod -- psql -U rehearsal_admin -d aio_rehearsal -Atc \
  "select table_schema, count(*) as tables, sum((xpath('/row/c/text()', query_to_xml('select count(*) as c from '||quote_ident(table_schema)||'.'||quote_ident(table_name), false, true, '')))[1]::text::bigint) as rows from information_schema.tables where table_type='BASE TABLE' and table_schema not in ('pg_catalog','information_schema') group by 1 order by 1"

echo "==> AIO: register the Oracle cluster, point the environments at it, drop ScaleSafe projects (new DB only)"
sed "s/__PUBLIC_IP__/${PUBLIC_IP}/g" "$here/post-restore.sql" | kubectl -n $ns exec -i $pod -- psql -U rehearsal_admin -d aio_rehearsal -v ON_ERROR_STOP=1
