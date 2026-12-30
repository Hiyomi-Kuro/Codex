import { execFile } from "node:child_process";
import net from "node:net";
import { randomBytes } from "node:crypto";
import { BridgeTransportError } from "./errors.js";

export const BROADCAST_ACTION = "com.kaori.codex.CODEX_BRIDGE";

export class CommandResult {
  constructor(
    readonly returncode: number,
    readonly stdout: string,
    readonly stderr: string,
  ) {}
}

export type CommandRunner = (argv: string[], timeoutSec: number) => Promise<CommandResult>;

function defaultRunner(argv: string[], timeoutSec: number): Promise<CommandResult> {
  return new Promise((resolve, reject) => {
    execFile(
      argv[0],
      argv.slice(1),
      { timeout: Math.max(1, timeoutSec) * 1000, maxBuffer: 16 * 1024 * 1024 },
      (error: any, stdout: string | Buffer, stderr: string | Buffer) => {
        const out = stdout ? stdout.toString() : "";
        const errText = stderr ? stderr.toString() : "";
        if (error) {
          if (error.code === "ENOENT") {
            reject(new BridgeTransportError(`adb executable not found: ${argv[0]}`));
            return;
          }
          if (error.killed) {
            reject(new BridgeTransportError(`adb command timed out after ${timeoutSec}s`, { stdout: out, stderr: errText }));
            return;
          }
          if (typeof error.code === "number") {
            resolve(new CommandResult(error.code, out, errText));
            return;
          }
          reject(new BridgeTransportError(`adb command failed: ${error.message}`, { stdout: out, stderr: errText }));
          return;
        }
        resolve(new CommandResult(0, out, errText));
      },
    );
  });
}

export interface RequestOptions {
  tool?: string;
  args?: Record<string, string>;
  requestId?: string;
  timeoutSec?: number;
}

export interface Transport {
  request(op: string, options?: RequestOptions): Promise<Record<string, any>>;
  close(): void | Promise<void>;
}

export interface AdbBroadcastTransportOptions {
  adbPath?: string;
  serial?: string;
  adbArgs?: string[];
  runner?: CommandRunner;
  timeoutSec?: number;
  requestTimeoutMs?: number;
}

export class AdbBroadcastTransport implements Transport {
  readonly adbPath: string;
  readonly serial?: string;
  readonly adbArgs: string[];
  readonly runner: CommandRunner;
  readonly timeoutSec: number;
  readonly requestTimeoutMs?: number;

  constructor(options: AdbBroadcastTransportOptions = {}) {
    this.adbPath = options.adbPath ?? "adb";
    this.serial = options.serial;
    this.adbArgs = [...(options.adbArgs ?? [])];
    this.runner = options.runner ?? defaultRunner;
    this.timeoutSec = options.timeoutSec ?? 65;
    this.requestTimeoutMs = options.requestTimeoutMs;
  }

  buildCommand(op: string, options: RequestOptions = {}): string[] {
    const requestId = options.requestId ?? `ts-${randomBytes(10).toString("hex")}`;
    const command: string[] = [this.adbPath];
    if (this.serial) command.push("-s", this.serial);
    command.push(...this.adbArgs, "shell", "am", "broadcast", "-a", BROADCAST_ACTION, "--es", "op", op, "--es", "requestId", requestId);
    if (options.tool) command.push("--es", "tool", options.tool);
    if (options.args && Object.keys(options.args).length > 0) {
      const encoded = Buffer.from(JSON.stringify(options.args), "utf8").toString("base64");
      command.push("--es", "argsJson64", encoded);
    }
    if (this.requestTimeoutMs) command.push("--es", "timeoutMs", String(this.requestTimeoutMs));
    return command;
  }

  async request(op: string, options: RequestOptions = {}): Promise<Record<string, any>> {
    const command = this.buildCommand(op, options);
    const result = await this.runner(command, options.timeoutSec ?? this.timeoutSec);
    const output = `${result.stdout}\n${result.stderr}`.trim();
    const match = /data="([^"]*)"/.exec(output) ?? /data=([^\s,]+)/.exec(output);
    if (!match) {
      throw new BridgeTransportError(
        "am broadcast produced no result data; check DUMP permission, receiver package and adb connection",
        { stdout: result.stdout, stderr: result.stderr, returncode: result.returncode },
      );
    }
    try {
      const decoded = Buffer.from(match[1], "base64").toString("utf8");
      const payload = JSON.parse(decoded);
      if (payload === null || typeof payload !== "object" || Array.isArray(payload)) {
        throw new Error("Bridge returned a non-object response");
      }
      return payload;
    } catch (error: any) {
      throw new BridgeTransportError(`Unable to decode bridge result data: ${error?.message ?? error}`, {
        stdout: result.stdout,
        stderr: result.stderr,
        returncode: result.returncode,
      });
    }
  }

  close(): void {
    // No persistent resources.
  }
}

export interface LocalServerTransportOptions {
  host?: string;
  timeoutSec?: number;
}

export class LocalServerTransport implements Transport {
  private socket: net.Socket | null = null;
  private buffer = "";
  private pending: Array<{ resolve: (value: string) => void; reject: (error: Error) => void }> = [];

  constructor(
    readonly port: number,
    readonly token: string,
    readonly options: LocalServerTransportOptions = {},
  ) {}

  private connect(): Promise<net.Socket> {
    if (this.socket && !this.socket.destroyed) return Promise.resolve(this.socket);
    const host = this.options.host ?? "127.0.0.1";
    return new Promise((resolve, reject) => {
      const socket = net.createConnection({ host, port: this.port });
      const onError = (error: Error) => {
        socket.destroy();
        reject(new BridgeTransportError(`Unable to connect to loopback bridge ${host}:${this.port}: ${error.message}`));
      };
      socket.once("error", onError);
      socket.once("connect", () => {
        socket.off("error", onError);
        socket.on("data", (chunk) => this.onData(chunk.toString("utf8")));
        socket.on("error", (error) => this.failPending(new BridgeTransportError(`Loopback bridge socket error: ${error.message}`)));
        socket.on("close", () => {
          this.socket = null;
          this.failPending(new BridgeTransportError("Loopback bridge closed the connection"));
        });
        this.socket = socket;
        resolve(socket);
      });
    });
  }

  private onData(chunk: string): void {
    this.buffer += chunk;
    let index = this.buffer.indexOf("\n");
    while (index >= 0) {
      const line = this.buffer.slice(0, index);
      this.buffer = this.buffer.slice(index + 1);
      const waiter = this.pending.shift();
      if (waiter) waiter.resolve(line);
      index = this.buffer.indexOf("\n");
    }
  }

  private failPending(error: Error): void {
    const waiters = this.pending;
    this.pending = [];
    waiters.forEach((waiter) => waiter.reject(error));
  }

  async request(op: string, options: RequestOptions = {}): Promise<Record<string, any>> {
    const socket = await this.connect();
    const timeoutMs = Math.max(1, options.timeoutSec ?? this.options.timeoutSec ?? 65) * 1000;
    const payload: Record<string, any> = {
      token: this.token,
      requestId: options.requestId ?? `ts-${randomBytes(10).toString("hex")}`,
    };
    if (op === "tools" || op === "ping") payload.op = op;
    else {
      payload.tool = options.tool;
      payload.args = options.args ?? {};
    }
    const responseLine = await new Promise<string>((resolve, reject) => {
      let waiter!: { resolve: (value: string) => void; reject: (error: Error) => void };
      const timer = setTimeout(() => {
        const index = this.pending.indexOf(waiter);
        if (index >= 0) this.pending.splice(index, 1);
        reject(new BridgeTransportError(`Loopback bridge request timed out after ${timeoutMs}ms`));
      }, timeoutMs);
      waiter = {
        resolve: (line) => {
          clearTimeout(timer);
          resolve(line);
        },
        reject: (error) => {
          clearTimeout(timer);
          reject(error);
        },
      };
      this.pending.push(waiter);
      socket.write(JSON.stringify(payload) + "\n", (error) => {
        if (error) this.failPending(new BridgeTransportError(`Loopback write failed: ${error.message}`));
      });
    });
    try {
      return JSON.parse(responseLine);
    } catch (error: any) {
      throw new BridgeTransportError(`Invalid loopback bridge JSON: ${error?.message ?? error}`);
    }
  }

  close(): void {
    if (this.socket) {
      this.socket.destroy();
      this.socket = null;
    }
    this.failPending(new BridgeTransportError("Loopback transport closed"));
  }
}
