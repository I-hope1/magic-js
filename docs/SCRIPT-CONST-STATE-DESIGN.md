# `ScriptConstState` 脚本全局常量特化与单向慢路径退回边界说明

> 对象：`magic-js@b391af5b`（引入于 `c2986eb8`、`57897967`）
> 相关代码：[`ConstantFolder.java`](../src/main/java/hope/magic/js/compiler/ConstantFolder.java)、[`JSCompiler.java`](../src/main/java/hope/magic/js/compiler/JSCompiler.java)、[`JSContext.java`](../src/main/java/hope/magic/js/runtime/JSContext.java)、[`JSLinker.java`](../src/main/java/hope/magic/js/runtime/JSLinker.java)、[`ChainedCallSite.java`](../src/main/java/hope/magic/js/runtime/ChainedCallSite.java)、[`JSObject.java`](../src/main/java/hope/magic/js/runtime/JSObject.java)

---

## 1. 机制概览：`call*` vs `call*Fast` 双变体设计

为了在不给热路径调用点增加运行期全局守卫（免除每跳额外 `SwitchPoint.guardWithTest` 与调用链深度膨胀）的前提下利用脚本顶层常量折叠，`magic-js` 采取**编译期双变体 + 链接期一次性注册**架构：

1. **顶层常量前缀分析**：[`ConstantFolder.analyzeScriptGlobalConstants`](../src/main/java/hope/magic/js/compiler/ConstantFolder.java#L620-L662) 仅在脚本不含 `eval` / `with` / 不安全动态语句、且顶层前缀只包含纯 `Number`/`Boolean` 常量初始化和函数/安全声明时，收集全局常量映射 `values` 与末尾初始化索引 `lastInitStmtIndex`。
2. **脚本状态单例**：[`JSCompiler`](../src/main/java/hope/magic/js/compiler/JSCompiler.java#L269-L489) 为脚本生成静态字段 `__CONST_STATE__`（[`JSContext.ScriptConstState`](../src/main/java/hope/magic/js/runtime/JSContext.java#L71-L144)），并在脚本体入口插入 `cx.onScriptBegin(__CONST_STATE__)`、在 `lastInitStmtIndex` 之后插入 `cx.armScriptConstants(__CONST_STATE__)`。
3. **函数双路径生成**：对 AST 中成功替换了被监视全局常量的函数（[`ConstantFolder.substituteGlobalConstsInFunc`](../src/main/java/hope/magic/js/compiler/ConstantFolder.java#L859-L872) 返回非空 `fastBody`），[`JSCompiler`](../src/main/java/hope/magic/js/compiler/JSCompiler.java#L5637-L5672) 同时生成：
   - **常规慢路径 `call*` / `call*Double`**：保留运行期全局变量槽位查找与动态语义；
   - **常量折叠快路径 `call*Fast` / `call*DoubleFast`**：将已监视顶层全局变量内联折叠为字面量常量（无全局读取、无热路径全局守卫），并在函数类上重写 `getScriptConstState()` 返回所属脚本的 `__CONST_STATE__`。
4. **链接期分发（Zero-Guard on Fast Path）**：[`JSLinker.getDirectFuncMH`](../src/main/java/hope/magic/js/runtime/JSLinker.java#L2029-L2060) 与 [`getDirectFuncDoubleMH`](../src/main/java/hope/magic/js/runtime/JSLinker.java#L2062-L2095) 在链接原型/方法调用站点时调用 [`ScriptConstState.tryRegisterSite(site, cx)`](../src/main/java/hope/magic/js/runtime/JSContext.java#L87-L119)。仅当返回值 `csEpoch >= 0` 时，站点绑定 `*Fast` 句柄并将自身弱引用登记到 `state.sites`。

---

## 2. 触发失效的所有路径

只要发生以下任一破坏全局常量不可变性或上下文隔离前提的事件，就会调用 [`ScriptConstState.invalidate()`](../src/main/java/hope/magic/js/runtime/JSContext.java#L121-L143)：

| 触发源 | 代码位置 | 行为 |
| :--- | :--- | :--- |
| 全局变量写/重定义 | [`JSContext.set`](../src/main/java/hope/magic/js/runtime/JSContext.java#L4763-L4776)、[`setSlot`](../src/main/java/hope/magic/js/runtime/JSContext.java#L4835-L4843) | 将 `globalSlotMutable[slot] = true`，触发 [`invalidateWatchedSlot(slot)`](../src/main/java/hope/magic/js/runtime/JSContext.java#L263-L289) |
| `globalThis` `Object.defineProperty` / 访问器定义 | [`JSContext.definePropertyCore`](../src/main/java/hope/magic/js/runtime/JSContext.java#L1589-L1601)、[`JSObject.defineAccessor`](../src/main/java/hope/magic/js/runtime/JSObject.java#L659-L668) | 置位 `globalSlotMutable[gSlot] = true` 并失效当前或全局活跃 `ScriptConstState` |
| 创建 `Proxy` / `Proxy.revocable` | [`ProxyConstructor`](../src/main/java/hope/magic/js/runtime/JSContext.java#L3271-L3306) | 调用 [`onDynamicAccessorOrProxy()`](../src/main/java/hope/magic/js/runtime/JSContext.java#L231-L250) 使该上下文所有已监视常量集整体失效；缺失当前上下文时回落全局清空 |
| 跨 `JSContext` 复用同一已编译脚本类 | [`onScriptBegin`](../src/main/java/hope/magic/js/runtime/JSContext.java#L186-L200)、[`tryRegisterSite`](../src/main/java/hope/magic/js/runtime/JSContext.java#L98-L107) | 检测到 `state.ownerCx != cx` 时立即置 `invalidated = true`；多 `JSContext` 共存且 `cx == null` 时拒绝注册 `*Fast` |
| 脚本顶层常量初始化尚未完成 / 初始化前已被标记为可变 | [`onScriptBegin`](../src/main/java/hope/magic/js/runtime/JSContext.java#L195)、[`armScriptConstants`](../src/main/java/hope/magic/js/runtime/JSContext.java#L202-L217) | 在 `lastInitStmtIndex` 执行前 `valid = false`；若任一 `watchedSlots` 早已 `isSlotMutable(slot)` 则直接失效 |

失效执行动作本身是单次批量的：原子自增 `epoch`、置 `invalidated = true` 与 `valid = false`、清空并遍历 `state.sites`，逐个调用 [`ChainedCallSite.invalidateFromProto()`](../src/main/java/hope/magic/js/runtime/ChainedCallSite.java#L401-L414)（重设未超 `MAX_RELINKS` 阈值的站点），再通过一次 `MutableCallSite.syncAll(...)` 同步退回 fallback 准备重链（避免逐个 `syncAll` 引发去优化风暴）。

---

## 3. 性能悬崖：为什么失效后会永久退回慢路径

当前设计明确做了一个**单向锁存**权衡——一旦全局常量假设被打破，性能不会仅仅临时去优化再重新优化回峰值，而是**永久冻结在非折叠版本**：

1. **锁存不可逆（Sticky Invalidation）**  
   `__CONST_STATE__` 挂在脚本类的 `static final` 字段上。`invalidate()` 将 `invalidated` 设为 `true` 后，[`onScriptBegin`](../src/main/java/hope/magic/js/runtime/JSContext.java#L187)、[`armScriptConstants`](../src/main/java/hope/magic/js/runtime/JSContext.java#L203) 与 [`tryRegisterSite`](../src/main/java/hope/magic/js/runtime/JSContext.java#L88) 都会在入口处永久短路返回，**即使外部代码之后不再修改该全局常量或把值改回原样，同一已编译脚本类的 `state.valid` 也永不恢复**；同时对应全局槽位上的 `globalSlotMutable[slot]` 亦永久为 `true`。
2. **重链接全部落入 `call*` / `call*Double`**  
   所有此前绑定了 `*Fast` 的调用点经 `syncAll` 退回 fallback 并再次热点执行时，`cs.tryRegisterSite(...)` 恒返回 `-1`。[`getDirectFuncMH`](../src/main/java/hope/magic/js/runtime/JSLinker.java#L2029-L2060) / [`getDirectFuncDoubleMH`](../src/main/java/hope/magic/js/runtime/JSLinker.java#L2062-L2095) 因此以 `useFastConstVariant = false` 链接到常规 `call*` / `call*Double` 变体，重新承担全部全局槽读取与分支判定开销。
3. **整脚本粒度“连坐”（Script-Wide Blast Radius）**  
   同一个脚本内所有包含顶层常量引用的函数共用唯一一个 `__CONST_STATE__`。只要脚本内**任意 1 个**被纳入 `watchedSlots` 的顶层常量在运行期被外部脚本、`eval` 或 `globalThis` 访问器修改，或者同上下文实例化过 `Proxy` / `Reflect` 等动态代理，**整份脚本中所有函数在全部调用点上的 `*Fast` 特化都会一并失效**（即使另一函数只使用了未曾改动的其它常量）。
4. **消耗调用点的 `relinkCount` 预算**  
   `invalidateFromProto()` 每次触发都会递增站点的 `relinkCount`；如果同一站点在此前后还经历了多次原型链失效，累计超过 [`ChainedCallSite.MAX_RELINKS`](../src/main/java/hope/magic/js/runtime/ChainedCallSite.java#L403) 将直接退化为 Megamorphic 查表路径。

---

## 4. 使用与演进建议

- **适用场景**：独立命令行脚本、基准测试、`const` / 未再赋值的模块化静态配置。这些场景中顶层数值/布尔常量只初始化一次，可稳定跑在 0 守卫 `*Fast`。
- **风险场景**：
  - 交互式 REPL / 长驻脚本上下文中，后续动态重写先期定义的全局常量；
  - 将同一编译后 `JSScript` / 函数对象跨多个 `JSContext` 复用；
  - 上下文中启用全局 `Proxy` 或对 `globalThis` 定义访问器。
- **未来若需消除悬崖（当前未立项）**：最直接的路径是在全局槽位重定义时按槽位而非整脚本失效，或针对已重写的常量生成基于 `SwitchPoint` 的第二代去折叠版本（代价是会重新引入 `guardWithTest` / IC 复杂度，仅当真实业务出现运行期偶发改写且要求回升性能时再评估）。
