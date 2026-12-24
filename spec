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

The Scala tools are verify, read_theory, edit_theory, write_theory, list_sessions,
list_theories, search_sources, find_theories, doc_list and doc_read.
verify reports per-theory verdicts and messages; it is the only such tool, and it
carries the obligations of the former check_theory, renamed because the old names
came from implementation verbs rather than from the agent's question. read_theory,
edit_theory and write_theory serve the document model below, not the file alone:
they read the text the prover is checking and push edits to it. Discovery uses the
existing session catalogue; search_sources matches theory source text and
find_theories matches theory names. Documentation uses the existing Scala catalogue.

verify, read_theory, edit_theory and write_theory take the
arguments of the agent's own Read, Edit and Write, so the contract an agent
already knows carries over: file_path, old_string, new_string, content,
replace_all, offset and limit. file_path is an absolute path to a theory file or
a session-qualified theory name, and nothing about an address is remembered
between calls -- a tool that had to recall where a theory was found could recall
it wrongly, and did. read_theory reports an image theory's source from disk;
changing one stays refused.

Keep existing public readiness responses; the live-root readiness proof below is
required before entering Ready.

Verification verdict and prover bounds
--------------------------------------
id: D-2026-09-12-verification-verdict-and-prover-bounds
A theory counts as verified only when nothing failed AND the node consolidated.
Use_Theories_Result.ok is not that predicate: it is `failed == 0`, and Headless
returns normally with every node included when it stops early, so an unchecked
theory would report as verified. The server computes the verdict itself, per
node, and reports an unfinished node as incomplete, distinct from error.
Prover waits are bounded explicitly and never inherit Isabelle's defaults:
check_limit is derived from the request's remaining deadline so the wait stops
before the control plane cancels, and headless_prover_watchdog_timeout is a
server option defaulting to ten seconds for an interactive loop. Longer work is
mapped to other primitives, not to a wider bound. Control-plane cancellation
ownership is unchanged.

When a bound ends the wait, only the wait ends. The prover continues, nothing is
removed from the document, and the next verify goes on from the work already done.
Only a cancelled request stops the prover. How to stop the prover after the bound,
when there is no request left to cancel, is open.

The wait also stops as soon as a node has terminated without being able to
consolidate. A theory that is still being written has no final end and therefore
never consolidates, so waiting for consolidation alone would spend the whole
deadline on every intermediate edit, which is the ordinary case in an editing
loop. This bounds the wait, not the verdict: such a node remains incomplete and
is not verified.

What verify reports about a command
-----------------------------------
id: D-2026-12-22-verify-command-entries
Each command gives at most one entry, which holds all text of the command:
"line N (command, problem): text", with further lines indented. Two things decide.
The end state of the command, as PIDE defines it (semantics/command.scxml), decides
how the entry reads: failed is error, or canceled when it was canceled and has no
error; warned is warning; running is unfinished; finished has no problem word; an
unprocessed command has no entry. A command whose proof was skipped, for example with
sorry, is a placeholder. A command that states a goal and has an information message
has a hint: this is how the automatic tools, such as Auto Quickcheck, report what they
found. Both are said in addition to the end state, in the order placeholder, hint, end
state. The group of the command, theory,
proof or diagnostic, decides together with the request if there is an entry.

Failed commands, running commands, placeholders and hints are always shown: the reply
says what is wrong and what is still to do. The automatic tools start after a delay, so
a hint can be missing from the first reply; verify does not wait for it. The optional argument show adds more: warnings
for warned theory and proof commands, diagnostics for warned and finished diagnostic
commands, output for finished theory and proof commands. The default adds nothing. Whatever is
neither proof nor diagnostic, for example section, counts as theory, so every warning can
be asked for. An unknown word is an argument error. A command without text and without a problem has
no entry. The text of the prover is not rewritten. The verdicts do not depend on show.

MCP document model
------------------
id: D-2026-09-14-mcp-document-model
The server owns its own PIDE Resources and Session, starts the prover itself, and
implements Document.Model. Headless is not the document driver: use_theories,
load_theories, clean_theories and purge_theories are never called. Headless keeps a
private copy of each theory text and diffs the file against that copy, so a second
writer makes the next edit apply to text the document no longer holds; a single
owner removes that failure instead of guarding against it. Headless.Session also
cannot be subclassed, so its PIDE delays cannot be retuned for an editing loop.

The document model holds theory text in memory for a theory and ancestors, and
pushes changes as text edits so PIDE can reuse unaffected evaluations.
Writes sync to the file. The document perspective is constant, required and full
range, because the server has no viewport and a perspective change is itself an
edit that causes prover work.

Only read_theory adopts text from disk; there is no file watcher. One document lock
is held through each tool call, including the bounded wait of verify.
PIDE processing and cancellation do not take that lock. Physical-file writers
remain outside it: the server detects conflicts, while ordering belongs to the
agent harness, which may disallow general Read/Write/Edit and other file writers
on theory files.

read_theory, edit_theory and write_theory return a revision identifying the full
normalized text (SHA-256). edit_theory requires expected_revision; write_theory
requires it for existing models and omits it for new files. Both compare the file
with the text in memory and refuse when they differ; they do not adopt the text on
disk, which only read_theory does. The file is compared again immediately before
writing. Detected conflicts refuse without overwriting external content. The
remaining compare/write race is explicitly accepted; this is not filesystem
exclusion.

read_theory, edit_theory and write_theory load the imports of the theory that are
not in memory yet, so a new revision can be verified without reading again. Loading
is not verification: a header that is wrong, or an import that cannot be found, is
accepted, and verify refuses it with the reason. The preconditions and postconditions are in
semantics/README.md.

verify checks its preconditions and never loads a theory, adopts text from disk or
changes the document model. The theory must be in memory, at the required
expected_revision. Every ancestor must be in memory or in a heap image. The file of
the theory and of each ancestor in memory must have the same text as the memory. A
precondition that is false refuses the call before any prover work and says what to
do. Otherwise the pending edits are sent, so the prover has the text in memory, and
the wait starts. Results name the captured text revision. Imports, verdicts and
messages come from the one document version that the wait ended with.
An unchanged text revision does not imply unchanged dependencies or verification.
A theory that sets options in its header, or an ancestor in memory that does, is
refused, and the error names the theory and the options. Since Isabelle2026 a header can
hold a clause such as options [skip_proofs = true] or [condition = "$NAME"], which skips
the proofs or ignores the whole body, so an accepted theory might not have been checked.
Not supporting the clause is our choice: its uses, such as leaving out theories that need
an external program or a slow benchmark, are not uses of this server. It can change when
there is one. The prover does not evaluate such a body either. Options that come from the
session or from the command line stay allowed, and a theory that is already in a heap
image is not inspected.
verify does not reload the configured root: read_theory adopts a change of its
source, and a root that a cancelled request stopped is recovered by the next request
that needs the root. PIDE evaluates an unrelated required root asynchronously.
Heap-image verification does not verify source revisions and rejects an expectation.
A revision does not provide historical checkout or a guarantee about disk at return.

The private root wrapper is an ordinary model. Its lifetime requirement and selector
contract are unchanged.

Separation is enforced at the tool boundary: a theory belonging to a heap image
cannot be edited, using PIDE's own predicate, and the refusal is explicit rather
than an edit that is silently discarded. Theories on disk under the server's own
session are editable. Editability is positional and has no configuration surface.

One cancellable tool encoding
-----------------------------
id: D-2026-09-12-tool-context-encoding
Every operation that can block takes the request's Tool_Context, which carries
the ID of the request, the connection cancellation signal and the remaining time
budget. An absolute
remaining-budget timer bounds prover waits independently of poll-count rounding,
including budgets shorter than one poll. Paired
"_cancellable" operations are not permitted: each plain twin supplied a never-
cancelled signal, letting a caller opt out silently. Progress is derived from
the cancellation signal so that PIDE entry points, which already accept a
Progress, observe a client cancel through their operation-specific checkpoints.
All Scala builtin descriptors construct Tool[A] programs, where Tool[A] is
Tool_Context => Exn.Result[A]. Construction is lazy; execution checks cancellation
before the primitive and at composition boundaries. tools/list uses the same
encoding to sequence root resolution, ML catalogue retrieval and rendering.
The executor owns the request thread's interruption scope. Blocking metadata
cache acquisition is interruptible and failed initialization is not cached.

Document cancellation sends native execution cancellation, removes affected
source command text through PIDE updates, and retains source text as pending
reinsertion. The affected set includes owned source imports and modelled
dependants. A later unchanged verification resubmits these commands, including
when a recovery attempt was itself cancelled. Root catalogue resolution uses
the same recovery path. Cancellation is cooperative: arbitrary uninterruptible
ML or IO cannot be forcibly terminated. A completed disk mutation remains
committed if cancellation arrives after it; cancellation does not promise
rollback.

One request ID
--------------
id: D-2026-12-22-one-request-id
Work for a client request is named by the JSON-RPC ID that the client sent, in every
part of the server and in ML. No part makes an ID of its own for a request. The ID is
carried as text, its JSON encoding, so that 5 and "5" stay different. The text is
printable ASCII without '<': on the way through ML, any other text can be read as an
Isabelle symbol and come back changed.

One request makes several calls to ML. The ID of a call is the request ID, a colon and
a counter of the bridge, so the calls of one request start the same and no two calls
have the same ID. A call without a request names its origin in the same place:
server:startup and server:shutdown. These have no quotes, so no client ID equals them.

The text only says for whom work is done. The connection alone answers and cancels
requests, with its typed IDs and completion tokens.

In ML the ID is private to the bridge, which uses it to cancel a call and to answer it.
A handler, a tool or a user theory does not get the ID, and cannot reach the table of the
calls that run.

State of the server process
---------------------------
id: D-2026-12-23-server-state
The server process has one explicit state: Starting with a stage, Ready, Start failed,
Quitting with a cause, and Stopped with an exit code. The readiness that a client sees
is a view of it. After a failed start the server serves until the client closes its
input. The server enters Quitting before it waits for the requests in flight, and
these still use the prover, unless the prover died.

Each state is one Java Flight Recorder event with a duration, isabelle.mcp.ServerState.
It is written when the server leaves the state, and names the next state with its stage
or cause. So the last event also tells the state in which the server still is. The
event of Quitting has the exit code; Stopped is never left and has no event.

The recording is always on, has the name mcp and at most about 20 MB, and is saved when
the server stops, also on SIGTERM and SIGINT. A saved recording and a copy of a running
one end with a dump of all threads. At its start a server deletes old recordings, except
the newest 20 and those of running servers. The recording is a diagnostic: without it
the server works the same. The JVM writes its own warnings to stderr, because stdout
belongs to the client.

The states and the ways out of them are an interface of the server: each state is an
object, and its methods are the transitions. The events are one implementation of it,
in the package isabelle.mcp.events. A test uses another one, to wait for a state.

Death of the prover
-------------------
id: D-2026-12-24-prover-death
When the prover dies, its document is lost, so the server does not start it again. A
Ready server quits. It takes no more requests, ends every request in flight with one
error, closes its output, writes the cause to stderr and exits with code 2. The error has
the code -32003 and the data {"reason": "proverDied", "returnCode": N}, where N is the
return code of the prover. A tool that finds the prover dead gives the same error. A
normal stop of the prover is not a death.

A server that is still Starting goes to Start failed and serves until the client closes
its input, as after any other failed start. A prover that is not up 60 s after its start
is a failed start too, because PIDE does not announce every death during the start. The
time to build a heap does not count.

The stop can block, for example when the client does not read its replies. So 5 s after
the death the server ends itself, also with code 2. It then does not save its recording.

One thread reads the input. The main thread receives its messages and the message that
the prover died from one queue, and handles one at a time. The reader waits until its
message is handled, so a client cannot fill the memory of the server. A request that is
read but not yet handled when the server quits gets no reply.

States of a request and its worker
----------------------------------
id: D-2026-12-23-request-states
A request for tools/list or tools/call is Admitted, then Running, and ends once: Answered
with an outcome, Cancelled, Timed out, or Shut down. It can also end while it is Admitted.
Its worker is Busy from the start of the work until its capacity is free again. That can
be long after the end of the request, when a cancelled or timed out tool does not return.

Each state is one JFR event with a duration, as for the server: isabelle.mcp.Request and
isabelle.mcp.Worker, with the request ID, the tool and the next state. A state that has
not ended has no event. JFR shows the request ID of the worker with the other events on
the same thread.

A refused request has no event, and neither have initialize and ping, which the
connection answers at once. The events hold no arguments and no results of a tool.

Events of the bridge calls
--------------------------
id: D-2026-12-24-bridge-call-states
A call from Scala to ML is Preparing while the bridge asks for the root and hands the
call to the transport, then Sent, and ends once: Replied with an outcome, Cancelled, or
Dropped with a reason. It can also end while it is Preparing. When the prover dies, the
server cancels its requests, and the calls that wait are Dropped: prover died. Each state is one JFR
event, isabelle.mcp.BridgeCall, with the ID of the request, the number of the call, the
operation and the next state.

The states are those that the calling thread sees. Sent does not say that ML has started
the call, and a call can end while ML still works on it. A call that the bridge refuses
at once has no event. The hello and the drain have none either: they are the time of the
stage bridge verification and of the state Quitting.

The library has only the interface BridgeCallTransitions, an optional argument of
PideBridge.call. It knows neither JFR nor requests. The server makes the production
version, with the ID of the request, for each call.

Events of the document lock and of a check
------------------------------------------
id: D-2026-12-24-lock-and-check-states
One lock protects the document. A request that uses it is Waiting until it has the lock,
then Holding until it gives it back. A wait that an interrupt ends is Cancelled. The
event of the wait names who held the lock when the wait began, which is empty when the
lock was free. A request can wait behind more than one other request; only the first has
its name there. When a request takes the lock again inside its own use, there is no event.

A check of a theory and its imports happens while its request holds the lock. It is
Sending edits, then Waiting for revision until PIDE has assigned a version with this
text, then Checking. It ends once: Settled, or Stopped with the reason time limit, no
progress, no revision in time, cancelled, prover died or error. No progress is the
watchdog of the prover. Settled does not say verified: a theory with an error settles
too. The event of the first state has the revision of the text and the number of PIDE
edits, 0 when the prover had the text already. The event of Checking has the number of
commands that ended and of all commands, together for the theory and its imports.

The states are those that the waiting thread sees; a change that is undone before the
thread wakes up has no event. The server looks at the prover once per mcp_output_delay, so
the ends of Waiting for revision and Checking can be late by that time. The commands are
those of PIDE, which counts the blank text between two commands too. The checks before the edits are sent have no event of their
own: they are the time between the start of Holding and Sending edits. A check that they
refuse has none at all.

The events are isabelle.mcp.ModelLock and isabelle.mcp.Check, with the ID of the request.
The start, the stop and the recovery of the tool root use the same lock and wait. Start
and stop have the ID server:root, the recovery has that of the request that needs it.

The document component has only the interfaces, Lock_Transitions and Check_Transitions,
as optional arguments. It knows neither JFR nor requests, nor who holds the lock.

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
