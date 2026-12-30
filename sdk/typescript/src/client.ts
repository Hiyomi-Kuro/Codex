import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { BridgeResult, ToolInfo, wrap } from "./result.js";
import { errorForCode, WorkflowError, BridgeTimeoutError } from "./errors.js";
import {
  AdbBroadcastTransport,
  CommandRunner,
  LocalServerTransport,
  Transport,
} from "./transport.js";

function toCamel(name: string): string {
  if (!name.includes("_")) return name;
  const parts = name.split("_");
  return parts[0] + parts.slice(1).map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join("");
}

export function serializeArg(value: any): string | undefined {
  if (value === null || value === undefined) return undefined;
  if (typeof value === "boolean") return value ? "true" : "false";
  if (typeof value === "string") return value;
  if (typeof value === "number") return String(value);
  if (Buffer.isBuffer(value) || value instanceof Uint8Array) return Buffer.from(value).toString("base64");
  if (typeof value === "object") return JSON.stringify(value);
  return String(value);
}

export function normalizeArgs(args: Record<string, any>): Record<string, string> {
  const result: Record<string, string> = {};
  for (const [key, value] of Object.entries(args)) {
    const serialized = serializeArg(value);
    if (serialized !== undefined) result[toCamel(key)] = serialized;
  }
  return result;
}

export interface AndroidBridgeOptions {
  transport?: Transport;
  adbPath?: string;
  serial?: string;
  adbArgs?: string[];
  runner?: CommandRunner;
  timeoutSec?: number;
  requestTimeoutMs?: number;
  localPort?: number;
  localToken?: string;
  localHost?: string;
}

export interface CallOptions {
  requestId?: string;
  raiseOnError?: boolean;
  timeoutSec?: number;
}

export class EventSubscription {
  closed = false;
  private lastSeq?: number;

  constructor(
    readonly bridge: AndroidBridge,
    readonly subscriptionId: string,
    readonly defaultWaitMs = 1000,
    readonly maxEvents = 100,
  ) {}

  async poll(waitMs?: number, maxEvents?: number, sinceSeq?: number): Promise<BridgeResult> {
    const args: Record<string, any> = {
      subscriptionId: this.subscriptionId,
      waitMs: waitMs ?? this.defaultWaitMs,
      maxEvents: maxEvents ?? this.maxEvents,
    };
    if (sinceSeq !== undefined) args.sinceSeq = sinceSeq;
    else if (this.lastSeq !== undefined) args.sinceSeq = this.lastSeq;
    const result = await this.bridge.call("event.poll", args);
    if (result.ok && result.count) {
      this.lastSeq = Number(result.get("nextSeq") ?? this.lastSeq ?? 0);
    }
    return result;
  }

  async *events(): AsyncGenerator<BridgeResult, void, unknown> {
    while (!this.closed) {
      const result = await this.poll();
      if (!result.ok) break;
      const events: BridgeResult[] = result.events ?? [];
      if (events.length === 0) continue;
      for (const event of events) yield event;
    }
  }

  async close(): Promise<void> {
    if (this.closed) return;
    this.closed = true;
    try {
      await this.bridge.call("event.unsubscribe", { subscriptionId: this.subscriptionId }, { raiseOnError: false });
    } catch {
      // ignore close errors
    }
  }
}

export class AndroidBridge {
  readonly timeoutSec: number;
  private readonly transport: Transport;
  [namespace: string]: any;

  constructor(options: AndroidBridgeOptions = {}) {
    this.timeoutSec = options.timeoutSec ?? 65;
    if (options.transport) {
      this.transport = options.transport;
    } else if (options.localPort !== undefined && options.localToken !== undefined) {
      this.transport = new LocalServerTransport(options.localPort, options.localToken, {
        host: options.localHost,
        timeoutSec: this.timeoutSec,
      });
    } else {
      this.transport = new AdbBroadcastTransport({
        adbPath: options.adbPath,
        serial: options.serial,
        adbArgs: options.adbArgs,
        runner: options.runner,
        timeoutSec: this.timeoutSec,
        requestTimeoutMs: options.requestTimeoutMs,
      });
    }
    return new Proxy(this, {
      get(target, property, receiver) {
        if (typeof property !== "string") return Reflect.get(target, property, receiver);
        if (property in target) return Reflect.get(target, property, receiver);
        if (property.startsWith("_")) return undefined;
        return createNamespace(target, property);
      },
    });
  }

  async request(tool: string, args: Record<string, any> = {}, options: CallOptions = {}): Promise<BridgeResult> {
    const payload = await this.transport.request("tool", {
      tool,
      args: normalizeArgs(args),
      requestId: options.requestId,
      timeoutSec: options.timeoutSec ?? this.timeoutSec,
    });
    const result = new BridgeResult(payload);
    if ((options.raiseOnError ?? true) && !result.get("ok", false)) {
      const code = String(result.get("errorCode") ?? "internal_error");
      const message = String(result.get("error") ?? `${tool} failed`);
      throw errorForCode(code, message, result.toJSON());
    }
    return result;
  }

  async call(tool: string, args: Record<string, any> = {}, options: CallOptions = {}): Promise<BridgeResult> {
    return this.request(tool, args, options);
  }

  async callRaw(tool: string, args: Record<string, any> = {}, options: CallOptions = {}): Promise<BridgeResult> {
    return this.request(tool, args, { ...options, raiseOnError: false });
  }

  async close(): Promise<void> {
    await this.transport.close();
  }

  async ping(): Promise<BridgeResult> {
    return new BridgeResult(await this.transport.request("ping", { timeoutSec: this.timeoutSec }));
  }

  async toolsCatalogResponse(): Promise<BridgeResult> {
    return new BridgeResult(await this.transport.request("tools", { timeoutSec: this.timeoutSec }));
  }

  async listTools(category?: string): Promise<ToolInfo[]> {
    const payload = await this.toolsCatalogResponse();
    const catalog = payload.get("catalog") ?? {};
    const tools: any[] = catalog.tools ?? [];
    const result = tools.map((raw) => {
      const info = wrap(raw) as any;
      return {
        name: String(info.name ?? ""),
        category: String(info.category ?? ""),
        summary: String(info.summary ?? ""),
        description: String(info.description ?? ""),
        params: info.params ?? {},
        defaults: info.defaults ?? {},
        backends: info.backends ?? [],
        minSdk: info.minSdk ?? null,
        timeoutMs: Number(info.timeoutMs ?? 0),
        mutating: Boolean(info.mutating),
        cancellable: Boolean(info.cancellable),
        idempotent: Boolean(info.idempotent),
        lane: String(info.lane ?? ""),
        tags: info.tags ?? [],
      } as ToolInfo;
    });
    return category ? result.filter((item) => item.category === category) : result;
  }

  async toolNames(): Promise<string[]> {
    const payload = await this.toolsCatalogResponse();
    return (payload.get("tools") ?? []) as string[];
  }

  async capabilities(): Promise<BridgeResult> {
    return this.call("bridge.capabilities", {});
  }

  async health(): Promise<BridgeResult> {
    return this.call("bridge.health", {});
  }

  async stats(): Promise<BridgeResult> {
    return this.call("bridge.stats", {});
  }

  async cancelRequest(requestId: string): Promise<BridgeResult> {
    return this.call("bridge.cancel", { requestId });
  }

  async batch(calls: Array<{ tool: string; args?: Record<string, any> } | [string, Record<string, any>?]>, continueOnError = false): Promise<BridgeResult> {
    const normalized = calls.map((item) => {
      const tool = Array.isArray(item) ? item[0] : item.tool;
      const args = (Array.isArray(item) ? item[1] : item.args) ?? {};
      return { tool, args: normalizeArgs(args) };
    });
    return this.call("tools.batch", { calls: normalized, continueOnError });
  }

  async subscribeEvents(types: string | string[] = "all", options: Record<string, any> = {}): Promise<EventSubscription> {
    const pollWaitMs = Number(options.pollWaitMs ?? 1000);
    const maxPollEvents = Number(options.maxPollEvents ?? 100);
    delete options.pollWaitMs;
    delete options.maxPollEvents;
    const typeText = Array.isArray(types) ? types.join(",") : types;
    const result = await this.call("event.subscribe", { ...options, types: typeText });
    return new EventSubscription(this, String(result.get("subscriptionId")), pollWaitMs, maxPollEvents);
  }

  async runWorkflow(
    workflowId?: string,
    definition?: string,
    variables?: Record<string, any>,
    options: Record<string, any> = {},
  ): Promise<BridgeResult> {
    const args: Record<string, any> = {
      wait: options.wait ?? false,
      waitMs: options.waitMs ?? 0,
    };
    if (workflowId !== undefined) args.id = workflowId;
    if (definition !== undefined) args.definition = definition;
    if (variables !== undefined) args.variables = variables;
    if (options.maxDurationMs !== undefined) args.maxDurationMs = options.maxDurationMs;
    return this.call("workflow.run", args, { requestId: options.requestId });
  }

  async waitWorkflow(
    runId: string,
    options: { timeoutSec?: number; pollIntervalMs?: number; includeResults?: boolean; raiseOnFailure?: boolean } = {},
  ): Promise<BridgeResult> {
    const timeoutSec = options.timeoutSec ?? 120;
    const pollIntervalMs = options.pollIntervalMs ?? 250;
    const deadline = Date.now() + timeoutSec * 1000;
    while (true) {
      const remainingMs = Math.max(0, Math.min(2000, deadline - Date.now()));
      const result = await this.call("workflow.status", {
        runId,
        includeResults: options.includeResults ?? true,
        waitMs: remainingMs,
      });
      const status = String(result.get("status") ?? "");
      if (!["queued", "running", "paused"].includes(status)) {
        if (options.raiseOnFailure && ["failed", "timeout", "cancelled"].includes(status)) {
          throw new WorkflowError(
            String(result.get("error") ?? `Workflow ${status}`),
            String(result.get("errorCode") ?? "workflow_error"),
            result.toJSON(),
          );
        }
        return result;
      }
      if (Date.now() >= deadline) {
        throw new BridgeTimeoutError(`Workflow ${runId} did not finish within ${timeoutSec}s`, "timeout");
      }
      await new Promise((resolve) => setTimeout(resolve, pollIntervalMs));
    }
  }

  async downloadFile(remotePath: string, destination: string, chunkSize = 32768): Promise<{ path: string; size: number; sha256: string | null }> {
    let offset = 0;
    let size = 0;
    let expectedSha: string | null = null;
    const hash = crypto.createHash("sha256");
    fs.mkdirSync(path.dirname(path.resolve(destination)), { recursive: true });
    const temporary = `${destination}.part`;
    let fd: number | null = null;
    try {
      fd = fs.openSync(temporary, "w");
      while (true) {
        const result = await this.call("file.read_chunk", { path: remotePath, offset, length: chunkSize });
        const raw = Buffer.from(String(result.get("content64") ?? ""), "base64");
        fs.writeSync(fd, raw);
        hash.update(raw);
        offset = Number(result.nextOffset);
        size = Number(result.size ?? raw.length);
        expectedSha = result.get("sha256") ?? null;
        if (result.eof) break;
      }
      fs.closeSync(fd);
      fd = null;
      const actualSha = hash.digest("hex");
      if (expectedSha && actualSha.toLowerCase() !== expectedSha.toLowerCase()) {
        throw errorForCode("io_error", "Downloaded file SHA-256 mismatch");
      }
      fs.renameSync(temporary, destination);
      return { path: destination, size: size || fs.statSync(destination).size, sha256: expectedSha ?? actualSha };
    } catch (error) {
      if (fd !== null) {
        try { fs.closeSync(fd); } catch { /* ignore */ }
      }
      try { if (fs.existsSync(temporary)) fs.unlinkSync(temporary); } catch { /* ignore */ }
      throw error;
    }
  }

  async uploadFile(remotePath: string, source: string, overwrite = false, chunkSize = 24000): Promise<BridgeResult> {
    const totalSize = fs.statSync(source).size;
    const hash = crypto.createHash("sha256");
    {
      const fd = fs.openSync(source, "r");
      try {
        const buffer = Buffer.alloc(65536);
        while (true) {
          const read = fs.readSync(fd, buffer, 0, buffer.length, null);
          if (read <= 0) break;
          hash.update(buffer.subarray(0, read));
        }
      } finally {
        fs.closeSync(fd);
      }
    }
    const sha256 = hash.digest("hex");
    const begin = await this.call("file.write_begin", { path: remotePath, size: totalSize, overwrite, sha256 });
    const handle = String(begin.get("handle"));
    let offset = 0;
    try {
      const fd = fs.openSync(source, "r");
      try {
        const buffer = Buffer.alloc(chunkSize);
        while (true) {
          const read = fs.readSync(fd, buffer, 0, chunkSize, null);
          if (read <= 0) break;
          const chunk = buffer.subarray(0, read);
          await this.call("file.write_chunk", {
            handle,
            content64: chunk.toString("base64"),
            offset,
          });
          offset += read;
        }
      } finally {
        fs.closeSync(fd);
      }
      if (offset !== totalSize) {
        throw errorForCode("io_error", "Source file changed while uploading");
      }
      return await this.call("file.write_commit", { handle, sha256 });
    } catch (error) {
      await this.callRaw("file.write_cancel", { handle });
      throw error;
    }
  }

  async downloadMedia(result: BridgeResult | Record<string, any>, destination: string, pathKey = "path"): Promise<{ path: string; size: number; sha256: string | null }> {
    const data = result instanceof BridgeResult ? result.toJSON() : result;
    let mediaPath = data[pathKey];
    if (!mediaPath) {
      const nested = data.annotations ?? data.screenshot;
      if (nested && typeof nested === "object") mediaPath = nested.path;
    }
    if (!mediaPath) throw new Error("Result does not contain a media file path");
    return this.downloadFile(String(mediaPath), destination);
  }

  async saveScreenshot(result: BridgeResult | Record<string, any>, destination: string, annotated = false): Promise<{ path: string; size: number; sha256: string | null }> {
    const data = result instanceof BridgeResult ? result.toJSON() : result;
    const nested = data[annotated ? "annotations" : "screenshot"];
    if (nested && typeof nested === "object" && nested.path) return this.downloadFile(String(nested.path), destination);
    return this.downloadMedia(data, destination);
  }
}

function createNamespace(bridge: AndroidBridge, prefix: string): any {
  return new Proxy(
    {},
    {
      get(_target, property) {
        if (typeof property !== "string") return undefined;
        const toolName = `${prefix}.${property}`;
        return (args: Record<string, any> = {}, options: CallOptions = {}) => bridge.call(toolName, args, options);
      },
    },
  );
}
