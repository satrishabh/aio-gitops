# System catalog

**Status:** implemented 2026-12-05. **UI:** Catalog → System catalog (`/catalog`). **API:** `/api/catalog`.

AIO is the single map of every system we run: the apps, the infrastructure under them, the outside services they rely on,
who owns each one, and how they depend on each other. Every new system goes into it.

## How things get in

| Source | What | How it gets there |
|---|---|---|
| **Derived** (badge "from AIO") | AIO projects → `component`; environments; clusters; custom hostnames; attached services; tenants (from `tenant:` in the values files); `deployedTo` for every environment that has a values file | Automatic. Onboarding a project is enough. |
| **Declared** (badge `catalog/<file>`) | Everything AIO cannot see: VMs, databases, backups, DNS, third-party services, owners, systems, and extra detail for derived entities | A YAML file in [`catalog/`](../catalog) in this repo, changed through a pull request. |

When a derived and a declared entity have the same ref (for example `component:sarvaikam`), the declared fields win and
lists and relations are merged. The catalog is rebuilt every 5 minutes, and at once when a project is onboarded, renamed
or deleted; admins can also reload it (**Reload**).

## Vocabulary

Every entity has a ref `kind:name`. The name uses lowercase letters, digits, `.` and `-`, with at most 63 characters.

| Kind | Meaning |
|---|---|
| `system` | A product made of components and resources (`aio`, `sarvaikam`, `identity`). |
| `component` | Deployable software: an app, service, website or worker. |
| `resource` | Infrastructure a component needs: VM, database, bucket, DNS zone, backup, repository. |
| `external` | A third-party service (GitHub, GHCR, Oracle Cloud, Hostinger, Let's Encrypt). |
| `environment` | dev, staging, prod: a namespace on a cluster. |
| `cluster` | A Kubernetes cluster. |
| `hostname` | A public hostname that routes to a component. |
| `tenant` | An isolation boundary (docs/TENANT-ISOLATION.md). |
| `group` | An owner (a team, never a personal name or email). |

| Relation | Inverse | A failure of the target… |
|---|---|---|
| `dependsOn` | dependencyOf | …breaks the source |
| `runsOn` | hosts | …breaks the source |
| `deployedTo` | hostsDeploymentOf | …breaks the source |
| `routesTo` | servedAt | …breaks the source (the hostname) |
| `partOf` | hasPart | (reversed) a failing part degrades its system |
| `ownedBy`, `belongsTo`, `backsUpTo`, `managedBy` | owns, hasMember, holdsBackupsOf, manages | no effect (information only) |

The `owner`, `system` and `tenant` fields are shorthand for `ownedBy`, `partOf` and `belongsTo`.

**Impact analysis** (*What breaks if this fails?* in the UI, `GET /api/catalog/impact?ref=`) follows those rules
breadth-first. For example, `resource:aio-core-vm` → `cluster:oracle` → `resource:postgres-core` → every app that
depends on it → the hostnames that route to those apps and the systems they belong to.

## Adding a new system

1. If it is an app, onboard it in AIO. It appears as `component:<project>` with its environments and tenant.
2. Add or extend a file in `catalog/` with at least `owner` and `system`, and with whatever it depends on that AIO cannot
   see (database, bucket, external API):

```yaml
kind: component
name: payments
title: Payments API
owner: sarvaikam
system: sarvaikam
lifecycle: production          # experimental | production | deprecated
description: Takes card payments for the shop.
attributes: {namespace: prod, language: Java 21}
links: [{title: Runbook, url: https://github.com/satrishabh/payments/blob/main/RUNBOOK.md}]
relations:
  dependsOn: [resource:postgres-core, external:razorpay]
---
kind: external
name: razorpay
title: Razorpay
type: payment-gateway
owner: sarvaikam
```

3. Open a pull request. `backend-ci` validates every file in `catalog/` (`CatalogTest.repositoryCatalogIsValid`). It
   fails on unknown kinds, fields or relations, duplicate refs, relations to entities that do not exist, missing owners,
   and anything that looks like a credential.

## On the project page

Every project has a **Catalog** tab: its owner, system, tenant and lifecycle, what it depends on, and what would be
affected if it failed. AIO does not write `catalog/` itself, because owners are groups and only people know which team
owns an app. When a project has no declared entry yet, the tab shows a ready-to-paste entry for
`catalog/applications.yaml` (owner and system filled in from the tenant when a group of that name exists).

## Drift

**Operations → Catalog drift** (admins, `GET /api/catalog/drift`) lists where `catalog/` and AIO disagree:

| Drift | Meaning | Fix |
|---|---|---|
| Not described | A project onboarded in AIO with no declared entry, so no owner or system | Add the suggested entry |
| No longer in AIO | A declared component with no AIO project of that name and no `runsOn` | Add `runsOn` if it runs outside AIO, or delete the entry |
| Deprecated, still deployed | `lifecycle: deprecated` but AIO still deploys it | Finish retiring it, or change the lifecycle |
| Conflicting route | A hostname whose declared `routesTo` and AIO's domain record point to different components | Correct the file or the domain |
| Catalog error | Any error in the files (duplicate refs, relations to missing entities) | Fix the file |

## Rules

- **The catalog is not a secret store.** Attribute names such as `password`, `token`, `secret`, `apiKey` or `parUrl` are
  rejected, and so are values containing private keys, URLs with a password, or pre-authenticated upload links. Name the
  Kubernetes Secret instead (`attributes: {secretRef: aio-validation/aio-backup-offsite}`).
- Owners are groups, never personal names or emails.
- Mark retired things `lifecycle: deprecated` until they are gone, then delete the entry.

## Who sees what

Admins see the whole catalog and its problems. Other users see their own projects' entities in full, plus the
entities directly connected to them as summaries (kind, name, title, type), with no infrastructure details.

## API

| Call | Returns |
|---|---|
| `GET /api/catalog` | entities, relations, problems, builtAt |
| `GET /api/catalog/schema` | the kinds and relation types |
| `GET /api/catalog/entity?ref=` | one entity with its incoming and outgoing relations |
| `GET /api/catalog/impact?ref=` | what would be affected, with the path for each |
| `GET /api/catalog/project/{id}` | the project's entry: owner, system, depends on, affected, suggested entry |
| `GET /api/catalog/drift` | admin only: where `catalog/` and AIO disagree |
| `POST /api/catalog/refresh` | admin only: rebuild now |
