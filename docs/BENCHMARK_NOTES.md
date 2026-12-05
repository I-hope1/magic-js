# MagicJS vs GraalJS Benchmark Notes (2026-12-04)

## Positioning Across Three Embedding Modes

| Embedding Mode | MagicJS vs GraalJS (Oracle GraalVM 21, 2-core) | Notes |
| --- | --- | --- |
| **One-shot process / CLI** (includes fresh GraalJS `Engine` init) | **MagicJS ~3.5–5.7× faster** | Worst-case for GraalJS (`Engine` init dominates); see §2 |
| **Per-request new `Context`** (GraalJS shared `Engine` + cached `Source`) | **GraalJS 3.7–32.3× faster** | MagicJS re-defines classes & runs cold per `eval`; see §3 |
| **Long-lived or pooled `Context`** | Pure JS steady state: **GraalJS ~2.7× faster**; Java interop (Graal JIT): **MagicJS ~7–19× faster** (C2: `i01b` tied, `i03` 10.8× faster) | See §1 & §4 |

**Summary**: MagicJS fits short-lived processes (including fresh `Engine` init) and Java-interop-heavy long-lived/pooled contexts; it is **not suited for multi-tenant services that create a fresh `Context` per request** (where GraalJS shared-`Engine` leads by 3.7–32×).

## Test Environment & Scope Caveats
- **Host**: 2-core `x86_64` Linux container (`nproc=2`). Sequential cold-start runs showed ~30 ms host drift (`249 ms` vs `280 ms`), and cross-session container restarts showed up to ~35% absolute throughput drift (`r10` `489 us` vs `311 us`, confirmed by same-session A/B `5496f99` `310.8 ± 7.6 us` vs `251b95d` `321.0 ± 10.6 us`). **Only same-session interleaved A/B comparisons are valid.**
- **JDK**: Oracle GraalVM `21.0.12+7-LTS-jvmci-23.1-b96` (default Graal JIT, and HotSpot C2 via `-XX:-UseJVMCICompiler`); GraalJS `23.1.13`.
- **Scope Caveats**:
  - All results come from one **2-core** host and one **GraalVM 21** release. Both Graal JIT's `NESTED_FANOUT_LIMIT=0` and C2's `NESTED_FANOUT_LIMIT=6` defaults require **multi-core re-verification**.
  - These benchmarks measure speed within MagicJS's supported JS subset and do **not** measure full ECMAScript specification coverage (Test262 pass rate / missing language features).
- **Manual Workflow Only (Do NOT add to CI)**: Run manually via `scripts/run_jmh_clean.sh` (0 live Java processes, `loadavg1 <= 2.5`, `-foe true`) and `scripts/run_cold_median.sh`, archiving `-rf json` under `benchmarks/results/<date>/`.

## Key Findings

### 1. Java Interop (`JavaInteropJmhBench` & `JavaInteropExtraJmhBench`, `-f 3 -prof gc`)
- **Fields + Instance/Static Methods (`i01` single bean / `i01b` 64 escaping `HostBean`s + `double[5000]` sink)**:
  - **Graal JIT**: MagicJS `3.95 ± 0.02 us/op` (`i01`, `0.2 B/op`) and `11.14 ± 0.08 us/op` (`i01b`, `0.3 B/op`) vs GraalJS `50.18 ± 0.41 us/op` (`i01`) and `85.36 ± 11.09 us/op` (`i01b`, `120.1 KB/op`) — **MagicJS ~7–13× faster on Graal JIT** (escape analysis still removes most boxing on `i01b`).
  - **HotSpot C2**: MagicJS `26.97 ± 1.85 us/op` (`i01`, `120 KB/op`) and `70.37 ± 10.18 us/op` (`i01b`, `4.7 KB/op`) — on the escaping `i01b` variant, **no significant difference vs GraalJS** (`70.4 ± 10.2` vs `85.4 ± 11.1 us/op`, overlapping 99.9% CI).
- **`ArrayList<Double>` + `HashMap<String, Double>` (`i02`)**: MagicJS Graal `107.0 ± 10.1 us/op` / C2 `113.1 ± 9.1 us/op` vs GraalJS `112.3 ± 12.1 us/op` — **tied** (JDK generic `Double` collection floor ~123 KB/op).
- **Java Lambda + JS→Java Callback (`i03`)**: MagicJS Graal `4.34 ± 0.07 us/op` (`760 B/op`) / C2 `7.59 ± 0.65 us/op` (`12.9 KB/op`) vs GraalJS `82.34 ± 10.23 us/op` (`368.9 KB/op`) — **19.0× faster on Graal JIT**, **10.8× on C2**.

### 2. Cold Start: Worst-Case Fresh `Engine` vs Shared-`Engine` Multi-Tenant
- **Worst-case (includes fresh GraalJS `Engine` init, e.g. CLI / one-shot JVM; caveat: GraalJS initializes the full ECMAScript built-in surface including `Intl`, `Temporal`, `Map`/`Set`, `TypedArray`, whereas MagicJS initializes a much smaller subset, so startup costs are not strictly apples-to-apples; steady-state numbers must also be re-checked as missing `TypeError`/spec checks are added)**:
  - JMH `SingleShot` (`-f 5`, includes `Engine` init): MagicJS **2.3–5.7× faster** (`188–660 ms` vs GraalJS `1011–1504 ms`).
  - Whole-process wall-clock median (`n=10`, `i01`, includes `Engine` init): MagicJS `369.6 ms` vs GraalJS `1295.0 ms` (**3.50× faster**).
  - Adaptive `fanout` MXBean cost (interleaved 2×2, `n=20`, `benchmarks/results/2026-12-04/cold_2x2_interleaved.txt`): **+8.6 ms** one-time on JVMCI JDKs (`285.5` vs `276.9 ms`); **0 ms** on non-JVMCI JDKs (`jdk.internal.vm.ci.enabled` fast-path) or when `-Dmagic.js.nested.fanout.limit` is explicitly set.
- **Shared-`Engine` + Cached `Source` (multi-tenant per-request new `Context`)**:
  - `ctx_new_i01`: GraalJS **`0.575 ± 0.284 ms/op`** (`96.6 KB/op`) vs MagicJS `new JSContext() + eval` `2.145 ± 0.200 ms/op` (`755.6 KB/op`) — **GraalJS 3.73× faster**.
  - `ctx_new_r10` (DeltaBlue, verified `Planner.makePlan` = 5 calls on both engines): GraalJS **`2.928 ± 0.965 ms/op`** (`1.26 MB/op`) vs MagicJS `94.443 ± 8.051 ms/op` (`12.39 MB/op`) — **GraalJS 32.3× faster**.

### 3. `ctx_new_r10` 4-Stage Breakdown (`benchmarks/results/2026-12-04/ctx_new_r10_breakdown.txt`)
Warm-JVM breakdown (`n=20`, median total `82.52 ms`):
- Stage 1 (`new JSContext()`): **`0.01 ms` (0.0%)**
- Stage 2 (`JSLexer + JSParser`): **`1.94 ms` (2.4%)**
- Stage 3 (`JSCompiler.compile + defineClass`): **`22.62 ms` (27.4%)**
- Stage 4a (`script.run(ctx)` top-level): **`6.18 ms` (7.5%)**
- Stage 4b (first cold `deltaBlue()` on freshly defined classes): **`50.94 ms` (61.7%, 2-core host)** — `async-profiler (itimer)` confirms CPU is dominated by libgraal repeatedly compiling newly defined `MagicJSFunction_*` classes + `I2C/C2I` adapters. *2-core confounder*: libgraal compiler threads contend with the worker thread on 2 cores, so 61.7% likely overstates pure cold-execution share relative to multi-core hosts (directional conclusion unchanged).
- Same-`JSContext` repeated `eval` + `deltaBlue()`: **`85.48 ms`** (skipping `new JSContext()` saves 0 ms).
- Fresh `JSContext` + **reused pre-compiled `JSScript`**: **`12.03 ms`** (6.9× faster than `82.5 ms`, **still ~4.1× slower than GraalJS shared-`Engine`'s `2.93 ms`**).
- **Design conclusion**: Even full cross-context reuse of already-defined classes (`12.0 ms`, before adding any state-isolation overhead) **cannot match GraalJS shared-`Engine` (`2.93 ms`)**, while caching only AST/bytecode leaves Stage 4 untouched. Cross-context class sharing is therefore **not worth pursuing**; MagicJS is explicitly scoped out of per-request new-context multi-tenant services.

### 4. Pure JS Steady-State & Prototype Churn
- **Non-hoisted constructor prototype churn (`st01`)**: MagicJS Graal `16.41 ± 0.36 ms/op` / C2 `56.60 ± 0.27 ms/op` vs GraalJS `74.16 ± 3.44 ms/op` (**4.5× faster on Graal JIT**).
- **Octane DeltaBlue (`r10`, `-wi 10`)**: MagicJS Graal (`fanout=0`) `488.9 ± 18.5 us/op` / C2 (`fanout=6`) `732.9 ± 19.6 us/op` vs GraalJS `176.5 ± 14.6 us/op` (~2.77× slower on Graal JIT).

### 5. Semantic Coverage (TC39 Test262, `benchmarks/results/2026-12-04/test262/`)
- **Snapshot & Methodology**: `tc39/test262@b0f0d0972a66d8d35665c16edba725889faef15b` (2026-12-04), **stratified sample** of **3,980** expanded cases (strict + non-strict dual execution, up to 20 files/subdir across `language`, `built-ins`, `annexB`, `intl402`, `staging`; note: stratified sampling weights small subdirectories more heavily than a full 53,828-file run — report as **stratified sample pass rate**, not full-suite pass rate). JVM restarted every 500 cases and terminated immediately on timeout (`exit 124`) to prevent thread leaks; peak Metaspace `62.9 MB` (MagicJS) / `50.3 MB` (GraalJS).
- **Upfront 4-Way Failure Classification** (declared *before* running, not post-hoc `typeof === 'undefined'`):
  - **`INTENTIONALLY_UNSUPPORTED`**: `Intl` (`intl402`), `Temporal`, `Atomics`, `SharedArrayBuffer`, `ShadowRealm`, `WeakRef`, `FinalizationRegistry`, `staging`, `cross-realm`, `IsHTMLDDA`, `CanBlock`, `tail-call-optimization`, post-ES2020 stage proposals (`decorators`, `explicit-resource-management`, `iterator-helpers`, `set-methods`, etc.).
  - **`NOT_YET_IMPLEMENTED`** *(kept inside target-scope denominator — real scripts rely on these)*: `Map`, `Set`, `WeakMap`, `WeakSet`, `BigInt`, `ArrayBuffer`, `DataView`, `TypedArray`, `module`, `async-generators`, `async-iteration`.
  - **`REAL_DEFECT`**: in-scope language / built-in failures.
  - **`TIMEOUT_OR_CRASH`**: watchdog timeout (>2,000 ms) or JVM `Error` (`VerifyError`, etc.).
- **Strict Negative-Test Audit**: Enforcing separate parse vs runtime phase checking and exact JS error constructor matching caught 6 false-positive passes in `language/` from the initial loose check. Under strict checking, MagicJS currently passes **`0 / 262`** negative tests (vs GraalJS **`254 / 262`**), largely because MagicJS's parser throws plain `RuntimeException` rather than `SyntaxError`.
- **Stratified Sample Pass Rates (MagicJS vs GraalJS 23.1.13 Reference)**:
  - **MagicJS (before NPE→TypeError fix, `eb25dde`)**: **`801 / 3,980` (20.13% overall | 30.43% target-scope `[801/2,632]`)** — `INTENTIONALLY_UNSUPPORTED=1,348`, `NOT_YET_IMPLEMENTED=480`, `REAL_DEFECT=1,347`, `TIMEOUT_OR_CRASH=4`.
  - **MagicJS (after slow-path NPE→TypeError fix)**: **`867 / 3,980` (21.78% overall | 32.72% target-scope `[867/2,650]`, +66 PASS, 0 regressions)** — `INTENTIONALLY_UNSUPPORTED=1,330`, `NOT_YET_IMPLEMENTED=440`, `REAL_DEFECT=1,339`, `TIMEOUT_OR_CRASH=4` (2 `Promise.race` infinite-iterator timeouts where `Promise.race.call(BadPromise, ...)` ignores species/receiver `resolve()`, plus 2 `VerifyError: Operand stack underflow` in `JSCompiler`).
  - **GraalJS 23.1.13 ref**: **`3,063 / 3,980` (76.96% overall)**, `0` timeouts/crashes — **100.0% ES5** (`574/574`), **96.6% ES6** (`717/742`), **90.1% `language/`** (`785/871`).
- **By ES Version (feature-mapped, post-fix MagicJS vs GraalJS)**:
  - **ES5** (`n=574`, `unsup=0, nyi=0`): MagicJS **53.7%** (`308/574`) vs GraalJS **100.0%** (`574/574`)
  - **ES6** (`n=742`, `unsup=0, nyi=92`): MagicJS **24.3%** (`180/742`) vs GraalJS **96.6%** (`717/742`)
  - **ES2016–2020** (`n=260`, `nyi=216`): MagicJS **2.7%** (`7/260`) vs GraalJS **58.8%** (`153/260`)
  - **ES2021+** (`n=885`, `unsup=592, nyi=69`): MagicJS **6.3% all / 19.1% target** vs GraalJS **40.2%**
- **Accurate Scope Summary**: MagicJS currently implements **partial ES5 plus a small subset of ES6** (stratified sample: ES5 53.7%, ES6 24.3%; overall 21.8%, target-scope 32.7%). Performance comparisons against GraalJS must be read within this narrowed feature surface.
- **FULL Suite Baseline (`benchmarks/results/2026-12-04/test262-full/`, `magic-js@251b95d` frozen jar, `tc39/test262@b0f0d0972a66`, 103,180 expanded cases in 755.4 s, peak Metaspace `87.2 MB`)**:
  - **Overall**: **`20,951 / 103,180` (`20.31%`)**
  - **Immutable Target Scope** (static `76,634` cases excluding `26,546` upfront `INTENTIONALLY_UNSUPPORTED`, keeping `NOT_YET_IMPLEMENTED` in denominator): **`19,926 / 76,634` (`26.00%`)** *(note: fixed denominator drift bug where 18 passing `INTENTIONALLY_UNSUPPORTED` cases previously shifted the sample denominator from `2,632` to `2,650`)*.
  - **4-Way Failure Breakdown**: `INTENTIONALLY_UNSUPPORTED_FAILED=25,494/26,546`, `NOT_YET_IMPLEMENTED=17,333`, `REAL_DEFECT=38,722`, `TIMEOUT_OR_CRASH=680` (`562` `VerifyError: Operand stack underflow`, `92` timeouts >2,000 ms, `24` `StackOverflowError`, `2` `VerifyError: Bad type on operand stack`).
  - **By ES Version (FULL)**: **ES5 `60.4%`** (`9,200/15,221`, `unsup=0, nyi=0`), **ES6 `21.5%`** (`4,386/20,353`), **ES2016–2020 `4.6%`** (`606/13,113`), **ES2021+ `3.1%` all / `6.4%` target**, **AnnexB `19.2%`** (`264/1,377`).
  - **Top Full-Suite Defect Clusters**: `VerifyError: Operand stack underflow` (**562** JVM crashes, e.g. `(1 ^ 2) = 1;` — P0 priority); `Negative mismatch at parse: expected SyntaxError got RuntimeException` (**3,927+** cases — P1); `NoSuchMethodException` instead of JS `TypeError` (**2,075** cases); `Expected parse error SyntaxError but parse succeeded` (**1,618** cases); `Promise.race` missing receiver `this.resolve` dispatch (known open gap).
- **CI Regression Gate**: `benchmarks/results/2026-12-04/test262-full/magic_passed.txt` records all passing cases; run `scripts/run_test262.py --regression-baseline benchmarks/results/2026-12-04/test262-full/magic_passed.txt` to enforce zero regressions.

## Verified Dead-Ends & Retractions
1. **C2 inline-budget exhaustion hypothesis (Falsified + Retraction)**:
   - *Retraction*: An earlier diagnostic cited "933 `force inline` and 236 `callee is too large` rejections (including 22-byte `JSLinker::isExactShape`)" as C2 inlining truncation evidence. That log was **C1 (Tier 3) and C2 stdout interleaving**; under pure C2 (`-XX:-TieredCompilation`), `isExactShape` inlined 263/263 times. That earlier section is **withdrawn** and must not be cited.
   - Raising C2 inline flags (`MaxInlineLevel=30`, `MaxInlineSize=100`, `FreqInlineSize=1000`, `InlineSmallCode=8000`, `MaxNodeLimit=200000`) yielded **zero speedup** (`731.4 -> 762.9 us/op` on `fanout=6`, `1696.3 -> 2082.7 us/op` on `fanout=0`).
2. **`JSShape.INLINE_PROPERTY_CAPACITY` 8 → 16 (Negative)**: Eliminated prototype `overflow` in `r10`, but regressed `r10` by **+14.5%** (`566.6 -> 648.9 us/op`, non-overlapping CI).
3. **`LambdaForm` flattening prototype (Shelved)**: Shelved after C2 inline-budget exhaustion was falsified and `async-profiler` showed flat CPU distribution once `megaInvoke0` was removed.
4. **Global `[-128..127]` `Double` boxing cache (Abandoned)**: See `docs/DOUBLE_BOXING_ANALYSIS.md`.

## TODO Checklist
- [x] Run stratified **Test262** (3,980 cases, dual MagicJS/GraalJS, `test262@b0f0d0972a66`); optional full 53,828-file sweep on a multi-core machine.
- [ ] Re-verify `NESTED_FANOUT_LIMIT` (`0` vs `6` vs `12`) for both Graal JIT and C2 on a **multi-core (8+ core)** machine.
- [ ] Re-test `jdk.internal.vm.ci.enabled` / `HotSpotDiagnosticMXBean` detection and GraalJS baselines on **newer GraalVM releases (JDK 23/24/25)**.
- [ ] Optional diagnostic: split the remaining `12.0 ms` in reused-`JSScript` `ctx_new_r10` between per-context `JSShape` rebuild and IC relinking.
