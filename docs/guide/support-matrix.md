# Support Matrix, DDL Policy & Reconciliation Contract

This guide defines the v0.9 verification verdict taxonomy, MySQL version / primary-key / data-type compatibility matrix, fail-closed online DDL and task-lifecycle rules, and row-level reconciliation & failure archival rules.

Related guides: [Architecture & Sequence Flows](architecture.md) · [Consistency & Recovery Contract](consistency.md) · [Configuration Reference](configuration.md) · [v0.9 Freeze Manifest](../releases/v0.9-freeze.md) · [Evidence Index](../releases/evidence-index.csv)

---

## 1. Evidence Grades & Support Scope (A3.1)

### 1.1 Mandatory Verification Verdict Taxonomy

Every scenario in [`docs/releases/evidence-index.csv`](../releases/evidence-index.csv) and every release report MUST use exactly one of the following verdicts:

| Verdict | Meaning |
| :--- | :--- |
| `passed` | Executed end-to-end on the frozen v0.9 candidate SHA & image digest with complete raw artifacts, confirmed fault trigger (when applicable), zero tolerance defects, and verified field-level reconciliation. |
| `failed` | Executed and violated any correctness, isolation, retention, or rejection invariant. Original artifacts MUST remain archived under their immutable `runId`. |
| `evidence_incomplete` | Executed partially or lacked required proof (for example: fault injection missed its cut point, `D` / `J` / `L` positions were unobservable, or only an aggregate hash was checked without agreed field-level comparison). Never promoted to `passed`. |
| `external_blocked` | Could not run due to environment/infrastructure constraints (for example: single-node cluster blocking cross-node takeover, or missing isolated PostgreSQL/Iceberg cluster). |
| `pending_live_execution` | Contract, unit tests, and fixtures are defined in the repository, but live 3-DB cluster execution on the frozen v0.9 candidate has not yet been run. |

**Zero-Tolerance Invariants**:
- Missing rows = `0`, extra rows = `0`, mismatched values = `0`, barrier/floor violations = `0`, concurrent active writers = `0`, lost acknowledged records = `0`.
- Unsupported inputs pass **only** when the system rejects them fail-closed, preserves prior progress, and produces zero miswrites on the Target DB.
- Safe fail-closed pause (`PAUSED`) and automatic recovery (`STREAMING`) are tracked separately and MUST NOT be conflated.

### 1.2 Scope Separation & Historical Baseline Traceability

Historical measurements committed to the repository are bound to their exact prior Git SHAs and **never substitute** for v0.9 candidate live verification:

| Engine / Dialect Scope | Target Release Tier | Historical Reference (Non-v0.9) | v0.9 Candidate Live Status |
| :--- | :--- | :--- | :--- |
| **MySQL 8.0 -> MySQL 8.0 (`stable` profile, MySQL `L`, EventSourced `J`)** | **Primary Default Freeze Path** | `6fe4c32` (10k empty cold-start `coldbc75b05a`), `b33fd88` (36 local equal-resource runs), `2026-12-09` failover log, `2026-12-12` target restart (`102` rows) | `pending_live_execution` (must be re-verified on isolated 3-DB v0.9 candidate) |
| **PostgreSQL 14+ Source (`test_decoding`, CTID snapshot)** | Separate Qualification (`S01`) | `a7b611a` / `coldbc75b05a` local PG 16.16 unit/DB tests (3 cases; no legacy profile/slot handover tested) | `pending_live_execution` (default MySQL results NEVER inherited) |
| **PostgreSQL Target Sink (`UNNEST`, `ON CONFLICT`)** | Separate Qualification (`S02`) | Unit/local sink tests (`PostgresSinkApplyEngine`) | `pending_live_execution` (SQL, replay dedup, and end-to-end routing verified separately) |
| **Apache Iceberg Sink (Format v2, equality deletes)** | Separate Qualification (`S03`) | Module tests (`iceberg/`) | `pending_live_execution` (must be discoverable and readable by an independent engine with exact net values after deletes) |
| **`pekko-wal` Primary Log (`experimental` profile)** | Separate Qualification (`E01–E02`) | `b33fd88` local container throughput runs; `ff0e1f2` unit specs for `WF` / `WF2` & follower `commitSeq` | `pending_live_execution` (`WF` / transitional / `WF2` compatibility and 3-replica quorum loss must be verified) |

---

## 2. MySQL Version, Primary Key & Data Type Compatibility Matrix (A3.2)

Baseline requirements enforced by startup admission and [`BootstrapSchemaCompatibility.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/BootstrapSchemaCompatibility.scala):
- **Drivers & Engine**: MySQL Connector/J `8.0.33`, Debezium `3.6.1.Final`, InnoDB on Source/State/Target, `binlog_format = ROW`, `binlog_row_image = FULL`, `binlog_order_commits = 1`.
- **Three-Instance Separation**: Source, State, and Target MySQL instances MUST report three distinct `@@server_uuid` values and record exact minor version, container image digest, timezone, and character set / collation independently.

| Dimension / Type | Recommended Boundary Fixture | Verification Criterion & Reconciliation Rule | Bootstrap | Streaming | Restart | Rejection / Restriction | v0.9 Live Status |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **MySQL Baseline** | Separate Source / State / Target instances (`8.0.x`), explicit `business` target | Distinct `@@server_uuid` across all 3 DBs; InnoDB + `ROW`/`FULL` verified | Required | Required | Required | Fails closed on shared Source/State UUID or `STATE_AND_TARGET_SHARE_AN_INSTANCE` | `pending_live_execution` |
| **Single Primary Key** | Signed/unsigned extremes, sparse non-contiguous IDs, PK migration (`UPDATE pk = old -> new`) | Zero stale old keys, zero overwritten rows, zero integer truncation (`pk.d + pk.c` atomic group) | Supported (parallel chunks) | Supported (`DualLaneBarrier` / serial) | Supported | — | `pending_live_execution` |
| **Composite Primary Key** | Shared leading prefix spanning multiple chunk/page boundaries `(a, b)` | Exact row-constructor pagination (`(a, b) > (?, ?)`), zero duplicate or skipped rows across page cuts | Supported (tuple split) | Supported (serial if non-integral col) | Supported | Falls back to serial apply when any PK column is non-integral | `pending_live_execution` |
| **Table Without Primary Key** | Two identical non-PK rows | Must be rejected or skipped before admission—never silently deduplicated or corrupted | Rejected / Skipped | Not supported | N/A | Batch discovery skips (`skippedNoPrimaryKey`); direct admission fails closed | `pending_live_execution` |
| **Secondary `UNIQUE` Key** | `DELETE(id=1, u='k')` followed by `INSERT(id=2, u='k')` across parallel channels | Source commit order preserved; zero `1062 Duplicate entry` and zero silent overwrite | Supported | Supported (`CausalitySlotDetector` in `sub-span`; `bucketed` falls back to `serial`) | Supported | Fails closed if unique-index discovery cannot inspect table metadata | `pending_live_execution` |
| **`NULL` vs. Empty String / Empty Binary** | `NULL`, `''` (`VARCHAR`), `X''` (`VARBINARY`) in adjacent rows | Four-stage comparison (Bootstrap / Streaming / Restart / Final) distinguishes `NULL` from `''` and `X''` | Supported | Supported | Supported | — | `pending_live_execution` |
| **`BIGINT UNSIGNED`** | `0`, `2^63` (`9223372036854775808`), `2^64 - 1` (`18446744073709551615`) | High bit never wraps negative; never passes through IEEE-754 `Double` | Supported | Supported | Supported | Online DDL evolution on unsigned columns currently rejected (`UNSIGNED_COLUMN_UNSUPPORTED`) | `pending_live_execution` |
| **`DECIMAL(30, 8)`** | Large positive, negative, and trailing-zero `0.01000000` | Compared at declared precision & scale (`BigDecimal` / canonical string); zero implicit float conversion | Supported | Supported | Supported | — | `pending_live_execution` |
| **`BIT(n)`** | `BIT(1)`, `BIT(9)`, `BIT(64)` with leading/trailing set bits | Preserves declared bit width and leading bits; reconciled byte-for-byte via `HEX(col)` (`MultiBitColumnSpec` in local DB tests) | Supported | Supported | Supported | Lossy target column conversion fails closed (`schema_incompatible`) | `pending_live_execution` |
| **`VARBINARY` & `BLOB`** | `VARBINARY` containing `0x00` and `0xFF`, `BLOB` / `MEDIUMBLOB` | Byte length and `HEX(col)` match identically | Supported | Supported | Supported | — | `pending_live_execution` |
| **Text (`UTF8MB4`) & Collations** | Multi-byte CJK, 4-byte emoji (UTF-8MB4), trailing spaces `'abc '` vs `'abc'`, case-sensitive vs CI collations | Reconcile using binary/hex (`HEX(col)`) in addition to SQL equality; non-integral PKs run serially to avoid collation divergence | Supported | Supported (serial for text PKs) | Supported | Charset evolution fails closed (`CHARSET_CHANGED`) | `pending_live_execution` |
| **`TIMESTAMP(6)` & `DATETIME(6)`** | Microsecond precision (`.123456`), leap day (`2024-02-29`), two distinct session/server timezones | `TIMESTAMP(6)` compared as UTC instant; `DATETIME(6)` compared as local calendar value; microsecond precision preserved | Supported | Supported | Supported | — | `pending_live_execution` |
| **`JSON`** | Nested objects, ordered arrays `[1,2,3]`, JSON `null` vs SQL `NULL`, exact big numbers | Reconciled under canonical JSON equivalence preserving array element order and distinguishing SQL `NULL` from JSON `null` | Supported | Supported | Supported | — | `pending_live_execution` |

---

## 3. Online DDL Whitelist vs. Fail-Closed Rejection & Task Lifecycle (A3.3)

### 3.1 Online DDL Policy Matrix (`CdcSchemaEvolution.scala`)

[`CdcSchemaEvolution.scala`](../../common/src/main/scala/cn/xuyinyin/magic/cdc/schema/CdcSchemaEvolution.scala) and [`OnlineDdlTableGraphEvolver.scala`](../../worker/src/main/scala/cn/xuyinyin/magic/cdc/worker/bootstrap/mysql/OnlineDdlTableGraphEvolver.scala) implement fail-closed schema planning. Default `SchemaEvolutionPolicy()` enables `allowAddNullableColumn`, `allowAddDefaultColumn`, `allowTypeWidening`, `allowRelaxNullability`, and `onlineAlgorithm = true` (`ALGORITHM=INPLACE, LOCK=NONE`), while disabling `allowDropColumn = false` and `explicitRenames = Map.empty`.

> [!NOTE]
> `TableCdcGraph` defaults to `TableGraphSchemaEvolver.NoOp` unless `OnlineDdlTableGraphEvolver` is wired in the active session factory. Always record the effective wired evolver in the test report.

| DDL Operation | Bootstrap (Mid-Snapshot) | Streaming (`OnlineDdlTableGraphEvolver`) | Restart / Recovery | Default Decision & Rejection Code | Required Target Evidence |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`ADD COLUMN ... NULL`** | Fails closed / resync if schema changes across snapshot read (`ER_TABLE_DEF_CHANGED` / schema mismatch) | **Allowed** (`ALTER TABLE ... ADD COLUMN ... NULL`) | Idempotent (`CdcSchemaEvolutionExecutor` skips existing column) | Allowed (`allowAddNullableColumn = true`) | Historical rows `NULL`; new rows carry value; audit row in `pekko_cdc_schema_evolutions_v1` |
| **`ADD COLUMN ... NOT NULL DEFAULT v`** | Same as above | **Allowed** (`ALTER TABLE ... ADD COLUMN ... NOT NULL DEFAULT v`) | Idempotent | Allowed (`allowAddDefaultColumn = true`) | Historical rows receive default `v`; new rows carry explicit value |
| **`ADD COLUMN ... NOT NULL` (no default)** | Fail-closed pause | **Rejected** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` until operator action | Rejected: `ADD_NOT_NULL_WITHOUT_DEFAULT:<col>` | Target schema unchanged; zero miswrites; sibling tables unaffected |
| **Safe Type Widening** (`TINYINT->SMALLINT->INT->BIGINT`, `VARCHAR(8)->VARCHAR(64)`, `DECIMAL(p,s)->DECIMAL(p',s)` with `p'>p`, `FLOAT/REAL->DOUBLE`) | Fail-closed if mid-snapshot | **Allowed** (`ALTER TABLE ... MODIFY COLUMN ...`) | Idempotent | Allowed (`allowTypeWidening = true`) | Pre-DDL and post-DDL boundary values verified; do NOT extrapolate to unlisted types |
| **Type Narrowing / Incompatible Change** (e.g., `VARCHAR(64)->VARCHAR(8)`, scale change) | Fail-closed pause | **Rejected** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` | Rejected: `INCOMPATIBLE_TYPE_CHANGE:<col>` | Zero silent truncation on Target DB; exact rejection cursor recorded |
| **`DROP COLUMN` (non-PK)** | Fail-closed pause | **Rejected by default** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` | Rejected: `DROP_COLUMN_DISABLED:<col>` | Target retains column without miswrites; sibling tables keep streaming (`0` restarts) |
| **Primary Key Change / Drop / Rename / Nullable** | Fail-closed pause | **Always Rejected** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` | Rejected: `PRIMARY_KEY_CHANGED`, `CANNOT_DROP_PRIMARY_KEY`, `CANNOT_RENAME_PRIMARY_KEY`, `PRIMARY_KEY_CANNOT_BE_NULLABLE` | Zero target DDL or DML applied after incompatible DDL boundary |
| **`RENAME COLUMN` (unmapped vs. explicit map)** | Fail-closed pause | Unmapped **Rejected** (never guessed as rename; hits `DROP_COLUMN_DISABLED`); explicit non-PK map **Allowed** | Idempotent (`existingCols` check) | Rejected unless listed in `policy.explicitRenames` | Zero guessed column mappings |
| **Nullability Relax (`NOT NULL -> NULL`)** | Fail-closed if mid-snapshot | **Allowed** (non-PK only) | Idempotent | Allowed (`allowRelaxNullability = true`) | Subsequent `NULL` writes accepted |
| **Nullability Tighten (`NULL -> NOT NULL`)** | Fail-closed pause | **Always Rejected** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` | Rejected: `NULLABILITY_TIGHTENED:<col>` | Existing `NULL` rows untouched; zero miswrites |
| **Charset Change / Generated / Unsigned Column Evolution** | Fail-closed pause | **Always Rejected** (`PAUSED`, `schema_incompatible`) | Remains `PAUSED` | Rejected: `CHARSET_CHANGED`, `GENERATED_COLUMN_UNSUPPORTED`, `UNSIGNED_COLUMN_UNSUPPORTED` | Target unchanged; exact rejection reason persisted in `failure_detail` |

### 3.2 Task Lifecycle, Conflict & Resubscription Matrix (`CdcTaskStore.scala`)

| Control Action | Precondition | Expected Outcome | Rejection / Isolation Guarantee |
| :--- | :--- | :--- | :--- |
| **Idempotent retry** (`POST /api/v1/cdc-tasks`) | Same `(captureId, requestId)` AND identical `definitionFingerprint` | Returns existing task (`created = false`), zero duplicate task or subscription created | Verified under `FOR UPDATE OF t` row lock |
| **Conflicting reuse** (`POST /api/v1/cdc-tasks`) | Same `(captureId, requestId)` with any altered field (e.g., `targetTable`) | Rejected with `CONFLICT` | Original task continues undisturbed |
| **Duplicate generation** (`POST /api/v1/cdc-tasks`) | Different `requestId` targeting same `(captureId, table, generation)` | Rejected with `CONFLICT` | Enforced by SQL check + `UNIQUE(capture_id, table_name, generation)` |
| **Batch idempotency** (`POST /api/v1/cdc-task-batches`) | Same `Idempotency-Key` with different batch definition in same capture | HTTP `409 Conflict` | Identical definition returns original `jobId` |
| **Cancel in `B_PENDING`** | Task cancelled before `B` is bound in `L` | `capture.cancelPending(id)` -> `CANCELED` -> `target.releaseOwnership()` | No `STOP` marker needed; target claim released cleanly |
| **Cancel in `CAPTURE_READY` / `STREAMING`** | Active subscription | `capture.unsubscribe(id)` -> `STOP` marker -> `K` bound -> drain remaining groups through `K` -> `CANCELED` -> `target.releaseOwnership()` | `CAPTURE_STOPPED` consumer row kept until terminal `CANCELED` |
| **Resync / Resubscribe** (`POST /api/v1/cdc-tasks/{taskId}/resync`) | Previous generation cancelled or replaced | Allocates next `generation` with fresh `taskId` / `subscriptionId` | Old generation's callbacks, receipts, and `TableActor` messages cannot advance or acknowledge the new generation |

---

## 4. Reconciliation & Failure Archival Specification (A3.4)

### 4.1 Four Defect Classes & Canonicalization Rules

Every verification run (`V01–V04` and `M01–M11`) MUST classify discrepancies into four mutually exclusive defect classes:

1. **Class 1 — Missing Row (`V01`)**: Primary key present in Source at the verification cut, absent from Target.
2. **Class 2 — Extra Row (`V02`)**: Primary key present in Target, absent from Source (including leaked old primary keys after PK migration).
3. **Class 3 — Column Value Mismatch (`V03`)**: Primary key present in both, but one or more columns differ after type-aware canonicalization:
   - Binary / `BIT` / text under CI or pad collations: compare `HEX(col)` alongside SQL value and explicit `IS NULL` sentinel.
   - `DECIMAL`: compare exact decimal string at declared scale (`BigDecimal`), never floating-point approximation.
   - `TIMESTAMP(6)`: normalize both connections to UTC (`connectionTimeZone=UTC`) and compare exact instant to microseconds.
   - `DATETIME(6)`: compare verbatim calendar string to microseconds without timezone shift.
   - `JSON`: canonicalize object key order while strictly preserving array order, numeric precision, and SQL `NULL` vs JSON `null`.
4. **Class 4 — Order, Constraint, or Barrier Violation (`V04`)**: Duplicate side effects, secondary unique constraint violation, out-of-order `J` advancement past an uncommitted hole, `L` GC reclaiming below `LEAST(observed_floor, journal_floor)`, or two concurrent active writers—even if final-state hashes match.

### 4.2 First-Diff Capture & Immutable Failure Archival

- **First-Diff Artifact**: On the first detected mismatch, the verifier MUST immediately emit `first_diff.json` capturing `runId`, `table`, `cutFenceSequence`, `defectClass`, `primaryKey`, `columnName`, `sourceCanonical`, `targetCanonical`, `sourceHex`, `targetHex`, and the last observed `D / L / J / T` coordinates.
- **Immutable Archival Policy**:
  - Every test execution receives a unique UTC-prefixed `runId` (e.g., `20261215T170000Z-m05-r1`) stored under an immutable evidence directory.
  - **Failed runs MUST NEVER be overwritten or deleted.** Re-running after a fix or transient infrastructure issue allocates a new `runId` (`-r2`, `-r3`) while keeping the original failure archive linked in [`docs/releases/evidence-index.csv`](../releases/evidence-index.csv).
  - **Fault-Injection Hit Verification**: If a chaos/fault script fails to hit its target cut point (e.g., pod killed after commit already flushed), the run MUST be marked `evidence_incomplete`—never `passed`.
  - **Secret Redaction**: All archived configs, YAML manifests, logs, and SQL dumps MUST redact passwords, tokens, and private keys before archival.
