# Deploying a qfarm-mcp bundle

A bundle (`qfarm-mcp-<version>-<sha>+engine-<engine>-<arch>.tar.gz`, built by TeamCity or
`scripts/build-bundle.sh`) contains everything the server needs, including the QFARM engine. The
host needs only Docker; nothing is pulled from a registry at install time.

```
images.tar           the server image (engine baked in) and postgres:16
docker-compose.yml   the three services: server, postgres, retention reaper
.env.example         settings template
install.sh           install / upgrade
MANIFEST             server and engine versions, TeamCity engine build, checksums
```

## Host prerequisites

- Linux on the bundle's architecture (`platform=` in `MANIFEST`; amd64 unless built with
  `PLATFORM=linux/arm64` for Graviton).
- Docker Engine with the compose plugin. On Amazon Linux 2023:
  ```bash
  sudo dnf install -y docker && sudo systemctl enable --now docker
  sudo mkdir -p /usr/local/lib/docker/cli-plugins
  sudo curl -fsSL -o /usr/local/lib/docker/cli-plugins/docker-compose \
    "https://github.com/docker/compose/releases/latest/download/docker-compose-linux-$(uname -m)"
  sudo chmod +x /usr/local/lib/docker/cli-plugins/docker-compose
  ```
- Disk: uploads, results and the database live in Docker volumes under `/var/lib/docker`. Size the
  EBS volume for `MAX_UPLOAD_MB` x the uploads you expect to keep for `RETENTION_DAYS`, plus ~5 GB for
  the images.
- Security group: open the server port (`HOST_PORT`, default 8080) **only** to trusted clients. The
  server has no authentication, so put TLS and access control in front of it (an ALB, or set
  `TLS_CERT` / `TLS_KEY`) before exposing it any wider.

## Install

```bash
scp qfarm-mcp-*.tar.gz ec2-user@host:
ssh ec2-user@host
tar xzf qfarm-mcp-*.tar.gz && cd qfarm-mcp-*/
sudo ./install.sh                          # installs into /opt/qfarm-mcp
```

On first install this creates `/opt/qfarm-mcp/.env` with a random `DB_PASSWORD`. Edit it, at least
`PUBLIC_BASE_URL` and the sizing block (it has suggestions per instance size), then apply:

```bash
cd /opt/qfarm-mcp && sudo docker compose up -d --force-recreate
curl localhost:8080/v1/healthz             # "engine":{"ok":true,...,"version":"0.1.23"}
```

## Upgrade

Unpack the new bundle anywhere and run its `install.sh` again. It loads the new images, replaces the
compose file, keeps `.env`, and recreates the containers. Data is kept: the compose project is always
named `qfarm-mcp-bundle`, so the volumes `qfarm-mcp-bundle_qfarm-data` and `qfarm-mcp-bundle_pgdata`
are reused. The server applies its (idempotent) schema script on start-up.

Jobs still running when an upgrade restarts the server do not resume. On start-up they are marked
failed, so clients polling them get a terminal answer. Check the logs before upgrading a busy
instance. Searches stored by an older engine version can still be validated after the upgrade.

## Operate

```bash
cd /opt/qfarm-mcp
sudo docker compose ps
sudo docker compose logs -f qfarm-mcp
cat MANIFEST                                 # which server and engine build is running
sudo docker compose down                     # stop; add -v ONLY to delete all data
```
