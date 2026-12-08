package hope.magic.js.runtime;

import java.util.*;
import java.util.function.Consumer;

public class JSArray extends JSObject implements Iterable<Object> {
	public static final int  MAX_DENSE_CAPACITY     = 65536;
	public static final int  INITIAL_DENSE_CAPACITY = 8;
	public static final long MAX_ARRAY_INDEX        = 4294967294L; // 2^32 - 2 (ECMAScript 规范标准上限)

	public static final int LENGTH_PROP_ID = SymbolTable.id("length");

	public static final Object HOLE = new Object() {
		@Override
		public String toString() {
			return "<hole>";
		}
	};

	public static final long   HOLE_DOUBLE_BITS = 0x7FF0000000000001L;
	public static final double HOLE_DOUBLE      = Double.longBitsToDouble(HOLE_DOUBLE_BITS);

	private static final Object   NULL_SENTINEL  = new Object();
	private static final Object[] EMPTY_ELEMENTS = new Object[0];

	public Object[] elements = EMPTY_ELEMENTS;
	public double[] doubleElements = null;
	public int denseSize = 0;
	/** 稀疏元素映射：按需分配，纯稠密数组（绝大多数）不再为每个实例分配 HashMap。 */
	private Map<Long, Object> sparse;
	private long length = 0;

	private static final byte FLAG_ELEMENTS_SEALED = 1 << 0;
	private static final byte FLAG_ELEMENTS_FROZEN = 1 << 1;
	private static final byte FLAG_LENGTH_READONLY = 1 << 2;
	private byte     elementFlags      = 0;
	private double[] frozenDoubleElems = null;
	private Object[] frozenElems       = null;

	public boolean isElementsSealed() { return (elementFlags & FLAG_ELEMENTS_SEALED) != 0; }
	public boolean isElementsFrozen() { return (elementFlags & FLAG_ELEMENTS_FROZEN) != 0; }
	public boolean isLengthReadOnly() { return (elementFlags & FLAG_LENGTH_READONLY) != 0; }

	//region 构造函数

	public JSArray() {
		super(JSContext.currentArrayPrototype());
	}

	public JSArray(int initialCapacity) {
		super(JSContext.currentArrayPrototype());
		if (initialCapacity > 0) {
			int cap = Math.min(initialCapacity, MAX_DENSE_CAPACITY);
			int actualCap = Math.max(cap, INITIAL_DENSE_CAPACITY);
			this.doubleElements = new double[actualCap];
			Arrays.fill(this.doubleElements, HOLE_DOUBLE);
			this.elements = null;
			this.denseSize = cap;
			this.length = initialCapacity;
		}
	}

	public JSArray(JSObject prototype) {
		super(prototype != null ? prototype : JSContext.currentArrayPrototype());
	}

	public JSArray(JSShape shape, JSObject prototype) {
		super(shape, prototype);
	}

	public JSArray(Collection<?> initial) {
		super(JSContext.currentArrayPrototype());
		if (initial != null) {
			int sz = initial.size();
			if (sz > 0 && sz <= MAX_DENSE_CAPACITY) {
				int cap = Math.max(sz, INITIAL_DENSE_CAPACITY);
				this.elements = new Object[cap];
				int idx = 0;
				for (Object elem : initial) {
					this.elements[idx++] = elem;
				}
				for (int i = idx; i < cap; i++) {
					this.elements[i] = HOLE;
				}
				this.denseSize = sz;
				this.length = sz;
			} else {
				for (Object elem : initial) {
					push(elem);
				}
			}
		}
	}

	public JSArray(Iterable<?> initial) {
		super(JSContext.currentArrayPrototype());
		if (initial != null) {
			if (initial instanceof Collection<?> c) {
				int sz = c.size();
				if (sz > 0 && sz <= MAX_DENSE_CAPACITY) {
					int cap = Math.max(sz, INITIAL_DENSE_CAPACITY);
					this.elements = new Object[cap];
					int idx = 0;
					for (Object elem : c) {
						this.elements[idx++] = elem;
					}
					for (int i = idx; i < cap; i++) {
						this.elements[i] = HOLE;
					}
					this.denseSize = sz;
					this.length = sz;
				} else {
					for (Object elem : initial) push(elem);
				}
			} else {
				for (Object elem : initial) {
					push(elem);
				}
			}
		}
	}

	public static JSArray fromElements(Object[] elements) {
		return fromElements(elements, JSContext.currentArrayPrototype());
	}

	/** 词法 realm 明确的数组字面量路径：原型由编译期已知的 cx 传入，免 ThreadLocal 查找。 */
	public static JSArray fromElements(Object[] elements, JSObject prototype) {
		JSArray arr = new JSArray(prototype);
		if (elements != null && elements.length > 0) {
			arr.elements = elements;
			arr.denseSize = elements.length;
			arr.length = elements.length;
		}
		return arr;
	}

	private Map<Long, Object> sparseMap() {
		Map<Long, Object> s = sparse;
		if (s == null) {
			s = new HashMap<>();
			sparse = s;
		}
		return s;
	}

	private boolean hasSparse() {
		Map<Long, Object> s = sparse;
		return s != null && !s.isEmpty();
	}

	public static JSArray fromDoubleElements(double[] doubleElements) {
		return fromDoubleElements(doubleElements, JSContext.currentArrayPrototype());
	}

	/** 词法 realm 明确的数组字面量路径：原型由编译期已知的 cx 传入，免 ThreadLocal 查找。 */
	public static JSArray fromDoubleElements(double[] doubleElements, JSObject prototype) {
		JSArray arr = new JSArray(prototype);
		if (doubleElements != null && doubleElements.length > 0) {
			arr.doubleElements = doubleElements;
			arr.elements = null;
			arr.denseSize = doubleElements.length;
			arr.length = doubleElements.length;
		}
		return arr;
	}

	//region 常量 double 数组字面量的模板共享（写时复制）

	/**
	 * 全常量 double 数组字面量（如 [0,1,2,...]）在同一个字面量站点上每次执行都产生完全相同的元素。
	 * 这里按站点 id 缓存一份不可变模板，所有执行共享同一个 double[]，首次写入时再克隆（COW），
	 * 从而省掉每轮的字面量元素填充与 double[] 分配。
	 */
	private static final byte FLAG_DOUBLE_SHARED = 1 << 3;

	private static double[][] SHARED_DOUBLE_TEMPLATES = new double[64][];

	public static double[] sharedDoubleTemplateOrNull(int siteId) {
		double[][] t = SHARED_DOUBLE_TEMPLATES;
		return (siteId >= 0 && siteId < t.length) ? t[siteId] : null;
	}

	public static synchronized double[] registerSharedDoubleTemplate(int siteId, double[] values) {
		if (siteId >= SHARED_DOUBLE_TEMPLATES.length) {
			SHARED_DOUBLE_TEMPLATES = Arrays.copyOf(SHARED_DOUBLE_TEMPLATES,
			 Math.max(siteId + 16, SHARED_DOUBLE_TEMPLATES.length * 2));
		}
		double[] existing = SHARED_DOUBLE_TEMPLATES[siteId];
		if (existing != null) return existing;
		SHARED_DOUBLE_TEMPLATES[siteId] = values;
		return values;
	}

	/** 写时复制：若元素存储是与其它数组共享的模板，先克隆出私有副本再允许写入。 */
	private void unshareDoubleElementsIfShared() {
		if ((elementFlags & FLAG_DOUBLE_SHARED) == 0) return;
		if (doubleElements != null) doubleElements = doubleElements.clone();
		elementFlags &= ~FLAG_DOUBLE_SHARED;
	}

	/** 供 IC 快速写路径使用：返回可写的元素存储（共享模板会先克隆）。 */
	double[] writableDoubleElements() {
		unshareDoubleElementsIfShared();
		return doubleElements;
	}

	public static JSArray fromSharedDoubleElements(double[] shared, JSObject prototype) {
		JSArray arr = new JSArray(prototype);
		if (shared != null && shared.length > 0) {
			arr.doubleElements = shared;
			arr.elements = null;
			arr.denseSize = shared.length;
			arr.length = shared.length;
			arr.elementFlags |= FLAG_DOUBLE_SHARED;
		}
		return arr;
	}

	//endregion

	//endregion
	//region 长度属性操作

	private void trimDenseToExactSize() {
		if (doubleElements != null) {
			if (doubleElements.length != denseSize) {
				doubleElements = (denseSize == 0) ? new double[0] : Arrays.copyOf(doubleElements, denseSize);
			}
		} else if (elements != null && elements.length != denseSize) {
			elements = (denseSize == 0) ? EMPTY_ELEMENTS : Arrays.copyOf(elements, denseSize);
		}
	}

	private void migrateDenseToSparse() {
		if (doubleElements != null) {
			for (int i = 0; i < denseSize; i++) {
				double v = doubleElements[i];
				if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) {
					sparseMap().put((long) i, Double.valueOf(v));
				}
			}
			doubleElements = null;
		} else if (elements != null) {
			for (int i = 0; i < denseSize; i++) {
				Object v = elements[i];
				if (v != HOLE) {
					sparseMap().put((long) i, v == null ? NULL_SENTINEL : v);
				}
			}
		}
		elements = EMPTY_ELEMENTS;
		denseSize = 0;
	}

	private boolean hasDenseHole() {
		if (doubleElements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (Double.doubleToRawLongBits(doubleElements[i]) == HOLE_DOUBLE_BITS) return true;
			}
		} else if (elements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (elements[i] == HOLE) return true;
			}
		}
		return false;
	}

	private boolean hasNoOwnElements() {
		if (hasSparse()) return false;
		if (doubleElements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (Double.doubleToRawLongBits(doubleElements[i]) != HOLE_DOUBLE_BITS) return false;
			}
		} else if (elements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (elements[i] != HOLE) return false;
			}
		}
		if (frozenDoubleElems != null) {
			for (double v : frozenDoubleElems) {
				if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) return false;
			}
		}
		if (frozenElems != null) {
			for (Object v : frozenElems) {
				if (v != HOLE) return false;
			}
		}
		return true;
	}

	@Override
	public void seal() {
		super.seal();
		if (!isElementsFrozen()) {
			if (hasDenseHole()) {
				migrateDenseToSparse();
			} else {
				trimDenseToExactSize();
			}
		}
		elementFlags |= FLAG_ELEMENTS_SEALED;
	}

	@Override
	public void freeze() {
		super.freeze();
		if (!isElementsFrozen()) {
			if (hasDenseHole()) {
				migrateDenseToSparse();
			} else if (doubleElements != null) {
				this.frozenDoubleElems = (doubleElements.length == denseSize) ? doubleElements : Arrays.copyOf(doubleElements, denseSize);
				this.doubleElements = null;
				this.elements = EMPTY_ELEMENTS;
				this.denseSize = 0;
			} else if (elements != null && denseSize > 0) {
				this.frozenElems = (elements.length == denseSize) ? elements : Arrays.copyOf(elements, denseSize);
				this.elements = EMPTY_ELEMENTS;
				this.denseSize = 0;
			} else {
				this.doubleElements = null;
				this.elements = EMPTY_ELEMENTS;
				this.denseSize = 0;
			}
		}
		elementFlags |= (FLAG_ELEMENTS_SEALED | FLAG_ELEMENTS_FROZEN | FLAG_LENGTH_READONLY);
	}

	@Override
	public boolean isSealed() {
		if (isExtensible() || !super.isSealed()) return false;
		return isElementsSealed() || hasNoOwnElements();
	}

	@Override
	public boolean isFrozen() {
		if (isExtensible() || !isLengthReadOnly() || !super.isFrozen()) return false;
		return isElementsFrozen() || hasNoOwnElements();
	}

	@Override
	public void preventExtensions() {
		super.preventExtensions();
		// Invariant for non-extensible JSArray:
		// 1) No holes in [0, denseSize); 2) backing array length == denseSize.
		// Guarantees push/pushDouble and out-of-bounds writes always hit slow path with zero hot-path overhead on extensible arrays.
		if (hasDenseHole()) {
			migrateDenseToSparse();
		} else {
			trimDenseToExactSize();
		}
	}

	public long length() {
		return length;
	}

	private long highestExistingElementIndex() {
		long max = -1L;
		if (doubleElements != null) {
			for (int i = denseSize - 1; i >= 0; i--) {
				if (Double.doubleToRawLongBits(doubleElements[i]) != HOLE_DOUBLE_BITS) { max = i; break; }
			}
		} else if (elements != null) {
			for (int i = denseSize - 1; i >= 0; i--) {
				if (elements[i] != HOLE) { max = i; break; }
			}
		}
		if (frozenDoubleElems != null) {
			for (int i = frozenDoubleElems.length - 1; i >= 0; i--) {
				if (Double.doubleToRawLongBits(frozenDoubleElems[i]) != HOLE_DOUBLE_BITS) { max = Math.max(max, i); break; }
			}
		}
		if (frozenElems != null) {
			for (int i = frozenElems.length - 1; i >= 0; i--) {
				if (frozenElems[i] != HOLE) { max = Math.max(max, i); break; }
			}
		}
		if (hasSparse()) {
			for (Long k : sparse.keySet()) {
				if (k > max) max = k;
			}
		}
		return max;
	}

	public void setLengthStrict(double d) {
		setLengthInternal(d, true);
	}

	public void setLengthStrict(Object value) {
		setLengthInternal(JSOps.toDouble(value), true);
	}

	public void setLength(double d) {
		setLengthInternal(d, false);
	}

	private void setLengthInternal(double d, boolean strict) {
		unshareDoubleElementsIfShared();
		if (Double.isFinite(d) && d >= 0 && d <= 4294967295L && d == Math.floor(d)) {
			long newLen = (long) d;
			if (isLengthReadOnly()) {
				if (strict) {
					throw JSContext.makeTypeError("Cannot assign to read only property 'length' of object '[object Array]'");
				}
				return;
			}
			if (newLen < this.length && isElementsSealed()) {
				long maxIdx = highestExistingElementIndex();
				if (maxIdx >= newLen) {
					this.length = maxIdx + 1;
					if (strict) {
						throw JSContext.makeTypeError("Cannot delete property '" + maxIdx + "' of [object Array]");
					}
					return;
				}
			}
			this.length = newLen;
			if (newLen < denseSize) {
				if (doubleElements != null) {
					for (int i = (int) newLen; i < denseSize; i++) {
						doubleElements[i] = HOLE_DOUBLE;
					}
				} else if (elements != null) {
					for (int i = (int) newLen; i < denseSize; i++) {
						elements[i] = HOLE;
					}
				}
				denseSize = (int) newLen;
				if (!shape.extensible) {
					trimDenseToExactSize();
				}
			}
			if (hasSparse()) {
				sparse.keySet().removeIf(k -> k >= newLen);
			}
			if (shape.propertyCount > 0) {
				for (int i = 0; i < shape.propertyCount; i++) {
					int pid = shape.getPropertyId(i);
					if (pid >= 0) {
						String pname = SymbolTable.name(pid);
						if (pname != null) {
							Long pidx = parseIndex(pname);
							if (pidx != null && pidx >= newLen) {
								delete(pid);
							}
						}
					}
				}
			}
			return;
		}
		throw new IllegalArgumentException("RangeError: Invalid array length: " + d);
	}

	public void setLength(Object value) {
		double d = JSOps.toDouble(value);
		setLength(d);
	}

	//endregion
	//region 元素快速访问 (getElement / setElement)

	public void ensureObjectElements() {
		if (doubleElements != null) {
			int cap = shape.extensible ? doubleElements.length : denseSize;
			Object[] newArr = new Object[cap];
			for (int i = 0; i < denseSize; i++) {
				double d = doubleElements[i];
				if (Double.doubleToRawLongBits(d) == HOLE_DOUBLE_BITS) {
					newArr[i] = HOLE;
				} else {
					newArr[i] = Double.valueOf(d);
				}
			}
			for (int i = denseSize; i < cap; i++) {
				newArr[i] = HOLE;
			}
			this.elements = newArr;
			this.doubleElements = null;
		} else if (elements == null) {
			this.elements = EMPTY_ELEMENTS;
		}
	}

	public Object getElement(int index) {
		if (doubleElements != null) {
			if (index >= 0 && index < denseSize) {
				double val = doubleElements[index];
				if (Double.doubleToRawLongBits(val) != HOLE_DOUBLE_BITS) {
					return Double.valueOf(val);
				}
			}
			return getElementSlow(index);
		}
		if (elements != null && index >= 0 && index < denseSize) {
			Object val = elements[index];
			if (val != HOLE) return val;
		}
		return getElementSlow(index);
	}

	public Object getElement(long index) {
		if (index >= 0 && index < denseSize) {
			return getElement((int) index);
		}
		return getElementSlow(index);
	}

	public double getElementDouble(int index) {
		double[] dElems = this.doubleElements;
		if (dElems != null && index >= 0 && index < this.denseSize && index < dElems.length) {
			double val = dElems[index];
			if (Double.doubleToRawLongBits(val) != HOLE_DOUBLE_BITS) {
				return val;
			}
		}
		return getElementDoubleSlow(index);
	}

	private double getElementDoubleSlow(int index) {
		if (frozenDoubleElems != null && index >= 0 && index < frozenDoubleElems.length) {
			double v = frozenDoubleElems[index];
			if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) return v;
		}
		if (frozenElems != null && index >= 0 && index < frozenElems.length) {
			Object v = frozenElems[index];
			if (v != HOLE) return JSOps.toDouble(v);
		}
		if (this.doubleElements == null && elements != null && index >= 0 && index < denseSize) {
			Object val = elements[index];
			if (val != HOLE) return JSOps.toDouble(val);
		}
		return JSOps.toDouble(getElementSlow(index));
	}

	public double getElementDouble(long index) {
		if (index >= 0 && index < denseSize) {
			return getElementDouble((int) index);
		}
		return JSOps.toDouble(getElementSlow(index));
	}

	/**
	 * 若 target 为具备稠密 double 后备数组的 JSArray，且 index 为有效非空洞下标，则返回非负整型下标；否则返回 -1。
	 */
	public static int tryGetDenseDoubleIndex(Object target, Object index) {
		if (!(target instanceof JSArray arr) || arr.doubleElements == null) return -1;
		int idx;
		if (index instanceof Integer i) {
			idx = i.intValue();
		} else if (index instanceof Double d) {
			double v = d.doubleValue();
			if (v >= 0 && v < arr.denseSize && v == (int) v) {
				idx = (int) v;
			} else {
				return -1;
			}
		} else {
			return -1;
		}
		return (idx >= 0 && idx < arr.denseSize
		        && Double.doubleToRawLongBits(arr.doubleElements[idx]) != HOLE_DOUBLE_BITS) ? idx : -1;
	}

	/**
	 * 原始 double 下标版本的稠密 double 数组下标解析快路径，避免 Double 装箱。
	 */
	public static int tryGetDenseDoubleIndex(Object target, double v) {
		if (!(target instanceof JSArray arr) || arr.doubleElements == null) return -1;
		if (v >= 0 && v < arr.denseSize) {
			int idx = (int) v;
			if (idx == v && Double.doubleToRawLongBits(arr.doubleElements[idx]) != HOLE_DOUBLE_BITS) {
				return idx;
			}
		}
		return -1;
	}

	/**
	 * 判断 target 是否为稠密 double 后备数组且指定 int 下标存在非空洞值。
	 */
	public static boolean isDenseDoubleIndex(Object target, int idx) {
		if (!(target instanceof JSArray arr) || arr.doubleElements == null) return false;
		return idx >= 0 && idx < arr.denseSize
		       && Double.doubleToRawLongBits(arr.doubleElements[idx]) != HOLE_DOUBLE_BITS;
	}

	public Object getElementOwn(long index) {
		if (index >= 0 && index < denseSize) {
			return getElement(index);
		}
		if (frozenDoubleElems != null && index >= 0 && index < frozenDoubleElems.length) {
			double v = frozenDoubleElems[(int) index];
			if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) return Double.valueOf(v);
		} else if (frozenElems != null && index >= 0 && index < frozenElems.length) {
			Object v = frozenElems[(int) index];
			if (v != HOLE) return v;
		}
		if (index >= 0 && index <= MAX_ARRAY_INDEX) {
			Object sparseVal = sparse == null ? null : sparse.get(index);
			if (sparseVal != null) {
				return sparseVal == NULL_SENTINEL ? null : sparseVal;
			}
		}
		return JSUndefined.INSTANCE;
	}

	public double getElementDoubleOwn(long index) {
		if (index >= 0 && index < denseSize) {
			return getElementDouble(index);
		}
		if (frozenDoubleElems != null && index >= 0 && index < frozenDoubleElems.length) {
			double v = frozenDoubleElems[(int) index];
			if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) return v;
		} else if (frozenElems != null && index >= 0 && index < frozenElems.length) {
			Object v = frozenElems[(int) index];
			if (v != HOLE) return JSOps.toDouble(v);
		}
		if (index >= 0 && index <= MAX_ARRAY_INDEX) {
			Object sparseVal = sparse == null ? null : sparse.get(index);
			if (sparseVal != null) {
				return sparseVal == NULL_SENTINEL ? 0.0 : JSOps.toDouble(sparseVal);
			}
		}
		return Double.NaN;
	}

	private Object getElementSlow(long index) {
		if (index < 0 || index > MAX_ARRAY_INDEX) {
			return super.get(String.valueOf(index), this);
		}
		if (frozenDoubleElems != null && index < frozenDoubleElems.length) {
			double v = frozenDoubleElems[(int) index];
			if (Double.doubleToRawLongBits(v) != HOLE_DOUBLE_BITS) return Double.valueOf(v);
		} else if (frozenElems != null && index < frozenElems.length) {
			Object v = frozenElems[(int) index];
			if (v != HOLE) return v;
		}
		Object sparseVal = sparse == null ? null : sparse.get(index);
		if (sparseVal != null) {
			return sparseVal == NULL_SENTINEL ? null : sparseVal;
		}
		String key = JSOps.fastIntToString((int) index);
		Object val = getOwn(key, this);
		if (val != NOT_FOUND) {
			return val;
		}
		JSObject proto = getPrototype();
		if (proto != null) {
			return proto.get(key, this);
		}
		return JSUndefined.INSTANCE;
	}

	public void setElement(int index, Object value) {
		unshareDoubleElementsIfShared();
		setElement((long) index, value);
	}

	public void setElementDouble(int index, double value) {
		unshareDoubleElementsIfShared();
		double[] dElems = this.doubleElements;
		if (dElems != null && index >= 0 && index < this.denseSize && index < dElems.length) {
			dElems[index] = value;
			return;
		}
		setElementDoubleSlow(index, value);
	}

	private void setElementDoubleSlow(int index, double value) {
		unshareDoubleElementsIfShared();
		if (this.isArrayPrototype()) PROTO_NUMERIC_KEY_DIRTY = true;
		if (index < 0) {
			super.putDouble(String.valueOf(index), value);
			return;
		}
		if (isElementsFrozen()) {
			return;
		}
		if (doubleElements != null) {
			if (index < denseSize) {
				doubleElements[index] = value;
				return;
			}
			if (!shape.extensible) {
				if (sparse != null && sparse.containsKey((long) index)) {
					sparseMap().put((long) index, Double.valueOf(value));
				}
				return;
			}
			if (index >= denseSize && index < MAX_DENSE_CAPACITY && index <= denseSize + 1024) {
				if (index >= doubleElements.length) {
					growDouble(index + 1);
				}
				while (denseSize < index) {
					doubleElements[denseSize++] = HOLE_DOUBLE;
				}
				doubleElements[index] = value;
				denseSize = index + 1;
				if (index + 1L > length) {
					length = index + 1L;
				}
				return;
			}
		} else if (!shape.extensible) {
			if (index < denseSize && elements != null) {
				elements[index] = Double.valueOf(value);
			} else if (sparse != null && sparse.containsKey((long) index)) {
				sparseMap().put((long) index, Double.valueOf(value));
			}
			return;
		} else if ((elements == EMPTY_ELEMENTS || elements == null) && index < MAX_DENSE_CAPACITY && index <= 1024) {
			int cap = Math.max(INITIAL_DENSE_CAPACITY, index + 1);
			this.doubleElements = new double[cap];
			Arrays.fill(this.doubleElements, HOLE_DOUBLE);
			this.elements = null;
			while (denseSize < index) {
				doubleElements[denseSize++] = HOLE_DOUBLE;
			}
			doubleElements[index] = value;
			denseSize = index + 1;
			length = denseSize;
			return;
		}
		setElement((long) index, Double.valueOf(value));
	}

	public void setElementDouble(long index, double value) {
		unshareDoubleElementsIfShared();
		if (index >= 0 && index <= Integer.MAX_VALUE && index < MAX_DENSE_CAPACITY && index <= denseSize + 1024) {
			setElementDouble((int) index, value);
			return;
		}
		setElement(index, Double.valueOf(value));
	}

	public void setElement(long index, Object value) {
		Object[] elems = this.elements;
		if (this.doubleElements == null && elems != null && index >= 0 && index < this.denseSize && !this.isArrayPrototype()) {
			elems[(int) index] = value;
			return;
		}
		if (this.isArrayPrototype()) PROTO_NUMERIC_KEY_DIRTY = true;
		if (index < 0 || index > MAX_ARRAY_INDEX) {
			super.put(String.valueOf(index), value);
			return;
		}
		if (doubleElements != null) {
			if (index < MAX_DENSE_CAPACITY && index <= denseSize + 1024 && value instanceof Number num) {
				setElementDouble(index, num.doubleValue());
				return;
			}
			ensureObjectElements();
		}
		if (isElementsFrozen()) {
			return;
		}
		if (!shape.extensible) {
			if (index < denseSize) {
				elements[(int) index] = value;
			} else if (sparse != null && sparse.containsKey(index)) {
				sparseMap().put(index, value == null ? NULL_SENTINEL : value);
			}
			return;
		}
		if (index < MAX_DENSE_CAPACITY && index <= denseSize + 1024) {
			int intIdx = (int) index;
			if (elements == null || intIdx >= elements.length) {
				grow(intIdx + 1);
			}
			while (denseSize < intIdx) {
				elements[denseSize++] = HOLE;
			}
			if (denseSize == intIdx) {
				denseSize++;
			}
			elements[intIdx] = value;
		} else {
			sparseMap().put(index, value == null ? NULL_SENTINEL : value);
		}
		if (index + 1L > length) {
			length = index + 1L;
		}
	}

	private void growDouble(int minCapacity) {
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + length + ", object is not extensible");
		}
		int oldCap = doubleElements == null ? 0 : doubleElements.length;
		int newCap = oldCap == 0 ? INITIAL_DENSE_CAPACITY : (oldCap + (oldCap >> 1));
		if (newCap < minCapacity) newCap = minCapacity;
		if (newCap > MAX_DENSE_CAPACITY) newCap = MAX_DENSE_CAPACITY;
		double[] newArr = new double[newCap];
		if (denseSize > 0 && doubleElements != null) {
			System.arraycopy(doubleElements, 0, newArr, 0, denseSize);
		}
		for (int i = denseSize; i < newCap; i++) {
			newArr[i] = HOLE_DOUBLE;
		}
		this.doubleElements = newArr;
	}

	private void grow(int minCapacity) {
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + length + ", object is not extensible");
		}
		ensureObjectElements();
		int oldCap = elements == null ? 0 : elements.length;
		int newCap = oldCap == 0 ? INITIAL_DENSE_CAPACITY : (oldCap + (oldCap >> 1));
		if (newCap < minCapacity) newCap = minCapacity;
		if (newCap > MAX_DENSE_CAPACITY) newCap = MAX_DENSE_CAPACITY;
		Object[] newArr = new Object[newCap];
		if (denseSize > 0 && elements != null) {
			System.arraycopy(elements, 0, newArr, 0, denseSize);
		}
		for (int i = denseSize; i < newCap; i++) {
			newArr[i] = HOLE;
		}
		this.elements = newArr;
	}

	public void push(Object value) {
		if (doubleElements != null && value instanceof Number num) {
			pushDouble(num.doubleValue());
			return;
		}
		ensureObjectElements();
		if (length == denseSize && denseSize < MAX_DENSE_CAPACITY) {
			if (denseSize == elements.length) {
				grow(denseSize + 1);
			}
			elements[denseSize++] = value;
			length++;
			return;
		}
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + length + ", object is not extensible");
		}
		setElement(length, value);
	}

	public void pushDouble(double value) {
		unshareDoubleElementsIfShared();
		if (doubleElements != null) {
			if (length == denseSize && denseSize < MAX_DENSE_CAPACITY) {
				if (denseSize == doubleElements.length) {
					growDouble(denseSize + 1);
				}
				doubleElements[denseSize++] = value;
				length++;
				return;
			}
		}
		if (!shape.extensible) {
			throw JSContext.makeTypeError("Cannot add property " + length + ", object is not extensible");
		}
		setElementDouble(length, value);
	}

	public Object pop() {
		unshareDoubleElementsIfShared();
		if (length == 0) {
			if (isLengthReadOnly()) {
				throw JSContext.makeTypeError("Cannot assign to read only property 'length' of object '[object Array]'");
			}
			return JSUndefined.INSTANCE;
		}
		long lastIdx = length - 1;
		if (isElementsSealed() && hasElement(lastIdx)) {
			throw JSContext.makeTypeError("Cannot delete property '" + lastIdx + "' of [object Array]");
		}
		if (isLengthReadOnly()) {
			throw JSContext.makeTypeError("Cannot assign to read only property 'length' of object '[object Array]'");
		}
		Object val = getElement(lastIdx);
		if (lastIdx < denseSize) {
			denseSize = (int) lastIdx;
			if (doubleElements != null) {
				doubleElements[denseSize] = HOLE_DOUBLE;
			} else if (elements != null) {
				elements[denseSize] = HOLE;
			}
		} else {
			if (sparse != null) sparse.remove(lastIdx);
		}
		length = lastIdx;
		if (!shape.extensible) {
			trimDenseToExactSize();
		}
		return val;
	}

	public boolean hasElement(long index) {
		if (index >= 0 && index < denseSize) {
			if (doubleElements != null) {
				return Double.doubleToRawLongBits(doubleElements[(int) index]) != HOLE_DOUBLE_BITS;
			}
			return elements != null && elements[(int) index] != HOLE;
		}
		if (frozenDoubleElems != null && index >= 0 && index < frozenDoubleElems.length) {
			return Double.doubleToRawLongBits(frozenDoubleElems[(int) index]) != HOLE_DOUBLE_BITS;
		}
		if (frozenElems != null && index >= 0 && index < frozenElems.length) {
			return frozenElems[(int) index] != HOLE;
		}
		if (index >= 0 && index <= MAX_ARRAY_INDEX) {
			return sparse != null && sparse.containsKey(index);
		}
		return false;
	}

	public void deleteElement(long index) {
		unshareDoubleElementsIfShared();
		if (isElementsSealed()) {
			return;
		}
		if (index >= 0 && index < denseSize) {
			if (doubleElements != null) {
				doubleElements[(int) index] = HOLE_DOUBLE;
			} else if (elements != null) {
				elements[(int) index] = HOLE;
			}
			if (!shape.extensible) {
				migrateDenseToSparse();
			}
		} else if (index >= 0 && index <= MAX_ARRAY_INDEX) {
			if (sparse != null) sparse.remove(index);
		}
	}

	public boolean isDense() {
		return !hasSparse() && length == denseSize && frozenDoubleElems == null && frozenElems == null;
	}

	/**
	 * 校验对象是否为纯粹的空数组或稠密 double 后备数组（无字符串/对象元素、无稀疏表、无附加命名属性、未篡改原型）。
	 */
	public static boolean isPureEmptyOrDoubleJSArray(Object obj) {
		if (obj == null || obj.getClass() != JSArray.class) return false;
		JSArray arr = (JSArray) obj;
		return (arr.doubleElements != null || arr.denseSize == 0)
		       && arr.shape.propertyCount == 0
		       && !arr.hasSparse()
		       && arr.getPrototype() != null && arr.getPrototype().isArrayPrototype();
	}

	//endregion
	//region 继承自 JSObject 的属性存取体系对接

	@Override
	public Object get(int propId) {
		return get(propId, this);
	}

	@Override
	public Object get(int propId, Object receiver) {
		if (propId == LENGTH_PROP_ID) {
			return (double) length;
		}
		Object val = getOwn(propId, receiver);
		if (val != NOT_FOUND) {
			return val;
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				if (hasElement(idx)) {
					return getElementOwn(idx);
				}
			}
		}
		JSObject proto = getPrototype();
		return proto != null ? proto.get(propId, receiver) : JSUndefined.INSTANCE;
	}

	@Override
	public Object get(String key) {
		return get(key, this);
	}

	@Override
	public Object get(String key, Object receiver) {
		if ("length".equals(key)) {
			return (double) length;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			if (hasElement(idx)) {
				return getElementOwn(idx);
			}
		}
		Object val = getOwn(key, receiver);
		if (val != NOT_FOUND) {
			return val;
		}
		JSObject proto = getPrototype();
		if (proto != null && proto != this) {
			return proto.get(key, receiver);
		}
		return JSUndefined.INSTANCE;
	}

	@Override
	public double getAsDouble(int propId) {
		return getAsDouble(propId, this);
	}

	@Override
	public double getAsDouble(int propId, Object receiver) {
		if (propId == LENGTH_PROP_ID) {
			return (double) length;
		}
		int offset = shape.getOffset(propId);
		if (offset >= 0) {
			if (isDoubleSlot(offset)) {
				return getDoubleSlot(offset);
			}
			Object val = getRawObjectSlot(offset);
			if (val != NOT_FOUND) {
				if (shape.hasAccessors && (shape.getSlotType(offset) & JSShape.FLAG_ACCESSOR) != 0) {
					PropertyAccessor acc = (PropertyAccessor) val;
					return JSOps.toDouble(acc.callGetter(null, receiver));
				}
				return JSOps.toDouble(val);
			}
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				if (hasElement(idx)) {
					return getElementDoubleOwn(idx);
				}
			}
		}
		JSObject proto = getPrototype();
		if (proto != null && proto != this) {
			return proto.getAsDouble(propId, receiver);
		}
		return Double.NaN;
	}

	@Override
	public double getAsDouble(String key) {
		return getAsDouble(key, this);
	}

	@Override
	public double getAsDouble(String key, Object receiver) {
		if ("length".equals(key)) {
			return (double) length;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			if (hasElement(idx)) {
				return getElementDoubleOwn(idx);
			}
		}
		int symId = SymbolTable.lookupId(key);
		if (symId != SymbolTable.NO_SYMBOL) {
			int offset = shape.getOffset(symId);
			if (offset >= 0) {
				if (isDoubleSlot(offset)) {
					return getDoubleSlot(offset);
				}
				Object val = getRawObjectSlot(offset);
				if (val != NOT_FOUND) {
					if (shape.hasAccessors && (shape.getSlotType(offset) & JSShape.FLAG_ACCESSOR) != 0) {
						PropertyAccessor acc = (PropertyAccessor) val;
						return JSOps.toDouble(acc.callGetter(null, receiver));
					}
					return JSOps.toDouble(val);
				}
			}
		}
		JSObject proto = getPrototype();
		if (proto != null && proto != this) {
			return proto.getAsDouble(key, receiver);
		}
		return Double.NaN;
	}

	@Override
	public void put(int propId, Object value) {
		if (propId == LENGTH_PROP_ID) {
			setLength(value);
			return;
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				setElement(idx, value);
				return;
			}
		}
		super.put(propId, value);
	}

	@Override
	public void put(String key, Object value) {
		if ("length".equals(key)) {
			setLength(value);
			return;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			setElement(idx, value);
			return;
		}
		super.put(key, value);
	}

	@Override
	public void putDouble(int propId, double value) {
		if (propId == LENGTH_PROP_ID) {
			setLength(value);
			return;
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				setElementDouble(idx, value);
				return;
			}
		}
		super.putDouble(propId, value);
	}

	@Override
	public void putDouble(String key, double value) {
		if ("length".equals(key)) {
			setLength(value);
			return;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			setElementDouble(idx, value);
			return;
		}
		super.putDouble(key, value);
	}

	@Override
	public void putStrict(String key, Object value) {
		if ("length".equals(key)) {
			setLengthStrict(value);
			return;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			if (isElementsFrozen()) {
				throw JSContext.makeTypeError("Cannot assign to read only property '" + idx + "' of object '[object Array]'");
			}
			if (!isExtensible() && !hasElement(idx)) {
				throw JSContext.makeTypeError("Cannot add property " + idx + ", object is not extensible");
			}
			setElement(idx, value);
			return;
		}
		super.putStrict(key, value);
	}

	@Override
	public void putDoubleStrict(String key, double value) {
		if ("length".equals(key)) {
			setLengthStrict(value);
			return;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			if (isElementsFrozen()) {
				throw JSContext.makeTypeError("Cannot assign to read only property '" + idx + "' of object '[object Array]'");
			}
			if (!isExtensible() && !hasElement(idx)) {
				throw JSContext.makeTypeError("Cannot add property " + idx + ", object is not extensible");
			}
			setElementDouble(idx, value);
			return;
		}
		super.putDoubleStrict(key, value);
	}

	public boolean has(long index) {
		if (hasElement(index)) return true;
		String key = JSOps.fastIntToString((int) index);
		int symId = SymbolTable.lookupId(key);
		if (symId != SymbolTable.NO_SYMBOL) {
			int offset = shape.getOffset(symId);
			if (offset >= 0) {
				if (isDoubleSlot(offset)) return true;
				return getRawObjectSlot(offset) != NOT_FOUND;
			}
		}
		JSObject proto = getPrototype();
		return proto != null && proto.has(key);
	}

	@Override
	public boolean has(int propId) {
		if (propId == LENGTH_PROP_ID) {
			return true;
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				if (hasElement(idx)) return true;
			}
		}
		return super.has(propId);
	}

	@Override
	public boolean has(String key) {
		if ("length".equals(key)) {
			return true;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			if (hasElement(idx)) return true;
		}
		return super.has(key);
	}

	@Override
	public boolean hasOwnProperty(String key) {
		if ("length".equals(key)) {
			return true;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			return hasElement(idx);
		}
		return super.hasOwnProperty(key);
	}

	@Override
	public boolean hasOwnProperty(int propId) {
		if (propId == LENGTH_PROP_ID) {
			return true;
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				return hasElement(idx);
			}
		}
		return super.hasOwnProperty(propId);
	}

	@Override
	public void delete(int propId) {
		if (propId == LENGTH_PROP_ID) {
			return; // ECMAScript: array length is non-configurable
		}
		String name = SymbolTable.name(propId);
		if (name != null) {
			Long idx = parseIndex(name);
			if (idx != null) {
				deleteElement(idx);
				return;
			}
		}
		super.delete(propId);
	}

	@Override
	public void delete(String key) {
		if ("length".equals(key)) {
			return;
		}
		Long idx = parseIndex(key);
		if (idx != null) {
			deleteElement(idx);
			return;
		}
		super.delete(key);
	}

	//endregion
	//region 遍历与反射支持

	@Override
	public JSObject getPrototype() {
		if (this.isArrayPrototype()) {
			return super.getPrototype();
		}
		JSObject p = super.getPrototype();
		return p != null ? p : JSContext.currentArrayPrototype();
	}

	@Override
	public Set<String> keys() {
		Set<String> allKeys = new LinkedHashSet<>();
		// 1. 数组索引按升序遍历
		if (doubleElements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (Double.doubleToRawLongBits(doubleElements[i]) != HOLE_DOUBLE_BITS) {
					allKeys.add(String.valueOf(i));
				}
			}
		} else if (elements != null) {
			for (int i = 0; i < denseSize; i++) {
				if (elements[i] != HOLE) {
					allKeys.add(String.valueOf(i));
				}
			}
		}
		if (frozenDoubleElems != null) {
			for (int i = 0; i < frozenDoubleElems.length; i++) {
				if (Double.doubleToRawLongBits(frozenDoubleElems[i]) != HOLE_DOUBLE_BITS) {
					allKeys.add(String.valueOf(i));
				}
			}
		} else if (frozenElems != null) {
			for (int i = 0; i < frozenElems.length; i++) {
				if (frozenElems[i] != HOLE) {
					allKeys.add(String.valueOf(i));
				}
			}
		}
		if (hasSparse()) {
			List<Long> sparseKeys = new ArrayList<>(sparse.keySet());
			Collections.sort(sparseKeys);
			for (Long k : sparseKeys) {
				allKeys.add(String.valueOf(k));
			}
		}
		// 2. 继承自 JSObject 的自定义属性
		allKeys.addAll(super.keys());
		return allKeys;
	}

	@Override
	public Map<String, Object> getProperties() {
		Map<String, Object> map = new LinkedHashMap<>();
		if (doubleElements != null) {
			for (int i = 0; i < denseSize; i++) {
				double d = doubleElements[i];
				if (Double.doubleToRawLongBits(d) != HOLE_DOUBLE_BITS) {
					map.put(String.valueOf(i), Double.valueOf(d));
				}
			}
		} else if (elements != null) {
			for (int i = 0; i < denseSize; i++) {
				Object val = elements[i];
				if (val != HOLE) {
					map.put(String.valueOf(i), val == JSUndefined.INSTANCE ? JSUndefined.INSTANCE : val);
				}
			}
		}
		if (frozenDoubleElems != null) {
			for (int i = 0; i < frozenDoubleElems.length; i++) {
				double d = frozenDoubleElems[i];
				if (Double.doubleToRawLongBits(d) != HOLE_DOUBLE_BITS) {
					map.put(String.valueOf(i), Double.valueOf(d));
				}
			}
		} else if (frozenElems != null) {
			for (int i = 0; i < frozenElems.length; i++) {
				Object val = frozenElems[i];
				if (val != HOLE) {
					map.put(String.valueOf(i), val == JSUndefined.INSTANCE ? JSUndefined.INSTANCE : val);
				}
			}
		}
		if (hasSparse()) {
			List<Long> sparseKeys = new ArrayList<>(sparse.keySet());
			Collections.sort(sparseKeys);
			for (Long k : sparseKeys) {
				Object val = sparse.get(k);
				map.put(String.valueOf(k), val == NULL_SENTINEL ? null : val);
			}
		}
		map.putAll(super.getProperties());
		return map;
	}

	@Override
	public Iterator<Object> iterator() {
		return new Iterator<>() {
			private long cursor = 0;

			@Override
			public boolean hasNext() {
				return cursor < length;
			}

			@Override
			public Object next() {
				if (cursor >= length) {
					throw new NoSuchElementException();
				}
				Object val = getElement(cursor++);
				return (val == HOLE) ? JSUndefined.INSTANCE : val;
			}
		};
	}

	@Override
	public void forEach(Consumer<? super Object> action) {
		Objects.requireNonNull(action);
		long len = this.length;
		for (long i = 0; i < len; i++) {
			action.accept(getElement(i));
		}
	}

	@Override
	public String toString() {
		if (length <= 100) {
			List<Object> list = new ArrayList<>();
			for (int i = 0; i < length; i++) {
				list.add(getElement(i));
			}
			return list.toString();
		}
		return "[JSArray (length: " + length + ")]";
	}

	public Object[] toArray() {
		int len = (int) Math.min(length, Integer.MAX_VALUE);
		Object[] result = new Object[len];
		for (int i = 0; i < len; i++) {
			Object val = getElement(i);
			result[i] = (val == HOLE) ? JSUndefined.INSTANCE : val;
		}
		return result;
	}

	//endregion
	//region 静态工具方法

	public static String toPropertyKey(Object key) {
		return JSOps.toPropertyKey(key);
	}

	public static Long parseIndex(String key) {
		if (key == null || key.isEmpty() || JSSymbol.isSymbolKey(key)) return null;
		int len = key.length();
		if (len > 10) return null;
		char first = key.charAt(0);
		if (first < '0' || first > '9') return null;
		if (len > 1 && first == '0') return null; // 排除非规范前导零如 "01", "00"
		long val = 0;
		for (int i = 0; i < len; i++) {
			char ch = key.charAt(i);
			if (ch < '0' || ch > '9') return null;
			val = val * 10 + (ch - '0');
		}
		if (val <= MAX_ARRAY_INDEX) {
			return val;
		}
		return null;
	}

	public static Long toValidArrayIndex(Object index) {
		if (index instanceof Integer i) {
			return i >= 0 ? (long) i : null;
		}
		if (index instanceof Long l) {
			long v = l;
			return (v >= 0 && v <= MAX_ARRAY_INDEX) ? l : null; // 不必重新装箱
		}
		if (index instanceof Double d) {
			double val = d;
			if (val >= 0 && val <= MAX_ARRAY_INDEX && val == (long) val) {
				return (long) val;
			}
			return null;
		}
		String key = toPropertyKey(index);
		return parseIndex(key);
	}

	public static Integer toValidJavaArrayIndex(Object index) {
		if (index instanceof Integer i) {
			return i >= 0 ? i : null; // 不必重新装箱
		}
		if (index instanceof Double d) {
			double val = d;
			if (val >= 0 && val <= Integer.MAX_VALUE && val == (int) val) {
				return (int) val;
			}
			return null;
		}
		Long idx = toValidArrayIndex(index);
		if (idx != null && idx <= Integer.MAX_VALUE) {
			return idx.intValue();
		}
		return null;
	}

	//endregion
}