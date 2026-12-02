#!/usr/bin/env bash
# Installs or upgrades qfarm-mcp from this bundle. Needs only Docker with the compose plugin.
#
#   ./install.sh                      install into /opt/qfarm-mcp (or $QFARM_MCP_HOME)
#   QFARM_MCP_HOME=~/qfarm ./install.sh
#
# What it does, every time:
#   1. docker load the images shipped in images.tar -- nothing is pulled from a registry;
#   2. copy docker-compose.yml and MANIFEST into the install directory;
#   3. create .env there from .env.example with a random DB_PASSWORD -- only if there is none yet,
#      so an upgrade keeps your settings;
#   4. docker compose up -d, then wait until /v1/healthz reports a usable engine.
# Data lives in the named volumes qfarm-mcp-bundle_qfarm-data and qfarm-mcp-bundle_pgdata, which upgrades keep.
set -euo pipefail

bundle="$(cd "$(dirname "$0")" && pwd)"
home="${QFARM_MCP_HOME:-/opt/qfarm-mcp}"

say() { printf '==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

command -v docker >/dev/null || die "docker is not installed"
docker compose version >/dev/null 2>&1 || die "the docker compose plugin is not installed"
docker info >/dev/null 2>&1 || die "cannot reach the Docker daemon (is it running? is this user in the docker group?)"

say "bundle: $(sed -n 's/^bundle=//p' "$bundle/MANIFEST")"

host_arch="$(docker info --format '{{.Architecture}}')"
bundle_platform="$(sed -n 's/^platform=//p' "$bundle/MANIFEST")"
case "$host_arch/$bundle_platform" in
  x86_64/linux/amd64|amd64/linux/amd64|aarch64/linux/arm64|arm64/linux/arm64) ;;
  *) die "this bundle is for $bundle_platform but the Docker host is $host_arch; build one with PLATFORM=..." ;;
esac

say "loading images"
docker load -i "$bundle/images.tar"

mkdir -p "$home"
cp "$bundle/docker-compose.yml" "$bundle/MANIFEST" "$bundle/.env.example" "$home/"
[[ -f "$bundle/DEPLOY.md" ]] && cp "$bundle/DEPLOY.md" "$home/"

host_cpus="$(docker info --format '{{.NCPU}}')"
host_mem_gb="$(( $(docker info --format '{{.MemTotal}}') / 1024 / 1024 / 1024 ))"

set_key() { # set_key KEY VALUE FILE
  local tmp; tmp="$(mktemp)"
  sed "s|^$1=.*|$1=$2|" "$3" > "$tmp" && cat "$tmp" > "$3" && rm -f "$tmp"
}

if [[ ! -f "$home/.env" ]]; then
  cp "$home/.env.example" "$home/.env"
  chmod 600 "$home/.env"
  # od reads a fixed number of bytes, so nothing in the pipe dies of SIGPIPE under pipefail.
  set_key DB_PASSWORD "$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')" "$home/.env"
  # Size for this host: the whole container gets every core and ~90% of memory, and one job at a time
  # gets all of that but 2 GB of headroom for the server. Tune in .env afterwards.
  container_mem=$(( host_mem_gb * 9 / 10 )); (( container_mem >= 2 )) || container_mem=2
  job_mem=$(( container_mem - 2 )); (( job_mem >= 1 )) || job_mem=1
  set_key CONTAINER_CPUS "$host_cpus" "$home/.env"
  set_key CONTAINER_MEMORY "${container_mem}g" "$home/.env"
  set_key JOB_CPUS "$host_cpus" "$home/.env"
  set_key JOB_MEMORY "${job_mem}g" "$home/.env"
  set_key MAX_CONCURRENT_JOBS 1 "$home/.env"
  say "created $home/.env: random DB_PASSWORD, sized for $host_cpus CPUs / ${host_mem_gb} GB" \
      "(1 job x ${job_mem}g) -- review PUBLIC_BASE_URL and the sizing in it"
else
  say "keeping existing $home/.env"
fi

# Docker refuses to create a container whose CPU limit exceeds the host; say so in our words.
want_cpus="$(sed -n 's/^CONTAINER_CPUS=//p' "$home/.env")"
if [[ -n "$want_cpus" ]] && awk -v w="$want_cpus" -v h="$host_cpus" 'BEGIN { exit !(w > h) }'; then
  die "CONTAINER_CPUS=$want_cpus in $home/.env, but this host has $host_cpus CPUs; lower it and re-run"
fi

say "starting services"
cd "$home"
docker compose up -d --remove-orphans

port="$(sed -n 's/^HOST_PORT=//p' .env)"
url="http://localhost:${port:-8080}/v1/healthz"
say "waiting for $url"
for _ in $(seq 1 60); do
  body="$(curl -fsS "$url" 2>/dev/null || true)"
  if [[ "$body" == *'"engine":{"ok":true'* ]]; then
    say "healthy: $body"
    exit 0
  fi
  if [[ "$body" == *'"engine":{"ok":false'* ]]; then
    die "server is up but the engine is unusable: $body"
  fi
  sleep 5
done
docker compose ps
die "server did not become healthy within 5 minutes; see: docker compose -f $home/docker-compose.yml logs qfarm-mcp"
