# a3bd553 修复完整性审计：重入 bug 是否完全修好？

- 结论：**没有完全修好。** 该提交只切断了单线程的一条重入环（目的达成，可验证），但同一初始化机制下的其余问题（并发首次初始化、静态默认被首个 realm 捕获、语义副作用）未覆盖；且当前 HEAD 上，"补齐"该修复的后续提交 0c3008a 把这类问题升级为**可复现的 class-init 死锁**。
- 审计对象：commit `a3bd553732ee25439961d08a17ae16d16ebefbb6`（2026-12-05 06:33:53）。仓库 HEAD=`afba7b4`（该提交后 77 个提交，仍为其祖先）。
- 环境：JDK 25.0.5 / Gradle 9.7.1 / `--offline`，全部结论来自实跑，不是纯阅读。

---

## 1. 该提交确实修好了什么（已验证）

a3bd553 的动作：`JSObjectIsFunction` 构造器加 `super((JSObject) null)`（JSContext.java:554-560），切断
`LazyObject.<clinit>` → `new JSObjectIsFunction()` → `JSObject()`（JSObject.java:516-518）→ `currentObjectPrototype()`（JSContext.java:7914）→ `getObjectPrototype()` 这条自类重入环；
并给 `getObjectPrototype/getFunctionPrototype/getArrayPrototypeInstance` 加"已初始化则不覆盖"guard（HEAD 行 7477-7482、7500-7505、7537-7543）。

首访问矩阵（每次全新 JVM，首个操作变化）：
| 首次操作 | 修复前 ac64d9c | 修复提交 a3bd553 | HEAD afba7b4 |
|---|---|---|---|
| `({})` / `[]` / `Function.prototype` / `getObjectPrototype()` … | `objCtor=false`、`fnProtoFn=false`、`arrProtoObj=false`、`objInstFn=false`（大范围坏） | `objCtor=true`、`fnProtoFn=true`、`arrProtoObj=true`、`objInstFn=false` | 同上 + `objInstFn=true` |
| `Object.is` 相关 | `getPrototypeOf(Object.is)!==Function.prototype` | 仍 false | **仍 false** |

即：**重入环本身已修**；`ContextIsolationTest` 在 HEAD 通过；把 guard 反向移除后，首访问 `({})` 会重新坏掉（`objCtor=false`）。

## 2. 未修 / 新问题（按机制）

### A. 两个线程竞争首次初始化

- 受支持用法（两线程各自独立 JSContext + `eval`）：安全。30 个全新 JVM 子进程 × 2 线程 barrier 对齐全部 PASS；本机 200 轮同场景 PASS。
- 未承诺用法（共享同一 JSContext 两线程首访问）：**仍坏**。guard 是非原子 check-then-set、`realm*` 字段无 volatile/锁（JSContext.java:7359-7469）。实跑：本机 3 次中 2 次出现同一 realm 两个 Object.prototype（1/500）；另一组 1000 轮出现 8 轮 `Function.prototype.constructor!==Function`、`Function.prototype.__proto__!==Object.prototype`（0.8%）。
- **最严重：HEAD 上可确定性死锁（3/3）**。根因是**环状 class-init 依赖**：
  - `LazyObject.<clinit>`（1547-1548）→ `createObjectConstructor` → `JSObject.put("constructor")`（JSObject.java:1037→1004）→ `JSObjectConstructor.getPrototype()`（HEAD 600-604，由 **0c3008a** 引入）→ `currentFunctionPrototype()` → `LazyFunction.<clinit>`；
  - `LazyFunction.<clinit>`（6864）→ `createFunctionPrototype()`（6867-6868）→ `currentObjectPrototype()` → `LazyObject.<clinit>`。
  - 两线程分别首触 `getObjectPrototype()`/`getFunctionPrototype()`（或 `new JSObject()` vs `currentFunctionPrototype()`；或 Array vs Function）即互等死锁，JVM 不检测。实测线程栈：
    - T1: `LazyObject.<clinit>` → `createObjectConstructor` → `JSObjectConstructor.getPrototype` → `currentFunctionPrototype`（等 LazyFunction 锁）
    - T2: `LazyFunction.<clinit>` → `createFunctionPrototype` → `currentObjectPrototype`（等 LazyObject 锁）
  - 版本边界：在 a3bd553 检出点 **不死锁**（`LazyObject` clinit 不拉 `LazyFunction`，已用 `Unsafe.shouldBeInitialized` + 死锁探针验证）；该环是 0c3008a（a3bd553 后第一个提交，06:53:34）引入的**新回归**。纯 JS 两线程 `eval` 未复现（编译路径顺序不同），但公共 API（`new JSObject()`、`getObjectPrototype/getFunctionPrototype`）即可触发。

### B/C. 默认实例/静态注册表装配时机（先自定义 realm，再首访特殊懒类）

- 首次 clinit 在 `CURRENT==null` 下发生：静态默认自洽、干净（PASS）。
- 首次 clinit 发生在某个 ctx 的 eval 内：JVM 级静态默认被**首个活动 realm 永久捕获**（实测）：
  - `LazyFunction.FUNCTION_PROTOTYPE.getPrototype() == ctxA.Object.prototype`（ctxA 写入的 `__onlyA__` 出现在静态默认 Function.prototype 的原型上）；
  - `LazyArray.ARRAY.getPrototype() == ctxA.Function.prototype`（`createArrayConstructor` 的 `currentFunctionPrototype()`，JSContext.java:2520）；
  - 静态默认 `OBJECT_PROTOTYPE.hasOwnProperty.realm == ctxA`（`JSBuiltinMethod` 构造器 `this.realm = CURRENT.get()`，JSContext.java:823-830）。
- 可观察泄漏（非纯理论）：`arguments[Symbol.iterator]` 是**静态共享实例** `LazyArray.VALUES_FN`（2493，被 `JSArguments` 987 注入每个 realm）——ctxA 与 ctxB 拿到同一函数对象，A 写入的属性 B 可见（`__leak__='fromA'`），且其 `[[Prototype]]` 解析到 **A** 的 `Function.prototype`。
- 纯 ctxB JS 的 26 个常规表面未发现泄漏；contextless fallback（`current*Prototype`、`new JSObject()` 等）可触及被捕获的 realm（host 级可观察，并把首个 ctx 永久强引用住）。

### 语义副作用（HEAD 未修）

`super((JSObject)null)` 使 `Object.is` 的 `[[Prototype]]` 恒为 **null**（JSObject.java:405-407），而同类内置函数都有 `currentFunctionPrototype()` fallback（JSBuiltinMethod:853、JSBuiltinConstructor:1021、JSObjectConstructor:600…），唯独 `JSObjectIsFunction` 没有。实测 HEAD：`Object.getPrototypeOf(Object.is) !== Function.prototype`、`typeof Object.is.call === 'undefined'`、`Object.is instanceof Function === false`（直接写 `Object.is.call(...)` 能跑只是编译器特判）。

### 该提交自身也不完整

- a3bd553 检出点 `Object.getPrototypeOf(Object) === Function.prototype` 为 **false**；20 分钟后 0c3008a 用 `JSObjectConstructor.getPrototype()` override 才补上（HEAD 为 true）。
- 3 个 guard 只防"覆盖"，不防"重复创建"：重入/竞争时 `created` 被丢弃，白造 realm 原型与构造器。

## 3. 版本时间线

| 提交 | 时间 | 状态 |
|---|---|---|
| ac64d9c | 06:30:23 | 重入 bug 存在：首访问 `({})`/`[]` 等即坏 |
| **a3bd553** | **06:33:53** | 切断重入环；仍缺 Object ctor 原型、Object.is 原型、并发/捕获 |
| 0c3008a | 06:53:34 | 补 Object ctor 原型；**引入 LazyObject↔LazyFunction clinit 环 → 双线程死锁** |
| HEAD afba7b4 | … | 上述死锁 + 共享 ctx TOCTOU + 静态捕获/VALUES_FN 泄漏 + Object.is 原型均未修 |

## 4. 证据与复现

主工作树新增探针（untracked，仅测试，未改生产代码）`/home/ubuntu/code/magic-js/src/test/java/hope/magic/js/test/`：
- `FixCommitProbeTest`、`FirstAccessMatrixProbeTest`：首访问顺序矩阵（`PROBE_GETTER=<entry>` 每次全新 JVM）
- `StaticCaptureProbeTest`、`MixedCaptureProbeTest`、`ClinitOrderDiagTest`：静态默认捕获与 clinit 边
- `CrossRealmSharedProbeTest`：VALUES_FN 跨 realm 泄漏
- `SameContextRaceProbeTest`、`SeparateContextRaceProbeTest`：并发首次初始化
- `ClinitDeadlockProbeTest`、`HostApiDeadlockProbeTest`、`ContextApiDeadlockProbeTest`、`ArrayFunctionClinitDeadlockProbeTest`、`PureJsDeadlockProbeTest`：死锁矩阵
- `ObjectIsProbeTest`：Object.is 语义

命令示例：
```bash
cd /home/ubuntu/code/magic-js
bash ./gradlew :test --tests 'hope.magic.js.test.ClinitDeadlockProbeTest' --offline --rerun-tasks -i
PROBE_GETTER=literalObject bash ./gradlew :test --tests 'hope.magic.js.test.FirstAccessMatrixProbeTest' --offline --rerun-tasks -i
```
对比 worktree：`/home/ubuntu/code/magic-js-at-fix`（a3bd553）、`/home/ubuntu/code/magic-js-prefix`（ac64d9c）、`/home/ubuntu/code/magic-js-probe`（队友 30 个全新 JVM 竞态探针与 XML 证据）。

## 5. 若要把这套机制真正修好（建议方向）

1. 拆掉 `LazyObject→LazyFunction` 的 clinit 边：`JSObjectConstructor.getPrototype()` 在 clinit 期间不得解析 `currentFunctionPrototype()`（延迟到首次读取，或 clinit 阶段返回占位）。
2. 静态默认 `Lazy*` 只允许 realm-neutral 构造（clinit 内禁止 `current*Prototype()`/`CURRENT.get()` 参与），realm 对象一律由 per-registry getter 新建；`LazyArray.VALUES_FN` 改为 per-realm。
3. `JSObjectIsFunction` 补 `getPrototype() → currentFunctionPrototype()` fallback（与 JSBuiltinMethod 一致）。
4. realm 初始化用每 context 的锁/状态机（或 volatile + 双检），guard 从"不覆盖"改为"只创建一次并安全发布"。
5. 加两类回归测试：JVM 级 clinit 顺序矩阵（fresh JVM/子进程）+ 双线程首初始化死锁超时断言。
