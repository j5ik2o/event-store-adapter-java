# Release path model (Quint)

`release_path.qnt` models the release path: the version pull request, the merge, the release gate, the tag, the publish job, the Maven Central deployment (accepted, then `PUBLISHED` or `FAILED`), the checks after publishing and the GitHub release. `release_path_test.qnt` runs fixed paths through the model.

The model was written for the release path design of the event-store-adapter repositories (the js shape of j5ik2o/event-store-adapter-js#1158 applied to java, kotlin, scala, rs and go). The R2b part models what `.github/central-rules.py` decides before an upload:

- `RECORD_VIEW`: the precheck sees a deployment only through its record (the `central-deployment-<attempt>-<ID>` artifact, or a line in the `CENTRAL_DEPLOYMENTS` variable). A job can fail after the upload step starts and before the ID is recorded.
- `UNKNOWN_DETECTED`: such an attempt is always seen as started (`may_have_uploaded` in `central-rules.py` counts a job as uploaded unless it proves otherwise).
- `UNKNOWN_STOPS`: an attempt that may have uploaded without a record stops every later upload.
- `NONE_SKIPS_QUERY`: the rejected rule where a `=none` line skipped the status query. The instance `noneSkipsQuery` shows that rule breaks the invariants.
- `PRECHECK_LATEST_TAG`: the precheck checks that this version is still the latest tag. The instance `noLatestTagCheck` drops the check and breaks I2 (a `FAILED` version re-run after a later version is `PUBLISHED`), which shows the check is needed. The model decides and uploads in one action, so it always reads the tags at the moment it decides; that `central-portal.py` reads the tags again after a wait is checked by `test_precheck_rereads_the_tags_after_waiting`.

- Concurrency groups (`release-tag` for the tag job, `release-publish` for the publish job): a job that arrives in a group replaces the job waiting there. Every arrival counts, the first run and every re-run (of a failed job or of a cancelled run), whatever its version or commit, so a re-run of an older version can replace the waiting job of a newer one ([#863](https://github.com/j5ik2o/event-store-adapter-java/issues/863)). `RERUN_CANCELLED`: a person re-runs a cancelled run. The instance `cancelledLeftAlone` leaves cancelled runs alone (the recovery row before #863) and breaks I8 and I8b: the latest tag stays unpublished, or a merged version above the latest tag stays untagged, with nothing left to run. The tag gate does not require the commit to be the head of `main` (a merge that does not change the version can come after it), so I8b checks every untagged version commit above the latest tag.

The model is synced with the canonical `release_path.qnt` of j5ik2o/event-store-adapter-rs (at `f3273c4d`, [rs#399](https://github.com/j5ik2o/event-store-adapter-rs/pull/399) and [rs#401](https://github.com/j5ik2o/event-store-adapter-rs/pull/401)), which builds on j5ik2o/event-store-adapter-scala (`.github/quint/` at `48e4256`, [scala#934](https://github.com/j5ik2o/event-store-adapter-scala/pull/934)) and the java model at `3439740` ([#870](https://github.com/j5ik2o/event-store-adapter-java/issues/870)). The instances of every language are kept in one file, so that the model stays the same in every repository until it moves to a shared source. The java instances (`java`, `javaReleasesOnly`, `javaR2aOnly`, `javaR2b`, `javaR2bReleasesOnly`) keep `RELEASE_AFTER_CONFIRM = false`, `PRECHECK_ACCEPTED_LATEST = false`, and `TARGET_REFUSES_REPUBLISH = false`.

- `jobOk`: the release job ended with success. For asynchronous portals (`ASYNC_PORTAL = true`, Maven Central), `jobOk` is recorded when its wait step reads `PUBLISHED` (`confirmPoll`) or its precheck reads the deployment as published (`resumePublishJob`, a run or re-run that uploads nothing), and a waiting publish job becomes re-runnable (`publishFailed`) only when `confirmPoll` reads `FAILED` and transitions `confirm[v]` to `Rejected`, preventing a rerun from overwriting a `Waiting` confirmation before `Rejected` is observed (`rs#382`, [rs#401](https://github.com/j5ik2o/event-store-adapter-rs/pull/401)). For synchronous targets (`ASYNC_PORTAL = false`, such as crates.io and npm), `jobOk` is recorded when `publishJob` finishes without failure or duplicate refusal. `githubRelease` needs `jobOk`, as the `github-release` job of `release.yml` needs the outputs of the release job. A job that fails after the upload, or whose wait times out while the deployment is still processing, leaves no confirm and no release: the recovery is to re-run the release job (the recovery row "The deployment is still in progress after 60 minutes" in CONTRIBUTING). `rerunConfirm` is only for the repo1 timeout of the `Check Maven Central` job. `supplyId` no longer starts the confirm by itself. Before this change the java model let a confirm-only re-run recover a wait that timed out while processing, which `release.yml` does not allow.
- `RELEASE_AFTER_CONFIRM` & I17 `releaseOnlyAfterConfirmed`: for rs (R6), the GitHub release is created only after `confirm[v]` reaches `Confirmed`. Java instances keep `false` (Maven Central shape: release follows `PUBLISHED`).
- `PRECHECK_ACCEPTED_LATEST`: for rs (R6), the precheck takes the greatest version from every accepted version (`maxOf(r.published)`), not only `visibleLatest`. Java instances keep `false`.
- `TARGET_REFUSES_REPUBLISH`: when `true`, a duplicate `submit` on an already `Processing` or `Published` version records the version in `publishFailed` (modeling targets such as npm that reject republishing the same version and fail the job; `LEGACY` and `TAG_IS_PUBLISH` are excluded; `rs#382`, [rs#401](https://github.com/j5ik2o/event-store-adapter-rs/pull/401)). Existing instances keep `false`.
- I6c `requiredVisibleBeforeNewer`: a version newer than the required version is in flight or published only when the required version is visible on repo1. The java instances have no required version, so it binds nothing there.
- I8c `publishedReleaseRecoverable`: a published latest version without a GitHub release can still get one by the documented steps.
- `portalResolveAt`: the Portal resolves a deployment after a delay chosen by the caller (fixed paths use it to put a gap between `PUBLISHED` and repo1).
- `noLatestTagCheck` drops the latest-tag check of the model's single publish action, which stands for both the publish gate and the precheck (the model decides and uploads in one step). It shows that a latest-tag check right before the upload is needed. `release.yml` makes it three times: the gate, the precheck after its wait, and the gate again right before the upload (`Check the release gate again before the upload`). A short window stays between that last gate and the upload, but the `release-publish` concurrency group serializes publish jobs, so a newer version cannot be published first and I2 holds.

Outside the model: the deadline of the precheck, the wait and the repo1 check (`--deadline`, a time limit that can come before the attempt limit; the model's timeouts already cover an early end), the whole-diff check of the version pull request, the repo1 rule that a partial answer stops, the early-expiring records with a matching `CENTRAL_DEPLOYMENTS` line, and the `Latest` mark of the GitHub releases (a display property that does not affect I1 to I11; the step after the release reads the list again and marks the greatest version). `.github/tests/` checks them.

Invariants are `safety` (I1 to I11, with I8b `untaggedReleaseRecoverable`, I6c `requiredVisibleBeforeNewer`, I8c `publishedReleaseRecoverable`, I8d `legacyRecoverable`, and I17 `releaseOnlyAfterConfirmed` under `RELEASE_AFTER_CONFIRM`). Instances whose names describe a missing safeguard (`stepRecordDropped`, `unknownIgnored`, `noneSkipsQuery`, `cancelledLeftAlone` and others) are expected to violate an invariant.

## Legacy wait-timeout design (`rs#390`, `scala#937`, `rs#385`)

Pre-migration versions (`LEGACY`, e.g. `v5.2.0` in kotlin and scala) are published by re-running the old release workflow (`publishLegacy`) under manual procedure R3 (verify no `Processing` or `Published` deployment exists on Central Portal before re-running). They do not run the new `publishJob` / `resumePublishJob` workflow.

- **State on `confirmPoll` wait timeout (`waitTimedOut`)**: For `LEGACY` versions, `confirmPoll` does not delete `confirm[v]` and does not add `v` to `publishFailed` (matching `portalResolveAt`'s `Failed` branch). Instead, it marks `confirm[v]` as `TimedOut` with `whileProcessing: true`.
- **Recovery paths**:
  - While `Processing` or after `Published` (with reflection delay `d > 0`): `rerunConfirm(v)` resets `confirm[v]` to `Waiting` (allowed for `LEGACY` even when `whileProcessing` is `true`, modeling the operator re-checking Central Portal / repo1), and `confirmPoll(v)` advances `clock` until `isVisible(s, v)` and `Confirmed` hold.
  - If Central Portal resolves to `Failed`: `publishLegacy(v)` can resubmit under R3.
- **No duplicate legacy publish**: Because `LEGACY` versions never enter `publishPending`, `publishFailed`, or `publishSkipped`, `rerunPublishJob` / `publishJob` (including `OLD_PUBLISH` in `scalaBeforeR5`) can never run on a `LEGACY` version or race with manual `publishLegacy`.
- **Invariant and witness**: `I8d` (`legacyRecoverable`, included in `safety`) asserts that `LEGACY` versions never enter `publishPending`/`publishFailed`/`publishSkipped` and always keep a recoverable `confirm` entry while `inFlightOrDone` and not yet visible. `wLegacyWaitTimedOut` witnesses reachability of the `LEGACY` wait-timeout state, and `legacyTimeoutTest` exercises the `scala#937` path end to end.
- **Scope and limits**: `confirmPoll` polls at the current `clock` (`t0`) first and advances `clock` by 1 only when waiting for the next poll (`rs#386`, [rs#399](https://github.com/j5ik2o/event-store-adapter-rs/pull/399)), so the `k`-th poll runs at `t0 + (k - 1)` matching the implementation's sleep position. Time is abstracted as discrete `confirmPoll` ticks; wall-clock drift and out-of-band workflow edits outside the modeled actions are not modeled.

In CI (`run-quint.sh ci`), every `quint test` runs (fixed paths, including `javaR2bPathsTest`), and `quint run` samples `javaR2b` and `javaR2bReleasesOnly` (no violation expected) and five instances that must violate an invariant (the R2b failure cases). The other instances are in `full` only.

## Running

```sh
bash .github/quint/run-quint.sh ci          # what CI runs: typecheck, every quint test (release_path + dynamodb_occ), positive and negative instances with 500 samples
bash .github/quint/run-quint.sh full 3000   # every instance (release_path + dynamodb_occ); run it locally when a model changes and put the result in the pull request
```

The script uses `quint` from `PATH`, or the command in `QUINT` (CI uses `npx --yes @informalsystems/quint@0.32.0`).

quint fetches its Rust evaluator (`evaluator/v0.6.0`) from the GitHub API without authentication when `$QUINT_HOME/rust-evaluator-v0.6.0/quint_evaluator` is missing (`QUINT_HOME` defaults to `~/.quint`). That API allows 60 requests an hour per IP, which shared runners often have used up. CI therefore runs `fetch-evaluator.sh` first (copied from j5ik2o/event-store-adapter-rs at `81edc85`, [rs#375](https://github.com/j5ik2o/event-store-adapter-rs/pull/375)): it downloads the evaluator with `gh` and the job's token, checks its SHA-256, and puts it in `$QUINT_HOME`.

When `central-rules.py` changes what it decides, change `release_path.qnt` first, then the code.

---

# DynamoDB EventStore OCC model (`dynamodb_occ.qnt`)

`dynamodb_occ.qnt` is a clean-room Quint specification of the runtime DynamoDB EventStore protocol implemented in `event-store-adapter-java`: optimistic concurrency control (OCC), monotonic contiguous `seq_nr`, snapshot/event consistency, concurrent conflict-and-retry, and non-atomic `BatchGetItem` snapshot reads with replay consistency. `dynamodb_occ_test.qnt` executes deterministic paths and witness reachability tests against the model.

Unlike dynamic-range specs that fail Apalache's constant-bound requirement (`Expected a constant integer expression`), `dynamodb_occ.qnt` is designed for both random simulation (`quint run`) and Apalache symbolic bounded model checking (`quint verify`) by using static constant bounds (`1.to(MAX_SEQ)`), flat integer event keys (`a * (MAX_SEQ + 1) + seqNr`), fixed-width `SeqBits` bitvectors (`MAX_SEQ <= 5`), and independent `var` state variables (enabling Apalache `UNCHANGED` frame pruning).

## Criterion 1: Real-System Correspondence

`event-store-adapter-java` exposes `EventStore<P, A>` and `AsyncEventStore<P, A>` via `DynamoDbEventStore.create` and `DynamoDbEventStore.createAsync` (`dynamodb/src/main/java/.../dynamodb/DynamoDbEventStore.java`, backed by `Synchronous` and `Asynchronous`), delegating write preparation/classification to `DynamoDbEventWrite`, journal queries to `DynamoDbEventRead`, snapshot reads to `DynamoDbSnapshotRead`, and input validation to `EventStoreInputValidation` / `Validation` (`core/src/main/java/.../core/`). The wire protocol is verified by `conformance/dynamodb/*.json`.

### State Variables

| Model State Variable | Real DynamoDB / Java Implementation Correspondence |
|---|---|
| `journal: int -> int` (`eventKey(aid, seq_nr) -> eventId`) | `journal` table (`PK=aid (S)`, `SK=seq_nr (N)`): `DynamoDbEventWrite.eventWrites` Put, `DynamoDbEventRead.prepare` Query (`conformance/dynamodb/layout.json`) |
| `headSeq: aid -> int`, `headLastEventId: aid -> int` | `head` table (`PK=aid (S)`, `seq_nr (N)` serves as both current head and OCC version token, `events (L)`): `DynamoDbEventWrite.eventWrites` Put/Update (`0` = absent) |
| `snapSeq: aid -> int`, `snapBits: aid -> SeqBits` | `snapshot` table current item (`PK=aid (S)`, `SK=skey (N)=0`, `seq_nr (N)`, `payload (B)`): `DynamoDbEventWrite.prepare` snapshot Put, `DynamoDbSnapshotRead` BatchGetItem (`0` = absent) |
| `writers: w -> WriterState` | Concurrent callers holding `EventStore<P, A>` / `AsyncEventStore<P, A>` and `SnapshotReadResult<A>(Optional<SnapshotEnvelope<A>>, headSeqNr)` (`SnapshotReadResult.java`) |
| `commitLog`, `commitCount`, `nextEventId`, `flags` | Ghost / specification history variables and witness flags used only by invariants and witnesses |

### Actions and DynamoDB Condition Expressions

| Model Action | Java Method & DynamoDB Request | Guard / `ConditionExpression` |
|---|---|---|
| `readHeadFirst` → `readSnapshotSecond` | `getLatestSnapshotById` → `DynamoDbSnapshotRead.read` / `readAsync` (`BatchGetItem`, `ConsistentRead=true`) | Non-atomic across `head` and `snapshot(skey=0)`; concurrent commits may interleave (`R-8`: `snap.seqNr > headSeqNr`). If `head` is absent, `ReadState.restore` returns `Optional.empty()` (`R-1`). |
| `readSnapshotFirst` → `readHeadSecond` | Same `BatchGetItem` with opposite item arrival order | Models `head` advancing ahead of `snapshot(skey=0)` (`headSeqNr > snap.seqNr`) and `R-1` when `head` is absent. |
| `readEventsSince` | `getEventsByIdSinceSeqNr` → `DynamoDbEventRead.prepare` (`Query`, `aid = :aid AND seq_nr >= :seq_nr`, `ConsistentRead=true`, `ScanIndexForward=true`) | Replays from `snapshot.seqNr() + 1` (or `1` when `SnapshotReadResult.snapshot()` is empty), matching the `SnapshotReadResult` contract. |
| `persistEvent` | `EventStore.persistEvent` / `AsyncEventStore.persistEvent` → `DynamoDbEventWrite.prepare` (`TransactWriteItems`: `journal` Put + `head` Put/Update) | `journal`: `attribute_not_exists(aid)` (composite key `(aid, seq_nr)`). `head` (`seq_nr == 1`): `attribute_not_exists(aid)` (`ReturnValuesOnConditionCheckFailure=ALL_OLD`). `head` (`seq_nr > 1`): `seq_nr = :prev` (`:prev = seq_nr - 1`, `ALL_OLD`). |
| `persistEventAndSnapshot` | `EventStore.persistEventAndSnapshot` / `AsyncEventStore.persistEventAndSnapshot` → `DynamoDbEventWrite.prepare` (`TransactWriteItems`: `journal` Put + `head` Put/Update + `snapshot(skey=0)` Put) | Same `journal` and `head` conditions + `EventStoreInputValidation.checkEventAndSnapshot` / `Validation.checkSnapshotSeqNr` (`W-9`: `snapshot.seq_nr == event.seq_nr`). `snapshot(skey=0)` Put has no condition of its own and relies on `TransactWriteItems` atomicity. |
| `retryAfterConflict` | Caller retry loop after `OptimisticLockException` (`DynamoDbEventWrite.classify` on `ConditionalCheckFailed` with `seq_nr <= oldHead`, `seq_nr == 1`, `reasons.get(0)`, or `TransactionConflict`) | Reloads from `getLatestSnapshotById` + `getEventsByIdSinceSeqNr` before re-attempting write. |
| `attemptGapWrite` | `persistEvent` with `seq_nr = head + 2` | Rejected by `head` condition (`seq_nr = :prev` / `attribute_not_exists(aid)`); classified by `DynamoDbEventWrite.classify` as `ContractViolationException("W-8")` when `seq_nr - oldHead >= 2`. |
| `attemptZeroSeqWrite` | `persistEvent` with `seq_nr = 0` | Rejected before DynamoDB call by `EventStoreInputValidation.checkEvent` / `Validation.checkSeqNr` (`W-6`). |
| `attemptMismatchedSnapshotWrite` | `persistEventAndSnapshot` with `snapshot.seq_nr != event.seq_nr` | Rejected before DynamoDB call by `EventStoreInputValidation.checkEventAndSnapshot` / `Validation.checkSnapshotSeqNr` (`W-9`). |

## Criterion 2: Assumptions, Bounds, and Out-of-Scope Boundaries

- **Model bounds**:
  - `dynamodbOcc`: `AGGREGATES = 1.to(2)`, `WRITERS = 1.to(3)`, `MAX_SEQ = 4`.
  - `dynamodbOccHighContention`: `AGGREGATES = Set(1)`, `WRITERS = 1.to(3)`, `MAX_SEQ = 5`.
  - `dynamodbOccVerify`: `AGGREGATES = Set(1)`, `WRITERS = 1.to(2)`, `MAX_SEQ = 3`, using `init` + `stepCore` (protocol read/write/retry transitions without store-no-op invalid-input rejections, registered in `quint-verify.json` for Apalache `quint verify --max-steps=5 --invariant=safety` to cover initialization and first writes).
  - `dynamodbOccContentionVerify`: Same constants, using reachable `initSeeded` (after `e1+s1` committed and both writers loaded `seq=1`) + `stepCore`, registered in `quint-verify.json` (`--max-steps=4 --invariant=safety`) to reach concurrent stale-writer conflicts (2 steps) and non-empty replay after a committed event (4 steps).
  - `dynamodbOccRetryVerify`: Same constants, using reachable `initAfterConflict` (after `w1` committed `e2` and `w2` hit `OptimisticLock` into `Conflict`) + `stepCore`, registered in `quint-verify.json` (`--max-steps=4 --invariant=safety`) to reach non-empty replay (3 steps) and post-conflict retry commit success (`wConflictThenRetrySucceeded`, 4 steps).
  - Random exploration: `STEPS = 30`, `SEED = 7`, `500` samples in `run-quint.sh ci`, `3000` samples in `run-quint.sh full`.
- **Assumptions**:
  - Single-item reads (`head`, `snapshot(skey=0)`) and `journal` queries use `ConsistentRead = true` (matches `DY-9`, `DY-10`, `DY-11`).
  - `TransactWriteItems` provides serializable all-or-nothing atomicity across `journal`, `head`, and `snapshot(skey=0)` in the positive instances.
  - Event payloads are abstracted as unique monotonic integer IDs in `journal` / `commitLog`; snapshot and restored writer coverage is tracked as exact `SeqBits` bitvectors over `1..MAX_SEQ` (`MAX_SEQ <= 5`) so any missing or skipped sequence is immediately observable.
- **Intentionally unmodeled (out of scope)**:
  - **S3 payload offloading**: Deferred to a dedicated Tier 2 model.
  - **Snapshot retention and TTL** (`DynamoDbSnapshotRetention`, `skey = seq_nr` history items, `active_history_seq_nr` GSI, `ttl`): Runs best-effort after transaction commit and cannot alter commit outcome or `skey = 0` current snapshot state (`conformance/dynamodb/retention.json`).
  - **Network partitions / indeterminate commit outcomes** (timeout after server commit, SDK transport retries): `DynamoDbEventStore` maps non-cancellation transport failures directly to `StorageException` without client-side idempotency tokens.
  - **Item size limits (`DynamoDbItemSize` 400KB), `Query` pagination (`LastEvaluatedKey`), `BatchGetItem` retry backoff (`Sleeper`), `__config__` initialization (`DynamoDbConfigurationInitializer`), `occurred_at` wall-clock timestamps, and serializer failures**: Orthogonally covered by `conformance/dynamodb/{configuration,item-shapes,read,write-errors}.json`.

## Criterion 3: Positive Invariants, Negative Mutations, and Witness Reachability

### Positive Invariants (`safety`)

1. `seqNrMonotonicAndContiguous` (I1): `headStepBroken == false`; when `headSeq[a] > 0`, `headSeq[a] <= MAX_SEQ` and `journal` keys for `a` equal `1..headSeq[a]` (no gaps, no orphans). When `headSeq[a] == 0`, `journal` and `snapshot` for `a` are empty.
2. `noDuplicateOrOverwrite` (I2): `journalOverwritten == false`, and every stored `journal[eventKey(a, k)]` matches the immutable `commitLog[eventKey(a, k)]`.
3. `snapshotConsistentWithJournal` (I3): `snapMonoBroken == false`; when `snapSeq[a] > 0`, `headSeq[a] > 0`, `snapSeq[a] <= headSeq[a]`, and `snapBits[a]` equals `prefixBits(snapSeq[a])` and is a subset of `journal` for `a`.
4. `headMatchesLatestJournal` (I4): `headSeq[a] == maxJournalSeqOf(journal, a)` and `journal[eventKey(a, headSeq[a])] == headLastEventId[a]`.
5. `replayConsistency` (I5): Every writer in `ReadyToWrite` holds `loadedBits == prefixBits(loadedSeqNr)` with `0 <= loadedSeqNr <= commitCount[a]` (even after non-atomic `R-8` reads where `observedSnapSeq > observedHeadSeq`), and combining current `snapBits[a]` with `journal` from `snapSeq[a] + 1` equals `prefixBits(commitCount[a])`.
6. `occLinearizable` (I6): `commitCount[a] == headSeq[a]` (no lost updates under concurrent writers).

### Negative Mutation Instances (Non-Vacuity Proofs)

| Negative Instance | Disabled Safeguard | Expected Violated Invariant |
|---|---|---|
| `noHeadOccCheck` | `CHECK_HEAD_OCC = false` (drops `head` `ConditionExpression`) | `seqNrMonotonicAndContiguous` |
| `noJournalNotExists` | `CHECK_HEAD_OCC = false`, `CHECK_JOURNAL_NOT_EXISTS = false` (drops `journal` `attribute_not_exists(aid)`) | `noDuplicateOrOverwrite` |
| `noSnapshotSeqCheck` | `CHECK_SNAPSHOT_SEQ_MATCH = false` (drops `W-9` check) | `snapshotConsistentWithJournal` |
| `nonAtomicWrite` | `ATOMIC_TX = false` (allows partial `journal` write when `head` fails) | `seqNrMonotonicAndContiguous` |
| `replayFromHeadBug` | `REPLAY_FROM_SNAP_PLUS_ONE = false` (replays from `headSeqNr + 1` instead of `snapshot.seqNr + 1`) | `replayConsistency` |

### Witnesses and Path Tests (`dynamodb_occ_test.qnt`)

`dynamodbOccPathsTest` exercises all actions and reaches all 8 witnesses (`wEventOnlyCommitted`, `wEventAndSnapCommitted`, `wConflictObserved`, `wConflictThenRetrySucceeded`, `wSnapAheadOfHeadObserved`, `wGapRejected`, `wInvalidInputRejected`, `wReplayCompleted`), including conformance scenarios `R-1`, `R-8` (`dynamodb-snapshot-ahead-of-head`), `W-6`, `W-8`, `W-9`, and `DY-19`.

`dynamodbOccVerifyPathsTest` proves that `initSeeded` and `initAfterConflict` are exact reachable states from `init`, and verifies that concurrent conflict (2 steps), non-empty replay (4 steps), and post-conflict retry commit success (4 steps) are reachable within the `max_steps` bounds configured in `quint-verify.json`.

## Criterion 4: CI Integration

- **Random simulation & path tests**: `.github/quint/run-quint.sh` executes `dynamodb_occ.qnt` and `dynamodb_occ_test.qnt` alongside `release_path.qnt` in both `ci` (500 samples, invoked by `.github/workflows/ci.yml`'s `Check the release model` job with a 5-minute timeout) and `full` (default 3000 samples). In `ci` mode it also typechecks `dynamodb_occ_mbt.qnt`; in `full` mode it simulates `dynamodbOccMbt` and `dynamodbOccMbtHighContention`.
- **Apalache symbolic verification**: `quint-verify.json` registers `dynamodbOccVerify` (`max_steps: 5`, `timeout_sec: 300`), `dynamodbOccContentionVerify` (`max_steps: 4`, `timeout_sec: 300`), and `dynamodbOccRetryVerify` (`max_steps: 4`, `timeout_sec: 300`), executed by `.github/workflows/quint-verify.yml`.
- **Java ITF trace replay MBT**: `dynamodb_occ_mbt.qnt` wraps `dynamodb_occ.qnt` via qualified import (`module dynamodb_occ_mbt`) without modifying the base spec, exposing `dynamodbOccMbt` (2 aggregates, 3 writers, `MAX_SEQ = 4`) and `dynamodbOccMbtHighContention` (1 aggregate, 3 writers, `MAX_SEQ = 5`) with single-step atomic snapshot reads (`readLatestSnapshot` / `retryReadLatestSnapshot`) matching Memory and SQLite public APIs. Run locally with `./gradlew quintMbtTest` (requires `quint 0.32.0`, configurable via `QUINT_CMD` / `-Dquint.cmd` and `QUINT_HOME` / `-Dquint.home`). In Quint `0.32.0`, `trace_<seq>.itf.json` ranks traces by `best_traces` quality rather than sample ID; the reproducibility unit is the full run with identical `quint 0.32.0`, `--main`, `--seed`, `--max-steps`, `--max-samples`, and `--n-traces`. The `quint-mbt` CI job runs this suite against Memory (sync/async) and SQLite (sync/async/offloaded) plus three negative-control fault-injection tests.
