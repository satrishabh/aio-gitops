# Tenant isolation in the shared env namespaces

**Status:** phase 1 (labels and same-tenant policies) is in this change; phase 2 (enforcement) is a separate change,
to apply only after the phase 1 checks below pass. Per-tenant namespaces are a later, separate migration (section 6).

## 1. Why

Every app of an environment runs in one shared namespace (`dev`, `staging`, `prod`). Until now the namespace policy
`allow-ingress-controller-and-same-namespace` let **every pod in the namespace reach every other pod**: a Sarvaikam
or sandbox pod could connect to ScaleSafe's Postgres (`scalesafe-postgres:5432`) and Keycloak. Only network reachability
is the gap: the pods' default service accounts cannot read Secrets, and cross-tenant calls today all go through public
URLs (Traefik), never in-cluster.

## 2. Tenants

| Tenant | Apps |
|---|---|
| `scalesafe` | scalesafe-admin, -app, -clients, -contact, -esign, -kyc, -orchestrator, -partners, -site, -verification; scalesafe-data (Postgres, Keycloak) |
| `sarvaikam` | sarvaikam, sarvaikam-home, sarvaika-blog, blog, user-profile-manager, docgen, docbucket |
| `sandbox` | checkaccess, sample-app, my-react-vite |

The tenant is a GitOps value (`tenant:` in `apps/<app>/values-<env>.yaml`); scalesafe-data carries the label in its
manifests. New projects have no tenant until one is set (they keep today's same-namespace behaviour).

## 3. How it works

NetworkPolicies add up: a pod accepts traffic that **any** policy selecting it allows.

- **Chart** (`helm/app`, `tenant:` set): pod label `aio.platform/tenant=<tenant>` and a NetworkPolicy
  `<app>-same-tenant` letting pods with the same tenant label reach the app.
- **scalesafe-data**: the same label on Postgres and Keycloak, and `scalesafe-data-same-tenant`.
- **Namespace policy, phase 2**: `allow-ingress-controller-and-same-namespace` is replaced by
  - `allow-ingress-controller`: every pod accepts traffic from the ingress controller namespace (Traefik, and the
    cert-manager HTTP-01 solvers it fronts);
  - `allow-same-namespace-untenanted`: pods **without** a tenant label still accept traffic from any pod in the
    namespace (unlabelled projects, CNPG/connector pods, ACME solvers).

  Result: a labelled pod accepts only its own tenant plus Traefik.

Phase 1 alone changes nothing about traffic (the old namespace policy still allows everything), which is why it is
safe to roll out app by app. Enforcing before every tenant pod is labelled would cut a labelled server off from its
not-yet-labelled clients.

## 4. Phase 1 rollout (this change)

1. Merge. Argo CD syncs each app; the pod template changed, so **every labelled app restarts once** (rolling; single-
   replica apps are briefly unavailable). **scalesafe-postgres restarts** (a few seconds of database downtime for
   ScaleSafe dev); pick a quiet time. ScaleSafe dev sleeps 23:00-08:00 IST, so sync during the day.
2. Check that every app pod is labelled (only Job, ACME solver and night-scaler pods may show no tenant):

   ```sh
   for ns in dev staging prod; do kubectl -n $ns get pods -L aio.platform/tenant --no-headers | awk -v ns=$ns '$NF=="" || $NF=="<none>" {print ns": "$1}'; done
   kubectl get networkpolicy -A -l aio.platform/tenant --no-headers | wc -l     # one per labelled app and env, plus scalesafe-data
   ```
3. Check the apps work as before (ScaleSafe sign-in at id.scalesafe.capital, a ScaleSafe flow that calls the
   orchestrator, Learn, the blog, AIO sign-in).

## 5. Phase 2: enforcement (separate change)

Apply only after section 4 passes. The change updates `ClusterAccess.networkPolicies` (new namespaces and clusters) and
`ops/portable/azure-network-policies.yaml`; the live namespaces are switched with:

```sh
kubectl apply -f ops/portable/azure-network-policies.yaml
for ns in dev staging prod; do kubectl -n $ns delete networkpolicy allow-ingress-controller-and-same-namespace --ignore-not-found; done
```

Apply first, then delete the old policy, so no moment has less than the new rules.

**Verify** with throwaway pods (no app changes):

```sh
# a sandbox pod must NOT reach ScaleSafe's Postgres; a ScaleSafe pod must
kubectl -n dev run tenant-probe-sandbox --rm -i --restart=Never --image=busybox:1.37 -l aio.platform/tenant=sandbox -- nc -zv -w 3 scalesafe-postgres 5432   # expect: timed out
kubectl -n dev run tenant-probe-scalesafe --rm -i --restart=Never --image=busybox:1.37 -l aio.platform/tenant=scalesafe -- nc -zv -w 3 scalesafe-postgres 5432 # expect: open
```

Then re-run the functional checks of section 4.3.

**Rollback** (immediate, no restarts): re-create the old policy in each namespace:

```sh
for ns in dev staging prod; do kubectl -n $ns apply -f - <<EOF
apiVersion: networking.k8s.io/v1
kind: NetworkPolicy
metadata: {name: allow-ingress-controller-and-same-namespace, namespace: $ns}
spec:
  podSelector: {}
  policyTypes: [Ingress]
  ingress:
    - from:
        - namespaceSelector: {matchLabels: {kubernetes.io/metadata.name: aio-ingress}}
        - podSelector: {}
EOF
done
```

## 6. Known limits, and what per-tenant namespaces add

- **Isolation is network-only.** Namespaced quotas, RBAC and the blast radius of a namespace stay shared.
- **Any app's GitOps path can add a NetworkPolicy** (the `apps` AppProject allows all namespaced kinds), and a policy
  can open other tenants' pods in the same namespace. Today only the platform and catalog write those paths; closing
  it needs per-tenant namespaces with per-tenant AppProjects, or an admission policy (Kyverno) that rejects
  NetworkPolicies outside the chart's `<app>-same-tenant` shape.
- **Egress is open**, as before (GitHub, registries, Let's Encrypt, Azure Blob).
- **Per-tenant namespaces** (`<env>-<tenant>`) remove the first two limits. ScaleSafe's services address each other by
  short names (`http://scalesafe-orchestrator`, `scalesafe-postgres:5432`), so a tenant moves as one unit; Postgres's
  8 GiB volume moves by dump and restore. Plan that as its own rehearsed migration before ScaleSafe goes to prod.
