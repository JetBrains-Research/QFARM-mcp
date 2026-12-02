#!/usr/bin/env bash
# Builds the deployable bundle: dist/qfarm-mcp-<version>-<sha>+engine-<engine>-<arch>.tar.gz
#
# The bundle is a folder with the Docker images (server + engine, postgres), a compose file, an env
# template, install.sh and a MANIFEST. On the target host it needs nothing but Docker: unpack it and
# run ./install.sh. See deploy/DEPLOY.md.
#
# Runs identically on a laptop and in TeamCity. Inputs:
#   engine/qfarm.jar   the engine, as pinned in .teamcity/engine.properties (TeamCity's artifact dependency puts
#                      it there; locally, scripts/fetch-engine.sh) -- its sha256 is checked here
#   PLATFORM           target platform, default linux/amd64 (linux/arm64 for Graviton instances)
#   OUT_DIR            where the tarball goes, default dist/
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"

platform="${PLATFORM:-linux/amd64}"
out_dir="${OUT_DIR:-$root/dist}"
arch="${platform#linux/}"

die() { printf 'error: %s\n' "$*" >&2; exit 1; }
say() { printf '==> %s\n' "$*"; }

pin() {
  local v
  v="$(sed -n "s/^$1=\(.*\)$/\1/p" .teamcity/engine.properties)"
  [[ -n "$v" ]] || die "the engine pin has no $1"
  printf '%s' "$v"
}
sha256_of() {
  if command -v sha256sum >/dev/null; then sha256sum "$1" | cut -d' ' -f1; else shasum -a 256 "$1" | cut -d' ' -f1; fi
}

# postgres:16, by its multi-arch index digest; `docker pull --platform` picks the right image from it.
# Bump deliberately, together with POSTGRES_TAG: `docker buildx imagetools inspect postgres:16`.
POSTGRES_REF="postgres@sha256:ce81150802644ddfac1db4da9e63be6f2a3818aa6ee98a7a28838aeea65dc37a"
POSTGRES_TAG="16"

# --- 1. inputs ------------------------------------------------------------------------------------
engine_version="$(pin QFARM_VERSION)"
engine_sha="$(pin QFARM_SHA256)"
engine_build="$(pin QFARM_TC_BUILD_TYPE) #$(pin QFARM_TC_BUILD_NUMBER)"

[[ -f engine/qfarm.jar ]] || die "engine/qfarm.jar is missing: run scripts/fetch-engine.sh (TeamCity: check the artifact dependency)"
actual_sha="$(sha256_of engine/qfarm.jar)"
[[ "$actual_sha" == "$engine_sha" ]] || die "engine/qfarm.jar sha256 $actual_sha does not match .teamcity/engine.properties ($engine_sha)"

server_version="$(sed -n 's/^version = "\(.*\)"$/\1/p' build.gradle.kts)"
[[ -n "$server_version" ]] || die "cannot read version from build.gradle.kts"
git_sha="$(git rev-parse --short=10 HEAD 2>/dev/null || echo unknown)"
if [[ -n "$(git status --porcelain --untracked-files=no 2>/dev/null)" ]]; then
  git_sha="$git_sha-dirty"
fi

server_tag="$server_version-$git_sha"
bundle="qfarm-mcp-$server_version-$git_sha+engine-$engine_version-$arch"
say "building $bundle"

command -v docker >/dev/null || die "docker is not installed"
docker info >/dev/null 2>&1 || die "cannot reach the Docker daemon"

# --- 2. images --------------------------------------------------------------------------------------
say "building qfarm-mcp:$server_tag for $platform"
docker buildx build \
  --platform "$platform" \
  --load \
  --build-arg "QFARM_VERSION=$engine_version" \
  --build-arg "GIT_SHA=$git_sha" \
  -t "qfarm-mcp:$server_tag" \
  .

say "pulling $POSTGRES_REF for $platform"
docker pull --platform "$platform" "$POSTGRES_REF"
docker tag "$POSTGRES_REF" "qfarm-mcp/postgres:$POSTGRES_TAG"

for image in "qfarm-mcp:$server_tag" "qfarm-mcp/postgres:$POSTGRES_TAG"; do
  got="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$image")"
  [[ "$got" == "$platform" ]] || die "$image is $got, expected $platform"
done

# --- 3. stage the bundle folder ---------------------------------------------------------------------
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
stage="$work/$bundle"
mkdir -p "$stage"

say "saving images"
# Uncompressed: the outer tarball is gzipped, and compressing twice only costs time.
docker save -o "$stage/images.tar" "qfarm-mcp:$server_tag" "qfarm-mcp/postgres:$POSTGRES_TAG"

sed -e "s/@SERVER_TAG@/$server_tag/" -e "s/@POSTGRES_TAG@/$POSTGRES_TAG/" \
  deploy/docker-compose.yml > "$stage/docker-compose.yml"
grep -q '@[A-Z_]*@' "$stage/docker-compose.yml" && die "unfilled placeholder in docker-compose.yml"
cp deploy/.env.example "$stage/.env.example"
cp deploy/install.sh "$stage/install.sh"
cp deploy/DEPLOY.md "$stage/DEPLOY.md"
chmod +x "$stage/install.sh"

cat > "$stage/MANIFEST" <<EOF
bundle=$bundle
built_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)
platform=$platform
server_version=$server_version
git_sha=$git_sha
server_image=qfarm-mcp:$server_tag
server_image_id=$(docker image inspect --format '{{.Id}}' "qfarm-mcp:$server_tag")
engine_version=$engine_version
engine_teamcity_build=$engine_build
engine_sha256=$engine_sha
postgres_image=qfarm-mcp/postgres:$POSTGRES_TAG
postgres_source=$POSTGRES_REF
images_sha256=$(sha256_of "$stage/images.tar")
EOF

# --- 4. tarball ---------------------------------------------------------------------------------------
mkdir -p "$out_dir"
tarball="$out_dir/$bundle.tar.gz"
tar -C "$work" -czf "$tarball" "$bundle"
say "wrote $tarball ($(du -h "$tarball" | cut -f1))"
