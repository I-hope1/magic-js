# Property Model & Sparse Array Design Probe (Step 3 Pre-Implementation)

Date: 2026-12-05 | Base commit: `1735553`

## 1. Current State: Three Questions Answered from Source

### Q1: Where do property attributes (`writable` / `enumerable` / `configurable` / `accessor`) live?
- **Already encoded inside `JSShape`** (`src/main/java/hope/magic/js/runtime/JSShape.java:57-61`):
  - `FLAG_ACCESSOR = 1 << 2` (`0x04`)
  - `FLAG_NOT_WRITABLE = 1 << 3` (`0x08`)
  - `FLAG_NOT_ENUMERABLE = 1 << 4` (`0x10`)
  - `FLAG_NOT_CONFIGURABLE = 1 << 5` (`0x20`)
  - Packed into `long slotTypes` (8 bits/slot for inline slots `0..7`) and `byte[] overflowTypes` (slots `8+`), with canonical `updatePropertyType(offset, newType)` transitions.
- **Why `built-ins/Object` still has ~1,951 ES5 failures**:
  1. `Object.defineProperty` (`JSContext.definePropertyCore`, line 1550) throws raw `RuntimeException("TypeError: ...")` instead of `JSContext.makeTypeError(...)`, misses several ES5 §8.12.9 redefinition/default checks, and does not properly track descriptors on `JSArray` dense numeric indices (`0 should be an own property`, `176` cases).
  2. `Object.freeze`, `seal`, `preventExtensions`, `isFrozen`, `isSealed`, `isExtensible` are not implemented in `LazyObject`.
  3. `getter called once` (`115` cases) comes from `definePropertyCore` / property-descriptor conversion reading descriptor fields (`enumerable`/`configurable`/`value`/`writable`/`get`/`set`) multiple times or in non-spec order.

### Q2: Where does `extensible` live?
- **Currently nowhere**: neither `JSShape` nor `JSObject` has an `extensible` flag.
- **Recommended design — encode `extensible` directly in `JSShape`**:
  - Add `public final boolean extensible;` to `JSShape` (default `true` on `ROOT`, `createInitShapeForProto`, and normal add/update transitions; inherited across transitions).
  - Add canonical `JSShape` transitions `preventExtensions()`, `seal()`, and `freeze()` cached in `multiTransitions` using reserved high-bit transition tags (e.g. `PREVENT_EXT_TAG`, `SEAL_TAG`, `FREEZE_TAG`, disjoint from `propId << 6` and `UPDATE_TYPE_TAG`).
  - `seal()` produces a shape with `extensible = false` and `FLAG_NOT_CONFIGURABLE` set on all existing slots; `freeze()` sets `extensible = false` and `FLAG_NOT_CONFIGURABLE | FLAG_NOT_WRITABLE` on all data slots (leaving accessors with `FLAG_NOT_CONFIGURABLE`).
  - **Lazy materialization**: Register `freeze`/`seal`/`preventExtensions`/`isFrozen`/`isSealed`/`isExtensible` in `JSContext.LazyObject` (static prototype/ctor shape, zero per-`JSContext` allocation cost).

### Q3: What does the `setProp` IC currently check?
- In `JSLinker.java` (lines 770, 794, 828, 840, 1440, 1709, 4287), **existing-property `setProp` ICs already refuse fast-path installation whenever `s.isAccessor(offset) || !s.isWritable(offset)`**.
- **For add-property transitions (`setProp` adding a new key)**: add a single compile/link-time check `if (!shape.extensible)` in `JSLinker` before installing a `shape -> nextShape` transition IC so non-extensible objects fall to slow-path `JSObject.put()`, which ignores (non-strict) or throws `TypeError` (strict).
- **Hot-path impact on normal extensible objects**: **ZERO extra instructions** on `getProp` and `setProp` (guard remains `target.shape == expectedShape`; frozen/non-extensible objects simply have a distinct `JSShape` instance and naturally miss the fast-path guard).

## 2. Sparse Array Elisions `[, , 1]` Probe (`JSArray.getElement`)

- **Can existing storage distinguish holes from `undefined` and `null` without adding branches to `getElement`?**
  - **YES — `JSArray` ALREADY implements hole sentinels** (`JSArray.java:13-21, 207-248`):
    - `Object[] elements` uses `JSArray.HOLE` (distinct from both `null` and `JSUndefined.INSTANCE`).
    - `double[] doubleElements` uses `JSArray.HOLE_DOUBLE_BITS = 0x7FF0000000000001L`.
    - `getElement(int)` and `getElementDouble(int)` **already check `!= HOLE` / `!= HOLE_DOUBLE_BITS` on the fast path**.
  - Therefore, parsing `[, , 1]` in `JSParser` and emitting `JSArray.HOLE` in `JSCompiler` adds **0 new branches** to `JSArray.getElement`.
  - Follow-up verification needed when implementing elisions: confirm `in` operator (`JSOps.in`), `Object.prototype.hasOwnProperty`, `Object.keys`, and `Array.prototype.forEach/map/reduce/some/every/filter` skip `HOLE` slots while preserving explicit `undefined` slots.

## 3. Recommended Implementation Order (with Mandatory Same-Session Interleaved Guardrails)

1. **`JSShape` `extensible` + `preventExtensions()` / `seal()` / `freeze()` transitions + `JSLinker` `!shape.extensible` link-time guard** (zero hot-path branches).
2. **`definePropertyCore` spec compliance**: `JSContext.makeTypeError`, single-read `ToPropertyDescriptor` (fixes `getter called once`), ES5 §8.12.9 redefinition rules, `JSArray` index descriptor support.
3. **`Object.preventExtensions` / `seal` / `freeze` / `isExtensible` / `isSealed` / `isFrozen`** in `LazyObject` (lazy static shape, 0 per-context cost), followed by `defineProperties` / `create` descriptor validation.
4. **Sparse array elisions `[, , 1]`** in `JSParser`/`JSCompiler` + `in`/`hasOwnProperty`/`Array.prototype` hole-skipping audit.
5. **Mandatory guardrails per commit** (same-session interleaved A/B): `r10`, `i01`, `i01b`, `ss01`, whole-process cold start (`n >= 20`), `ctx_new_i01`, plus full 103,180-case Test262 regression gate.

## 4. Architecture Clarifications (Pre-Phase-2 Audit)

1. **Array elements are NOT in `JSShape`**: Encoding attributes and `extensible` into `JSShape` covers named properties only. `Object.freeze(arr)` and array index descriptors (`176` ES5 cases) require `JSArray`-side state and write-path checks (`JSIndexOps.setIndex`, `JSArray.push`), e.g. clamping writable capacity to `0` on frozen arrays so writes fall naturally to slow path. Array element attributes will be designed in a separate document in Phase 4 after ordinary-object `extensible`/`seal`/`freeze` land.
2. **Stale prototype-chain IC gap confirmed**: `JSLinker` add-property transition ICs do **not** currently call `proto.registerProtoSite(site)`. If a call site warms up `child.x = 1`, then `proto.x` is later frozen or made non-writable/accessor via `defineProperty`, the installed transition IC would bypass the prototype check. Phase 2 must register prototype sites on add-property transitions and include a dedicated warm-IC -> freeze-proto -> assign-child regression test.
3. **`LazyObject` sharing caveat**: `JSContext.LazyObject.OBJECT_PROTOTYPE` and `OBJECT` are currently `static final` JVM-wide singletons shared across `JSContext` instances (explaining `new JSContext()`'s 0.01 ms cost, but meaning cross-context mutations to `Object.prototype` / `Object.freeze` are visible across contexts). Adding new built-in methods to `LazyObject` keeps `ctx_new_i01` allocation flat, while true multi-tenant per-context isolation would require lazy per-context instantiation sharing only immutable `JSShape` metadata.
4. **Shape size & frozen-vs-normal polymorphism guardrails**: Because `JSShape` layout previously showed sensitivity on `r10` (`INLINE_PROPERTY_CAPACITY=16` regressed `+14.5%`), Phase 2/3 must run same-session interleaved guardrails (`r10`, `i01`, `i01b`, `ss01`, cold start `n>=20`, `ctx_new_i01`) plus a dedicated mixed frozen-and-normal object monomorphic-to-bimorphic microbenchmark.
