import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import crypto from "node:crypto";
import {
  AdbBroadcastTransport,
  AndroidBridge,
  BridgeTransportError,
  CommandResult,
  StaleReferenceError,
} from "../src/index.js";

function encodeResult(payload: Record<string, any>): string {
  const encoded = Buffer.from(JSON.stringify(payload), "utf8").toString("base64");
  return `Broadcast completed: result=0, data="${encoded}"\n`;
}

function fakeRunner(handler: (op: string | undefined, tool: string | undefined, args: Record<string, string>) => Record<string, any>) {
  return async (argv: string[], _timeoutSec: number): Promise<CommandResult> => {
    let op: string | undefined;
    let tool: string | undefined;
    let args: Record<string, string> = {};
    for (let i = 0; i < argv.length; i++) {
      if (argv[i] === "--es" && i + 2 < argv.length) {
        const key = argv[i + 1];
        const value = argv[i + 2];
        if (key === "op") op = value;
        else if (key === "tool") tool = value;
        else if (key === "argsJson64") args = JSON.parse(Buffer.from(value, "base64").toString("utf8"));
        i += 2;
      }
    }
    return new CommandResult(0, encodeResult(handler(op, tool, args)), "");
  };
}

test("observe and click use element refs and camelCase arguments", async () => {
  const seen: Array<{ tool?: string; args: Record<string, string> }> = [];
  const bridge = new AndroidBridge({
    serial: "127.0.0.1:5555",
    runner: fakeRunner((_op, tool, args) => {
      seen.push({ tool, args });
      if (tool === "ui.observe") return { ok: true, frameId: "frame-7", fingerprint: "fp" };
      if (tool === "ui.click") return { ok: true, executed: true, verified: true };
      throw new Error(`unexpected tool ${tool}`);
    }),
  });
  const screen = await bridge.call("ui.observe", { accessibility: true, compact: true });
  assert.equal(screen.frame_id, "frame-7");
  await bridge.call("ui.click", { ref: "e2", frame_id: screen.frame_id });
  assert.deepEqual(seen[1].args, { ref: "e2", frameId: "frame-7" });
});

test("structured errors map from errorCode", async () => {
  const bridge = new AndroidBridge({
    runner: fakeRunner(() => ({ ok: false, error: "stale", errorCode: "stale_reference" })),
  });
  await assert.rejects(
    () => bridge.call("ui.click", { ref: "e9" }),
    (error: unknown) => error instanceof StaleReferenceError && error.code === "stale_reference",
  );
  const raw = await bridge.callRaw("ui.click", { ref: "e9" });
  assert.equal(raw.ok, false);
  assert.equal(raw.error_code, "stale_reference");
});

test("chunked file download verifies sha256", async () => {
  const content = Buffer.from("hello world from typescript bridge");
  const digest = crypto.createHash("sha256").update(content).digest("hex");
  const bridge = new AndroidBridge({
    runner: fakeRunner((_op, tool, args) => {
      assert.equal(tool, "file.read_chunk");
      const offset = Number(args.offset ?? 0);
      const length = Number(args.length ?? 8);
      const chunk = content.subarray(offset, offset + length);
      return {
        ok: true,
        offset,
        nextOffset: offset + chunk.length,
        size: content.length,
        eof: offset + chunk.length >= content.length,
        sha256: digest,
        content64: chunk.toString("base64"),
      };
    }),
  });
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "codex-ts-"));
  const target = path.join(dir, "demo.bin");
  const result = await bridge.downloadFile("files/demo.bin", target, 8);
  assert.deepEqual(fs.readFileSync(target), content);
  assert.equal(result.sha256, digest);
  fs.rmSync(dir, { recursive: true, force: true });
});

test("transport without result data raises BridgeTransportError", async () => {
  const transport = new AdbBroadcastTransport({
    runner: async () => new CommandResult(1, "no data", "permission denied"),
  });
  await assert.rejects(() => transport.request("ping"), (error: unknown) => error instanceof BridgeTransportError);
});
