#!/usr/bin/env bash
# Rebuild the images the Oracle core needs for arm64 too (linux/amd64 + linux/arm64), from exactly the commits
# that run on AKS (projects.tsv). Run on a Mac with Docker Desktop (Apple silicon builds arm64 natively, amd64
# under emulation). Pushes ghcr.io/satrishabh/<app>:<commit12>-multiarch and records each index digest in
# images.lock. Existing tags are never overwritten, so the AKS apps are unaffected.
#
# Needs: docker login ghcr.io with a token that has write:packages, e.g.
#   gh auth refresh -h github.com -s write:packages && gh auth token | docker login ghcr.io -u satrishabh --password-stdin
# Usage: bash ops/oracle/rebuild-multiarch.sh [app ...]     (no args = every app in projects.tsv)
# PUSH=0 builds both architectures without pushing (checks the ARM build and fills the builder cache, so a later
# push run is fast); nothing is written to images.lock.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
registry="${REGISTRY:-ghcr.io/satrishabh}"
platforms="${PLATFORMS:-linux/amd64,linux/arm64}"
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
lock="$here/images.lock"; touch "$lock"

docker buildx inspect aio-multiarch >/dev/null 2>&1 || docker buildx create --name aio-multiarch --driver docker-container >/dev/null
only=" $* "
while IFS=$'\t' read -r app repo commit dockerfile context prebuild; do
  case "$app" in ''|'#'*) continue ;; esac
  [ -z "${*}" ] || [[ "$only" == *" $app "* ]] || continue
  echo "==> $app ($repo @ ${commit:0:12})"
  src="$work/$app"
  git clone -q --filter=blob:none "https://github.com/$repo.git" "$src"
  git -C "$src" checkout -q "$commit"
  full="$(git -C "$src" rev-parse HEAD)"
  if [ -n "${prebuild:-}" ]; then   # e.g. a Dockerfile that copies a jar built beforehand (checkaccess)
    echo "    pre-build: ${prebuild#*|}"
    docker run --rm -v "$src:/src" -w /src "${prebuild%%|*}" sh -c "${prebuild#*|}"
  fi
  tag="${full:0:12}-multiarch"
  docker buildx build --builder aio-multiarch --platform "$platforms" \
    -f "$src/$dockerfile" "$src/$context" \
    --label "org.opencontainers.image.source=https://github.com/$repo" \
    --label "org.opencontainers.image.revision=$full" \
    -t "$registry/$app:$tag" $([ "${PUSH:-1}" = 0 ] && echo "--output type=cacheonly" || echo "--push") \
    --metadata-file "$work/$app.json"
  if [ "${PUSH:-1}" = 0 ]; then echo "    built (not pushed)"; continue; fi
  digest="$(python3 -c "import json,sys; print(json.load(open(sys.argv[1]))['containerimage.digest'])" "$work/$app.json")"
  grep -v "^$app	" "$lock" > "$lock.tmp" || true
  printf '%s\t%s\t%s\t%s\n' "$app" "$registry/$app:$tag" "$digest" "$full" >> "$lock.tmp" && mv "$lock.tmp" "$lock"
  echo "    $digest"
done < "$here/projects.tsv"
echo "Recorded in $lock (commit it: digests are not secret)."
