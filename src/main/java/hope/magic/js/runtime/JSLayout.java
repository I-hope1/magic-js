package hope.magic.js.runtime;

import hope.magic.runtime.*;
import jdk.internal.misc.Unsafe;

/**
 * 对象槽位布局（Layout）：把「属性键 -> 槽位 offset」的布局信息从 {@link JSShape} 中隔离出来。
 *
 * <p>设计要点（与 JSShape 的分工）：</p>
 * <ul>
 *   <li><b>JSShape 只保留迁移树与冻结/可扩展状态</b>：id、parent、rootShape、extensible、迁移缓存。</li>
 *   <li><b>Layout 承载键与类型</b>：前 {@value #INLINE_CAPACITY} 个键内联为纯根链上的 final 字段
 *       {@code k0..k7}（基类非虚、线性寻址），槽位类型用**单个 long** 位压缩（每槽 8 位），
 *       超过 {@value #INLINE_CAPACITY} 的部分才用溢出数组。</li>
 *   <li><b>Layout 驻留（interned）</b>：布局按「父布局 + (键, 类型) 追加」与「槽位类型更新」两种迁移
 *       分别缓存（单迁移内联 + 多迁移 COW 哈希表），因此属性集合相同的 shape（preventExtensions /
 *       seal / 冻结副本、不同 prototype 的同类对象）共享同一个 Layout 实例，不再重复复制数组。</li>
 * </ul>
 *
 * <p>红线：{@code offset} 仍严格等于属性插入序号（0,1,2,...），与 JSObject 的 in-object 槽位、FastAccessor
 * 的扁平直读强耦合，不允许出现「跳跃」或「重排」。</p>
 */
public final class JSLayout {
	public static final int INLINE_CAPACITY = 8;
	private static final int INLINE_MASK     = -INLINE_CAPACITY;

	private static final Unsafe UNSAFE = Unsafe.getUnsafe();

	/** k0..k7 在 JSLayout 中的真实字段偏移（线性寻址用）。 */
	public static final long[] K_OFFSETS = new long[INLINE_CAPACITY];

	static {
		try {
			if (!Magic.isInstalled()) Magic.install();
			for (int i = 0; i < INLINE_CAPACITY; i++) {
				K_OFFSETS[i] = LinkerHelper.getFieldOffset(JSLayout.class, "k" + i);
				if (i < 4) BootStableHolder.SHAPE_KEY_OFFSETS[i] = K_OFFSETS[i];
			}
		} catch (Throwable t) {
			throw new ExceptionInInitializerError(t);
		}
	}

	/** 空布局（ROOT shape 使用）。 */
	public static final JSLayout EMPTY = new JSLayout();

	public final int  count;
	public final int  k0, k1, k2, k3, k4, k5, k6, k7;
	/** 前 8 槽位类型按每槽 8 位小端打包（单 long，免疫 JVM 字段重排）。 */
	public final long types;
	public final int[]  extraKeys;
	public final byte[] extraTypes;

	// 追加迁移缓存（append: 键+类型）
	private volatile int                   appendKey   = -1;
	private volatile JSLayout              appendTrans;
	private volatile IntObjectMap<JSLayout> appendMulti;
	// 类型更新迁移缓存（withType: offset+新类型）
	private volatile int                   updateKey   = -1;
	private volatile JSLayout              updateTrans;
	private volatile IntObjectMap<JSLayout> updateMulti;
	// 批量冻结/封印迁移缓存
	private volatile JSLayout sealed;
	private volatile JSLayout frozen;

	private JSLayout() {
		this.count = 0;
		this.k0 = this.k1 = this.k2 = this.k3 = this.k4 = this.k5 = this.k6 = this.k7 = -1;
		this.types = 0L;
		this.extraKeys = null;
		this.extraTypes = null;
	}

	private JSLayout(JSLayout parent, int propId, byte propType) {
		int c = parent.count;
		this.count = c + 1;
		// 纯根链：每个新键落在 count-1 的位置，旧键沿用父布局
		this.k0 = (count == 1) ? propId : parent.k0;
		this.k1 = (count == 2) ? propId : parent.k1;
		this.k2 = (count == 3) ? propId : parent.k2;
		this.k3 = (count == 4) ? propId : parent.k3;
		this.k4 = (count == 5) ? propId : parent.k4;
		this.k5 = (count == 6) ? propId : parent.k5;
		this.k6 = (count == 7) ? propId : parent.k6;
		this.k7 = (count == INLINE_CAPACITY) ? propId : parent.k7;

		long t = parent.types;
		if (count <= INLINE_CAPACITY) {
			int shift = (count - 1) << 3;
			t = (t & ~(0xFFL << shift)) | ((propType & 0xFFL) << shift);
		}
		this.types = t;

		if (count <= INLINE_CAPACITY) {
			this.extraKeys = null;
			this.extraTypes = null;
		} else {
			int    len = count - INLINE_CAPACITY;
			int[]  ek  = new int[len];
			byte[] et  = new byte[len];
			if (parent.extraKeys != null) {
				System.arraycopy(parent.extraKeys, 0, ek, 0, parent.extraKeys.length);
				System.arraycopy(parent.extraTypes, 0, et, 0, parent.extraTypes.length);
			}
			ek[len - 1] = propId;
			et[len - 1] = propType;
			this.extraKeys = ek;
			this.extraTypes = et;
		}
	}

	/** 显式布局构造（内建 prototype 等一次性烘焙用，调用方负责驻留）。 */
	public static JSLayout of(int[] propIds, byte[] types) {
		JSLayout cur = EMPTY;
		for (int i = 0; i < propIds.length; i++) {
			cur = cur.append(propIds[i], types[i]);
		}
		return cur;
	}

	private JSLayout(JSLayout src, long newTypes, byte[] newExtraTypes) {
		this.count = src.count;
		this.k0 = src.k0;
		this.k1 = src.k1;
		this.k2 = src.k2;
		this.k3 = src.k3;
		this.k4 = src.k4;
		this.k5 = src.k5;
		this.k6 = src.k6;
		this.k7 = src.k7;
		this.types = newTypes;
		this.extraKeys = src.extraKeys;
		this.extraTypes = newExtraTypes;
	}

	//region 键/类型查询（线性寻址）

	/** propId -> offset；未命中返回 -1。热路径不做负数校验（调用方契约）。 */
	public int offsetOf(int propId) {
		if (k0 == propId) return 0;
		if (k1 == propId) return 1;
		if (k2 == propId) return 2;
		if (k3 == propId) return 3;
		if (count <= 4) return -1;
		if (k4 == propId) return 4;
		if (k5 == propId) return 5;
		if (k6 == propId) return 6;
		if (k7 == propId) return 7;
		int[] ek = extraKeys;
		if (ek == null) return -1;
		for (int i = 0; i < ek.length; i++) {
			if (ek[i] == propId) return i + INLINE_CAPACITY;
		}
		return -1;
	}

	/** offset -> 槽位类型字节。 */
	public byte typeAt(int offset) {
		if ((offset & INLINE_MASK) == 0) {
			return (byte) (this.types >>> (offset << 3));
		}
		int    i  = offset - INLINE_CAPACITY;
		byte[] et = extraTypes;
		return (et != null && i >= 0 && i < et.length) ? et[i] : JSShape.TYPE_UNKNOWN;
	}

	/** offset -> 属性键 id（前 8 槽位走 Unsafe 平直读取）。 */
	public int keyAt(int offset) {
		if ((offset & INLINE_MASK) == 0) {
			return UNSAFE.getInt(this, K_OFFSETS[offset]);
		}
		int   i  = offset - INLINE_CAPACITY;
		int[] ek = extraKeys;
		return (ek != null && i >= 0 && i < ek.length) ? ek[i] : SymbolTable.NO_SYMBOL;
	}

	//endregion

	//region 迁移（驻留）

	public JSLayout append(int propId, byte type) {
		int encoded = JSShape.encodeKey(propId, type);
		if (this.appendKey == encoded) {
			JSLayout t = this.appendTrans;
			if (t != null) return t;
		}
		return appendSlow(encoded, propId, type);
	}

	private JSLayout appendSlow(int encoded, int propId, byte type) {
		IntObjectMap<JSLayout> multi = this.appendMulti;
		if (multi != null) {
			JSLayout cached = multi.get(encoded);
			if (cached != null) return cached;
		}
		return appendSync(encoded, propId, type);
	}

	private synchronized JSLayout appendSync(int encoded, int propId, byte type) {
		if (this.appendKey == encoded && this.appendTrans != null) return this.appendTrans;
		if (this.appendMulti != null) {
			JSLayout cached = this.appendMulti.get(encoded);
			if (cached != null) return cached;
		}
		JSLayout next = new JSLayout(this, propId, type);
		if (this.appendTrans == null && this.appendMulti == null) {
			this.appendTrans = next;
			this.appendKey = encoded;
			return next;
		}
		IntObjectMap<JSLayout> map;
		if (this.appendMulti == null) {
			map = new IntObjectMap<>();
			map.put(this.appendKey, this.appendTrans);
		} else {
			map = this.appendMulti.copy();
		}
		map.put(encoded, next);
		this.appendMulti = map;
		return next;
	}

	public JSLayout withType(int offset, byte newType) {
		int encoded = JSShape.encodeUpdateKey(offset, newType);
		if (this.updateKey == encoded) {
			JSLayout t = this.updateTrans;
			if (t != null) return t;
		}
		return withTypeSlow(encoded, offset, newType);
	}

	private JSLayout withTypeSlow(int encoded, int offset, byte newType) {
		IntObjectMap<JSLayout> multi = this.updateMulti;
		if (multi != null) {
			JSLayout cached = multi.get(encoded);
			if (cached != null) return cached;
		}
		return withTypeSync(encoded, offset, newType);
	}

	private synchronized JSLayout withTypeSync(int encoded, int offset, byte newType) {
		if (this.updateKey == encoded && this.updateTrans != null) return this.updateTrans;
		if (this.updateMulti != null) {
			JSLayout cached = this.updateMulti.get(encoded);
			if (cached != null) return cached;
		}
		if (offset < 0 || offset >= count || typeAt(offset) == newType) return this;

		long t = this.types;
		byte[] newExtra = this.extraTypes;
		if ((offset & INLINE_MASK) == 0) {
			int shift = offset << 3;
			t = (t & ~(0xFFL << shift)) | ((newType & 0xFFL) << shift);
		} else {
			int i = offset - INLINE_CAPACITY;
			if (newExtra == null || i < 0 || i >= newExtra.length) return this;
			newExtra = newExtra.clone();
			newExtra[i] = newType;
		}
		JSLayout next = new JSLayout(this, t, newExtra);
		if (this.updateTrans == null && this.updateMulti == null) {
			this.updateTrans = next;
			this.updateKey = encoded;
			return next;
		}
		IntObjectMap<JSLayout> map;
		if (this.updateMulti == null) {
			map = new IntObjectMap<>();
			map.put(this.updateKey, this.updateTrans);
		} else {
			map = this.updateMulti.copy();
		}
		map.put(encoded, next);
		this.updateMulti = map;
		return next;
	}

	/** seal(): 所有槽位加 NOT_CONFIGURABLE 标志。 */
	public JSLayout seal() {
		JSLayout cached = this.sealed;
		if (cached != null) return cached;
		synchronized (this) {
			if (this.sealed != null) return this.sealed;
			this.sealed = applyFlags(false);
			return this.sealed;
		}
	}

	/** freeze(): 再加 NOT_WRITABLE（访问器属性除外）。 */
	public JSLayout freeze() {
		JSLayout cached = this.frozen;
		if (cached != null) return cached;
		synchronized (this) {
			if (this.frozen != null) return this.frozen;
			this.frozen = applyFlags(true);
			return this.frozen;
		}
	}

	private JSLayout applyFlags(boolean alsoNotWritable) {
		long t = this.types;
		int  inlineCount = Math.min(count, INLINE_CAPACITY);
		for (int i = 0; i < inlineCount; i++) {
			int  shift = i << 3;
			byte v     = (byte) ((t >>> shift) & 0xFFL);
			v |= JSShape.FLAG_NOT_CONFIGURABLE;
			if (alsoNotWritable && (v & JSShape.FLAG_ACCESSOR) == 0) {
				v |= JSShape.FLAG_NOT_WRITABLE;
			}
			t = (t & ~(0xFFL << shift)) | ((v & 0xFFL) << shift);
		}
		byte[] newExtra = this.extraTypes;
		if (newExtra != null) {
			newExtra = newExtra.clone();
			for (int i = 0; i < newExtra.length; i++) {
				byte v = (byte) (newExtra[i] | JSShape.FLAG_NOT_CONFIGURABLE);
				if (alsoNotWritable && (v & JSShape.FLAG_ACCESSOR) == 0) {
					v |= JSShape.FLAG_NOT_WRITABLE;
				}
				newExtra[i] = v;
			}
		}
		return new JSLayout(this, t, newExtra);
	}

	//endregion
}
