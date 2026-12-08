# MagicJS vs GraalJS Benchmark Notes (2026-12-04)

> Node.js (V8) 稳态性能对比、剖析证据与优化路线见 [`PERF_NODEJS_ROADMAP.md`](PERF_NODEJS_ROADMAP.md)。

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
- **Design conclusion**: Even full cross-context reuse of already-defined classes (`12.0 ms`, before adding any state-isolation overhead) **cannot match GraalJS shared-`Engine` (`2.93 ms`)**, while caching only AST/bytecode leaves Stage 4 untouched. Cross-context class sharing is therefore **not worth pursuing**; MagicJS is explicitly scoped out of per-request new-context services. *(Post-mortem note: prior to `f32e298`/`77ac318`, built-in prototypes/constructors were JVM-wide singletons shared across `JSContext` instances, which was a cross-context isolation bug; fixed in `f32e298`/`77ac318` and guarded by `ContextIsolationTest`.)*

### 4. Pure JS Steady-State & Prototype Churn
- **Non-hoisted constructor prototype churn (`st01`)**: MagicJS Graal `16.41 ± 0.36 ms/op` / C2 `56.60 ± 0.27 ms/op` vs GraalJS `74.16 ± 3.44 ms/op` (**4.5× faster on Graal JIT**).
- **Octane DeltaBlue (`r10`, `-wi 10`)**: MagicJS Graal (`fanout=0`) `488.9 ± 18.5 us/op` / C2 (`fanout=6`) `732.9 ± 19.6 us/op` vs GraalJS `176.5 ± 14.6 us/op` (~2.77× slower on Graal JIT).

### 5. Semantic Coverage (TC39 Test262 FULL Suite, `benchmarks/results/2026-12-04/test262-full/`)
- **Snapshot & Methodology**: `tc39/test262@b0f0d0972a66d8d35665c16edba725889faef15b` (2026-12-04), **FULL 53,828 non-fixture files expanded to 103,180 cases** (strict + non-strict dual execution; earlier 3,980-case stratified sample retired due to small-directory weighting bias). JVM restarted every 500 cases and terminated immediately on timeout (`exit 124`); peak Metaspace `87.2 MB` (MagicJS, 755.4 s) / `48.9 MB` (GraalJS 23.1.13, 1,009.6 s).
- **Upfront 4-Way Failure Classification** (immutable static denominator):
  - **`INTENTIONALLY_UNSUPPORTED`** (`26,546` static cases): `Intl` (`intl402`), `Temporal`, `Atomics`, `SharedArrayBuffer`, `ShadowRealm`, `WeakRef`, `FinalizationRegistry`, `staging`, `cross-realm`, `IsHTMLDDA`, `CanBlock`, `tail-call-optimization`, post-ES2020 stage proposals. *(Validated by GraalJS 23.1.13 itself failing 78.9% [20,935/26,546] of these; GraalJS passes 5,611 of them, led by `intl402` [1,942], `staging` [1,539], `Atomics`/`SharedArrayBuffer` [706]).*
  - **`NOT_YET_IMPLEMENTED`** *(kept inside immutable target-scope denominator)*: `Map`, `Set`, `WeakMap`, `WeakSet`, `BigInt`, `ArrayBuffer`, `DataView`, `TypedArray`, `module`, `async-generators`, `async-iteration`.
  - **`REAL_DEFECT`** and **`TIMEOUT_OR_CRASH`** (timeouts tracked separately in `magic_timeouts.txt` so boundary timeout flips are distinguished from hard regressions).
- **Documented Re-Baseline Discontinuity (`77ac318`, 2026-12-05 — Per-`JSContext` Realm Isolation)**:
  - Prior to `f32e298`/`77ac318`, Test262 baselines (500 cases/JVM chunk) suffered from cross-context pollution on shared static built-in prototypes (`Object.prototype`, `Array.prototype`, `Date.prototype`, `Promise.prototype`, `RegExp.prototype`). Numbers before and after `77ac318` are therefore **discontinuous**.
  - **Isolated FULL 103,180-Case Baseline (`magic-js@0c3008a`, `peakMetaspace = 87.6 MB`, frozen jar SHA256 `b31547d6...`)**: **`30,771 / 103,180` (`29.82%` overall)** | immutable target-scope **`28,948 / 76,634` (`37.77%` unadjusted)** / **`25,586 / 76,634` (`33.39%` adjusted, excl. `3,362` remaining accidental passes)** | **ES5**: **`10,571 / 15,221` (`69.45%` Micro)** | **`COMPILER_BUG / VerifyError = 0`**, **`NoSuchMethodException = 0`**, **`PatternSyntaxException = 0`**.
  - **Re-Baseline Diff vs `1735553` (`28,481`, archived in `rebaseline_0c3008a_diff.txt` & `known_cross_realm_gaps.txt`)**: on `77ac318` gross **`+2,357`**, flipped `127`, net **`+2,230`**; after fixing 66 isolation-introduced bugs in `ac64d9c`..`0c3008a`, `0c3008a` reaches gross **`+2,357`**, flipped **`67`** (`37` genuine `$262.createRealm()` cross-realm tests + `30` non-realm cases), net **`+2,290`** (`28,481 -> 30,771`). **Full 103,180-case order invariance (`chunk=500`)**: `normal` vs `reverse` **`0` diffs** (`30,771 == 30,771`, `0` timeout flips); `normal` vs `shuffle(seed=42)` **`1` timeout flip** + **`1` non-timeout diff** (`language/statements/for-of/array-expand.js` due to JVM-wide `BuiltinProtector.invalidateIteratorProtector()` slow-path length snapshot).
  - **Isolation Interleaved A/B Guardrails (`3c75408` vs `f32e298`)**: whole-process cold start (`n=20`): `194.2 -> 191.6 ms` (`-1.3%`); `ctx_new_i01`: `1.629 -> 1.661 ms` (`+1.9%`), alloc `730.6 -> 733.0 KB/op` (`+2.5 KB`); `i01`: `-0.4%`; `i01b`: `+0.7%`; `ss01`: `+3.6%`; `ss02`: `-6.2%`; `r10` (5-fork true interleaved A/B + `-prof gc` + `itimer` 18,662 samples): `313.29 ± 6.97` (median `315.12`) -> `318.73 ± 7.03 us/op` (median `315.97`, **`+0.27%` median / `+1.74%` mean**, overlapping SD; alloc `+17.0 KB/op` / `+1.65%`; `0` `ThreadLocal.get` samples in hot frames).
- **Previous Pre-Isolation Baseline (`magic-js@b9777d4` vs GraalJS 23.1.13, historical reference only)**:
  - **MagicJS (`b9777d4`, 748.7 s, peakMetaspace `87.3 MB`)**: **`27,488 / 103,180` (`26.64%` overall)** | immutable target-scope **`25,883 / 76,634` (`33.77%` unadjusted)** / **`22,081 / 76,634` (`28.81%` adjusted, excluding `3,802` in-scope accidental negative passes from unsupported syntax)** — `INTENTIONALLY_UNSUPPORTED_FAILED=24,914/26,546`, `NOT_YET_IMPLEMENTED=15,959`, `REAL_DEFECT=34,703`, `TIMEOUT_OR_CRASH=116` (`92` timeouts >2,000 ms + `24` `StackOverflowError`), **`COMPILER_BUG / VerifyError = 0`**; strict negative tests `6,462 / 8,799` (`73.44%` unadjusted; `4,514 / 6,215` in-scope excl-NYI).
  - **Regression Gate (`251b95d` → `b9777d4`)**: **`Hard Regressed = 0`**, **`Timeout Flips = 0`**, **`Gained = +6,537`** (programmatically split into `2,155` genuine fixes—including all `562` `VerifyError` + `2` slot-0 `this` corruption fixes—and `4,382` accidental unsupported-syntax negative passes archived in `magic_passed_accidental.txt`).
  - **GraalJS 23.1.13 ref**: **`70,677 / 103,180` (`68.50%` overall)**, `15` timeouts/crashes, strict negative tests `8,745 / 8,799` (`99.39%`).
- **By ES Version (FULL 103,180, MagicJS `b9777d4` vs GraalJS 23.1.13)**:
  - **ES5** (`n=15,221`, `unsup=0, nyi=0`): MagicJS **`63.6%`** (`9,686`) vs GraalJS **`99.9%`** (`15,211`)
  - **ES6** (`n=20,353`): MagicJS **`28.9%`** (`5,882`) vs GraalJS **`96.9%`** (`19,722`)
  - **ES2016–2020** (`n=13,113`): MagicJS **`14.7%`** (`1,928`) vs GraalJS **`50.0%`** (`6,563`)
  - **ES2021+** (`n=31,418`): MagicJS **`10.5%`** (`3,306`) vs GraalJS **`39.4%`** (`12,371`)
  - **AnnexB** (`n=1,377`): MagicJS **`20.1%`** (`277`) vs GraalJS **`91.6%`** (`1,262`)
- **Accurate Scope Summary**: MagicJS implements **partial ES5 (`63.6%` full) plus a small subset of ES6 (`28.9%` full, unadjusted)** (`26.64%` overall / `28.81%` accidental-adjusted immutable target-scope vs GraalJS `68.50%`).
- **Known Open Correctness & ES5 Priority Gaps** (`es5_clusters.txt`, `n=5,535` ES5 failures):
  - **Named Function Expression self-assignment (`reassign-fn-name`)**: non-strict direct/eval reassignment passes (`2/2`), but **strict mode silently ignores instead of throwing `TypeError`** (`3/3` fail) and non-strict arrow-body reassignment also fails (`1/1`).
  - **Top ES5 failure clusters** (higher priority than ES6+ generators/private fields): `NoSuchMethodException` on missing ES5 built-ins (`Object.isExtensible/preventExtensions/freeze/isFrozen/isSealed`, `String.split`, `String.fromCharCode`), `Object.defineProperty`/property-descriptor semantics (`writable`/`enumerable`/getter-once), missing early `SyntaxError` (`255`) and `TypeError` (`235`), `RegExp` invalid pattern `instanceof SyntaxError` (`140`), ES1 comma operator `(0, eval)` (`77` in ES5 / `479` total) and sparse array elisions `[, , 1]` (`689` total).
  - `92` timeout cases and `24` `StackOverflowError` cases (should map to JS `RangeError` at embedding boundary).
- **CI Regression Gate**: `benchmarks/results/2026-12-04/test262-full/magic_passed.txt` (`27,488` full-suite cases) with `--allow-accidental-list benchmarks/results/2026-12-04/test262-full/magic_passed_accidental.txt` so implementing currently unsupported syntax does not falsely trip the hard regression gate.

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

### Transitional Integrity Restrictions (Phase 3a)
- `Object.freeze(arr)` / `Object.seal(arr)` on `JSArray` are implemented via Option A' (`frozenDoubleElems`/`frozenElems` with original backing arrays released and `denseSize = 0`; zero changes to normal extensible array hot paths).
- `Object.freeze(proxy)` / `Object.seal(proxy)` / `Object.isFrozen(proxy)` / `Object.isSealed(proxy)` on `JSProxy` currently throw an explicit `TypeError` (proxy integrity traps not yet implemented; wrapper shape is never silently mutated).

### Phase 4a: Sparse Array Literal Elisions (`[,,]` / `[1,,3]`)
- Parser now accepts `ArrayLiteral` Elision and records holes as **`null` AST placeholders** (the same convention the existing array-pattern desugaring already used); the compiler materialises them as `JSArray.HOLE` sentinels.
- **Zero hot-path changes**: non-spread literals keep the existing `fromElements` allocation (a `HOLE` in the backing `Object[]` naturally yields `[[HasProperty]] === false`); spread literals mark holes with `JSArray.HOLE` and `JSOps.buildSpreadArray` advances `length` without creating an element; the all-numeric `double[]` fast path is skipped only when a hole is present.
- `[x,,y] = rhs` destructuring now reuses the existing null-aware `ArrayPattern` conversion. `[1,,3].map/filter/forEach/reduce/find/...` skip holes, `Object.keys` omits them, `JSON.stringify` emits `null`, and `for...of`/spread materialise `undefined` per spec.
- Verified full Test262 run `d6988fe`: **31,868 PASS (+249 vs Phase 3b baseline)**, 0 hard regressions attributable to the change (2 `staging/sm/Math/exp-exact.js` flips are a pre-existing JDK21 environment delta).

### Phase 4b: ES2020/ES2023 `Array.prototype` Methods
- Added `at`, `copyWithin`, `findLast`, `findLastIndex`, `flatMap`, `toReversed`, `toSorted`, `toSpliced`, `with`, `keys`, `entries` on the **static `Array.prototype` shape** (`{ writable:true, enumerable:false, configurable:true }`), so existing IC guards are untouched.
- All methods are generic (`LengthOfArrayLike` + `HasProperty`/`Get`), non-mutating where the spec requires it, and preserve/materialise holes exactly as specified (`toReversed`/`toSorted` keep holes; `toSpliced`/`with` use `Get`, so holes become own `undefined` properties). `JSArrayIterator` gained `KIND_KEYS`/`KIND_ENTRIES`.
- Verified full Test262 run `ad5c3c6`: **32,203 PASS (+586 vs Phase 3b baseline, +335 vs Phase 4a)**, ES5 11,079/15,221 = **72.8%**. The only new hard regressions were `copyWithin/return-abrupt-from-delete-target.js` strict/non-strict, fixed immediately afterwards (abrupt `DeletePropertyOrThrow` on a non-configurable property now throws `TypeError`; both cases verified PASS, archived pass list = **32,205**).
- Note on the regression gate: `staging/sm/Math/exp-exact.js` (2 cases) fails identically at the Phase 3b baseline `664b68b` in this JDK21 environment (`Math.exp(1) != Math.E`), i.e. an environment delta recorded for completeness rather than a code regression.

### Phase 4c: Built-in Constructor Descriptors & `Object` primitive coercion
- `JSBuiltinConstructor` now installs `name`/`length` = `{ writable:false, enumerable:false, configurable:true }` and `prototype` = `{ writable:false, enumerable:false, configurable:false }` via a static ctor shape (values are written first, then the type flags are tightened in one cached transition).
- `Object.getPrototypeOf` now performs `ToObject` for primitives (String/Number/Boolean/Symbol → their realm wrapper prototypes), matching ES2015 §19.1.2.9. `Object.setPrototypeOf` **returns primitives unchanged** (ES2015 §19.1.2.18 step 4); an earlier draft of this phase threw `TypeError` there, which the Phase 4d regression gate flagged via `built-ins/Object/setPrototypeOf/o-not-obj.js` and has been reverted to the spec text.

### Phase 4c (part 2): `String.fromCharCode` / `String.fromCodePoint` / `String.raw`
- These three `String` statics were completely missing; the Test262 harness `regExpUtils.js` calls `String.fromCodePoint.apply(null, [...ranges])`, so **all 1,226 expanded `built-ins/RegExp/property-escapes` cases failed before even reaching the property-escape syntax**. The statics are now registered with `{ writable:true, enumerable:false, configurable:true }` via the new `defineBuiltinStatic` helper (`fromCharCode`: ToUint16 per argument; `fromCodePoint`: integer 0..0x10FFFF else `RangeError`; `raw`: spec Get(raw, ToString(i)) loop).
- Measured on the isolated 1,226-case property-escapes subset with the new build: **0 → 296 PASS**, 0 lost. Remaining failures are the expected ES-only validation gaps (`\p{...}` names Java's `Pattern` accepts but ES rejects: 326 "expected SyntaxError but parse succeeded") plus binary-property names Java cannot express (`Alphabetic`, `ASCII`, ...); those need an ES-property-name validator/translator (tracked for the next regex phase).

### Phase 4d: Full `String.prototype` (ES2023) + ES-semantics dispatch for primitive receivers
- `String.prototype` is now built from a **static shape** (38 properties incl. `constructor`) and implements the whole ES2023 method set: `charAt`, `charCodeAt`, `codePointAt`, `at`, `indexOf`, `lastIndexOf`, `includes`, `startsWith`, `endsWith`, `slice`, `substring`, `substr`, `concat`, `repeat`, `padStart`, `padEnd`, `trim{Start,End}`, `toLowerCase/UpperCase`, `toLocaleLowerCase/UpperCase`, `localeCompare`, `normalize`, `replace`, `replaceAll`, `split`, `match`, `matchAll`, `search`, `toString`, `valueOf`, `[Symbol.iterator]`.
- **Generic receivers**: every method performs `RequireObjectCoercible(this)` + `ToString(this)` (`toString`/`valueOf` use `thisStringValue` and reject non-String wrappers). **Annex B** `trimLeft`/`trimRight` are installed as the *same function objects* as `trimStart`/`trimEnd`.
- **RegExp interop**: `split` implements the `RegExpSplit` algorithm (capturing groups, trailing empty string, `limit`, empty-match advancing), `match` handles global/empty matches, `matchAll` returns a lazy iterator (`JSStringMatchAllIterator`) and validates `Get(regexp, "flags")` (respecting own-property and `RegExp.prototype` getter overrides via a `regExpFlagsForMatchAll` walk), `replace`/`replaceAll` share `GetSubstitution` (`$$`, `$&`, ``$` ``, `$'`) and support functional replacers; `replaceAll` evaluates `ToString(replaceValue)` **exactly once** and rejects non-global RegExp arguments.
- **Dispatch**: `JSJavaInterop.invokeStringMethod` now resolves **own `String.prototype` methods first** (this covers direct calls on primitive/`String`-wrapper receivers), falling back to the old Java reflection mapping only for names the prototype does not define. ES semantics therefore win over Java `String` semantics (e.g. Java `split` dropping trailing empties, Java `lastIndexOf("", negative) == -1`, `$`-substitution differences).
- **Trim set** follows ES `WhiteSpace`+`LineTerminator` (U+0009/000B/000C/0020/00A0/FEFF/000A/000D/2028/2029 + `Zs`), excluding `U+180E`.
- `normalize` uses `java.text.Normalizer`; `localeCompare` validates `locales`/`options` like `Intl.Collator` would (BCP-47 shape, `localeMatcher`/`usage`/`sensitivity` value sets) and throws `TypeError` while `Intl` is unimplemented, so `intl402/String/prototype/localeCompare/throws-same-exceptions-as-Collator.js` observes the same exception type as the unimplemented `Intl.Collator`.
- Two related fixes: `RegExp(undefined)` now uses the **empty pattern** (ES 22.2.3.1, previously `ToString(undefined)` → `/undefined/`), and `JSRegExp.get("flags")` honours an own `flags` data property so user overrides are observable.
- Regression-gate iteration: the first full 4d run (`9887440` + String work) gained **+1,849 PASS** but flagged 20 hard-regressed cases in 10 files; all were addressed (Annex B trim aliases, `setPrototypeOf` primitive return, `match`/`search(null)`, `matchAll` flags validation, `replaceAll` single ToString, `localeCompare` validation, `RegExp(undefined)`) and re-verified individually before the final full run.

#### Phase 4d performance guardrails (same-session interleaved A/B, 4c jar vs 4d-final jar)
| benchmark | 4c | 4d | delta |
|---|---|---|---|
| `st01_proto_churn_steady_magic` (avgt) | 50.539 ± 4.977 ms/op | 49.942 ± 4.782 ms/op | -1.2% (overlapping CI) |
| `ss01_r10_deltablue_cold_magic` (ss) | 168.630 ± 18.793 ms | 165.477 ± 26.447 ms | -1.9% (overlapping CI) |
| `ss02_r05_poly_cold_magic` (ss) | 10.910 ± 3.331 ms | 10.933 ± 3.002 ms | +0.2% (overlapping CI) |
| `ss03_proto_churn_cold_magic` (ss) | 136.030 ± 14.301 ms | 137.351 ± 16.162 ms | +1.0% (overlapping CI) |

- Run via `java -cp <4c|4d classpath> org.openjdk.jmh.Main 'hope.magic.example.GuardrailBaselineJmhBench.*magic' -f 3 -wi 2 -i 3 -w 200ms -r 200ms`; both versions used the same frozen jar on the same classpath, with the two runs executed back-to-back in one session (loadavg < 1).
- The JavaInterop `ctx_new_i01` / `ctx_new_r10` and the Graal baselines could **not** run in this sandbox: Truffle's polyglot cache directory `~/.cache/org.graalvm.polyglot` is outside the writable area (`AccessDeniedException`). The four magic-only cold-start/steady guardrails above are unaffected because they never touch the interop cache. Re-running the full interleaved `r10`/`i01` harness on an unrestricted host remains a TODO.
- No statistically meaningful regression from the prototype-first string dispatch: the new lookup happens on the already-slow `invokeFallbackSlow`/`invokeStringMethod` path, and only for names the Java mapping cannot serve.

### Phase 4e: RegExp Unicode property escapes (`\p{...}` / `\P{...}`)
- New `UnicodePropertyEscapes` translator implements ES2023 §22.2.1 `UnicodeMatchProperty` / `CompileToCharSet` over Java `java.util.regex.Pattern`:
  - **Validation is exact and case-sensitive**: property names are only `General_Category`/`gc`, `Script`/`sc`, `Script_Extensions`/`scx`; bare forms only accept binary properties or General_Category values. Rejects Unicode properties that ES removed (`Hyphen`, `Other_Alphabetic`, `Block=...`, `Line_Break=...`), value forms on binary properties (`\p{ASCII=F}`), `In…`/`Is…` grammar extensions, empty braces and lowercase variants.
  - **General_Category**: full Unicode PropertyValueAliases set (38 skill/canonical values + short codes + `digit`/`cntrl`/`punct`/`Combining_Mark`) → Java short code.
  - **Binary properties**: all 54 ES names + PropertyAliases short names; Java-supported ones translate to `\p{Is…}`, stable static sets are emitted as explicit code-point ranges (`ASCII`, `Bidi_Control`, `Regional_Indicator`, `Pattern_White_Space`, `Variation_Selector`, `ASCII_Hex_Digit`, `Any`), and the rest map to an empty-set placeholder (Java's Unicode data cannot express them at the pinned JDK21/Unicode-15.1 level).
  - **Script / Script_Extensions**: 175 script names + all Unicode short/legacy aliases (`Grek`, `Copt`, `Qaac`, `Zinh`, `Zzzz`, …) validated, translated to `\p{Is<canonical>}`; `Script_Extensions` is approximated by the script property (Java has no `scx`).
  - Non-unicode patterns keep ES Annex B semantics: `\p`/`\P` are identity escapes (match literal `p`/`P`) and the braces stay literal — previously Java would have silently applied Unicode property semantics without the `u` flag.
- **Parse-time early errors**: `JSParser` now validates regex-literal property escapes while parsing, so `/\p{ASCII=F}/u` throws a parse-phase `SyntaxError` as required by `negative: phase: parse` Test262 tests (runtime `new RegExp(...)` validation is unchanged in `JSRegExp`).
- Measured on the isolated 1,226-case `built-ins/RegExp/property-escapes` subset (dev jar): **296 → 774 PASS (+478), 0 lost**. Remaining failures are Script_Extensions exact-set mismatches (approx) and Unicode-17-vs-Java-15.1 data differences plus ES2024 string properties (need `v` flag support).

### Phase 4f: missing built-ins batch (Object statics, Reflect, Date/regexp annexes, Math)
- **Object**: `hasOwn`, `assign`, `entries`, `values`, `fromEntries` with `OrdinaryOwnPropertyKeys` ordering (integer indices ascending, then insertion order), symbol-keyed own enumerable properties in `assign`, and `Set(..., Throw=true)` semantics (`assign` now throws `TypeError` when the target property is non-writable/non-extensible, matching `built-ins/Object/assign/target-*` tests).
- **Reflect**: full `apply`/`construct`/`defineProperty`/`deleteProperty`/`get`/`getOwnPropertyDescriptor`/`getPrototypeOf`/`has`/`isExtensible`/`ownKeys`/`preventExtensions`/`set`/`setPrototypeOf` surface (only `construct` existed before), with object checks, `defineProperty` returning `false` on `TypeError`, and own-key ordering.
- **Object.prototype annex B**: `__lookupGetter__` / `__lookupSetter__` walk the prototype chain and inspect `PropertyAccessor` slots.
- **Error.isError** (ES2025): prototype-chain/`Symbol.toStringTag` based recognition.
- **Date annex B**: `getYear`/`setYear` (2-digit windowing).
- **RegExp annex B**: `RegExp.prototype.compile` recompiles in place (`JSRegExp` pattern/flags fields became mutable via a shared `compileInternal`).
- **Array.prototype.toLocaleString**: element-wise `toLocaleString` with `,` separator and `null`/`undefined` empty.
- **Math**: added `expm1`, `log1p`, `sinh`, `cosh`, `tanh`, `asinh`, `acosh`, `atanh`, `sumPrecise` (BigDecimal exact accumulation for finite inputs, NaN/±Infinity rules); `JSMathFunction` now carries own non-writable/non-enumerable `name`/`length` (previously every `Math.x` failed descriptor checks).
- Measured on the isolated 2,450-case subset (`Object/hasOwn|assign|entries|values|fromEntries|prototype/__lookup*`, `Reflect/**`, `Date/prototype`, `annexB/Date/setYear`, `RegExp/prototype/compile`, `Array/prototype/toLocaleString`, `Math/**`, `Error/isError`) with the dev jar: **1,220 -> 1,892 PASS (+672), 0 lost**.

#### Phase 4f full-run result (re-run after the legacy-`RegExp` + Proxy-`setPrototypeOf` fix)
- Full Test262 (103,180 expanded cases, test262 `b0f0d09`): **PASS=35,472** (34.38% overall, **43.6% target-scope 33,410/76,634**), REAL_DEFECT 27,129, ES5 78.9%, ES6 36.4%, peak metaspace 90.0 MB.
- Regression gate vs the Phase 4e archive (34,590): **+882 gained, 0 hard regressions, 0 timeout flips, 0 accidental flips**.
- Phase 4f content and its isolated-slice measurement are described in the next section; the first 4f run had 16 hard regressions caused by `Reflect.get`/`Reflect.setPrototypeOf` accidentally satisfying `assert.throws(TypeError)` tests, which the legacy accessors + Proxy `[[SetPrototypeOf]]` implementation now fix properly.

#### Phase 4f performance guardrails (same-session back-to-back A/B, 4e jar vs 4f jar)
| benchmark | 4e | 4f | delta |
|---|---|---|---|
| `st01_proto_churn_steady_magic` (avgt) | 49.069 ± 4.025 ms/op | 49.977 ± 6.130 ms/op | +1.9% (overlapping CI) |
| `ss01_r10_deltablue_cold_magic` (ss) | 164.223 ± 20.029 ms | 164.345 ± 29.058 ms | +0.1% (overlapping CI) |
| `ss02_r05_poly_cold_magic` (ss) | 10.966 ± 2.764 ms | 11.359 ± 3.076 ms | +3.6% (overlapping CI) |
| `ss03_proto_churn_cold_magic` (ss) | 137.313 ± 17.770 ms | 134.382 ± 10.008 ms | -2.1% (overlapping CI) |

- Same methodology as Phase 4d: `java -cp <jar cp> org.openjdk.jmh.Main 'hope.magic.example.GuardrailBaselineJmhBench.*magic' -f 3 -wi 2 -i 3 -w 200ms -r 200ms`, both runs executed back-to-back in one session. All deltas overlap their 99.9% CIs; no statistically meaningful regression. The Graal/JavaInterop guardrails remain unrunnable in this sandbox (polyglot cache outside the writable area).

### Phase 4g: full Proxy internal methods (traps, invariants, integrity, callable proxies)
- **ProxyCreate**: `new Proxy(target, handler)` / `Proxy.revocable` now reject non-object target/handler with `TypeError`; callable targets produce a `JSProxyFunction` so `typeof proxy === "function"` and `apply`/`construct` traps run (construction routed through `JSLinker.newFallback` and `JSJavaInterop.newGeneric`).
- **Property traps with invariants**: `get` (non-configurable non-writable data / accessor-without-getter), `has` (non-configurable or non-extensible target), `set` (10.5.8; missing target property defines on `Receiver` through its `[[DefineOwnProperty]]`, which can be another proxy trap), `deleteProperty` (10.5.10), `ownKeys` (10.5.11: ordering preserved, duplicate/type checks, non-extensible completeness), `getOwnPropertyDescriptor` (10.5.5: `null` result TypeError, invalid descriptors, full `IsCompatiblePropertyDescriptor` checks) and `defineProperty` (10.5.6, `FromPropertyDescriptor` created in the current realm).
- **Prototype/extensibility**: `getPrototypeOf` / `setPrototypeOf` (exact step order: trap → `[[IsExtensible]]` → target `[[GetPrototypeOf]]` → TypeError) / `isExtensible` / `preventExtensions`, all recursing through target internal methods when the target is itself a proxy.
- **Integrity**: `Object.seal/freeze/isSealed/isFrozen` on proxies are implemented through the `ownKeys` + `getOwnPropertyDescriptor` + `defineProperty` traps (previously threw "not yet implemented").
- **Boolean-result plumbing**: `Reflect.set/deleteProperty/defineProperty/preventExtensions` return `[[Set]]`/`[[Delete]]`/`[[DefineOwnProperty]]`/`[[PreventExtensions]]` booleans, while proxy invariant violations throw `TypeError` (not folded into `false`); the assignment fast paths (`setPropFallback`, `setPropDoubleFallback`) and the `delete` operator now route through these hooks instead of writing shapes directly.
- **`Proxy.revocable`**: the revoke function is a `CreateBuiltinFunction`-shaped builtin (own-property order `length`, `name`; `name === ""`; non-writable/non-enumerable/configurable attributes); revoked proxies throw `TypeError` on every operation.
- **Measured** on the `built-ins/Proxy/**` slice (622 cases) with the dev jar: **224 -> 530 PASS (+306), 0 lost**. Remaining gaps in that slice are mostly parser (`with` statement) and cross-realm/`isConstructor` engine limitations rather than trap logic.

#### Phase 4g full-run result (re-run after the Proxy-`[[Set]]`/`ToPropertyDescriptor` fix)
- Full Test262 (103,180 expanded cases, test262 `b0f0d09`): **PASS=35,887** (34.78% overall, **44.04% target-scope 33,746/76,634**), REAL_DEFECT 26,791, ES5 78.9%, ES6 37.9%, peak metaspace 90.1 MB.
- Regression gate vs the Phase 4f archive (35,472): **+415 gained, 0 hard regressions, 0 timeout flips, 0 accidental flips**.
- The first 4g run had 16 hard regressions (Object.freeze/seal/preventExtensions `throws-when-false`, `__proto__` set-abrupt, plus four staging SM cases); all were fixed properly inside the batch (spec `[[PreventExtensions]]` boolean plumbing, `OrdinarySet` with Receiver, spec-ordered `ToPropertyDescriptor`/`FromPropertyDescriptor`, `putStrict` routing through `[[Set]]`) and re-verified case-by-case before the re-run.

#### Phase 4g performance guardrails (same-session back-to-back A/B, 4f jar vs 4g jar)
| benchmark | 4f | 4g | delta |
|---|---|---|---|
| `st01_proto_churn_steady_magic` (avgt) | 49.774 ± 4.870 ms/op | 48.951 ± 4.018 ms/op | -1.7% (overlapping CI) |
| `ss01_r10_deltablue_cold_magic` (ss) | 160.803 ± 22.139 ms | 177.970 ± 41.992 ms | noisy; re-run below |
| `ss02_r05_poly_cold_magic` (ss) | 11.776 ± 2.150 ms | 10.762 ± 3.088 ms | -8.6% (overlapping CI) |
| `ss03_proto_churn_cold_magic` (ss) | 151.696 ± 28.316 ms | 129.047 ± 23.797 ms | -14.9% (overlapping CI) |

- The first `ss01_r10` pass showed +10.7% with a very wide CI (±42 ms); a dedicated confirmation A/B (5 forks x 5 iterations) gave **157.001 ± 14.547 ms (4f)** vs **153.994 ± 13.745 ms (4g)** — -1.9%, overlapping CI: no regression.
- Same methodology as Phase 4d/4f (`java -cp <jar cp> org.openjdk.jmh.Main 'hope.magic.example.GuardrailBaselineJmhBench.*magic' -f 3 -wi 2 -i 3 -w 200ms -r 200ms`, both runs back-to-back in one session). The Graal/JavaInterop guardrails remain unrunnable in this sandbox (polyglot cache outside the writable area).
