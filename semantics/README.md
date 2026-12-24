# Semantics of the verification process

These state machines describe the verification process itself: what PIDE and the
prover do with a command and with a theory. `verify` reports an abstraction of
them. The SCXML files are the reference, and the diagrams below show the same
states and transitions.

| File | What it describes |
| --- | --- |
| [command.scxml](command.scxml) | one Isar command |
| [theory.scxml](theory.scxml) | one theory, checked in full |
| [theory_perspective.scxml](theory_perspective.scxml) | one theory, checked up to a range (draft, pending Edoardo's review) |
| [verify_call.scxml](verify_call.scxml) | the server during one `verify` call |

The first three machines were read from the Isabelle2025-2 sources. Each file lists
its source references.

This file also has the contracts of the theory tools. They describe what we expect. The
code does not have the range and several theories (P4, P6) yet.

## Command

```mermaid
stateDiagram-v2
    [*] --> unprocessed
    unprocessed --> running: exec.start
    running --> unprocessed: fork.wait
    running --> finished: exec.end [no error, no warning]
    running --> warned: exec.end [warning, no error]
    running --> failed: exec.end [error]
    running --> failed: exec.interrupt / canceled = true
    note right of unprocessed
        version.edited leads here from every state
    end note
```

## Theory

```mermaid
stateDiagram-v2
    [*] --> none
    none --> initialized: theory.begin
    initialized --> finalized: end.ran
    finalized --> consolidating: commands.all_ended
    consolidating --> consolidated: proofs.joined
    note right of none
        version.edited.header leads here from every state
    end note
    note right of initialized
        version.edited.body leads here from every later state
    end note
```

## Theory, checked up to a range

Draft, pending Edoardo's review.

```mermaid
stateDiagram-v2
    [*] --> none
    none --> initialized: theory.begin
    initialized --> range_checked: range.all_ended
    note right of none
        version.edited.header leads here from every state
    end note
    note right of initialized
        version.edited.body and perspective.changed
        lead here from range_checked
    end note
```

## Words

- **M**, the memory: the MCP document model. It maps a theory to its text, revision
  and perspective.
- **H**, the heap image: the theories the prover already has. They were checked when
  the image was built.
- **D**, the disk: the theory files.
- **Revision**: a hash of the text of a theory in M.
- **Ancestors**: all theories that a theory imports, directly or not.
- **Prefix**: the commands before a range.

## The document model

Always true between two calls:

| | Statement |
| --- | --- |
| I1 | No theory is in both M and H. |
| I2 | For each theory in M, every ancestor is in M or in H, unless it cannot be found. |

Who may change M:

- **Explicit load** from D: only `read_theory`.
- **Explicit change** of a text: only `edit_theory` and `write_theory`.
- **Implicit load** of an import: `read_theory`, `edit_theory` and `write_theory`. The
  import enters M with its own revision. The agent never has to give that revision.
- `verify` never does any of these.

Loading a theory into M is not verification. A text with a syntax error or with an
import that does not exist is accepted, and `verify` reports the problem.

## The contracts of `read_theory`, `edit_theory` and `write_theory`

| Tool | Before | After |
| --- | --- | --- |
| `read_theory(t)` | `t` is on D or in H. | `t` in H: M is unchanged, and the reply has the source from D. Otherwise `t` and its ancestors are in M or in H, those in M have the text of D, and the reply has the text and revision of `t`. |
| `edit_theory(t, r, old, new)` | `t` is in M, its revision is `r`, and D has the same text as M. `old` occurs exactly once, or at least once when all are replaced. | M and D have the new text. The reply has the new revision. |
| `write_theory(t, r, text)`, `t` in M | `t` is in M, its revision is `r`, and D has the same text as M. | The same as `edit_theory`. |
| `write_theory(t, text)`, new file | `t` is not in M, not in H and not on D. | `t` is in M and on D with this text. The reply has its revision. |

- **When a tool fails, M does not change.** The file is written before M. When that
  write fails, M keeps the old text, and P5 below finds a file that was partly written.
- **After an edit or a write, the agent can verify the new revision at once.** P1, P2
  and P5 of `verify` hold for `t`, and P3 holds unless an import cannot be found. P5
  can still fail when another program changed a file. One `read_theory(t)` repairs that
  for `t` and all its ancestors.

The perspective of a theory in M stays as it is until a tool sets it:

| Tool | Perspective of `t` |
| --- | --- |
| `read_theory`, and an implicit load | empty for a theory that enters M; otherwise unchanged |
| `edit_theory`, `write_theory` | the full file |
| `verify` | the range, or the full file |

With an empty perspective the prover runs a theory only when another one needs it.
`verify` always sets the perspective, so its reply does not depend on an earlier one.

`unload_theory` was removed on 2026-12-22. It may return if efficiency becomes a problem.

## The contract of `verify`

The states of `verify_call` follow from this contract.

Preconditions, for each named theory `t`:

| | Statement | When it is false |
| --- | --- | --- |
| P0 | One theory: if it is in M, `expected_revision` is given; a range is optional. Several theories: neither is given. | wrong arguments |
| P1 | `t` is in M or in H. | read it first |
| P2 | One theory, in M: its revision equals `expected_revision`. | stale revision, read again |
| P3 | Each ancestor is in M or in H. By I2 this is false only when an import cannot be found. | import not found, with its name |
| P3a | Neither `t` nor an ancestor in M sets options in its header. | options are not supported, with the theory and the options |
| P4 | The range, if given, is inside the text in M. | range outside the text |
| P5 | For `t` and each ancestor in M, the file on disk has the same text as M. | changed on disk, read again |
| P6 | With a range: no command in the prefix fails, and each ancestor in M is `ok`. | failed before the range, with the messages |

P0 to P5 are known before any prover work. When one is false, the verifier receives
nothing. P6 is known only when the prefix and the ancestors have settled, so the
server waits for them first. When the time runs out during that wait, P6 is unknown
and the verdict is `incomplete`.

Always true, also when a precondition is false:

- M does not change: same theories, same texts, same revisions. `verify` changes only
  the perspective.
- No other tool changes M during the call. The server holds the one lock.

Postconditions, when every precondition holds:

| | Statement |
| --- | --- |
| Q0 | A named theory in H is `ok`: "part of the heap image, already checked". Nothing is sent to the verifier for it. |
| Q1 | The reply gives the revision of each named theory in M: the text that was checked. |
| Q2 | Each named theory in M has one verdict from its state machine: `ok`, `error` or `incomplete`. |
| Q3 | `sorry` is reported as a `placeholder` entry below the verdict and does not change it. |
| Q4 | The call succeeds only when each named theory, and each ancestor in M, is `ok`. |
| Q5 | The prover's text of `t` is the text in M, also when the time ran out. The prover continues with a theory that is `incomplete`, and the next `verify` goes on from the work already done. |

When the client cancels the call, the postconditions do not hold: there is no report,
and the prover stops and drops the work on `t`. M does not change, and the next `verify`
sends the text again.

When the prover dies during the call, the postconditions do not hold either. The client
gets the error -32003 and no report, and the server quits. A report that was already on
its way can still arrive.

Open questions:

- Whether the timeout is for the range only, or also for the prefix.
- How to stop the prover after the deadline. The call has ended, so the client can no
  longer cancel it. Until then, only an edit of the theory stops the old work.

## One `verify` call

This is the expected behaviour. On 2026-12-22 `verify` takes one theory, and there is
no range.

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> locked: verify.request
    locked --> checking_preconditions: lock.taken
    checking_preconditions --> rejected: precondition.false [P0 to P5]
    checking_preconditions --> reporting: preconditions.hold [all in the heap image]
    checking_preconditions --> waiting_prefix: preconditions.hold [range]
    checking_preconditions --> waiting: preconditions.hold [no range]
    rejected --> idle: lock.released
    waiting_prefix --> waiting_prefix: verifier.status [prefix not settled]
    waiting_prefix --> rejected: verifier.status [prefix settled, P6 false]
    waiting_prefix --> waiting: verifier.status [prefix settled, P6 holds]
    waiting_prefix --> reporting: deadline
    waiting_prefix --> canceling: client.cancel
    waiting --> waiting: verifier.status [not all settled]
    waiting --> reporting: verifier.status [all settled]
    waiting --> reporting: deadline
    waiting --> canceling: client.cancel
    canceling --> idle: lock.released
    reporting --> idle: lock.released
    locked --> failed: prover.died
    checking_preconditions --> failed: prover.died
    waiting_prefix --> failed: prover.died
    waiting --> failed: prover.died
    failed --> [*]
```

The messages between the three participants:

```mermaid
sequenceDiagram
    participant C as client
    participant S as server
    participant V as verifier
    C->>S: verify.request
    Note over S: take the lock, check P0 to P5
    alt one of P0 to P5 is false
        S->>C: verify.rejected (reason)
    else all named theories are in the heap image
        S->>C: verify.report (already checked)
    else P0 to P5 hold
        S->>V: document.update (perspective)
        opt with a range
            loop until the prefix settles
                V->>S: verifier.status
            end
            break P6 is false
                S->>C: verify.rejected (reason)
            end
        end
        loop until all theories settle
            V->>S: verifier.status
        end
        Note over S,V: at the deadline the server stops waiting, the verifier continues
        S->>C: verify.report (isError = not verified)
    end
    opt the client cancels during a wait
        C->>S: client.cancel
        S->>V: document.cancel
    end
    opt the prover dies before the report
        V->>S: prover.died
        S->>C: verify.failed (-32003), and the server quits
    end
    Note over S: release the lock
```

## What `verify` reports

| In the process | In the reply | In the reply on 2026-12-22 |
| --- | --- | --- |
| theory consolidated, no failed command | `ok` | yes |
| theory consolidated, a failed command | `error` | yes |
| theory not consolidated | `incomplete` | yes |
| commands of the named theories | at most one entry for each command, see below | yes |
| an ancestor that is not ok | one line for each failing ancestor | no: every ancestor is listed, with its entries |

### The entry of a command

An entry is `line N (command, problem): text`. It has all text of the command, in the
order of the prover, with further lines indented. The end state of the
[command](#command) decides how the entry reads:

| End state | Problem word |
| --- | --- |
| `running` | `unfinished` |
| `failed` | `error`, or `canceled` when it was canceled and has no error |
| `warned` | `warning` |
| `finished` | none |
| `unprocessed` | no entry |

Two more words come from what the command left behind. They do not change the state or
the verdict:

| Word | When |
| --- | --- |
| `placeholder` | the command ended, and its markup has `bad` with the text "Skipped proof" |
| `hint` | the command states a goal (`lemma`, `theorem`, ...) and has an `information` message: an automatic tool found something |

The words combine in the order `placeholder`, `hint`, end state: `placeholder, warning`.

The group of the command and the argument `show` decide if there is an entry. The group
is the kind of the command keyword.

| | theory | proof | diagnostic |
| --- | --- | --- | --- |
| `failed`, `running`, `placeholder`, `hint` | always | always | always |
| `warned` | `warnings` | `warnings` | `diagnostics` |
| `finished` | `output` | `output` | `diagnostics` |

Everything that is neither proof nor diagnostic counts as theory. This includes the
document commands, for example `section` and `text`, and text that is not a command, so
every warning can be asked for. A command with no text and no problem word has no entry.
