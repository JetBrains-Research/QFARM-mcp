#!/usr/bin/env bash
# Installs the pinned QFARM engine jar at engine/qfarm.jar, where the Dockerfile, run_local.sh and the
# engine contract test expect it. The pin lives in .teamcity/engine.properties, not here.
#
#   scripts/fetch-engine.sh                 download the pinned build from TeamCity
#   scripts/fetch-engine.sh --from <jar>    install a jar you already have (still checksum-verified)
#
# Downloads run as TeamCity's guest user unless TC_TOKEN is set, in which case it is sent as a bearer
# token. In TeamCity itself this script is not used: the build's artifact dependency delivers the jar.
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
dest="$root/engine/qfarm.jar"

pin() {
  local v
  v="$(sed -n "s/^$1=\(.*\)$/\1/p" "$root/.teamcity/engine.properties")"
  [[ -n "$v" ]] || { echo "the engine pin has no $1" >&2; exit 1; }
  printf '%s' "$v"
}
version="$(pin QFARM_VERSION)"
artifact="$(pin QFARM_ARTIFACT)"
sha256="$(pin QFARM_SHA256)"

sha256_of() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

mkdir -p "$root/engine"
# Verify before overwriting: a half-written or wrong jar is worse than a stale one.
tmp="$(mktemp "$dest.XXXXXX")"
trap 'rm -f "$tmp"' EXIT

if [[ "${1:-}" == "--from" ]]; then
  [[ -f "${2:-}" ]] || { echo "usage: $0 --from <path to $artifact>" >&2; exit 2; }
  cp "$2" "$tmp"
  source_desc="$2"
else
  tc_url="$(pin QFARM_TC_URL)"
  build_type="$(pin QFARM_TC_BUILD_TYPE)"
  build_number="$(pin QFARM_TC_BUILD_NUMBER)"
  path="app/rest/builds/buildType:$build_type,number:$build_number/artifacts/content/$artifact"
  auth=()
  if [[ -n "${TC_TOKEN:-}" ]]; then
    auth=(-H "Authorization: Bearer $TC_TOKEN")
    url="$tc_url/$path"
  else
    url="$tc_url/guestAuth/$path"
  fi
  curl -fsSL --retry 3 --retry-all-errors "${auth[@]}" -o "$tmp" "$url" || {
    echo "download failed: $url" >&2
    echo "if guest access is disabled, set TC_TOKEN, or use --from with a jar you already have" >&2
    exit 1
  }
  source_desc="$build_type #$build_number"
fi

actual="$(sha256_of "$tmp")"
if [[ "$actual" != "$sha256" ]]; then
  echo "checksum mismatch for $artifact: expected $sha256, got $actual" >&2
  exit 1
fi

chmod 0644 "$tmp"   # mktemp creates 0600; the jar is not a secret
mv "$tmp" "$dest"
trap - EXIT
echo "engine $version ($source_desc) -> $dest"
