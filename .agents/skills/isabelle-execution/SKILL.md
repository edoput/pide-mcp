---
name: isabelle-execution
description: Run, build, test, or diagnose Isabelle MCP through its project launcher and checkout-private state.
---

# Running Isabelle MCP

Use `tools/isabelle` for every Isabelle command. It discovers the containing
Git checkout, selects a named installation profile from `isabelle_settings.py`,
and prepares that checkout's `.isabelle-worktree` state before project commands.
Do not call the internal state module or construct Flatpak commands yourself.

```sh
# Ordinary desktop terminal:
tools/isabelle --profile desktop -- version
tools/isabelle --profile desktop -- scala_build

# Codex/container host route:
tools/isabelle --profile codex -- version
tools/isabelle --profile codex -- build MCP-Tools MCP-Tools-Tests

# Native Isabelle on PATH:
tools/isabelle --profile native -- mcp_test -L scala-unit
```

The profiles are data, not detection: `desktop` uses ordinary Flatpak,
`codex` uses `/usr/bin/host-spawn --no-pty` before Flatpak, and `native` uses
`isabelle` on PATH. Use `--config FILE`, `--profile NAME`, or `--project DIR`
for explicit selection. When neither config nor profile is explicit,
`ISABELLE` remains a one-off native command-prefix override. Never switch to a
different installation merely because the selected one fails.
Always place the required `--` between launcher options and the forwarded
Isabelle or `planning-gate` command.

Profiles may declare `server = {session, theory, directories, options}` defaults
for `mcp_server` only. Session and theory form one target: either use the profile
pair or override both with `-s SESSION -T THEORY`; never override just one.

`version` and `getenv` are nonmutating diagnostics. `components` remains a
project command because options such as `-u` modify configuration. All other
commands automatically validate compatible base heaps, register only the
selected checkout's `mcp` and `mcp_test` components, and keep new heaps and
databases under that checkout. Cleanup is explicit:

```sh
tools/isabelle --project /absolute/checkout --cleanup
```

Use `tools/isabelle --profile PROFILE --inspect` for a nonmutating JSON report
of the selection, expected checkout paths, actual Isabelle settings, and any
mismatch.

Flatpak profiles insert `USER_HOME`, `ISABELLE_IDENTIFIER`, and
`ISABELLE_MCP_PAYLOAD_ARTIFACT` as `--env` arguments at invocation time, after
private state is derived. Profile data must never contain checkout-specific
source or state paths. The launcher serializes one project context for planning
gate and e2e descendants, so installation, project, defaults, and environment
cannot drift between parent and child processes.

Private Isabelle settings append `-XX:+PerfDisableSharedMem` to
`ISABELLE_JAVA_SYSTEM_OPTIONS` so concurrent Flatpak JVMs cannot write a
performance-data warning to the server's JSON-RPC stdout channel. Do not use
`JAVA_TOOL_OPTIONS`: Isabelle explicitly unsets it.

The current code requires Isabelle2025-2. After Scala changes run
`tools/isabelle --profile PROFILE -- scala_build`; after ML/theory changes run the
relevant `build`; focused tests use `mcp_test`. Full acceptance is
`tools/isabelle --profile PROFILE -- planning-gate done`, which gives every gate
step the same selected project context. Report focused,
fake, and full-gate evidence separately.
