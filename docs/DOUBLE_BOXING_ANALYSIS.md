# Octane / Microbenchmark `Double` Boxing Analysis & Stop Decision

Recorded at commit `4443aa9` (Oracle GraalVM 21.0.12, 2-core x86_64 Linux).

## Background
- `-prof gc` + `async-profiler (event=alloc)` on `r10_octane_deltablue_magic` showed ~1.08–1.30 MB/op total allocation (vs GraalJS ~209 KB/op), of which **48.8% (Graal JIT) / 59.7% (C2)** was `java.lang.Double` boxing (~630–756 KB/op).
- Direct-caller attribution under C2 showed **88.07%** from `FastAccessor.getSlot*DoubleAsObject` (81.66% from `getSlot1DoubleAsObject` alone).

## Small-Integer `[-128..127]` Hit-Rate Across 6 Workloads

Measured by instrumenting `FastAccessor.getSlot0..7DoubleAsObject + boxDoubleBits` (`SlotBox`) and `JSCompiler.boxDouble` (`CompBox`), preserving `-0.0` semantics:

| Workload | `SlotBox` calls/op | `SlotBox` `[-128..127]` hit | `CompBox` calls/op | `CompBox` `[-128..127]` hit |
| --- | ---: | ---: | ---: | ---: |
| `r10_deltablue` | 32,352 | **92.92%** | 4,548 | 60.69% |
| `o02_box2d` | 652,145 | **24.98%** | 1,741,494 | **42.63%** |
| `r07_poly_db` | 1,250,000 | **47.50%** | 1,000,004 | **8.89%** |
| `o03_splay` | 5,754 | **0.00%** | 5,042 | 98.39% |
| `o01_richards` | 0 | — | 8 | 37.50% |
| `r05_poly_5shape` | 0 | — | 1 | 0.00% |

## Decision
- **Do NOT add a global `[-128..127]` `Double[]` boxing cache.** The high hit rate is specific to DeltaBlue-like small-integer workloads; on `Box2D` (~1.5M misses/op), `r07` (~1.57M misses/op), and `Splay` (0% on `SlotBox`), a cache lookup adds branch + load overhead on misses and can also defeat Graal escape analysis on non-escaping boxes.
- The structural fix for `Double` boxing is keeping `double` property reads and method returns on primitive-typed channels rather than boxing through `Object`, which is deferred until justified by broader workload priorities.
