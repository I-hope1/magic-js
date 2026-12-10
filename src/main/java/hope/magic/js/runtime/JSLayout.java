package hope.magic.js.runtime;

import hope.magic.runtime.*;

/**
 * {@code > INLINE_PROPERTY_CAPACITY} 属性的「溢出布局」：把原本每个 shape 各自复制的
 * {@code int[] overflowKeys} + {@code byte[] overflowTypes} 收拢为一个**驻留、可共享**的布局对象。
 *
 * <p>为什么要分层：</p>
 * <ul>
 *   <li><b>≤8 属性（绝大多数对象）保持在 shape 内联</b>：A1 扁平字段实测远优于 A2「壳 + int[]」
 *       （12.95 ns / 40 B vs 18.04 ns / 64 B），因此小对象**不**引入 layout 对象，热路径与 P14 完全一致。</li>
 *   <li><b>&gt;8 属性才拆出 Layout</b>：此时 k0..k7 仍留在 shape 内联（前 8 个 offset 的守卫/直读不变），
 *       只有溢出部分进 Layout。收益来自：① 连续过渡不再为每个中间 shape 复制溢出数组；
 *       ② seal/freeze 副本共享 keys 数组、只克隆 types（并缓存）；③ 相同溢出前缀的 shape 共享同一布局。</li>
 * </ul>
 *
 * <p>红线：offset 仍严格等于属性插入序号；溢出布局的第 i 项对应 offset = 8 + i。</p>
 */
public final class JSLayout {
	public static final int INLINE_CAPACITY = JSShape.INLINE_PROPERTY_CAPACITY;

	public final int[]  keys;
	public final byte[] types;

	// 追加迁移的单分支快路径（唯一热字段：分叉/封印才需要下面的惰性 Extra）
	private volatile int      appendKey = -1;
	private volatile JSLayout appendTrans;

	/**
	 * 冷缓存：多分支迁移表、seal()/freeze() 结果。绝大多数 >8 属性的 shape 只有单条迁移分支，
	 * 把这三个引用收进惰性分配的小对象，可把 JSLayout 从 ~48B 压到 ~32B
	 * （与 JSObject.Extra 同一套成功手段）。
	 */
	private static final class LayoutExtra {
		IntObjectMap<JSLayout> appendMulti;
		JSLayout               sealed;
		JSLayout               frozen;
	}

	private volatile LayoutExtra extra;

	private LayoutExtra extraForWrite() {
		LayoutExtra e = extra;
		if (e == null) {
			e = new LayoutExtra();
			extra = e;
		}
		return e;
	}

	JSLayout(int[] keys, byte[] types) {
		this.keys = keys;
		this.types = types;
	}

	public JSLayout(int firstKey, byte firstType) {
		this.keys = new int[]{firstKey};
		this.types = new byte[]{firstType};
	}

	public int size() {
		return keys.length;
	}

	/** 溢出内第 i 项（offset = 8 + i）的属性键。 */
	public int keyAt(int i) {
		return (i >= 0 && i < keys.length) ? keys[i] : SymbolTable.NO_SYMBOL;
	}

	/** 溢出内第 i 项（offset = 8 + i）的槽位类型字节。 */
	public byte typeAt(int i) {
		return (i >= 0 && i < types.length) ? types[i] : JSShape.TYPE_UNKNOWN;
	}

	/** 在溢出键列表中线性查找 propId（返回溢出下标，未命中 -1）。 */
	public int indexOf(int propId) {
		int[] k = keys;
		for (int i = 0; i < k.length; i++) {
			if (k[i] == propId) return i;
		}
		return -1;
	}

	/** 追加一个溢出属性；驻留（同 layout + 同键类型 复用同一 JSLayout）。 */
	public JSLayout append(int propId, byte type) {
		int encoded = JSShape.encodeKey(propId, type);
		if (this.appendKey == encoded) {
			JSLayout t = this.appendTrans;
			if (t != null) return t;
		}
		return appendSlow(encoded, propId, type);
	}

	private JSLayout appendSlow(int encoded, int propId, byte type) {
		LayoutExtra ex = this.extra;
		IntObjectMap<JSLayout> multi = ex == null ? null : ex.appendMulti;
		if (multi != null) {
			JSLayout cached = multi.get(encoded);
			if (cached != null) return cached;
		}
		return appendSync(encoded, propId, type);
	}

	private synchronized JSLayout appendSync(int encoded, int propId, byte type) {
		if (this.appendKey == encoded && this.appendTrans != null) return this.appendTrans;
		LayoutExtra ex = this.extra;
		if (ex != null && ex.appendMulti != null) {
			JSLayout cached = ex.appendMulti.get(encoded);
			if (cached != null) return cached;
		}
		int    n  = keys.length;
		int[]  nk = new int[n + 1];
		byte[] nt = new byte[n + 1];
		System.arraycopy(keys, 0, nk, 0, n);
		System.arraycopy(types, 0, nt, 0, n);
		nk[n] = propId;
		nt[n] = type;
		JSLayout next = new JSLayout(nk, nt);
		if (this.appendTrans == null && (ex == null || ex.appendMulti == null)) {
			this.appendTrans = next;
			this.appendKey = encoded;
			return next;
		}
		if (ex == null) {
			ex = extraForWrite();
		}
		IntObjectMap<JSLayout> map;
		if (ex.appendMulti == null) {
			map = new IntObjectMap<>();
			map.put(this.appendKey, this.appendTrans);
		} else {
			map = ex.appendMulti.copy();
		}
		map.put(encoded, next);
		ex.appendMulti = map;
		return next;
	}

	/** 重写溢出槽位类型（seal/freeze 用）：keys 共享，仅克隆 types，并按 seal/freeze 各自缓存。 */
	public JSLayout withFlags(boolean alsoNotWritable) {
		LayoutExtra e0     = this.extra;
		JSLayout    cached = (e0 == null) ? null : (alsoNotWritable ? e0.frozen : e0.sealed);
		if (cached != null) return cached;
		synchronized (this) {
			LayoutExtra ex = this.extra;
			cached = (ex == null) ? null : (alsoNotWritable ? ex.frozen : ex.sealed);
			if (cached == null) {
				byte[] nt = new byte[types.length];
				for (int i = 0; i < nt.length; i++) {
					byte v = types[i];
					v |= JSShape.FLAG_NOT_CONFIGURABLE;
					if (alsoNotWritable && (v & JSShape.FLAG_ACCESSOR) == 0) {
						v |= JSShape.FLAG_NOT_WRITABLE;
					}
					nt[i] = v;
				}
				cached = new JSLayout(keys, nt);
				LayoutExtra w = (ex == null) ? extraForWrite() : ex;
				if (alsoNotWritable) {
					w.frozen = cached;
				} else {
					w.sealed = cached;
				}
			}
			return cached;
		}
	}
}
