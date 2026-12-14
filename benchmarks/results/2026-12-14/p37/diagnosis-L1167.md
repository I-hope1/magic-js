# P37 诊断：DB 最热循环 `@L1167` 全链路（Milestone B 目标）

## 1. 源码定位（benchmarks/steady/db_curve.js）

| 行 | 内容 | 归属 |
|---|---|---|
| L1114 / L1120 | `for (var i = 0; i < v.constraints.size(); i++)` ×2 | `Planner.removePropagateFrom`（P36 已特化变量） |
| L1134 | `for (var i = 0; i < cc.size(); i++)` | `Planner.addConstraintsConsumingTo` |
| **L1167** | `for (var i = 0; i < this.size(); i++)` | **`Plan.prototype.execute`** |
| L1158 | `Plan.prototype.size = function () { return this.v.size(); }` | 访问器（2 级） |
| L1162 | `Plan.prototype.constraintAt = function (index) { return this.v.at(index); }` | 访问器（2 级） |
| L457 | `OrderedCollection.prototype.at = function (index) { return this.elms[index]; }` | 访问器（1 级） |
| L461 | `OrderedCollection.prototype.size = function () { return this.elms.length; }` | 访问器（1 级） |

## 2. 调用次数（FUNC_FEEDBACK，12000 次 bench 迭代）

| 函数 | 入口调用次数 | 备注 |
|---|---:|---|
| `Plan.prototype.execute` (@L1166) | **1,680,000** | 每次 avg **86.9** 次循环迭代（145,920,000/1.68M） |
| `Plan.prototype.size` | 147,600,000 | 每条迭代 1 次 |
| `Plan.prototype.constraintAt` | 145,920,000 | 每条迭代 1 次 |
| `OrderedCollection.prototype.size` | **216,324,000** | Plan.size 转发 + 其它调用方 |
| `OrderedCollection.prototype.at` | 178,944,000 | |
| `BinaryConstraint.prototype.output` | 164,604,000 | |
| `EqualityConstraint.prototype.execute` | 122,400,000 | |
| `addConstraintsConsumingTo` | 12,180,000 | 其循环 L1134 共 20,748,000 次迭代 → 1.7/次 |
| `OrderedCollection.prototype.add` | 28,116,000 | |
| `OrderedCollection.prototype.removeFirst` | 14,652,000 | |

即 `@L1167` 是"**中等调用次数 × 每次约 87 次迭代**"，入口特化可用（1.68M 次调用足够达到阈值），
且单次迭代成本约 **74.7ns**（DB 稳态 10.9s / 145.92M 次迭代）。

## 3. `Plan.prototype.execute` 生成字节码（MagicJSFunction_103.call0）

```
 9: dconst_0; dstore 4              // i = 0.0 (double slot)
17: dconst_0; dstore 4
20: goto 47
23: aload_2                        // this
24: dload 4                        // i
26: invokedynamic invoke:(Object,D)Object     // this.constraintAt(i)   [站1]
31: astore 6                       // c
33: aload 6
35: invokedynamic invoke:(Object)Object        // c.execute()             [站2]
41: dload 4; dconst_1; dadd; dstore 4         // i++
47: dload 4
49: aload_2
50: invokedynamic invokeDouble:(Object)D       // this.size()             [站3]
55: dcmpg; 56: iflt 23
```

## 4. 访问器链字节码（每个都只有 1~2 个 indy）

- `MagicJSFunction_101`（Plan.size）：`getProp(this,"v")` + `invoke:(Object)Object`（v.size()）
- `MagicJSFunction_102`（Plan.constraintAt）：`getProp(this,"v")` + `invoke:(Object,Object)Object`（v.at(index)）
- `MagicJSFunction_50`（OC.size）：`getProp(this,"elms")` + `getProp(elms,"length")`（length 是通用 getProp）
- `MagicJSFunction_49`（OC.at）：`getProp(this,"elms")` + `JSIndexOps.getIndex(elms,index)`

**单条循环迭代 = 10 个 invokedynamic 派发 + 1 次 boxDouble + 1 次 JSIndexOps.getIndex + 1 次 unbox**：
execute 3 个（constraintAt/execute/size）+ Plan.constraintAt 2 个 + OC.at 1 个 + Plan.size 2 个 + OC.size 2 个。

## 5. 站点反馈（P37 owner 归属后，DB 全量 435 key 中与本链相关）

```
invoke|size|MagicJSFunction_103:(Object)D     recv=obj:150/pc1  args=()  ret=D      ← execute.this.size(), Plan shape=150/pc1(v)
invoke|constraintAt|MagicJSFunction_103:(Object,D)Object  recv=obj:150/pc1 args=(D) ret=O:pc3
invoke|execute|MagicJSFunction_103:(Object)Object  recv=obj:140/pc4 / obj:148/pc3 / obj:157/pc6  ← c.execute() 至少 3 种约束 shape
invoke|size|MagicJSFunction_101:(Object)Object    recv=obj:129/pc1  ret=D          ← Plan.size → OC shape=129/pc1(elms)
invoke|at|MagicJSFunction_102:(Object,Object)Object  recv=obj:129/pc1  args=(D)    ← 装箱后的 index 以 Object 传递
getProp|v|MagicJSFunction_101/102  recv=obj:150/pc1  val=O:pc1
getProp|elms|MagicJSFunction_49/50 recv=obj:129/pc1  val=O:pc0
getProp|length|MagicJSFunction_50  recv=obj:0/pc0   val=D                          ← JSArray shape=0，length 以 D 返回
```

注意：fallback 计数都 ≤6（本文件最大 6），说明**这些站点在热稳态期没有反复 fallback**——
即站点反馈的 count 是"冷解析次数"，只能当**形状/类型/多态图谱**用，不能当热度用；热度必须用
loop/func 计数器（见第 2 节）。

## 6. Milestone B 设计（fused accessor inlining，草案）

在 IC 站点上用"编译期注册的平凡访问器描述 + 运行期守卫展开"把两级调用链压平：

1. 编译期：`JSCompiler` 对以下函数体登记 `AccessorDesc`（生成类名 → 描述）：
   - `return this.P;` → GET_PROP(P)
   - `return this.P.length;` → GET_PROP_LEN(P)
   - `return this.P[idx];` → GET_PROP_INDEX(P, arg0)
   - `return this.P.M(args);` → CHAIN_CALL(P, M, argc)
2. 运行期（`-Dmagic.js.fuse.accessors=true`）：invoke fallback 安装目标时，若目标函数有描述：
   - CHAIN_CALL 用**实际接收者**在 fallback 时刻解析出嵌套目标（拿 v 的真实对象、取其 `M` 方法、再查其描述），
     组合成 fused MethodHandle；
   - 安装时走已有的 `installProtoSiteGuard(watchedProtos, epochs, test, fastTarget)`，原型方法被改写会自动失效回退；
   - fast path 内部**每迭代**只做：`recv.shape.id == 150`（站点守卫已做）+ `v.shape.id == 129` + `elms instanceof JSArray`
     两个 int/class 比较 + 槽位读，然后 `(double) arr.length()` 或 `arr.elements[i]`（含 i 越界/非整数检查），
     任何一项失败 → 走原通用派发（语义 100% 等价）。
3. 预期收益：`this.size()` 站点从 2 次派发 + length getProp + unbox → 1 次守卫+槽位读；
   `this.constraintAt(i)` 站点从 2 次派发 + boxDouble + getIndex → 1 次守卫+槽位读+数组读。
   每迭代省约 6~7 次派发 + 1 次装箱，按 74.7ns/迭代、派发 ~2-3ns 估算，**DB 有 15%~25% 下探空间**
   （8.5x → 6.5~7.3x，可越过 ≤8x 线）。
4. 触发/失效策略（按用户要求）：热点阈值（如 execute 调用 >1000 或循环迭代 >100k）后安装一次；
   `SwitchPoint`/proto epoch 失效即永久回退通用路径，不做二次特化，避免 Test262 震荡。
5. 验收：语义差分（新旧路径输出一致，含 getter/原型改写/稀疏数组/hole 用例）+ 全量单测 +
   全量 Test262（默认配置 + 开启 fuse 的配置各跑一次）Hard Regressed = 0；DB/richards/splay 交错 A/B ≥5 reps。

## 7. 风险点

- 展开必须精确复刻：原型链 getter、`elms` 被替换/改 shape、稀疏数组 hole、负/非整数/越界 index、
  `length` 被改写（array length 是特殊属性）、接收者为 Proxy。任一守卫失败即回退。
- 站点失效路径必须与现有 `installProtoSiteGuard`/`onStructuralOrPropertyChange` 打通（已确认存在该机制）。
