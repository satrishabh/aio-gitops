# Tenant isolation in the shared env namespaces

**Status:** phase 1 (labels and same-tenant policies) is in this change; phase 2 (enforcement) is a separate change,
to apply only after the phase 1 checks below pass. Per-tenant namespaces are a later, separate migration (section 6).

## 1. Why

Every app of an environment runs in one shared namespace (`dev`, `staging`, `prod`). Until now the namespace policy
`allow-ingress-controller-and-same-namespace` lets **every pod in the namespace reach every other pod**: a sandbox
pod (user projects such as sample-app, running unreviewed code) can connect to Sarvaikam's identity service
(`user-profile-manager`, Keycloak) and the Learn backend (`sarvaikam`) directly. Only network reachability is the gap: the pods' default service accounts cannot read Secrets, and cross-tenant calls today all go through public
URLs (Traefik), never in-cluster.

## 2. Tenants

| Tenant | Apps |
|---|---|
| `sarvaikam` | sarvaikam, sarvaikam-home, sarvaika-blog, blog, user-profile-manager, docgen, docbucket |
| `sandbox` | checkaccess, sample-app, my-react-vite |

The tenant is a GitOps value (`tenant:` in `apps/<app>/values-<env>.yaml`). ScaleSafe, the first tenant planned
here, left this platform on 2026-12-03 (moved to Google Cloud; its apps were removed from GitOps on 2026-12-04). New projects have no tenant until one is set (they keep today's same-namespace behaviour).

## 3. How it works

NetworkPolicies add up: a pod accepts traffic that **any** policy selecting it allows.

- **Chart** (`helm/app`, `tenant:` set): pod label `aio.platform/tenant=<tenant>` and a NetworkPolicy
  `<app>-same-tenant` letting pods with the same tenant label reach the app.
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
   replica apps are briefly unavailable: `user-profile-manager` takes about a minute, so sign-in pauses); pick a
   quiet time. Apps without auto-sync (`sarvaikam-dev`, `sarvaikam-home-dev`, all prod apps) need a manual sync.
2. Check that every app pod is labelled (only Job, ACME solver and night-scaler pods may show no tenant):

   ```sh
   for ns in dev staging prod; do kubectl -n $ns get pods -L aio.platform/tenant --no-headers | awk -v ns=$ns '$NF=="" || $NF=="<none>" {print ns": "$1}'; done
   kubectl get networkpolicy -A -l aio.platform/tenant --no-headers | wc -l     # one per labelled app and env
   ```
3. Check the apps work as before (AIO sign-in, Learn sign-in and progress, the blog, sarvaikam.com).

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
# a sandbox pod must NOT reach Sarvaikam's identity service directly; a sarvaikam pod must
kubectl -n dev run tenant-probe-sandbox --rm -i --restart=Never --image=busybox:1.37 -l aio.platform/tenant=sandbox -- nc -zv -w 3 user-profile-manager 80     # expect: timed out
kubectl -n dev run tenant-probe-sarvaikam --rm -i --restart=Never --image=busybox:1.37 -l aio.platform/tenant=sarvaikam -- nc -zv -w 3 user-profile-manager 80 # expect: open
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
- **Egress is open**, as before (GitHub, registries, Let's Encrypt, OCI Object Storage).
- **Per-tenant namespaces** (`<env>-<tenant>`) remove the first two limits. Apps of a tenant address each other by
  short Service names, so a tenant moves as one unit.
- **Enforcement engine:** on the Oracle core (k3s) NetworkPolicies are enforced by k3s's built-in kube-router
  controller; nothing extra to install.
