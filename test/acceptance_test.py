#!/usr/bin/env python3
"""The acceptance suite, the server's definition of done, run against a live server.

    python3 test/acceptance_test.py http://localhost:8080 path/to/initial.csv path/to/validation.csv

Exits non-zero if any check fails.
"""
import io
import json
import os
import sys
import time
import uuid
import zipfile
import urllib.error
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mcp_client import McpClient  # noqa: E402

PASS, FAIL = [], []


def check(name, ok, detail=""):
    (PASS if ok else FAIL).append(name)
    mark = "PASS" if ok else "FAIL"
    print(f"[{mark}] {name}" + (f"  — {detail}" if detail else ""), flush=True)
    return ok


def upload(base, path):
    boundary = "----qfarm" + uuid.uuid4().hex
    name = os.path.basename(path)
    with open(path, "rb") as fh:
        payload = fh.read()
    body = (
        f"--{boundary}\r\n"
        f'Content-Disposition: form-data; name="file"; filename="{name}"\r\n'
        f"Content-Type: text/csv\r\n\r\n"
    ).encode() + payload + f"\r\n--{boundary}--\r\n".encode()
    req = urllib.request.Request(
        f"{base}/v1/uploads",
        data=body,
        headers={"Content-Type": f"multipart/form-data; boundary={boundary}"},
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=600) as resp:
        return json.loads(resp.read().decode())


def http_status(url):
    try:
        with urllib.request.urlopen(url, timeout=60) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()


def structured(result):
    return result.get("structuredContent") or {}


def tool_error(client, name, args):
    """Calls a tool expecting a structured error (README "Errors"); returns the error code."""
    result = client.call_tool(name, args)
    if not result.get("isError"):
        return None
    return structured(result).get("error", {}).get("code")


def main():
    base = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:8080").rstrip("/")
    initial_csv = sys.argv[2] if len(sys.argv) > 2 else "/tmp/qdata/initial.csv"
    validation_csv = sys.argv[3] if len(sys.argv) > 3 else "/tmp/qdata/validation.csv"

    print(f"== target {base}\n")

    # --- 3. POST /v1/uploads returns an upload_uuid and a full profile -------
    prof_a = upload(base, initial_csv)
    six = all(
        k in prof_a
        for k in ("numeric_columns", "non_numeric_columns", "complete_numeric_rows", "loadable",
                  "jar_error", "check_status", "warnings")
    )
    check(
        "POST /v1/uploads returns upload_uuid + profile (numeric cols, quantiles, non-numeric, "
        "complete_numeric_rows, loadable, jar_error, check_status, warnings)",
        "upload_uuid" in prof_a and six and "quantiles" in prof_a["numeric_columns"][0]
        and prof_a["check_status"] in ("READY", "WARNING"),
        f"{len(prof_a['numeric_columns'])} numeric cols, loadable={prof_a['loadable']}, "
        f"check={prof_a.get('check_status')}",
    )
    upload_a = prof_a["upload_uuid"]
    prof_b = upload(base, validation_csv)
    upload_b = prof_b["upload_uuid"]

    # --- 2. MCP initialize negotiates 2025-11-25 and advertises Tasks -------
    client = McpClient(f"{base}/mcp", timeout=300)
    info = client.initialize()
    caps = info.get("capabilities", {})
    check(
        "MCP initialize negotiates protocol 2025-11-25 and advertises the Tasks extension",
        info.get("protocolVersion") == "2025-11-25" and caps.get("tasks", {}).get("requests", {}).get("tools"),
        f"protocol={info.get('protocolVersion')} tasks={json.dumps(caps.get('tasks'))}",
    )

    tools = {t["name"]: t for t in client.request("tools/list")["tools"]}
    check(
        "All specified tools are registered",
        set(tools) >= {
            "qfarm.profile_dataset", "qfarm.search", "qfarm.validate",
            "get_result", "list_parameters", "get_job_status", "cancel_job",
        },
        ", ".join(sorted(tools)),
    )

    # --- 4. qfarm.profile_dataset returns the same fields -------------------
    p = structured(client.call_tool("qfarm.profile_dataset", {"upload_uuid": upload_a}))
    check(
        "qfarm.profile_dataset(upload_uuid) returns the same fields as the upload response",
        all(k in p for k in ("numeric_columns", "non_numeric_columns", "complete_numeric_rows",
                             "loadable", "jar_error", "check_status", "warnings"))
        and p["upload_uuid"] == upload_a
        and [c["name"] for c in p["numeric_columns"]] == [c["name"] for c in prof_a["numeric_columns"]],
        f"complete_numeric_rows={p.get('complete_numeric_rows')}",
    )

    # --- 5. task-augmented search: handle, monotonic progress, result -------
    search_args = {
        "upload_uuid": upload_a,
        "rhs": "y",
        "rhs_range_percentile": "90,100",
        "name": "acceptance",
        "max_depth": 3,
        "max_first_children": 4,
        "evo_cheap_pop": 150,  # the engine's stop rule needs >= 150; the server enforces it
        "evo_cheap_gen": 40,
        "evo_full_pop": 150,
        "evo_full_gen": 80,
        "rand_auc_cols": 1000,
    }
    created = client.call_tool("qfarm.search", search_args, task=True, progress_token="search-1")
    task = created.get("task", {})
    check(
        "qfarm.search (task-augmented) returns a task handle",
        task.get("status") == "working" and "taskId" in task,
        f"taskId={task.get('taskId')} pollInterval={task.get('pollInterval')}",
    )

    progress_seen = []
    percents_seen = []
    cadence_seen = []

    def on_update(state):
        snap = ((state.get("_meta") or {}).get("qfarm/progress") or {})
        prog = snap.get("progress")
        if prog is not None:
            progress_seen.append(prog)
        if snap.get("percent") is not None:
            percents_seen.append(snap["percent"])
        if state.get("status") == "working" and state.get("pollInterval") is not None:
            cadence_seen.append(state["pollInterval"])
        print(f"        tasks/get: {state['status']} — {state.get('statusMessage')}", flush=True)

    final = client.poll_task(task["taskId"], interval=0.5, timeout=900, on_update=on_update)
    check(
        "Polling tasks/get shows a monotonic progress snapshot",
        final["status"] == "completed"
        and all(b >= a for a, b in zip(progress_seen, progress_seen[1:])),
        f"progress sequence={progress_seen}",
    )
    # The polling contract: a cadence is advertised on every working snapshot, inside the documented
    # 2..30s bounds, and the engine's own completion estimate rises rather than jitters. A client that
    # honours this needs a handful of polls where a fixed short interval needs hundreds.
    check(
        "tasks/get advertises a pollInterval within 2..30s and a monotonic percent estimate",
        bool(cadence_seen)
        and all(2000 <= i <= 30000 for i in cadence_seen)
        and all(b >= a for a, b in zip(percents_seen, percents_seen[1:])),
        f"pollInterval range={min(cadence_seen) if cadence_seen else None}..{max(cadence_seen) if cadence_seen else None}ms, "
        f"percent {percents_seen[:1]}..{percents_seen[-1:]}",
    )

    payload = client.request("tasks/result", {"taskId": task["taskId"]})
    res = payload.get("structuredContent") or {}
    check(
        "tasks/result carries search_uuid, verbatim summary_text, tree_stats, runtime_stats, archive link",
        all(k in res for k in ("search_uuid", "summary_text", "tree_stats", "runtime_stats", "archive"))
        and res["summary_text"].strip() != ""
        and res["archive"]["download_url"].endswith("/archive.zip"),
        f"nodes_accepted={res.get('tree_stats', {}).get('nodes_accepted')} "
        f"rules_total={res.get('tree_stats', {}).get('rules_total')} "
        f"wall={res.get('runtime_stats', {}).get('wall_time_sec')}s",
    )
    search_uuid = res["search_uuid"]

    # --- 6. archive contents ------------------------------------------------
    status, blob = http_status(f"{base}/v1/results/{search_uuid}/archive.zip")
    names = []
    if status == 200:
        with zipfile.ZipFile(io.BytesIO(blob)) as zf:
            names = zf.namelist()
    expected = [
        "final_rules_summary.txt", "final_rules_table.csv",
        "representative_rules_table.tsv", "log.jsonl", "full_tree.dot", "full_tree.svg",
    ]
    missing = [f for f in expected if f not in names]
    has_plots = any(n.startswith("front_plots/") for n in names)
    check(
        "GET /v1/results/{uuid}/archive.zip returns the ZIP with the expected artifacts",
        status == 200 and not missing and has_plots,
        f"http={status} missing={missing} front_plots={has_plots} entries={len(names)}",
    )

    # --- per-job CPU / memory ceiling ---------------------------------------
    run_meta = {}
    if status == 200:
        with zipfile.ZipFile(io.BytesIO(blob)) as zf:
            run_meta = json.loads(zf.read("run_meta.json"))
    cmd = " ".join(run_meta.get("command", []))
    cpu_flag = [a for a in run_meta.get("command", []) if a.startswith("-XX:ActiveProcessorCount")]
    heap_flag = [a for a in run_meta.get("command", []) if a.startswith(("-Xmx", "-XX:MaxRAMPercentage"))]
    check(
        "Per-job CPU/memory ceilings are applied to the engine JVM, without duplicate flags",
        len(cpu_flag) == 1 and len(heap_flag) == 1
        and run_meta.get("runtime_stats", {}).get("peak_memory_mb") is not None,
        f"cpu={cpu_flag} heap={heap_flag} "
        f"peak_rss={run_meta.get('runtime_stats', {}).get('peak_memory_mb')}MB",
    )

    # --- 7. validate: intersection, skips, stats ----------------------------
    created = client.call_tool(
        "qfarm.validate", {"search_uuid": search_uuid, "upload_uuid": upload_b}, task=True
    )
    vtask = created["task"]
    vfinal = client.poll_task(vtask["taskId"], interval=0.5, timeout=900, on_update=on_update)
    vres = {}
    if vfinal["status"] == "completed":
        vres = (client.request("tasks/result", {"taskId": vtask["taskId"]}) or {}).get("structuredContent") or {}
    check(
        "qfarm.validate computes the intersection, skips out-of-scope rules, returns validation_uuid, "
        "summary_text, archive and validation_stats",
        vfinal["status"] == "completed"
        and all(
            k in vres
            for k in (
                "validation_uuid", "summary_text", "archive", "validation_stats",
                "common_columns", "initial_only_columns", "validation_only_columns",
                "rules_validated", "rules_skipped",
            )
        ),
        f"common={vres.get('common_columns')} initial_only={vres.get('initial_only_columns')} "
        f"validation_only={vres.get('validation_only_columns')} "
        f"validated={vres.get('rules_validated')} skipped={vres.get('rules_skipped')} "
        f"pass_rate={vres.get('validation_stats', {}).get('pass_rate')}",
    )
    validation_uuid = vres.get("validation_uuid")

    # validation_stats is parsed out of validation_summary.txt, whose layout changed in 0.1.23; a
    # parser that no longer recognises the rows leaves every statistic empty rather than failing.
    vstats = vres.get("validation_stats") or {}
    check(
        "validation_stats are parsed from the engine's validation report",
        vstats.get("pass_rate") is not None
        and (vstats.get("roc_pvalue") or {}).get("min") is not None,
        f"pass_rate={vstats.get('pass_rate')} roc_pvalue={vstats.get('roc_pvalue')} "
        f"failure_reasons={vstats.get('failure_reasons')}",
    )

    if validation_uuid:
        status, blob = http_status(f"{base}/v1/validations/{validation_uuid}/archive.zip")
        vnames = []
        if status == 200:
            with zipfile.ZipFile(io.BytesIO(blob)) as zf:
                vnames = zf.namelist()
        check(
            "GET /v1/validations/{uuid}/archive.zip returns the validation ZIP",
            status == 200 and "validation_summary.txt" in vnames,
            f"http={status} entries={len(vnames)}",
        )

    # --- 8. error model -----------------------------------------------------
    cases = [
        ("RHS_NOT_FOUND", "qfarm.search",
         {"upload_uuid": upload_a, "rhs": "nope", "rhs_range_percentile": "90,100"}),
        ("RHS_NOT_NUMERIC", "qfarm.search",
         {"upload_uuid": upload_a, "rhs": "cohort", "rhs_range_percentile": "90,100"}),
        ("RANGE_SPEC_INVALID", "qfarm.search",
         {"upload_uuid": upload_a, "rhs": "y", "rhs_range": "1,2", "rhs_range_percentile": "90,100"}),
        ("RANGE_SPEC_INVALID", "qfarm.search", {"upload_uuid": upload_a, "rhs": "y"}),
        ("RANGE_SPEC_INVALID", "qfarm.search",
         {"upload_uuid": upload_a, "rhs": "y", "rhs_range_percentile": "200,300"}),
        ("UPLOAD_NOT_FOUND", "qfarm.profile_dataset", {"upload_uuid": str(uuid.uuid4())}),
        ("SEARCH_NOT_FOUND", "get_result", {"search_uuid": str(uuid.uuid4())}),
        ("JOB_NOT_FOUND", "get_job_status", {"job_uuid": str(uuid.uuid4())}),
    ]
    bad = []
    for expected_code, tool, args in cases:
        got = tool_error(client, tool, args)
        if got != expected_code:
            bad.append(f"{tool}{args} -> {got}, expected {expected_code}")
    check("Invalid inputs return the correct error codes", not bad, "; ".join(bad))

    status, body = http_status(f"{base}/v1/uploads/{uuid.uuid4()}/profile.json")
    check("Unknown REST id returns 404 with the structured error body",
          status == 404 and b"UPLOAD_NOT_FOUND" in body, f"http={status}")

    # A range no row satisfies must be refused up front rather than left to spin until
    # JOB_TIMEOUT_SEC, which is what qfarm 0.1.17 still does with an empty label set. The engine's
    # own `check` reports it as a warning; the server promotes that one warning to an error.
    check(
        "A target range that matches no row is rejected before a worker slot is taken",
        tool_error(client, "qfarm.search",
                   {"upload_uuid": upload_a, "rhs": "y", "rhs_range": "1e9,2e9"}) == "RANGE_SPEC_INVALID"
        and tool_error(client, "qfarm.search",
                       {"upload_uuid": upload_a, "rhs": "y", "rhs_range": "0.0,0.0"}) == "RANGE_SPEC_INVALID",
    )

    # JAR stderr passthrough: max_width 0 makes the engine throw immediately.
    err = client.call_tool(
        "qfarm.search",
        {"upload_uuid": upload_a, "rhs": "y", "rhs_range_percentile": "90,100", "max_width": 0,
         "rand_auc_cols": 50, "evo_cheap_gen": 2, "evo_full_gen": 2,
         "evo_cheap_pop": 150, "evo_full_pop": 10},
    )
    job_uuid = structured(err).get("job_uuid")
    jar_error = None
    if job_uuid:
        deadline = time.time() + 300
        while time.time() < deadline:
            st = structured(client.call_tool("get_job_status", {"job_uuid": job_uuid}))
            if st.get("status") != "working":
                jar_error = st.get("error")
                break
            time.sleep(0.5)
    check(
        "JAR execution failures surface as JAR_EXECUTION_ERROR with stderr passthrough",
        jar_error is not None
        and jar_error.get("code") == "JAR_EXECUTION_ERROR"
        and "jar_stderr" in (jar_error.get("details") or {}),
        json.dumps(jar_error)[:220] if jar_error else "no terminal job state",
    )

    # --- 9. get_job_status fallback for a non-Tasks client ------------------
    plain = McpClient(f"{base}/mcp", timeout=300)
    plain.initialize(tasks=False)
    handle = structured(plain.call_tool("qfarm.search", dict(search_args, name="fallback")))
    ok_handle = "job_uuid" in handle and handle.get("status") == "working"
    terminal = None
    if ok_handle:
        deadline = time.time() + 900
        while time.time() < deadline:
            st = structured(plain.call_tool("get_job_status", {"job_uuid": handle["job_uuid"]}))
            if st.get("status") != "working":
                terminal = st
                break
            time.sleep(1)
    check(
        "get_job_status fallback works for a client that does not use the Tasks extension",
        ok_handle and terminal is not None and terminal.get("status") == "completed"
        and terminal.get("search_uuid"),
        f"handle={json.dumps(handle)[:120]} terminal={json.dumps(terminal)[:200] if terminal else None}",
    )

    # --- 10. get_result / list_parameters -----------------------------------
    again = structured(client.call_tool("get_result", {"search_uuid": search_uuid}))
    check("get_result re-fetches a completed run",
          again.get("search_uuid") == search_uuid and again.get("summary_text") == res["summary_text"])

    cat = structured(client.call_tool("list_parameters", {}))
    names_ = {p["name"] for p in cat.get("search", [])}
    check("list_parameters returns the parameter catalogue",
          {"rhs", "rhs_range", "rhs_range_percentile", "max_depth", "roc_comp"} <= names_,
          f"{len(cat.get('search', []))} search params, {len(cat.get('validate', []))} validate params")

    # --- engine version: every MCP surface agrees with /v1/healthz ---------
    # The server takes it from engine.properties packaged in its jar; healthz is the reference.
    _, health = http_status(f"{base}/v1/healthz")
    health = json.loads(health)
    engine_version = health.get("engine", {}).get("version")
    reported = {
        "initialize serverInfo.title": engine_version is not None
        and engine_version in (info.get("serverInfo", {}).get("title") or ""),
        "initialize instructions": engine_version is not None
        and engine_version in (info.get("instructions") or ""),
        "search result": res.get("engine_version") == engine_version,
        "validation result": vres.get("engine_version") == engine_version,
        "get_result": again.get("engine_version") == engine_version,
        "list_parameters": cat.get("engine_version") == engine_version,
    }
    check(
        "MCP reports the engine version (initialize, results, get_result, list_parameters)",
        bool(engine_version) and all(reported.values()),
        f"engine={engine_version} missing={[k for k, ok in reported.items() if not ok]}",
    )

    # The server's version is `<server>-<engine>`, like the dist package, on both MCP and REST.
    server_version = info.get("serverInfo", {}).get("version") or ""
    check(
        "MCP serverInfo.version and healthz report the combined <server>-<engine> version",
        bool(engine_version) and server_version == health.get("version")
        and server_version.endswith(f"-{engine_version}") and len(server_version) > len(engine_version) + 1,
        f"serverInfo.version={server_version} healthz={health.get('version')}",
    )

    # --- 11. cancel ----------------------------------------------------------
    slow = dict(search_args, name="cancel-me", evo_full_gen=4000, evo_full_pop=800,
                evo_cheap_gen=2000, evo_cheap_pop=400, max_depth=6, max_first_children=5,
                max_children=3)
    created = client.call_tool("qfarm.search", slow, task=True)
    ctask = created["task"]["taskId"]
    time.sleep(3)
    cancelled = client.request("tasks/cancel", {"taskId": ctask})
    time.sleep(2)
    after = client.request("tasks/get", {"taskId": ctask})
    check("tasks/cancel cooperatively cancels a running job",
          after["status"] == "cancelled",
          f"cancel->{cancelled['status']} then tasks/get->{after['status']}")

    print()
    print(f"{len(PASS)} passed, {len(FAIL)} failed")
    if FAIL:
        for f in FAIL:
            print(f"  FAILED: {f}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
