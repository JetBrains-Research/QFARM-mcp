#!/usr/bin/env bash
# Downloads the pinned QFARM engine jar to the repo root, for running the server outside Docker.
# The pin is not duplicated here: it is read out of the Dockerfile's ARG defaults, so local dev and
# the image always run the same engine build. Needs TC_TOKEN in the environment or in .env.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
dest="$root/qfarm.jar"

# shellcheck disable=SC1091
[[ -f "$root/.env" ]] && source "$root/.env"
: "${TC_TOKEN:?set TC_TOKEN (a TeamCity access token) in the environment or .env}"

pin() { sed -n "s/^ARG $1=\(.*\)$/\1/p" "$root/Dockerfile"; }
tc_url="$(pin TC_URL)"
build_id="$(pin QFARM_BUILD_ID)"
# The artifact is published under its version (qfarm-<version>.jar), so the name is part of the pin.
artifact="$(pin QFARM_ARTIFACT)"
sha256="$(pin QFARM_SHA256)"

if [[ "$build_id" == REPLACE_ME || "$sha256" == REPLACE_ME ]]; then
  echo "engine pin not set: fill in QFARM_BUILD_ID and QFARM_SHA256 in the Dockerfile" >&2
  exit 1
fi
if [[ -z "$artifact" ]]; then
  echo "no QFARM_ARTIFACT ARG in the Dockerfile: cannot tell which artifact to download" >&2
  exit 1
fi

# Verify before overwriting: a half-written jar is worse than a stale one.
tmp="$(mktemp "$dest.XXXXXX")"
trap 'rm -f "$tmp"' EXIT
curl -fsSL --retry 3 --retry-all-errors \
  -H "Authorization: Bearer $TC_TOKEN" \
  -o "$tmp" \
  "$tc_url/app/rest/builds/id:$build_id/artifacts/content/$artifact"
echo "$sha256  $tmp" | shasum -a 256 -c - >/dev/null

mv "$tmp" "$dest"
trap - EXIT
echo "engine build $build_id ($artifact) -> $dest"
