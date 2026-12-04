# MagicJS vs GraalJS Benchmark Notes (2026-12-04)

## Positioning Across Three Embedding Modes

| Embedding Mode | MagicJS vs GraalJS (Oracle GraalVM 21, 2-core) | Notes |
| --- | --- | --- |
| **One-shot process / CLI** (includes fresh GraalJS `Engine` init) | **MagicJS ~3.5–5.7× faster** | Worst-case for GraalJS (`Engine` init dominates); see §2 |
| **Per-request new `Context`** (GraalJS shared `Engine` + cached `Source`) | **GraalJS 3.7–32.3× faster** | MagicJS re-defines classes & runs cold per `eval`; see §3 |
| **Long-lived or pooled `Context`** | Pure JS steady state: **GraalJS ~2.7× faster**; Java interop (Graal JIT): **MagicJS ~7–19× faster** (C2: `i01b` tied, `i03` 10.8× faster) | See §1 & §4 |

**Summary**: MagicJS fits short-lived processes (including fresh `Engine` init) and Java-interop-heavy long-lived/pooled contexts; it is **not suited for multi-tenant services that create a fresh `Context` per request** (where GraalJS shared-`Engine` leads by 3.7–32×).

## Test Environment & Scope Caveats
- **Host**: 2-core `x86_64` Linux container (`nproc=2`). Sequential cold-start runs showed ~30 ms host drift (`249 ms` vs `280 ms`), so any 10–20 ms comparison **must** be interleaved.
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
- **Worst-case (includes fresh GraalJS `Engine` init, e.g. CLI / one-shot JVM)**:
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
- **Snapshot**: `tc39/test262@b0f0d0972a66d8d35665c16edba725889faef15b` (2026-12-04), `magic-js@5496f99`, 3,980 expanded cases (strict + non-strict dual execution, deterministic uniform stratified sample of up to 20 files/subdir across `language`, `built-ins`, `annexB`, `intl402`, `staging`; JVM restarted every 500 cases, peak Metaspace `62.8 MB` MagicJS / `50.2 MB` GraalJS, watchdog `2,000 ms`).
- **Explicitly Out-of-Scope Built-ins / Features** (`UNSUPPORTED_FEATURE`, 1,830 / 3,980 = 46.0%): `Intl` (`intl402`), `Temporal`, `Atomics`, `SharedArrayBuffer`, `BigInt`, `ArrayBuffer`/`DataView`/`TypedArray`, `Map`/`Set`/`WeakMap`/`WeakSet`, `WeakRef`/`FinalizationRegistry`, `ShadowRealm`, `staging`, `module`, plus post-ES2020 proposals (`decorators`, `explicit-resource-management`, `iterator-helpers`, `set-methods`, etc.).
- **Overall & In-Scope Pass Rates (MagicJS vs GraalJS 23.1.13 Reference)**:
  - **MagicJS**: **`801 / 3,980` (20.13% overall)** | **`801 / 2,150` (37.26% in-scope)** — `UNSUPPORTED_FEATURE=1,830`, `REAL_DEFECT=1,347`, `TIMEOUT_OR_CRASH=2` (`Promise/race/resolve-throws-iterator-return-null-or-undefined.js` strict + non-strict).
  - **GraalJS 23.1.13 ref**: **`3,063 / 3,980` (76.96% overall)**, `0` timeouts/crashes (validates runner: **100.0% ES5** `[712/712]`, **95.9% ES6** `[417/435]`, **90.1% `language/`**).
- **By Directory (MagicJS in-scope / all vs GraalJS)**:
  - `language/`: MagicJS **37.5%** in-scope (32.8% all, `286/763`) vs GraalJS **90.1%** (`785/871`)
  - `built-ins/`: MagicJS **37.1%** in-scope (21.3% all, `486/1,311`) vs GraalJS **74.2%** (`1,695/2,283`)
  - `annexB/`: MagicJS **17.5%** in-scope (16.4% all, `10/57`) vs GraalJS **91.8%** (`56/61`)
  - `intl402/`: out-of-scope (`unsup=628/632`) vs GraalJS **75.9%**
  - `staging/`: out-of-scope (`unsup=118/133`) vs GraalJS **35.3%**
- **By ES Version (MagicJS in-scope vs GraalJS)**:
  - **ES5**: MagicJS **55.0%** (`318/578` in-scope; 44.7% all) vs GraalJS **100.0%** (`712/712`)
  - **ES6**: MagicJS **18.7%** (`80/428` in-scope) vs GraalJS **95.9%** (`417/435`)
  - **ES2016+**: MagicJS **28.9%** in-scope vs GraalJS **54.0%**
- **Primary In-Scope Defect Clusters**: `GeneratorFunction`/`GeneratorPrototype` (0%), `Reflect` (0%), `language/rest-parameters` (0%), `language/keywords` (0%), `null`/`undefined` method invocation throwing Java `NullPointerException` instead of JS `TypeError` (85 cases), missing early `SyntaxError` checks (53 cases), and missing own `name`/`length` property descriptors. **Implication**: MagicJS's speed advantages apply to a **restricted ES5/ES6 subset**, not full ECMAScript conformance.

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
