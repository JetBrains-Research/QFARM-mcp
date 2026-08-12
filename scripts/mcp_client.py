#!/usr/bin/env python3
"""Minimal MCP Streamable HTTP client used to exercise the qfarm-mcp server end to end.

Not part of the server: it exists so the acceptance checklist in the build specification can be
verified from the outside, over real HTTP, the way an MCP client would.
"""
import json
import sys
import time
import urllib.error
import urllib.request

PROTOCOL = "2025-11-25"


class McpClient:
    def __init__(self, url, timeout=120):
        self.url = url
        self.session_id = None
        self.timeout = timeout
        self._id = 0

    def _next_id(self):
        self._id += 1
        return self._id

    def _post(self, payload, expect_response=True):
        data = json.dumps(payload).encode()
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
            "MCP-Protocol-Version": PROTOCOL,
        }
        if self.session_id:
            headers["Mcp-Session-Id"] = self.session_id
        req = urllib.request.Request(self.url, data=data, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                sid = resp.headers.get("Mcp-Session-Id")
                if sid:
                    self.session_id = sid
                body = resp.read().decode()
                ctype = resp.headers.get("Content-Type", "")
        except urllib.error.HTTPError as e:
            raise RuntimeError(f"HTTP {e.code}: {e.read().decode()[:2000]}") from None

        if not expect_response or not body.strip():
            return None
        if "text/event-stream" in ctype:
            for line in body.splitlines():
                if line.startswith("data:"):
                    return json.loads(line[5:].strip())
            return None
        return json.loads(body)

    def request(self, method, params=None):
        payload = {"jsonrpc": "2.0", "id": self._next_id(), "method": method}
        if params is not None:
            payload["params"] = params
        resp = self._post(payload)
        if resp is None:
            raise RuntimeError(f"No response to {method}")
        if "error" in resp:
            raise RuntimeError(f"{method} -> JSON-RPC error {json.dumps(resp['error'])}")
        return resp["result"]

    def notify(self, method, params=None):
        payload = {"jsonrpc": "2.0", "method": method}
        if params is not None:
            payload["params"] = params
        self._post(payload, expect_response=False)

    def initialize(self, tasks=True):
        caps = {"roots": {}}
        if tasks:
            caps["tasks"] = {"list": {}, "cancel": {}}
        result = self.request(
            "initialize",
            {
                "protocolVersion": PROTOCOL,
                "capabilities": caps,
                "clientInfo": {"name": "qfarm-acceptance-client", "version": "1.0"},
            },
        )
        self.notify("notifications/initialized")
        return result

    def call_tool(self, name, arguments, task=False, ttl_ms=None, progress_token=None):
        params = {"name": name, "arguments": arguments}
        if task:
            params["task"] = {"ttl": ttl_ms} if ttl_ms else {}
        if progress_token is not None:
            params["_meta"] = {"progressToken": progress_token}
        return self.request("tools/call", params)

    def poll_task(self, task_id, interval=1.0, timeout=900, on_update=None):
        deadline = time.time() + timeout
        seen = None
        while time.time() < deadline:
            state = self.request("tasks/get", {"taskId": task_id})
            key = (state.get("status"), state.get("statusMessage"))
            if on_update and key != seen:
                on_update(state)
                seen = key
            if state["status"] != "working":
                return state
            time.sleep(interval)
        raise TimeoutError(f"Task {task_id} still working after {timeout}s")


def main():
    url = sys.argv[1] if len(sys.argv) > 1 else "http://localhost:18080/mcp"
    client = McpClient(url)
    info = client.initialize()
    print(json.dumps(info, indent=2))
    print("\nTOOLS:")
    for tool in client.request("tools/list")["tools"]:
        exec_ = tool.get("execution", {}).get("taskSupport", "-")
        print(f"  {tool['name']:26} taskSupport={exec_}")


if __name__ == "__main__":
    main()
