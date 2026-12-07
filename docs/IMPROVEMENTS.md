# AIO improvement schedule

Working order for application improvements after the Oracle cutover (2026-12-05). Work happens top to
bottom; each item ships as its own PR from `main`. Merges and the AIO redeploy on Oracle are batched
and do not block the next item.

## In review

Merge in this order. #60 carries migrations V20–V22; the rest need no migration.

| PR | What | Item |
|----|------|------|
| #60 | Entitlement re-checks and failure classes (V20), tenant namespaces (V21), external registry deploys (V22) | 3, 4, 5 |
| #61 | `images.lock`: record the AIO image running since 2026-12-05 | ops |
| #62 | Blog media volume and nightly encrypted media backup | 6 |
| #63 | Catalog tab on the project page, catalog drift on Operations | 2 |
| #64 | Scheduled jobs coordinated across replicas (advisory locks) | remaining item 6 in IMPLEMENTATION.md |
| #47 | Supply chain (Chains + Kyverno, Audit mode). Installing it creates a signing key, which needs the owner's go-ahead | |

Merged since the schedule was written: #51 catalog, #52 assistant catalog tools, #53 frontend CI, #54 Operations page,
#56 release revisions (item 1, V19, deployed 2026-12-05).

## Next, in order

1. **Release commit references.** Store the GitOps commit SHA of each deploy and promotion. Mark a rollout
   complete only when Argo CD reports that exact revision Synced and Healthy. Today `COMMITTED` means only
   that the write returned (IMPLEMENTATION.md, remaining item 5).
2. **Catalog follow-ups.** Create the catalog entry when a project is onboarded. Show catalog owner and
   impact on the project page. Add a drift check between declared and live entities in the Operations page.
3. **Background-work safety.** Re-check the actor's current entitlement before a queued run or promotion
   executes. Classify provider failures (retryable or terminal) so retries stop early on permanent errors
   (remaining item 6).
4. **Per-user Dashboard authorization.** Scope the Kubernetes Dashboard and Argo CD read access to the
   user's tenant, then move tenants to their own namespaces (TENANT-ISOLATION.md, phase 3).
5. **External registry pulls.** Provision image-pull credentials on the destination clusters, so images
   built in external registries can be deployed and promoted (remaining item 3).
6. **Blog media backup.** Built in #62: `ops/oracle/sarvaika-blog-media-backup.yaml`, turned on by the owner with
   `ops/oracle/setup-blog-media-backup.sh` after the blog volume is applied.

## Waiting on the owner

- After #60 merges: rebuild and deploy AIO (Flyway V20–V22), then apply `ops/oracle/tenant-projects.yaml` and the
  Argo CD RBAC patch in its header, and move the sandbox tenant (docs/TENANT-ISOLATION.md §7).
- After #62 merges: apply `ops/oracle/sarvaika-blog.yaml` together with the blog image upgrade (one restart), then run
  `ops/oracle/setup-blog-media-backup.sh`.
- Live acceptance of an external-registry deploy (#60, item 5) with a real registry and pull credential.

- Create the GitHub App (docs/GITHUB-APP-SETUP.md) to unlock GitHub stage 2: repo creation and builds with
  installation-scoped tokens.
- Approve the #47 install (signing key).
- Run `gh auth refresh -s admin:repo_hook` for the webhook de-duplication redelivery test.
- Enable MFA for `aio-admin`; set up a budget alert on the Oracle tenancy.

## Recurring checks

- Daily: `postgres-backup` (20:30 UTC) and `postgres-backup-offsite` (21:00 UTC) CronJobs on the Oracle core.
- 2026-12-08: restore test from the off-site backup; decide on the Azure shutdown.
