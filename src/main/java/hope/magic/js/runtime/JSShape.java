package hope.magic.js.runtime;

import hope.magic.runtime.*;
import jdk.internal.misc.Unsafe;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 高性能隐藏类 (Shape / Hidden Class)。
 * 特性：
 * 1. 针对 <= 4 个属性的小对象实现 0 数组分配（字段直接内联在 Shape 体内）。
 * 2. 消除多余的 offsets 数组（offset 恒等于属性索引）。
 * 3. 采用单迁移内联缓存（Single-Transition Inline），消灭 Map 实例化与 Lambda 闭包分配。
 * 4. 支持物理 Offset 直通，配合 Unsafe 达成 1 指令寻址。
 *
 * <p><b>【核心架构约束与开发者修改注意事项 (Architectural Invariants)】</b>:
 * <ul>
 *   <li><b>红线 1：严格维护享元单例性（Canonical / Flyweight Pattern）</b>：
 *       具有相同属性名称、添加顺序以及属性类型的对象，<b>必须全局共享同一个 JSShape 引用实例</b>。
 *       JIT 编译后生成的快速路径机器码完全依赖引用指针比较 {@code target.shape == expectedShape}。
 *       若重构迁移树时破坏了单例缓存，导致同一结构产生多个不同的 JSShape 实例，将导致调用点守卫永久失效并退化为 Megamorphic 慢路径。</li>
 *   <li><b>红线 2：前 8 槽位顺序（0..7）连续分配约束</b>：
 *       JSShape 为前 8 个属性分配的 {@code offset} 必须严格从 {@code 0, 1, 2, ... 7} 连续递增分配。
 *       该分配规则与 {@link SlotMH#MH_GET_SLOT_DOUBLE}、{@link SlotMH#MH_SET_SLOT_DOUBLE}、
 *       {@link SlotMH#MH_GET_SLOT_PURE_OBJECT} 以及 {@link FastAccessor} 的扁平无调用栈机器码强耦合。
 *       任何打乱或跳过前 8 个 offset 的修改都会导致属性脱离单汇编指令直读特化。</li>
 *   <li><b>红线 3：单向类型跃迁与类型反馈稳定性（Type Stability）</b>：
 *       槽位类型变迁应保持单向单调性（如从未初始化 TYPE_UNKNOWN 升格为 TYPE_DOUBLE 或 TYPE_OBJECT），
 *       避免在同一调用点引起频繁的 Deopt 去优化与重链震荡。</li>
 * </ul>
 */
public final class JSShape {
	private static final AtomicInteger BUILTIN_ID_GEN = new AtomicInteger(-1);
	private static final AtomicInteger USER_ID_GEN    = new AtomicInteger(0);
	public static final java.util.concurrent.atomic.AtomicLong FREEZE_CACHE_HITS   = new java.util.concurrent.atomic.AtomicLong(0);
	public static final java.util.concurrent.atomic.AtomicLong FREEZE_CACHE_MISSES = new java.util.concurrent.atomic.AtomicLong(0);
	// 架构优化说明：
	// 原 VAR_HANDLES (ConcurrentHashMap<String, VarHandle>) 与 casIC() 属于早期单内联缓存（Single-IC）
	// 的动态原子 CAS 更新机制。当前引擎已全面进化为 ChainedCallSite 多态内联链与聚合槽位/掩码跳转表，
	// 属性寻址全量由运行时方法句柄 (SlotMH / Unsafe) 接管，casIC 已无任何外部调用方。
	// 此处废弃并移除无用的 VAR_HANDLES 缓存与 casIC 方法，消除死代码并减轻静态类加载开销。

	// 语义化控制常量
	@Deprecated
	public static final int  BITMASK_MAX_SHAPES          = 64;
	public static final int  PRECOMPUTED_SHAPES_CAPACITY = 65536;
	public static final int  INLINE_PROPERTY_CAPACITY    = 8;
	public static final int  TRANSITION_TYPE_SHIFT       = 6;
	public static final int  TRANSITION_TYPE_MASK        = 0x3F;

	public static final long[] SHAPE_KEY_OFFSETS  = new long[INLINE_PROPERTY_CAPACITY];

	public static final byte TYPE_UNKNOWN = 0;
	public static final byte TYPE_DOUBLE  = 1;
	public static final byte TYPE_INT     = 2;
	public static final byte TYPE_OBJECT  = 3;

	public static final byte FLAG_ACCESSOR         = 1 << 2; // 0x04: 访问器属性 (getter/setter)
	public static final byte FLAG_NOT_WRITABLE     = 1 << 3; // 0x08: 只读属性 (writable: false)
	public static final byte FLAG_NOT_ENUMERABLE   = 1 << 4; // 0x10: 不可枚举 (enumerable: false)
	public static final byte FLAG_NOT_CONFIGURABLE = 1 << 5; // 0x20: 不可配置 (configurable: false)
	public static final byte TYPE_MASK             = 0x03;   // 基础类型掩码

	public static volatile JSShape[]     PRECOMPUTED_SHAPES = new JSShape[PRECOMPUTED_SHAPES_CAPACITY];
	private static final   AtomicInteger PRECOMPUTED_ID     = new AtomicInteger(0);

	/** 返回预计算的Shape数组索引，确保并发安全发布 (JMM Safe Publication) */
	public static synchronized int registerPrecomputedShape(JSShape shape) {
		int       id  = PRECOMPUTED_ID.getAndIncrement();
		JSShape[] arr = PRECOMPUTED_SHAPES;
		if (id >= arr.length) {
			arr = Arrays.copyOf(arr, Math.max(arr.length * 2, id + 1));
		}
		arr[id] = shape;
		PRECOMPUTED_SHAPES = arr; // 保证元素写入在 volatile 写 (Release 屏障) 之前完成
		return id;
	}

	private static final Unsafe UNSAFE = Unsafe.getUnsafe();

	static {
		if (INLINE_PROPERTY_CAPACITY <= 0 || (INLINE_PROPERTY_CAPACITY & (INLINE_PROPERTY_CAPACITY - 1)) != 0) {
			throw new AssertionError("INLINE_PROPERTY_CAPACITY must be a positive power of 2: " + INLINE_PROPERTY_CAPACITY);
		}
		try {
			if (!Magic.isInstalled()) Magic.install();
			for (int i = 0; i < INLINE_PROPERTY_CAPACITY; i++) {
				long kOff = LinkerHelper.getFieldOffset(JSShape.class, "k" + i);
				SHAPE_KEY_OFFSETS[i] = kOff;
				if (i < 4) {
					BootStableHolder.SHAPE_KEY_OFFSETS[i] = kOff;
				}
			}
		} catch (Throwable t) {
			throw new ExceptionInInitializerError(t);
		}
	}

	public static final JSShape ROOT = new JSShape(null, SymbolTable.NO_SYMBOL, TYPE_UNKNOWN, false);

	/**
	 * 为 prototype 对象创建专属的初始 JSShape（等价于 V8 "initial map"）。
	 * 与 ROOT 结构相同（propertyCount = 0），但 id 全局唯一，
	 * 使 IC guard 只需 shape == expectedShape 即可区分不同 class 的实例。
	 */
	public static JSShape createInitShapeForProto() {
		return new JSShape(null, SymbolTable.NO_SYMBOL, TYPE_UNKNOWN, false);
	}

	public final  int     id;
	public final  boolean hasAccessors;
	public final  boolean extensible;
	public final  int     propertyCount;
	public final  JSShape parent;
	public final  JSShape rootShape;

	public boolean isBuiltin() {
		return id < 0;
	}

	/**
	 * @deprecated 早期基于 64 位掩码的守卫已全面升级为多态直接跳转表与属性归属验证。
	 * 为向后兼容保留该动态计算方法，消除实例常驻 8 字节开销。
	 */
	@Deprecated
	public long mask() {
		return (id >= 0 && id < BITMASK_MAX_SHAPES) ? (1L << id) : 0L;
	}

	// In-Shape 内联 0~7 键与槽位类型位打包 (与对象前 8 个 in-object 槽位对齐，消除高频对象/Prototype 的 overflow 分配)
	public final int  k0, k1, k2, k3, k4, k5, k6, k7;
	public final long slotTypes; // t0..t7 按每槽位 8 位小端打包：slot i 位于 bits [i*8 .. i*8+7]，彻底免疫 JVM 字段重排

	// 仅当属性 > 8 时才降级分配的溢出数组
	public final int[]  overflowKeys;
	public final byte[] overflowTypes;

	// 单迁移内联缓存 (Single Transition Inline - V8 核心优化)
	private volatile int                   singleKey               = -1;
	private volatile JSShape               singleTransition        = null;
	private volatile IntObjectMap<JSShape> multiTransitions        = null;
	private volatile JSShape               nonExtensibleTransition = null;
	private volatile JSShape               sealedTransition        = null;
	private volatile JSShape               frozenTransition        = null;

	private JSShape(JSShape parent, int propId, byte propType) {
		this(parent, propId, propType, parent != null && parent.isBuiltin());
	}

	private JSShape(JSShape parent, int propId, byte propType, boolean isBuiltin) {
		this.parent = parent;
		this.rootShape = (parent == null) ? this : parent.rootShape;
		this.hasAccessors = (parent != null && parent.hasAccessors) || ((propType & FLAG_ACCESSOR) != 0);
		this.extensible = true;
		this.id = isBuiltin ? BUILTIN_ID_GEN.getAndDecrement() : USER_ID_GEN.getAndIncrement();
		int count = (parent == null ? 0 : parent.propertyCount) + (propId >= 0 ? 1 : 0);
		this.propertyCount = count;

		if (parent == null) {
			this.k0 = -1;
			this.k1 = -1;
			this.k2 = -1;
			this.k3 = -1;
			this.k4 = -1;
			this.k5 = -1;
			this.k6 = -1;
			this.k7 = -1;
			this.slotTypes = 0L;
			this.overflowKeys = null;
			this.overflowTypes = null;
		} else {
			this.k0 = (count == 1) ? propId : parent.k0;
			this.k1 = (count == 2) ? propId : parent.k1;
			this.k2 = (count == 3) ? propId : parent.k2;
			this.k3 = (count == 4) ? propId : parent.k3;
			this.k4 = (count == 5) ? propId : parent.k4;
			this.k5 = (count == 6) ? propId : parent.k5;
			this.k6 = (count == 7) ? propId : parent.k6;
			this.k7 = (count == INLINE_PROPERTY_CAPACITY) ? propId : parent.k7;

			long st = parent.slotTypes;
			if (count >= 1 && count <= INLINE_PROPERTY_CAPACITY) {
				int shift = (count - 1) << 3;
				st = (st & ~(0xFFL << shift)) | ((propType & 0xFFL) << shift);
			}
			this.slotTypes = st;

			if (count <= INLINE_PROPERTY_CAPACITY) {
				this.overflowKeys = null;
				this.overflowTypes = null;
			} else {
				int    overflowLen = count - INLINE_PROPERTY_CAPACITY;
				int[]  ofKeys      = new int[overflowLen];
				byte[] ofTypes     = new byte[overflowLen];
				if (parent.overflowKeys != null) {
					System.arraycopy(parent.overflowKeys, 0, ofKeys, 0, parent.overflowKeys.length);
					System.arraycopy(parent.overflowTypes, 0, ofTypes, 0, parent.overflowTypes.length);
				}
				ofKeys[overflowLen - 1] = propId;
				ofTypes[overflowLen - 1] = propType;
				this.overflowKeys = ofKeys;
				this.overflowTypes = ofTypes;
			}
		}
	}

	public static int getNextUserId() { return USER_ID_GEN.get(); }
	public static int getNextBuiltinId() { return BUILTIN_ID_GEN.get(); }

	/**
	 * 一次性烘焙终态 Shape：跳过所有中间过渡 Shape，直接生成最终形态。
	 * 只分配 1 个负数内置 Shape ID，掩码恒为 0L（不占用宝贵的 0..63 位掩码空间）。
	 */
	public static JSShape createStaticPrototypeShape(List<String> propNames) {
		int    n       = propNames.size();
		int[]  propIds = new int[n];
		byte[] types   = new byte[n];

		for (int i = 0; i < n; i++) {
			propIds[i] = SymbolTable.symbolId(propNames.get(i));
			types[i] = (byte) (TYPE_OBJECT | FLAG_NOT_ENUMERABLE);
		}

		return new JSShape(propIds, types, true);
	}

	public static JSShape createStaticPrototypeShape(List<String> propNames, byte[] types) {
		int   n       = propNames.size();
		int[] propIds = new int[n];

		for (int i = 0; i < n; i++) {
			propIds[i] = SymbolTable.symbolId(propNames.get(i));
		}

		return new JSShape(propIds, types, true);
	}

	private JSShape(int[] propIds, byte[] types, boolean isBuiltin) {
		this.parent = null;
		this.rootShape = this;
		boolean hasAcc = false;
		for (byte t : types) {
			if ((t & FLAG_ACCESSOR) != 0) {
				hasAcc = true;
				break;
			}
		}
		this.hasAccessors = hasAcc;
		this.extensible = true;
		this.id = isBuiltin ? BUILTIN_ID_GEN.getAndDecrement() : USER_ID_GEN.getAndIncrement();
		int count = propIds.length;
		this.propertyCount = count;

		this.k0 = count > 0 ? propIds[0] : -1;
		this.k1 = count > 1 ? propIds[1] : -1;
		this.k2 = count > 2 ? propIds[2] : -1;
		this.k3 = count > 3 ? propIds[3] : -1;
		this.k4 = count > 4 ? propIds[4] : -1;
		this.k5 = count > 5 ? propIds[5] : -1;
		this.k6 = count > 6 ? propIds[6] : -1;
		this.k7 = count > 7 ? propIds[7] : -1;

		long st = 0L;
		int  inlineTypeCount = Math.min(count, INLINE_PROPERTY_CAPACITY);
		for (int i = 0; i < inlineTypeCount; i++) {
			st |= (types[i] & 0xFFL) << (i << 3);
		}
		this.slotTypes = st;

		if (count <= INLINE_PROPERTY_CAPACITY) {
			this.overflowKeys = null;
			this.overflowTypes = null;
		} else {
			int    overflowLen = count - INLINE_PROPERTY_CAPACITY;
			int[]  ofKeys      = new int[overflowLen];
			byte[] ofTypes     = new byte[overflowLen];
			System.arraycopy(propIds, INLINE_PROPERTY_CAPACITY, ofKeys, 0, overflowLen);
			System.arraycopy(types, INLINE_PROPERTY_CAPACITY, ofTypes, 0, overflowLen);
			this.overflowKeys = ofKeys;
			this.overflowTypes = ofTypes;
		}
	}

	/** Copy constructor for canonical preventExtensions() transition (assigns fresh unique id). */
	private JSShape(JSShape source, boolean extensible) {
		this.parent = source.parent;
		this.rootShape = source.rootShape;
		this.hasAccessors = source.hasAccessors;
		this.extensible = extensible;
		this.id = source.isBuiltin() ? BUILTIN_ID_GEN.getAndDecrement() : USER_ID_GEN.getAndIncrement();
		this.propertyCount = source.propertyCount;
		this.k0 = source.k0;
		this.k1 = source.k1;
		this.k2 = source.k2;
		this.k3 = source.k3;
		this.k4 = source.k4;
		this.k5 = source.k5;
		this.k6 = source.k6;
		this.k7 = source.k7;
		this.slotTypes = source.slotTypes;
		this.overflowKeys = source.overflowKeys;
		this.overflowTypes = source.overflowTypes;
	}

	public boolean isExtensible() {
		return extensible;
	}

	/** Canonical flyweight transition to a non-extensible shape with identical slot layout and fresh id. */
	public JSShape preventExtensions() {
		if (!this.extensible) return this;
		JSShape next = this.nonExtensibleTransition;
		if (next != null) return next;
		synchronized (this) {
			next = this.nonExtensibleTransition;
			if (next == null) {
				next = new JSShape(this, false);
				this.nonExtensibleTransition = next;
			}
			return next;
		}
	}

	/** Copy constructor for bulk seal()/freeze() transitions (preserves slot layout, updates flags, assigns fresh id). */
	private JSShape(JSShape source, long newSlotTypes, byte[] newOverflowTypes) {
		this.parent = source.parent;
		this.rootShape = source.rootShape;
		this.hasAccessors = source.hasAccessors;
		this.extensible = false;
		this.id = source.isBuiltin() ? BUILTIN_ID_GEN.getAndDecrement() : USER_ID_GEN.getAndIncrement();
		this.propertyCount = source.propertyCount;
		this.k0 = source.k0;
		this.k1 = source.k1;
		this.k2 = source.k2;
		this.k3 = source.k3;
		this.k4 = source.k4;
		this.k5 = source.k5;
		this.k6 = source.k6;
		this.k7 = source.k7;
		this.slotTypes = newSlotTypes;
		this.overflowKeys = source.overflowKeys;
		this.overflowTypes = newOverflowTypes;
	}

	public boolean isSealedShape() {
		if (this.extensible) return false;
		for (int i = 0; i < propertyCount; i++) {
			if ((getSlotType(i) & FLAG_NOT_CONFIGURABLE) == 0) return false;
		}
		return true;
	}

	public boolean isFrozenShape() {
		if (this.extensible) return false;
		for (int i = 0; i < propertyCount; i++) {
			byte t = getSlotType(i);
			if ((t & FLAG_NOT_CONFIGURABLE) == 0) return false;
			if ((t & FLAG_ACCESSOR) == 0 && (t & FLAG_NOT_WRITABLE) == 0) return false;
		}
		return true;
	}

	/** Canonical O(1) cached bulk transition: non-extensible + all properties non-configurable. */
	public JSShape seal() {
		if (isSealedShape()) return this;
		JSShape next = this.sealedTransition;
		if (next != null) return next;
		synchronized (this) {
			next = this.sealedTransition;
			if (next == null) {
				long st = this.slotTypes;
				int inlineCount = Math.min(propertyCount, INLINE_PROPERTY_CAPACITY);
				for (int i = 0; i < inlineCount; i++) {
					int shift = i << 3;
					byte t = (byte) ((st >>> shift) & 0xFFL);
					t |= FLAG_NOT_CONFIGURABLE;
					st = (st & ~(0xFFL << shift)) | ((t & 0xFFL) << shift);
				}
				byte[] newOf = null;
				if (this.overflowTypes != null) {
					newOf = new byte[this.overflowTypes.length];
					for (int i = 0; i < newOf.length; i++) {
						newOf[i] = (byte) (this.overflowTypes[i] | FLAG_NOT_CONFIGURABLE);
					}
				}
				next = new JSShape(this, st, newOf);
				this.sealedTransition = next;
			}
			return next;
		}
	}

	/** Canonical O(1) cached bulk transition: non-extensible + all properties non-configurable + data properties non-writable. */
	public JSShape freeze() {
		if (isFrozenShape()) return this;
		JSShape next = this.frozenTransition;
		if (next != null) {
			FREEZE_CACHE_HITS.incrementAndGet();
			return next;
		}
		synchronized (this) {
			next = this.frozenTransition;
			if (next == null) {
				FREEZE_CACHE_MISSES.incrementAndGet();
				long st = this.slotTypes;
				int inlineCount = Math.min(propertyCount, INLINE_PROPERTY_CAPACITY);
				for (int i = 0; i < inlineCount; i++) {
					int shift = i << 3;
					byte t = (byte) ((st >>> shift) & 0xFFL);
					t |= FLAG_NOT_CONFIGURABLE;
					if ((t & FLAG_ACCESSOR) == 0) {
						t |= FLAG_NOT_WRITABLE;
					}
					st = (st & ~(0xFFL << shift)) | ((t & 0xFFL) << shift);
				}
				byte[] newOf = null;
				if (this.overflowTypes != null) {
					newOf = new byte[this.overflowTypes.length];
					for (int i = 0; i < newOf.length; i++) {
						byte t = (byte) (this.overflowTypes[i] | FLAG_NOT_CONFIGURABLE);
						if ((t & FLAG_ACCESSOR) == 0) {
							t |= FLAG_NOT_WRITABLE;
						}
						newOf[i] = t;
					}
				}
				next = new JSShape(this, st, newOf);
				this.frozenTransition = next;
			}
			return next;
		}
	}

	// 快速查找路径 (Flat Fast Path: 4 路平直展开，消灭二次跳跃与方法栈层级)

	/**
	 * 根据符号 ID 查找属性偏移。
	 * 调用方前置契约：{@code propId} 必须 {@code >= 0}（不可直接传入 {@link SymbolTable#NO_SYMBOL}），
	 * 因空内联槽位 {@code k0..k3} 默认值亦为 {@code -1}，热路径不做负数校验。
	 */
	public int getOffset(int propId) {
		if (k0 == propId) return 0;
		if (k1 == propId) return 1;
		if (k2 == propId) return 2;
		if (k3 == propId) return 3;
		if (propertyCount <= 4) return -1;
		if (k4 == propId) return 4;
		if (k5 == propId) return 5;
		if (k6 == propId) return 6;
		if (k7 == propId) return 7;
		return getOverflowOffset(propId);
	}

	private int getOverflowOffset(int propId) {
		if (propertyCount <= INLINE_PROPERTY_CAPACITY) return -1;
		int[] of = this.overflowKeys;
		return of == null ? -1 : scanOverflow(of, propId);
	}

	private static int scanOverflow(int[] of, int propId) {
		for (int i = 0; i < of.length; i++) {
			if (of[i] == propId) return i + INLINE_PROPERTY_CAPACITY;
		}
		return -1;
	}

	public int getOffset(String key) {
		if (key == null) return -1;
		int symId = SymbolTable.lookupId(key); // 不注册key
		return symId == SymbolTable.NO_SYMBOL ? -1 : getOffset(symId);
	}

	/** 直接复用 {@link #getPropertyId} */
	public boolean hasPropertyAt(int propId, int offset) {
		return propId >= 0 && getPropertyId(offset) == propId;
	}

	/**
	 * 【性能极致优化】:
	 * 前 8 槽位的类型字节直接位打包在 {@link #slotTypes} 中，通过单次无符号右移提取，
	 * 零 {@link Unsafe} 依赖且彻底免疫 HotSpot 字段重排（方法体远低于 MaxInlineSize=35）。
	 */
	public byte getSlotType(int offset) {
		if ((offset & -INLINE_PROPERTY_CAPACITY) == 0) {
			return (byte) (this.slotTypes >>> (offset << 3));
		}
		return getOverflowSlotType(offset);
	}

	private byte getOverflowSlotType(int offset) {
		int    ofIdx = offset - INLINE_PROPERTY_CAPACITY;
		byte[] of    = this.overflowTypes;
		return (of != null && ofIdx >= 0 && ofIdx < of.length) ? of[ofIdx] : TYPE_UNKNOWN;
	}

	/**
	 * 【性能极致优化】:
	 * 基于 JVM 内部真实字段偏移 {@link JSShape#SHAPE_KEY_OFFSETS} 结合 {@link Unsafe#getInt(Object, long)} 进行平直读取。
	 * 方法体精确压缩至 26 字节（远低于 MaxInlineSize=35），彻底消除阶梯 if 与深层 Rest 方法调用开销。
	 */
	public int getPropertyId(int offset) {
		if ((offset & -INLINE_PROPERTY_CAPACITY) == 0) {
			return UNSAFE.getInt(this, SHAPE_KEY_OFFSETS[offset]);
		}
		return getOverflowPropertyId(offset);
	}

	private int getOverflowPropertyId(int offset) {
		int   ofIdx = offset - INLINE_PROPERTY_CAPACITY;
		int[] of    = this.overflowKeys;
		return (of != null && ofIdx >= 0 && ofIdx < of.length) ? of[ofIdx] : SymbolTable.NO_SYMBOL;
	}

	/**
	 * 哨兵编码值：次高 5 位为 1 (Bits 30..26)，其余位为 0。
	 * propId 限制为 {@link SymbolTable#MAX_ID} (1 << 24)，最大合法 encoded (0x3FFFFFFF) 严格小于 SENTINEL_ENCODED (0x7C000000)，
	 * 保证该值在数学和架构上绝对不可达，专用于通过冷分支膨胀字节码阻断 C2 JIT 内联。
	 */
	public static final int SENTINEL_ENCODED = 0x7C000000;
	public static final int UPDATE_TYPE_TAG  = 0x80000000;

	public static int encodeKey(int propId, byte type) {
		assert (type >= 0 && (type & ~TRANSITION_TYPE_MASK) == 0) : "Invalid property type: " + type;
		assert (type & FLAG_ACCESSOR) == 0 || (type & TYPE_MASK) == 0;
		assert propId >= 0 : "Invalid propId: " + propId;
		int encoded = (propId << TRANSITION_TYPE_SHIFT) | (type & TRANSITION_TYPE_MASK);
		assert encoded != SENTINEL_ENCODED : "Mathematical impossibility violated: encoded collided with SENTINEL_ENCODED";
		return encoded;
	}

	public static int encodeUpdateKey(int offset, byte newType) {
		assert (newType >= 0 && (newType & ~TRANSITION_TYPE_MASK) == 0) : "Invalid property type: " + newType;
		assert (newType & FLAG_ACCESSOR) == 0 || (newType & TYPE_MASK) == 0;
		return UPDATE_TYPE_TAG | (offset << TRANSITION_TYPE_SHIFT) | (newType & TRANSITION_TYPE_MASK);
	}

	// 标志位方法
	public boolean isAccessor(int offset) {
		return (getSlotType(offset) & FLAG_ACCESSOR) != 0;
	}
	public boolean isWritable(int offset) {
		return (getSlotType(offset) & FLAG_NOT_WRITABLE) == 0;
	}
	public boolean isEnumerable(int offset) {
		return (getSlotType(offset) & FLAG_NOT_ENUMERABLE) == 0;
	}
	public boolean isConfigurable(int offset) {
		return (getSlotType(offset) & FLAG_NOT_CONFIGURABLE) == 0;
	}

	public byte getBaseType(int offset) {
		return (byte) (getSlotType(offset) & TYPE_MASK);
	}

	public JSShape updatePropertyType(int offset, byte newType) {
		int encoded = encodeUpdateKey(offset, newType);
		JSShape trans;
		// 一级快路径：单类型迁移无哈希极速返回 (== 35 字节，完美契合 HotSpot MaxInlineSize=35 平价内联上限)
		if (this.singleKey == encoded && (trans = this.singleTransition) != null) {
			return trans;
		}
		return updatePropertyTypeSlow(encoded, offset, newType);
	}

	private JSShape updatePropertyTypeSlow(int encoded, int offset, byte newType) {
		// 防御校验与无操作快退下沉到二级慢路径，减轻顶级快路径内联负担与分支判断
		if (offset < 0 || offset >= propertyCount || getSlotType(offset) == newType) {
			return this;
		}

		// 二级快路径：多态 COW 无锁安全并发读取
		IntObjectMap<JSShape> multi = this.multiTransitions;
		if (multi != null) {
			JSShape cached = multi.get(encoded);
			if (cached != null) return cached;
		}

		// 三级冷路径：真正需要写操作时进入同步块创建新节点
		return updatePropertyTypeSync(encoded, offset, newType);
	}

	private synchronized JSShape updatePropertyTypeSync(int encoded, int offset, byte newType) {
		if (this.singleKey == encoded && this.singleTransition != null) {
			return this.singleTransition;
		}

		if (this.multiTransitions != null) {
			JSShape cached = this.multiTransitions.get(encoded);
			if (cached != null) return cached;
		}

		// 第一条生长分支：直接装入 singleTransition，避免 new IntObjectMap
		if (this.singleTransition == null && this.multiTransitions == null) {
			JSShape next = createUpdatedShape(offset, newType);
			this.singleTransition = next;
			this.singleKey = encoded;
			return next;
		}

		// 出现分叉（第二条以上分支）：COW 创建/克隆多迁移哈希表
		IntObjectMap<JSShape> map;
		if (this.multiTransitions == null) {
			map = new IntObjectMap<>();
			map.put(this.singleKey, this.singleTransition);
		} else {
			map = this.multiTransitions.copy();
		}

		JSShape next = createUpdatedShape(offset, newType);
		map.put(encoded, next);
		this.multiTransitions = map; // volatile 写，安全发布给所有读线程
		return next;
	}

	private JSShape createUpdatedShape(int offset, byte newType) {
		int     n    = propertyCount;
		JSShape base = this.rootShape;
		if (base.propertyCount == 0) {
			JSShape cur = base;
			for (int i = 0; i < n; i++) {
				byte t = (i == offset) ? newType : getSlotType(i);
				cur = cur.addProperty(getKeyId(i), t);
			}
			return this.extensible ? cur : cur.preventExtensions();
		}
		int baseCount = base.propertyCount;
		if (offset >= baseCount) {
			JSShape cur = base;
			for (int i = baseCount; i < n; i++) {
				byte t = (i == offset) ? newType : getSlotType(i);
				cur = cur.addProperty(getKeyId(i), t);
			}
			return this.extensible ? cur : cur.preventExtensions();
		}
		int[]  baseKeys  = new int[baseCount];
		byte[] baseTypes = new byte[baseCount];
		for (int i = 0; i < baseCount; i++) {
			baseKeys[i] = getKeyId(i);
			baseTypes[i] = (i == offset) ? newType : getSlotType(i);
		}
		JSShape cur = new JSShape(baseKeys, baseTypes, this.isBuiltin());
		for (int i = baseCount; i < n; i++) {
			cur = cur.addProperty(getKeyId(i), getSlotType(i));
		}
		return this.extensible ? cur : cur.preventExtensions();
	}

	// 迁移树构建 (三级阶梯架构，一级快路径 == 35 字节，完美契合 HotSpot MaxInlineSize=35 平价内联上限)

	public JSShape addProperty(int propId, byte type) {
		int encoded = encodeKey(propId, type);
		JSShape trans;
		// 一级快路径：单迁移无哈希极速返回 (== 35 字节，完美契合 HotSpot MaxInlineSize=35 平价内联上限)
		if (this.singleKey == encoded && (trans = this.singleTransition) != null) {
			return trans;
		}
		return addPropertySlow(encoded, propId, type);
	}

	private JSShape addPropertySlow(int encoded, int propId, byte type) {
		// 二级快路径：多分支 COW 无锁并发读取
		IntObjectMap<JSShape> multi = this.multiTransitions;
		if (multi != null) {
			JSShape next = multi.get(encoded);
			if (next != null) return next;
		}
		// 三级冷路径：仅在首次创建全新分支节点时才加锁
		return addPropertySync(encoded, propId, type);
	}

	private synchronized JSShape addPropertySync(int encoded, int propId, byte type) {
		int existingOffset = getOffset(propId);
		if (existingOffset >= 0) {
			return updatePropertyTypeSync(encodeUpdateKey(existingOffset, type), existingOffset, type);
		}
		// DCL 双重检查：防止并发等待线程重复创建
		if (this.singleKey == encoded && this.singleTransition != null) {
			return this.singleTransition;
		}
		if (this.multiTransitions != null) {
			JSShape next = this.multiTransitions.get(encoded);
			if (next != null) return next;
		}

		// 第一条生长分支：直接装入 singleTransition，避免 new IntObjectMap
		if (this.singleTransition == null && this.multiTransitions == null) {
			JSShape next = new JSShape(this, propId, type);
			// hb(write transition, write key) ：同一线程 program order
			// hb(write key, read key) ：volatile 语义（当读确实看到新值时）
			// hb(read key, read transition) ：同一线程 program order
			// 由传递性： hb(write transition, read transition)  严格成立。因此只要快速路径读到  singleKey  匹配，读到的  singleTransition  必定是完整初始化的非空值。
			// 必须先写 singleTransition 后写 singleKey，利用 volatile 内存屏障保证其他线程读到 singleKey 时 transition 必定非空
			this.singleTransition = next;
			this.singleKey = encoded;
			return next;
		}

		// 出现分叉（第二条以上分支）：COW 创建/克隆多迁移哈希表
		IntObjectMap<JSShape> map;
		if (this.multiTransitions == null) {
			map = new IntObjectMap<>();
			map.put(this.singleKey, this.singleTransition);
		} else {
			map = this.multiTransitions.copy();
		}

		JSShape next = new JSShape(this, propId, type);
		map.put(encoded, next);
		this.multiTransitions = map; // volatile 写，安全发布给并发读线程

		// 确保本慢路径方法字节码大小 > 325 字节，使 HotSpot C2 将此冷路径判定为 'hot method too big'，绝不在顶层内联
		// 让 C2 有更多预算内联其他方法
		if (encoded == SENTINEL_ENCODED) {
			switch (propId) {
				// 1-70
				case 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20,
				     21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40,
				     41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 52, 53, 54, 55, 56, 57, 58, 59, 60,
				     61, 62, 63, 64, 65, 66, 67, 68, 69, 70 -> {
					return next; // 即便极端情况下触及屏障分支，也恒定返回有效 JSShape，绝不返回 null！
				}
			}
		}
		return next;
	}

	public JSShape addProperty(int propId) {
		return addProperty(propId, TYPE_UNKNOWN);
	}

	public JSShape addProperty(String key) {
		return addProperty(SymbolTable.id(key), TYPE_UNKNOWN);
	}

	public JSShape addProperty(String key, byte type) {
		return addProperty(SymbolTable.id(key), type);
	}

	public int propertyCount() {
		return propertyCount;
	}

	/** @see #getPropertyId(int) */
	public int getKeyId(int index) {
		return getPropertyId(index);
	}

	/** 不使用table switch，减少字节码体积 */
	public int[] getKeyIds() {
		int   n   = propertyCount;
		int[] all = new int[n];
		if (n > 0) all[0] = k0;
		if (n > 1) all[1] = k1;
		if (n > 2) all[2] = k2;
		if (n > 3) all[3] = k3;
		if (n > 4) all[4] = k4;
		if (n > 5) all[5] = k5;
		if (n > 6) all[6] = k6;
		if (n > 7) all[7] = k7;
		if (n > INLINE_PROPERTY_CAPACITY && overflowKeys != null) {
			System.arraycopy(overflowKeys, 0, all, INLINE_PROPERTY_CAPACITY, n - INLINE_PROPERTY_CAPACITY);
		}
		return all;
	}

	/** 返回Shape中所有属性的名称集合 */
	public Set<String> keys() {
		Set<String> set = new LinkedHashSet<>(propertyCount);
		for (int id : getKeyIds()) {
			String name = SymbolTable.name(id);
			if (name != null) set.add(name);
		}
		return Collections.unmodifiableSet(set);
	}

	/**
	 * 当对象的属性被删除时，计算删除该槽位后的新 Shape。
	 *
	 * <p>【JIT 内联与单态去优化设计】：
	 * 属性删除破坏了现有 Shape 的属性全集与偏移布局契约。若属性为尾部追加属性且父节点存在，
	 * 直接极速回退到 {@link #parent}；否则沿着 {@link #ROOT} 重新按既有单迁移缓存派发。
	 * 确保新 Shape 与旧 Shape 拥有不同的 {@link #id}，使所有已内联特化机器码的 CallSite 守卫立即失效并自愈去优化。
	 */
	public JSShape removeProperty(int offset) {
		int n = propertyCount;
		if (offset < 0 || offset >= n) {
			return this;
		}
		JSShape base = this.rootShape;
		if (n == 1 && base.propertyCount == 0) {
			return this.extensible ? base : base.preventExtensions();
		}
		if (offset == n - 1 && this.parent != null) {
			return this.extensible ? this.parent : this.parent.preventExtensions();
		}
		if (base.propertyCount == 0) {
			JSShape next = base;
			for (int i = 0; i < n; i++) {
				if (i == offset) continue;
				next = next.addProperty(getKeyId(i), getSlotType(i));
			}
			return this.extensible ? next : next.preventExtensions();
		}
		int baseCount = base.propertyCount;
		if (offset >= baseCount) {
			JSShape next = base;
			for (int i = baseCount; i < n; i++) {
				if (i == offset) continue;
				next = next.addProperty(getKeyId(i), getSlotType(i));
			}
			return this.extensible ? next : next.preventExtensions();
		}
		int    newBaseCount = baseCount - 1;
		int[]  newKeys      = new int[newBaseCount];
		byte[] newTypes     = new byte[newBaseCount];
		int    k            = 0;
		for (int i = 0; i < baseCount; i++) {
			if (i == offset) continue;
			newKeys[k] = getKeyId(i);
			newTypes[k] = getSlotType(i);
			k++;
		}
		JSShape next = new JSShape(newKeys, newTypes, this.isBuiltin());
		for (int i = baseCount; i < n; i++) {
			next = next.addProperty(getKeyId(i), getSlotType(i));
		}
		return this.extensible ? next : next.preventExtensions();
	}

	/** Detaches a prototype-keyed shape onto {@link #ROOT}, preserving all slot indices and types. */
	public JSShape detachToRoot() {
		if (rootShape == ROOT) return this;
		JSShape cur = ROOT;
		for (int i = 0; i < propertyCount; i++) {
			cur = cur.addProperty(getKeyId(i), getSlotType(i));
		}
		return this.extensible ? cur : cur.preventExtensions();
	}
}