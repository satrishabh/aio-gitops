# Moving AIO from Azure (AKS) to an Oracle Cloud Always Free core

**Status:** kit ready (`ops/oracle/`), not yet run. Prepared 2026-12-03 because the Azure subscription is retiring.
**Scope:** everything except ScaleSafe, which has its own, separate migration plan (not covered here).

## 1. Target

| | Azure today | Oracle core |
|---|---|---|
| Compute | AKS `creative`: 1 regular B2as_v2 + spot node, x86 | 1 Ampere A1 VM, **arm64, 4 OCPU, 24 GB**, Always Free ($0) |
| Kubernetes | AKS 1.36 | **k3s v1.36.6+k3s1** (same minor), WireGuard pod network (ready for AWS spot workers later) |
| Ingress | Traefik 42.4.0, class `aio-azure`, Azure load balancer | Traefik 42.4.0, class **`aio-core`**, k3s ServiceLB on the VM's ports 80/443 |
| Sleep | Sablier stops AIO/Argo/Tekton when idle; Azure Function buffers webhooks | **none**: the core is free, so nothing sleeps and no webhook buffer is needed |
| Database | PostgreSQL 18.7 (Debian 12), Azure disk | same version and base image (multi-arch), k3s local-path disk, same names |
| Backups | nightly dump on the cluster; Blob upload **not working** (container empty on 2026-12-02) | same dump job on a local volume; off-site copy by hand until S3 (AWS phase) |

**What moves:** AIO, Argo CD, Tekton, cert-manager, PostgreSQL (all databases), the login Keycloak
(user-profile-manager, dev + staging), the Learn backend (`sarvaikam`, no public route), the homepage (`sarvaikam-home`), both blogs
(`sarvaika-blog` on blog.sarvaikam.com, AIO project `blog`), and the sandbox apps.
**What does not:** ScaleSafe (all `scalesafe-*` projects and `scalesafe-data`); Sablier and the Azure webhook buffer;
CrowdSec (re-enable from Connectors later if wanted); `www.sarvaikam.com` (Hostinger CDN, outside the cluster);
`learn.sarvaikam.com` (a static site on GitHub Pages from `satrishabh/learn` since 2026-12-03; keep its DNS as is); and
three GCP-to-Azure transition workloads in `aio-validation`, verified on AKS on 2026-12-03 as no longer serving:

| Workload | Built for (14 Nov 2026, docs/TRANSITION-DOMAINS-LIVE.md) | On AKS now |
|---|---|---|
| `transition-edge` | proxy forwarding learn/profile/blog/app to the GCP ingress during the move | 0 replicas; GCP decommissioned 15 Nov |
| `sarvaikam-learn` | isolated Learn rehearsal on snapshot data, cut off from production identity | 0 replicas; Learn runs as `dev/sarvaikam` |
| `sarvaikam-home` | static homepage on Azure during the move | 0 replicas; homepage runs as `dev/sarvaikam-home` |

No Ingress, IngressRoute or ExternalName points at them. The live sites, traced on AKS the same day: sarvaikam.com
-> `dev/sarvaikam-home`, learn -> `dev/sarvaikam`, profile -> `dev/user-profile-manager`, blog -> `dev/sarvaika-blog`,
app -> `aio-platform/aio-platform`, argocd -> `argocd/argocd-server`; all resolve to the AKS IP, none to GCP.

## 2. Why images are rebuilt

Every AIO-built image (AIO itself and every app) was built on AKS's x86 nodes without a platform flag, so it is
**amd64-only** and cannot run on the arm64 core. Their base images (Temurin, Node, Python, nginx, ...) are all
multi-arch, so the same commits rebuild for arm64. `rebuild-multiarch.sh` builds **exactly the commits AKS runs**
(found in AIO's `ci_runs`, `projects.tsv`) for amd64 + arm64 and pushes new tags (`<sha>-multiarch`); existing tags
are never overwritten. The third-party images (Keycloak base, Postgres, Argo CD, Tekton, Traefik, cert-manager) are
already multi-arch. After the move, AIO's own Tekton builds natively on the arm64 core.

## 3. Procedure

### Step 0. Backups (done 2026-12-02/03)
`~/aio-azure-backup-2026-12-02` (mode 700, outside the repo; contains secrets, never upload it unencrypted):
- `aio-postgres-dumpall.sql.gz`: all databases and roles (rehearsed: all 385 tables restore with identical row
  counts outside `aio_platform`).
- `secrets-*.json`, `configmaps-*.json`: runtime secrets, DB trust, Argo CD SSO (83 Secrets, 31 ConfigMaps).
- `gcp-archive/`: the verified GCP archive from Azure Blob (15/15 SHA-256 OK).
- ScaleSafe is not in this backup set: its data (`dev/scalesafe-postgres`, 8 GiB) is handled by its own migration plan.

### Step 1. Oracle VM (owner, in the OCI console)
1. Sign up (home region **Mumbai or Hyderabad**; it cannot be changed) and **upgrade to Pay As You Go**: Always Free
   resources stay $0 and the VM is no longer reclaimed as "idle".
2. Networking → VCN wizard ("VCN with Internet connectivity"). Security list of the public subnet, ingress:
   TCP 22 from **your IP only**, TCP 80 and 443 from 0.0.0.0/0. Leave 6443 closed (use an SSH tunnel).
3. Compute → Create instance: image **Canonical Ubuntu 24.04 (aarch64)**, shape **VM.Standard.A1.Flex, 4 OCPU,
   24 GB**, the public subnet, a public IPv4, your SSH key, boot volume **150 GB** (Always Free allows 200 GB in total).
   "Out of capacity" is common for A1: retry later or try another availability domain.
4. Reserve the public IP (Networking → Reserved public IPs) so it survives a stop/start. Note it as `PUBLIC_IP`.

### Step 2. Base system (on the VM)
Runs on the 1 OCPU / 6 GB start size too (about 4.5 GB used with the dev/staging apps that run on AKS today,
plus 4 GiB swap); resize to 4/24 later (stop, edit shape, start; needs free capacity). The API server is advertised
on the private IP: Oracle NATs the public IP outside the VM, and advertising it broke every pod's call to the API.
```sh
scp ops/oracle/install-core.sh ubuntu@$PUBLIC_IP:
ssh ubuntu@$PUBLIC_IP "sudo PUBLIC_IP=$PUBLIC_IP bash install-core.sh"
ssh ubuntu@$PUBLIC_IP sudo cat /etc/rancher/k3s/k3s.yaml > ~/.kube/oracle-core.yaml && chmod 600 ~/.kube/oracle-core.yaml
ssh -fN -L 6443:127.0.0.1:6443 ubuntu@$PUBLIC_IP      # keep open while working; the kubeconfig points at 127.0.0.1
```
`install-core.sh` removes the Ubuntu image's default iptables REJECT rules (they block ingress and pod traffic on
OCI), adds 4 GiB swap, installs k3s (bundled Traefik off, ServiceLB on, WireGuard flannel) and Helm (checksum-checked).

### Step 3. Multi-arch images (your Mac)
```sh
gh auth refresh -h github.com -s write:packages
gh auth token | docker login ghcr.io -u satrishabh --password-stdin
bash ops/oracle/rebuild-multiarch.sh           # all apps; or name some: ... aio-platform sarvaika-blog
python3 -I ops/oracle/retag-gitops.py           # dry run; then --write, review the diff, commit
```
`images.lock` records each index digest (commit it). The retag is safe before cutover: AKS pulls the amd64 half
of the same commit.

### Step 4. Platform (your Mac, against the Oracle kubeconfig)
```sh
export KUBECONFIG=~/.kube/oracle-core.yaml PUBLIC_IP=... BACKUP=~/aio-azure-backup-2026-12-02
export AIO_DIGEST=$(awk -F'\t' '$1=="aio-platform"{print $3}' ops/oracle/images.lock)
bash ops/oracle/bootstrap-platform.sh
DUMP=$BACKUP/aio-postgres-dumpall.sql.gz bash ops/oracle/restore-postgres.sh
kubectl --context creative -n argocd get applications.argoproj.io -o json > /tmp/aks-apps.json
python3 -I ops/oracle/copy-argo-apps.py /tmp/aks-apps.json | kubectl apply -f -   # then sync sarvaikam-dev, sarvaikam-home-dev
```
AIO crash-loops until `restore-postgres.sh` has restored its database role; that is expected, restart it after.
Argo CD Applications are not in the database: `copy-argo-apps.py` copies the 27 non-ScaleSafe ones from AKS
re-pointed at `oracle`. AIO re-applies its cluster settings to the apps' values on start, which moves them to
`ingress.className: aio-core` (done on 2026-12-05; before that a temporary `aio-azure` IngressClass bridged it).
The bootstrap refuses to run against anything but an arm64 k3s cluster. It installs the pinned controllers
(checksums from `ops/portable/controllers.lock.json`), restores 42 Secrets/ConfigMaps (ScaleSafe excluded, TLS
re-issued except the Postgres CA so app trust stays valid), PostgreSQL, the nightly backup, CI and platform RBAC,
Tekton tasks/pipelines, the Argo CD cluster name `oracle` (AIO addresses its destination by that name), AIO
(`aio-values.yaml`, built from the live AKS settings) and the public routes.
`restore-postgres.sh` restores the dump, prints row counts per schema, registers cluster `oracle`, points
dev/staging/prod at it, and deletes ScaleSafe's projects **from the new database only**, so AIO creates no Argo
apps for them.

AIO on the core runs `AIO_CI_WORKERS_ENABLED=true`: on AKS it defaulted to `AIO_WORKERS_ENABLED=false`, so CI
pruning never ran and 290 PipelineRuns kept 290 workspace disks. `AIO_WORKERS_ENABLED` stays `false` as on AKS;
decide separately whether to enable it (its reason is not recorded).

### Step 5. Check before DNS (Azure still serves everything)
Test with the new IP, without touching DNS:
```sh
for h in app.sarvaikam.com profile.sarvaikam.com blog.sarvaikam.com sarvaikam.com; do
  curl -sk --resolve $h:443:$PUBLIC_IP -o /dev/null -w "$h %{http_code}\n" https://$h/; done
```
Certificates cannot be issued yet (HTTP-01 needs DNS); `-k` skips that. Then in AIO (open
`https://app.sarvaikam.com` with a hosts-file entry for the new IP): projects list, a CI run on the arm64 node, Argo
apps Healthy for every non-ScaleSafe project, Learn and blog sign-in through profile.sarvaikam.com.

### Step 6. Cutover (short downtime)
1. Freeze writes on AKS: scale `aio-platform`, `sarvaikam`, `sarvaika-blog`, `user-profile-manager` to 0 in AKS.
2. Take a final dump on AKS (step 0 command) and re-run `restore-postgres.sh` with it on the core.
3. Hostinger DNS: point `app`, `profile`, `blog`, `argocd`, `@` (sarvaikam.com) of sarvaikam.com at
   `PUBLIC_IP` (short TTL beforehand helps). cert-manager issues certificates once DNS resolves.
4. GitHub webhooks need no change (same `https://app.sarvaikam.com/api/webhooks/github/<id>`); the Azure buffer is
   simply no longer in front.
5. Re-run step 5 without `-k`.

Lessons from the 2026-12-05 cutover:
- Start `user-profile-manager` before AIO: AIO reads the OIDC issuer at startup and restarts until profile answers.
- Hostinger served the old records with a ~1 h TTL to some resolvers (Oracle's 169.254.169.254, Cloudflare), so
  cert-manager's HTTP-01 self-check kept hitting AKS. A `kube-system/coredns-custom` ConfigMap forwarding
  `sarvaikam.com` to 8.8.8.8 fixed it; delete it once caches have expired.
- `aio-platform` has default-deny ingress: `routes.yaml` allows Traefik to cert-manager's solver pods there.

**Rollback** before Azure is gone: DNS back to `52.140.55.184`, scale the AKS apps back up. Data written on the core
after cutover would be lost on rollback, so decide within the first hours.

### Step 7. After
- Off-VM backups: `bash ops/oracle/setup-offsite-backup.sh` (owner-run; it creates a credential). Every night at
  02:30 IST `postgres-backup-offsite` encrypts the latest dump with the owner's backup key and uploads it to the
  private, versioned bucket `aio-backups` under `oracle-core/YYYY/MM/` through a write-only link (no read, no
  listing; expires 2027-12-01, re-run the script before then). Restore: download with your own OCI credentials,
  `openssl enc -d -aes-256-cbc -pbkdf2 -iter 300000 -in X.enc -out X -pass file:~/.config/aio/backup.key`.
- Copy backups off the VM weekly until the S3 upload exists:
  `kubectl -n aio-validation cp $(kubectl -n aio-validation get pod -l app=postgres-backup -o name | tail -1 | cut -d/ -f2):/backups ./backups`
  (or run a pod mounting `postgres-backups`).
- Shut down Azure only after a few days on the core and a restore test from a core backup.
- AWS phase: spot workers join the k3s cluster (WireGuard), Lambda webhook buffer/watchdog/static sites, S3 backups.
  ScaleSafe follows its own plan.
