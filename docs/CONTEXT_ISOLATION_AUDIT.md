# Cross-Context Isolation Audit & Acceptance Thresholds

Date: 2026-12-05 | Audited commit: `3c75408`

## 1. Severity & Root Cause

During Phase 1 of the ES5 property model (`f6f34f9` / `3c75408`), fixing `Object.defineProperty`'s `ToPropertyDescriptor` to check `HasProperty` along the prototype chain (`desc.has(...)`) immediately exposed **270 Test262 failures** in chunk 38: earlier tests (`15.2.3.6-3-144-1.js`, `147-1.js`, `149-1.js`) executed `Object.prototype.value = "arguments"`, which persisted across subsequent `new JSContext()` instances in the same JVM.

This is a **cross-context isolation vulnerability and concurrent data race**, not merely a test-ordering issue:
1. Script code in Context A can poison built-in prototypes, constructors, and built-in function objects (`Object.prototype.x = 1`, `Object.keys.foo = 1`, `Array.prototype.push = ...`) seen by Context B.
2. Concurrent `JSContext` instances mutating shared built-in `JSObject`s race on `shape` and slot storage.
3. Phase 2's planned `proto.registerProtoSite(site)` would leak per-context `ChainedCallSite` references if registered onto JVM-wide singleton prototypes.
4. Prior Test262 baselines (500 cases per JVM chunk) contain an unknown amount of chunk-order pollution noise (both false failures and false passes).

## 2. Complete Audit Inventory of Static Mutable JS-Visible State

### A. Shared Mutable JS Objects (MUST become per-`JSContext` lazy instances)

| Location | Shared Mutable Symbols | Pollution Vector |
| --- | --- | --- |
| `JSContext.LazyObject` | `OBJECT_PROTOTYPE`, `OBJECT`, plus all mounted `JSBuiltinMethod`s (`hasOwnProperty`, `toString`, `defineProperty`, `keys`, ...) | `Object.prototype.x = 1`, `Object.defineProperty.foo = 1` |
| `JSContext.LazyArray` | `ARRAY_PROTOTYPE`, `ARRAY`, `VALUES_FN`, plus all `Array.prototype.*` / `Array.*` `JSBuiltinMethod`s | `Array.prototype.push = ...`, `Array.isArray.x = 1` |
| `JSContext.LazyFunction` | `FUNCTION_PROTOTYPE`, plus `call`/`apply`/`bind`/`toString` methods (`Function` ctor was already per-context) | `Function.prototype.call = ...` |
| `JSContext.LazyErrors` | `ERROR`, `TYPE_ERROR`, `RANGE_ERROR`, `SYNTAX_ERROR`, `REFERENCE_ERROR`, `URI_ERROR`, `EVAL_ERROR` and their `.prototype` objects | `Error.prototype.x = 1`, `TypeError.foo = 1` |
| `JSContext.LazyPrimitiveConstructors` | `STRING`, `NUMBER`, `BOOLEAN` constructors and their `.prototype` objects & methods | `String.prototype.x = 1`, `Number.isNaN.foo = 1` |
| `JSContext.LazyDate` | `DATE`, `DATE_PROTOTYPE` & methods | `Date.prototype.getTime = ...` |
| `JSContext.LazyPromise` | `PROMISE`, `PROMISE_PROTOTYPE`, `QUEUE_MICROTASK` | `Promise.prototype.then = ...` |
| `JSContext.LazyProxy` / `LazyReflect` | `PROXY`, `REFLECT` & methods | `Reflect.get.x = 1` |
| `JSContext.LazySymbol` | `SYMBOL`, `SYMBOL_PROTOTYPE`, **`SYMBOL_REGISTRY`** (`ConcurrentHashMap` for `Symbol.for`) | `Symbol.prototype.x = 1`, cross-context `Symbol.for` leak |
| `JSContext.LazyMath` / `LazyConsole` | `MATH`, `CONSOLE` & methods | `Math.sin = ...`, `console.log.x = 1` |
| `JSContext.LazyMisc` | `PRINT`, `IMPORT_CLASS`, `IMPORT_PACKAGE`, `PACKAGES`, `JAVA_PKG`, `JAVAX_PKG`, `JAVA`, `REGEXP`, `PARSE_INT`, `PARSE_FLOAT`, `IS_NAN`, `IS_FINITE`, `EVAL` | `eval.foo = 1`, `parseInt.foo = 1`, `Java.foo = 1` |
| `JSContext.JSObjectIsFunction` | `INSTANCE` | `Object.is.foo = 1` |
| `JSRegExp` | `REGEXP_PROTOTYPE` (`test`, `exec`) | `RegExp.prototype.exec = ...` |
| `JSJSON` | `JSON` (`parse`, `stringify`) | `JSON.parse = ...`, `JSON.foo = 1` |

### B. Shared Immutable Metadata & Internal Runtime State (Audited Safe to Share)

| Location | Shared State | Thread-Safety & Leak Audit |
| --- | --- | --- |
| `JSShape` | Static prototype shapes (`OBJECT_PROTO_SHAPE`, `MATH_SHAPE`, etc.) and transition graph (`singleTransition`, `multiTransitions`) | **Thread-safe** (`volatile` fast-path + `synchronized` COW `IntObjectMap`). **No context leak**: stores only `int propId`, `byte slotTypes`, and child `JSShape` refs—never JS object values or `JSContext` refs. *(Note: `SymbolTable` / `USER_ID_GEN` grow monotonically across JVM lifetime.)* |
| Stateless `JSFunction` lambdas / `MethodHandle`s | Method implementation bodies (e.g., `ARRAY_PUSH_IMPL`, `OBJECT_KEYS_IMPL`) | **Immutable**: pure stateless code pointers; each `JSContext` wraps them in fresh `JSBuiltinMethod` objects so `fn.foo = 1` stays isolated per context. |
| `JSSymbol` well-known constants | `JSSymbol.ITERATOR`, `TO_STRING_TAG`, etc. | **Immutable primitive values** (not `JSObject`, cannot hold properties). |
| `JSObject.PROTO_NUMERIC_KEY_DIRTY`, `ANY_CUSTOM_PROTOTYPE`, `BuiltinProtector` | Monotonic volatile deopt flags / `SwitchPoint`s | **Correctness-safe**: if one context mutates `Array.prototype` or calls `Object.setPrototypeOf`, other contexts conservatively take slower paths; no data corruption or cross-context visibility. |

## 3. Upfront Acceptance Thresholds (Same-Session Interleaved A/B vs `3c75408`)

Before implementing per-context isolation, the following performance and correctness thresholds are fixed:

1. **Correctness & Isolation**:
   - Permanent reflection-based cross-context isolation test passes (all built-in globals, prototypes, constructors, and built-in method objects mutated in Context A are invisible in Context B).
   - **Chunk-size invariance**: Same frozen jar run with `--chunk-size 500`, `50`, and `1` (on a representative Test262 subset including `built-ins/Object/defineProperty`) produces **100% identical pass sets**.
   - All **270 regressed cases** on `3c75408` recover to PASS with zero new positive regressions.
2. **Steady-State Guardrails** (`r10`, `i01`, `i01b`, same-session interleaved A/B):
   - No statistically significant regression (99.9% CI overlap or delta within `<= +3%`).
3. **Cold-Start & Per-Context Guardrails** (same-session interleaved A/B):
   - `ctx_new_i01`: latency delta **`<= +15%`** (`<= +0.35 ms/op`), allocation delta **`<= +32 KB/op`** (`<= +5%`).
   - `ss01` / `ss02`: median delta **`<= +10%`**.
   - Whole-process cold start (`n >= 20`, interleaved): median delta **`<= +15 ms`** (`<= +5%`).
   - If `ctx_new_i01` exceeds `+32 KB/op`, switch built-in method function objects on prototypes to lazy-on-first-access materialization (verifying shape stability in steady state).

## 4. Audited vs Unaudited Scope Boundary

- **Audited & Isolated (verified by `ContextIsolationTest` + full 103,180-case `normal`/`reverse`/`shuffle(seed=42)` order invariance)**:
  - All 30+ `SLOT_*` built-in globals, constructors, `.prototype` objects, and own `JSBuiltinMethod` function objects (`Object`, `Array`, `Function`, `RegExp`, `Date`, `Promise`, `Error` + 6 NativeErrors, `String`, `Number`, `Boolean`, `Symbol` + `Symbol.for` registry, `Proxy`, `Reflect`, `Math`, `JSON`, `console`, `Java`/`Packages`, `eval`/`parseInt`/`parseFloat`/`isNaN`/`isFinite`/`print`).
  - `JSShape` transition graph (`singleTransition` / `multiTransitions`) under `CyclicBarrier`-synchronized concurrent root-shape transitions.
- **Unaudited / Shared Runtime-Internal State (NOT yet per-context isolated; multi-tenant claim remains withheld)**:
  - `JSLinker` / `ChainedCallSite` polymorphic IC caches and `STATIC_METHOD_CACHE` (`ClassValue`).
  - `SymbolTable` global string-to-int symbol interning table & `JSShape.USER_ID_GEN` / `PRECOMPUTED_SHAPES` (monotonic across JVM lifetime).
  - `BuiltinProtector` JVM-wide volatile protectors (`arrayProtector`, `iteratorProtector`, `mathProtector`, `arraySpeciesProtector`) and `JSObject.PROTO_NUMERIC_KEY_DIRTY` / `ANY_CUSTOM_PROTOTYPE`. *(Note: `--order shuffle --seed 42` exposed 1 case—`language/statements/for-of/array-expand.js`—where JVM-wide `invalidateIteratorProtector()` switched `for-of` to a slow path that snapshots `length` instead of reading live length.)*

## Remaining Process-Wide Performance Flags (Cross-Tenant Performance Interference)

- `JSObject.PROTO_NUMERIC_KEY_DIRTY` and `JSObject.ANY_CUSTOM_PROTOTYPE` are still JVM-wide static `volatile boolean` flags.
- While they do not break semantic isolation between `JSContext` instances, **any single context triggering either flag degrades the slow-path / prototype-guard performance of all other contexts in the same JVM process** (cross-tenant performance interference / noisy-neighbor drag).
- Combined with remaining unaudited shared caches (`SymbolTable`, static `JSShape` transition trees), documentation must **not** claim "multi-tenant isolation" until these shared states are explicitly addressed or bounded.
