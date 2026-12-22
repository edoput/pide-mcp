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

The first three were read from the Isabelle2025-2 sources. Each file lists its
source references.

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

## One `verify` call

This is the expected behaviour. On 2026-12-22 `verify` takes one theory,
`expected_revision` is optional, and there is no range.

```mermaid
stateDiagram-v2
    [*] --> idle
    idle --> locked: verify.request
    locked --> reconciling: lock.taken
    reconciling --> choosing: reconcile.done
    reconciling --> rejected: reconcile.failed
    choosing --> rejected: [one theory, no expected_revision]
    choosing --> rejected: [one theory, stale revision]
    choosing --> waiting: [one theory] / range or full file
    choosing --> rejected: [several theories, with expected_revision or range]
    choosing --> waiting: [several theories] / full file
    rejected --> idle: lock.released
    waiting --> waiting: verifier.status [not all settled]
    waiting --> reporting: verifier.status [all settled]
    waiting --> canceling: deadline
    canceling --> reporting: cancel.sent
    reporting --> idle: lock.released
```

The messages between the three participants:

```mermaid
sequenceDiagram
    participant C as client
    participant S as server
    participant V as verifier
    C->>S: verify.request
    Note over S: take the lock, adopt disk changes
    alt the request is rejected
        S->>C: verify.rejected (reason)
    else the request is accepted
        S->>V: document.update (edits, perspective)
        loop until all theories settle, or the deadline
            V->>S: verifier.status
        end
        opt the deadline came first
            S->>V: document.cancel
        end
        S->>C: verify.report (isError = not verified)
    end
    Note over S: release the lock
```

## What `verify` reports

| In the process | In the reply | In the reply on 2026-12-22 |
| --- | --- | --- |
| theory consolidated, no failed command | `ok` | yes |
| theory consolidated, a failed command | `error` | yes |
| theory not consolidated | `incomplete` | yes |
| markup `bad` with the text "Skipped proof" | `admitted`, next to the verdict; the theory is still verified | no |
| messages of the named theories | shown in the order of the prover (an assumption) | yes |
| an ancestor that is not ok | one line for each failing ancestor | no: every ancestor is listed, with its messages |
