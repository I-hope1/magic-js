# magic-js 与 ZGC：设计参考评估（v2 · 评审修订版）

> 评估时间：2026-11-20 ｜ 对象：`magic-js@9791834f`（HEAD）
> 环境：JBR 25.0.2（OpenJDK 25；ZGC 仅有分代模式，非分代已移除）、Windows x64、8 核 / 16 GB；另用 JBR 21.0.9 做版本差异验证
> v2 修订说明：v1 经三轮评审。本版逐条核对了评审意见（见 §6 处置表），补测了 **Shenandoah（分代）/ 收紧停顿目标的 G1 / 800 帧帧时间分布**，并用字段布局公式精确重算了对象尺寸；修正了 v1 中 **5 处事实偏差、2 处归因错误、1 处无生产调用者的改造前提**。仍**不含引擎代码改动**。

---

## 0. 结论（v2）

1. **运行参数层（L1）**：结论不变——默认 G1，ZGC 仅作 opt-in。但 **ZGC 的收益边界比 v1 描述的窄得多**：本报告负载下它只在 "GC 停顿" 指标上明确更优（0.05 ms vs 54 ms），**帧时间 p99 与 G1 持平、p50 慢约 25%、吞吐慢 12%（小活集）/43%（大活集）**。因此"帧预算敏感就上 ZGC"不成立，必须用真实游戏负载 A/B 后再开。
2. **引擎层（L2）**：v1 的 4 条建议按"证据强度"重排。**只有"对象足迹"有实测硬证据支撑**；"全局根审计"里 `SymbolTable` 无界增长是实质问题（但与 GC 选型无关）；**v1 的 IC 惰性重链前提被证伪**——`MagicJIT.invalidateAll()/invalidateClass()` 在生产代码中**无调用者**（仅测试调用），所谓"全局去优化风暴"是理论假设，暂不立项。
3. **自研堆（L3）**：仍不建议。
4. **机制表述**：分代 ZGC **已无 multi-mapping（多视图映射）**，颜色位在指针低位（JEP 439）；`16×Xmx` 虚拟地址保留来自"超额预留虚拟地址以对抗碎片"，既**不是**多视图映射，也**不是** `ZVirtualToPhysicalRatio`（该参数在 JDK 21/25 中已不存在，已核实）。"reserve 不是 commit"的结论不受影响。

---

## 1. 前提：magic-js 没有自管堆，也没有自研 GC

| 事实 | 证据 |
| :--- | :--- |
| 无 GC/堆/分配器模块 | 全仓 `src/main/java` 无 `gc`/`heap`/`collector` 包；`garbage`/`freelist`/`arena`/`heap` 关键词 0 命中 |
| JS 对象是普通 Java 对象 | [`JSObject.java`](../src/main/java/hope/magic/js/runtime/JSObject.java:46) `public class`，16 个引用 + 9 个 long + 1 个 boolean（字段布局见 §4.4） |
| 引用读写走 `Unsafe`，但仍是 JVM 引用 | [`FastAccessor.java`](../src/main/java/hope/magic/js/runtime/FastAccessor.java:49) `Unsafe.getObject`；**未发现**"引用当 long 存/取"的反模式（ZGC 能安全运行的前提，359 测试验证） |
| 动态类：编译期新 `ClassLoader`；运行时优先 hidden class | [`JSCompiler.java`](../src/main/java/hope/magic/js/compiler/JSCompiler.java:81)、[`MagicJIT.java`](../src/main/java/hope/magic/js/runtime/MagicJIT.java:309) |
| 已按"可卸载类"设计缓存 | [`MagicJIT.java`](../src/main/java/hope/magic/js/runtime/MagicJIT.java:219) `ClassValue<ClassJITData>`，注释明确为"避免强引用类阻碍 ClassLoader 回收" |

**推论**：ZGC 的 region 堆、彩色指针、读屏障、并发转移作用在 JVM 堆管理上，引擎层无法实现。可做的只有两件事：① 作为 JVM 参数使用 ZGC；② 把 ZGC 的**设计哲学**映射到引擎自管的非堆资源（IC/Shape/动态类/全局缓存）。"自研堆 + 自研 ZGC 式 GC"只在脱离 JVM 时才有意义。

---

## 2. ZGC 机制（v2 修订版）

| # | 机制 | 分代 ZGC（JDK 21+，24+ 唯一模式）的实际做法 | 在 magic-js 的对应物 |
| :--- | :--- | :--- | :--- |
| 1 | Region 化堆 | 2 MB 起、可按堆大小伸缩的 region；分代：young/old 独立回收，密集 region 原地老化（dense regions） | 无自管堆；`JSObject`"8 槽内联 + overflow 数组"是对象内分区雏形 |
| 2 | 着色指针 | 引用字段用彩色指针（**元数据在低位**）；栈/寄存器中为无色指针，由 barrier 剥离/添加颜色位。**不使用多视图映射**（JEP 439） | **不可用**：Java 引用不可着色 |
| 3 | 读/写屏障 | load barrier：剥离颜色位、修复被搬移引用；store barrier：上色、维护 remembered set、SATB 标记 | 已有**软件等价物**：`shape == expectedShape` 守卫、`SwitchPoint` 失效（概念类比，非等价） |
| 4 | 并发标记/转移/重映射 | STW 仅握手级（典型 <1 ms）；分代后 SATB + 双缓冲 remembered set；无需额外堆内存即可搬迁 | 引擎的"转移"= Shape transition + IC 重链 + 动态类失效；实际做法是**按原型/内置槽细粒度失效**（§3.1） |
| 5 | 并发类卸载 | 类卸载/元空间清理在并发阶段完成（G1 在并发标记 Remark 阶段卸载，需 STW 参与——v1 说法已修正） | 直接相关：每脚本一个 `ClassLoader` + hidden class |
| 6 | 低延迟参数 | `ZProactive`/`ZUncommit`/`ZAllocationSpikeTolerance`/`SoftMaxHeapSize`/`ZUncommitDelay` | 可直接用于启动参数 |
| 7 | 无压缩 oop | `UseCompressedOops=false`；`UseCompressedClassPointers` 仍可为 true（对象头 12 B，实测） | 代价：`JSObject` 152 B → 216 B（+64 B，+42.1%，§4.4） |

**虚拟地址保留（v2 修正）**：实测 `1G 堆 → 虚拟大小 23.2 GB`、`4G → 74.7 GB`（G1 4G 为 10.4 GB），约为 **16 × Xmx + JVM 基线**。原因按 JEP 439 原文是 **"over-reserving virtual memory" 以对抗地址空间碎片**（保证大页/大对象总有连续虚拟地址）；**不是**多视图映射（分代 ZGC 已删除 multi-mapped memory），**也不是** `ZVirtualToPhysicalRatio`（JDK 21/25 已无该 flag，实测 `PrintFlagsFinal` 不含）。这是 **reserve 不是 commit**；Windows 任务管理器默认显示的是工作集/提交大小，**看不到** 74.7 GB 这个数（那是 Process Explorer `Virtual Size` / NMT `reserved` 口径）。

---

## 3. 映射与可借鉴点（v2 重排：按证据强度）

### 3.1 事实核查：失效路径到底怎么走（推翻 v1 前提）

- `MagicJIT.invalidateAll()`（[`MagicJIT.java`](../src/main/java/hope/magic/js/runtime/MagicJIT.java:266)）与 `MagicJIT.invalidateClass(...)` 在 `src/main/java` 中**没有任何生产调用者**，仅被 [`MagicJITSwitchPointInvalidationTest`](../src/test/java/hope/magic/js/test/MagicJITSwitchPointInvalidationTest.java) 调用。
- 真正生效的失效是**细粒度**的：`JSObject.invalidatePrototype()` 只失效该原型的 `protoSwitchPoint`（[`JSObject.java`](../src/main/java/hope/magic/js/runtime/JSObject.java:138)）；`BuiltinProtector` 按 Array.prototype / 迭代器 / 每个受保护全局槽分别失效（[`BuiltinProtector.java`](../src/main/java/hope/magic/js/runtime/BuiltinProtector.java:83)）。
- 结论：v1 "全局 SwitchPoint 崩溃式失效 → 应改成 epoch 自愈"的前提不成立；**现有设计已经接近 ZGC 的"按域失效/惰性修复"**。如需继续优化，先加 1 行计数器统计真实失效频率，再决定是否动调用点协议。

### 3.2 值得做的事（独立于 ZGC 也成立）

| 优先级 | 事项 | 证据/理由 | 备注 |
| :--- | :--- | :--- | :--- |
| 1 | **对象足迹治理**（sidecar / 内联槽数量） | 实测放大 64 B/对象（+42%），内联槽占 96/128 B（63%/59%） | 对 G1/ZGC 双赢；但需先统计属性数分布，见 §5.2 |
| 2 | **全局根审计** | `SymbolTable` 的 `TABLE`/`NAME_TO_ID` 是全局强引用、无回收（[`SymbolTable.java`](../src/main/java/hope/magic/js/runtime/SymbolTable.java:22)），随"历史上解析过的所有属性名"单调增长 | 与 GC 选型无关；长跑/热重载场景的实际泄漏点 |
| 3 | **类卸载契约确认** | hidden class 可卸载；bootstrap 层 `MagicBridge` 永不可卸载，需保证每 (类,方法) 至多一个（外部依赖 `magic-accessor`，见 [`MAGIC_JIT_OPTIMIZATION_REPORT.md`](MAGIC_JIT_OPTIMIZATION_REPORT.md)） | 有界性确认，非改代码 |
| —（降级） | ~~`BuiltinProtector.GLOBAL_CONSTANTS` 泄漏~~ | 64 个固定槽，持有内置常量，**有界**；且若对象为引擎共享单例则非泄漏 | v1 表述过重，修正为"确认其归属域" |
| —（降级） | ~~Shape 注册全局锁~~ | `registerPrecomputedShape` 是 `static synchronized`，但**无竞争证据**（仅编译期调用） | 先埋点再谈改造 |
| —（暂缓） | ~~IC epoch 惰性重链~~ | 前提被 §3.1 推翻 | 无生产调用者，收益未证实 |

### 3.3 明确不借鉴

彩色指针直接移植、region 堆自管、把读屏障插进字节码——JVM 引用不可着色、堆不可接管；除非未来做堆外值 arena（= 自研堆，本报告不建议）。

---

## 4. 实测（v2 数据）

### 4.1 方法

- 负载（均入库 [`docs/zgc-eval/`](zgc-eval/)）：
  - `workload.js`：对象/数组/字符串/数值调用四类分配 churn，8 轮 × 200 万次迭代（小活集，JS 端计时）；
  - `workload-liveset.js`：先驻留 120 万对象（≈300 MB），再做同样 churn；
  - `workload-frames.js`：驻留 120 万对象后跑 **800 帧**（每帧约 10 ms 的分配+属性访问），记录 p50/p95/p99/max；
- 机器：JBR 25.0.2、Windows x64、8 核 / 16 GB；`-Xms=-Xmx` 固定，4 GB 组加 `-XX:+AlwaysPreTouch`；
- 样本：每配置 2–8 次（受桌面噪声影响，取中位数/范围，见各表 n）；
- 停顿：GC 日志中**仅 `Pause` 行**的尾值（v1 曾把 Shenandoah 的并发阶段时长误当停顿，已修正）。

### 4.2 吞吐（JS 端 8 轮总耗时，中位数）

**4 GB + AlwaysPreTouch，小活集（`workload.js`）**

| 配置 | n | 耗时 (ms) | 相对 G1 |
| :--- | :--- | :--- | :--- |
| G1 现网调参（130 ms 目标） | 7 | 1449（1342–1510） | 基线 |
| G1 收紧目标（16 ms） | 3 | 1490（1484–1623） | +3% |
| Shenandoah（分代，compressed oop） | 3 | 1447（1413–1482） | ≈0% |
| **ZGC（分代）** | 8 | 1617（1482–1888） | **+12%** |

**4 GB + AlwaysPreTouch，大活集（`workload-liveset.js`，120 万驻留对象）**

| 配置 | n | 耗时 (ms) | 相对 G1 | 最大 STW 停顿 |
| :--- | :--- | :--- | :--- | :--- |
| G1 现网调参 | 4 | 1096（1064–1136） | 基线 | **54.0 ms** |
| G1 收紧目标（16 ms） | 2 | 1087（1069–1104） | ≈0% | **54.0 ms（目标未生效）** |
| Shenandoah（分代） | 2 | 1404（1370–1438） | +28% | **0.30 ms** |
| **ZGC（分代）** | 4 | 1567（1515–1592） | **+43%** | **0.052 ms** |

**1 GB 无预触（v1 保留对照）**：G1 默认 1565 / G1 调参 1545 / Parallel 1449 / ZGC 1799（+16%）。

> **v2 修正 v1 的归因错误**：v1 把 "+40%" 同时归因于"无预触"和"大活集"，混为一谈。实际是两组不同实验：
> - 小活集：无预触 ZGC +40%，`AlwaysPreTouch` 后收窄到 **+12%**（预触同时让 G1 从 1947 降到 1499，**不是 ZGC 专属补救**）；
> - 大活集：**已经开了 `AlwaysPreTouch`，仍是 +43%**。这部分是真实成本（对象 +42% 放大、load/store barrier、8 核下并发 GC 线程争用、分配频次上升），不是缺页。

### 4.3 帧时间分布（800 帧，4 GB + AlwaysPreTouch，n=2）

| 配置 | p50 | p95 | p99 | max | 总耗时 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| G1 现网调参 | 9–10 ms | 15–16 ms | 16–21 ms | 41–43 ms | 8046–8682 ms |
| G1 收紧目标（16 ms） | 9–10 ms | 14–15 ms | 17–19 ms | 28–45 ms | 7982–8315 ms |
| **ZGC** | **12–13 ms** | 16–17 ms | **18 ms** | 31–43 ms | 9955–10061 ms（+20%） |
| Shenandoah（分代） | 12 ms | 16–18 ms | 25 ms | 53–54 ms | 9626–10248 ms（+20%） |

**解读（重要）**：
- 本负载下 **ZGC 没有帧时延优势**：p99 与 G1 持平（18 vs 16–21 ms），p50 反而慢 25%，总时长 +20%；
- G1 的 54 ms STW 停顿只落在极少数帧上（体现为 max 41–43 ms），**没有抬升 p99**；
- 期望中的"51.5 ms vs 0.05 ms"优势无法直接翻译成"帧更稳"——ZGC 把停顿换成了屏障与并发线程成本，这部分正落在 p50 里；
- 本负载每帧 JS 工作约 10 ms、活集约 300 MB，**都不能代表真实游戏**（真实帧更短、活集/分配率因游戏而异），所以这张表只说明"不能想当然"，不构成"ZGC 不适合游戏"的结论。下一步应在目标游戏上测 p99/max。

### 4.4 对象尺寸（v2 精确值）

用字段布局公式（`Unsafe.objectFieldOffset` + 引用宽度）计算，`SizeProbe` 见 [`docs/zgc-eval/SizeProbe.java`](zgc-eval/SizeProbe.java)：

| 类型 | G1（压缩 oop） | ZGC（无压缩 oop） | 差 |
| :--- | :--- | :--- | :--- |
| `JSObject` | **152 B**（8 对齐） | **216 B** | **+64 B（+42.1%）** |
| `JSArray` | **176 B** | **256 B** | +80 B（+45.5%） |

字段构成（`JSObject`）：16 个引用 + 9 个 long + 1 个 boolean。其中 **8 个 long + 8 个 Object 内联槽 = 96 B（G1）/ 128 B（ZGC），占对象 63% / 59%**——这是空对象也省不掉的主体成本；`Overflow*`、`prototype`、`protoSwitchPoint`、`instanceInitShape` 才是可变部分。

**sidecar 方案定量（修正 v1 的"正好抵消"）**：
- 搬走 5 个稀有引用字段（`overflowDoubleMask`、`overflowPrim`、`overflowObj`、`protoSwitchPoint`、`instanceInitShape`），若复用 `overflowObj` 槽位作 sidecar 指针：净少 **4 个引用** = G1 −16 B / ZGC −32 B；
- 即只能抵消 ZGC 放大（64 B）的 **约 50%**；对象变成 G1 136 B / ZGC 184 B；
- 且 3 个 `overflow*` 字段对 **>8 属性对象**是热字段，搬进 sidecar 会让这类对象多一次间接访问——必须先统计属性数分布（下一步，见 §5.2）；
- 更大的杠杆是 **内联槽数量**（8→4 可再省 G1 32 B / ZGC 48 B），但会触碰 [`JSShape.java`](../src/main/java/hope/magic/js/runtime/JSShape.java) 注释里的"红线 2：前 8 槽连续分配"约束，属于 Shape/IC 联动改造，不建议先动。

### 4.5 "虚拟内存"核查（v2 修正）

| 场景 | Page Faults/sec | Pages Input/sec（硬缺页=真换页） | 可用物理内存 |
| :--- | :--- | :--- | :--- |
| ZGC 4G 无预触 | 2.7k → 11.4k → 45.3k | **3 / 0 / 61（≈0）** | ~10.7 GB |
| ZGC 4G + 预触 | 10.1k / 6.5k / 6.9k | 0 / 0 / 0 | ~10.3 GB |

- **不是 swap**：硬缺页 ≈ 0、物理内存富余 10 GB+；无预触时慢在"首次触碰零页 + 内核清零"（软缺页），预触后消失（小活集 +40%→+12%）；
- **但大活集 + 预触仍有 +43%**：那是 §4.2 的真实成本，与虚拟内存无关；
- **虚拟地址保留**：约 16×Xmx + JVM 基线（1G→23.2 GB、4G→74.7 GB、G1 4G→10.4 GB），来自 JEP 439 所述 **over-reserving virtual memory**（对抗地址空间碎片），**不是多视图映射**（分代 ZGC 已无 multi-mapping）、**不是** `ZVirtualToPhysicalRatio`（该 flag 在 JDK 21/25 不存在，已核实）；
- **Windows 口径**：任务管理器默认不显示 reserve；74.7 GB 属 Process Explorer `Virtual Size`/NMT `reserved` 口径。真正占 Windows Commit Charge 的是 `-Xms` + `AlwaysPreTouch` 提交的堆；**禁用页面文件的机器**上，大 `-Xmx`+预触可能撞系统 commit 上限（风险项）。

### 4.6 版本与参数核实（v2）

| 事项 | 结论（已实测） |
| :--- | :--- |
| JDK 21 的 `ZGenerational` | **product flag，无需 `-XX:+UnlockExperimentalVMOptions`**（JBR 21.0.9 直接可用；`PrintFlagsFinal` 显示 `{product}`） |
| JDK 23 | 分代默认（JEP 474）；显式传 `+ZGenerational` 亦可 |
| JDK 24+ | 非分代已移除（JEP 490）；**传 `ZGenerational` 会被忽略并告警**（JDK 25 实测：`Ignoring option ZGenerational; support was removed in 24.0`） |
| `UseStringDeduplication` + ZGC | **支持**（JDK 18 起，release note JDK-8273362；JDK 21/25 实测 `String Deduplication is enabled`）。但会占用并发 CPU，对低延迟档性价比不高，建议关 |
| G1 类卸载 | `ClassUnloadingWithConcurrentMark=true`（默认），G1 在**并发标记 Remark 阶段**卸载类；ZGC 的优势是"卸载/元空间清理也并发、不进 STW"，不是"G1 只能 Full GC 卸载"（v1 说法已修正） |
| `-XX:-ZUncommit` 与 `-Xms==-Xmx` | 冗余（ZGC 在 min=max 时隐式禁止 uncommit）；保留无害 |
| Shenandoah 分代 | 本 JBR 25 可运行（`-XX:+UseShenandoahGC -XX:+UnlockExperimentalVMOptions -XX:ShenandoahGCMode=generational`），保留压缩 oop；Windows 上属实验路径，生产慎用 |

---

## 5. 落地建议（v2）

### L1 运行层

- **默认仍用 G1**。收紧 G1 目标（16 ms）在本负载下既没降低 54 ms 停顿、也没换来吞吐（说明该停顿是年轻代疏散/晋升的固有成本，不是靠目标值能压的）。
- **ZGC opt-in 的启用条件**改成：在**真实游戏负载**上实测到 "帧 p99 或 max 明显改善"且可接受吞吐损失；本报告的合成负载**未观察到帧 p99 改善**，不能作为启用依据。
- 参数模板（版本感知）：

```text
-XX:+UseZGC
-Xms<h> -Xmx<h>
-XX:+AlwaysPreTouch                    # 关键：消除运行期软缺页/清零尖峰
-XX:+DisableExplicitGC
-XX:SoftMaxHeapSize=<h*3/4>            # 提前触发，降低 allocation stall 风险
-XX:ZAllocationSpikeTolerance=4        # JS 突发分配更宽容（默认 2）
# JDK 21–22：-XX:+ZGenerational         # 21 无需 UnlockExperimentalVMOptions
# JDK 23：默认分代（显式传亦可）；JDK 24+：该参数已移除，勿传
# 不要带：MaxGCPauseMillis / G1MixedGCLiveThresholdPercent / G1HeapWastePercent（G1 专属）
# 可选关闭：UseStringDeduplication（ZGC 支持，但额外占并发 CPU）
```

- 启动器注意：配套 `mod-tools` 的 `JvmArgs` 已按"GC 互斥"丢弃 G1 调参（方向正确），但仍会注入 `UseStringDeduplication`；建议为 ZGC 单独配档。**面向 ART 的路径不能使用 ZGC**。

### L2 引擎层（按证据强度）

1. **对象足迹**：先统计目标负载的"对象属性数分布 + 5 个稀有字段非空率"（可在 `JSObject` 构造/`JSShape` 迁移处加临时探针，或用 JFR 分配采样 + 抽样 dump，测完回滚），再决定 sidecar 搬哪几个、是否换内联槽数；净收益上限约 −32 B/对象（ZGC），约抵消放大的一半。
2. **全局根审计**：优先处理 `SymbolTable`（无界增长），确认 `MagicBridge` 有界，`BuiltinProtector` 仅确认归属域。
3. **暂缓**：IC epoch 惰性重链（前提被证伪）、Shape 注册去锁（无竞争证据）。如要做，先埋计数器量化。

### L3 自研堆

不建议；只有脱离 JVM（native-image / ART / 自研 VM）时才按 region + 彩色指针 + barrier 设计。

**判定阈值（v2，保守）**：

| 场景 | 建议 |
| :--- | :--- |
| 堆 ≤ 2 GB 且活集 < 300 MB | 不开 ZGC（G1 停顿 2–3 ms，ZGC 净亏吞吐与内存） |
| 堆 ≥ 8 GB 或活集 ≥ 1–2 GB | **先做真实负载 A/B**（帧 p99/max + 吞吐）；本报告 4 GB/300 MB 活集下 ZGC 帧时延无优势、大活集吞吐 −43%，不足以支持直接切换 |
| 明确证据表明 G1 停顿毛刺是玩家可感知卡顿主因 | 再考虑 ZGC（此时值得为 max/p99 付费） |

---

## 6. 评审意见处置表

| # | 评审意见 | 处置 | 证据/说明 |
| :--- | :--- | :--- | :--- |
| 1 | "+40%→+10%" 只对小活集成立；大活集+预触仍 +44% | **采纳** | §4.2 两组表格分开；大活集 +43%（n=4 vs 4） |
| 2 | 预触对 G1 也有效，不是 ZGC 专属补救 | **采纳** | G1 1947→1499（1G→4G 预触对照） |
| 3 | G1 对照不公平：没测收紧目标、没测帧时间、漏 Shenandoah | **采纳** | 新增 G1(16 ms)、Shenandoah(分代)、800 帧 p50/p95/p99/max（§4.3） |
| 4 | 对象瘦身"正好抵消"说过头；sidecar 自身要指针；overflow 字段对 >8 属性对象是热的；应统计属性分布 | **采纳** | 精确尺寸 152/216；净省 = 4 引用 = −32 B(ZGC)，≈放大的一半；属性分布列为下一步 |
| 5 | IC 惰性重链代价被低估（SwitchPoint 零成本 vs epoch 读） | **采纳，且更强** | 核查发现 `invalidateAll/invalidateClass` **无生产调用者**（仅测试），前提不成立（§3.1） |
| 6 | "G1 只能在 Full GC 卸载类"过时 | **采纳** | `ClassUnloadingWithConcurrentMark=true`（默认）；G1 在 Remark 阶段卸载（§4.6） |
| 7 | "UseStringDeduplication 是 G1 专属"不对（JDK 18 起 ZGC 支持） | **采纳** | JDK 21/25 实测 `String Deduplication is enabled`；JDK-8273362（§4.6） |
| 8 | "16×Xmx 来自多视图映射"存疑；更像 ZVirtualToPhysicalRatio | **部分采纳** | 多视图映射**确实错**（分代 ZGC 已删除，JEP 439）；但 `ZVirtualToPhysicalRatio` 在 JDK 21/25 中**不存在**（实测无此 flag），正确原因是 JEP 439 的 "over-reserving virtual memory"（§2/§4.5） |
| 9 | 摘要没写 JDK 版本/是否分代 | **不成立（v1 已写）** | v1 头部与 §5 均写明 JBR 25 + 分代；v2 进一步加版本表（§4.6） |
| 10 | "153 B→202 B 不是单一对象大小（8 对齐）" | **部分成立** | v1 用的是堆差值均摊值（非精确）；v2 用字段布局公式得 **152 B/216 B**（均 8 对齐）；`UseCompressedClassPointers` 在 ZGC 下确实为 true（实测），但尺寸结论不变 |
| 11 | 帧时间 p99 缺失 | **采纳** | §4.3：ZGC p99 与 G1 持平、p50 +25%；ZGC 帧优势在本负载**未出现** |
| 12 | Windows 指标口径（Commit vs Virtual Size） | **采纳** | §4.5 修正：任务管理器不显示 reserve；74.7 GB 是 Virtual Size/NMT 口径 |
| 13 | L2 第 1/3 条本就不依赖 ZGC，不必套"参考 ZGC" | **采纳** | §3.2/§5.2 改为按证据立项，去掉"ZGC 灵感"包装 |
| 14 | 应补 Shenandoah 对照组 | **采纳** | 分代 Shenandoah：小活集吞吐 ≈G1、大活集 +28%、STW 0.30 ms；帧 p99 25 ms（比 G1 差） |

---

## 7. 风险与未验证项

- 合成长度有限：churn 负载分配率约 1–2 GB/s（远超真实游戏），帧负载每帧 10 ms（高于真实帧），结论只能用于"排除想当然"，不能替代目标负载 A/B；
- 单线程、单 `JSContext`；多线程/多 context 下的屏障与并发 GC 争用未测；
- 仅 Windows x64 + JBR 25（+JBR 21 参数验证）；Linux 上 ZGC 通常更优，需在目标平台复测；
- 样本 2–8 次，`Date.now()` 1 ms 精度，帧 p99 只有 8 个样本点；桌面噪声存在；
- Shenandoah 分代在 Windows 上属实验路径；
- ZGC 内存 +42%/对象，小内存设备与 ART/Android 不可行；
- `SymbolTable` 等全局根滞留与 GC 选型无关，需单独治理；
- 未验证：长时间（>1 h）类卸载/元空间稳定性、`-XX:+VerifyBeforeGC` 类诊断参数组合、真实游戏 JS 负载。

---

## 8. 附录：复现

```bash
./gradlew cliJar

# 1) ZGC 下全量测试（359 tests，含 ClassValueUnloadTest；GC 日志可证明 worker 用的是 ZGC）
JAVA_TOOL_OPTIONS="-XX:+UseZGC -Xlog:gc:file=zgc-test.log" ./gradlew test --rerun-tasks --no-daemon --offline

# 2) 1G 堆矩阵：G1 默认/调参/紧目标、ZGC、Parallel、Shenandoah(分代)
bash docs/zgc-eval/run-matrix.sh

# 3) 4G+预触：大活集吞吐/停顿 + 800 帧帧时间分布
bash docs/zgc-eval/run-frames.sh

# 4) 精确对象尺寸（G1 / ZGC / Shenandoah 均保留压缩 oop 时同 G1）
java -Xms1g -Xmx1g -XX:+UseG1GC -cp build/libs/magic-js-1.0.0-all.jar docs/zgc-eval/SizeProbe.java
java -Xms1g -Xmx1g -XX:+UseZGC  -cp build/libs/magic-js-1.0.0-all.jar docs/zgc-eval/SizeProbe.java
```

证据日志：[`docs/zgc-eval/logs/`](zgc-eval/logs/)（ZGC 下全量测试 GC 日志、G1 54 ms 停顿、Shenandoah 0.30 ms 停顿、ZGC 0.052 ms 暂停、帧时间输出）。外部依据：[JEP 439: Generational ZGC](https://openjdk.org/jeps/439)、[JEP 490: ZGC Remove Non-Generational Mode](https://openjdk.org/jeps/490)、[JDK-8273362: ZGC Supports String Deduplication](https://bugs.openjdk.org/browse/JDK-8273362)。
