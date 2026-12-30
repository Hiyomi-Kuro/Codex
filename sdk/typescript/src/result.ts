/** Attribute-friendly result wrapper with snake_case <-> camelCase key aliases. */

function toCamel(name: string): string {
  if (!name.includes("_")) return name;
  const parts = name.split("_");
  return parts[0] + parts.slice(1).map((p) => p.charAt(0).toUpperCase() + p.slice(1)).join("");
}

function lookup(data: Record<string, any>, name: string): { found: boolean; value: any } {
  if (Object.prototype.hasOwnProperty.call(data, name)) return { found: true, value: data[name] };
  const camel = toCamel(name);
  if (Object.prototype.hasOwnProperty.call(data, camel)) return { found: true, value: data[camel] };
  return { found: false, value: undefined };
}

export function wrap(value: any): any {
  if (value === null || value === undefined) return value;
  if (Array.isArray(value)) return value.map(wrap);
  if (typeof value === "object" && !(value instanceof BridgeResult)) return new BridgeResult(value);
  return value;
}

export class BridgeResult {
  readonly data: Record<string, any>;
  [key: string]: any;

  constructor(payload: Record<string, any> = {}) {
    this.data = { ...payload };
    return new Proxy(this, {
      get(target, property, receiver) {
        if (typeof property === "symbol") return Reflect.get(target, property, receiver);
        if (property in target) return Reflect.get(target, property, receiver);
        const result = lookup(target.data, property);
        return result.found ? wrap(result.value) : undefined;
      },
      has(target, property) {
        if (property in target) return true;
        if (typeof property !== "string") return false;
        return lookup(target.data, property).found;
      },
      ownKeys(target) {
        return Array.from(new Set([...Reflect.ownKeys(target), ...Object.keys(target.data)]));
      },
      getOwnPropertyDescriptor(target, property) {
        if (typeof property === "string" && Object.prototype.hasOwnProperty.call(target.data, property)) {
          return { configurable: true, enumerable: true, writable: false, value: wrap(target.data[property]) };
        }
        return Reflect.getOwnPropertyDescriptor(target, property);
      },
    });
  }

  get ok(): boolean {
    if (Object.prototype.hasOwnProperty.call(this.data, "ok")) return Boolean(this.data.ok);
    return Object.keys(this.data).length > 0;
  }

  get(key: string, fallback?: any): any {
    const result = lookup(this.data, key);
    return result.found ? wrap(result.value) : fallback;
  }

  has(key: string): boolean {
    return lookup(this.data, key).found;
  }

  keys(): string[] {
    return Object.keys(this.data);
  }

  toJSON(): Record<string, any> {
    return JSON.parse(JSON.stringify(this.data));
  }

  toString(): string {
    return JSON.stringify(this.data, null, 2);
  }
}

export interface ToolInfo {
  name: string;
  category: string;
  summary: string;
  description: string;
  params: Record<string, any>;
  defaults: Record<string, any>;
  backends: string[];
  minSdk: number | null;
  timeoutMs: number;
  mutating: boolean;
  cancellable: boolean;
  idempotent: boolean;
  lane: string;
  tags: string[];
}
