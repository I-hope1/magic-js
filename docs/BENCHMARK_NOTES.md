# MagicJS vs GraalJS Benchmark Notes (2026-12-04)

## Test Environment & Scope Caveats
- **Host**: 2-core `x86_64` Linux container (`nproc=2`).
- **JDK**: Oracle GraalVM `21.0.12+7-LTS-jvmci-23.1-b96` (default Graal JIT, and HotSpot C2 via `-XX:-UseJVMCICompiler`); GraalJS `23.1.13`.
- **Scope Caveats**:
  - All results below are from a single **2-core** host and a single **GraalVM 21** release. Both Graal JIT's `NESTED_FANOUT_LIMIT=0` and C2's `NESTED_FANOUT_LIMIT=6` defaults require **multi-core re-verification** (on 2 cores, C2 background compiler threads contend directly with the JMH worker thread).
  - Performance comparisons here do **not** measure full ECMAScript specification coverage (e.g., Test262 pass rate or missing language features). Speed advantages apply strictly within MagicJS's supported JS subset.
- **Manual Workflow Only (Do NOT add to CI)**: 2-core shared environments are too noisy for CI gating. Run manually via `scripts/run_jmh_clean.sh` (which checks 0 live Java processes, `loadavg1 <= 2.5`, and enforces `-foe true`) and `scripts/run_cold_median.sh` for whole-process cold start, saving `-rf json` under `benchmarks/results/<date>/`.

## Key Findings (Measured on `c1b8684` / adaptive-fanout)

### 1. Java Interop (`JavaInteropJmhBench` & `JavaInteropExtraJmhBench`, `-f 3 -prof gc`)
- **Fields + Instance/Static Methods (`i01`, 5,000 iters)**: MagicJS Graal `3.95 ± 0.02 us/op` (`0.2 B/op`, escape-analyzed) / C2 `26.97 ± 1.85 us/op` (`120 KB/op`) vs GraalJS `50.18 ± 0.41 us/op`.
- **Escaping/Consumed Variant (`i01b`, 64 `HostBean`s + `double[5000]` sink)**: MagicJS Graal `11.14 ± 0.08 us/op` (`0.3 B/op`) / C2 `70.37 ± 10.18 us/op` (`4.7 KB/op`) vs GraalJS `85.36 ± 11.09 us/op` (`120 KB/op`) — **7.7× faster on Graal JIT**, **1.2× on C2** (more realistic than the idealized 12.7× on single-bean `i01`).
- **`ArrayList<Double>` + `HashMap<String, Double>` (`i02`)**: MagicJS Graal `107.0 ± 10.1 us/op` / C2 `113.1 ± 9.1 us/op` vs GraalJS `112.3 ± 12.1 us/op` — **tied** (all hit the JDK generic `Double` collection allocation floor ~123 KB/op).
- **Java Lambda + JS→Java Callback (`i03`)**: MagicJS Graal `4.34 ± 0.07 us/op` (`760 B/op`) / C2 `7.59 ± 0.65 us/op` (`12.9 KB/op`) vs GraalJS `82.34 ± 10.23 us/op` (`368.9 KB/op`) — **19.0× faster on Graal JIT**, **10.8× on C2**.

### 2. Cold Start: Worst-Case Fresh `Engine` vs Shared-`Engine` Multi-Tenant
- **Worst-case (fresh `Engine` init per run, e.g. CLI / one-shot JVM)**:
  - JMH `SingleShot` (`-f 5`): MagicJS is **2.3–5.7× faster** (`188–660 ms` vs GraalJS `1011–1504 ms`).
  - Whole-process wall-clock median (`n=10`, `i01`): MagicJS `369.6 ms` vs GraalJS `1295.0 ms` (**3.50× faster**).
- **Shared-`Engine` + Cached `Source` (realistic multi-tenant embedding, new `Context` per request)**:
  - `i01`: GraalJS shared-`Engine` **`0.575 ± 0.284 ms/op`** (`96.6 KB/op`) vs MagicJS `new JSContext() + eval` `2.145 ± 0.200 ms/op` (`755.6 KB/op`) — **GraalJS is 3.7× faster**.
  - `r10` (DeltaBlue): GraalJS shared-`Engine` **`2.928 ± 0.965 ms/op`** (`1.26 MB/op`) vs MagicJS `new JSContext() + eval` `94.443 ± 8.051 ms/op` (`12.39 MB/op`) — **GraalJS is 32.3× faster** (MagicJS re-parses and re-generates bytecode classes per `JSContext`).
  - **Do not cite the 2.3–5.7× worst-case numbers as a general embedded cold-start claim.**

### 3. Pure JS Steady-State & Prototype Churn
- **Non-hoisted constructor prototype churn (`st01`)**: MagicJS Graal `16.41 ± 0.36 ms/op` / C2 `56.60 ± 0.27 ms/op` vs GraalJS `74.16 ± 3.44 ms/op` (**4.5× faster on Graal JIT**).
- **Octane DeltaBlue (`r10`, `-wi 10`)**: MagicJS Graal (`fanout=0`) `488.9 ± 18.5 us/op` / C2 (`fanout=6`) `732.9 ± 19.6 us/op` vs GraalJS `176.5 ± 14.6 us/op` (~2.77× slower on Graal JIT; architectural gap).

## Verified Dead-Ends & Retractions
1. **C2 inline-budget exhaustion hypothesis (Falsified + Retraction)**:
   - *Retraction*: An earlier diagnostic cited "933 `force inline` and 236 `callee is too large` rejections (including 22-byte `JSLinker::isExactShape`)" as C2 inlining truncation evidence. That log was **C1 (Tier 3) and C2 stdout interleaving**; under pure C2 (`-XX:-TieredCompilation`), `isExactShape` inlined 263/263 times. That earlier section is **withdrawn** and must not be cited.
   - Raising C2 inline flags (`MaxInlineLevel=30`, `MaxInlineSize=100`, `FreqInlineSize=1000`, `InlineSmallCode=8000`, `MaxNodeLimit=200000`) yielded **zero speedup** (`731.4 -> 762.9 us/op` on `fanout=6`, `1696.3 -> 2082.7 us/op` on `fanout=0`).
2. **`JSShape.INLINE_PROPERTY_CAPACITY` 8 → 16 (Negative)**: Eliminated prototype `overflow` in `r10`, but regressed `r10` by **+14.5%** (`566.6 -> 648.9 us/op`, non-overlapping CI) due to larger `JSShape` footprint and `getOffset` bytecode growth.
3. **`LambdaForm` flattening prototype (Shelved)**: Shelved after C2 inline-budget exhaustion was falsified and `async-profiler` showed flat CPU distribution once `megaInvoke0` was removed.
4. **Global `[-128..127]` `Double` boxing cache (Abandoned)**: See `docs/DOUBLE_BOXING_ANALYSIS.md` — 92.9% hit on `r10`, but only 25.0%/42.6% on `Box2D`, 47.5%/8.9% on `r07`, and 0% on `Splay` `SlotBox`.

## TODO Checklist
- [ ] Re-verify `NESTED_FANOUT_LIMIT` (`0` vs `6` vs `12`) for both Graal JIT and C2 on a **multi-core (8+ core)** machine.
- [ ] Re-test `jdk.internal.vm.ci.enabled` / `HotSpotDiagnosticMXBean` detection and GraalJS baselines on **newer GraalVM releases (JDK 23/24/25)**.
- [ ] Investigate **compiled bytecode / `Script` caching across `JSContext`s** in MagicJS to close the 3.7–32× gap against GraalJS shared-`Engine` multi-tenant `Context` creation.
- [ ] Measure and document MagicJS's ECMAScript / Test262 conformance coverage alongside performance numbers.
