# AIO improvement schedule

Working order for application improvements after the Oracle cutover (2026-12-05). Work happens top to
bottom; each item ships as its own PR from `main`. Merges and the AIO redeploy on Oracle are batched
and do not block the next item.

## In review

| PR | What |
|----|------|
| #51 | System catalog: `catalog/*.yaml` plus entities derived from AIO, `/catalog` page, impact analysis |
| #52 | Assistant tools for the catalog (stacked on #51) |
| #53 | Frontend CI: unit tests and production build on every frontend change |
| #54 | Admin Operations page: unfinished project setups and deletions, with retry |
| #47 | Supply chain (Chains + Kyverno, Audit mode). Installing it creates a signing key, which needs the owner's go-ahead |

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
6. **Blog media backup.** Add an encrypted nightly copy of PVC `dev/sarvaika-blog-data` (blog media) to the
   offsite bucket, using the same scheme as `ops/oracle/postgres-backup-offsite.yaml`. That job runs in
   `aio-validation` and cannot mount a `dev` volume, so this needs its own job plus a copy of the backup secret.

## Waiting on the owner

- Create the GitHub App (docs/GITHUB-APP-SETUP.md) to unlock GitHub stage 2: repo creation and builds with
  installation-scoped tokens.
- Approve the #47 install (signing key).
- Run `gh auth refresh -s admin:repo_hook` for the webhook de-duplication redelivery test.
- Enable MFA for `aio-admin`; set up a budget alert on the Oracle tenancy.

## Recurring checks

- Daily: `postgres-backup` (20:30 UTC) and `postgres-backup-offsite` (21:00 UTC) CronJobs on the Oracle core.
- 2026-12-08: restore test from the off-site backup; decide on the Azure shutdown.
