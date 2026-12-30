# Workflows

The local workflow engine executes declarative JSON or YAML using the normal registered tools (no LLM, no network). Definitions are validated against the catalog and stored in app-private `codex-workflows/`.

## Definition Shape

```yaml
name: open-settings
description: optional
version: 1
variables:
  target: 蓝牙
steps:
  - launch:
      package: com.android.settings
  - wait:
      text: ${target}
      timeoutMs: 5000
  - click:
      text: ${target}
  - assert:
      exists:
        text: 设备名称
  - screenshot:
      name: result
```

YAML support covers block mappings/lists, flow `[a, b]`/`{k: v}`, quoted strings, comments, booleans/numbers/null and `|`/`>` block scalars. JSON is accepted too (`format=json` or auto-detected). `workflow.validate` returns `{valid, errors, warnings, normalized}` without saving.

## Step Forms

- **Tool step (explicit):**
  ```yaml
  - tool: ui.click
    id: open-bluetooth          # optional, referenced via ${steps.open-bluetooth.response...}
    args: {text: 蓝牙}
    save: clickResult           # stores full response under ${clickResult...}
    timeoutMs: 5000
    retries: 2                  # only read-only idempotent tools!
    retryDelayMs: 200
    onError: continue           # stop (default) | continue | break
    when:
      variable: ready
      op: equals
      value: true
  ```
- **Single-action shorthand:** `launch`, `stop_app`, `open_url`, `click`, `long_press`, `input`/`input_text`/`type`, `wait`, `exists`, `find`, `screenshot`, `observe`, `swipe`, `scroll`, `press_key`, `back`, `home`, `recents`, `notifications`, `quick_settings`, `lock_screen`, `read_file`, `write_file` or any dotted tool name (`ui.find_all`, `file.list`, ...). Scalar shorthand maps to a natural parameter (`launch: com.pkg` → `package`, `click: 文本` → `text`, `wait: 文本` → `text`, `press_key: enter` → `key`).
- **Conditions:** `if: <condition>` with `then: [...]` and optional `else: [...]`; any step may also have `when: <condition>`.
- **Loops:** `repeat: {count: N, steps: [...]}` (0..100, runtime-enforced) and `forEach: {items: [...], item: name, steps: [...]}` (≤100 items). `${iteration}` (1-based), `${itemIndex}` (0-based) and the item variable are available inside the loop.
- **Variables:** `set: {name: greeting, value: "hello ${name}"}`. Refer via `${name}` or `${nested.path}`; exact `${value}` preserves JSON types, embedded interpolation stringifies. `${steps.<stepId>.response.<field>}` reads saved step output. Missing variables fail with `invalid_argument` rather than empty silently.
- **Assertions:**
  ```yaml
  - assert:
      exists: {text: 设备名称}
      # or notExists / variable+op+value / equals:[a,b] / notEquals / contains / matches / truthy
  ```
- **Control:** `break: true`, `continue: true`, `noop: true`, `sleep: 500` (only inside loops for break/continue; max 60 s).
- **Sub-workflows:** invoke `workflow.run` via a tool step with `args: {id: child-id, wait: true, waitMs: 20000}`; the child uses normal tool lanes and returns its status.
- **Screenshot shorthand `name`:** `screenshot: {name: result}` sets `save: result` and strips `name` from args, so `${result.path}` / `${result.sha256}` reference the saved file.

## Conditions

```yaml
when:
  and:
    - exists: {text: 蓝牙}
    - not: {exists: {text: 登录}}
    - variable: count
      op: greaterThan
      value: 0
```
Supported condition keys: `and`/`all`, `or`/`any`, `not`, `exists`, `notExists`, `variable` (`op`: equals, notEquals, contains, matches, greaterThan/lessThan/greaterOrEqual/lessOrEqual, truthy, exists), `equals`/`notEquals`/`contains`/`matches` `[left, right]`, `truthy`, and selector shorthands (`{text: ...}` behaves as exists). `exists` calls `ui.exists` through the normal tool layer.

## Execution, Limits and Status

- `workflow.run` returns immediately with `runId` (unless `wait=true` with `waitMs`). `workflow.status` returns `status`, `variables`, `results`, `steps`, `executedSteps`, `currentStep`, `error`, `errorCode`, `startedAt/finishedAt`. `includeResults=false` omits results/steps.
- Limits: 1000 executed steps, 100 loop iterations, 300 s max duration (`maxDurationMs` 100..300000), 200 static steps/8 nesting levels in validation, 1000 retained results.
- `workflow.pause` cooperatively pauses between steps (a running tool finishes or times out); `workflow.resume` continues; `workflow.cancel` sets the flag and cancels the active step future. Status reports actual state only.
- Automatic `retries` are rejected for mutating or non-idempotent tools; only read-only idempotent tools may use them. Use explicit loops for intentional repeated actions.
- Step `onError`: `stop` (default, run failed), `continue` (record failed result and continue), `break` (break enclosing loop/stop).
- Process death: running snapshots are persisted with `status=interrupted` on next query — the bridge does not claim to resume interrupted runs.
- Persistence/management: `workflow.create/list/get/update/delete/validate/import/export`. `import` reads a JSON/YAML file from app storage; `export` returns content and optionally writes a relative app-storage path.
- Scheduling: `workflow.schedule(workflowId, delayMs, intervalMs, count, scheduleId?, variables?)` runs in-process and returns status with `durability: process` and an explicit Android background/Doze limitation note. `workflow.unschedule` cancels future runs; schedules are lost on process death and are not guaranteed exact timing.
- Corruption/restart: definitions are written atomically (`.tmp` + rename) under `codex-workflows`.

## Examples

See `workflows/` and `skills/android-control/examples/workflow_open_settings.yaml`.
