import base64
import hashlib
import json
import os
import socket
import tempfile
import threading
import unittest
from typing import Any, Dict, List, Optional, Tuple

from codex_android import (
    AdbBroadcastTransport,
    AndroidBridge,
    AmbiguousSelectorError,
    BridgeTransportError,
    CommandResult,
    LocalServerTransport,
    StaleReferenceError,
    StaleFrameError,
)


def encode_result(payload: Dict[str, Any]) -> str:
    encoded = base64.b64encode(
        json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    ).decode("ascii")
    return f'Broadcast completed: result=0, data="{encoded}"\n'


class FakeAdbRunner:
    def __init__(self, handler):
        self.handler = handler
        self.commands: List[List[str]] = []

    def __call__(self, argv, timeout):
        argv = list(argv)
        self.commands.append(argv)
        args: Dict[str, str] = {}
        op = None
        tool = None
        i = 0
        while i < len(argv):
            if argv[i] == "--es" and i + 2 < len(argv):
                key, value = argv[i + 1], argv[i + 2]
                if key == "op":
                    op = value
                elif key == "tool":
                    tool = value
                elif key == "argsJson64":
                    raw = base64.b64decode(value).decode("utf-8")
                    args = json.loads(raw)
                i += 3
            else:
                i += 1
        payload = self.handler(op, tool, args)
        return CommandResult(0, encode_result(payload), "")


class PythonSdkTest(unittest.TestCase):
    def test_observe_and_click_ref_uses_camel_case_wire_args(self):
        seen: List[Tuple[Optional[str], Dict[str, str]]] = []

        def handler(op, tool, args):
            if tool == "ui.observe":
                seen.append((tool, args))
                return {"ok": True, "frameId": "frame-7", "fingerprint": "fp", "package": "com.example.app"}
            if tool == "ui.click":
                seen.append((tool, args))
                return {"ok": True, "executed": True, "verified": True, "frameId": "frame-7"}
            raise AssertionError((op, tool, args))

        runner = FakeAdbRunner(handler)
        phone = AndroidBridge(runner=runner, serial="127.0.0.1:5555")
        screen = phone.ui.observe(accessibility=True, compact=True)
        self.assertTrue(screen.ok)
        self.assertEqual("frame-7", screen.frame_id)
        phone.ui.click(ref="e2", frame_id=screen.frame_id)
        self.assertEqual("ui.observe", seen[0][0])
        self.assertEqual("true", seen[0][1]["accessibility"])
        self.assertEqual("true", seen[0][1]["compact"])
        self.assertEqual({"ref": "e2", "frameId": "frame-7"}, seen[1][1])
        command = runner.commands[0]
        self.assertEqual("adb", command[0])
        self.assertEqual(["127.0.0.1:5555"], command[2:3])
        self.assertIn("am", command)
        self.assertIn("com.kaori.codex.CODEX_BRIDGE", command)

    def test_error_mapping_and_raw_call(self):
        def handler(op, tool, args):
            return {
                "ok": False,
                "error": "Element reference e9 is stale",
                "errorCode": "stale_reference",
                "details": {"ref": "e9"},
            }

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        with self.assertRaises(StaleReferenceError) as context:
            phone.ui.click(ref="e9")
        self.assertEqual("stale_reference", context.exception.code)
        self.assertEqual({"ref": "e9"}, context.exception.details)
        self.assertEqual("e9", context.exception.response["details"]["ref"])
        raw = phone.ui.click(ref="e9", _raise_on_error=False)
        self.assertFalse(raw.ok)
        self.assertEqual("stale_reference", raw.error_code)

    def test_ambiguous_selector_exposes_candidates(self):
        def handler(op, tool, args):
            return {
                "ok": False,
                "error": "multiple",
                "errorCode": "ambiguous_selector",
                "candidates": [{"index": 0, "ref": "e1"}, {"index": 1, "ref": "e2"}],
            }

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        with self.assertRaises(AmbiguousSelectorError) as context:
            phone.ui.click(text="搜索")
        self.assertEqual(2, len(context.exception.candidates))

    def test_tools_discovery_and_capabilities(self):
        catalog = {
            "protocolVersion": "1.0",
            "tools": [
                {
                    "name": "ui.click",
                    "category": "ui",
                    "summary": "Click",
                    "description": "Click a node",
                    "params": {"type": "object", "properties": {"ref": {"type": "string"}}},
                    "defaults": {},
                    "backends": ["accessibility"],
                    "timeoutMs": 8000,
                    "mutating": True,
                    "cancellable": False,
                    "idempotent": False,
                    "lane": "ui",
                    "tags": [],
                }
            ],
        }

        def handler(op, tool, args):
            if op == "tools":
                return {"ok": True, "tools": ["ui.click"], "toolCount": 1, "catalog": catalog}
            if op == "ping":
                return {"ok": True, "protocolVersion": "1.0"}
            raise AssertionError((op, tool))

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        tools = phone.list_tools()
        self.assertEqual(1, len(tools))
        self.assertEqual("ui.click", tools[0].name)
        self.assertTrue(tools[0].mutating)
        self.assertEqual(["ui.click"], phone.tool_names())
        self.assertTrue(phone.ping().ok)

    def test_download_file_chunked(self):
        content = b"hello world from bridge"
        digest = hashlib.sha256(content).hexdigest()
        calls = []

        def handler(op, tool, args):
            calls.append((tool, args))
            offset = int(args.get("offset", 0))
            length = int(args.get("length", 8))
            chunk = content[offset : offset + length]
            return {
                "ok": True,
                "path": "files/demo.bin",
                "offset": offset,
                "nextOffset": offset + len(chunk),
                "size": len(content),
                "eof": offset + len(chunk) >= len(content),
                "sha256": digest,
                "content64": base64.b64encode(chunk).decode("ascii"),
            }

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        with tempfile.TemporaryDirectory() as tmp:
            target = os.path.join(tmp, "demo.bin")
            result = phone.download_file("files/demo.bin", target, chunk_size=8)
            with open(target, "rb") as handle:
                self.assertEqual(content, handle.read())
            self.assertEqual(digest, result["sha256"])
            self.assertGreaterEqual(len(calls), 3)
            self.assertEqual("file.read_chunk", calls[0][0])
            self.assertEqual("0", calls[0][1]["offset"])

    def test_upload_file_chunked(self):
        payload = b"A" * 30000
        calls = []

        def handler(op, tool, args):
            calls.append((tool, args))
            if tool == "file.write_begin":
                return {"ok": True, "handle": "h-1", "size": args["size"]}
            if tool == "file.write_chunk":
                decoded = base64.b64decode(args["content64"])
                self.assertLessEqual(len(decoded), 32768)
                return {"ok": True, "handle": "h-1", "nextOffset": int(args.get("offset", 0)) + len(decoded)}
            if tool == "file.write_commit":
                return {"ok": True, "path": args.get("path", "x"), "sha256": args["sha256"], "size": len(payload)}
            return {"ok": True}

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        with tempfile.TemporaryDirectory() as tmp:
            source = os.path.join(tmp, "src.bin")
            with open(source, "wb") as handle:
                handle.write(payload)
            result = phone.upload_file("files/upload.bin", source, overwrite=True)
            self.assertTrue(result.ok)
            self.assertEqual(["file.write_begin", "file.write_chunk", "file.write_chunk", "file.write_commit"], [c[0] for c in calls])
            chunks = b"".join(
                base64.b64decode(c[1]["content64"])
                for c in calls
                if c[0] == "file.write_chunk"
            )
            self.assertEqual(payload, chunks)
            self.assertEqual("true", calls[0][1]["overwrite"])
            self.assertEqual(hashlib.sha256(payload).hexdigest(), calls[0][1]["sha256"])

    def test_batch_and_event_subscription(self):
        calls = []

        def handler(op, tool, args):
            calls.append((tool, args))
            if tool == "tools.batch":
                return {"ok": True, "results": [{"index": 0, "ok": True}]}
            if tool == "event.subscribe":
                return {"ok": True, "subscriptionId": "sub-1"}
            if tool == "event.poll":
                return {"ok": True, "events": [{"seq": 1, "type": "text_changed"}], "count": 1, "nextSeq": 1}
            if tool == "event.unsubscribe":
                return {"ok": True, "unsubscribed": True}
            return {"ok": True}

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        batch_result = phone.batch([("ui.click", {"ref": "e1"}), {"tool": "ui.exists", "args": {"text": "OK"}}])
        self.assertTrue(batch_result.ok)
        batch_args = json.loads(calls[0][1]["calls"])
        self.assertEqual("ui.click", batch_args[0]["tool"])
        self.assertEqual("e1", batch_args[0]["args"]["ref"])
        self.assertEqual("OK", batch_args[1]["args"]["text"])

        with phone.subscribe_events("text", package="com.example.app", poll_wait_ms=10) as subscription:
            result = subscription.poll(wait_ms=0)
            self.assertTrue(result.ok)
            self.assertEqual(1, result.count)
            self.assertEqual("text_changed", result.events[0].type)
        self.assertEqual("event.unsubscribe", calls[-1][0])
        self.assertEqual("sub-1", calls[-1][1]["subscriptionId"])

    def test_workflow_run_and_wait(self):
        statuses = [
            {"ok": True, "runId": "run-1", "status": "running", "results": []},
            {"ok": True, "runId": "run-1", "status": "completed", "results": [{"ok": True}]},
        ]

        def handler(op, tool, args):
            if tool == "workflow.run":
                return {"ok": True, "runId": "run-1", "status": "running"}
            if tool == "workflow.status":
                return statuses.pop(0)
            return {"ok": True}

        phone = AndroidBridge(runner=FakeAdbRunner(handler))
        started = phone.run_workflow(workflow_id="demo")
        self.assertEqual("run-1", started.run_id if hasattr(started, "run_id") else started.get("runId"))
        final = phone.wait_workflow("run-1", timeout=5, poll_interval=0.01)
        self.assertEqual("completed", final.status)

    def test_transport_no_data_error(self):
        def runner(argv, timeout):
            return CommandResult(1, "no result", "permission denied")

        transport = AdbBroadcastTransport(runner=runner)
        with self.assertRaises(BridgeTransportError):
            transport.request("ping")

    def test_local_server_transport_round_trip(self):
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        port = server.getsockname()[1]
        received: List[Dict[str, Any]] = []
        errors: List[Exception] = []

        def serve():
            try:
                client, _ = server.accept()
                with client:
                    data = b""
                    while not data.endswith(b"\n"):
                        chunk = client.recv(4096)
                        if not chunk:
                            break
                        data += chunk
                    request = json.loads(data.decode("utf-8"))
                    received.append(request)
                    client.sendall((json.dumps({"ok": True, "value": "pong"}) + "\n").encode("utf-8"))
            except Exception as exc:  # pragma: no cover
                errors.append(exc)

        thread = threading.Thread(target=serve, daemon=True)
        thread.start()
        transport = LocalServerTransport(port, "secret-token")
        response = transport.request("tool", tool="ui.dump", args={"mode": "compact"})
        transport.close()
        thread.join(2)
        server.close()
        self.assertEqual("pong", response["value"])
        self.assertEqual("secret-token", received[0]["token"])
        self.assertEqual("ui.dump", received[0]["tool"])
        self.assertEqual({"mode": "compact"}, received[0]["args"])
        self.assertEqual([], errors)


if __name__ == "__main__":
    unittest.main()
