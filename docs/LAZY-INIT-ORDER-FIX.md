# Lazy 初始化顺序修复（a3bd553 遗留问题收口）

## 1. 背景

a3bd553 只切断了单线程下 `LazyObject.<clinit>` → `JSObjectIsFunction` → `currentObjectPrototype()` → `getObjectPrototype()`
这一条重入环，但没有处理同一机制下的其余失败模式。审计（见 [A3BD553-AUDIT.md](A3BD553-AUDIT.md)）与修复后复审确认：

1. **HEAD 上有可复现的 class-init 死锁**：0c3008a 给 `JSObjectConstructor.getPrototype()` 加了
   `currentFunctionPrototype()` fallback 后，`LazyObject.<clinit>` 会反向触发 `LazyFunction.<clinit>`，
   而 `LazyFunction.<clinit>` 又通过 `currentObjectPrototype()` 触发 `LazyObject.<clinit>`，形成环状 class-init 依赖。
   两个线程分别首次访问 `getObjectPrototype()` / `getFunctionPrototype()`（或 `new JSObject()` / `currentFunctionPrototype()`）即互等死锁（实测 3/3）。
2. **JVM 级静态默认被首个活动 realm 捕获**：
   - 一般入口：Lazy* 的 static final 在某个 ctx 的 eval 内首次 clinit 时，`currentObjectPrototype()/currentFunctionPrototype()`
     会拿到该 realm 的 prototype，`JSBuiltinMethod.realm` 被钉死在该 ctx；`LazyArray.VALUES_FN` 还会被跨 realm 共享。
   - **复审新增 B1**：`JSJavaInterop.isBuiltinSymbolCtor/isBuiltinDateCtor`（及 `isConstructor`）在 `CURRENT != null`
     时直接比较 `LazySymbol.SYMBOL` / `LazyDate.DATE`。首 eval 为 `Array.from([1])` / `Array.of(1,2)` /
     `Reflect.construct(function(){},[])` 等（经 `JSLinker.newGeneric`）时，LazySymbol/LazyDate 静态默认被首个 realm 捕获；
     并且 clinit 内的 `currentObjectPrototype()` 会取 ctx monitor，形成 `C(LazySymbol/LazyDate) → M(ctx)` 反向锁序，
     与另一线程的 `M(ctx) → C` 构成窄窗口 class-init/monitor 死锁。
   - **复审新增 B2**：正则字面量在 eval 内首次执行时，JVM 因字节码 `new JSRegExp`（JSCompiler:5296/5300）先触发
     `JSRegExp.<clinit>`；此刻 CURRENT 是 realm，静态 `REGEXP_PROTOTYPE` 的内置方法 realm 被钉在首个 realm。
3. **共享同一 JSContext 的两线程首次初始化是 check-then-set**：`realm*` 字段非 volatile、getter 非同步，
   可能产生同一 realm 两个 prototype / 构造器实例（guard 只防覆盖，不防重复创建）。
4. **`Object.is` 的 [[Prototype]] 被 a3bd553 的 `super((JSObject) null)` 变成 null**（`getPrototypeOf(Object.is) !== Function.prototype`、
   `typeof Object.is.call === 'undefined'`、`instanceof Function === false`）。
5. **复审新增 B3**：原回归测试只断言 LazyObject/LazyFunction/LazyArray 三个静态默认，且首 eval 走 `new` 快路径绕过
   `newGeneric`，捕获不会被暴露（顺序巧合 PASS）。

## 2. 修复

### 2.1 打破 class-init 环（JSContext.java）

- `JSObjectConstructor` 新增 `constructing` 窗口：`createObjectConstructor` 装配期间 `getPrototype()` 直接返回原始原型，
  **不得**解析 `currentFunctionPrototype()`；装配结束（含异常路径）置 false。这样 `LazyObject.<clinit>` 不再依赖 `LazyFunction.<clinit>`。
- `JSObjectIsFunction` 同样有 `constructing` 窗口，并新增 `getPrototype()` fallback 到创建时 realm 的 Function.prototype
  （`realm==null` 的静态默认保持中性默认），使 `Object.is` 的 [[Prototype]] 语义与 `JSBuiltinMethod` 等同类一致，
  且跨 realm 观察时不会被观察者线程的 CURRENT 改写。

### 2.1b Object.prototype / Object 构造器的安全发布顺序

`JSObjectConstructor.constructing` 是非 volatile 字段，其可见性依赖"发布它的 volatile 字段写"或
`<clinit>` 完成建立 Happens-Before。因此 `getObjectPrototype()` 必须满足：

- **先** `LazyObject.createObjectConstructor(created, null)` 走完（其 `finally` 已把 `constructing` 置 false、
  `Object.prototype.constructor` 已链接），**然后**才写 `realmObjectProto` / `realmObjectCtor` 两个 volatile 字段；
- 不能在 ctor 装配前把 `created` 提前发布到 `realmObjectProto`，否则无锁快路径读到已发布 prototype 后，
  通过 `prototype.constructor` 可拿到 `constructing == true` 的 ctor，`getPrototype()` 会瞬时错误返回 raw
  `Object.prototype` 而不是 realm 的 `Function.prototype`。

实现上另加一个**非发布**的同线程重入守卫字段 `realmObjectProtoBuilding`（只在 `synchronized(this)` 内读写、
快路径不读），这样即使未来 `createObjectPrototype/Constructor` 内部再引入 `currentObjectPrototype()` 调用，
也不会递归重入创建第二个 prototype，同时不会把半装配对象暴露给其他线程。

### 2.2 静态默认 realm-neutral 初始化

新增 `JSContext.ensureNeutralLazyInit(Class<?>)`：在 `CURRENT == null` 上下文中用
`Class.forName(..., initialize=true, lazyClass.getClassLoader())` 触发 Lazy* / JSRegExp / JSJSON 的 clinit。
所有可能首次触发这些 clinit 的入口都先经过它：

- 所有 per-realm getter 慢路径、`resolveLazyGlobal` 的 Function/Proxy/Reflect/Java 分支；
- `getBuiltinEval`/`isBuiltinEval`、`makeTypeError/RangeError/Error/SyntaxError`、`JSOps.unwrapException`；
- **`isBuiltinSymbolCtor` / `isBuiltinDateCtor`**（B1，消除 `Array.from/of`、`Reflect.construct` 等入口的捕获与反向锁序）；
- **`JSRegExp.REGEXP_PROTOTYPE`**（B2）：静态字段初始化式改为
  `JSContext.createNeutralRegExpPrototype()`，在 `CURRENT=null` 下创建静态 RegExp 原型，
  即使 clinit 由 eval 内正则字面量的 `new JSRegExp` 触发也保持 neutral。

于是 JVM 级静态默认永远在"无 realm"环境装配：原型链使用静态默认（neutral）、内置方法 `realm == null`。

### 2.3 per-realm 初始化并发安全

- 所有 `realm*` 实例字段改为 `volatile`；
- 所有 per-realm getter 改为 double-checked locking（`synchronized (this)` 慢路径 + 快路径 volatile 读）：
  Object/Function/Array、RegExp/Promise/Date/Boolean/Number/String/Symbol、Error 系列、Math/JSON/Console、
  print/parseInt/... 等内置函数、`arguments[Symbol.iterator]` 的 values 函数；
- `resolveLazyGlobal` 中直接创建 realm 对象的分支（Packages/Java/java/javax/Function/Proxy/Reflect）同样加 DCL；
- `realmSymbolRegistry` 改为 `ConcurrentHashMap` + DCL。
- **Object/Array/Promise/Function constructor 单一创建路径**：
  `getObjectPrototype()` / `getArrayPrototypeInstance()` / `getPromisePrototype()` / `getFunctionPrototype()`
  在装配 prototype 时一并创建并发布对应 realm ctor；`getObjectCtor()` / `getArrayCtor()` / `getPromiseCtor()`
  以及 `resolveLazyGlobal(SLOT_FUNCTION)` 只触发并复用该实例（仅保留不可达防御分支）。
  否则并发 host getter 的快路径可能在"临时 ctor 已发布、随后被第二个 ctor 覆盖"的窗口读到孤儿实例，
  破坏同一 realm 单实例身份。Function 另有语义问题：旧 `SLOT_FUNCTION` 直接在解析线程调用
  `createFunctionConstructor(this)`，其 `super(currentFunctionPrototype())` 会跟随解析线程的 CURRENT
  （可能为 null），得到 neutral/其它 realm 的 Function.prototype，并覆盖发布成第二个 ctor，
  导致 `Function.prototype.constructor !== Function`（host API 先解析 Function 时可见）。

### 2.4 `arguments[Symbol.iterator]` per-realm

`LazyArray.VALUES_FN` 保留为 neutral 静态默认，新增 `LazyArray.createValuesFn()`；
`JSArguments` 改用 `JSContext.currentArrayValuesFn()`（每 realm 一个实例，`realm` 指向该 ctx），不再跨 realm 共享。

## 3. 不变量（回归测试锁定）

`src/test/java/hope/magic/js/test/LazyInitOrderRegressionTest.java` + `LazyInitDeadlockChild.java` 覆盖：

1. `LazyObject.<clinit>` 不得初始化 `LazyFunction`（结构性无环，全新 JVM 子进程检查）；
2. 两线程首次初始化不挂起（context/host/array/static 四种入口，全部全新 JVM，25s 超时）；
3. 静态默认不捕获首个 realm（同 JVM：Object/Function/Array/Symbol/Date/RegExp 的原型链与内置方法 realm、无 `__onlyA__` 泄漏）；
4. **全新 JVM × 12 种"首个 eval"变体**：`Array.from([1])`、`Array.of(1,2)`、`Reflect.construct(function(){},[])`、
   `/x/`、`Symbol('x')`、`new Date()`、`Promise.resolve(1)`、`JSON`、`({})`、`[]`、`(function(){})`、`new Error('x')`，
   逐一断言 LazyObject/LazyFunction/LazyArray/LazySymbol/LazyDate/JSRegExp/JSJSON 静态默认 neutral（B1/B2/B3 的直接回归锁）；
5. `Object.getPrototypeOf(Object.is) === Function.prototype`、`instanceof Function`、`.call/.apply/.bind` 可读；
6. `arguments[Symbol.iterator]` per-realm（不同实例、B 不继承 A 的改动、各自解析到本 realm 的 Function.prototype）；
7. 同一 JSContext 两线程首次初始化：25 个 getter × 80 轮，每轮全新 ctx 且只并发调用该 getter
   （避免其它 getter 的顺序初始化掩盖竞态；修复前 `getObjectCtor` 在隔离场景约 55% 复现孤儿实例）；
8. 17 种首访问顺序下 10 项 realm 内原型身份不变量全 true；
9. proto/ctor 成对 getter 并发首次初始化一致：`getObjectCtor/getObjectPrototype`、`getArrayCtor/getArrayPrototypeInstance`、
   `getPromiseCtor/getPromisePrototype` 两类 getter 两线程交错，ctor getter 返回值必须等于 prototype 上发布的
   `constructor`（80 轮 ×3 对）；
10. host API 先解析 global ctor（`cx.get("Function")` 等）后再 eval：`Function.prototype.constructor === Function`、
    `[].constructor === Array`、`Promise.prototype.constructor === Promise`、`Object.getPrototypeOf(Function/Array) === Function.prototype` 全 true。
11. ctor getter 并发首次初始化不暴露孤儿实例：两线程并发调用同一 ctor getter（Object 2000 轮、Array/Promise 各 10000 轮），
    必须返回同一实例；该用例在修复前 Object 约 6%/轮、Array/Promise 约 0.05~0.1%/轮 必失败（对应 2 万轮复现器的 pre-fix 失败证据）；
12. Object.prototype/ctor 安全发布顺序：并发读者一旦从 volatile `realmObjectProto` 看到 prototype，其
    `constructor` 必须已存在且 `constructing == false`（10000 轮，pre-fix 在第 1 轮即失败：
    "published Object constructor is still assembling (constructing==true)"）。

## 4. 验证（本机 JDK 25 / Gradle 9.7.1，`--offline`）

| 检查 | 结果 |
|---|---|
| `./gradlew :test --offline --rerun-tasks`（全量单测） | **PASS**（1m16s） |
| `LazyInitOrderRegressionTest`（含 12 个 fresh-JVM 捕获变体） | **PASS** |
| 死锁探针 4 种入口（修复前 3/3 确定性死锁） | 全部不再挂起 |
| 静态默认捕获 / 跨 realm VALUES_FN / Object.is 探针 | 全部转为期望值 |
| B1/B2 回归锁（捕获子进程测试在修复前对 `Array.from`/`Array.of`/`Reflect.construct`/`/x/` 必失败） | 修复后 12/12 PASS |
| Object/Array/Promise/Function ctor 单实例回归（隔离跑 `sameContextFirstInitIsSerialized`，修复前约 55% flake；独立 2 万轮 getObjectCtor 竞态对照 7.5%→0；Array/Promise 2 万轮对照 1e-3 量级→0） | 修复后连续隔离运行 3/3 PASS |
| host-first global 解析：`Function.prototype.constructor === Function` 等链接 | 修复前 FAIL（Function 断言 false）→ 修复后 PASS |
| ctor getter 并发单实例强回归（Object 2000 / Array 10000 / Promise 10000 轮） | 修复前对应 2 万轮复现器 object 6%、array/promise 0.05~0.1% → 修复后 PASS（用例约 3~4s） |
| Object.prototype/ctor 安全发布顺序（10000 轮并发读者） | 修复前第 1 轮 FAIL（constructing==true 暴露）→ 修复后 PASS |
| `scripts/bench_steady.py --reps 2` | **PASS**：richards +2.9%（band 10%）、deltablue −1.4%（band 8%）、splay +9.3%（band 25%） |

## 5. 边界

- 同一 JSContext 的多线程并发 eval 仍不是文档承诺的用法（globals 等仍按单线程设计）；
  本次把 per-realm builtin 懒初始化做成并发安全，不再产生重复实例/发布撕裂。
  极端情况下另一线程可能在极短窗口看到 prototype 已发布但 `constructor` 链接尚未建立（volatile 发布顺序所致，不承诺用法）。
- JVM 级 `BuiltinProtector` 保护器、`SymbolTable` 等共享状态语义未变（审计文档已列为未审计共享状态）。
- 静态默认对象仍作为 `CURRENT == null` 时的 fallback 存在，但现在保证 realm-neutral（包括 Symbol/Date/RegExp）。
- 直接调用 `LazyObject.definePropertyCore` 等 static 方法没有显式 ensure；当前所有活路径都先经 getter 的
  `ensureNeutralLazyInit`，未来新增首触路径需遵守同一约束。
