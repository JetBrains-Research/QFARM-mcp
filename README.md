# QFARM MCP Server

An MCP server that wraps the [QFARM](https://github.com/JetBrains-Research) quantitative
association-rule-mining engine (`qfarm.jar`) and exposes three capabilities to MCP clients and AI
agents:

1. **Profile a dataset** — upload a CSV, get numeric columns with quantiles, non-numeric columns, the
   complete-row count, the engine's own `check` verdict and warnings, and an `upload_uuid`.
2. **Search** — mine rules of the form `A ∈ [a₁,a₂] ∧ B ∈ [b₁,b₂] ∧ … → T ∈ [t₁,t₂]` on an uploaded
   dataset (async), returning the summary text, a results archive, tree and runtime statistics, and a
   `search_uuid`.
3. **Validate** — re-evaluate a search's rules on a second dataset over the intersection of common
   numeric columns (async), returning the summary, an archive and a `validation_uuid`.

Transport is MCP **Streamable HTTP** at `/mcp` (protocol `2025-11-25`, Tasks extension advertised),
with a companion REST API at `/v1/*` for file transfer. Metadata lives in PostgreSQL, artifacts on a
files volume, and everything is deleted after `RETENTION_DAYS` (30 by default).

Built against **qfarm 0.1.23** (pinned in `.teamcity/engine.properties`).

---

## Quick start

```bash
scripts/fetch-engine.sh       # once: installs the pinned engine at engine/qfarm.jar
cp .env.example .env          # set DB_PASSWORD; sizing is optional
docker compose up -d --build
curl localhost:8080/v1/healthz
```

`healthz` reports whether the engine itself is usable, and which version is baked in:

```json
{"status":"ok","service":"qfarm-mcp","version":"0.1.0",
 "engine":{"ok":true,"error":null,"jar":"/opt/qfarm/qfarm.jar","version":"0.1.23"}}
```

To deploy on a server (e.g. AWS), use the bundle TeamCity builds instead. See "Build and deploy"
below.

Point an MCP client at `http://<host>:8080/mcp`.

---

## Connecting to Claude

### Claude Code (recommended)

Claude Code speaks Streamable HTTP natively and — importantly — has a shell, so it can perform the
upload step itself.

```bash
# just you, in this project (default scope)
claude mcp add --transport http qfarm http://localhost:8080/mcp

# everyone on the project, written to .mcp.json and committed
claude mcp add --transport http qfarm --scope project http://localhost:8080/mcp

# you, across all projects
claude mcp add --transport http qfarm --scope user http://localhost:8080/mcp
```

Check it, then use it:

```bash
claude mcp list          # expect: qfarm  ✔ Connected
claude mcp get qfarm
claude mcp remove qfarm
```

Inside a session, `/mcp` shows the server, its tools and its connection status.

The project-scoped form writes `.mcp.json` at the repository root:

```json
{
  "mcpServers": {
    "qfarm": {
      "type": "http",
      "url": "http://localhost:8080/mcp"
    }
  }
}
```

An entry with a `url` but no `"type"` is read as a stdio server and skipped — `"type": "http"` is
required. Claude Code asks for approval before using project-scoped servers.

### Claude Desktop / claude.ai

Both connect to remote MCP servers as **custom connectors**: Settings → Connectors → Add → *Add custom
connector*, then paste `http://localhost:8080/mcp` (Desktop, same machine) or your LAN/public URL.

Two caveats for this server:

- claude.ai in the browser cannot reach `localhost` or a private LAN address — the connector has to be
  reachable from Anthropic's servers, which means a public HTTPS URL and, realistically, the
  authentication this phase deliberately skips. Keep the browser client for a properly exposed
  deployment.
- **Neither has a shell**, so Claude cannot run the upload itself. Do the upload yourself and paste the
  `upload_uuid` into the conversation (see below).

### A first session

```
Profile the dataset I just uploaded, upload_uuid 2908454d-bac8-4564-861e-d77bbab7b749,
then mine rules for the top decile of y.
```

In Claude Code you can skip the manual step entirely:

```
Upload data/initial.csv to the qfarm server at http://localhost:8080, profile it,
then search for rules explaining the top 10% of y.
```

Claude will `curl` the upload, read the `upload_uuid` out of the response, and continue with
`qfarm.profile_dataset` and `qfarm.search`.

### Does the agent know it has to upload first?

It knows *that* it needs an `upload_uuid` and where one comes from — it does not automatically know
how to produce one without a shell. Three things make it explicit:

1. The `instructions` returned on `initialize` lead with the upload step and embed this deployment's
   own URL (from `PUBLIC_BASE_URL`), as a ready-to-run `curl`.
2. Every tool that consumes an `upload_uuid` says in its schema where the value comes from.
3. Calling a tool without one, or with an unknown one, returns a structured error whose `details`
   carry `how_to_obtain_upload_uuid` and the exact `curl` command — so the agent recovers from the
   mistake instead of guessing.

What the server cannot do is give a shell-less client a way to move bytes. With **Claude Code** the
loop closes on its own. With **Claude Desktop / claude.ai**, upload the file yourself and hand over
the `upload_uuid`.

### Two Claude Code settings worth knowing

- **Tool output limit.** Claude Code warns above 10,000 tokens of MCP output and truncates at 25,000.
  `qfarm.profile_dataset` returns eleven quantiles per numeric column, so a very wide dataset can
  approach that. Raise it with `MAX_MCP_OUTPUT_TOKENS=50000` if you hit it.
- **Per-request timeout.** Remote MCP servers have a 60-second per-request timer by default. Nothing
  here blocks that long — `qfarm.search` and `qfarm.validate` return a handle immediately and the work
  is polled — but if you add a slow tool, set `"timeout"` (milliseconds) on the server's `.mcp.json`
  entry.

---

## MCP tools

| Tool | Sync? | Purpose |
|---|---|---|
| `qfarm.profile_dataset` | sync | Profile of an upload: numeric columns + quantiles, non-numeric columns, `complete_numeric_rows`, `loadable`, `check_status`, `warnings`, `jar_error`. |
| `qfarm.search` | **async** | Rule mining. Task-augmented, or returns `{job_uuid, status}` for polling. |
| `qfarm.validate` | **async** | Validate a search's rules on a second dataset. |
| `get_result` | sync | Re-fetch a completed `search_uuid` / `validation_uuid`. |
| `list_parameters` | sync | Full parameter catalogue: name, CLI flag, type, default, allowed values, description. |
| `get_job_status` | sync | `{status, progress, result_uuid}` — the polling fallback for clients without Tasks. |
| `cancel_job` | sync | Cooperative cancel; equivalent to `tasks/cancel`. |

### Async: two ways to wait

`qfarm.search` and `qfarm.validate` declare `execution.taskSupport = "optional"`.

- **With the Tasks extension** — send the call with a `task` field. You get a `CreateTaskResult`; poll
  `tasks/get` for a progress snapshot and `tasks/result` for the payload. `tasks/list` and
  `tasks/cancel` work too. If you pass a `progressToken`, `notifications/progress` and
  `notifications/tasks/status` are pushed as the run advances.
- **Without it** — call the tool plainly. You immediately get `{job_uuid, status, search_uuid, …}`;
  poll `get_job_status` with the `job_uuid` (which is the same identifier as the task id).

### Resources

`qfarm://uploads/{uuid}/profile.json`, `qfarm://results/{uuid}/summary.txt`,
`qfarm://results/{uuid}/representative_rules.tsv`, `qfarm://results/{uuid}/archive.zip`, and the
`qfarm://validations/{uuid}/…` equivalents. Archives are returned as **links**, never inlined — read
the pointer resource for the download URL and checksum.

`representative_rules.tsv` is served on its own because it is what a caller usually wants from a
finished search, and pulling the whole archive to reach one small table is expensive: on a real run
that is ~40 KB against ~8 MB, almost all of which is interactive front plots. Every completed search
links it next to `summary.txt`.

---

## REST API

```
POST /v1/uploads                                  multipart/form-data, field file=<dataset.csv>
  -> 200 { upload_uuid, ... full profile ... }

GET  /v1/uploads/{upload_uuid}/profile.json       -> 200 application/json
GET  /v1/results/{search_uuid}/archive.zip        -> 200 application/zip
GET  /v1/validations/{validation_uuid}/archive.zip-> 200 application/zip
GET  /v1/healthz                                  -> 200 application/json

Unknown id -> 404    Expired (older than RETENTION_DAYS) -> 410 Gone
```

`.csv`, `.tsv`, `.csv.gz` and `.tsv.gz` uploads are accepted; the delimiter follows the file
extension, exactly as the engine's own loader decides it.

---

## Configuration

| Env var | Default | Meaning |
|---|---|---|
| `QFARM_JAR_PATH` | `/opt/qfarm/qfarm.jar` | Path to the QFARM engine jar. |
| `JAVA_BIN` | `java` | Java executable used to launch the engine. |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2` | Per-job JVM options. |
| `STORAGE_DIR` | `/data` | Object-store root. |
| `METADATA_DB_URL` | `postgresql://qfarm:***@postgres:5432/qfarm` | PostgreSQL DSN (a `jdbc:` URL also works). |
| `RETENTION_DAYS` | `30` | Artifact time-to-live. |
| `REAPER_INTERVAL_SEC` | `86400` | Retention sweep interval. |
| `MAX_UPLOAD_MB` | `256` | Maximum CSV upload size. |
| `MAX_CONCURRENT_JOBS` | `2` | Worker pool size. |
| `JOB_TIMEOUT_SEC` | `3600` | Per-job wall-clock limit. |
| `JOB_CPUS` / `JOB_MEMORY` | — | Per-job ceilings; become `-XX:ActiveProcessorCount` / `-Xmx` on the engine JVM, overriding `JAVA_OPTS`. |
| `BIND_HOST` / `PORT` | `0.0.0.0` / `8080` | Listen interface and port. |
| `MCP_PATH` | `/mcp` | MCP Streamable HTTP endpoint path. |
| `ALLOWED_ORIGINS` | `*` | Accepted `Origin` values. `*` also disables DNS-rebinding protection. |
| `PUBLIC_BASE_URL` | `http://localhost:$PORT` | Address used in `download_url`. Async jobs have no request to infer it from, so set this whenever clients are not on the same host. |
| `TLS_CERT` / `TLS_KEY` | — | PEM certificate and PKCS#8 key; TLS is enabled when both are set. |

**Authentication is deliberately absent in this phase** (unauthenticated on a trusted LAN). Origin
validation is the only access control; restrict `ALLOWED_ORIGINS` and enable TLS before exposing the
server beyond a trusted network.

---

## Notes on the engine

The server is built against the real behaviour of the engine, verified on `qfarm-0.1.17.jar` and
re-verified on `resources/qfarm-0.1.23.jar`, which differs from the build specification in a few places. Each
difference is handled, not worked around silently. `EngineContractTest` checks the parts the server
depends on (CLI flags, the `check` verdict, report formats) against whatever jar is installed.

**No `--out` flag.** The engine always writes to `<cwd>/results/<run-name>_<timestamp>/`. Every job
therefore runs in its own scratch directory and the runner discovers the directory the engine
actually created.

**The `check` sub-command is the source of truth for loadability.** `qfarm.jar check --data <csv>`
parses and inspects the dataset and stops — no evolution, no random-AUC baseline, no output
directory — then prints its own verdict: `READY`, `WARNING` or `ERROR`. That verdict becomes
`check_status`; its `ERROR:` lines become `jar_error`, its `WARNING:` lines become `warnings`
(constant columns, columns with missing values, and so on), and its column classification wins over
the server's own profiler if the two ever disagree. A `WARNING` dataset is still searchable.

Passing `--rhs` and a range checks the target too, which is what `qfarm.search` does before it queues
a job: an `ERROR` verdict is refused with the engine's own wording, and the one warning promoted to
an error is an empty target range (see below). It costs one short JVM run per submission.

**No `run_meta.json`.** The server writes one into each results directory and archive, carrying the
resolved parameters, tree/runtime statistics, the engine command line, and the initial dataset's
numeric columns — which is what a later `validate` needs after the upload itself has expired.

**`--seed` is not exposed.** 0.1.17 added the flag to `search` and `validate`, defaulting to 42. The
server never passes it, so every run uses the engine's default and `runtime_stats.seed` stays `null`.
A fixed seed does not make runs bit-identical, though: the evolutions run on several threads, and
0.1.23 documents that two runs with the same seed and configuration can give slightly different
trees.

**Evolutions stop early (0.1.23).** Each NSGA-II evolution, cheap and full, now ends once the largest
crowding distance on its first front has been stable for `stop_window` generations, within
`max(stop_std_limit, stop_std_per_pop / population)`, or within `stop_std_fixed` if that is given.
`evo_cheap_gen` / `evo_full_gen` are now caps, not fixed counts, so `runtime_stats.evaluations` (population x generations x invocations) is a
looser upper bound than before. The engine warns that the rule is unsafe below a population of 150,
so `evo_cheap_pop` defaults to the engine's 200 and the server refuses values under 150.
`stop_std_fixed` cannot be combined with the other two limits, and that combination is refused
before a job is queued. The std limits have no server default, so the engine's own apply.

**The rule summary is a tree, not a table.** Since 0.1.17 `final_rules_summary.txt` — returned
verbatim as `summary_text` — draws the rule tree with box characters under the headings
`Tree | DeLong p-val | AUC | plots`, one row per node with indentation showing parentage. The
`ID | Pn | p-value | AUC | area` columns it used to print are gone from that file; node ids, parent
ids and per-node area live in `final_rules_table.csv` in the archive, whose schema is unchanged and
which is still what `tree_stats` is computed from.

**The validation summary is a tree too (0.1.23).** `validation_summary.txt` switched from its
`ID | Pn | ROC p | AUC | area | dist | status` table to the same box-drawn tree, with columns
`Tree | ROC p | AUC | dist | status | plots`. The `area` column is gone. The parser reads both
layouts. In the tree layout it rebuilds node and parent ids from the drawing, which matches
`final_rules_table.csv`. It skips the `PREVIOUS RUN FRONT` decoration rows printed under failing
nodes. `validation_stats` is computed from it.

**`log.jsonl` is not written incrementally.** `RuleTreeJsonWriter.append` does flush on every call,
but the engine only calls it once the run is over: a 12-second search leaves the file holding nothing
but its metadata record until the final second, then writes every rule record back-dated to when the
node was created. Live progress therefore comes from the console transcript, which *is* written
continuously and names every unit of work. See "Progress" below.

The same holds for `tree.jsonl`, new in 0.1.23: a much richer per-node record with the test used,
both p-values, and each evolution's actual generation count and stop point. It is also written only at
the end. It is in every search archive. `validate` still takes `log.jsonl` (handing it `tree.jsonl`
crashes the engine), and 0.1.23 validates a `log.jsonl` written by 0.1.17, so searches stored before
an engine upgrade stay valid.

**Percentile bounds must be whole numbers.** The engine truncates a fractional
`--rhs-range-percentile` bound to the integer below it without saying so — 0.1.17 resolves
`50.9,100` to exactly the cut-off `50,100` gives. The server rejects fractional percentiles with
`RANGE_SPEC_INVALID` rather than quietly answering a different question; use `rhs_range` with an
absolute value from the profile's quantiles when you need a finer cut-off.

**A degenerate target range hangs the engine.** Bounds that match *no* row — and, just as badly,
bounds that match *every* row — leave the random-AUC baseline with only one class and send `search`
into a loop that only `JOB_TIMEOUT_SEC` stops. `check` reports both as *warnings* (`The selected RHS
range contains no positive rows.` / `… contains every row.`), so the server promotes those two to
`RANGE_SPEC_INVALID` and refuses the search immediately. This covers percentile ranges as well as
absolute ones.

**`--excl-cols` exists** in the engine CLI though the build spec's table omits it; it is exposed as
the `excl_cols` parameter.

**Output file naming.** The engine writes `representative_rules_table.tsv`, not the
`representative_rules.txt` named in the spec, and also emits `range_timings.csv` in some
configurations. The archive carries whatever the run produced, under the engine's own names.

**The runtime needs the `jdk.random` module.** The engine's GA library (Jenetics) asks for the
`L64X256MixRandom` generator, which the Temurin `-jre` images are jlink'd without — every search dies
in a static initialiser. The image therefore uses `eclipse-temurin:21-jdk`. A start-up preflight puts
a three-row dataset through `qfarm.jar check` and reports the result in `/v1/healthz`, so an
environment problem like this surfaces at boot rather than on a user's first upload.

**`graphviz` is required for `full_tree.svg`.** The engine shells out to `dot`; the image installs it.
Without it the search still succeeds and the archive is simply missing that one file.

### Progress

`progress` is monotonic in both directions of use, as the spec requires, but counts observable work
rather than nodes, because node records do not exist until the run ends:

- **search** — `progress` counts completed NSGA-II range searches. `total` is the engine's own
  estimate of how many the run needs, which it revises as the tree grows, clamped so it never reads
  below the work already done. The snapshot also carries `nodes_accepted`, `nodes_pruned`,
  `max_depth`, `phase` and a human-readable message such as `full-evo · 551 range searches · 15 nodes
  kept, 11 pruned · exploring depth 3 · elapsed 1m22s · 100% done · ~0s left`.
- **validate** — `progress` counts rules re-evaluated against a `total` known up front.

#### How fast to poll

`percent`, `eta_sec` and `poll_interval_sec` come from the `QFARM PROGRESS` block 0.1.17 prints on
stdout. **`poll_interval_sec` is a quarter of the estimated time remaining, clamped to 2..30 s**, and
the Tasks extension quotes the same number as `pollInterval` on `tasks/get`, so both halves of the
protocol pace a client identically. Before the engine publishes an estimate the run's own age stands
in, so a job that has been going a while is polled less often.

This matters more than it looks. A client that honours the interval needs **12 polls for an 83 s
search** — starting at 19 s apart and narrowing to 2 s as the run closes — where a fixed 1 s cadence
needs 74, and an LLM agent looping as fast as it can round-trip spends a whole turn on each one. The
submit handle carries the first interval so there is no reason to guess even once.

### Tuning a run that is too slow

Runtime is dominated by the number of tree nodes, which grows with `max_children`,
`max_first_children` and `max_depth`. If a search hits `JOB_TIMEOUT_SEC`, lower those three before
touching the evolution parameters — the server's defaults (`3`, `3`, `2`) are already modest, and
`evo_full_pop` / `evo_full_gen` only scale the cost of each individual node. Since 0.1.23 a looser
stop criterion (a larger `stop_std_limit`, or a smaller `stop_window`) also shortens each evolution.

Note also that `rand_auc_cols` bounds the smallest attainable raw p-value at `1/(rand_auc_cols+1)`
before Bonferroni correction. Setting it low makes runs faster but can make *every* candidate rule
fail the significance test, yielding an empty tree.

---

## Error model

REST returns the HTTP status plus `{"error": {"code", "message", "details"}}`. MCP tools return
`isError: true` with the same object in `structuredContent`. Engine failures pass `stderr` through in
`details.jar_stderr`.

| Code | HTTP | When |
|---|---|---|
| `INVALID_CSV` | 400 | File not parseable as a delimited table. |
| `PAYLOAD_TOO_LARGE` | 413 | Upload exceeds `MAX_UPLOAD_MB`. |
| `NO_NUMERIC_COLUMNS` | 422 | Dataset has no usable numeric columns, so it is not loadable. |
| `RHS_NOT_FOUND` / `RHS_NOT_NUMERIC` | 422 | Target column absent / not numeric. |
| `RANGE_SPEC_INVALID` | 422 | Bad range, not exactly one of the two spellings, or a range matching no row. |
| `UPLOAD_NOT_FOUND` / `UPLOAD_EXPIRED` | 404 / 410 | Unknown, or past its retention window. |
| `SEARCH_NOT_FOUND` / `SEARCH_EXPIRED` | 404 / 410 | Unknown, or past its retention window. |
| `VALIDATION_NOT_FOUND` / `VALIDATION_EXPIRED` | 404 / 410 | Unknown, or past its retention window. |
| `NO_COMMON_COLUMNS` | 422 | validate: intersection empty, missing the target, or no rule survives it. |
| `JAR_EXECUTION_ERROR` | 500 | Engine exited non-zero; `jar_stderr` included. |
| `JOB_TIMEOUT` | 504 | Exceeded `JOB_TIMEOUT_SEC`. |
| `JOB_FAILED` / `JOB_CANCELLED` / `JOB_NOT_FOUND` | 500 / 499 / 404 | Worker failure, cancellation, unknown job. |
| `FORBIDDEN` | 403 | Origin rejected. |

An upload that the engine cannot load is **not** an error: it returns 200 with `loadable: false`,
`check_status: "ERROR"` and `jar_error` set, so a client can see exactly why. `NO_NUMERIC_COLUMNS` is
raised later, when a search is attempted against it. A dataset with `check_status: "WARNING"` is
loadable and searchable; its `warnings` are advice, not a refusal.

---

## Layout

```
qfarm-mcp/
├── build.gradle.kts  settings.gradle.kts  Dockerfile  docker-compose.yml  .env.example
├── .teamcity/settings.kts              TeamCity build (Kotlin DSL); engine.properties = the engine pin
├── db/migrations/V1__init.sql          PostgreSQL schema, applied at start-up
├── deploy/                             compose file, env template, install.sh, DEPLOY.md for bundles
├── engine/qfarm.jar                    the QFARM engine; not in git, see "Engine jar" below
├── scripts/                            fetch-engine, build-bundle, acceptance test, MCP client, probes
└── src/main/kotlin/org/jetbrains/bio/qfarm/mcp/
    ├── Main.kt                         entrypoint; --reaper / --reap-once select reaper mode
    ├── HealthCheck.kt                  container HEALTHCHECK entrypoint
    ├── server/McpServer.kt             tool + resource registration, capabilities
    ├── server/TaskProtocol.kt          the Tasks extension: task-augmented tools/call, tasks/*
    ├── server/RestRoutes.kt            /v1/uploads, archive + profile downloads
    ├── tools/                          ProfileTool, SearchTool, ValidateTool, SupportTools
    ├── profile/CsvProfiler.kt          numeric columns, quantiles, NA counts
    ├── jobs/                           durable job queue, worker pool, progress monitor
    ├── runner/                         ProcessBuilder invocation, `check` report, stdout markers,
    │                                   output parsing
    ├── store/                          files volume + PostgreSQL metadata
    ├── retention/Reaper.kt             the retention sweep
    └── model/                          DTOs, config, error catalogue, parameter catalogue
```

Storage layout on the files volume:

```
/data/uploads/<upload_uuid>/          data.csv   profile.json
/data/results/<search_uuid>/          run/ (engine output + run_meta.json)  archive.zip  run_meta.json
/data/validations/<validation_uuid>/  run/ (engine output + run_meta.json)  archive.zip  run_meta.json
/data/jobs/<job_uuid>/                per-job scratch, deleted when the job ends
```

There are no foreign keys between artifact tables: a search keeps its own copy of `log.jsonl` and its
own record of the initial dataset's columns, so any artifact can be reaped independently.

---

## Development

```bash
./gradlew test          # unit tests, plus EngineContractTest when engine/qfarm.jar is installed
./gradlew shadowJar     # -> build/libs/qfarm-mcp-all.jar
```

Running against a local PostgreSQL instead of the full stack:

```bash
docker run -d --name qfarm-pg -e POSTGRES_DB=qfarm -e POSTGRES_USER=qfarm \
  -e POSTGRES_PASSWORD=qfarm -p 55432:5432 postgres:16

METADATA_DB_URL=postgresql://qfarm:qfarm@localhost:55432/qfarm \
STORAGE_DIR=/tmp/qfarm-data QFARM_JAR_PATH=$PWD/engine/qfarm.jar PORT=18080 \
  java -jar build/libs/qfarm-mcp-all.jar
```

Note that a locally installed JDK is required for the engine subprocess, and `graphviz` for
`full_tree.svg`.

### Engine jar

The engine is **not** vendored in the repository. It is pinned in `.teamcity/engine.properties`:

| Key | Meaning |
| --- | --- |
| `QFARM_VERSION` / `QFARM_ARTIFACT` | Engine version and the artifact's file name (`qfarm-<version>.jar`). |
| `QFARM_TC_URL` | TeamCity base URL, for local downloads. |
| `QFARM_TC_BUILD_TYPE` / `QFARM_TC_BUILD_NUMBER` | The engine's build configuration and build number. |
| `QFARM_SHA256` | SHA-256 of the jar. This is what actually pins the bytes; TeamCity artifacts can be re-uploaded or cleaned. |

The file lives under `.teamcity/` because the TeamCity DSL reads it, and that directory is all
TeamCity is guaranteed to see when it compiles the DSL. Everything that needs the engine expects it at
`engine/qfarm.jar` (git-ignored), and checks its SHA-256 before using it:

- **TeamCity** delivers it through an artifact dependency on the engine build (see below).
- **Locally**, `scripts/fetch-engine.sh` downloads the pinned build as TeamCity's guest user, or with
  `TC_TOKEN` as a bearer token if guest access is off. `scripts/fetch-engine.sh --from <jar>`
  installs a jar you already have.
- **The Docker image** copies `engine/qfarm.jar` from the build context and records the version as
  the `qfarm.engine.version` label, the `QFARM_ENGINE_VERSION` env var and `engine.version` in
  `/v1/healthz`.

To move to a new engine:

1. Update all of `engine.properties`.
2. Run `scripts/fetch-engine.sh` and `./gradlew test`. `EngineContractTest` runs the new jar and fails
   if a flag the server forwards is gone or a report it parses changed shape.
3. Compare `java -jar engine/qfarm.jar {search,validate,check} --help` with the previous version for
   new flags and changed defaults, and update `model/Params.kt` and "Notes on the engine".

## Build and deploy

TeamCity builds a self-contained deploy bundle from `.teamcity/settings.kts` (versioned settings,
Kotlin DSL). The build configuration has:

- an artifact dependency on the engine build named in `engine.properties`, which records the engine
  build in every bundle and protects it from cleanup;
- steps: install the engine (checksum-verified), `./gradlew clean test` (including the contract
  test), then `scripts/build-bundle.sh`;
- artifact `dist/qfarm-mcp-<version>-<git sha>+engine-<engine>-<arch>.tar.gz`.

Agent requirements: Linux, Docker with buildx, and JDK 21 (parameter `jdk21.home`). `env.PLATFORM`
selects `linux/amd64` (default) or `linux/arm64` for Graviton instances.

`scripts/build-bundle.sh` runs the same way locally (needs Docker). The bundle holds `images.tar`, with
the server image (engine baked in) and a digest-pinned `postgres:16`, plus `docker-compose.yml`,
`.env.example`, `install.sh`, `DEPLOY.md` and a `MANIFEST` of versions and checksums. On the host,
which needs only Docker, unpack it and run `sudo ./install.sh`. Nothing is pulled from a registry,
re-running a newer bundle's `install.sh` upgrades in place, and the data volumes are kept. See
[`deploy/DEPLOY.md`](deploy/DEPLOY.md).

### Verification scripts

| Script | What it does |
|---|---|
| `scripts/acceptance_test.py <base-url> <initial.csv> <validation.csv>` | Walks the whole acceptance checklist over real HTTP. Exits non-zero on any failure. |
| `scripts/mcp_client.py <mcp-url>` | Minimal Streamable HTTP client; prints the initialize result and the tool list. |
| `scripts/progress_probe.py <base-url> <upload_uuid>` | Runs one deliberately slow search and prints every progress snapshot. |
| `scripts/retention_test.sh <base-url> <psql-cmd> <storage-dir> <reap-cmd>` | Backdates artifacts, checks 410, sweeps, checks the files and rows are gone. |

The reaper also runs as its own compose service. `--reap-once` sweeps and exits, for an external
scheduler.
