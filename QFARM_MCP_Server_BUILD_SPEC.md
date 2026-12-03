# QFARM MCP Server — Build Specification (implementation brief)

> **Purpose of this document.** This is an implementation brief for an AI coding agent
> (e.g. Claude Code) to **build the QFARM MCP server** from scratch. It is self-contained:
> stack, architecture, data model, API/tool contracts, orchestration, and an acceptance
> checklist. Treat the **Acceptance checklist** (§14) as the definition of done.
>
> Companion design document: `QFARM_MCP_Server_Technical_Specification.pdf` (same folder).

---

## 1. What to build

QFARM (Quantitative FARM) is a hierarchical quantitative association-rule-mining engine
shipped today as `qfarm.jar` with a `search` and a `validate` sub-command. Build an **MCP
server** that wraps this JAR and exposes three capabilities to MCP clients / AI agents:

1. **Profile a dataset** — upload a CSV, get numeric columns + quantiles, non-numeric
   columns, complete-row count, a loadable flag, and an `upload_uuid`.
2. **Search** — run rule mining on an uploaded dataset (async), return the text summary, a
   results archive, tree + runtime statistics, and a `search_uuid`.
3. **Validate** — validate a prior search's rules on a second dataset over the
   intersection of common columns (async), return the summary, an archive, and a
   `validation_uuid`.

**Rule form:** `A ∈ [a1,a2] ∧ B ∈ [b1,b2] ∧ … → T ∈ [t1,t2]` (target `T` and its range
fixed by the user; antecedent ranges optimised by NSGA-II).

### Decisions already made
- **Transport:** MCP **Streamable HTTP**, hosted on a local network, reached over HTTP.
- **Async:** long runs use the MCP **Tasks** pattern (submit → poll → result) with a plain
  job-polling fallback.
- **File transfer:** a companion **REST** endpoint (`/v1/uploads`, multipart).
- **Authentication:** **skipped for this phase** (unauthenticated on the trusted LAN).
  Keep Origin validation; make auth easy to add later.
- **Metadata store:** **PostgreSQL**.
- **Orchestration:** **Docker Compose** (server + postgres + retention reaper).
- **Retention:** every artifact is kept **30 days**, then auto-deleted.

### Tech stack
- Kotlin (JVM 21), Gradle (shadow JAR).
- [MCP Kotlin SDK](https://github.com/modelcontextprotocol/kotlin-sdk) — `Server` + `addTool`, Ktor integration for Streamable HTTP.
- Ktor (server) — hosts `/mcp` **and** the REST routes on one port.
- PostgreSQL (metadata) — via a JDBC/R2DBC client (e.g. HikariCP + JDBC, or Exposed).
- `qfarm.jar` invoked as a subprocess via `ProcessBuilder`.
- Docker + Docker Compose.

---

## 2. Architecture

```mermaid
flowchart LR
  client["MCP client<br/>(AI agent · IDE · Claude)"]
  subgraph server["QFARM MCP server (Kotlin · Ktor · MCP Kotlin SDK)"]
    gw["HTTP gateway<br/>Origin check · TLS<br/>(auth deferred)"]
    mcp["MCP endpoint /mcp<br/>Streamable HTTP · sessions"]
    rest["REST file API<br/>POST /v1/uploads<br/>GET /v1/results/{uuid}/archive.zip"]
    tools["Tool layer<br/>profile_dataset · search · validate<br/>get_result · list_parameters"]
    prof["CSV profiler<br/>numeric cols · quantiles · NA · loadability"]
    jobs["Job queue + workers<br/>async tasks (submit/poll)"]
    runner["QFARM runner<br/>ProcessBuilder"]
    reaper["Retention reaper<br/>TTL = 30 days"]
  end
  jar["qfarm.jar<br/>search · validate · NSGA-II"]
  pg[("PostgreSQL<br/>metadata")]
  vol[("Object store<br/>files volume /data")]

  client -- "MCP + file bytes / HTTP (LAN)" --> gw
  gw --> mcp & rest
  mcp --> tools
  rest --> prof
  tools --> prof & jobs
  jobs --> runner --> jar
  jar --> vol
  prof --> vol & pg
  tools --> pg
  runner --> vol & pg
  reaper -- "delete >30d" --> vol & pg
```

**Component responsibilities**

| Component | Responsibility |
|---|---|
| HTTP gateway | Origin validation (DNS-rebind protection), optional TLS, upload size limit, routing to `/mcp` and `/v1/*`. **No auth this phase.** |
| MCP endpoint `/mcp` | Streamable HTTP transport; MCP session mgmt (`MCP-Session-Id`); exposes tools + resources; drives async via Tasks. |
| REST file API | Multipart CSV upload → `upload_uuid`; archive/profile downloads. |
| Tool layer | `profile_dataset`, `search`, `validate`, `get_result`, `list_parameters`, `get_job_status`, `cancel_job`. |
| CSV profiler | Numeric/non-numeric detection, per-column quantiles, NA + complete-row counts, loadability probe. |
| Job queue + workers | Durable async jobs; submit/poll; concurrency cap; per-job timeout; cancellation. |
| QFARM runner | Invokes `qfarm.jar` via `ProcessBuilder` in a per-job dir; captures stdout/stderr/exit; parses outputs into stats. |
| Storage | Object store (files volume `/data`) + PostgreSQL metadata (UUID → artifacts, status, timestamps). |
| Retention reaper | Deletes artifacts (files + rows) older than 30 days. |

---

## 3. Suggested repository layout

```
qfarm-mcp/
├── build.gradle.kts
├── settings.gradle.kts
├── Dockerfile
├── docker-compose.yml
├── .env.example                      # DB_PASSWORD, etc.
├── db/migrations/V1__init.sql        # PostgreSQL schema (§6)
├── qfarm.jar                         # the existing QFARM engine (copied into the image)
└── src/main/kotlin/org/jetbrains/bio/qfarm/mcp/
    ├── Main.kt                       # entrypoint; --reaper switch selects reaper mode
    ├── server/McpServer.kt           # Server + addTool registrations
    ├── server/RestRoutes.kt          # /v1/uploads, /v1/results/{uuid}/archive.zip, ...
    ├── tools/ProfileTool.kt
    ├── tools/SearchTool.kt
    ├── tools/ValidateTool.kt
    ├── tools/SupportTools.kt         # get_result, list_parameters, get_job_status, cancel_job
    ├── profile/CsvProfiler.kt        # numeric cols, quantiles, NA, loadability
    ├── jobs/JobQueue.kt              # durable async jobs, worker pool, Tasks glue
    ├── jobs/ProgressMonitor.kt       # tails log.jsonl → progress snapshot
    ├── runner/QfarmRunner.kt         # ProcessBuilder invocation + output parsing
    ├── store/Storage.kt              # object store (files) abstraction
    ├── store/MetadataDb.kt           # PostgreSQL access
    ├── retention/Reaper.kt           # 30-day sweep
    └── model/*.kt                    # DTOs, JSON schemas, config
```

---

## 4. Deployment (Docker Compose)

`docker-compose.yml`:

```yaml
services:
  qfarm-mcp:
    build: .                       # image bundles the Kotlin server + qfarm.jar (JDK base)
    ports: ["8080:8080"]           # MCP /mcp + REST /v1/* on the LAN
    environment:
      METADATA_DB_URL: postgresql://qfarm:${DB_PASSWORD}@postgres:5432/qfarm
      STORAGE_DIR: /data
      QFARM_JAR_PATH: /opt/qfarm/qfarm.jar
      JAVA_OPTS: "-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2"
      RETENTION_DAYS: "30"
      MAX_CONCURRENT_JOBS: "2"
      JOB_TIMEOUT_SEC: "3600"
      ALLOWED_ORIGINS: "*"          # auth deferred; restrict + enable TLS before non-LAN use
    volumes: ["qfarm-data:/data"]
    depends_on:
      postgres: { condition: service_healthy }
    deploy:
      resources: { limits: { cpus: "2", memory: 4g } }   # per-job core / memory ceiling
    restart: unless-stopped

  postgres:
    image: postgres:16
    environment:
      POSTGRES_DB: qfarm
      POSTGRES_USER: qfarm
      POSTGRES_PASSWORD: ${DB_PASSWORD}
    volumes: ["pgdata:/var/lib/postgresql/data"]
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U qfarm"]
      interval: 10s
      retries: 5
    restart: unless-stopped

  reaper:
    build: .
    command: ["--reaper"]           # same image; runs the daily retention sweep
    environment:
      METADATA_DB_URL: postgresql://qfarm:${DB_PASSWORD}@postgres:5432/qfarm
      STORAGE_DIR: /data
      RETENTION_DAYS: "30"
      REAPER_INTERVAL_SEC: "86400"
    volumes: ["qfarm-data:/data"]   # shares file storage so it can delete expired files
    depends_on:
      postgres: { condition: service_healthy }
    restart: unless-stopped

volumes:
  qfarm-data:
  pgdata:
```

`Dockerfile` (multi-stage):

```dockerfile
FROM gradle:8-jdk21 AS build
COPY . /src
RUN cd /src && gradle --no-daemon shadowJar

FROM eclipse-temurin:21-jre
COPY --from=build /src/build/libs/qfarm-mcp-all.jar /opt/qfarm-mcp.jar
COPY qfarm.jar /opt/qfarm/qfarm.jar          # the existing QFARM engine
ENV STORAGE_DIR=/data
VOLUME /data
EXPOSE 8080
ENTRYPOINT ["java","-jar","/opt/qfarm-mcp.jar"]
```

> The `reaper` service runs the **same image** with `--reaper`; `Main.kt` should branch on
> that argument and run the sweep loop instead of the HTTP server.

---

## 5. Configuration (environment variables)

| Env var | Default | Meaning |
|---|---|---|
| `QFARM_JAR_PATH` | `/opt/qfarm/qfarm.jar` | Path to the QFARM engine JAR inside the image. |
| `JAVA_BIN` | `java` | Java executable used to launch the JAR. |
| `JAVA_OPTS` | `-XX:MaxRAMPercentage=75 -XX:ActiveProcessorCount=2` | Per-job JVM opts — heap as % of container memory, CPU cap. |
| `STORAGE_DIR` | `/data` | Object-store root (mounted volume; or S3/MinIO URL). |
| `METADATA_DB_URL` | `postgresql://qfarm:***@postgres:5432/qfarm` | PostgreSQL DSN. |
| `RETENTION_DAYS` | `30` | Artifact time-to-live. |
| `REAPER_INTERVAL_SEC` | `86400` | Retention sweep interval (daily). |
| `MAX_UPLOAD_MB` | `256` | Maximum CSV upload size. |
| `MAX_CONCURRENT_JOBS` | `2` | Worker pool size. |
| `JOB_TIMEOUT_SEC` | `3600` | Per-job wall-clock limit. |
| `JOB_CPUS` / `JOB_MEMORY` | `2` / `4g` | Per-job CPU / memory ceiling (Compose `deploy.resources.limits`). |
| `BIND_HOST` / `PORT` | `0.0.0.0` / `8080` | Listen interface and port (LAN). |
| `MCP_PATH` | `/mcp` | MCP Streamable HTTP endpoint path. |
| `ALLOWED_ORIGINS` | `*` (restrict later) | Accepted `Origin` values. **Auth deferred this phase.** |
| `TLS_CERT` / `TLS_KEY` | (optional) | TLS material; recommended even on a LAN. |

---

## 6. Data model (PostgreSQL) — `db/migrations/V1__init.sql`

```sql
CREATE TABLE uploads(
  upload_uuid   uuid PRIMARY KEY,
  filename      text, rows_total int, columns_total int,
  complete_numeric_rows int, loadable bool, jar_error text,
  profile_path  text, data_path text,
  created_at    timestamptz NOT NULL, expires_at timestamptz NOT NULL);

CREATE TABLE search_runs(
  search_uuid   uuid PRIMARY KEY,
  upload_uuid   uuid,                    -- soft lineage; NO FK (artifacts expire independently)
  status        text, params jsonb, tree_stats jsonb, runtime_stats jsonb,
  run_dir       text, archive_path text, sha256 text,
  created_at    timestamptz NOT NULL, expires_at timestamptz NOT NULL);

CREATE TABLE validation_runs(
  validation_uuid uuid PRIMARY KEY,
  search_uuid     uuid, upload_uuid uuid,   -- soft lineage; no FK
  status          text, stats jsonb, archive_path text,
  created_at      timestamptz NOT NULL, expires_at timestamptz NOT NULL);

CREATE TABLE jobs(
  task_id       uuid PRIMARY KEY, kind text,           -- 'search' | 'validate'
  status        text,                                   -- working|completed|failed|cancelled
  progress      jsonb, result_uuid uuid, error text,
  created_at    timestamptz NOT NULL);

CREATE INDEX ON uploads(expires_at);
CREATE INDEX ON search_runs(expires_at);
CREATE INDEX ON validation_runs(expires_at);
```

> **No foreign keys between artifacts** — each result stores its own copy of what it needs
> (a search persists its `log.jsonl`), so any artifact can be reaped independently without
> breaking others.

### Storage layout (files volume)

```
/data/
  uploads/<upload_uuid>/          data.csv   profile.json
  results/<search_uuid>/          run/ (final_rules_summary.txt, final_rules_table.csv,
                                       representative_rules.txt, log.jsonl,
                                       full_tree.dot, full_tree.svg, front_plots/)
                                  archive.zip   run_meta.json
  validations/<validation_uuid>/  run/ (validation_summary.txt, ...)   archive.zip
```

---

## 7. MCP tools & REST endpoints

Register all tools with `server.addTool(name, description, inputSchema) { request -> CallToolResult(...) }`.
Advertise the **Tasks** extension in `server/discover` capabilities; `search` and `validate`
return a task handle when the client opts into Tasks, otherwise a `{ job_uuid, status }` object
(see §8). Structured results go in `structuredContent`; large archives are **links**, not inlined.

### 7.1 REST — upload / download

```
POST /v1/uploads                 multipart/form-data; field file=<dataset.csv>   (no auth this phase)
  → 200 { upload_uuid, ... full profile ... }        # profile computed synchronously

GET  /v1/results/{search_uuid}/archive.zip           → 200 application/zip
GET  /v1/validations/{validation_uuid}/archive.zip   → 200 application/zip
GET  /v1/uploads/{upload_uuid}/profile.json          → 200 application/json
Unknown id → 404 ; expired (>30 days) → 410 Gone
```

### 7.2 `qfarm.profile_dataset` (Capability 1, sync)

**Input**
```json
{ "type":"object", "required":["upload_uuid"],
  "properties": { "upload_uuid": { "type":"string", "format":"uuid" } } }
```
**Result (`structuredContent`)** — the six required fields plus context:
```json
{
  "upload_uuid": "…",
  "numeric_columns": [ { "name":"x0","non_na":10000,"na":0,
     "min":0.0,"max":1.0,"mean":0.5,"std":0.29,
     "quantiles":{"p0":0,"p1":..,"p5":..,"p10":..,"p25":..,"p50":..,
                  "p75":..,"p90":..,"p95":..,"p99":..,"p100":1.0} } ],
  "non_numeric_columns": [ {"name":"cohort","dtype":"string",
     "reason":"non-numeric; QFARM operates on numeric attributes only"} ],
  "complete_numeric_rows": 9800,
  "loadable": true,
  "jar_error": null,
  "rows_total": 10000, "columns_total": 11,
  "created_at": "…", "expires_at": "…"
}
```
Quantiles let a client convert between `rhs_range` (absolute) and `rhs_range_percentile`.
**Loadability probe:** derive `loadable` from the CSV (parseable, ≥1 numeric column, ≥1
complete numeric row); to fill `jar_error` exactly, run the recommended `qfarm.jar check`
(§13) — else a bounded probe run.

### 7.3 `qfarm.search` (Capability 2, async / task-augmented)

**Input** (`oneOf` requires exactly one of `rhs_range` / `rhs_range_percentile`):
```json
{ "type":"object", "required":["upload_uuid","rhs"],
  "oneOf":[{"required":["rhs_range"]},{"required":["rhs_range_percentile"]}],
  "properties": {
    "upload_uuid":{"type":"string","format":"uuid"},
    "rhs":{"type":"string"},
    "rhs_range":{"type":"string","examples":["4.0,MAX","MIN,6.0"]},
    "rhs_range_percentile":{"type":"string","examples":["90,100"]},
    "name":{"type":"string","default":"test_run"},
    "min_support":{"type":"integer","default":1},
    "max_support":{"type":"integer","default":1000000},
    "max_width":{"type":"number","default":0.8},
    "max_depth":{"type":"integer","default":2},
    "max_children":{"type":"integer","default":1},
    "max_first_children":{"type":"integer","default":4},
    "evo_cheap_pop":{"type":"integer","default":100},
    "evo_cheap_gen":{"type":"integer","default":100},
    "evo_full_pop":{"type":"integer","default":500},
    "evo_full_gen":{"type":"integer","default":500},
    "prob_mutation":{"type":"number","default":0.75},
    "std_mutation":{"type":"number","default":0.02},
    "alpha_threshold":{"type":"number","default":0.05},
    "roc_comp":{"enum":["c","cp","m"],"default":"cp"},
    "rand_auc_cols":{"type":"integer","default":1000}
  } }
```

**CLI mapping** — snake_case → kebab flag; the runner builds:
`java -jar qfarm.jar search --data <csv> --rhs <col> (--rhs-range|--rhs-range-percentile) <v> --name <run> --min-support … --max-support … --max-width … --max-depth … --max-children … --max-first-children … --evo-cheap-pop … --evo-cheap-gen … --evo-full-pop … --evo-full-gen … --prob-mutation … --std-mutation … --alpha-threshold … --roc-comp … --rand-auc-cols …`

**Result on completion**
```json
{
  "search_uuid": "…",
  "summary_text": "…final_rules_summary.txt verbatim…",
  "archive": { "resource_uri":"qfarm://results/…/archive.zip",
               "download_url":"http://host/v1/results/…/archive.zip",
               "size_bytes":…, "sha256":"…",
               "contents":["final_rules_summary.txt","final_rules_table.csv",
                           "representative_rules.txt","log.jsonl","full_tree.dot",
                           "full_tree.svg","front_plots/"] },
  "tree_stats": { "nodes_total":…, "nodes_accepted":…, "nodes_rejected":…,
                  "max_depth_reached":…, "nodes_per_depth":{…},
                  "avg_branching_factor":…, "pareto_front_size":{"min":…,"max":…,"mean":…},
                  "auc":{"root":…,"best_node":…,"per_depth_mean":[…]},
                  "delong_tests":{"performed":…,"passed":…},
                  "rules_total":…, "representative_rules":… },
  "runtime_stats": { "wall_time_sec":…, "cheap_phase_sec":…, "full_phase_sec":…,
                     "generations":{"cheap":…,"full":…}, "evaluations":…,
                     "peak_memory_mb":…, "jar_exit_code":0, "seed":… },
  "params_used": { … }, "created_at":"…", "expires_at":"…"
}
```
`tree_stats`/`runtime_stats` are parsed from `log.jsonl` + `final_rules_table.csv` + `full_tree.dot`
(or read directly from `run_meta.json` if the JAR emits it — see §13).

### 7.4 `qfarm.validate` (Capability 3, async / task-augmented)

**Input**
```json
{ "type":"object", "required":["search_uuid","upload_uuid"],
  "properties": {
    "search_uuid":{"type":"string","format":"uuid"},
    "upload_uuid":{"type":"string","format":"uuid"},
    "min_support":{"type":"integer"},
    "max_support":{"type":"integer"},
    "spearman_threshold":{"type":"number"}
  } }
```
**Column-intersection semantics (server-side, before invoking the JAR):**
1. `common = numeric(initial dataset) ∩ numeric(validation dataset)`.
2. Keep only rules whose antecedent attributes **and** target ⊆ `common`; report the rest as
   `SKIPPED_MISSING_COLUMN`.
3. Write the filtered rules to a temp `filtered.jsonl` and run:
   `java -jar qfarm.jar validate --data <validation.csv> --rules <filtered.jsonl> [--min-support …] [--max-support …] [--spearman-threshold …]`

**Result on completion**
```json
{
  "validation_uuid": "…",
  "summary_text": "…validation_summary.txt verbatim…",
  "archive": { "resource_uri":"…","download_url":"…","size_bytes":…,"sha256":"…" },
  "common_columns": ["x0","x1","x3","y"],
  "initial_only_columns": ["x2"], "validation_only_columns": ["z0"],
  "rules_validated": 14, "rules_skipped": 3,
  "validation_stats": {
     "failure_reasons": {"MISSING":1,"KS_FAIL":2,"ROC_FAIL":0,"PARENT_FAIL":0,
                         "SKIPPED_MISSING_COLUMN":3},
     "roc_pvalue":{"min":…,"median":…}, "ks_pvalue":{"min":…,"median":…},
     "pass_rate": 0.79 },
  "params_used": {…}, "expires_at": "…"
}
```

### 7.5 Support tools
- `list_parameters` — returns the parameter catalogue (name/type/default/allowed/description); backs §7.3.
- `get_result` — re-fetch a completed run by `search_uuid` / `validation_uuid`.
- `get_job_status` — `{status, progress, result_uuid?}` for a `job_uuid` (non-Tasks fallback).
- `cancel_job` — cooperative cancel (maps to `tasks/cancel`).

### 7.6 Resources
Expose completed artifacts as MCP resources and return `resource_link` items in tool results:
`qfarm://uploads/{uuid}/profile.json`, `qfarm://results/{uuid}/summary.txt`,
`qfarm://results/{uuid}/archive.zip`, and the validation equivalents.

---

## 8. Async execution + progress

`search`/`validate` are **task-augmented**. Flow:

```mermaid
sequenceDiagram
  participant C as MCP client
  participant S as MCP: qfarm.search
  participant W as Worker/runner
  participant St as Storage (files + PostgreSQL)
  C->>S: tools/call qfarm.search (task-augmented)
  S->>St: load dataset by upload_uuid
  S->>W: enqueue search job
  S-->>C: task { taskId, status: working, pollIntervalMs }
  Note over W: ProcessBuilder → java -jar qfarm.jar search …
  loop until terminal
    C->>S: tasks/get(taskId)
    S-->>C: working + progress snapshot (see below)
  end
  W->>St: write run/, archive.zip, run_meta.json; upsert row
  C->>S: tasks/get(taskId)
  S-->>C: completed → result { search_uuid, summary_text, tree_stats, runtime_stats, archive }
  C->>St: GET /v1/results/{search_uuid}/archive.zip
```

**Progress reporting.** A `ProgressMonitor` tails the running job's `log.jsonl` and exposes a
snapshot via `tasks/get` (`statusMessage` + structured `progress`) and, if a `progressToken`
is supplied, via `notifications/progress`. `progress` **must increase monotonically even when
`total` is unknown**.

- **search** (total unknown): `progress = nodes_created`; message e.g.
  `"full-evo gen 140/500 · 24 nodes (11 kept, 13 pruned) · max depth 3 · elapsed 3m12s"`.
- **validate** (total known = filtered rule count): `progress = rules_processed`, `total = rules_total`.

Requires the JAR to **flush `log.jsonl` incrementally**; if it only writes at completion, fall
back to a coarse heartbeat (process alive + output-file mtime + elapsed). See §13.

---

## 9. QFARM runner (subprocess)

```kotlin
val pb = ProcessBuilder(
    JAVA_BIN, "-jar", QFARM_JAR_PATH, "search",
    "--data", csvPath, "--rhs", rhs, rangeFlag, rangeValue,
    "--name", runName, "--max-depth", maxDepth.toString() /* … all mapped flags … */
).directory(jobDir).redirectErrorStream(false)
val proc = pb.start()
val ok = proc.waitFor(JOB_TIMEOUT_SEC, TimeUnit.SECONDS)
// capture stdout/stderr + exitValue → summary_text, tree_stats, runtime_stats, archive.zip
```
- Run in an **isolated per-job directory**; QFARM writes `results/<run_name>/`.
- Zip that directory → `archive.zip`; copy `log.jsonl` into the search's own storage.
- **Resource limits:** rely on the container limit (`deploy.resources.limits`) plus
  `-Xmx`/`-XX:MaxRAMPercentage` and `-XX:ActiveProcessorCount` in `JAVA_OPTS`. Set the
  container `MemoryMax` slightly above `-Xmx` (or use `MaxRAMPercentage`) to avoid OOM-kill
  from non-heap overhead.
- Never pass user input through a shell — always the argument-array form above.

---

## 10. Search parameters (defaults from the QFARM README)

| CLI flag | JSON param | Type | Default | Notes |
|---|---|---|---|---|
| (dataset) | `upload_uuid` | uuid | required | passed to JAR as `--data` |
| `--rhs` | `rhs` | string | required | target column (numeric) |
| `--rhs-range` | `rhs_range` | string | one of * | `lo,hi` / `lo..hi`; `MIN`/`MAX` tokens |
| `--rhs-range-percentile` | `rhs_range_percentile` | string | one of * | e.g. `90,100` |
| `--name` | `name` | string | `test_run` | results/<name>/ (overridden per job) |
| `--min-support` | `min_support` | int | `1` | |
| `--max-support` | `max_support` | int | `1000000` | |
| `--max-width` | `max_width` | number | `0.8` | max normalised interval width |
| `--max-depth` | `max_depth` | int | `2` | antecedent length / tree depth |
| `--max-children` | `max_children` | int | `1` | children per internal node |
| `--max-first-children` | `max_first_children` | int | `4` | children of the root |
| `--evo-cheap-pop` | `evo_cheap_pop` | int | `100` | |
| `--evo-cheap-gen` | `evo_cheap_gen` | int | `100` | |
| `--evo-full-pop` | `evo_full_pop` | int | `500` | |
| `--evo-full-gen` | `evo_full_gen` | int | `500` | |
| `--prob-mutation` | `prob_mutation` | number | `0.75` | |
| `--std-mutation` | `std_mutation` | number | `0.02` | |
| `--alpha-threshold` | `alpha_threshold` | number | `0.05` | DeLong significance |
| `--roc-comp` | `roc_comp` | enum `c\|cp\|m` | `cp` | child / child+parent / merge |
| `--rand-auc-cols` | `rand_auc_cols` | int | `1000` | level-1 empirical AUC baseline |

`*` exactly one of `rhs_range` / `rhs_range_percentile`.

**Validate params:** `search_uuid` (→ `--rules`), `upload_uuid` (→ `--data`), and optional
`min_support`, `max_support`, `spearman_threshold`.

---

## 11. Error model

REST: HTTP status + `{ "error": { "code", "message", "details" } }`.
MCP tools: `CallToolResult(isError=true)` with the same structured error; pass through JAR
`stderr` (truncated) on execution failures.

| Code | HTTP | When |
|---|---|---|
| `INVALID_CSV` | 400 | File not parseable as CSV. |
| `PAYLOAD_TOO_LARGE` | 413 | Upload exceeds `MAX_UPLOAD_MB`. |
| `NO_NUMERIC_COLUMNS` | 422 | No usable numeric columns → not loadable. |
| `RHS_NOT_FOUND` / `RHS_NOT_NUMERIC` | 422 | Target column absent / non-numeric. |
| `RANGE_SPEC_INVALID` | 422 | Bad range, or not exactly one of `rhs_range`/`rhs_range_percentile`. |
| `UPLOAD_NOT_FOUND` / `_EXPIRED` | 404 / 410 | Unknown or >30 days. |
| `SEARCH_NOT_FOUND` / `_EXPIRED` | 404 / 410 | Unknown or >30 days. |
| `NO_COMMON_COLUMNS` | 422 | validate: intersection empty or lacks the target. |
| `JAR_EXECUTION_ERROR` | 500 | JAR exited non-zero; `jar_stderr` included. |
| `JOB_TIMEOUT` | 504 | Exceeded `JOB_TIMEOUT_SEC`. |
| `JOB_FAILED` | 500 | Worker/internal failure. |
| `FORBIDDEN` | 403 | Origin rejected. **(Auth deferred this phase.)** |

---

## 12. Retention reaper

Runs as the `reaper` compose service (same image, `--reaper`) — or an in-process scheduled
coroutine. Every `REAPER_INTERVAL_SEC` (default daily):

1. `SELECT` rows with `expires_at < now()` from `uploads`, `search_runs`, `validation_runs`.
2. Delete each artifact's directory under `/data`.
3. Delete the rows (one transaction).

Because artifacts are self-contained (no FKs), deletion never cascades. Optionally offload
TTL to the object store (S3/MinIO lifecycle) and let the reaper only prune DB rows.

---

## 13. Recommended `qfarm.jar` additions (backward-compatible)

These make the server exact/robust; build against today's JAR without them if needed:
1. **`qfarm.jar check --data <csv> [--rhs <col>]`** — loadability probe that prints structured
   OK/error JSON without running a search (fills `loadable`/`jar_error` exactly).
2. **`run_meta.json`** (and `validation_meta.json`) in the results dir with the tree/runtime
   stats + resolved params (avoids re-parsing logs).
3. **`--out <dir>`** (per-job isolation) and **`--seed <int>`** (reproducible NSGA-II).
4. **Incremental/line-flushed `log.jsonl`** (or a periodic progress record) so live task
   progress works (§8).

---

## 14. Acceptance checklist (definition of done)

- [ ] `docker compose up` starts `qfarm-mcp`, `postgres`, `reaper`; migrations applied.
- [ ] MCP endpoint reachable at `http://<host>:8080/mcp` (Streamable HTTP); `initialize`
      negotiates protocol `2025-11-25` and advertises the Tasks extension.
- [ ] `POST /v1/uploads` with a CSV returns an `upload_uuid` and a profile with numeric
      columns + quantiles, non-numeric columns, `complete_numeric_rows`, `loadable`,
      `jar_error`.
- [ ] `qfarm.profile_dataset(upload_uuid)` returns the same six fields.
- [ ] `qfarm.search` (task-augmented) returns a task handle; polling `tasks/get` shows a
      monotonic progress snapshot; on completion the result has `search_uuid`,
      `summary_text` (verbatim), `tree_stats`, `runtime_stats`, and an archive link.
- [ ] `GET /v1/results/{search_uuid}/archive.zip` returns a ZIP containing
      `final_rules_summary.txt`, `final_rules_table.csv`, `representative_rules.txt`,
      `log.jsonl`, `full_tree.dot`, `full_tree.svg`, `front_plots/`.
- [ ] `qfarm.validate(search_uuid, upload_uuid)` computes the common-column intersection,
      skips out-of-scope rules, and returns `validation_uuid`, `summary_text`, archive, and
      `validation_stats`.
- [ ] Invalid inputs return the correct error codes (§11), including JAR `stderr` passthrough.
- [ ] Per-job CPU/memory limits are enforced (verify a run is capped to `JOB_CPUS`/`JOB_MEMORY`).
- [ ] Artifacts older than `RETENTION_DAYS` are deleted (files + rows); expired UUID → 410.
- [ ] `get_job_status` fallback works for a client that does not use the Tasks extension.

---

## 15. References
- MCP — Transports (2025-11-25): https://modelcontextprotocol.io/specification/2025-11-25/basic/transports
- MCP — Progress: https://modelcontextprotocol.io/specification/2025-11-25/basic/utilities/progress
- MCP — Tasks extension: https://modelcontextprotocol.io/extensions/tasks/overview
- MCP Kotlin SDK: https://github.com/modelcontextprotocol/kotlin-sdk
- QFARM abstract & `README.md` (this project) — algorithm, CLI, and output files.
