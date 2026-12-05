#!/usr/bin/env python3
"""Copy AIO's Argo CD Applications from AKS to the Oracle core, re-pointed at the cluster name 'oracle'.

The database restore brings AIO's projects, but Argo CD's Applications live in the AKS cluster. This reads them as
JSON (kubectl --context <aks> -n argocd get applications.argoproj.io -o json) and prints a List for the core:
ScaleSafe and connector apps are skipped, destination.name azure -> oracle, status and server fields dropped.
Sync policy is kept, so apps without auto-sync (e.g. sarvaikam-dev, the prod apps) need a manual sync.
  kubectl --context creative -n argocd get applications.argoproj.io -o json > aks-apps.json
  python3 -I ops/oracle/copy-argo-apps.py aks-apps.json | KUBECONFIG=~/.kube/oracle-core.yaml kubectl apply -f -
"""
import json
import sys

src = json.load(open(sys.argv[1]))
out = []
for a in src["items"]:
    m, sp = a["metadata"], a["spec"]
    if m["name"].startswith("scalesafe") or sp.get("project") != "apps":
        continue
    if sp["destination"].get("name") != "azure":
        sys.exit(f"{m['name']}: unexpected destination {sp['destination']}")
    sp["destination"]["name"] = "oracle"
    labels = dict(m.get("labels", {}))
    labels["aio.platform/cluster"] = "oracle"
    out.append({"apiVersion": "argoproj.io/v1alpha1", "kind": "Application",
                "metadata": {"name": m["name"], "namespace": "argocd", "labels": labels}, "spec": sp})
json.dump({"apiVersion": "v1", "kind": "List", "items": out}, sys.stdout, indent=1)
print(f"{len(out)} applications", file=sys.stderr)
