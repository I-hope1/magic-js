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

## 5. 后续路线（按证据排序）

1. **P2 indy/MH 调用分派**（deltablue 23.5% 叶子）：megamorphic invoke 站点目前 target 是
   `MethodHandle`（`asType` 动态适配 + guard 链），C2 无法常量折叠 → 每次 `invokeBasic`。方向：
   - megamorphic 缓存命中路径改成普通 Java 静态分派（按 `JSCallableObject`/`JSFunction` 的
     `call0..4` 直接调用 + shape 检查），让 C2 内联；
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
