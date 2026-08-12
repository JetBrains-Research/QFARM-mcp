#!/usr/bin/env python3
"""Runs one deliberately slow search and prints every distinct tasks/get snapshot.

Used to show that progress advances *during* a run rather than only at the end — the toy datasets in
the acceptance test finish in a couple of seconds, which is too fast to demonstrate it.
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mcp_client import McpClient  # noqa: E402

base = (sys.argv[1] if len(sys.argv) > 1 else "http://localhost:18080").rstrip("/")
upload_uuid = sys.argv[2]

client = McpClient(f"{base}/mcp", timeout=300)
client.initialize()

args = {
    "upload_uuid": upload_uuid,
    "rhs": "y",
    "rhs_range_percentile": "80,100",
    "name": "progress-probe",
    "max_depth": 4,
    "max_children": 2,
    "max_first_children": 5,
    "evo_cheap_pop": 100,
    "evo_cheap_gen": 100,
    "evo_full_pop": 500,
    "evo_full_gen": 500,
    "rand_auc_cols": 1000,
}
created = client.call_tool("qfarm.search", args, task=True, progress_token="probe")
task_id = created["task"]["taskId"]
print(f"task {task_id}")

seen, values = None, []
while True:
    state = client.request("tasks/get", {"taskId": task_id})
    prog = ((state.get("_meta") or {}).get("qfarm/progress") or {}).get("progress")
    key = (state["status"], state.get("statusMessage"))
    if key != seen:
        print(f"  progress={prog}  {state['status']}: {state.get('statusMessage')}", flush=True)
        seen = key
        if prog is not None:
            values.append(prog)
    if state["status"] != "working":
        break
    time.sleep(1)

monotonic = all(b >= a for a, b in zip(values, values[1:]))
moved_during_run = len([v for v in values[:-1] if v and v > 0]) > 0
print(f"\nvalues={values}")
print(f"monotonic={monotonic}  advanced_before_completion={moved_during_run}")

if state["status"] == "completed":
    res = (client.request("tasks/result", {"taskId": task_id}) or {}).get("structuredContent") or {}
    print("\ntree_stats  =", json.dumps(res.get("tree_stats"), indent=2))
    print("runtime_stats =", json.dumps(res.get("runtime_stats"), indent=2))
    print("\nsummary_text:\n" + res.get("summary_text", ""))
else:
    print("terminal state:", json.dumps(state, indent=2))
