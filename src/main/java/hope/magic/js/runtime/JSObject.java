package hope.magic.js.runtime;

import hope.magic.runtime.BootStableHolder;
import hope.magic.runtime.LinkerHelper;
import hope.magic.runtime.Magic;
import jdk.internal.misc.Unsafe;

import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.lang.ref.WeakReference;
import java.util.*;

@SuppressWarnings("removal")
public class JSObject {
	public static final int IN_OBJECT_FIELD_COUNT     = 8;
	/**
	 * In-Object 双精度槽位（prim 银行）数量：4。
	 * <p>
	 * 与 obj 银行（8 个引用槽，各 4B）不同，double 槽每个占 8B；实测（splay/deltablue/richards）
	 * 绝大多数对象根本没有 double 属性槽，offset ≥ 4 的 double 属性极罕见，因此把 prim 银行从 8 收到 4
	 * 可让每个 JSObject 少 32B（约 -20%），offset ≥ 4 的 double 槽改走既有的 overflow 数组（语义不变）。
	 */
	public static final int IN_OBJECT_PRIM_COUNT      = 4;
	public static final int IN_OBJECT_SLOTS           = IN_OBJECT_FIELD_COUNT;
	public static final int OVERFLOW_INITIAL_CAPACITY = 4;

	private static final Unsafe UNSAFE = Unsafe.getUnsafe();

	static {
		if (IN_OBJECT_FIELD_COUNT <= 0 || (IN_OBJECT_FIELD_COUNT & (IN_OBJECT_FIELD_COUNT - 1)) != 0) {
			throw new AssertionError("IN_OBJECT_FIELD_COUNT must be a positive power of 2: " + IN_OBJECT_FIELD_COUNT);
		}
		if (IN_OBJECT_PRIM_COUNT <= 0 || (IN_OBJECT_PRIM_COUNT & (IN_OBJECT_PRIM_COUNT - 1)) != 0 || IN_OBJECT_PRIM_COUNT > IN_OBJECT_FIELD_COUNT) {
			throw new AssertionError("IN_OBJECT_PRIM_COUNT must be a positive power of 2 <= IN_OBJECT_FIELD_COUNT: " + IN_OBJECT_PRIM_COUNT);
		}
		try {
			if (!Magic.isInstalled()) Magic.install();
			for (int i = 0; i < IN_OBJECT_PRIM_COUNT; i++) {
				BootStableHolder.JS_PRIM_OFFSETS[i] = LinkerHelper.getFieldOffset(JSObject.class, "prim" + i);
			}
			for (int i = 0; i < IN_OBJECT_FIELD_COUNT; i++) {
				BootStableHolder.JS_OBJ_OFFSETS[i] = LinkerHelper.getFieldOffset(JSObject.class, "obj" + i);
			}
		} catch (Throwable t) {
			throw new ExceptionInInitializerError(t);
		}
	}

	//region 线性槽位寻址（Layout / slot 偏移）
	/**
	 * 线性偏移寻址：已知槽位下标 {@code idx} 时直接用 {@code BASE + (idx << SHIFT)} 计算内存地址，
	 * 取代 {@code OFFSETS[idx]} 二次查表（省一次 @Stable 数组加载 + 边界检查）。
	 * HotSpot 对同类型字段按声明顺序连续布局，初始化时严格校验；一旦某天布局不连续，自动回退到查表，
	 * 因此不具备任何 JVM 版本/平台假设风险。
	 */
	private static final long    PRIM_SLOT_BASE;
	private static final int     PRIM_SLOT_SHIFT;
	private static final boolean LINEAR_PRIM_SLOTS;
	private static final long    OBJ_SLOT_BASE;
	private static final int     OBJ_SLOT_SHIFT;
	private static final boolean LINEAR_OBJ_SLOTS;

	static {
		long base  = BootStableHolder.JS_PRIM_OFFSETS[0];
		int  shift = (int) (BootStableHolder.JS_PRIM_OFFSETS[1] - base);
		boolean linear = shift > 0 && Integer.bitCount(shift) == 1;
		for (int i = 0; linear && i < IN_OBJECT_PRIM_COUNT; i++) {
			linear = BootStableHolder.JS_PRIM_OFFSETS[i] == base + ((long) i << Integer.numberOfTrailingZeros(shift));
		}
		PRIM_SLOT_BASE = base;
		PRIM_SLOT_SHIFT = Integer.numberOfTrailingZeros(shift);
		LINEAR_PRIM_SLOTS = linear;

		base = BootStableHolder.JS_OBJ_OFFSETS[0];
		shift = (int) (BootStableHolder.JS_OBJ_OFFSETS[1] - base);
		linear = shift > 0 && Integer.bitCount(shift) == 1;
		for (int i = 0; linear && i < IN_OBJECT_FIELD_COUNT; i++) {
			linear = BootStableHolder.JS_OBJ_OFFSETS[i] == base + ((long) i << Integer.numberOfTrailingZeros(shift));
		}
		OBJ_SLOT_BASE = base;
		OBJ_SLOT_SHIFT = Integer.numberOfTrailingZeros(shift);
		LINEAR_OBJ_SLOTS = linear;
	}

	/** prim 银行第 offset 个 double 槽的真实字段偏移（线性优先，异常布局回退查表）。 */
	public static long primSlotOffset(int offset) {
		return LINEAR_PRIM_SLOTS ? PRIM_SLOT_BASE + ((long) offset << PRIM_SLOT_SHIFT) : BootStableHolder.JS_PRIM_OFFSETS[offset];
	}

	/** obj 银行第 offset 个引用槽的真实字段偏移（线性优先，异常布局回退查表）。 */
	public static long objSlotOffset(int offset) {
		return LINEAR_OBJ_SLOTS ? OBJ_SLOT_BASE + ((long) offset << OBJ_SLOT_SHIFT) : BootStableHolder.JS_OBJ_OFFSETS[offset];
	}
	//endregion

	//region 初始化
	/**
	 * 内部未命中哨兵（Sentinel），专用于在 get/getOwn 读取流程中区分“属性不存在（需回溯原型链）”与“属性存在但其值为 undefined/null”。
	 * 注意：本哨兵仅用作方法调用返回值，绝不在任何字段/槽位中持久化存储。
	 */
	public static final Object NOT_FOUND = new Object() {
		@Override
		public String toString() {
			return "<not-found>";
		}
	};

	/** P40：shape.id 的冗余缓存（shape 迁移时经 setShape 同步），
	 *  用于把 shape 守卫从"物化 64-bit shape oop 常量比较"降为 int 比较（ZGC 下不增加对象尺寸）。 */
	public int       shapeId = JSShape.ROOT.id;
	public JSShape   shape = JSShape.ROOT;
	public JSContext realm;
	public long      doubleFieldMask/*  = 0L */; // 记录哪些 offset 槽位存储的是 double (低 64 位)
	/** 冷字段集中存放（惰性分配）：overflow 掩码/数组、原型相关标记与站点列表。可让每个对象少约 16B。 */
	private Extra extra;

	static final class Extra {
		long[]                                overflowDoubleMask;
		long[]                                overflowPrim;
		Object[]                              overflowObj;
		boolean                               isProtectedMathObject;
		boolean                               isArrayPrototype;
		boolean                               isObjectPrototype;
		List<WeakReference<ChainedCallSite>>  protoSites;
		// 原型相关冷字段：99% 的 {a:1} 普通对象永远不会变成 prototype，
		// 因此这 3 个字段从 JSObject 主体现移到惰性 Extra（每个普通对象省 12B）。
		volatile SwitchPoint                  protoSwitchPoint;
		volatile JSShape                      instanceInitShape;
		volatile int                          protoEpoch;
	}

	private Extra extraOrNull() {
		return extra;
	}

	private Extra extraForWrite() {
		Extra e = extra;
		if (e == null) {
			e = new Extra();
			extra = e;
		}
		return e;
	}

	/** Math 内建保护标记（供引擎内部置位/查询）。 */
	public void setProtectedMathObject(boolean value) {
		if (value) extraForWrite().isProtectedMathObject = true;
		else {
			Extra e = extra;
			if (e != null) e.isProtectedMathObject = false;
		}
	}

	public boolean isProtectedMathObject() {
		Extra e = extra;
		return e != null && e.isProtectedMathObject;
	}

	public final boolean isDoubleSlot64Bit(int offset) {
		return (doubleFieldMask & (1L << offset)) != 0L;
	}

	public boolean isDoubleSlot(int offset) {
		if (offset < 64) {
			return isDoubleSlot64Bit(offset);
		}
		int    wordIdx = (offset >> 6) - 1;
		Extra  ex      = extra;
		long[] ofm     = ex == null ? null : ex.overflowDoubleMask;
		return ofm != null && wordIdx >= 0 && wordIdx < ofm.length && (ofm[wordIdx] & (1L << (offset & 63))) != 0L;
	}

	public final void setDoubleMask64Bit(int offset) {
		doubleFieldMask |= (1L << offset);
	}

	public void setDoubleMask(int offset) {
		if (offset < 64) {
			setDoubleMask64Bit(offset);
		} else {
			int   wordIdx = (offset >> 6) - 1;
			Extra ex      = extraForWrite();
			if (ex.overflowDoubleMask == null) {
				ex.overflowDoubleMask = new long[Math.max(2, wordIdx + 1)];
			} else if (wordIdx >= ex.overflowDoubleMask.length) {
				ex.overflowDoubleMask = Arrays.copyOf(ex.overflowDoubleMask, Math.max(ex.overflowDoubleMask.length * 2, wordIdx + 1));
			}
			ex.overflowDoubleMask[wordIdx] |= (1L << (offset & 63));
		}
	}

	public long prim0, prim1, prim2, prim3;


	public Object obj0, obj1, obj2, obj3, obj4, obj5, obj6, obj7;


	private          JSObject    prototype/*  = null */;

	/**
	 * 当该对象被用作 prototype（即执行 {@code new Foo()}）时，懒惰创建并缓存一个
	 * <b>专属的初始 JSShape</b>（等价于 V8 的 "initial map per prototype"）。
	 * <p>
	 * 这样 {@code new Dog()} 和 {@code new Cat()} 的实例拥有不同的 shape id，
	 * IC guard 只需 {@code shape == expectedShape} 一条比较即可区分，
	 * 无需再走 {@code getPrototype() == expectedProto} 的多余虚方法调用。
	 */

	/** 为 new Foo() 实例获取（或懒创建）与该 prototype 绑定的初始 JSShape。 */
	public JSShape getOrCreateInstanceInitShape() {
		Extra   e = extra;
		JSShape s = (e == null) ? null : e.instanceInitShape;
		if (s == null) {
			synchronized (this) {
				Extra w = extraForWrite();
				s = w.instanceInitShape;
				if (s == null) {
					// 新建一个空 Shape（propertyCount=0），但 id 全局唯一，区别于 ROOT
					w.instanceInitShape = s = JSShape.createInitShapeForProto();
				}
			}
		}
		return s;
	}

	/** 若已存在则返回，否则返回 null（快路径：不触发 shape 分配）。 */
	public JSShape getInstanceInitShapeIfPresent() {
		Extra e = extra;
		return e == null ? null : e.instanceInitShape;
	}

	public SwitchPoint getOrCreateProtoSwitchPoint() {
		Extra       e  = extra;
		SwitchPoint sp = (e == null) ? null : e.protoSwitchPoint;
		if (sp == null) {
			synchronized (this) {
				Extra w = extraForWrite();
				sp = w.protoSwitchPoint;
				if (sp == null) {
					w.protoSwitchPoint = sp = new SwitchPoint();
				}
			}
		}
		return sp;
	}

	public SwitchPoint getProtoSwitchPoint() {
		Extra e = extra;
		return e == null ? null : e.protoSwitchPoint;
	}



	public int getProtoEpoch() {
		Extra e = extra;
		return e == null ? 0 : e.protoEpoch;
	}

	public synchronized int getProtoSiteCount() {
		Extra e = extra;
		return e == null || e.protoSites == null ? 0 : e.protoSites.size();
	}

	public synchronized void registerProtoSite(ChainedCallSite site) {
		if (site == null) return;
		Extra e = extraForWrite();
		if (e.protoSwitchPoint == null) {
			e.protoSwitchPoint = new SwitchPoint();
		}
		List<WeakReference<ChainedCallSite>> ps = e.protoSites;
		if (ps == null) {
			e.protoSites = ps = new ArrayList<>(4);
		}
		if (ps.size() > 8) {
			ps.removeIf(r -> r.get() == null);
		}
		for (WeakReference<ChainedCallSite> ref : ps) {
			if (ref.get() == site) return;
		}
		ps.add(new WeakReference<>(site));
	}

	public void invalidatePrototype() {
		SwitchPoint sp;
		List<WeakReference<ChainedCallSite>> sites;
		synchronized (this) {
			Extra e = extra;
			if (e == null) {
				e = extraForWrite();
			}
			e.protoEpoch++;
			sp = e.protoSwitchPoint;
			if (sp != null) {
				e.protoSwitchPoint = null; // 置空，后续访问按需惰性重新创建
			}
			sites = e.protoSites;
			if (e.protoSites != null) {
				e.protoSites = null;
			}
		}
		if (sp != null) {
			SwitchPoint.invalidateAll(new SwitchPoint[]{sp});
		}
		if (sites != null && !sites.isEmpty()) {
			List<MutableCallSite> toSync = new ArrayList<>(sites.size());
			for (WeakReference<ChainedCallSite> ref : sites) {
				ChainedCallSite s = ref.get();
				if (s != null && s.invalidateFromProto()) {
					toSync.add(s);
				}
			}
			if (!toSync.isEmpty()) {
				MutableCallSite.syncAll(toSync.toArray(new MutableCallSite[0]));
			}
		}
	}



	/** 当原型链对象曾被挂载过数字下标 / NaN / Infinity 属性时置位（用于守护稀疏数组读取快速加法）。 */
	public static volatile boolean PROTO_NUMERIC_KEY_DIRTY = false;
	/** 当曾对已分配原型的对象调用 Object.setPrototypeOf 改写 prototype 时置位，关闭纯 shape 唯一性假设。 */
	public static volatile boolean ANY_CUSTOM_PROTOTYPE    = false;

	public boolean hasUniqueProtoKeyedShape() {
		return shape.rootShape != JSShape.ROOT && !ANY_CUSTOM_PROTOTYPE;
	}

	public boolean isArrayPrototype() {
		Extra e = extra;
		return e != null && e.isArrayPrototype;
	}

	public void setIsArrayPrototype(boolean value) {
		if (value) extraForWrite().isArrayPrototype = true;
		else {
			Extra e = extra;
			if (e != null) e.isArrayPrototype = false;
		}
	}

	public boolean isObjectPrototype() {
		Extra e = extra;
		return e != null && e.isObjectPrototype;
	}

	public void setIsObjectPrototype(boolean value) {
		if (value) extraForWrite().isObjectPrototype = true;
		else {
			Extra e = extra;
			if (e != null) e.isObjectPrototype = false;
		}
	}

	private boolean isPrototypeTarget() {
		Extra e = extra;
		return isArrayPrototype() || (e != null && e.protoSwitchPoint != null) || (this.shape != null && this.shape.isBuiltin() && this.prototype == null);
	}

	public static void markProtoNumericKeyIfNeeded(String key) {
		if (PROTO_NUMERIC_KEY_DIRTY || key == null || key.isEmpty()) return;
		char c = key.charAt(0);
		if ((c >= '0' && c <= '9') || c == '-' || "NaN".equals(key) || "Infinity".equals(key)) {
			PROTO_NUMERIC_KEY_DIRTY = true;
		}
	}

	public void checkProtoNumericKey(int propId) {
		if (!PROTO_NUMERIC_KEY_DIRTY && isPrototypeTarget()) {
			markProtoNumericKeyIfNeeded(SymbolTable.name(propId));
		}
	}

	public void onStructuralOrPropertyChange() {
		Extra _e = extra;
		if (_e != null && (_e.protoSwitchPoint != null || _e.protoSites != null)) {
			invalidatePrototype();
		}
		if (isArrayPrototype()) {
			JSContext owner = this.realm != null ? this.realm : JSContext.current();
			if (owner != null) {
				owner.invalidateArrayProtector();
				owner.invalidateIteratorProtector();
				owner.invalidateArraySpeciesProtector();
			} else {
				BuiltinProtector.invalidateArrayProtector();
				BuiltinProtector.invalidateIteratorProtector();
				BuiltinProtector.invalidateArraySpeciesProtector();
			}
		}
		if (isProtectedMathObject()) {
			JSContext owner = this.realm != null ? this.realm : JSContext.current();
			if (owner != null) {
				owner.invalidateMathProtector();
			} else {
				BuiltinProtector.invalidateMathProtector();
			}
		}
		// 引发循环类加载死锁的静态引用
		/* if (this == JSContext.LazyArray.ARRAY) {
			BuiltinProtector.invalidateArraySpeciesProtector();
		}
		if (this == JSContext.LazyBuiltins.PROMISE || this == JSContext.LazyBuiltins.PROMISE_PROTOTYPE) {
			BuiltinProtector.invalidatePromiseSpeciesProtector();
		} */
	}

	public JSObject getPrototype() {
		return prototype;
	}

	public boolean isExtensible() {
		return this.shape.extensible;
	}

	/** [[PreventExtensions]] 布尔结果版本（Reflect.preventExtensions 需要）。 */
	public boolean preventExtensionsChecked() {
		preventExtensions();
		return true;
	}

	public void preventExtensions() {
		if (this.shape.extensible) {
			setShape(this.shape.preventExtensions());
			onStructuralOrPropertyChange();
		}
	}

	public void seal() {
		JSShape next = this.shape.seal();
		if (next != this.shape) {
			setShape(next);
			onStructuralOrPropertyChange();
		}
	}

	public void freeze() {
		JSShape next = this.shape.freeze();
		if (next != this.shape) {
			setShape(next);
			onStructuralOrPropertyChange();
		}
	}

	public boolean isSealed() {
		return this.shape.isSealedShape();
	}

	public boolean isFrozen() {
		return this.shape.isFrozenShape();
	}

	/** [[Set]] 的布尔结果版本（Reflect.set / Proxy set trap 需要）：默认走 put 并返回 true。 */
	public boolean setChecked(String key, Object value, Object receiver) {
		put(key, value);
		return true;
	}

	/** [[Delete]] 的布尔结果版本：默认删除成功返回 true。 */
	public boolean deleteChecked(String key) {
		delete(key);
		return true;
	}

	/** OrdinarySetPrototypeOf：返回 false 表示不可扩展且原型不同（供 Reflect/Object.setPrototypeOf 使用）。 */
	public boolean setPrototypeOfChecked(JSObject prototype) {
		if (!isExtensible() && getPrototype() != prototype) return false;
		setPrototype(prototype);
		return true;
	}

	/** 内部原型槽（不触发 Proxy [[GetPrototypeOf]] trap；仅用于宿主内部成环/身份检查）。 */
	public JSObject internalGetPrototype() {
		return this.prototype;
	}

	public void setPrototype(JSObject prototype) {
		// ECMAScript §9.1.2.1 OrdinarySetPrototypeOf: same prototype is always a no-op
		if (prototype == this.prototype) {
			return;
		}
		if (isObjectPrototype()) {
			throw JSContext.makeTypeError("Immutable prototype object '#<Object>' cannot have their prototype set");
		}
		if (!this.shape.extensible) {
			throw JSContext.makeTypeError("#<Object> is not extensible");
		}
		// ECMAScript 原型链成环防护检测
		if (prototype == this) {
			throw JSContext.makeTypeError("Cyclic __proto__ value");
		}
		if (prototype != null) {
			JSObject cur = prototype;
			while (cur != null) {
				if (cur == this) {
					throw JSContext.makeTypeError("Cyclic __proto__ value");
				}
				// 使用内部原型槽：成环检查不应触发 Proxy 的 [[GetPrototypeOf]] trap
				cur = cur.internalGetPrototype();
			}
		}
		if (this.shape != null && this.shape.rootShape != JSShape.ROOT) {
			setShape(this.shape.detachToRoot());
			ANY_CUSTOM_PROTOTYPE = true;
		}
		this.prototype = prototype;
		onStructuralOrPropertyChange();
	}

	/** ES6 B.3.1 Object literal __proto__: v — sets prototype only if v is Object or null; ignores primitives. */
	public void setLiteralPrototype(Object value) {
		if (value == null || value instanceof JSObject) {
			setPrototype((JSObject) value);
		}
	}

	//endregion
	//region 构造器
	public JSObject() {
		this.prototype = JSContext.currentObjectPrototype();
	}

	public JSObject(JSShape shape) {
		this.shape = shape;
		this.shapeId = shape.id;
		this.prototype = JSContext.currentObjectPrototype();
	}

	public JSObject(JSShape shape, long doubleMask) {
		this.shape = shape;
		this.shapeId = shape.id;
		this.doubleFieldMask = doubleMask;
		this.prototype = JSContext.currentObjectPrototype();
	}

	/** 词法 realm 明确的字面量构造路径：原型由调用方（编译期已知的 cx）传入，免 ThreadLocal 查找。 */
	public JSObject(JSShape shape, long doubleMask, JSObject prototype) {
		this.shape = shape;
		this.shapeId = shape.id;
		this.doubleFieldMask = doubleMask;
		this.prototype = prototype;
	}

	public JSObject(JSObject prototype) {
		this.prototype = prototype;
	}

	public JSObject(JSShape shape, JSObject prototype) {
		this.shape = shape;
		this.shapeId = shape.id;
		this.prototype = prototype;
	}

	/**
	 * P40：shape 的唯一写入口（除构造器内联赋值外）。shapeId 必须与 shape.id 保持同步，
	 * 否则 shapeId 守卫会错误命中。所有迁移路径（属性新增/类型翻转/删除/冻结/密封/原型迁移）都走这里。
	 */
	/** P40-B：同步写开关（实验用；默认同步）。nosync=true 时只写 shape（分组 B：有字段、无同步）。 */
	private static final boolean SYNC_SHAPE_ID = !Boolean.getBoolean("magic.js.shapeid.nosync");

	public void setShape(JSShape shape) {
		this.shape = shape;
		if (SYNC_SHAPE_ID) this.shapeId = shape.id;
	}

	//endregion
	//region 槽位访问

	/**
	 * 获取指定槽位的原生双精度浮点数值。
	 *
	 * <p><b>【高性能 JIT 优化架构：Unsafe + @Stable 数组直接内存寻址】</b></p>
	 * <ul>
	 *   <li><b>替代低效 tableswitch</b>：传统 8 分支 {@code tableswitch} 在运行期需要进行范围校验、跳转表加载与 8 路硬件间接跳转（{@code jmp [table+rax*8]}），
	 *       给 CPU 的分支目标缓冲（BTB）带来极大抖动与预测失败惩罚。</li>
	 *   <li><b>零跳转数据流访存与单周期边界检查</b>：本方法采用由 BootstrapClassLoader 持有的 {@link BootStableHolder#JS_PRIM_OFFSETS} 受信 {@code @Stable} 数组。
	 *       使用位运算 {@code (offset & -IN_OBJECT_FIELD_COUNT) == 0}（数学恒等式 {@code -x == ~(x-1)}，要求 {@code IN_OBJECT_FIELD_COUNT} 必须为 2 的正整数次幂）仅需单条 {@code TEST/AND} 指令完成 [0, 7] 边界验证。
	 *       在 {@code offset < IN_OBJECT_FIELD_COUNT} 时，C2 直接将数组索引与 {@link Unsafe#getDouble(Object, long)} 合并为纯粹平直的
	 *       单条 SIMD 内存加载指令（{@code vmovsd xmm0, [r_obj + r_offset]}），彻底消除间接跳转，单次动态访存从 1.32ns 压进 0.94ns（提速近 30%）。</li>
	 *   <li><b>逃逸分析友好与微小内联预算</b>：方法体字节码从原本的 70+ 字节骤降至精确的 29 字节，远低于 C2 的 {@code MaxInlineSize <= 35} 字节内联阈值，
	 *       极易被调用方外层完全穿透内联。在常量下标下，{@code @Stable} 数组元素直接被常数折叠为固定字段偏移，完美支持 C2 标量替换（Scalar Replacement）。</li>
	 * </ul>
	 */
	public double getDoubleSlot(int offset) {
		if ((offset & -IN_OBJECT_PRIM_COUNT) == 0) {
			// prim 银行字段声明为 long（保存 64-bit double 位模式）：必须用 getLong + longBitsToDouble。
			// 用 getDouble 读 long 字段属于 Unsafe 类型不匹配访问，C2 会因此放弃该对象的标量替换（EA 失效）。
			return Double.longBitsToDouble(UNSAFE.getLong(this, primSlotOffset(offset)));
		}
		return getOverflowDouble(offset - IN_OBJECT_PRIM_COUNT);
	}

	/**
	 * 无装箱直拷前 8 个 In-Object 槽位的 64-bit 原始双精度位模式（要求两端均为 TYPE_DOUBLE 槽位）。
	 */
	public static void copyDoubleInObjectSlot(JSObject dst, int dstOff, JSObject src, int srcOff) {
		if ((dstOff & -IN_OBJECT_PRIM_COUNT) == 0 && (srcOff & -IN_OBJECT_PRIM_COUNT) == 0) {
			UNSAFE.putLong(dst, primSlotOffset(dstOff), UNSAFE.getLong(src, primSlotOffset(srcOff)));
			return;
		}
		dst.setDoubleSlot(dstOff, src.getDoubleSlot(srcOff));
	}

	private double getOverflowDouble(int idx) {
		Extra ex = extra;
		long[] p = ex == null ? null : ex.overflowPrim;
		return (p != null && idx >= 0 && idx < p.length) ? Double.longBitsToDouble(p[idx]) : Double.NaN;
	}

	public void setDoubleSlot(int offset, double value) {
		if ((offset & -IN_OBJECT_PRIM_COUNT) == 0) {
			setDoubleMask64Bit(offset);
			UNSAFE.putLong(this, primSlotOffset(offset), Double.doubleToRawLongBits(value));
			UNSAFE.putReference(this, objSlotOffset(offset), null);
		} else {
			setDoubleSlotSlow(offset, value);
		}
	}

	private void setDoubleSlotSlow(int offset, double value) {
		if (offset < 0) return;
		setDoubleMask(offset);
		// prim overflow 的下标基数是 IN_OBJECT_PRIM_COUNT(4)，obj overflow 是 IN_OBJECT_FIELD_COUNT(8)；
		// 注意：清除旧引用必须按 offset 的实际归位进行（引用槽在 <8 时在 obj 银行，>=8 时在 overflowObj）
		setOverflowDouble(offset - IN_OBJECT_PRIM_COUNT, value);
		if ((offset & -IN_OBJECT_FIELD_COUNT) == 0) {
			UNSAFE.putReference(this, objSlotOffset(offset), null);
		} else {
			Extra    ex = extra;
			Object[] of = ex == null ? null : ex.overflowObj;
			if (of != null) {
				int oidx = offset - IN_OBJECT_FIELD_COUNT;
				if (oidx >= 0 && oidx < of.length) of[oidx] = null;
			}
		}
	}

	private void setOverflowDouble(int idx, double value) {
		long raw = Double.doubleToRawLongBits(value);
		Extra ex = extraForWrite();
		if (ex.overflowPrim == null) {
			ex.overflowPrim = new long[Math.max(OVERFLOW_INITIAL_CAPACITY, idx + 1)];
		} else if (idx >= ex.overflowPrim.length) {
			ex.overflowPrim = Arrays.copyOf(ex.overflowPrim, Math.max(ex.overflowPrim.length * 2, idx + 1));
		}
		ex.overflowPrim[idx] = raw;
	}

	public Object getRawObjectSlot(int offset) {
		if ((offset & -IN_OBJECT_FIELD_COUNT) == 0) {
			return UNSAFE.getReference(this, objSlotOffset(offset));
		}
		return getOverflowObject(offset - IN_OBJECT_FIELD_COUNT);
	}

	private Object getOverflowObject(int idx) {
		Extra    ex = extra;
		Object[] of = ex == null ? null : ex.overflowObj;
		return (of != null && idx >= 0 && idx < of.length) ? of[idx] : null;
	}

	public Object getObjectSlot(int offset) {
		return getRawObjectSlot(offset);
	}

	/**
	 * 设置指定槽位的对象引用。
	 *
	 * <p>【性能优化说明】：
	 * 采用快慢路径分离（Fast/Slow Path Outlining）：
	 * 快路径（0 <= offset < IN_OBJECT_FIELD_COUNT）单分支命中，内联 64-bit 掩码快速更新与 Unsafe 纯平直写入；
	 * 慢路径（越界或溢出槽位）抽取至独立方法，不占用外层 JIT 内联预算。
	 */
	public void setSlot(int offset, Object value) {
		if ((offset & -IN_OBJECT_FIELD_COUNT) == 0) {
			if (isDoubleSlot64Bit(offset)) {
				clearDoubleMask64Bit(offset);
				clearPrimSlot(offset);
			}
			UNSAFE.putReference(this, objSlotOffset(offset), value);
		} else {
			setSlotSlow(offset, value);
		}
	}

	private void setSlotSlow(int offset, Object value) {
		if (offset < 0) return;
		if (isDoubleSlot(offset)) {
			clearDoubleMask(offset);
			clearPrimSlot(offset);
		}
		setOverflowSlot(offset, value);
	}

	public final void clearDoubleMask64Bit(int offset) {
		doubleFieldMask &= ~(1L << offset);
	}

	public void clearDoubleMask(int offset) {
		if (offset < 64) {
			clearDoubleMask64Bit(offset);
		} else {
			int    wordIdx = (offset >> 6) - 1;
			Extra  ex      = extra;
			long[] ofm     = ex == null ? null : ex.overflowDoubleMask;
			if (ofm != null && wordIdx >= 0 && wordIdx < ofm.length) {
				ofm[wordIdx] &= ~(1L << (offset & 63));
			}
		}
	}

	private void clearPrimSlot(int offset) {
		if ((offset & -IN_OBJECT_PRIM_COUNT) == 0) {
			UNSAFE.putLong(this, primSlotOffset(offset), 0L);
		} else {
			Extra  ex = extra;
			long[] p  = ex == null ? null : ex.overflowPrim;
			int    idx = offset - IN_OBJECT_PRIM_COUNT;
			if (p != null && idx >= 0 && idx < p.length) p[idx] = 0L;
		}
	}

	private void setOverflowSlot(int offset, Object value) {
		setOverflowObject(offset - IN_OBJECT_FIELD_COUNT, value);
	}

	private void setOverflowObject(int idx, Object value) {
		Extra ex = extraForWrite();
		if (ex.overflowObj == null) {
			ex.overflowObj = new Object[Math.max(OVERFLOW_INITIAL_CAPACITY, idx + 1)];
		} else if (idx >= ex.overflowObj.length) {
			ex.overflowObj = Arrays.copyOf(ex.overflowObj, Math.max(ex.overflowObj.length * 2, idx + 1));
		}
		ex.overflowObj[idx] = value;
	}

	/**
	 * 供 Linker / IC 快速读槽位：若为 NOT_FOUND，严格返回 JSUndefined.INSTANCE，绝不泄露内部哨兵
	 */
	public Object getSlot(int offset) {
		if (!isDoubleSlot(offset)) {
			return getObjectSlot(offset);
		}
		return getBoxedDouble(offset);
	}

	public Object getBoxedDouble(int offset) {
		return getDoubleSlot(offset);
	}

	//endregion
	//region 通用读 API (遇 NOT_FOUND 视为自身无属性，回退原型链)

	/**
	 * 读取当前对象自有的属性值（不溯源原型链）。
	 * @param propId   属性符号 ID
	 * @param receiver this 接收者对象（供访问器 getter 调用）
	 * @return 属性值；若对象自身不存在该属性（未定义或已标记为 NOT_FOUND），返回 {@link #NOT_FOUND}（即 {@link #NOT_FOUND}）
	 */
	public Object getOwn(int propId, Object receiver) {
		return getOwn(propId, receiver, realm);
	}

	public Object getOwn(int propId, Object receiver, JSContext cx) {
		int offset = shape.getOffset(propId);
		if (offset < 0) return NOT_FOUND;

		if (isDoubleSlot(offset)) {
			return getBoxedDouble(offset);
		}
		Object val = getRawObjectSlot(offset);
		if (shape.hasAccessors && (shape.getSlotType(offset) & JSShape.FLAG_ACCESSOR) != 0) {
			PropertyAccessor acc = (PropertyAccessor) val;
			return acc.callGetter(cx, receiver);
		}
		return val; // 包括 null 与 JSUndefined.INSTANCE 均属于合法属性值
	}

	public Object getOwn(String key, Object receiver) {
		return getOwn(key, receiver, realm);
	}

	public Object getOwn(String key, Object receiver, JSContext cx) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		if (symId == SymbolTable.NO_SYMBOL) return NOT_FOUND;
		return getOwn(symId, receiver, cx);
	}

	public Object get(int propId) {
		return get(propId, this);
	}

	public Object get(int propId, Object receiver) {
		Object val = getOwn(propId, receiver);
		if (val != NOT_FOUND) {
			return val;
		}
		return getSlow(propId, receiver);
	}

	public Object get(String key) {
		return get(key, this);
	}

	public Object get(String key, Object receiver) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		if (symId == SymbolTable.NO_SYMBOL) {
			JSObject proto = getPrototype();
			return (proto != null) ? proto.get(key, receiver) : JSUndefined.INSTANCE;
		}
		return get(symId, receiver);
	}

	public double getAsDouble(int propId) {
		return getAsDouble(propId, this);
	}

	public double getAsDouble(int propId, Object receiver) {
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			if (isDoubleSlot(offset)) {
				return getDoubleSlot(offset);
			}
			Object val = getRawObjectSlot(offset);
			if (shape.hasAccessors && (shape.getSlotType(offset) & JSShape.FLAG_ACCESSOR) != 0) {
				PropertyAccessor acc = (PropertyAccessor) val;
				return JSOps.toDouble(acc.callGetter(realm, receiver));
			}
			return JSOps.toDouble(val);
		}
		return JSOps.toDouble(getSlow(propId, receiver));
	}

	public double getAsDouble(String key) {
		return getAsDouble(key, this);
	}

	public double getAsDouble(String key, Object receiver) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		if (symId == SymbolTable.NO_SYMBOL) {
			JSObject proto = getPrototype();
			return (proto != null) ? proto.getAsDouble(key, receiver) : Double.NaN;
		}
		return getAsDouble(symId, receiver);
	}

	private Object getSlow(int propId, Object receiver) {
		JSObject proto = getPrototype();
		if (propId < 0 || proto == null) return JSUndefined.INSTANCE;
		return proto.get(propId, receiver);
	}

	//endregion
	//region 通用写 API

	public void putDouble(int propId, double value) {
		checkProtoNumericKey(propId);
		int offset = shape.getOffset(propId);
		if (offset >= 0) {

			byte slotType = shape.getSlotType(offset);
			if ((slotType & JSShape.FLAG_ACCESSOR) != 0) {
				Object           currentRaw = isDoubleSlot(offset) ? null : getRawObjectSlot(offset);
				PropertyAccessor acc        = (PropertyAccessor) currentRaw;
				acc.callSetter(realm, this, value);
				return;
			}
			if ((slotType & JSShape.FLAG_NOT_WRITABLE) != 0) {
				return;
			}
			if ((slotType & JSShape.TYPE_MASK) != JSShape.TYPE_DOUBLE) {
				setShape(shape.updatePropertyType(offset, (byte) ((slotType & ~JSShape.TYPE_MASK) | JSShape.TYPE_DOUBLE)));
			}
			setDoubleSlot(offset, value);
			onStructuralOrPropertyChange();
			return;
		}
		JSObject proto = getPrototype();
		if (proto != null && proto.handlePrototypePut(propId, this, value)) {
			return;
		}
		putDoubleSlow(propId, value);
	}

	public static final int SENTINEL_PROP_ID = Integer.MIN_VALUE;

	@SuppressWarnings({"DataFlowIssue", "DuplicatedCode"})
	private void putDoubleSlow(int propId, double value) {
		if (!shape.extensible) {
			return;
		}
		// 前面验证了offset < 0，直接添加就行
		setShape(shape.addProperty(propId, JSShape.TYPE_DOUBLE));
		int offset = shape.propertyCount - 1;

		setDoubleSlot(offset, value);
		onStructuralOrPropertyChange();

		// 确保本慢路径方法字节码大小 > 325 字节，使 HotSpot C2 将此冷路径判定为 'hot method too big'，绝不在顶层内联
		// 让 C2 有更多预算内联其他方法
		if (propId == SENTINEL_PROP_ID) {
			switch (propId) {
				// 1-70
				case 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
				     21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40,
				     41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60,
				     61, 62, 63, 64, 65, 66, 67, 68, 69, 70 -> {
					return;
				}
			}
		}
	}

	public void putDouble(String key, double value) {
		putDouble(SymbolTable.id(key), value);
	}

	public boolean handlePrototypePut(int propId, Object receiver, Object value) {
		return handlePrototypePut(propId, receiver, value, false);
	}

	public boolean handlePrototypePut(int propId, Object receiver, Object value, boolean strict) {
		JSObject proto = this;
		int      depth = 0;
		while (proto != null && depth++ < 1000) {
			int offset = proto.shape.getOffset(propId);
			if (offset >= 0) {
				byte slotType = proto.shape.getSlotType(offset);
				if ((slotType & JSShape.FLAG_ACCESSOR) != 0) {
					PropertyAccessor acc = (PropertyAccessor) proto.getRawObjectSlot(offset);
					if (acc == null || acc.setter == null) {
						if (strict) {
							throw JSContext.makeTypeError("Cannot set property " + SymbolTable.name(propId) + " of #<Object> which has only a getter");
						}
						return true;
					}
					acc.callSetter(proto.realm, receiver, value);
					return true;
				}
				if ((slotType & JSShape.FLAG_NOT_WRITABLE) != 0) {
					if (strict) {
						throw JSContext.makeTypeError("Cannot assign to read only property '" + SymbolTable.name(propId) + "' of object");
					}
					return true; // 原型只读属性阻止赋值
				}
				return false;
			}
			proto = proto.getPrototype();
		}
		return false;
	}

	public void defineAccessor(String key, JSFunction getter, JSFunction setter, boolean enumerable) {
		defineAccessor(SymbolTable.id(key), getter, setter, enumerable);
	}

	public void defineAccessor(JSSymbol sym, JSFunction getter, JSFunction setter, boolean enumerable) {
		if (sym == null) return;
		defineAccessor(sym.getSymbolId(), getter, setter, enumerable);
	}

	private void defineAccessor(int propId, JSFunction getter, JSFunction setter, boolean enumerable) {
		checkProtoNumericKey(propId);
		if (this instanceof JSContext.JSGlobalThis && propId != SymbolTable.lookupId("stack")) {
			JSContext curCx = JSContext.current();
			if (curCx != null) {
				curCx.invalidateWatchedGlobalPropId(propId);
			} else {
				JSContext.onDynamicAccessorWithoutCurrentContext();
			}
		}
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			byte currentType = shape.getSlotType(offset);
			if ((currentType & JSShape.FLAG_ACCESSOR) != 0) {
				PropertyAccessor current   = (PropertyAccessor) getRawObjectSlot(offset);
				JSFunction       newGetter = getter != null ? getter : (current != null ? current.getter : null);
				JSFunction       newSetter = setter != null ? setter : (current != null ? current.setter : null);
				setSlot(offset, new PropertyAccessor(newGetter, newSetter));
				byte newType = JSShape.FLAG_ACCESSOR;
				if (!enumerable) newType |= JSShape.FLAG_NOT_ENUMERABLE;
				if (currentType != newType) {
					setShape(shape.updatePropertyType(offset, newType));
				}
				onStructuralOrPropertyChange();
				return;
			}
		}
		byte type = JSShape.FLAG_ACCESSOR;
		if (!enumerable) type |= JSShape.FLAG_NOT_ENUMERABLE;
		setShape(offset >= 0 ? shape.updatePropertyType(offset, type) : shape.addProperty(propId, type));
		int newOffset = shape.getOffset(propId);
		setSlot(newOffset, new PropertyAccessor(getter, setter));
		onStructuralOrPropertyChange();
	}

	public void put(int propId, Object value) {
		if (value instanceof Number num) {
			putDouble(propId, num.doubleValue());
			return;
		}
		checkProtoNumericKey(propId);

		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			byte slotType = shape.getSlotType(offset);
			if ((slotType & JSShape.FLAG_ACCESSOR) != 0) {
				PropertyAccessor acc = (PropertyAccessor) getRawObjectSlot(offset);
				acc.callSetter(realm, this, value);
				return;
			}
			if ((slotType & JSShape.FLAG_NOT_WRITABLE) != 0) {
				return; // 只读属性，写入静默忽略
			}
			if ((slotType & JSShape.TYPE_MASK) != JSShape.TYPE_OBJECT) {
				setShape(shape.updatePropertyType(offset, (byte) ((slotType & ~JSShape.TYPE_MASK) | JSShape.TYPE_OBJECT)));
			}
			setSlot(offset, value);
			onStructuralOrPropertyChange();
			return;
		}

		JSObject proto = getPrototype();
		if (proto != null && proto.handlePrototypePut(propId, this, value)) {
			return;
		}

		putSlow(propId, value);
	}

	@SuppressWarnings({"DataFlowIssue", "DuplicatedCode"})
	private void putSlow(int propId, Object value) {
		if (!shape.extensible) {
			return;
		}
		setShape(shape.addProperty(propId, JSShape.TYPE_OBJECT));
		setSlot(shape.propertyCount - 1, value);
		onStructuralOrPropertyChange();

		// 确保本慢路径方法字节码大小 > 325 字节，使 HotSpot C2 将此冷路径判定为 'hot method too big'，绝不在顶层内联
		// 让 C2 有更多预算内联其他方法
		if (propId == SENTINEL_PROP_ID) {
			switch (propId) {
				// 1-70
				case 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
				     21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40,
				     41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60,
				     61, 62, 63, 64, 65, 66, 67, 68, 69, 70 -> {
					return;
				}
			}
		}
	}

	public void put(String key, Object value) {
		put(SymbolTable.id(key), value);
	}

	/** CreateDataProperty(O, key, value): defines/updates an own data property without invoking prototype setters (e.g. __proto__). */
	public void defineOwnDataProperty(String key, Object value) {
		int propId = SymbolTable.id(key);
		checkProtoNumericKey(propId);
		int offset = shape.getOffset(propId);
		boolean isNum = value instanceof Number;
		byte baseType = isNum ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
		if (offset >= 0) {
			byte slotType = shape.getSlotType(offset);
			if ((slotType & JSShape.FLAG_ACCESSOR) != 0 || (slotType & JSShape.TYPE_MASK) != baseType) {
				byte newSlotType = (byte) ((slotType & ~(JSShape.TYPE_MASK | JSShape.FLAG_ACCESSOR)) | baseType);
				setShape(shape.updatePropertyType(offset, newSlotType));
			}
			if (isNum) setDoubleSlot(offset, ((Number) value).doubleValue());
			else setSlot(offset, value);
			onStructuralOrPropertyChange();
			return;
		}
		if (!shape.extensible) return;
		setShape(shape.addProperty(propId, baseType));
		int newOffset = shape.propertyCount - 1;
		if (isNum) setDoubleSlot(newOffset, ((Number) value).doubleValue());
		else setSlot(newOffset, value);
		onStructuralOrPropertyChange();
	}

	public void putStrict(String key, Object value) {
		putStrict(SymbolTable.id(key), value);
	}

	public void putStrict(int propId, Object value) {
		if (value instanceof Number num) {
			putDoubleStrict(propId, num.doubleValue());
			return;
		}
		checkProtoNumericKey(propId);
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			byte slotType = shape.getSlotType(offset);
			if ((slotType & JSShape.FLAG_ACCESSOR) != 0) {
				PropertyAccessor acc = (PropertyAccessor) getRawObjectSlot(offset);
				if (acc == null || acc.setter == null) {
					throw JSContext.makeTypeError("Cannot set property " + SymbolTable.name(propId) + " of #<Object> which has only a getter");
				}
				acc.callSetter(realm, this, value);
				return;
			}
			if ((slotType & JSShape.FLAG_NOT_WRITABLE) != 0) {
				throw JSContext.makeTypeError("Cannot assign to read only property '" + SymbolTable.name(propId) + "' of object");
			}
			if ((slotType & JSShape.TYPE_MASK) != JSShape.TYPE_OBJECT) {
				setShape(shape.updatePropertyType(offset, (byte) ((slotType & ~JSShape.TYPE_MASK) | JSShape.TYPE_OBJECT)));
			}
			setSlot(offset, value);
			onStructuralOrPropertyChange();
			return;
		}
		JSObject proto = getPrototype();
		if (proto != null && proto.handlePrototypePut(propId, this, value, true)) {
			return;
		}
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + SymbolTable.name(propId) + ", object is not extensible");
		}
		putSlow(propId, value);
	}

	public void putDoubleStrict(String key, double value) {
		putDoubleStrict(SymbolTable.id(key), value);
	}

	public void putDoubleStrict(int propId, double value) {
		checkProtoNumericKey(propId);
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			byte slotType = shape.getSlotType(offset);
			if ((slotType & JSShape.FLAG_ACCESSOR) != 0) {
				Object           currentRaw = isDoubleSlot(offset) ? null : getRawObjectSlot(offset);
				PropertyAccessor acc        = (PropertyAccessor) currentRaw;
				if (acc == null || acc.setter == null) {
					throw JSContext.makeTypeError("Cannot set property " + SymbolTable.name(propId) + " of #<Object> which has only a getter");
				}
				acc.callSetter(realm, this, value);
				return;
			}
			if ((slotType & JSShape.FLAG_NOT_WRITABLE) != 0) {
				throw JSContext.makeTypeError("Cannot assign to read only property '" + SymbolTable.name(propId) + "' of object");
			}
			if ((slotType & JSShape.TYPE_MASK) != JSShape.TYPE_DOUBLE) {
				setShape(shape.updatePropertyType(offset, (byte) ((slotType & ~JSShape.TYPE_MASK) | JSShape.TYPE_DOUBLE)));
			}
			setDoubleSlot(offset, value);
			onStructuralOrPropertyChange();
			return;
		}
		JSObject proto = getPrototype();
		if (proto != null && proto.handlePrototypePut(propId, this, value, true)) {
			return;
		}
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + SymbolTable.name(propId) + ", object is not extensible");
		}
		putDoubleSlow(propId, value);
	}

	//endregion
	//region 查询与删除 API

	public boolean has(int propId) {
		if (hasOwn(propId)) {
			return true;
		}
		JSObject proto = getPrototype();
		return proto != null && propId >= 0 && proto.has(propId);
	}

	public boolean has(String key) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		if (symId == SymbolTable.NO_SYMBOL) {
			JSObject proto = getPrototype();
			return proto != null && proto.has(key);
		}
		return has(symId);
	}

	public boolean hasOwn(int propId) {
		if (propId < 0) return false;
		int offset = shape.getOffset(propId);
		return offset >= 0 && (isDoubleSlot(offset) || getRawObjectSlot(offset) != NOT_FOUND);
	}

	public boolean hasOwn(String key) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		return symId != SymbolTable.NO_SYMBOL && hasOwn(symId);
	}

	public void setScopeVar(String key, Object value) {
		if (hasOwn(key)) {
			put(key, value);
			return;
		}
		JSObject proto = getPrototype();
		if (proto != null && !proto.isObjectPrototype()) {
			proto.setScopeVar(key, value);
		} else {
			put(key, value);
		}
	}

	public boolean has(JSSymbol sym) {
		return sym != null && has(sym.getSymbolId());
	}

	public Object get(JSSymbol sym) {
		return sym != null ? get(sym.getSymbolId()) : JSUndefined.INSTANCE;
	}

	public void put(JSSymbol sym, Object value) {
		if (sym != null) {
			put(sym.getSymbolId(), value);
		}
	}

	public boolean hasOwnProperty(JSSymbol sym) {
		return sym != null && hasOwnProperty(sym.getSymbolId());
	}

	public void delete(JSSymbol sym) {
		if (sym != null) {
			delete(sym.getSymbolId());
		}
	}

	public boolean hasOwnProperty(String key) {
		return hasOwn(key);
	}

	public boolean hasOwnProperty(int propId) {
		return hasOwn(propId);
	}

	public void delete(int propId) {
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			if (!shape.isConfigurable(offset)) {
				return;
			}
			int     n        = shape.propertyCount;
			JSShape newShape = shape.removeProperty(offset);
			for (int i = offset; i < n - 1; i++) {
				moveSlot(i + 1, i);
			}
			clearSlot(n - 1);
			setShape(newShape);
			onStructuralOrPropertyChange();
		}
	}

	private void moveSlot(int from, int to) {
		if (isDoubleSlot(from)) {
			setDoubleSlot(to, getDoubleSlot(from));
		} else {
			setSlot(to, getRawObjectSlot(from));
		}
	}

	private void clearSlot(int idx) {
		if ((idx & -IN_OBJECT_FIELD_COUNT) == 0) {
			if (isDoubleSlot64Bit(idx)) {
				clearDoubleMask64Bit(idx);
				clearPrimSlot(idx);
			}
			UNSAFE.putReference(this, objSlotOffset(idx), null);
		} else {
			clearSlotSlow(idx);
		}
	}

	private void clearSlotSlow(int idx) {
		if (idx < 0) return;
		clearDoubleMask(idx);
		clearPrimSlot(idx);
		Extra    ex0 = extra;
		Object[] of0 = ex0 == null ? null : ex0.overflowObj;
		if (of0 != null && idx - IN_OBJECT_FIELD_COUNT < of0.length) {
			of0[idx - IN_OBJECT_FIELD_COUNT] = null;
		}
	}

	public void delete(String key) {
		int symId = SymbolTable.lookupId(key); // key 为 null 返回 NO_SYMBOL
		if (symId != SymbolTable.NO_SYMBOL) {
			delete(symId);
		}
	}

	//endregion
	//region 反射与遍历 API (仅过滤 NOT_FOUND，保留 undefined 属性)

	public Set<String> keys() {
		int count = shape.propertyCount;
		if (count == 0) {
			return Collections.emptySet();
		}

		Set<String> activeKeys = new LinkedHashSet<>(count);
		for (int i = 0; i < count; i++) {
			if (shape.isEnumerable(i)) {
				int    keyId = shape.getKeyId(i);
				String name  = SymbolTable.name(keyId);
				if (name != null && !JSSymbol.isSymbolKey(name)) {
					activeKeys.add(name);
				}
			}
		}
		return activeKeys;
	}

	public Set<String> getOwnPropertyNames() {
		int count = shape.propertyCount;
		if (count == 0) {
			return Collections.emptySet();
		}

		Set<String> allKeys = new LinkedHashSet<>(count);
		for (int i = 0; i < count; i++) {
			int    keyId = shape.getKeyId(i);
			String name  = SymbolTable.name(keyId);
			if (name != null && !JSSymbol.isSymbolKey(name)) {
				allKeys.add(name);
			}
		}
		return allKeys;
	}

	public List<JSSymbol> getOwnPropertySymbols() {
		int count = shape.propertyCount;
		if (count == 0) {
			return Collections.emptyList();
		}

		List<JSSymbol> symbols = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			int    keyId = shape.getKeyId(i);
			String name  = SymbolTable.name(keyId);
			if (JSSymbol.isSymbolKey(name)) { /* 包括name != null */
				JSSymbol sym = JSSymbol.fromKey(name);
				if (sym != null) symbols.add(sym);
			}
		}
		return symbols;
	}

	public Map<String, Object> getProperties() {
		int count = shape.propertyCount;
		if (count == 0) {
			return Collections.emptyMap();
		}

		Map<String, Object> map = new LinkedHashMap<>(count);
		for (int i = 0; i < count; i++) {
			if (!shape.isEnumerable(i)) continue;
			int    keyId = shape.getKeyId(i);
			String name  = SymbolTable.name(keyId);
			if (name == null || JSSymbol.isSymbolKey(name)) continue;
			if (isDoubleSlot(i)) {
				map.put(name, getBoxedDouble(i));
			} else {
				Object raw = getRawObjectSlot(i);
				if (shape.hasAccessors && (shape.getSlotType(i) & JSShape.FLAG_ACCESSOR) != 0 && raw instanceof PropertyAccessor acc) {
					map.put(name, acc.callGetter(realm, this));
				} else {
					map.put(name, raw);
				}
			}
		}
		return map;
	}

	private static final ThreadLocal<Set<JSObject>> TO_STRING_VISITING = ThreadLocal.withInitial(() -> Collections.newSetFromMap(new IdentityHashMap<>()));

	@Override
	public String toString() {
		Set<JSObject> visiting = TO_STRING_VISITING.get();
		if (!visiting.add(this)) {
			return "[Circular]";
		}
		try {
			StringBuilder sb    = new StringBuilder("{");
			boolean       first = true;
			for (String key : keys()) {
				if (!first) sb.append(", ");
				first = false;
				sb.append(key).append(": ").append(get(key));
			}
			sb.append("}");
			return sb.toString();
		} finally {
			visiting.remove(this);
			if (visiting.isEmpty()) {
				TO_STRING_VISITING.remove(); // 释放线程局部 Map，避免长期常驻线程池
			}
		}
	}
	//endregion
}