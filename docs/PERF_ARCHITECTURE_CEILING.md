# MagicJS 性能架构天花板评估（截至 P32）

本文档回答一个问题：**在当前 MH（MethodHandle）驱动的执行模型下，还能把与 Node 的差距压到多少？**
所有数字来自本仓 `benchmarks/results/2026-12-08/` 下的实测（干净宿主机、稳态口径、中位数）。

> **口径修订 v2（P36）**：稳态口径本身还有一个 bug —— `scripts/bench_steady.py` 只传
> `-Dmagic.runtime.tuned=1`，而 `RuntimeTuning.maybeRelaunch` 见到该属性会直接 return（不再注入
> `-XX:+UseZGC -XX:+ZGenerational -Xms2g -Xmx8g`），所以此前的"稳态基线"实际测的是 **JVM 默认 G1 + 默认堆**。
> 同一 jar 两种配置：richards 210→220 (+4.8%)、**deltablue 1421→924 (−35.0%)**、splay 725→515 (−29.0%)。
>
> 修正后的稳态差距（同会话、同驱动、交付 ZGC-gen 2g/8g）：**richards ≈3.2x、deltablue ≈8.5x、splay ≈1.9x**
> （Node 本轮重测 68 / 107 / 268）。因此：
> - 之前的"**DB 12.3x**"是 G1 口径，作废；真实约 **8.5x**，已接近 ≤8x 验收线；
> - richards/splay 已在 5x 以内；"5x 不可达"只对 DB 成立，且差距比此前判断小得多。
> 下表的天花板叠加仍基于 P26 稳态 profile（ZGC 口径），可作为 DB 侧判断依据。

## 1. 理论上限叠加（每项取最乐观值，用乘法叠）

| 可动项 | 乐观可省 | 依据 |
|---|---|---|
| 形状守卫 + MH 机制 | ~21% | P26 稳态 self（guard 6.6% + isExactShape 5.1% + shapeIdSelector 4.9% + isMatchPropAndBaseTypeAtInline 4.5%）|
| 生成的 JS 函数体质量 | ~20% | P26 self（两个 MagicJSFunction call1/call0 各 10.9%/8.9%）|
| 装箱 + 分配削减 | ~5% | P24：Double 占分配字节 13.6%，其中适配器装箱仅 1.5% |
| overflow 槽布局（仅 richards） | ~12.7% | P29 零引擎改动天花板（字段前移），仅 richards 有效 |

即使每项都吃满：richards 9x → 约 **5.5~6.5x**；DB 13x 的构成里没有 overflow 项，**更够不到 5x**。
结论：**"5x 以内"靠增量优化基本不可达**；要达 5x 需要更换执行模型（热点函数整体编译为带内联缓存的
纯字节码、绕开 MH 层），属于重写级工程。

## 2. 已否证清单（后来者请勿重复踩）

| 尝试 | 结果 | 证据 |
|---|---|---|
| `callNDObject`（原生 double 实参 + Object 返回入口） | Test262 Hard Regressed 34（`findVirtual` 沿继承链绑错函数体）；且天花板仅 1.5% 分配 | P23 |
| 静态分发 IC（单静态方法 + invokeinterface） | MH 机制稳态仅占 ~16%，收益上限 <10% → 不做 | P25 |
| prim 银行 4→8（消除 double 槽溢出） | rich +6.7% / db +9.0% / splay +15.5%（对象 +32B 代价过大） | P25 |
| `MAX_CHAIN_DEPTH` 5→3 / 5→6 | 5→3 使 richards +85.9%；5→6 中性偏负；5 为最优 | P19 |
| `FLAT_INVOKE_CAP` 5→4/3/2 | 无收益（cap=4 时 splay +1.5%/db +1.4%） | P20/P21 |
| JIT 参数（MaxInlineLevel、FreqInlineSize+InlineSmallCode、CompileThresholdScaling、Tier4 阈值、CICompilerCount） | 全部中性或显著负收益（FreqInlineSize=600 使 richards 稳态 +46.4%；t4=1500 使 db +28%） | P24/P25/P26 |
| GC/压缩指针组合（Parallel/G1/Shenandoah 2g/8g） | ZGC-gen 2g/8g 最优；压缩指针的对象瘦身被 GC 成本抵消 | P24 |
| 溢出槽"借用 prim 槽"（动态/建 shape 定位两版） | 动态版：位置歧义 → richards 20 分钟 hang；建 shape 版：OBJECT→DOUBLE 翻转导致借位漂移丢值；且类型变化入口有 9 处（含 JSLinker 旁路）→ 按止损停止 | P27/P30/P31 |
| 调用点小整数 Double 缓存 / 调用方先行装箱 | 前者 db +2.5%；后者墙钟中性（只是把装箱搬位置） | P23 |
| `call1Index` 原生 double 索引入口（消灭两条 boxDouble 热点） | boxDouble 顶帧 741→0，**但墙钟无改善**；说明不能把 profiler self 占比直接当可消除成本，ZGC 下装箱分配很便宜 | P35（用户实验）|
| `callNDObject`（P23，double 实参 + Object 返回入口）的根因解释 | **原解释有误**：生成的函数类都是 `final` 且直接继承 `JSCallableObject`，"嵌套生成函数继承链导致 findVirtual 绑错"不成立；34 个 Test262 回归事实保留，根因待重新取证 | P36 更正 |

## 3. 已确认有效的改动（保留）

- P17：JSObject 冷字段入 Extra（交付运行时 168B→152B）+ prim 槽 Unsafe 类型修复（C2 EA 恢复）→ splay −8.3%
- P18：`[LJSShape;` 常驻 535,616 B → 5,624 B（−99%）
- P22：`DEFAULT_C2_NESTED_FANOUT_LIMIT` 6→16（DB −3.9%，高负载 −9.5%；mega 站点 16→6、relink 43→32）
- P14：运行时默认 ZGC-gen + 2g/8g（相对默认配置的稳定收益）
- P36：多个同级 `for` 循环共用同名数值循环变量时不再退化为 Object（`isLoopOnlyNumericVar`）。
  DeltaBlue `removePropagateFrom` 该函数 `Double.valueOf` 4→0，主线程分配 **−5.03%**，
  墙钟中性（DB −1.8% / richards −0.9% / splay +0.6%，5 reps 交错）。

## 4. 验收线建议

**三基准稳态差距均 ≤8x，且全量 Test262 Hard Regressed = 0。**（P36 修订：修正 GC 口径后
richards ≈3.2x、splay ≈1.9x 已达标；DB ≈8.5x 仅差约 6%，是全表唯一未达项——不再是"12.3x 差 18%"的
结论。若继续优化，P1 级别的编译器局部优化（活跃区间/循环变量特化）就能覆盖这个差距。）
当前（含预热口径，偏悲观）：richards ≈9x、DB ≈13x、splay ≈3.7x。
DB 是离线最远项：若在 DB 上估不出 ≥20% 的可动空间，即认为 MH 架构已接近其天花板，转入"巩固"阶段
（守住回归防线、补齐文档与指南），而不是继续做低回报的局部优化。

## 5. 性能写法指南（对使用者）

**把热点数值字段声明/赋值放在对象最前面**，让它们落在 offset 0..3 的 in-object prim 银行。
richards 上实测 −12.7%（P29）。注意：这会改变 `Object.keys`/`for-in` 的枚举顺序，只适用于不依赖
属性顺序的代码。

## 6. DB 专项诊断（P34，`-XX:+DebugNonSafepoints`，app 线程 71.2%）

DB（deltablue）稳态 ≈**12.3x**（P33 分块口径）。self 时间最大单项是**装箱**：

| self | 占比 | 说明 |
|---|---|---|
| `ValueConversions.boxDouble` | **22.6%** | MH 适配器在 "double 站点 vs Object ABI 目标" 边界装箱 |
| `MethodHandle.invokeBasic` | 12.3% | |
| `MagicJSFunction_59.call1` / `_98.call1` / `_20.call1` / `_94.call0` | 6.3 / 2.3 / 2.0 / 1.8% | 生成的 JS 体 |
| `isExactShape` + `isExactShapePair` | 7.2% | 形状守卫 |
| `Double.valueOf`（body 内直接装箱） | 1.4% | |
| `JSArrayConstructor.call0` + `jsArrayFastPush1` | 4.8% | 小数组 |

inclusive：`newJSFunction2` 20.5%（对象分配+构造函数，属基准自身工作量）、`megaInvoke1` 21.3%、
`megaInvoke0` 16.9%、`callOwnMethod0` 96.7%（所有 JS 调用都经 own-method 路径，符合预期）。

**关键否证**：关闭 double 特化（`-Dmagic.js.disable.numeric.spec=true`）使 DB 从 1421 → **3103 ms/1000
（+118.4%）** —— double 特化站点是 DB 的命脉，不能为了去掉装箱而删；剩余装箱发生在 ABI 边界适配器里。

**天花板**：即使**完全**消除 boxDouble，也只相当于 22.6%×71.2% ≈ 16% 墙钟 → DB 12.3x → 约 10.6x；
再叠加形状守卫可融合 ~4%、小数组 ~2-3%，乐观合计仍在 **18~20% 以下**（低于"继续投入"的 20% 判据）。
故 DB ≤8x 不可达、≤10x 需近乎完全消除装箱（不现实）→ **收口**：验收线改为**不再退步**。

