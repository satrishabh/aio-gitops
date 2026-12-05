#!/usr/bin/env python3
"""Point GitOps values at the multi-arch images from images.lock (python3 -I ops/oracle/retag-gitops.py [--write]).

Safe before cutover: each multi-arch image also contains the amd64 build AKS pulls. Only an environment that runs
exactly the rebuilt commit is changed (its tag is that commit's 12-char SHA, or the digest AIO's ci_runs recorded for
it in projects.tsv); anything else is reported and left alone. Without --write it only reports. Sets
image.tag: "sha256:<index digest>" (the chart renders repository@digest).
"""
import os, re, sys
here = os.path.dirname(os.path.abspath(__file__)); root = os.path.dirname(os.path.dirname(here))
# digests that AKS runs by digest, mapped to the commit they were built from (ci_runs, 2026-12-03)
KNOWN = {"sha256:9b6605c124fd837aa55006ab6ef32571f97288876a0f1273968bc70ee1cb94fb": "0bee3f3507d0",
         "sha256:e3c2bdd31be308169d9cedfc8f33e1480597964056caa56dfff89eb8cfa01983": "bfb0ae002791"}
write = "--write" in sys.argv
lock = {}
for line in open(os.path.join(here, "images.lock")):
    app, ref, digest, commit = line.rstrip("\n").split("\t")
    lock[app] = (digest, commit[:12])
changed = 0
for app, (digest, commit) in sorted(lock.items()):
    for env in ("dev", "staging", "prod"):
        path = os.path.join(root, "apps", app, f"values-{env}.yaml")
        if not os.path.exists(path):
            continue
        text = open(path).read()
        m = re.search(r'(?m)^image:\n(?:  .*\n)*?  tag: *"?([^"\n]+)"?\n', text)
        if not m:
            continue
        current = m.group(1).strip()
        runs = KNOWN.get(current, current[:12])
        if current == digest:
            print(f"ok       {app}/{env}: already multi-arch"); continue
        if runs != commit:
            print(f"SKIP     {app}/{env}: runs {current[:19]}, rebuilt commit is {commit}"); continue
        new = text[:m.start(1)] + digest + text[m.end(1):]
        print(f"{'retag' if write else 'would'}    {app}/{env}: {current[:19]} -> {digest[:19]}")
        if write:
            open(path, "w").write(new); changed += 1
print(f"{changed} file(s) changed" if write else "dry run; pass --write to change the files")
