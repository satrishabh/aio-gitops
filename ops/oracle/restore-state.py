#!/usr/bin/env python3
"""Restore Secrets and ConfigMaps from the AKS backup into the Oracle core (prints manifests; pipe to kubectl apply).

    python3 -I restore-state.py ~/aio-azure-backup-2026-12-02 | kubectl apply --server-side --force-conflicts -f -

Restored: namespaces aio-platform, aio-validation, dev, staging, prod, ci, plus Argo CD's settings (argocd-cm,
argocd-rbac-cm, argocd-secret: GitHub SSO, admin, signing key) and repository credentials.
Skipped: anything named scalesafe* (ScaleSafe moves later), TLS certificates outside aio-validation (cert-manager
re-issues them; aio-validation keeps the Postgres CA and server certificate so app trust stays valid), cert-manager
ACME challenge objects, controller-owned objects (Tekton, kube-system, cert-manager, CrowdSec), and Helm records.
Nothing is printed except the manifests; secret values are never logged.
"""
import json, os, sys

APP_NAMESPACES = ["aio-platform", "aio-validation", "dev", "staging", "prod", "ci"]
ARGOCD_KEEP = {"argocd-cm", "argocd-rbac-cm", "argocd-secret"}

def wanted(kind, ns, obj):
    m = obj["metadata"]; name = m["name"]; labels = m.get("labels") or {}
    if name.startswith(("scalesafe", "cm-acme", "sh.helm.")) or name == "kube-root-ca.crt":
        return False
    if kind == "Secret" and obj.get("type") == "kubernetes.io/tls" and ns != "aio-validation":
        return False
    if ns == "argocd":
        return name in ARGOCD_KEEP or labels.get("argocd.argoproj.io/secret-type") in ("repository", "repo-creds")
    return ns in APP_NAMESPACES

def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    base = os.path.expanduser(sys.argv[1])
    out, counts = [], {}
    for ns in APP_NAMESPACES + ["argocd"]:
        for kind, prefix in (("Secret", "secrets"), ("ConfigMap", "configmaps")):
            path = os.path.join(base, f"{prefix}-{ns}.json")
            if not os.path.exists(path):
                continue
            for obj in json.load(open(path))["items"]:
                if not wanted(kind, ns, obj):
                    continue
                obj = dict(obj); obj["apiVersion"] = "v1"; obj["kind"] = kind
                m = obj["metadata"] = {k: v for k, v in obj["metadata"].items() if k in ("name", "namespace", "labels", "annotations")}
                m["namespace"] = ns
                if m.get("annotations"):
                    m["annotations"] = {k: v for k, v in m["annotations"].items() if not k.startswith(("kubectl.kubernetes.io/", "meta.helm.sh/"))}
                out.append(obj)
                counts[f"{kind}/{ns}"] = counts.get(f"{kind}/{ns}", 0) + 1
    json.dump({"apiVersion": "v1", "kind": "List", "items": out}, sys.stdout)
    print("\n" + ", ".join(f"{k}={v}" for k, v in sorted(counts.items())), file=sys.stderr)

if __name__ == "__main__":
    main()
