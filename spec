Isabelle MCP server specification
=================================
id: S-isabelle-mcp-server-specification

The product is an extensible MCP server for Isabelle. Scala owns JSON-RPC,
transport, lifecycle and eight builtins. Isabelle/ML owns tool declarations,
activation, tool implementation, target resolution and execution contexts.

Public surface
--------------
id: D-2026-09-10-server-public-surface
Initialize advertises tools with listChanged. Keep initialize, ping, tools/list,
tools/call and the existing lifecycle/cancellation notifications. Resources,
templates, resource notifications, mutable scopes, REPL implementations, the IR
engine and the old proof-search/navigation tools are retired without shims.

The Scala tools are check_theory, unload_theory, list_sessions, list_theories,
search_sources, find_theories, doc_list and doc_read. check_theory uses headless
session.use_theories and reports per-theory verdicts and messages; it is the only
such tool, since load_theory was a second public name for the same body. Unload
preserves the image guard. Discovery uses the existing session catalogue;
search_sources matches theory source text and find_theories matches theory names.
Documentation uses the existing Scala catalogue.
Keep existing public readiness responses and parameter contracts; the live-root
readiness proof below is required before entering Ready.

Verification verdict and prover bounds
--------------------------------------
id: D-2026-09-12-verification-verdict-and-prover-bounds
A theory counts as verified only when nothing failed AND the node consolidated.
Use_Theories_Result.ok is not that predicate: it is `failed == 0`, and Headless
returns normally with every node included when it stops early, so an unchecked
theory would report as verified. The server computes the verdict itself, per
node, and reports an unfinished node as incomplete, distinct from error.
Prover waits are bounded explicitly and never inherit Isabelle's defaults:
check_limit is derived from the request's remaining deadline so Headless stops
before the control plane cancels, and headless_prover_watchdog_timeout is a
server option defaulting to ten seconds for an interactive loop. Longer work is
mapped to other primitives, not to a wider bound. Control-plane cancellation
ownership is unchanged.

One cancellable tool encoding
-----------------------------
id: D-2026-09-12-tool-context-encoding
Every operation that can block takes the request's Tool_Context, which carries
the connection cancellation signal and the remaining time budget. Paired
"_cancellable" operations are not permitted: each plain twin supplied a never-
cancelled signal, letting a caller opt out silently. Progress is derived from
the cancellation signal so that PIDE entry points, which already accept a
Progress, observe a client cancel without an adapter. Builtin tools receive the
context as an ordinary argument.

Root catalogue and invocation target
------------------------------------
id: D-2026-09-10-root-catalogue-and-invocation-target
The startup -T option selects exactly one imported theory. The server always
creates a private temporary wrapper theory importing that selected theory through
PIDE, uniformly for image and source theories. This server-owned live wrapper is
the catalogue root and its Proof.context is the default execution context.
Resolve its current successful document value on each list/call. Bootstrap loads
the wrapper before hello and requires its successful final end before readiness.
Retain its document requirement throughout the server lifetime; drain bridge work
before release and session stop. Reprocess changed ancestors and then the wrapper
to observe updated declarations. No source/image branch or heap-root fallback is
allowed. Internal hello/call requests carry mandatory root_node, root_command
and root_exec beside the existing theory identity, using existing Isabelle APIs
without prover-source patches. ML checks current execution identity and successful
final-end state; invalid, stale or unfinished selectors fail without fallback or
automatic retry. Replies, cancellation/drain and operation payloads are unchanged.
Imports merge ancestor data into descendants;
declarations do not propagate upward or implicitly schedule descendant rebuilds.

Select tool names, activation and the actual ML tool value from this root.
Scala transports a per-call target URL as an opaque string. ML resolves it to a
Proof.context and invokes that selected tool value there. A target never selects
the catalogue or substitutes a same-named implementation. Default execution is
at the root. Every ML tool automatically advertises an optional string parameter
named context in its ordinary arguments object. The framework runner resolves
its URL in ML and removes context before invoking the unchanged #run function.
Declaring a tool's own context parameter fails clearly at declaration time.
The eight Scala builtins do not gain this argument. No _meta encoding or
manual target resolution by tool authors is required.

Keep the existing ML resolver registry and its extension direction. Do not alter
resolver result types, introduce overlays or substitute diagnostic queries in
this cleanup. Keep mcp_tool, mcp_test, typed parameters, MCP_Tool registration,
Isar activation and HOL-safe registration. Scala builtin activation filters
advertising using the root rows and retains existing callability/fallback rules.
Tool declarations trigger notifications/tools/list_changed, including while
other work is pending.

Transport and lifecycle
-----------------------
id: D-2026-09-10-transport-and-lifecycle
Maintain MCP 2025-03-26 framing and JSON-RPC behavior, initialization phases,
batch handling, validated bounded admission, cancellation, request deadlines,
exactly one terminal response owner and bounded EOF/shutdown draining. Protocol
and application failures remain distinct. Application code cannot write raw
transport bytes. Keep output capture/isolation and actual reply-size defenses.
The baseline lacks a request-byte guard. That pre-existing unimplemented boundary
is explicitly deferred by the user; former pide_bridge#T11 is retired from this
cut, not counted as passed or described as a carve-out regression. Measurement
recommendations do not establish request-byte enforcement.
The generic MCP.bridge protocol and registry remain extensible; the required
base operation set is tools, run_tool and check_context. Hello validates that
set before readiness. Shutdown completes after drain acknowledgement or proven
session termination; only the composition root owns forced stop.

Project execution
-----------------
id: S-project-execution
`tools/isabelle` is the single project launcher. A required `--` separates its
`--config`, `--profile` and `--project` options from the forwarded command.
`isabelle_settings.py` supplies named `desktop`, `native` and `codex` profiles;
profiles select an installation route and optional `mcp_server` defaults but never contain a
checkout-specific source or private-state path. The launcher discovers or
accepts the checkout, derives private state there, and forwards one serialized
project context to planning-gate and e2e descendants. Flatpak routes add
USER_HOME, ISABELLE_IDENTIFIER and payload-artifact settings dynamically after
state selection. A profile server target binds session and theory as a pair;
explicit target overrides must supply both `-s` and `-T`, and relative server
directories resolve from the selected settings file; explicit `-d` arguments
replace those defaults. Version/getenv and
`--inspect` are nonmutating; project state
cleanup is explicit. A stable checkout lock serializes preparation, live
commands hold shared ownership of prepared state, and cleanup requires exclusive
ownership; multiple server processes therefore remain supported without state
being deleted underneath them. The visible launcher supervises one child
process group and forwards termination so stopping its PID also stops the
selected native or Flatpak command. Launcher JVMs disable shared performance
data so concurrent VM diagnostics cannot enter the MCP stdout protocol.

Verification and deferred work
------------------------------
id: S-verification-and-deferred-work
Keep transport race/output tests, root-versus-target conflicting-tool fixtures,
ancestor reprocessing, resolver extensions, imported/sibling isolation, HOL
registration, declaration notifications and the eight builtin workflows. Remove
obsolete contracts and their tests instead of preserving compatibility. Static
metadata is not runtime evidence; `tools/isabelle -- planning-gate done` is the acceptance
command and must run at a stable revision with the selected installation.

Replacement proof-search tools, Query_Operation/with_overlay, richer target
states, static availability policy, notification batching, pre-prover discovery,
structured tool reports and position queries remain deferred. Load/check
consolidation is no longer deferred; it is decided above.

Stable refinement anchors
-------------------------
id: S-stable-refinement-anchors
The following retained identifiers refer to the current contracts above; their
obsolete historical feature obligations have been superseded by this carve-out.

Retained ML tool declarations
-----------------------------
id: D-2026-07-13-mcp-tools

Retained startup readiness responses
------------------------------------
id: D-2026-07-21-server-startup-readiness

Retained catalogue construction
-------------------------------
id: D-2026-07-30-catalog-long-pole-build

Retained concurrent request execution
-------------------------------------
id: D-2026-08-20-concurrent-serve-loop

Retained connection architecture
--------------------------------
id: D-undated-architecture-decisions

Concurrent serving implementation boundary
------------------------------------------
id: S-concurrent-serve-how

Deferred protocol and tool work
-------------------------------
id: S-out-scope
