# MagicJS 性能架构天花板评估（截至 P32）

本文档回答一个问题：**在当前 MH（MethodHandle）驱动的执行模型下，还能把与 Node 的差距压到多少？**
所有数字来自本仓 `benchmarks/results/2026-12-08/` 下的实测（干净宿主机、稳态口径、中位数）。

> **口径修订（P33）**：本节此前的"与 Node 差距"用的是**含预热总墙钟**口径，已实测发现会显著夸大
> （richards 预热约 900ms / 3.4s）。统一改为**稳态 vs 稳态**后：richards ≈**3.8~4.3x**、
> splay ≈**2.8x**、DB ≈**12.3x**。因此"5x 不可达"仅对 DB 成立；richards/splay 已达 ≤5x。
> 下表的天花板叠加仍基于 P26 稳态 profile，可作为 DB 侧的判断依据。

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

## 3. 已确认有效的改动（保留）

- P17：JSObject 冷字段入 Extra（交付运行时 168B→152B）+ prim 槽 Unsafe 类型修复（C2 EA 恢复）→ splay −8.3%
- P18：`[LJSShape;` 常驻 535,616 B → 5,624 B（−99%）
- P22：`DEFAULT_C2_NESTED_FANOUT_LIMIT` 6→16（DB −3.9%，高负载 −9.5%；mega 站点 16→6、relink 43→32）
- P14：运行时默认 ZGC-gen + 2g/8g（相对默认配置的稳定收益）

## 4. 验收线建议

**三基准稳态差距均 ≤10x，且全量 Test262 Hard Regressed = 0。**（P33 修订：原 ≤8x；
稳态实测 richards ≈4x、splay ≈2.8x 已达标，DB ≈12.3x 为唯一未达项，需 ~18% 的稳态提升才能进 10x。）
当前（含预热口径，偏悲观）：richards ≈9x、DB ≈13x、splay ≈3.7x。
DB 是离线最远项：若在 DB 上估不出 ≥20% 的可动空间，即认为 MH 架构已接近其天花板，转入"巩固"阶段
（守住回归防线、补齐文档与指南），而不是继续做低回报的局部优化。

## 5. 性能写法指南（对使用者）

**把热点数值字段声明/赋值放在对象最前面**，让它们落在 offset 0..3 的 in-object prim 银行。
richards 上实测 −12.7%（P29）。注意：这会改变 `Object.keys`/`for-in` 的枚举顺序，只适用于不依赖
属性顺序的代码。
