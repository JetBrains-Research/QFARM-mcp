# QFARM MCP Server

An MCP server around the [QFARM](https://github.com/JetBrains-Research/qfarm) quantitative association-rule
mining engine (`qfarm.jar`). It mines rules of the form `A ∈ [a₁,a₂] ∧ B ∈ [b₁,b₂] ∧ … → T ∈ [t₁,t₂]`
(the caller fixes the target `T` and its range; NSGA-II optimises the antecedent ranges) and offers:

1. **Profile** an uploaded CSV: numeric columns with quantiles, non-numeric columns, complete-row
   count, the engine's own `check` verdict, and an `upload_uuid`.
2. **Search** (async): mine rules; returns the summary, tree and runtime statistics, an archive and a
   `search_uuid`.
3. **Validate** (async): re-evaluate a search's rules on a second dataset over the numeric columns
   both share; returns the summary, statistics, an archive and a `validation_uuid`.

MCP runs over **Streamable HTTP** at `/mcp` (protocol `2025-11-25`, Tasks extension), with a REST API
at `/v1/*` for files. One container, one volume: artifacts and an embedded SQLite metadata file live
under `/data`, and everything is deleted after `RETENTION_DAYS` (30). Built against **qfarm 0.1.23**,
pinned in `engine.properties`. There is no authentication: run it on a trusted network only.

## Quick start

```bash
scripts/fetch-engine.sh       # once: installs the pinned engine at engine/qfarm.jar
./gradlew shadowJar           # after every change: the image packages this jar, it does not compile
cp .env.example .env          # optional: sizing and limits; CONTAINER_CPUS must not exceed the host's
docker compose up -d --build
curl localhost:8080/v1/healthz
```

```json
{"status":"ok","service":"qfarm-mcp","version":"0.1.0-0.1.23",
 "engine":{"ok":true,"error":null,"jar":"/opt/qfarm/qfarm.jar","version":"0.1.23","matches_pin":true}}
```

- `version` is `<server>-<engine>`, named the same way as the dist package. The server half is
  `build.gradle.kts`'s `version`, and the engine half comes from `engine.properties`; the build writes
  both into the server jar.
- `engine.ok` is a start-up check that runs a three-row dataset through `qfarm.jar check`. It is
  `null` until the check finishes.
- `matches_pin` says whether the running engine jar has the pinned SHA-256. `false`, with a log
  warning, usually means the pin was bumped without re-running `scripts/fetch-engine.sh`.

Then point an MCP client at `http://<host>:8080/mcp`.

## Connecting to Claude

**Claude Code** is the best fit: it has a shell, so it can do the upload itself.

```bash
claude mcp add --transport http qfarm http://localhost:8080/mcp  # --scope project | user to share it
claude mcp list                                                  # expect: qfarm ✔ Connected
```

`--scope project` writes `.mcp.json`, and Claude Code asks for approval before using it. The entry
needs `"type": "http"`; without it the entry is read as a stdio server and skipped:

```json
{ "mcpServers": { "qfarm": { "type": "http", "url": "http://localhost:8080/mcp" } } }
```

**Claude Desktop / claude.ai**: Settings → Connectors → *Add custom connector* with the `/mcp` URL.
Neither has a shell, so upload the file yourself and paste the `upload_uuid` into the chat. claude.ai
connects from Anthropic's servers, so it cannot reach `localhost` or a LAN address. It needs a public
HTTPS URL and, realistically, authentication.

A first prompt in Claude Code:

```
Upload data/initial.csv to the qfarm server at http://localhost:8080, profile it,
then search for rules explaining the top 10% of y.
```

**Uploads go over REST, outside MCP**, and the server makes that hard to miss:
- the `initialize` instructions start with a ready-to-run `curl` built from `PUBLIC_BASE_URL`;
- every tool that takes an `upload_uuid` says where it comes from;
- a missing or unknown `upload_uuid` returns an error whose `details` carry `how_to_obtain_upload_uuid`
  and the `curl` command.

Two Claude Code limits:
- **Output size.** MCP output over 25,000 tokens is truncated. A very wide dataset's profile, with
  eleven quantiles per column, can get there; raise the limit with `MAX_MCP_OUTPUT_TOKENS`.
- **Timeouts.** Remote requests time out after 60 s. No tool here blocks that long, because searches
  and validations return a handle at once.

## How it works

One process (Kotlin, JVM 21, Ktor, MCP Kotlin SDK) serves `/mcp` and `/v1/*` on one port, behind an
Origin check and optional TLS.

- **Upload**: `POST /v1/uploads` stores the CSV, profiles it and runs `qfarm.jar check` on it. The
  profile is the response.
- **Search / validate**: the tool validates the arguments, records a job in SQLite and returns a
  handle at once.
  - A worker pool of `MAX_CONCURRENT_JOBS` runs `java -jar qfarm.jar …` as a subprocess, in a per-job
    scratch directory. Arguments are passed as an array, never through a shell.
  - Each run is limited by `JOB_CPUS` and `JOB_MEMORY` (passed as `-XX:ActiveProcessorCount` and
    `-Xmx`) and by `JOB_TIMEOUT_SEC`.
  - Progress is read from the engine's console. When it exits, the outputs are parsed into
    statistics, zipped and stored.
- **Retention**: the server sweeps expired artifacts every `REAPER_INTERVAL_SEC` (see "Storage and
  retention" below).

## MCP tools

| Tool | | Purpose |
|---|---|---|
| `qfarm.profile_dataset` | sync | The profile of an upload. |
| `qfarm.search` | async | Mine rules on an upload. |
| `qfarm.validate` | async | Re-evaluate a search's rules on another upload. |
| `get_result` | sync | Re-fetch a finished search or validation. |
| `list_parameters` | sync | Parameter catalogue: name, CLI flag, type, default, allowed values, bounds. |
| `get_job_status` | sync | Status and progress of a job, for clients without Tasks. |
| `cancel_job` | sync | Cooperative cancel, like `tasks/cancel`. |

**Waiting for the async tools.** `qfarm.search` and `qfarm.validate` declare `taskSupport: "optional"`.
- **With the Tasks extension:** call them with a `task` field, poll `tasks/get` for progress, then
  fetch `tasks/result`. `tasks/list` and `tasks/cancel` work too. With a `progressToken`, the server
  also pushes `notifications/progress` and `notifications/tasks/status`.
- **Without it:** a plain call returns `{job_uuid, status, search_uuid, …}` at once; poll
  `get_job_status`. The `job_uuid` is the same as the task id.
- **After a restart:** jobs are stored in SQLite, and any still running when the server stopped are
  marked failed when it starts again, so a poll always ends.

**Results** (`structuredContent`):

- **Profile**:
  - identity: `upload_uuid`, `rows_total`, `columns_total`, `delimiter`, `created_at`, `expires_at`;
  - `numeric_columns`, each with `non_na`, `na`, `min`, `max`, `mean`, `std` and eleven `quantiles`
    (p0…p100), which convert between absolute and percentile target ranges;
  - `non_numeric_columns`, each with the reason it was excluded;
  - the engine's verdict: `complete_numeric_rows`, `loadable`, `check_status`
    (`READY`/`WARNING`/`ERROR`), `warnings`, `jar_error`.
- **Search**:
  - `search_uuid`, `upload_uuid`, `summary_text` (`final_rules_summary.txt` verbatim) and `archive`;
  - `target`: the column, its resolved range and the label counts;
  - `tree_stats`: node counts, depth, nodes per depth, branching factor, Pareto front sizes, AUCs,
    DeLong tests and rule counts;
  - `runtime_stats`: wall and phase times, generations, evaluations, peak memory, exit code;
  - `params_used`, `engine_version`, `created_at`, `expires_at`.
- **Validate**:
  - `validation_uuid`, `search_uuid`, `upload_uuid`, `summary_text` (`validation_summary.txt`) and
    `archive`;
  - the column split: `common_columns`, `initial_only_columns`, `validation_only_columns`;
  - `rules_validated`, `rules_skipped`, `skipped_rules`;
  - `validation_stats`: `failure_reasons` counts, `roc_pvalue` and `dist_distance` min/median,
    `pass_rate`;
  - `params_used`, `engine_version`, `created_at`, `expires_at`.
- **`archive`** is a link, never inlined: `resource_uri`, `download_url`, `size_bytes`, `sha256`,
  `contents`.

Search archives hold the engine's output under its own names:
- `final_rules_summary.txt`, `final_rules_table.csv` and `representative_rules_table.tsv`;
- `log.jsonl` and `tree.jsonl`;
- `full_tree.dot`, `full_tree.svg` and `front_plots/`;
- plus `run_meta.json` and the engine's console log, added by the server.

**Engine version.** Every MCP surface reports it:
- `initialize` puts it in `serverInfo.title` (`QFARM (engine 0.1.23)`) and in the instructions.
  `serverInfo.version` is the combined `<server>-<engine>` version (`0.1.0-0.1.23`), the same as
  `/v1/healthz` and the dist package.
- Search and validation results, and `list_parameters`, carry it as `engine_version`.

### Parameters

`qfarm.search` takes `upload_uuid`, the target column `rhs`, and exactly one of:
- `rhs_range`: absolute, `lo,hi` or `lo..hi`, where `MIN`/`MAX` stand for the column's extremes;
- `rhs_range_percentile`: whole numbers, e.g. `90,100`.

The other parameters are optional and map one-to-one to engine flags (`max_depth` → `--max-depth`). An
omitted parameter gets the server default below, or the engine's own default where none is listed:

| Group | Parameters (server default) |
|---|---|
| run | `name` (`test_run`), `excl_cols` |
| rule tree | `max_depth` (2), `max_first_children` (3), `max_children` (3), `min_support` (1), `max_support` (1000000), `max_width` (1.0) |
| evolution | `evo_cheap_pop` (200, at least 150), `evo_cheap_gen` (100), `evo_full_pop` (500), `evo_full_gen` (500), `prob_mutation` (0.75), `std_mutation` (0.02) |
| early stop | `stop_window` (40), `stop_std_limit`, `stop_std_per_pop`, `stop_std_fixed` |
| significance | `alpha_threshold` (0.05), `roc_comp` (`m`), `rand_auc_cols` (1000) |

`roc_comp` takes `c` (child front only), `cp` (child and parent fronts, the engine's default) or `m`
(Pareto front of the merged child and parent solutions).

`qfarm.validate` takes `search_uuid` and `upload_uuid`, and optionally `min_support`, `max_support`
and `spearman_threshold`.

**Which rules are validated.** The server narrows a search's rules before the engine sees them:
- A rule is kept only if all its attributes are numeric columns of both datasets. That also keeps every
  ancestor of a kept rule, so the engine can still evaluate `PARENT_FAIL`.
- The other rules are listed in `skipped_rules` and counted as `SKIPPED_MISSING_COLUMN`.
- The validation is refused with `NO_COMMON_COLUMNS` if the validation dataset lacks the target column,
  shares no numeric column, or leaves no rule.

### Resources

| Resource | Notes |
|---|---|
| `qfarm://uploads/{uuid}/profile.json` | |
| `qfarm://results/{uuid}/summary.txt` | |
| `qfarm://results/{uuid}/representative_rules.tsv` | Served on its own because it is usually what a caller wants: ~40 KB, against an archive of ~8 MB that is mostly interactive plots. |
| `qfarm://results/{uuid}/archive.zip` | A pointer: download URL and checksum. |
| `qfarm://validations/{uuid}/summary.txt` | |
| `qfarm://validations/{uuid}/archive.zip` | A pointer, as for searches. |

## REST API

```
POST /v1/uploads                                   multipart/form-data, field file=<dataset.csv>
GET  /v1/uploads/{upload_uuid}/profile.json
GET  /v1/results/{search_uuid}/archive.zip
GET  /v1/validations/{validation_uuid}/archive.zip
GET  /v1/healthz
```

- `POST /v1/uploads` answers with the profile.
- Unknown ids answer 404. Ids past their retention window answer 410 until the sweep removes them, and
  404 after that.
- Uploads may be `.csv`, `.tsv`, `.csv.gz` or `.tsv.gz`. As in the engine's own loader, the delimiter
  follows the file extension.

## Configuration

| Env var | Default | Meaning |
|---|---|---|
| `QFARM_JAR_PATH` | `/opt/qfarm/qfarm.jar` | The engine jar. |
| `JAVA_BIN` / `JAVA_OPTS` | `java` / `-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2` | How the engine JVM is launched. |
| `JOB_CPUS` / `JOB_MEMORY` | — | Per-job ceilings, passed as `-XX:ActiveProcessorCount` / `-Xmx`; override `JAVA_OPTS`. |
| `MAX_CONCURRENT_JOBS` / `JOB_TIMEOUT_SEC` | `2` / `3600` | Worker pool size; per-job wall-clock limit. |
| `STORAGE_DIR` | `/data` | Artifact root. |
| `METADATA_DB_PATH` | `$STORAGE_DIR/metadata.db` | SQLite file. Must be on local disk, not NFS/EFS. |
| `RETENTION_DAYS` / `REAPER_INTERVAL_SEC` | `30` / `86400` | Artifact lifetime; sweep interval. |
| `MAX_UPLOAD_MB` | `256` | Upload size limit. |
| `BIND_HOST` / `PORT` / `MCP_PATH` | `0.0.0.0` / `8080` / `/mcp` | Listener and MCP path. |
| `PUBLIC_BASE_URL` | `http://localhost:$PORT` | Base of `download_url`s. Set it whenever clients are on another host: async jobs have no request to infer it from. |
| `ALLOWED_ORIGINS` | `*` | Accepted `Origin`s. `*` also turns off DNS-rebinding protection. |
| `TLS_CERT` / `TLS_KEY` | — | PEM certificate and PKCS#8 key; TLS is on when both are set. |

`docker-compose.yml` also reads `HOST_PORT`, `CONTAINER_CPUS` and `CONTAINER_MEMORY`; see
`.env.example`.

**Access control.** Authentication is deliberately absent, and Origin checking is the only control.
Restrict `ALLOWED_ORIGINS` and enable TLS before exposing the server beyond a trusted network.

## Errors

REST answers with the HTTP status and `{"error": {"code", "message", "details"}}`. Tools return
`isError: true` with the same object. Engine failures include `details.jar_stderr`.

| Code | HTTP | When |
|---|---|---|
| `INVALID_CSV` | 400 | Not a parseable delimited table. |
| `PAYLOAD_TOO_LARGE` | 413 | Upload over `MAX_UPLOAD_MB`. |
| `NO_NUMERIC_COLUMNS` | 422 | Searching or validating with a dataset the engine cannot load. |
| `RHS_NOT_FOUND` / `RHS_NOT_NUMERIC` | 422 | Target column absent / not numeric. |
| `RANGE_SPEC_INVALID` | 422 | Bad range, not exactly one of the two spellings, a fractional percentile, or a range matching no row or every row. |
| `UPLOAD_` / `SEARCH_` / `VALIDATION_NOT_FOUND`, `…_EXPIRED` | 404 / 410 | Unknown id, or past its retention window. |
| `NO_COMMON_COLUMNS` | 422 | Validation impossible (see "Which rules are validated"). |
| `JAR_EXECUTION_ERROR` | 500 | Engine exited non-zero. |
| `JOB_TIMEOUT` | 504 | Over `JOB_TIMEOUT_SEC`. |
| `JOB_FAILED` / `JOB_CANCELLED` / `JOB_NOT_FOUND` | 500 / 499 / 404 | Worker failure, cancellation, unknown job. |
| `FORBIDDEN` | 403 | Origin rejected. |

An upload the engine cannot load is not an error. It is stored with `loadable: false`,
`check_status: "ERROR"` and `jar_error` explaining why. A `WARNING` dataset is searchable.

## Notes on the engine

Verified on qfarm 0.1.17 and 0.1.23. `EngineContractTest` runs whatever engine jar is installed, and
fails if a flag the server forwards, or a report it parses, has changed.

**Datasets and targets**
- **`check` decides loadability.** `qfarm.jar check` inspects a dataset without running a search, and
  prints `READY`, `WARNING` or `ERROR`:
  - the verdict becomes `check_status`, its `ERROR:` lines become `jar_error`, and its `WARNING:` lines
    become `warnings`;
  - its column classification overrides the server's own profiler.

  `qfarm.search` re-runs `check` with the target before queuing (one short JVM run), and refuses an
  `ERROR` in the engine's own words.
- **A degenerate target range hangs the engine.** A range that matches no row, or every row, leaves
  the random-AUC baseline with one class, and the engine loops until `JOB_TIMEOUT_SEC`. `check` only
  warns about it, so the server refuses both cases with `RANGE_SPEC_INVALID`.
- **Percentile bounds must be whole numbers.** The engine silently truncates them (`50.9,100` acts as
  `50,100`), so the server rejects fractions. For a finer cut-off, use an absolute `rhs_range` taken
  from the profile's quantiles.

**Outputs**
- **No `--out` flag.** The engine always writes to `<cwd>/results/<name>_<timestamp>/`, so each job runs
  in its own scratch directory and the runner finds the directory it created.
- **No `run_meta.json`.** The server writes one per run, recording:
  - the engine version, the resolved parameters and the engine command line;
  - the tree and runtime statistics;
  - the initial dataset's numeric columns, which `validate` needs after the upload has expired.
- **`log.jsonl` is written only at the end**, with its rule records back-dated. So is the richer
  `tree.jsonl` (new in 0.1.23). Live progress therefore comes from the console instead.
- **`validate` takes `log.jsonl`**; given `tree.jsonl`, the engine crashes. 0.1.23 validates logs
  written by 0.1.17, so stored searches survive an engine upgrade.
- **The summaries are box-drawn trees.**
  - `final_rules_summary.txt` uses the columns `Tree | DeLong p-val | AUC | plots` (since 0.1.17).
    `tree_stats` is computed from `final_rules_table.csv` instead, which still has node ids, parents
    and areas.
  - `validation_summary.txt` uses `Tree | ROC p | AUC | dist | status | plots` (since 0.1.23). The
    parser reads both the old and new layouts, rebuilds node ids from the drawing, and skips the
    `PREVIOUS RUN FRONT` rows.
- **File names are the engine's own**, e.g. `representative_rules_table.tsv`, plus `range_timings.csv`
  in some configurations.

**Evolution**
- **Evolutions stop early (0.1.23).** Each one ends once the largest crowding distance on the first
  front has been stable for `stop_window` generations. "Stable" means within
  `max(stop_std_limit, stop_std_per_pop / population)`, or within `stop_std_fixed` if set.
  - The `*_gen` parameters are therefore caps, and `runtime_stats.evaluations` is an upper bound.
  - The rule is unsafe below a population of 150, hence the minimum for `evo_cheap_pop`.
  - `stop_std_fixed` cannot be combined with the other two limits.
- **`--seed` is not passed.** Runs use the engine's default (42), so `runtime_stats.seed` is `null`.
  Runs are multi-threaded and not bit-identical in any case.

**Runtime environment**
- **The image must be a JDK.** The engine's GA library needs the `jdk.random` module, which the Temurin
  `-jre` images lack; without it every search fails. The start-up check catches this.
- **`graphviz` is needed for `full_tree.svg`**, which the engine draws with `dot`. Without it, that
  file is simply missing from the archive.

### Progress and polling

- **search**: `progress` counts finished NSGA-II range searches. `total` is the engine's own estimate,
  which it revises as the tree grows, and never reads below `progress`. Snapshots also carry
  `nodes_accepted`, `nodes_pruned`, `max_depth`, `phase` and a message such as
  `full-evo · 551 range searches · 15 nodes kept, 11 pruned · exploring depth 3 · elapsed 1m22s ·
  100% done · ~0s left`.
- **validate**: `progress` counts re-evaluated rules, against a `total` known up front.

`percent`, `eta_sec` and `poll_interval_sec` come from the engine's `QFARM PROGRESS` output.
- `poll_interval_sec` is a quarter of the estimated remaining time, clamped to 2–30 s. Before the engine
  gives an estimate, the run's age stands in.
- The same value is sent as `pollInterval` on `tasks/get`, and in the handle returned on submit.
- It matters: honouring it, an 83 s search takes 12 polls instead of 74 at a fixed 1 s, and each poll
  costs an agent a turn.

### Tuning a slow search

- Cost grows with the number of tree nodes. Lower `max_children`, `max_first_children` and `max_depth`
  first.
- `evo_full_pop` and `evo_full_gen` only scale the cost of each node. A looser stop (larger
  `stop_std_limit`, smaller `stop_window`) shortens each evolution.
- `rand_auc_cols` sets the smallest possible raw p-value, `1/(rand_auc_cols+1)`, before Bonferroni
  correction. Set it too low and every rule fails, leaving an empty tree.

## Storage and retention

```
/data/metadata.db (+ -wal, -shm)      SQLite: uploads, search_runs, validation_runs, jobs
/data/uploads/<upload_uuid>/          data.csv  profile.json
/data/results/<search_uuid>/          run/ (engine output)  archive.zip  run_meta.json
/data/validations/<validation_uuid>/  run/ (engine output)  archive.zip  run_meta.json
/data/jobs/<job_uuid>/                per-job scratch, deleted when the job ends
```

- Each artifact expires `RETENTION_DAYS` after it was created.
- Every `REAPER_INTERVAL_SEC` the server deletes expired artifacts (files first, then rows, so a crash
  in between never strands unreachable files) and job records older than the window.
- There are no foreign keys between artifacts. A search keeps its own copy of `log.jsonl` and of the
  initial dataset's columns, so each artifact is swept on its own.
- `java -jar qfarm-mcp.jar --reap-once` runs a single sweep and exits. It is safe alongside a running
  server.

## Development

```
├── Dockerfile  docker-compose.yml  .env.example  .dockerignore   development and dist package alike
├── engine.properties                    the engine pin
├── db/migrations/V1__init.sql           SQLite schema, applied at start-up
├── engine/qfarm.jar                     the engine; not in git, see "The engine pin"
├── scripts/                             fetch-engine, build-bundle, run_local
├── test/                                end-to-end checks against a running server
└── src/main/kotlin/org/jetbrains/bio/qfarm/mcp/
    ├── Main.kt  HealthCheck.kt          entrypoint (--reap-once); container HEALTHCHECK
    ├── server/                          MCP server, Tasks extension, REST routes
    ├── tools/                           profile, search, validate, support tools
    ├── profile/                         CSV profiler
    ├── jobs/                            job queue, progress monitor
    ├── runner/                          engine invocation, output parsing, engine pin
    ├── store/  retention/               files + SQLite; the retention sweep
    └── model/                           DTOs, config, error and parameter catalogues
```

```bash
./gradlew test        # unit tests; EngineContractTest too when engine/qfarm.jar is installed
./gradlew shadowJar   # -> build/libs/qfarm-mcp-all.jar

# without Docker (scripts/run_local.sh sets more); needs a local JDK 21, and graphviz for full_tree.svg
STORAGE_DIR=/tmp/qfarm-data QFARM_JAR_PATH=$PWD/engine/qfarm.jar PORT=18080 \
  java -jar build/libs/qfarm-mcp-all.jar
sqlite3 /tmp/qfarm-data/metadata.db "SELECT task_id, status FROM jobs"
```

### The engine pin

The engine is not in git; `engine.properties` pins it:

| Key | Meaning |
|---|---|
| `QFARM_VERSION` / `QFARM_ARTIFACT` | Engine version, and its artifact's file name. |
| `QFARM_TC_URL`, `QFARM_TC_BUILD_TYPE`, `QFARM_TC_BUILD_NUMBER` | The TeamCity build that produces it. |
| `QFARM_SHA256` | The jar's SHA-256. This is what actually pins the bytes. |

- `scripts/fetch-engine.sh` installs the engine at `engine/qfarm.jar` and checks its SHA-256. It
  downloads as TeamCity's guest user, or with `TC_TOKEN`; `--from <jar>` installs a local copy instead.
- The Gradle build packages `engine.properties` into the server jar. The server reports that version,
  and checks the running engine against the checksum.

To move to a new engine:
1. Update all of `engine.properties`.
2. Run `scripts/fetch-engine.sh` and `./gradlew test`. `EngineContractTest` catches removed flags and
   changed report formats.
3. Compare `java -jar engine/qfarm.jar {search,validate,check} --help` with the old version, then
   update `model/Params.kt` and "Notes on the engine".

## Dist package

```bash
scripts/fetch-engine.sh && ./gradlew clean test && scripts/build-bundle.sh
```

That one command is the whole build, locally and in CI. A CI agent needs bash, curl and JDK 21, but no
Docker; the artifact is `dist/*.tar.gz`.

It writes `dist/qfarm-mcp-<version>.tar.gz`, which unpacks to a folder of the same name. `<version>` is
the server's version (from `build.gradle.kts`) followed by the engine's `QFARM_VERSION`: today
`qfarm-mcp-0.1.0-0.1.23.tar.gz`. The folder holds:
- `qfarm-mcp.jar` and `qfarm.jar`;
- the repository's `Dockerfile`, `.dockerignore` and `.env.example`, unchanged;
- the repository's `docker-compose.yml`, with three changes:
  - its build points at the bundled jars;
  - its image is tagged `qfarm-mcp:<version>-<git sha>`;
  - its project is named `qfarm-mcp-bundle`, so the data volume is the same wherever the folder is
    unpacked;
- `MANIFEST`: server and engine versions, git commit, the engine's TeamCity build, and both jars'
  SHA-256.

It contains no Docker images, and the jars run on amd64 and arm64 alike. To run it on a host with
Docker and access to Docker Hub:

```bash
tar xzf qfarm-mcp-<version>.tar.gz && cd qfarm-mcp-<version> && docker compose up -d --build
```

Deploying it is outside this repository's scope.

## End-to-end tests

`test/` holds checks that run against a live server over HTTP. They need only Python 3 and bash.

| Script | Checks |
|---|---|
| `acceptance_test.py <base-url> <initial.csv> <validation.csv>` | The definition of done (see below). |
| `retention_test.sh <base-url> <sql-cmd> <storage-dir> <reap-cmd>` | Backdates artifacts, then checks: 410, sweep, files and rows gone, 404. |
| `progress_probe.py <base-url> <upload_uuid>` | Prints every progress snapshot of a slow search. |
| `mcp_client.py <mcp-url>` | Minimal Streamable HTTP client: prints `initialize` and the tool list. |

`acceptance_test.py` covers:
- upload and profile;
- MCP `initialize` and the Tasks extension;
- search with monotonic progress and poll intervals, and the archives;
- validate;
- error codes and per-job limits;
- `get_job_status`, `get_result` and `list_parameters`;
- the engine version, and cancellation.

Its CSVs need a numeric target `y` and a text column `cohort`, and the validation CSV should share some
of the initial one's columns.

## References

- MCP: [transports](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports),
  [progress](https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/progress),
  [Tasks extension](https://modelcontextprotocol.io/extensions/tasks/overview)
- [MCP Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk)
