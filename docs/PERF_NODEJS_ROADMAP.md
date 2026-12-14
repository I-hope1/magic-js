# 性能路线：向 Node.js 稳态性能看齐 (Performance-to-Node.js Roadmap)

> 目标：把 MagicJS 在代表性 JS 工作负载上的**稳态执行时间**逐步压到 Node.js (V8) 同一量级。
> 本文档是长期路线的公开账本：基线、剖析证据、每轮优化记录、回归门禁与测量协议。
> 所有数字都来自**同一会话内交错 A/B**；跨会话/跨机器绝对值因容器漂移不可比。

## 1. 测量协议

- 工具：`python3 scripts/compare_nodejs.py --jar build/libs/magic-js-1.0.0-all.jar --reps 3`
  （MagicJS CLI 与 `node` 交错执行完全相同的 JS 文件，各取 3 轮中位数；计时来自脚本内部
  `Date.now()`，因此是引擎稳态时间，不含 JVM 启动/类加载）。
- 工作负载：
  - Octane 子集（仓库内 `src/test/resources/benchmarks/octane/`）：`splay`、`deltablue`、`richards`；
    在临时目录拼接 `base.js` + 用例 + 统一 driver（`Setup()` 一次，循环 `run()` N 次后 `TearDown()`，
    打印 `TOTAL_MS`），两个引擎执行同一文件。
  - `extra_bench_10x.js`：`intCrypto`、`polyDeltaBlue`、`rayTrace`、`navierDense` 四个 kernel（自带
    warmup 3 次 + 5 次计时，取中位数）。
- 引擎内部性能门禁（不含 node）：JMH `GuardrailBaselineJmhBench` 的 4 个 magic-only 方法
  （`st01`、`ss01`、`ss02`、`ss03`），同会话交错 A/B，`-f 3 -wi 2 -i 3 -w 200ms -r 200ms`。
- 语义门禁：`bash gradlew test`（518 用例）+ 全量 Test262 回归门禁
  （`scripts/run_test262.py --max-per-subdir 0`，相对 `benchmarks/results/2026-12-04/test262-full/magic_passed.txt`）。

环境：4 核 aarch64 Linux 容器；Node.js v26.13.0；`/home/ubuntu/.jdks/temurin-21.0.13`
（HotSpot C2；当前环境**没有** GraalVM JDK，Graal/JavaInterop 门禁仍不可运行）。

## 2. 基线（commit `34ecb31`，Phase 4g 归档 jar）

| workload | MagicJS (ms) | Node (ms) | 倍率 (magic/node) |
| --- | ---: | ---: | ---: |
| `oct_splay` (400×) | 923 | 188 | **4.91×** |
| `oct_deltablue` (4000×) | 9419 | 481 | **19.58×** |
| `oct_richards` (600×) | 1052 | 90 | **11.69×** |
| `extra_intCrypto` | 23 | 9 | **2.56×** |
| `extra_polyDeltaBlue` | 15 | 4 | **3.75×** |
| `extra_rayTrace` | 16 | 13 | **1.23×** |
| `extra_navierDense` | 21 | 11 | **1.91×** |

原始 JSON：`benchmarks/results/2026-12-08/nodejs-compare/baseline-4g.json`。
可以看到：数值内核（rayTrace/intCrypto/navierDense）差距 1.2~2.6×，而**对象/调用密集**的
Octane 用例差距 5~20×——瓶颈集中在对象分配、属性访问 IC、方法调用分派与装箱，而不是算术。

## 3. 剖析证据（async-profiler, `event=cpu/alloc`, aarch64）

`oct_splay`（1000 次 run，CPU）叶子占比：
- `MagicJSFunction_7.call2`（`GeneratePayloadTree`）19.6% —— 对象/数组/字符串分配 + 递归
- `FastAccessor.getSlot0DoubleAsObject` 11.7% —— double 槽位读成 `Object` 时的装箱
- `java.lang.invoke.MethodHandle.invokeBasic` 6.3% + LambdaForm/DirectMethodHandle 若干 —— indy/guard 链未完全内联
- `JSObject.<init>` 3.9%、`JSArray.<init>` 2.5%，`ThreadLocal.get`（+`getEntry`）~2.5% —— 每次 `new` 都走 `CURRENT.get()` 取 realm 原型
- `StringConcatFactory` ~5%（用例本身 `'String for key ' + tag` 的字符串拼接）

`oct_splay`（alloc）：`JSObject` 39.7%、`JSArray` 21.4%、`byte[]` 13.2%、`double[]` 10.7%、`String` 5.7%、
`HashMap` 4.9%（**每个 JSArray 构造都 `new HashMap()` 作稀疏槽**）、`Double` 4.0%。

`oct_deltablue`（4000 次 run，CPU）叶子占比：
- `MethodHandle.invokeBasic` **23.5%** —— megamorphic invoke 站点经 `linkToCallSite` → guard → invokeBasic 通用路径
- `JSPolyGuards.megaInvoke0` 4.3% 叶子（inclusive 35%）、`megaInvoke1` inclusive 20% —— 多态调用缓存 hash + 接口调用
- `FastAccessor.getSlot1DoubleAsObject` 6.1%、`getSlot0DoubleAsObject` 2.2%、`ValueConversions.boxDouble` 3.8%、`Double.valueOf` 2.1% —— 装箱
- `JSLinker.getJSArrayLengthObj` 2.6% —— `arr.length` 以 `Object` 返回（装箱）
- `vtable stub` 3.3%（接口调用）、`isExactShape` 2.5%

结论：**属性读装箱 + indy/MH 调用分派 + 分配器/GC** 是三个最大结构性瓶颈；需要多轮分而治之。

## 4. 已落地优化（P1，2026-12-08）

### P1-a 单侧成员访问关系比较 IC `cmpPropValue`（`JSCompiler` + `JSLinker`）
- 现状：`JSCompiler` 只在**两侧都是成员访问**时用 `cmpProps` IC；`x < obj.prop` / `obj.prop < x`
  落回 `JSOps.isLt(obj,obj)` 通用路径——先 `getProp` 装箱，再 `toDouble` 拆箱。
- 新增 indy `cmpPropValue`（BSM 参数：属性名、比较 opcode、成员是否在左），IC 在目标 shape 的
  槽位是 double 时直接 `getDoubleSlot` 比较（`cmpPropValueDoubleFast`），对象槽读原始槽位后走
  `cmpRel`；缺失/访问器/原型链一律 fallback 到通用语义（求值顺序与 getter 调用次数保持规范）。
- 正确性约束：成员在左时要求右侧表达式 side-effect-free（否则会把 `obj.prop` 的读取推迟到 RHS
  求值之后，破坏 `getA,sideEffect` 的求值顺序）；成员在右时天然满足规范顺序。
- 效果：IC census 上 6 个站点从通用 `isLt` 路径切到新 IC；`oct_splay` 中
  `FastAccessor.getSlot0DoubleAsObject` 从 11.7% 叶子降到 0.2%，`cmpPropValueDoubleFast` 仅 0.5% inclusive。

### P1-b `JSArray` 稀疏槽惰性分配
- 现状：`private final Map<Long, Object> sparse = new HashMap<>()` —— 每个数组实例（含纯稠密数组
  字面量）都分配一个 `HashMap`。
- 改为按需分配（`sparseMap()`/`hasSparse()`/空值守卫），纯稠密数组不再为稀疏结构付出分配成本；
  `hasOnlyDense`/稀疏遍历等热路径由 `isEmpty()` 改为 `!hasSparse()` 的 null 检查。
- 效果：`oct_splay` 1000 次 run 从 ~1990ms 降到 ~1860ms（**-6.5%**）；分配剖析中 `HashMap` 项消失。

### P1-c `arr.length` 关系比较免装箱（`cmpPropValueGeneric`）
- `cmpPropValue` 的通用 fallback 对 `JSArray` 的 `length` 直接取 double 长度比较，避免
  `getJSArrayLengthObj` 把长度装箱成 `Double`。

### P1 后的完整套件（同一会话，3 轮中位数）

| workload | 基线 (ms) | P1 后 (ms) | Node (ms) | P1 后倍率 |
| --- | ---: | ---: | ---: | ---: |
| `oct_splay` | 923 | 904 | 192 | 4.71× |
| `oct_deltablue` | 9419 | 9059 | 482 | 18.79× |
| `oct_richards` | 1052 | 1059 | 91 | 11.64× |
| `extra_intCrypto` | 23 | 23 | 9 | 2.56× |
| `extra_polyDeltaBlue` | 15 | 15 | 4 | 3.75× |
| `extra_rayTrace` | 16 | 16 | 13 | 1.23× |
| `extra_navierDense` | 21 | 21 | 11 | 1.91× |

收益：`oct_splay` -2.1%、`oct_deltablue` -3.8%（`Splay` 1000 次 run 的单独测量为 -6.5%），
其余 kernel 持平（噪声 ±1% 内）。单轮收益有限符合预期：P1 只处理了剖析里约 10% 的装箱与一次分配，
结构性瓶颈仍在。

引擎内部 JMH 门禁（4 个 magic-only 方法，同会话交错 A/B，`-f 3 -wi 2 -i 3`）：

| benchmark | 基线 4g | P1 | 变化 |
| --- | ---: | ---: | ---: |
| `st01_proto_churn_steady` | 51.484 ± 5.597 | 52.134 ± 7.481 | +1.3%（CI 重叠） |
| `ss01_r10_deltablue_cold` | 258.233 ± 89.514 | 241.251 ± 62.510 | -6.6%（CI 重叠） |
| `ss02_r05_poly_cold` | 12.698 ± 3.948 | 11.843 ± 3.875 | -6.7%（CI 重叠） |
| `ss03_proto_churn_cold` | 148.641 ± 37.421 | 145.152 ± 26.503 | -2.3%（CI 重叠） |

全量 Test262 回归门禁（103,180 例）：**PASS=35,887，与基线完全一致，0 hard regressions，
0 timeout/accidental flips**。

原始数据：`benchmarks/results/2026-12-08/nodejs-compare/`
（`baseline-4g.json`、`after-p1.json`、`jmh_p1_base.txt`、`jmh_p1_new.txt`）。

### P2 megamorphic 调用分派接入 shape→callee 缓存（`ChainedCallSite`）

- 现状（剖析）：`oct_deltablue` 中 `MethodHandle.invokeBasic` 占 23.5% 叶子，`JSJavaInterop.invokeGeneric`
  在多态调用微基准里每 call 都出现：poly 原型调用站点到达 cap（`polyInvokeCount >= FLAT_INVOKE_CAP`）
  且 `effectiveCap == MAX_CHAIN_DEPTH` 时，代码直接退回 `megamorphicTarget`（`InvokeMH.INVOKE_GENERIC`），
  即**每次调用都按 methodName 做一次通用属性解析**（`SymbolTable.lookupId` → `ConcurrentHashMap` →
  `String.equals` → 原型链查找）。只有当 cap 被强制设成小于 `MAX_CHAIN_DEPTH` 时才会走
  `downgradePolyInvokeToMega()` 的 shape→callee 直映射缓存。
- 修复：`commitPolyProtoInvokeDirectLocked` 的 cap 分支统一改为 `downgradePolyInvokeToMega()`，
  让所有超限调用站点都走 32 槽直接映射的 `MegaEntry`（shape + expectedProto + callee）快速分派；
  `downgradePolyInvokeToMega` 对 `$invoke$`（直接函数调用）保持原有 JSFuncMH 守卫路径不变。
- 效果（同一会话 A/B，中位数，`perf1` = P1 归档 jar）：

| workload | P1 (ms) | P2 (ms) | 变化 |
| --- | ---: | ---: | ---: |
| `oct_deltablue` | 8996 | 9017 | +0.2%（噪声内） |
| `oct_splay` | 929 | 913 | **-1.7%** |
| `oct_richards` | 1035 | 962 | **-7.1%** |
| `extra_intCrypto` / `polyDeltaBlue` / `rayTrace` / `navierDense` | 22 / 15 / 16 / 21 | 23 / 15 / 16 / 21 | 0%（1ms 量化噪声内） |

> 说明：P2 的收益集中在“多态调用密集”的场景。单次 3 轮套件里 `extra_rayTrace` 曾出现 9ms 与 16ms
> 两档波动（该 kernel 不含多态调用，属主机噪声）；以严格逐 workload 交错的 5 轮 A/B 与 JMH 门禁为准。

- JMH 门禁（同会话 A/B）：`st01_proto_churn_steady` **50.068 → 25.126 ms/op（-49.8%）**，
  `ss02` -3.2%、`ss01` -0.6%、`ss03` +2.1%（CI 重叠）——`st01` 正是原型链方法分派的 churn 场景，
  与本次修复方向一致。

- 专项微基准（8 种接收者形态的 megamorphic 方法调用，5M 次计时）：**324ms → 128ms（-60%）**；
  诊断计数显示 20M 次调用中 `invokeGeneric` 从 19,999,994 次降到 0，mega 缓存命中 19,999,986 次，
  只有 8 次走慢路径。
- 过程记录：期间试过“把 megaInvokeN 拆成 megaTry+包装器”“mega 缓存 32→256 槽”“命中路径内联
  expectedProto 检查”等变体，均在 A/B 中表现为噪声或回退（DB +2.7%~+9.8%），已回退；最终只保留
  上述 4 行语义补丁（最小 diff），该结论也写进本文档以避免下一轮重复踩坑。

### P3 字面量构造走词法 realm 原型（去掉每次分配的 ThreadLocal 查找）

- 现状：对象/数组字面量的构造分别走 `new JSObject(shape, doubleMask)` 与
  `JSArray.fromDoubleElements/fromElements(...)`，其内部都用 `JSContext.currentObjectPrototype()` /
  `currentArrayPrototype()`——即 `ThreadLocal CURRENT.get()` 取**动态** realm 原型。
  Splay 的 payload 生成每轮创建约 5,000 个对象字面量，累计 5M 次 ThreadLocal 查找；
  且按规范，字面量应使用**词法 realm**（执行该函数的 realm，即编译期已知的 `cx`），
  跨 realm 调用时 ThreadLocal 的“当前 realm”语义本身是错的。
- 修复：
  - `JSObject` 增加 `(JSShape, long, JSObject prototype)` 构造器；对象字面量编译路径改为
    `new JSObject(PRECOMPUTED_SHAPES[id], doubleMask, cx.getObjectPrototype())`；
  - `JSArray` 增加 `fromDoubleElements(double[], JSObject prototype)` /
    `fromElements(Object[], JSObject prototype)` 重载，数组字面量编译路径改为传入
    `cx.getArrayPrototypeInstance()`；原有单参重载保留（供其它调用点使用）。
- 效果（同一会话 A/B，中位数，`perf2` = P2 归档 jar；5 轮/项）：

| workload | P2 (ms) | P3 (ms) | 变化 |
| --- | ---: | ---: | ---: |
| `extra`-style 对象字面量微基准（10M 次 `{a,b,c,d}`） | 130 | 110 | **-15.4%** |
| 对象+数组字面量微基准（5M 次 `{arr:[0..9], str, n}`） | 587 | 543 | **-7.5%** |
| `oct_splay` | 903 | 856 | **-5.2%** |
| `oct_richards` | 1037 | 998 | **-3.8%** |
| `oct_deltablue` | 9156 | 9112 | -0.5%（噪声内） |

- JMH 门禁（P2↔P3 A/B）：`ss01_r10_deltablue_cold` 169.63 → 164.40 ms/op（-3.1%）；
  `st01` 25.16 → 25.29、`ss02` 10.66 → 10.56、`ss03` 134.96 → 136.95（CI 重叠）。
- 全量 Test262 回归门禁：PASS=35,887，0 hard regressions、0 flips、0 timeout flips。
- 语义收益：字面量原型现在严格来自词法 realm，跨 realm 调用不再受“当前 realm”影响。
- 本轮另有三条被证伪的猜想（均已回退，记录以免重复）：`$invoke$` 改静态桥（微基准 neutral）、
  数组 length 返回 Integer、`getSlotNDoubleAsObject`/length 的小整数 Double 缓存（在 splay/richards
  上回退——C2 逃逸分析本就能消除可标量替换的装箱，缓存查表反而阻止优化）。

### P4 属性-属性相等比较融合 IC（消除两侧 double 槽装箱）

- 剖析（P3 归档 jar，`oct_deltablue` 分配采样）：**67.8% 的分配样本是 `java.lang.Double`**，其中 72%
  来自 `FastAccessor.getSlot1DoubleAsObject`。逐层回溯到热函数 `BinaryConstraint.prototype.output`
  （`(this.direction == Direction.FORWARD) ? this.v2 : this.v1`）：`Direction` 是
  `{NONE:-1, FORWARD:1, BACKWARD:2}` 字面量对象（三个字段都是 double 槽），因此每次
  `this.direction == Direction.FORWARD` 都要把 `Direction.FORWARD` 的 double 槽装箱成 `Double` 再比较。
  这类“成员 == 成员”比较在 DB 里每帧执行数百万次。
- 修复：新增 `bootstrapEqProps` 融合 IC（`BSM_EQ_PROPS`，编译期识别两侧都是 `MemberAccessExpr`）：
  - 快路径：两侧 shape 精确匹配且槽位都是 double → 用**预构建常量 getter**
    `FastAccessor.getSlotN{Double,PureObject}` 经 `MethodHandles.filterArguments` 组合成
    `(Object,Object)boolean`，直接 `a == b`，全程无装箱、可被 C2 完整内联；
  - 两侧都是对象槽 → 同样组合 `JSOps.isEq/isStrictEq`，走原始槽位对象；
  - 其它混合类型/getter/动态槽位 → `eqPropsGeneric`（保持 getter 求值顺序：先左后右）。
  - `==` 与 `===` 对两个 Number 语义相同（NaN、±0 均一致），因此 double-double 快路径共用。
- 效果（同会话 A/B，`perf3` = P3 归档 jar）：

| workload | P3 (ms) | P4 (ms) | 变化 |
| --- | ---: | ---: | ---: |
| `oct_deltablue`（8 轮中位数） | 9308 | 8784 | **-5.6%** |
| `oct_splay` | 884 | 866 | -2.0% |
| `oct_richards` | 1045 | 1053 | +0.8%（噪声内） |
| 相等比较微基准（40M 次 `this.direction != Direction.NONE`） | 27.0 | 27.5 | 噪声内 |

- DB 分配采样总量 **11239 → 6275（-44%）**，`Double` 占比 67.8% → 43.1%——机制确认生效。
- 语义自检（CLI）：`==`/`===` 对 NaN、±0、null/undefined、对象槽、字符串、getter 求值顺序（先左后右）
  全部符合规范。
- JMH 门禁（P3↔P4 A/B）：`st01` 25.57 → 25.38、`ss02` 11.34 → 10.83、`ss03` 133.60 → 135.29、
  `ss01` 180.91 → 186.88（CI ±50 完全重叠）——无回退。
- 全量 Test262 回归门禁：PASS=35,887，0 hard regressions、0 flips、0 timeout flips。
- 过程记录：最初版本用 `JSObject.getDoubleSlot(int)`（经 `Unsafe` + 偏移表）做快路径，微基准
  27→69ms（回退），改为“常量 getter + filterArguments 组合”后 26ms（优于基线），才保留。

### P5 数组 length 装箱缓存（消除逃逸的 `Double` 分配）

- 剖析（P4 归档 jar，`oct_deltablue` 分配采样）：剩余 `java.lang.Double` 分配中 **75.1% 来自
  `JSLinker.getJSArrayLengthObj`**，且调用链为
  `MagicJSFunction_101.call0 (Plan.size) <- MagicJSFunction_50.call0 (OrderedCollection.size)`：
  `OrderedCollection.prototype.size = function () { return this.elms.length; }` 每次调用都把数组长度
  装箱并**经由函数返回值逃逸**（C2 无法标量替换），而 `for (var i = 0; i < this.size(); i++)` 每轮都调它。
- 修复：`getJSArrayLengthObj` 增加 `[0,255]` 的 `Double` 常量缓存（长度几乎总是小整数，命中即复用
  不可变 `Double`）；超范围仍走 `Double.valueOf`。
- 效果（同会话 A/B vs P4 归档 jar）：

| workload | P4 (ms) | P5 (ms) | 变化 |
| --- | ---: | ---: | ---: |
| `oct_deltablue`（8 轮中位数） | 8761 | 8440 | **-3.7%** |
| `oct_deltablue`（5 轮复核） | 8658 | 8401 | -3.0% |
| `oct_splay` | 857 | 857 | 0% |
| `oct_richards` | 971 | 987 | +1.6%（噪声内） |
| 原型方法调用微基准（`o.size()`/`o.at()`） | 220 | 224 | +1.8%（原本能被 EA 消除的装箱现在要过一次缓存分支） |

- DB 分配采样总量 **6220 → 4143（-33%）**，`Double` 占比 42.4% → 11.2%。
- JMH 门禁（P4↔P5 A/B）：`ss01` 171.61 → 165.23、`st01` 25.11 → 25.25、`ss02` 10.40 → 10.69、
  `ss03` 131.24 → 135.92（CI 完全重叠）；全量 Test262：PASS=35,887，0 regressions、0 flips。
- 说明：这是“用一次缓存查表换取取消逃逸分配”的交易——对装箱会逃逸的路径（DB）净收益，
  对本来靠 C2 逃逸分析零成本消除装箱的路径（微基准）有 ~2% 分支代价，整体按真实负载收益取舍。
- 被证伪并回退的实验：把 `getDirectFuncMH` 的 `bindTo(func)` 改成"接收者取站点第 0 个实参"的
  `permuteArguments` 形态（意图让 C2 内联生成函数体）——原型方法调用站点的第 0 个实参是
  `thisObj` 而不是函数，改造后运行时抛 `TypeError: Cannot cast JSObject to MagicJSFunction_N`；
  现有设计中函数实例只能动态绑定，此方向不可行（除非改调用站点的参数布局）。

### P37 运行时反馈采集原型（P5 分层重编译第一步）

新增 `hope.magic.js.runtime.Feedback`（默认关闭）：

- `-Dmagic.js.feedback=true`：在 IC fallback（冷路径）记录站点反馈
  `kind|methodName|siteDesc|recv=obj:<shapeId>/pc<n>|args=(类型)|ret=类型`，退出打印
  `=== FEEDBACK_BEGIN ===`；实测 DB 有 312 个 key、richards 191 个。
- `-Dmagic.js.feedback.loops=true`：编译器在 `compileFor` 回边发射 `Feedback.loopHit(id)`（关闭时零字节码），
  退出打印 `=== LOOP_FEEDBACK_BEGIN ===`；DB 最热循环 **145,920,000** 次（`<anon>@L1167`），richards 为
  `<anon>@L831` **11,232,000** 次。
- 采集开销（DB，3 reps 交错）：**+0.6%**（噪声内）。

首批可用于特化的证据：DB 的 `invoke|at|(Object,D)Object|recv=obj:129/pc1|args=(D)|ret=O:pc3`（P35/P36 的索引
路径）、richards 的 `setProp|state|...|val=D` 与 `setPropDouble|state|...` 并存（同一属性混合装箱/特化写入）。

**milestone B**：挑 1~2 个最热循环生成"单入口守卫 + 特化块"的二次字节码，假设失效经 SwitchPoint 回退；
验收 = 语义差分 + 全量单测 + 全量 Test262 Hard Regressed 0 + 稳态可复现正向收益。

### P36 口径修正 + 循环变量多循环特化：DB 实际 ≈8.5x（非 12.3x），分配 −5%、墙钟中性

**P0 口径 bug（用户指出）**：`scripts/bench_steady.py` 只传 `-Dmagic.runtime.tuned=1`，而
`RuntimeTuning.maybeRelaunch` 见到该属性直接 return，不会再注入 `-XX:+UseZGC -XX:+ZGenerational -Xms2g -Xmx8g`。
所以 P33/P34 的"稳态基线"实际是 **G1 + 默认堆** 口径。同 jar 实测：richards 210→220（+4.8%）、
**deltablue 1421→924（−35.0%）**、splay 725→515（−29.0%）。脚本已改为显式传 ZGC-gen 2g/8g。

**修正后的稳态差距**（同会话、同驱动）：**richards ≈3.2x、deltablue ≈8.5x、splay ≈1.9x**
（Node 重测 68 / 107 / 268）。即 P34 的"DB 12.3x、8x 不可达"结论需要撤回一大半：DB 实际 ~8.5x，
距 ≤8x 只差约 6%；richards/splay 已在 5x 内。

**P35（用户实验）记为否证**：把 `Plan.execute → constraintAt → at` 与 `addConstraintsConsumingTo → at`
改成原生 double 索引入口后，boxDouble 顶帧样本 741→0，但墙钟无改善 → profiler self 占比不能直接当
可消除成本；ZGC 下装箱分配很便宜。

**P36（用户发现，本轮实现）**：多个同级 `for (var i = ...)` 共用同名循环变量会让
`isSingleForLoopOnlyVar` 失效，循环变量退化为 Object，`i++` 变成
`JSOps.toDouble → dadd → Double.valueOf`（DeltaBlue `Planner.removePropagateFrom` 单函数 4 处）。
新实现 `isLoopOnlyNumericVar`：允许多个互不嵌套、init 为数值表达式且不引用自身的同级循环共用变量；
嵌套声明 / 循环外使用 / 捕获变量仍保守回退。验证：该函数 `Double.valueOf` **4→0**，主线程分配
**585,432 → 555,960 B/block（−5.03%）**；墙钟 A/B 5 reps：DB −1.8%、richards −0.9%、splay +0.6%
（中性）；10 个语义边界用例在 base/fix/Node 三者输出完全一致；全量单测 570/570、Test262 门禁见
`benchmarks/results/2026-12-08/p36/`。

### P34 DB 专项诊断收口：装箱 22.6% self、数值特化不可删、可动空间 <20%

DB 稳态 12.3x 确认后做顶层 profile（`-XX:+DebugNonSafepoints`，app 71.2%）：最大 self 单项是
`ValueConversions.boxDouble` **22.6%**（P24 的 15.6% 是"分配字节占比"，口径不同），加 `Double.valueOf`
1.4% 共约 24%；其余为 `invokeBasic` 12.3%、生成 JS 体 ~10%、形状守卫 7.2%、小数组 4.8%。

**否证实验**：`-Dmagic.js.disable.numeric.spec=true` 使 DB 从 1421 → 3103 ms/1000（**+118.4%**）——double
特化站点是命脉，不能为省装箱而删；剩余装箱在 "double 站点 vs Object ABI 目标" 的适配器边界。

**天花板**：完全消除装箱也只值 ≈16% 墙钟（DB → ~10.6x），叠加形状守卫融合 ~4%、小数组 ~2-3%，乐观合计
<20%（低于继续投入判据）→ DB ≤8x 不可达，≤10x 需近乎完全消除装箱（不现实）。**按既定规则收口**：
验收线改为**不再退步**（3% 噪声带的稳态基线对比），架构结论写入
`docs/PERF_ARCHITECTURE_CEILING.md`；后续只做回归防线与文档维护。

本轮无引擎代码改动，正确性沿用 P22 全量门禁。

### P33 口径修订（关键）：改用稳态对比后 richards ≈4x、splay ≈2.8x、DB ≈12.3x

此前"richards ≈9x、splay ≈3.7x"来自**含预热总墙钟**口径，被预热放大约 25%。用同一份分块计时脚本
（richards 每 500 次、DB/splay 每 1000 次一块，取后半段中位数）在 MagicJS 与 Node 上对跑：

| 基准 | MagicJS 稳态 | Node 稳态 | 稳态比值 |
|---|---|---|---|
| richards | ~238 ms/500（另一轮 209.5） | ~55 ms/500 | **≈3.8~4.3x** |
| deltablue | ~1400 ms/1000 | ~114 ms/1000 | **≈12.3x** |
| splay | ~865 ms/1000 | ~305 ms/1000 | **≈2.8x** |

**结论修正**：稳态口径下 richards/splay 已经优于"≤5x"，只有 **DB ≈12.3x** 显著落后；此前"5x 不可达"的
判断只对 DB 成立（对 richards/splay 是被预热口径误导）。相应地验收线改为：**三基准稳态均 ≤10x 且
全量门禁 Hard Regressed = 0**（richards/splay 已达标，DB 需 ~18% 稳态提升）。

DB 天花板估算（P26 稳态 self × 可省比例，逐项而非直接取 self）：函数体内装箱 ~5%、形状守卫可融合 ~4%、
小数组构造/推送 ~3%、剩余 mega ~2% → **乐观合计 ≈14~15%**（低于 20% 判据），对应 DB 乐观约
10.5~10.7x：进 10x 有希望、进 8x 很难。故下一轮起转入"DB 专项 + 巩固"：优先做函数体内装箱与
小数组路径这两个 DB 专属项，其余不再做低回报局部优化。

### P32 收口：理论天花板叠加 ⇒ 5x 不可达；文档化架构结论与已否证清单

按"理论上限叠加（乘法、每项取最乐观）"评估：形状守卫+MH ~21%、生成 JS 体 ~20%、装箱+分配 ~5%、
overflow 布局 12.7%（仅 richards）→ 即使全部吃满，richards 也只能从 9x 到 **5.5~6.5x**，DB（13x）连
overflow 项都没有，**更到不了 5x**。结论：**5x 以内靠增量优化基本不可达**，除非更换执行模型（热点函数
整体编译为带内联缓存的纯字节码、绕开 MH 层）——重写级工程。

本轮收口产出（新增 `docs/PERF_ARCHITECTURE_CEILING.md`）：
- **已否证清单**：`callNDObject`、静态分发 IC、prim 银行 4→8、`MAX_CHAIN_DEPTH`/`FLAT_INVOKE_CAP` 调参、
  JIT 参数（inline/阈值/编译器线程）、GC/压缩指针组合、溢出槽借用（动态/建 shape 两版及旁路原因）、
  小整数 Double 缓存与调用方先行装箱——每项都附实测证据与结论，后来者不必重复踩坑；
- **已确认有效改动**：P14（ZGC-gen 2g/8g）、P17（对象瘦身 + EA 修复，splay −8.3%）、P18（`[LJSShape;`
  −99%）、P22（扇出限流 6→16，DB −3.9%）；
- **性能写法指南**：热点数值字段放构造函数最前面（richards −12.7%），并注明会改变枚举顺序；
- **对比口径**：必须稳态 vs 稳态（含预热总墙钟会把差距夸大约 25%）；
- **回归检查**：三基准稳态 ms/500（richards）与 TOTAL_MS（DB/splay）中位数、5 reps、3% 噪声带、宿主机干净；
- **验收线**：三基准稳态差距均 ≤8x 且全量门禁 Hard Regressed = 0。当前 richards ≈9x / DB ≈13x / splay ≈3.7x，
  DB 最远；若 DB 上估不出 ≥20% 可动空间，视为 MH 架构接近天花板，转入巩固阶段。

`
### P31 固定一对一映射可行，但"迁移点唯一"不成立 → 按止损规则停止该线

**设计验证**：把映射从"按可借用集合排名"改为**固定一对一**（overflow offset `4+i` 只借 prim 槽 `i`，
彼此独立）确实消除了 P30 的漂移：槽 `j` 翻转只影响 offset `4+j` 一位映射，其余不动，旧 shape 的对象
继续用旧 shape。

**但"迁移点必须唯一"在当前代码里不成立**：槽位类型变化入口 `JSShape.updatePropertyType(offset,newType)`
在运行时被 **9 处**调用——`JSObject.java:853/964/972/997/1051/1091/1129` 与
`JSLinker.java:1672`（setter 快路径直接改 shape）；此外 shape 还会被 `addProperty`/`delete`/
`detachToRoot`/`preventExtensions` 替换。要让迁移可靠，得先把这 9 处 + JSLinker 旁路收敛成单一漏斗
（`afterTypeChange(oldShape,newShape)` 内做 overflowPrimMap 差集迁移 + 断言），再做 fuzz、压力开关与门禁。

**按约定止损**：收益仅 richards（P29 天花板 −12.7%，约 9x → 7.9x），DB/splay 预计零收益；而 `JSLinker:1672`
这条"绕过访问器的旁路"正是约定里"再暴露一类新路径就停"的情形 → **停止引擎侧改动**，把结论固化为使用建议：
**热点数值字段应声明/赋值在对象最前面**（落在 offset 0..3 的 prim 银行），richards 实测 −12.7%。
若未来重启，正确顺序是"单一漏斗 + 迁移 + fuzz → 多尺寸 JSObject（一次分配、零溢出）"，而不是继续在
现有 offset 编码上做借用。

本轮无引擎代码改动，正确性沿用 P22 全量门禁。

### P30 按"建 shape 时一次定位"实现银行映射：类型翻转会漂移，烟雾测试当场抓住

按 Plan B 改进版实现：`JSShape.overflowPrimMap`（offset 4..7 每槽 3 bit，值 = 借用的 prim 槽下标或 7 =
走 overflow 数组），只由不可变的 `slotTypes` 在建 shape 时算一次；`JSObject` 的 `getDoubleSlot`/
`setDoubleSlotSlow`/`clearPrimSlot` 统一按该映射读写；`Extra.overflowPrim/overflowObj` 改 private。

- 烟雾测试 1（4 个 object 槽 + 4 个 double 字段读写）：通过。
- 烟雾测试 2（类型翻转）：`p.a=null ... p.x=1.5; p.y=2.5; p.a=9;` 之后 `p.x` 读到 2.5、`p.y` 读到 0（应为 1.5/2.5）。
  根因：`null` 初始化的属性类型是 **TYPE_OBJECT**，随后赋数值会 **OBJECT→DOUBLE 翻转**（文档里的单调性只覆盖
  UNKNOWN→DOUBLE/OBJECT）。翻转后"可借用集合"从 {0,1,2,3} 变成 {1,2,3}，借位整体左移，位置仍会漂移。
- 已回退（1 秒内被烟雾测试抓住，没有再出现 20 分钟 hang）。

**下一轮必需**：① 找到槽位类型变化的唯一集中点（`JSShape.withType` / 赋值换 shape 路径），在换 shape 时对新旧
`overflowPrimMap` 做差集迁移，并加 debug 断言（不一致立即抛异常）；或 ② 只在 offset 0..3 全为真实对象值时借用，
并加压力开关把可借用槽强制为 0 跑全量门禁。验收不变：richards <197ms/500、DB/splay 退步 <3%、
Hard Regressed 0、新旧布局差分对拍。

本轮无引擎代码改动（实验已回退），正确性沿用 P22 全量门禁。

### P29 零引擎改动测天花板：热 double 字段前移可让 richards 稳态快 12.7%——bank-aware 值得做

只改 richards 的 JS 源码（`TaskControlBlock.state`、`Scheduler.currentId` 的赋值挪到构造函数最前，使其从
offset 5 的溢出槽回到 prim 0），richards 稳态（BLOCK≥8000 的 ms/500 中位数，3~4 reps 交错）：

| 变体 | 中位 | 变化 |
|---|---|---|
| base（原版） | 214.5 | — |
| 仅 TaskControlBlock | 189.0 | **−11.9%** |
| 仅 Scheduler | 187.0 | **−12.8%** |
| 两者都改 | 186.0 | **−13.3%** |

profile 交叉验证：优化版里 `getOverflowDouble`/`setOverflowDouble` **完全消失**出 top 帧，app 自身耗时转移到
生成的 JS 体与 `invokeBasic`。即收益确实来自"双精度热字段回到 in-object prim 槽"，且存在**阈值效应**——只要热
循环里不再出现 overflow 读写通道，C2 的读写屏障/别名分析约束就解除，所以单个字段前移也能拿到几乎全部收益。

**结论：bank-aware 分配的真实天花板 ≈12~13%，是之前按采样占比推算的 6% 的两倍 → 值得做。**
DB/splay 的 profile 中从未出现 overflow 热点（DB top 是 boxDouble/invokeBasic/形状守卫，splay 是分配），
预计收益为 richards 专属，但通用方案必须保持 DB/splay 零回归（对象字节数不变）。

**下一轮实施（Plan B）**：① 把 `overflowPrim/overflowObj` 改 private，用编译器列出全部访问通道并收敛到唯一
访问器（不靠 grep）；② 加 debug 一致性断言（写入后校验两侧一致，不一致立即抛异常，避免再出现 20 分钟 hang）；
③ 只做 prim 借用、保留现有 offset 编码；④ 压力开关把 prim 容量强制 0/1 后跑全量门禁；⑤ 新旧布局差分对拍；
⑥ 验收 richards <197ms/500、DB/splay 退步 <3%。所有实验命令加 timeout。

本轮无引擎代码改动（只改临时 JS 基准副本），正确性沿用 P22 全量门禁。

### P28 溢出访问的代价不在"多一层数组"：内联溢出槽只值 2.3%

按"多一次 `obj -> layout` 指针跳通常只慢 10~20%"的判断，先验证最简单的假设：把 `JSObject.Extra` 的
溢出存储从 `long[]/Object[]` 改成**对象内联字段**（`op0..op3`/`oo0..oo3` + `inlinePrimLen/inlineObjLen`，
>4 个仍数组兜底），并把 7 处直读数组的路径（`getOverflowDouble`/`setOverflowDouble`/`getOverflowObject`/
`setOverflowObject`/`clearPrimSlot`/`clearSlotSlow`）全部收敛到 helper。这样 offset 4..7 的 double 访问
变成 `obj.extra`（1 跳）+ `extra.opN`（字段），去掉数组跳转与边界检查。

richards 稳态（BLOCK≥8000 的 ms/500 中位数，3 reps 交错）：base `[286,215,215]` 中位 **215.0** →
inline-extra `[280,210,200]` 中位 **210.0（−2.3%）**。未达 6%（<197ms/500）验收线 → **不采纳、已回退**。

**结论**：溢出路径的成本主要不是多一层数组解引用。剩余差异更可能是：**(a) ZGC 读屏障**——内联 prim 槽
路径 0 次引用加载，overflow 必须读 `obj.extra`，若 C2 无法把它提出循环（LICM 失效）则每迭代都过屏障；
**(b)** overflow 走 `getDoubleSlot` 通用分支（mask 检查）而非完全特化的 direct getter；**(c)** 根治方案是
让热点对象**根本不进 overflow**——多尺寸 JSObject（字面量静态属性数直接分配 `JSObject16/32`、构造函数
slack tracking），或把 `JSLayout` 拍平成 `JSLayout8/16/32` 内联字段（2 跳直达）。

下一步：先用 PrintInlining 验证 (a)（hot 循环里 `obj.extra` 是否被 LICM 提出），再评估多尺寸 JSObject。

本轮无引擎代码改动（实验已回退），正确性沿用 P22 全量门禁。

### P27 溢出槽热字段点名 + 硬编码原型失败：offset 访问通道必须先盘点

**上限估算**（先算再做）：溢出槽访问占 app 线程 12.3%、app 线程占总采样 76% → 墙钟上限约 **9.3%**；
新布局后仍要走 prim 槽守卫，实际预估 5~7%。验收线因此定为 **richards 稳态 ms/500 从 209.5 降到 197 以下
（约 6%）**，达不到就不并入（改动面覆盖 JSLayout/JSShape/JSObject/IC）。

**带属性名的溢出普查**（`-Dmagic.js.ovf.census=true`，一次 richards）：

| 访问 | shape | offset | 属性名 | 次数 |
|---|---|---|---|---|
| SET | 88 | 5 | **state** | 48,378,000 |
| SET | 106 | 5 | **currentId** | 39,438,000 |
| SET | 41 | 8 | minIterations | 1 |

即热点是 richards 的 `TaskControlBlock.state` 与 `Packet.currentId`，都在 offset=5；这两个 shape 的
offset 0..3 被 object 属性占用，prim0..3 的 long 闲置——正是可借用的槽位。

**硬编码原型（借用闲置 prim 槽）失败**：给 `JSObject` 加 `borrowedPrimIndex(offset)`（offset 4..7 的
overflow double 在 prim 槽空闲时按确定性映射存进 prim 槽），并在 `getDoubleSlot`/`setDoubleSlotSlow`/
`clearPrimSlot` 三处统一走该映射。结果 **richards 直接卡死**（子 JVM 100% CPU 跑 20 分钟不结束，正常 7s），
已 kill 并回退。根因判断：存在**绕过 `getDoubleSlot/setDoubleSlot` 直读 `overflowPrim` 的路径**
（clone/copy、内联缓存 direct getter、字典模式等），一侧写 prim 槽、另一侧仍读 overflowPrim，状态不一致。
这证实了"offset 语义变更会波及所有读 offset 的地方"这条风险——**必须先做全量 offset 通道盘点**，
不能用硬编码捷径。

**下一轮**：① grep 出全部 offset/overflow 读取路径清单（IC direct getter、原型链 IC、dictionary、delete/
defineProperty、freeze、JSON/clone、`copyDoubleInObjectSlot`、数组快路径）逐项核对；② 再做 bank-aware 分配
（double 优先 prim 0..3、object 独立 obj 0..7、offset 带银行标记）；③ 加压力开关（prim 容量强制 0/1）让溢出
路径也过全量门禁；④ 新旧布局差分对拍；⑤ 验收 richards <197ms/500、DB/splay 退步 <3%、Hard Regressed 0。

本轮无引擎代码改动（原型已回退），正确性沿用 P22 全量门禁。

### P26 归属校准 + 溢出槽普查：热点是一个 slot offset=5 的 double 字段（2.12 亿次读）

**归属校准**（加 `-XX:+DebugNonSafepoints`，richards 12000 次迭代）：上一轮"`MagicJSFunction_44.call0`
self 40.8%"是错归属。真实稳态 self 分布：

| self | 占比 |
|---|---|
| `MagicJSFunction_64.call1` | 10.9% |
| `MagicJSFunction_52.call0` | 8.9% |
| `JSObject.getOverflowDouble` | **8.3%** |
| `LambdaForm$MH.guard` | 6.6% |
| `getSlot4PureObject` / `isExactShape` / `shapeIdSelector` / `isMatchPropAndBaseTypeAtInline` | 5.1 / 5.1 / 4.9 / 4.5% |
| `JSObject.setOverflowDouble` | **4.0%** |
| `DMH.invokeSpecial` | 3.1% |

即：形状守卫 + MH 机制 ≈21%，**double 溢出槽访问 8.3%+4.0%=12.3%**，生成的 JS 函数体 ≈20%。

**MagicJSFunction_44.call0 不是巨方法**：dump 全部 67 个生成类后确认（最大 3090B），该类 2KB、
`call0` 仅 34 条 JVM 指令（richards 主调度 while 循环，每迭代 6 个 indy 站点）；不存在 HugeMethodLimit
问题，PrintInlining 失败原因是 "inlining prohibited by policy"/"already compiled into a big method"。

**JIT 内联参数否证**：`-XX:FreqInlineSize=600 -XX:InlineSmallCode=4000` 使 richards 稳态
（BLOCK>=8000 的 ms/500）从 209.5 → **306.5（+46.4%）**，明确负收益，弃。

**溢出槽普查**（临时插桩，一次 richards 运行）：get **212,466,000** 次 / set 87,816,001 次，
**100% 是整数值**，且**全部集中在 idx=1**（即 slot offset = 4+1 = **offset 5**）。
根因不是槽位数量，而是**槽位按声明顺序分配**：对象属性先占了 offset 0..3 的 prim 槽（对 object 属性而言
这些 long 槽是闲置的），把热 double 字段挤进溢出区，于是每迭代都走 `extra -> overflowPrim -> array` 三级访问。

**下一轮方案**：银行感知槽位分配（bank-aware slots）——double 属性优先用 prim 槽 0..3、object 属性独立用
obj 槽 0..7，offset 编码带银行信息（double 溢出用 8+idx 等），同步改 JSLayout/JSShape/JSObject 访问器与
IC 的 offset 语义。验收：richards 稳态 ms/500 为主指标、DB/splay 回归 <3%、改布局后立即跑全量门禁。

本轮无引擎代码改动（诊断插桩已回退），正确性沿用 P22 全量门禁。

### P25 验证"MH 机制占 40% richards"：那是预热假象，静态分发 IC 不值得做

**迭代曲线**（把 richards 驱动循环改成每 500 次计时，共 12000 次）：BLOCK0 = 869ms（预热：JIT 编译+类生成）、
BLOCK500 = 258ms、BLOCK1000 = 237ms，随后稳定在 230→224ms/500 次（≈0.45ms/次）。即预热约 900ms，
占总 3.6s 的 25%；**稳态差距仍约 9x，不是纯预热问题**。

**稳态 profile**（12000 次迭代）与 6000 次时结论完全不同——app 线程占比从 39.5% 升到 **76.0%**：

| self | 占比 |
|---|---|
| `MagicJSFunction_44.call0`（生成的 JS 函数体） | **40.8%** |
| `MethodHandle.invokeBasic` | 11.3% |
| `JSObject.getOverflowDouble`（double 槽溢出读） | **10.4%** |
| `MagicJSFunction_64.call1` | 7.8% |
| `LambdaForm$MH.guard` | 4.9% |

→ **MH 机制稳态只占约 16%**，不是 40%；最大头是生成的 JS 代码自身与 double 槽溢出访问。

**PrintInlining** 证实 MH 未被常量折叠：`receiver not constant` 出现 **408 次**
（`MethodHandle::invokeBasic`），另有 `MagicJSFunction_44::call0 (96 bytes) failed to inline:
inlining prohibited by policy`。要让 MH 变常量需要站点 target 恒定，而 IC 在预热期反复 `setTarget`，
只能对稳定后的单态站点做，收益上限即那 ~16% 的一小部分——**低于"收益 <10% 就停"的判据 → 静态分发 IC 不做**。

两个快速否证：**(a)** prim 银行 4→8 彻底消除 double 槽溢出，但 rich +6.7% / db +9.0% / splay +15.5%
（对象 +32B 的代价远大于溢出路径）→ 回退；**(b)** `@ForceInline` 标注溢出访问器：rich +0.3%（中性）、
db −2.6%、splay −1.1%（噪声内）→ 不采纳。

**下一轮**：转向"生成的 JS 代码质量"——dump `MagicJSFunction_44.call0` 字节码逐条审计（重复槽位加载、
冗余掩码检查、装箱、未特化算术），针对性优化代码生成；用 richards（最差项）与 splay（最接近 Node、
可验证通用性）双基准验收。

本轮无引擎代码改动（两个实验均已回退），正确性沿用 P22 全量门禁。

### P24 先量化 boxDouble 天花板：1.5% 分配占比 → 放弃该线，转向 MethodHandle 机制开销

按"先算值不值得做"的思路，用 async-profiler 的 alloc 事件（interval=1m）量化 DB 的分配构成：

| 类别 | 占比 |
|---|---|
| JSObject | 36.2% |
| JSArray | 29.2% |
| Object[] | 15.7% |
| **Double（全部来源）** | **13.6%** |
| byte[] / String | 2.0% / 1.9% |

而 Double 的 13.6% 里，来自 MH 适配器 `ValueConversions.boxDouble`（上一轮锁定的 8 个 double 实参站点）
的只有 **1.5%**；其余是函数体里编译器自发装箱（`MagicJSFunction_98.call1` 5.0%）、`jsArrayFastPush1` 3.1%、
`MagicJSFunction_94.call0` 1.5%、`getBoxedDouble` 0.7%。**远低于 5% 的"值得做"门槛 → 放弃 `callNDObject` 这条线**；
若要做装箱，应改编译器装箱策略（函数体/数组 push），不是调用点 ABI。

**GC/压缩指针最终结论**（干净宿主机，3 reps，2g/8g）：ZGC-gen 6528/3388/3418（db/splay/richards）最优；
Parallel 7715/4470/3727、G1 7459/3752/3591、Shenandoah 7890/3113/5124 —— 压缩指针的对象瘦身完全被 GC 成本抵消。

**JIT 参数**：`MaxInlineLevel=30`（6 reps）中性偏负；`CompileThresholdScaling=0.5`、`Tier4InvocationThreshold=1500`、
`CICompilerCount=2` 均有大幅负收益（如 t4=1500 使 db +28%）→ 全部保持默认。

**自顶向下 profile**（itimer 1ms，干净宿主机）：
- **DB**（app 采样占 52.7%）：`boxDouble` 15.6%、`invokeBasic` 10.4%、`isExactShapePair` 3.2%、
  `isExactShape` 2.9%、`JSArrayConstructor.call0` 2.7%、`shapeIdSelector` 1.9%；包含度 megaInvoke1 19.2% /
  megaInvoke0 15.3% / newJSFunction2 20.1%。
- **richards**（app 采样仅 39.5%，**60% 在 C2 编译线程**；2209 次编译/158KB/352 not-entrant）：
  `DMH.invokeStatic` 15.5%、`invokeBasic` 10.7%、LambdaForm DMH/MH 帧约 10%、`getSlot4PureObject` 2.9%
  → **MethodHandle 机制约占 richards 应用线程 40%**，是当前最大的可动杠杆。

剩余 mega 站点已降到 6 个（invoke 5 + 1 个 depth=6 的 new 站点；构造器站点没有扁平表路径）。

**下一轮**：为单态站点实现"静态分发 IC"——单个静态方法内部完成 shape 检查 + `invokeinterface` 直调函数体 +
内部慢路径，去掉 `guardWithTest`/`bind`/`asType` 的 MH 层，目标压掉 richards 那 40% 的 MH 机制开销。

### P23 boxDouble 定位：只剩 8 个 double 实参站点；三条低成本修法全部被否证

P22 之后重测 DB profile（本机 4 核、交付运行时）：`megaInvoke0` 包含度 **34.2% → 15.9%**（10 个 invoke
站点从 mega 回到扁平直调表），`megaInvoke1` 20.5% → 20.3%，但 **`ValueConversions.boxDouble` 仍是应用线程
自身耗时第一项（21.8% → 17.0%）**，其次 `invokeBasic` 6.9%、`isExactShapePair` 3.4%、`shapeIdSelector` 1.5%。

新增 **ABI 签名普查**（`-Dmagic.js.abi.census=true`，默认零开销，随本轮提交）：DB 中含 double 实参的调用点
只有 **8 个**——`invoke (Object,D)Object` ×6、`new (Object,Object,D)Object` ×2。它们返回 Object，因此不走
"返回 double 且全 double 实参"才用的 `getDirectFuncDoubleMH`，而是在 `getDirectFuncMH(...).asType(siteType)`
的适配器里由 `ValueConversions.boxDouble` 装箱。

**否证 1｜调用点侧小整数 Double 缓存装箱**（`JSOps.boxDoubleCached` 0..16 + `filterArguments` 替换 asType）：
db **+2.5%**、splay +0.5% —— 这 8 个站点的实参多为计算出的 double，缓存零命中而包装层徒增开销。已回退。

**否证 2｜调用点先行 `Double.valueOf` 归一站点类型**（本会话早些时候）：`boxDouble` 21.8% → <2.8%
（确实搬进调用方字节码）但墙钟中性——分配没减少，只是换了位置。已回退。

**否证 3｜原生 double 实参 + Object 返回的直达入口 `callNDObject`**：给 numeric 函数生成
`callNDObject(cx, thisObj, D...)`（内部直调 `callNDouble` 方法体、只对返回值装箱），并在 proto-keyed invoke
快路径上优先绑定。**Test262 门禁 Hard Regressed 34**，全部集中在 `built-ins/Array/prototype/entries|every`
的回调/迭代器用例，语义性破坏，已整体回退。根因判断：`LOOKUP.findVirtual(clazz, "callNDObject")` 会沿
**继承链**解析，生成函数类之间存在派生关系，可能绑定到父类里另一个函数的同名方法 → 下一轮改用
`getDeclaredMethod` + `declaringClass == func.getClass()` 校验（或生成带函数唯一性的入口名）后再接入。

本轮净改动：仅 ABI 签名普查（诊断用、flag 关闭时零开销，543 单测全绿）；引擎调用约定未变，
正确性证据沿用 P22 全量门禁（PASS 35,951 / +64 / **Hard Regressed 0** / Flips 0）。

### P22 命中 DeltaBlue 的 megamorphic 降级开关：扇出限流 6 → 16（deltablue −3~10%）

**问题定位**：P21 的 IC census 显示 DeltaBlue 的 9 个热 invoke 站点（`output`/`execute`/`chooseMethod`/
`markInputs`/`inputsKnown`/`recalculate`/`satisfy`/`addConstraint`）都停在 `state=mega`、`invoke` 形态只有
3~4 个。读代码找到机制：`ChainedCallSite.recheckNestedFanout()` 在 poly-invoke 站点达到 `polyInvokeCount >= 2`
时计算 projected fanout，一旦超过 `NESTED_FANOUT_LIMIT`（默认 **6**）就直接
`downgradePolyInvokeToMega()`——setTarget 到 megamorphic 缓存查找并计入一次 relink。即：扇出略大的
3~5 形态站点被提前踢下扁平直调表，这也解释 DB 里 `megaInvoke0/1` 的高包含度与那 9 次 relink。

**先被否证的做法（原地追加式扁平表）**：实现了"首次重链装一个定长 5 槽分发句柄、后续只写槽位不 setTarget"
（`ChainedCallSite.recordedOffsets/recordedTypes` 原地追写 + `JSPolyGuards.polySlots*` + JSLinker 四处接入），
结果 splay **+18.2%**、deltablue **+4.4%**、richards +2.3%——通用分发句柄（volatile 槽位数 + `getSlot`
掩码检查）远慢于原 tableSwitch 特化 getter，净亏，已整体回退；单独保留的"offsetEq 守卫只装一次"子改动
也是噪声内（not-entrant 541→528）。结论：2→3→4→5 的逐级 `setTarget` 不是重编译风暴主因，
**主因是扇出限流把站点踢进 megamorphic 后的缺失路径连锁重链**。

**采纳的改动（一行 + 文档）**：`DEFAULT_C2_NESTED_FANOUT_LIMIT` 6 → **16**（Graal 分支仍为 0）。

同二进制隔离 A/B（只差 `-Dmagic.js.nested.fanout.limit`，6 reps 交错中位数，4 核 aarch64）：

| 基准 | limit=6 | limit=16 | 变化 |
|---|---|---|---|
| deltablue | 6314 ms | 6064 ms | **−3.9%** |
| oct_splay_long | 3313 ms | 3310 ms | −0.1% |
| richards | 3395 ms | 3384 ms | −0.3% |

高负载环境下同一对比曾达 deltablue **−9.5%**（两组样本完全不重叠）；另测 24 为 db −2.6% / splay −1.2% /
richards −7.2%（波动更大），16 在 DB（距 Node 最远项）上最优，故选 16。

**门禁**：Test262 全量 PASS 35,951 / Gained +64 / **Hard Regressed 0** / Accidental Flips 0 /
Timeout Flips 0（与 P18 基线一致，纯调度阈值改动无正确性影响）。产物：`benchmarks/results/2026-12-08/p22/`。

### P19 链条深度 / GC 运行时 / C2 编译构成：三个"看起来该赢"的实验都是负结果

针对「C2 编译线程占 36%、`replace_block_proj_ctrl` 12%」做的定向实验，结论是**反向的**，如实记录：

**实验 1：`MAX_CHAIN_DEPTH` 5 → 3（≥3 进 megamorphic/扁平分派）**
假设是"缩短守卫链可减少菱形控制流与重编译"，实测（4 reps，交错，中位数）：splay 3376→3846 ms（**+13.9%**）、
DB +0.4%、richards 3380→6284 ms（**+85.9%**）。4~5 形态的站点被迫走 megamorphic 慢路径，分派损失远超 C2 收益
→ 回退。**≤5 层 guardWithTest 虽然给 C2 更大压力，但分派速度远胜 megamorphic。**

**实验 2：`MAX_CHAIN_DEPTH` 5 → 6**：splay +0.4%、DB +1.5%、richards -1.1% —— 中性偏负，**5 就是最优点**。

**实验 3：ZGC 运行时组合扫描**（4 核主机，默认 2g/8g，3 reps 交错中位数）：

| config | splay | deltablue | richards |
|---|---|---|---|
| default (2g/8g) | 3380 | 6144 | 3397 |
| `ParallelGCThreads=2` | 3364 (-0.5%) | 6241 (+1.6%) | 3385 (-0.4%) |
| `Xms4g` | 3283 (-2.9%) | 6375 (+3.8%) | 3377 (-0.6%) |
| par2 + Xms4g | 3239 (**-4.2%**) | 6317 (**+2.8%**) | 3376 (-0.6%) |
| par2 + Xms4g + `ConcGCThreads=1` | 3235 (-4.3%) | 6308 (+2.7%) | 3394 (-0.1%) |

splay 的收益完全以 DB 回退为代价，而 DB 是距 Node 最远的项（13~17x）→ 不采纳，运行时配置保持 P14 默认。
（另测 Shenandoah：压缩指针让对象 168B→112B，splay 3100 最好，但 DB 7642 / richards 4226 明显回退。）

**附：C2 编译构成（`-XX:+PrintCompilation` 解析，DB 单次运行）**：
编译 2,886 次 / 234,839 B，其中 **made not entrant 548 次（19%）**；按类别 jdk 1446 次/105 KB、
magic-core 637 次/84 KB、MH+LambdaForm 608 次/28.6 KB、生成的 JS 方法仅 195 次/17 KB。
即：生成的 JS 代码很小，C2 时间主要花在引擎核心方法与 MH 适配器上，且近 1/5 是**重编译**——
对应站点 `setTarget` 重链导致外层 JS 方法作废重编译。这印证"重链编译风暴"的判断，但**解决办法不是缩短链条**
（实验 1 已否证），而是减少重链次数/适配器份数。

后续方向（按本轮数据排序）：① 站点首次安装即预留扁平多态表（2~4 形态），避免 1→2→3 逐级 `setTarget`；
② 合并 BSM 站点类型（形参归一到 Object，调用方先行装箱），减少特化适配器与 nmethod 份数；
③ 数值调用 ABI 消除 `boxDouble`（DB 应用线程 17.1%）。

本轮为**纯实验/文档轮**：代码保持 P18 的 `860332b` 状态（实验改动全部回退），因此不需要重跑门禁；
对应的正确性证据仍是 P18 全量门禁（PASS 35,951 / +64 / 0 回归）。产物：`benchmarks/results/2026-12-08/p19/`。

### P18 常驻内存：Shape 数组预分配与调用点记录数组（`[LJSShape;` 535 KB → 5.6 KB），MH 适配器清理

按 `jcmd VM.classloader_stats / GC.class_histogram`（交付运行时：分代 ZGC + `-XX:-UseCompressedOops`）现场诊断逐项处理：

1. **`JSShape.PRECOMPUTED_SHAPES` 定长 65536 预分配 → 小容量起步 + 2x 几何扩容**（上限仍是 65536）。
   非压缩指针下单个 `JSShape[65536]` 就是 524,288 B，而实际只用到前几十项。
   `[Lhope.magic.js.runtime.JSShape;`：**203 个数组 / 535,616 B（堆内第 5）→ 92 个数组 / 5,624 B（第 61），
   -530 KB（-99%）**（其余是真正记录过 shape 的调用点数组）。
2. **`ChainedCallSite.recordedShapes / recordedEntries` 惰性化**：原先每个调用点固定分配两个 5 槽位数组（各 56B），
   改为首次 `recordShape` 时才分配。
3. **撤掉 P15 的 `adaptCallTarget`**：它把 `asType` 的通用装箱适配器换成 `filterArguments` + 直接装箱句柄，但目标
   `JSFunction.callN` 形参仍是 `Object`，`Double` 照样要分配；稳态收益为 0 而每次站点安装多一层 LambdaForm。
   已恢复 `callMh.asType(site.type())`。
4. **参数过滤从「逐位套娃」改为单次数组形 `filterArguments(mh, startPos, filters[])`**（null = 恒等）：
   `JSLinker`（Java 互操作）、`JSJavaInterop`（构造函数/方法 spreader 两处）、`MagicJIT`（ctor invoker、
   direct ctor stub、direct method stub 三处）。

实测：
- 内存（splay_long 运行中 jcmd 采样）：`[LJSShape;` **535,616 B → 5,624 B（-99%）**；
- 隐藏类/Metaspace：398 → 395 个 hidden class、类总数 2345 → 2344、Metaspace 8.95 → 8.91 MB —— **基本持平**。
  说明这 ~500 个 hidden class 主要来自核心 MH 机制（BSM + 守卫 LambdaForm），不是这几处 `filterArguments` 循环；
  C2 编译线程采样占比同样持平（36.7% → 36.4%）。要真正压低它，需要减少 BSM 调用形状的种类/数量
  （合并 site 类型、复用已适配句柄），留待后续。
- 真实基准（同会话交错 A/B，5 reps 中位数）：splay 3356→3354 ms（-0.1%）、DB 6360→6284 ms（-1.2%）、
  richards 3396→3388 ms（-0.2%）——本轮目标是常驻内存与适配器结构，吞吐中性。

产物：`benchmarks/results/2026-12-08/p18/`（design、histogram/classloader 前后快照）。

### P17 对象瘦身 + prim 槽位 Unsafe 类型修复（splay -8.3%，不逃逸对象分配归零，EA 恢复）

跨设备实测的两条结论都直接命中了引擎的真实缺陷：

**(1) 每个普通 JSObject 再省 8B**
`protoSwitchPoint` / `instanceInitShape` / `protoEpoch` 原先直接挂在每个 JSObject 实例上，但 99% 的
`{a:1}` 普通对象永远不会成为 prototype。三者移入已有的惰性 `Extra`（P10 同款手段）。
`ObjSizeProbe`（ThreadMXBean 分配字节差 / 200 万次 `new`）：压缩指针下 **JSObject 112 B → 104 B（-8 B，-7.1%）**；
交付运行时（分代 ZGC 强制 `-XX:-UseCompressedOops`，引用 8B）下 **168 B → 152 B（-16 B，-9.5%）**
——与另一台设备 `jcmd GC.class_histogram` 实测的 168 B/对象吻合；
`AllocProbe`：splay 5036→4703 MB（-6.6%）、DB 1698→1598~1670 MB、richards 46→44 MB（-4.3%）。
同理把 `JSLayout` 的 `appendMulti/sealed/frozen` 收进惰性 `LayoutExtra`（~48B→~32B，>8 属性 shape 才存在）。

**(2)【关键修复】prim 银行是 `long` 字段，却用 `Unsafe.getDouble/putDouble` 访问**
`JSObject.prim0..prim3` 声明为 `long`（保存 64-bit double 位模式），而 `getDoubleSlot`/`setDoubleSlot` 用
`UNSAFE.getDouble`/`UNSAFE.putDouble`。这属于 **Unsafe 类型不匹配访问**：即便偏移是编译期常量，C2 也会把
`LoadD/StoreD` 判为 Mismatched Access 并**放弃该对象的标量替换**（EA 失效），对象被迫上堆。
修复为 `getLong/putLong` + `Double.longBitsToDouble`/`doubleToRawLongBits`（与 `FastAccessor.getSlotNDouble`、
`copyDoubleInObjectSlot`、`clearPrimSlot`、`overflowPrim` 完全一致）。

`PrimEaJmhBench`（JMH `-prof gc`，`-Xms256m -Xmx256m -XX:+UseG1GC`）验证：

| benchmark | P16（mismatch） | P17（修复） | 结果 |
|---|---|---|---|
| `localObjectPrimEa`（局部不逃逸） | 15.292 ns/op，**112 B/op** | 2.187 ns/op，**≈0 B/op** | **7.0x**，分配归零（标量替换恢复） |
| `escapedObjectPrim`（已逃逸对照） | 2.071 ns/op | 1.899 ns/op | -8.3% |

真实基准（同会话交错 A/B，默认交付运行时）：`oct_splay_long` 3706→3400 ms（**-8.3%**，7 reps）、
`oct_deltablue` 6343→6278 ms（-1.0%，7 reps）、`oct_richards_long` 3432→3378 ms（-1.6%）。

**由此确立的 Unsafe/EA 边界规则**（后续修改必须遵守）：
- Unsafe 访问方式必须与字段声明类型严格一致（`long` 位模式 vs `double` 是两回事）；
- 常量偏移（`FastAccessor` / `MethodHandles.insertArguments` 绑死 offset）会折叠成常数偏移，EA 不受影响，保留；
- 动态 offset 的 Unsafe 访问（`JSObject.get(propId)` 这类路径）会使 C2 放弃标量替换，若未来要让短生命周期局部
  对象被消除，0..7 槽位可改走纯字段 `switch`（本轮未改，等有 EA 收益证据的负载再动）。

产物：`benchmarks/results/2026-12-08/p17/`（design、ab-bench、jmh-prim-ea-before/after）。

**同轮 jcmd 现场诊断给出的下一步线索**（`jcmd VM.metaspace/classloader_stats/GC.class_histogram`，跑 DB 稳态）：
- 堆内第 1 名是 `[LJSShape;`（约 560 KB / 638 个数组）：主体是 `JSShape.PRECOMPUTED_SHAPES = new JSShape[65536]`
  的固定预分配（512 KB），实际只用到前若干项 → 应改为小容量起步、按需倍增；
- Metaspace 里 558 个 hidden classes（`LambdaForm$MH`/`BoundMethodHandle` 等）占 1.83 MB，是 JS 编译类（553 KB）
  的 3.3 倍，也是 C2 编译线程占 25–30% 采样的重要来源 → 下一步要压缩 MH 适配链/隐藏类数量；
- 代码缓存已用 7.4 MB / 240 MB，`full_count=0`，暂无压力。

### P16 混合布局：≤8 属性保持内联，>8 属性才用共享 Layout（过渡分配 -38~-52%，三基准一致小幅提升）

跨设备 JMH 对照实验（`-prof gc`）给出的结论直接修正了 P15 的取舍：
- 扁平字段 vs「壳 + int[]」：12.95 ns / 40 B vs 18.04 ns / 64 B——小对象必须保持键内联，不能整体拆布局对象；
- 6 属性「过渡 + seal + 查找」：去掉过渡期 Map 后 744 ns / 1672 B → 161 ns / 640 B，而把 Layout 整体拆出反而
  回升到 180 ns / 704 B（短对象多一层对象头 + 引用）；
- 16 属性：2240 ns / 6016 B → 773 ns / 2304 B（去 Map）→ **588 ns / 2232 B（Layout16 + seal 共享，再 -24%）**。

P15 的实测也印证了这一点（三个真实基准 +0.2% / -1.1% / +1.0%，噪声内）。因此 P16 改成混合方案：

- `count <= 8`（绝大多数对象）：`k0..k7` + `slotTypes`(单个 long) 全部内联在 `JSShape`，热路径与 P14 完全一致，
  **没有 layout 对象**；
- `count > 8`：前 8 键仍内联，溢出部分进入驻留的 `JSLayout`（`keys[]`/`types[]`、追加迁移缓存、
  seal/freeze 的 types 改写缓存）；`preventExtensions` 副本共享 layout，`seal()/freeze()` 共享 keys、只克隆 types；
- `JSShape` 的 `overflowKeys` + `overflowTypes`（2 引用 = 8B）被一个 nullable `layout` 引用（4B）取代，
  短对象 shape 更小。

微基准（JMH `-prof gc`，`-Xms256m -Xmx256m -XX:+UseG1GC`，每次 op 从全新 root shape 出发以绕开全局迁移缓存）：

| bench | P14 | P16 | Δt | P14 B/op | P16 B/op | ΔB |
|---|---|---|---|---|---|---|
| `shape6_transitionSealLookup` | 358.6 ns | 331.1 ns | **-7.7%** | 832.0 | 512.0 | **-38.5%** |
| `shape16_transitionSealLookup` | 953.0 ns | 812.1 ns | **-14.8%** | 2376.0 | 1152.0 | **-51.5%** |

真实基准（同会话交错 A/B，5 reps 中位数，默认交付运行时）：`oct_splay_long` 3660→3638 ms（-0.6%）、
`oct_deltablue` 6362→6289 ms（-1.1%）、`oct_richards_long` 3493→3456 ms（-1.1%）——三项一致小幅为正，
P15 中 richards 的 +1.0% 退化被消除。产物见 `benchmarks/results/2026-12-08/p16/`。

### P15 JSShape / JSLayout 布局隔离 + 线性槽位寻址（架构轮，吞吐中性）

动机：P14 把 GC 换成默认分代 ZGC 之后，DB/richards/splay 的停顿时间已不再是主因，engine 内部结构
进入前台。本轮按「Shape 只保留迁移树与冻结状态、Layout 单独承载键/类型/溢出、槽位偏移线性寻址」重构。

实现：
- 新类 `JSLayout`：前 8 键内联为纯根链 final 字段 `k0..k7`（不做 1..N 子类分层），槽位类型用**单个 long**
  位压缩（每槽 8 位，不拆 byte 字段），`count > 8` 才分配溢出数组；`offsetOf` 为顺序比较 + 溢出线性扫描，
  `keyAt` 走 `Unsafe.getInt(layout, K_OFFSETS[i])`。Layout 按「追加(键,类型)」「更新(offset,类型)」
  分别驻留（单迁移内联 + 多迁移 COW `IntObjectMap`），`seal()/freeze()` 各自缓存。
- `JSShape` 只留 `id/parent/rootShape/count/flags/layout` + 迁移树：迁移即 `parent.layout.append(...)`；
  `preventExtensions`/`seal`/`freeze` 副本共享或派生 Layout，**不再复制溢出数组**；对外 API 全部委托，
  126 处调用点零改动。`JSPolyGuards` 的内联守卫改读 `shape.layout` 的键与 `types`。
- 线性偏移寻址：`JSObject` 初始化时校验 HotSpot 同类型字段连续性（prim 8B / obj 4B 步长），连续则用
  `BASE + (idx << SHIFT)` 常量算术，取代 8 处 `OFFSETS[idx]` 二次查表（省一次 @Stable 数组加载与边界检查）；
  不连续自动回退查表，无 JVM 版本/平台假设。
- invoke 快路径的原始值参数不再走 `MethodHandles.asType` 的通用装箱适配器，改为
  `filterArguments` + 直接装箱方法句柄。

实测（同会话交错 A/B，5 reps 中位数，默认交付运行时）：`oct_splay_long` 3666→3673 ms（+0.2%）、
`oct_deltablue` 6490→6416 ms（-1.1%）、`oct_richards_long` 3489→3523 ms（+1.0%）——综合在噪声内；
分配量持平（DB 1692→1691 MB，richards 41-46 MB）。**本轮是架构轮，不是吞吐轮**：它把 shape 构造与守卫
寻址的复杂度从「每 shape 一份键/类型数据」下沉为「驻留 Layout」，并为下一步铺路。

剖析（分代 ZGC 下的 DB 应用线程采样）给出的下一步优先级：
`ValueConversions.boxDouble` **17.1%**、`invokeBasic` 10.9%、shape 守卫 5.2%、`vtable` 3.4%、
`megaInvoke0` 2.1%、`Double.valueOf` 1.6%；C2 编译线程另占全部采样 ~25-30%。
因此下一轮主线是**数值调用 ABI**（生成带 double 形参、返回 Object 的 `callN*` 入口，消除调用边界的
Double 装箱），而不是继续在 shape 元数据上打转。

验证：543 单元测试全绿；Test262 全量门禁在默认交付运行时下重跑——**PASS 35,951、Gained +64 保持、
Hard Regressed 0、Flips 0**。唯一可量化的代价是理论保留内存：JSShape 112B → ~60B + JSLayout ~100B
（≈ +40%/shape，千级 shape 下为百 KB 量级），已在 `benchmarks/results/2026-12-08/p15/design.txt` 记录。

### P14 默认运行时调优：分代 ZGC + 按内存推导堆大小（splay -11.3%，DB -19.8%）

P13 之后的剖析把矛头指向 GC 策略：`-Xlog:gc` 显示 splay_long 默认 G1 下 **32 次 GC / 2,491ms
停顿**（总时长约 4,500ms），DB 的分配剖析也显示大量晋升/拷贝开销。在 P13 构建上逐一实测收集器
（同机 4 核，2 reps）：

| 配置 | oct_splay_long | oct_deltablue | oct_richards_long |
|---|---|---|---|
| G1 默认 | 4201 ms | 7983 ms | 3606 ms |
| ZGC（默认堆） | 5089 | 6783 | 3518 |
| **分代 ZGC + -Xms4g/-Xmx12g** | 3760 | **6229** | 3474 |
| **分代 ZGC + -Xms2g/-Xmx8g** | **3688** | 6864 | 3829 |
| Shenandoah | 3095 | 7178 | 3954 |

分代 ZGC 在堆足够大时三个大基准全面领先（默认 ergonomics 只给 1/4 内存，分配速率会把并发收集器
拖到停顿）；Shenandoah 则是拿 DB/richards 换 splay。之前也试过 `-Xmn1200m`（splay -33% 但 DB +12%）
与 `-XX:G1NewSizePercent` 等，均无法三负载同时受益。

**交付方式**：新增 `hope.magic.js.cli.RuntimeTuning`，CLI（以及 Test262 worker）在启动时若用户没有显式
指定收集器/`-Xmn`/`-Xms`/`-Xmx`，就用
`-XX:+UnlockExperimentalVMOptions -XX:+UseZGC -XX:+ZGenerational -Xms{min(2g,RAM/8)} -Xmx{min(8g,RAM/2)}`
重新拉起自身的子 JVM（`-Dmagic.runtime.tuned=1` 防止递归），子进程继承 stdio、退出码透传，
`java -jar magic-js.jar script.js` 的用法与原来完全一致。这样默认配置就是交付配置，而不是"基准测试专用
开关"；显式指定过收集器/堆参数的用户不受影响。理由与 Node 相同：Node 的 GC/半空间大小也是内建默认值，
JVM 引擎对应的旋钮就是启动参数，用户不应为了"开箱即用"去记一堆 flag。

测量（同会话交错 A/B，P13 jar + G1 默认 vs P14 jar + 调优运行时，4 reps 中位数）：

| workload | P13 (G1) | P14 (ZGC) | 变化 |
|---|---|---|---|
| `oct_splay_long` | 4169 | **3699** | **-11.3%** |
| `oct_deltablue` | 7849 | **6298** | **-19.8%** |
| `oct_richards_long` | 3608 | 3470 | -3.8% |

本轮还实测并**回退**了一项改动：让空数组 `push(<number>)` 直接切到 double 存储。三项基准上分别为
-0.3% / 0% / +0.5%（无可测量收益），却改变了 `JSArray` 的 Java 侧存储类型（`testJSArrayIterable`
期望 Integer 元素），因此按"没有收益就不留风险"直接删除。

验证：543 单元测试全绿；Test262 全量门禁**在调优运行时下**重跑（worker 同样走 RuntimeTuning，保证
门禁覆盖真实交付配置）：**PASS 35,951、Gained +64 保持、Hard Regressed 0、Flips 0**。

需要如实记录的**代价**：同一 jar、同一引擎，只切换 G1 → 分代 ZGC，JMH guardrail 出现回退——
`ss01_r10_deltablue_cold +12.0%`、`ss02_r05_poly_cold +11.4%`、`ss03_proto_churn_cold +10.6%`、
**`st01_proto_churn_steady +23.1%`**（ZGC 的读屏障在"短/稳态、对象 churn 为主"的负载上是净成本）。
换来的收益是长时、分配密集负载上的大幅领先（见上表）。因此该默认值可以通过在命令行显式指定
`-XX:+UseG1GC`（或任意 `-Xmn`/`-Xms`/`-Xmx`）完全回退；后续轮次的 JMH guardrail 应在**相同的运行时
配置**下比较（即从 P14 起基线也带 ZGC），这才衡量引擎代码变化本身。

Node.js 对比套件快照（`after-p14.json`，短版本基准；内部计时，不含 JVM 启动）：
deltablue **6550/485 = 13.51x**（P13 16.94x）、richards 938/90 = 10.42x（P13 11.40x）、
splay 757/190 = 3.98x（P13 3.75x，短基准受 ZGC 屏障成本影响，而长基准 splay_long 为 -11.3%）、
intCrypto 2.44x、polyDeltaBlue 3.50x、rayTrace 1.38x、navierDense 2.00x。

### P13 JSArray 密集增长调优（2x 扩容 + 去掉容量尾部填充）

P12 之后做了一次 DB/splay 的分配剖析，发现 DB 里仍有 11.6% 的分配来自 `JSArray.grow` 的
`Object[]` 扩容，且每次扩容都额外做一遍 O(capacity) 的 HOLE/HOLE_DOUBLE 尾部填充。两条都很容易被
消掉：

1. **扩容因子 1.5x → 2.0x**（`grow` / `growDouble`）：把重分配与拷贝次数降到对数更小的一侧。
2. **去掉扩容后的尾部填充**：`new Object[newCap]` / `new double[newCap]` 之后原本要把
   `[denseSize, newCap)` 填成 HOLE / HOLE_DOUBLE，但所有读取路径（`getElement`/`hasElement`/
   `pop`/`trimDenseToExactSize` 等）都以 `denseSize` 为界剪枝，容量尾部永远读不到，填充纯属浪费。
3. 另外试过"小整数 double 装箱缓存"（`[-128, 2047]` 共享箱体）用来消掉 DB 22% 的 `Double` 分配：
   它对 DB 有收益，但 JMH `st01_proto_churn_steady_magic`（稳态、误差棒 ±0.5%）**回归 +9%**，
   属于典型的热路径多一次分支/查表换小分配不划算，因此**没有保留**（已在同轮内实测回退）。

测量（同会话交错 A/B，P12 jar vs P13 jar，5 reps 中位数）：

| workload | P12 (ms) | P13 (ms) | 变化 |
|---|---|---|---|
| `oct_splay_long` | 4560 | 4521 | -0.9% |
| `oct_deltablue` | 8264 | **8149** | -1.4%（另一次 4 reps 隔离测量为 -3.6%） |
| `oct_richards_long` | 3305 | 3251 | -1.6% |

分配量（`AllocProbe`）：deltablue 1798MB → **1693MB（-5.8%）**；oct_splay_600 基本持平（869 vs 867MB）。

验证：543 单元测试全绿；JMH guardrail（同参数）`ss01 -2.2%`、`ss02` 中性、`ss03 +5.5%`（CI ±14%，
噪声内）、`st01 -0.1%`；Test262 全量门禁：**PASS 35,951、Gained +64 保持、Hard Regressed 0、
Flips 0**（产物 `benchmarks/results/2026-12-08/p13/test262-gate.txt`）。Node.js 对比快照
（`after-p13.json`）：splay 3.75x、deltablue **16.94x**、richards 11.40x、intCrypto 2.88x、
polyDeltaBlue 3.75x、rayTrace 0.69x、navierDense 1.91x。

### P12 全常量 double 数组字面量的站点模板共享（写时复制）：分配字节再 -15.9%，splay -4.7%

P11 的结论是"下一个杠杆是对象**数量**而不是体积"，最大单项就是数组字面量：splay 每 payload 有 32 个
`[0..9]`，这些字面量的元素是**编译期常量**，所以同一站点每次执行都在构造完全相同的 `double[10]` 并写入
10 个元素——既分配又填充，纯属重复劳动。

改动：

1. **编译期**（`JSCompiler.compileArrayLiteral`）：当数组字面量的所有元素都是**数值常量字面量**时，
   不再每次 `new double[n]` + 填充，而是
   ```java
   double[] tmpl = JSArray.sharedDoubleTemplateOrNull(siteId);
   if (tmpl == null) { tmpl = new double[n]{...}; JSArray.registerSharedDoubleTemplate(siteId, tmpl); }
   JSArray.fromSharedDoubleElements(tmpl, cx.getArrayPrototypeInstance());
   ```
   站点 id 由编译期全局 `AtomicInteger` 生成，模板存放在 `JSArray` 的静态 `double[][]` 缓存中
   （等价于"每个字面量站点一份"）。非常量数值字面量（如 `[x, y]`、`[i, i+1]`）仍走原来的分配路径。
2. **写时复制**（`JSArray`）：新增 `FLAG_DOUBLE_SHARED`；`fromSharedDoubleElements` 置位。所有会写元素
   存储的入口（`setLengthInternal`、`setElement(int,Object)`、`setElementDouble(int,double)`、
   `setElementDoubleSlow`、`setElementDouble(long,double)`、`pushDouble`、`pop`、`deleteElement`）在入口处
   调用 `unshareDoubleElementsIfShared()`，首次写入时克隆出私有 `double[]` 并清除标记。
3. **IC 快路径**（关键修复）：`JSIndexOps.setIndexIntWithDoubleValue` / `setIndexDoubleKeyDoubleVal`
   原先直接 `dElems[idx] = value` 绕过 COW，会把共享模板写脏（自测发现两个字面量实例互相污染）；现改为
   通过 `JSArray.writableDoubleElements()` 写入，必要时先克隆。

语义：共享模板的数组对所有**读**路径（join/JSON/迭代/slice/concat/freeze 拷贝）与普通稠密 double 数组
不可区分；同一站点的两个实例在任一方首次写入后即完全隔离。

测量（同会话交错 A/B，P11 jar vs P12 jar，6 reps 中位数）：

| workload | P11 (ms) | P12 (ms) | 变化 |
|---|---|---|---|
| `oct_splay_long` | 4832 | **4605** | **-4.7%** |
| `oct_deltablue` | 8269 | 8251 | -0.2%（中性） |
| `oct_richards_long` | 3265 | 3307 | +1.3%（噪声） |

分配量（`AllocProbe`，600 轮 splay）：P10 1031MB → **P12 867MB（-15.9%，累计比 P5 -39.7%）**。

验证：543 单元测试全绿（新增 `ArrayLiteralCowTest` 10 项：只读、下标写隔离、同站点双实例、方法写入、
长度截断/删除、splice/sort/fill/copyWithin、循环内实例独立性、double 类型、freeze、slice/concat 隔离）；
JMH guardrail：`ss01 -3.7%`、`ss02 -2.7%`、`ss03 +4.4%`、`st01 -1.0%`；Test262 全量门禁见
`benchmarks/results/2026-12-08/p12/test262-gate.txt`。Node.js 对比快照（门禁结束后无干扰重测，3 reps 中位数）：
splay **708/196 = 3.61x**（P10 为 3.71x）、deltablue 8369/493 = 16.98x（P10 17.13x）、
richards 978/91 = 10.75x（P10 11.71x）、intCrypto 2.44x、polyDeltaBlue 3.75x、rayTrace 0.69x、
navierDense 1.91x（产物 `after-p12-final.json`）。Test262 门禁：**PASS 35,951、Gained +64 保持、
Hard Regressed 0、Flips 0**。

### P11 分配字节路线平台期评估 + Node 对比基准入库（本轮无引擎改动）

P8→P10 三轮把 splay 的分配字节从 1438MB 降到 1031MB（-28.3%），splay 从 4.5x 降到 3.7x。本轮先评估
"继续瘦身"还剩多少空间，再决定是否值得动对象数量这一项；结论是**分配字节路线已进入平台期**：

- 现在每 payload（5 层二叉树）约 63 个对象、约 17KB：32 个叶子 JSObject（112B）+ 31 个内部节点
  JSObject（112B）+ 32 个 JSArray（152B）+ 32 个 `double[10]`（96B）+ 32 个字符串（String+byte[]）。
- JSObject 从 160→112B 已削减 30%，但**字段银行**（4 个 double 槽 32B + 8 个引用槽 32B）已接近
  下限：引用槽 8 个是 IC 快速路径的前提（`FastAccessor.getSlotNObject` 与 P4 的融合相等 IC 都绑定
  offset < 8），double 槽 4 个覆盖了实测全部对象；再砍要么破坏 IC 布局，要么让常见对象走 overflow。
- JSArray 剩余可减字段只有 `frozenDoubleElems`/`frozenElems`/`sparse` 三个冷字段（约 12B，合并可再省
  8B ≈ -5% 数组体积），但涉及 ~40 处读写点，收益（splay 约 -1.5%）与回归风险不成正比。
- 因此**下一个数量级杠杆是对象数量而不是体积**：数组字面量（`[0..9]`，每 payload 32 个）如果支持
  "常量模板 + 写时复制"（COW），可一次省掉 32 个 `double[10]` 与 32 次 DASTORE —— 单 payload 分配
  字节约 -15%。但这需要覆盖全部数组写路径（setIndex/push/pop/shift/unshift/splice/sort/reverse/fill/
  copyWithin + arraycopy 型写入），必须配合完整 Test262 数组用例回归，故列为下一轮的主攻项。
- DB/richards 的瓶颈仍在调用分派（invokeBasic 边界占 25-30%），P6 已证伪"单态桥接"与"字节码内联
  IC"两条路；新的可行方向是把 `getProp + invoke` 融合成单个 indy 站点（每次方法调用少一次
  MutableCallSite 边界），留待后续评估。

本轮同时把 Node 对比基准脚本入库（`benchmarks/run_nodejs_compare.py`，与之前各轮使用的
`/tmp/perf/suite.py` 相同：MagicJS CLI vs Node v26 交错 3 次取中位数），使"magic/node 倍数"可复现。
当前快照（P10）：splay 3.71x、deltablue 17.13x、richards 11.71x、intCrypto 2.44x、polyDeltaBlue 3.75x、
rayTrace 0.69x、navierDense 1.91x。

### P10 JSObject/JSArray 冷字段合并（JSObject 128B→112B，splay -7.8%，DB -3.8%）

延续 P9 的"少分配字节"路线。P9 把 prim 银行收到 4 个后，JSObject 仍有 128B，其中一大块是**极少使用的
引用字段**：`overflowDoubleMask` / `overflowPrim` / `overflowObj`（只有 >4 个 double 槽或 >8 个引用槽
的对象才用）、`isProtectedMathObject`（只有 Math 对象）、`protoSites`（只有被安装原型守卫的 prototype）、
`isArrayPrototype` / `isObjectPrototype`（只有两个内建 prototype）。这些字段占 3 个引用 + 3 个布尔
（约 20B），但普通对象一个都用不到。

改动：新增惰性分配的 `JSObject.Extra` 持有类，把这 7 个冷字段移进去；普通对象只保留一个 `extra`
引用（4B），只有真正需要时（写入 overflow 槽/注册原型站点/标记内建保护）才分配 Extra。
读写路径统一改为 "读 `extra` 局部变量 → 判空"（读不分配）；`isProtectedMathObject` 由公开字段改为
`isProtectedMathObject()/setProtectedMathObject()` 访问器，调用方（JSContext 的 Math 保护、JSLinker 的
原型判定）同步更新。语义与并发语义保持不变（`protoSwitchPoint`/`instanceInitShape`/`protoEpoch`
这些 volatile 字段仍留在对象本身，未移动）。

效果：**JSObject 128B → 112B（-12.5%），JSArray 160B → 152B（-5%，继承 JSObject）**。

测量（同会话交错 A/B，P9 jar vs P10 jar，6 reps 中位数）：

| workload | P9 (ms) | P10 (ms) | 变化 |
|---|---|---|---|
| `oct_splay_long` | 5269 | **4859** | **-7.8%** |
| `oct_deltablue` | 8471 | 8146 | -3.8% |
| `oct_richards_long` | 4159 | 3410 | -18.0%（两者均双峰，按噪声看待；无回归） |

分配量（`AllocProbe`，600 轮 splay）：P9 1103MB → **P10 1031MB（-6.5%，累计比 P5 -28.3%）**。

验证：533 单元测试全绿（含 P9 的 `PrimBankLayoutTest`）；JMH guardrail（P9 vs P10）
`ss01 -0.4%`、`ss02 -0.8%`、`ss03 -4.3%`、`st01 -0.2%`，无回归。Node.js 对比套件快照：
splay **708/191 = 3.71x**（P9 为 3.93x）、deltablue 8156/476 = 17.13x（P9 18.02x）、
richards 1077/92 = 11.71x、intCrypto 2.44x、polyDeltaBlue 3.75x、rayTrace 0.69x、navierDense 1.91x。
Test262 全量门禁：**PASS 35,951（Gained +64 保持）、Hard Regressed 0、Accidental Flips 0、
Timeout Flips 0**（产物 `benchmarks/results/2026-12-08/p10/test262-gate.txt`）。

### P9 JSObject 瘦身：prim 银行 8→4（对象 160B→128B，splay -13.4%，分配字节 -23%）

P8 的 GC 分析结论是"少分配字节/对象"才是 splay 的主杠杆，而对象体积的大头是**内联槽位银行**：
原布局每个对象固定留 8 个 double 槽（64B）+ 8 个引用槽（32B）= 96B 槽位，但实测 splay / deltablue /
richards 的对象几乎全部只用到 0～2 个槽（instrument 统计：splay 2066 万个对象里 2066 万个是 2 槽、
194 万个是 0 槽；deltablue 913 万个 0 槽；richards 18 万个 0 槽），**double 属性槽在三个 benchmark
里出现次数为 0**。也就是说每对象 64B 的 prim 银行基本是纯浪费（Node 的普通对象约 56B 都是内联字
段，我们 160B）。

改动（`JSObject`）：prim 银行 8 → **4**（新常量 `IN_OBJECT_PRIM_COUNT = 4`），删除 `prim4..7` 字段：

- `getDoubleSlot/setDoubleSlot` 的边界从 `(offset & -8) == 0` 改为 `(offset & -4) == 0`；offset ≥ 4
  的 double 槽改存既有的 `overflowPrim` 数组（下标基数 4），引用槽仍是 8 个 in-object 槽（下标基数 8）。
- `setSlot/setDoubleSlot/clearSlot/clearPrimSlot` 处理 prim/obj 两个银行的不同下标基数：写入 double 时
  按 offset 的实际归位清除旧引用（offset < 8 清 `objN` 字段，offset ≥ 8 清 `overflowObj[offset-8]`），
  反之写入引用时按 offset 清 prim（`< 4` 清字段，否则清 `overflowPrim[offset-4]`）。
- `FastAccessor` 里 offset 4..7 的 double 读写/比较（getSlotNDouble/AsInt/AsObject、setSlotNDouble、
  eqSlotNDouble*）改为走 `getDoubleSlot/setDoubleSlot`（overflow 语义，槽位访问语义不变）。
- 编译器对象字面量：double 字段只有 offset < 4 才发 `PUTFIELD primN`，offset ≥ 4 回退到
  `setDoubleSlot(offset, value)`；引用字段仍直写 `PUTFIELD objN`（0 调用开销）。
- 顺手修复了一处布局切换才会暴露的**跨界清除 bug**：`setOverflowDouble` 原先用 prim 下标去清
  `overflowObj[idx]`（引用银行下标基数是 8），当 double 落在 offset 4..7 时会误清 offset 8..11 的引用
  槽；现改为按实际 offset 归位清除（这是把 box2d / navier-stokes 跑绿的关键修复）。

效果：**JSObject 160B → 128B（-20%），JSArray 192B → 160B（-20%，继承 JSObject）**。

测量（同会话交错 A/B，P8 jar vs P9 jar，中位数）：

| workload | P8 (ms) | P9 (ms) | 变化 |
|---|---|---|---|
| `oct_splay_long`（4000 轮，6 reps） | 5824 | **5043** | **-13.4%** |
| `oct_deltablue`（6 reps） | 8582 | 8389 | -2.2% |
| `oct_richards_long`（6 reps / 8 reps 复测） | 4976 / 5043 | 5248 / 4177 | 6 reps 时 +5.5%（噪声）；8 reps 复测 -17%，但 P9 呈双峰（3.1s / 5.2s），故记为"无明显回归、可能改善" |

分配量（`AllocProbe`，600 轮 splay）：P5 1438MB → P8 1275MB → **P9 1103MB（比 P8 -13.5%，
比 P5 -23.3%）**——对象变小直接减少晋升字节，正好命中 P8 定位的 GC 主因。

验证：525 单元测试全绿 + 新增 `PrimBankLayoutTest`（8 项：8 个 double 属性读写、JSON、overflow
槽位读写、double↔引用类型迁移、混合类型、delete 高槽位、数组元素、循环内反复创建）。
JMH guardrail（P8 vs P9）：`ss01 -3.2%`、`ss02 +4.4%`、`ss03 +5.9%`、`st01 +0.3%`，均在
99.9% CI（±8%～±22%）内。Node.js 对比套件快照：splay **775/197 = 3.93x**（P8 为 4.05x）、
deltablue 8381/465 = 18.02x、richards 984/91 = 10.81x、intCrypto 2.56x、polyDeltaBlue 4.00x、
rayTrace 1.23x、navierDense 1.91x。Test262 全量门禁：**PASS 35,951（Gained +64 保持）、Hard Regressed 0、Accidental Flips 0、
Timeout Flips 0**（产物 `benchmarks/results/2026-12-08/p9/test262-gate.txt`）。

后续可做：`JSArray` 仍有独立字段可再瘦（frozenElems/frozenDoubleElems/sparse 可惰性化，约 -12B），
以及对象数本身——splay 每 payload 仍有 63 个对象，比 Node 多约 30%。

### P8 融合三段字符串拼接（单次分配）——splay 总时间 -10.9%，分配字节 -11.3%

P7 收尾测 GC 时发现一个**结构性瓶颈**：`oct_splay` 的 GC 停顿占墙钟 70% 以上
（`oct_splay_long`：6.4s 中约 4.6–4.9s 是 G1 停顿，37 次 Young GC）。深入看 GC 日志（`-Xlog:gc`）
发现这不是存活集大小问题，而是**晋升（promotion）**：splay 每轮插入/删除 80 个 payload，每个
payload 是 5 层二叉树 ≈ 63 个对象 + 32 个 `[0..9]` 数组 + 32 个
`'String for key <k> in leaf node'` 字符串 ≈ 16KB；payload 存活时间跨过 Young GC 间隔 →
被晋升到老年代 → 随后变垃圾 → 老年代堆积 3GB 死对象（日志里 `3113M->3075M`），年轻代停顿高达
165ms。**结论先行**：splay 的主要优化方向是"减少分配字节数/对象数"，而不是算法本身。

其中字符串部分最"冤"：`'String for key ' + tag + ' in leaf node'` 走 `JSOps.add` 时先分配中间
String `'String for key <k>'`（String + byte[]），再分配最终 String（String + byte[]）——
**每片叶子 4 个对象**；而 Java 的 `StringConcatFactory`（`a + b + c` 的默认编译结果）只分配
**1 个精确容量 byte[] + 1 个 String**，即 2 个对象。

修复：编译器识别 `(<字符串字面量> + x) + <字符串字面量>` 形态（固定前缀/后缀模板），发射一次
`JSOps.concat3(String, Object, String)` 静态调用；helper 内部对 `String`/`Integer`/`Double`
中间值用 Java 的 `a + b + c`（单次分配），其余类型回落到 `add(add(a,b),c)`，语义完全一致：
`Symbol` 抛 TypeError、对象走 `toPrimitive(default)`、求值顺序不变、`-0`/`1e21` 等数字格式化
沿用同一套 `numberToString`。新增 8 个单测 `StringConcatFusionTest` 锁定语义。

测量（同一会话 6 次交错 A/B 中位数；旧 = P5 jar，新 = P8 jar；另有 4 次版本得到 splay -16.5%，
说明该 workload 的 GC 随机性带来 ±5% 波动）：

| workload | 旧 (ms) | 新 (ms) | 变化 |
|---|---|---|---|
| `oct_splay_long`（4000 轮） | 6429 | **5730** | **-10.9%** |
| `oct_deltablue` | 8555 | 8427 | -1.5%（噪声内） |
| `oct_richards_long` | 4973 | 4958 | -0.3%（噪声内） |

分配量直接证据（`AllocProbe`：主线程 `ThreadMXBean.getThreadAllocatedBytes`，600 轮 splay）：
**1437 MB → 1275 MB（-11.3%）**，同口径墙钟 1795ms → 1659ms。GC 停顿总时间在多次运行间波动
±15%，3 组交错测量的中位数没有可分辨变化（5086ms → 5129ms）——本轮收益来自"少分配"，不是
"GC 变快"（这些中间 String 本来就是年轻代垃圾，回收便宜；但少一次 String+byte[] 的分配与拷贝
本身是省下的工作时间）。

验证：Test262 全量门禁 **Current passed 35,951，Gained +64（P7 的收益保持），Hard Regressed 0，
Flips 0**；518 单测 + 8 个新增单测全绿；JMH guardrail 4 项 `+0.6% / +0.9% / +2.4% / +3.0%`
全部落在各自 99.9% CI（±3.4% ~ ±25%）内，无显著变化。Node.js 对比套件快照（3 reps 中位数）：
splay **777/192 = 4.05x**（P7 为 4.52x）、deltablue 8348/477 = 17.50x、richards 1045/91 = 11.48x、
intCrypto 2.88x、polyDeltaBlue 4.00x、rayTrace 1.23x、navierDense 1.91x。
产物：`benchmarks/results/2026-12-08/p8/{splay-long-gc-before,after}.log`、
`splay-long-gc-summary.txt`、`alloc-probe.txt`、`benchmarks/results/2026-12-08/nodejs-compare/after-p8.json`、
`jmh_p8_{base,new}.txt`、`benchmarks/micro/micro_concat.js`。

后续（本轮的 GC 分析指向的更大杠杆，未做）：splay 每 payload 仍有 63 个对象（JSObject 约 160B、
`double[10]` 96B、JSArray、String），对象体积/数量远高于 Node（约 56B/对象）；把 `JSObject` 的
8+8 内联槽位按需瘦身（如 ≤4 个 double 槽的对象用窄布局）可再砍 20–30% 分配字节。

### P7 字符串基本类型 `length` 读取：语义修复 + 消除 Java 互操作慢路径（875x）

在 P6 收尾用微基准复测字符串拼接时发现一个**语义缺陷被性能问题放大**的现象：

```js
var s = "abc";
s.length            // => function () { [native code] }   （应返回 3）
s.length === 3      // => false
s.length > 2        // => false
```

根因：字符串值在运行时是 Java `String`（`CharSequence`），而 `getPropFallback` /
`getPropInt/Double/LongFallback` / `getPropGeneric` 都没有处理 `CharSequence#length`，
于是落入**Java 互操作通用成员解析**：`MethodResolver.findCandidateMethods(String.class, "length")`
找到 `String.length()` 方法，返回一个 `BoundJavaMethod` 方法对象（而不是长度数值）。副作用是
不仅语义错误，而且每次读取都要走反射式成员解析 + 分配 `BoundJavaMethod`：

| 指标 | 修复前 | 修复后 | Node v26 |
|---|---|---|---|
| `micro_strlen`（3M 次 `s.length` 比较，中位数） | **145,447 ms** | **166 ms** | 15 ms |

即 **875x** 的读取加速，同时把 `s.length` 从"返回函数对象"修成返回真实长度（对字符串密集的
真实负载是数量级差别：此前任何 `str.length` 都会造成几十微秒级开销）。

修复方式：
1. `getPropFallback` / `getPropIntFallback` / `getPropDoubleFallback` / `getPropLongFallback`
   顶部加 `CharSequence#length` 特判：返回长度并挂载 `MH_IS_EXACT_CLASS` 精确类守卫 + 常量 MH 目标，
   后续读取直接走常量路径（不需要再解析）。
2. `getPropGeneric`（被 `eqPropDoubleGeneric` / `eqPropGeneric` / `cmpPropValue` 等融合 IC 的
   通用回落使用）同样加 `CharSequence#length` 特判，使 `s.length === 3`、`s.length > 2` 等
   比较语义一致。其它字符串成员（`charAt`/`substring`/`indexOf`…）仍保持原互操作方法绑定路径不变。
3. 新增 `benchmarks/micro/micro_strlen.js` 覆盖该场景。

语义自检（20 项断言：字符串/数组/对象/函数/包装对象长度、`===`/`!==`/`>`、`charAt`/`slice`/
`split`/`trim`/`toUpperCase` 链、数字转字符串长度）：**修复前 9/20 通过 → 修复后 18/20**。
剩余 2 项为更深的缺失（`new String("abc").length` 与 `String.prototype.length` 仍为 `undefined`，
引擎的 String 包装对象/原型未按 ES 规范建模），记录为后续正确性缺口。

验证（全部通过）：

- **Test262 全量回归门禁**：Baseline 35,887 → **Current 35,951，Gained +64，Hard Regressed -0，
  Accidental Flips 0，Timeout Flips 0**（即修复把 64 个此前失败的字符串长度语义用例转为通过，
  且没有任何回归）。产物：`benchmarks/results/2026-12-08/p7/test262-gate.txt`。
- **JMH guardrail A/B**（同一会话，`-f 3 -wi 2 -i 3`）：`ss01_r10_deltablue_cold` -0.1%、
  `ss02_r05_poly_cold` -5.1%（变快）、`ss03_proto_churn_cold` +0.1%、`st01_proto_churn_steady` -0.3%
  ——全部在 CI 噪声内，无回归。产物：`benchmarks/results/2026-12-08/nodejs-compare/jmh_p7_{base,new}.txt`。
- **Node.js 对比套件**（P7 快照，3 reps 中位数）：splay 890/197 = 4.52x、deltablue 8504/478 = 17.79x、
  richards 1015/91 = 11.15x、intCrypto 23/9 = 2.56x、polyDeltaBlue 16/4 = 4.00x、
  rayTrace 9/13 = 0.69x、navierDense 21/11 = 1.91x（该套件不使用字符串长度，符合预期保持稳定）。
  产物：`benchmarks/results/2026-12-08/nodejs-compare/after-p7.json`。

后续可做（本轮发现但未做）：`new String(x).length`、`String.prototype.length` 的包装对象/
原型建模缺失；以及字符串索引读取 `s[i]`、`s.charCodeAt` 等仍走 Java 互操作绑定路径。

### P6 IC 分派边界调研（本轮无代码变更，产出可复现测量设施与结论）

本轮目标是攻"属性读取/方法调用的 indy（MutableCallSite）边界"这一项：C2 无法内联
`MutableCallSite` 的目标 MH，因此每次属性读取/调用都会在 `linkToCallSite → invokeBasic`
处形成不可穿透的边界（P4/P5 后 `oct_deltablue` 该边界仍占 ~25% 叶子、`oct_richards` ~24%）。
做了三组原型，结论与数据如下（均在 `/tmp` 实验树上测，未合入）：

1. **单态调用桥（每函数实例一个桥接类，静态 `FN` 字段 + 静态 `invoke` 直调）**
   `bindTo(func)` 的动态绑定 MH 换成静态桥后，`richards_long` 最好时 **-16%**，但
   `deltablue` 在桥接数 >30 时 **+12%**（代码体积/内联决策劣化）。桥接类必须按实例生成
   （生成函数类是 hidden class，跨类只能按 `JSFunction` 接口引用），且哪些站点受益高度
   依赖 JIT 内联决策，方差 ±15%，不可稳定收敛 → 回退。
2. **字节码内联属性快路径（站点表 + shape 比较 + 常量槽位直读）**
   站点表 4 条目版本：`richards` **-13.8%**、`deltablue` -1%、`splay` +4%；
   2 条目版本：`richards` -8.4%、`splay` -0.9%、`deltablue` +6.6%。
   原因：每个 getProp 位置额外 ~9~15 字节字节码，热函数越过 C2 内联阈值后反而失去内联；
   大 helper（4 条目）命中多态站点但自身过大不易被内联——**代码体积与命中率互相拉扯**，
   没有一种条目数能在三个 workload 上同时为正 → 回退。
3. **对比实验（用于证伪"边界成本"假设）**：把快路径换成恒返回未命中哨兵（等价于只加
   分支骨架、不改变 IC 行为），`micro_prop` 的 `READ_MS` 106→104（无变化），说明加分支本身
   几乎免费，回归来自真正的内联/代码体积效应，而不是分支。

### 测量设施（已合入，供后续轮次复用）

- `benchmarks/micro/*.js`：9 个微基准（属性读、相等比较、原型方法调用、对象/数组字面量、
  数组 length、装箱、直接调用、多态调用），每个都打印 `*_MS`。
- `scripts/run_micro_ab.py --a <base.jar> --b <new.jar> [--reps N]`：逐 workload 交错 A/B、
  输出中位数与变化百分比，用于快速判断某个改动方向是否值得投入完整 workload 验证。

## 5. 后续路线（按证据排序）

1. ~~**P2 indy/MH 调用分派**~~（**已完成**，见 §4 P2）：超限调用站点不再退化为按 methodName 的
   通用属性解析，统一走 shape→callee 的 mega 缓存；`st01_proto_churn_steady` -49.8%。
   仍待深入：`MethodHandle.invokeBasic` 在 `deltablue` 上仍是最大叶子（~23%），后续方向：
   - 让 mega 缓存命中路径本身可被 C2 完全内联（当前 `megaInvokeN` 经 `MH` 适配层，冷编译下
     `callee is too large`）；
   - 评估把 `ChainedCallSite.target` 暴露为 `@Stable`/ConstantCallSite 风格，减少 `linkToCallSite` 层数；
   - 复核 `NESTED_FANOUT_LIMIT`：实测 6 最好（2/3/4/5/10/15/20/30 均更差），保持默认。
2. **P2b 对象分配与对象头**：`JSObject` 39.7% 分配占比。方向：缩小 `JSObject` 实例
   （`realm`/`isProtectedMathObject` 等冷字段下沉到 side-table 或 flags）、对象字面量构造不再走
   `ThreadLocal CURRENT.get()`（编译期传入 `cx.getObjectPrototype()`，同时更符合“字面量用词法 realm”）。
3. **P3 double 属性读取通道**：cast 到 `getPropDouble`/`getPropInt` 的编译期推断仍偏保守；
   `DOUBLE_BOXING_ANALYSIS.md` 已否决小整数缓存，方向是把“比较/算术上下文中的成员读”尽量留在
   primitive 通道（P1-a 已完成关系比较；等值比较已有 eqProp 系列）。
4. **P4 字符串拼接**：`StringConcatFactory` ~5%，`JSOps.add` 的 `string + number` 路径可加专用
   `JSOps.concatStringNumber(String,double)`，复用 `DoubleConversion` 直接产出 char[]。
5. **P5 `ThreadLocal` 消除**：`JSObject/JSArray` 构造、`new` 内建对象时的 realm 原型查找改为显式
   传参（编译期已知 `cx`），减少每次分配一次 `ThreadLocal.get`。
6. **P6 数组元素通道**：`double[]`/`Object[]` 与 `JSArray.getElement*` 的边界情形（holes、稀疏回退）
   继续用 IC 直读，避免 `box/unbox` 往返。

每轮固定动作：剖析 → 单点优化 → 单元测试 + 全量 Test262 回归门禁 → 同会话套件 A/B + 4 项
JMH 门禁对比 → 归档 JSON/文档 → push（`origin main`），下一轮从本文档路线继续。
