package hope.magic.js.runtime;

import hope.magic.js.runtime.JSLinker.PolySnapshot;
import hope.magic.runtime.Magic;
import jdk.internal.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.*;

import static hope.magic.js.runtime.JSLinker.MH_IS_EXACT_SHAPE;
import static hope.magic.js.runtime.SlotMH.*;

/**
 * 负责多态 Inline Cache (PIC) 的跳转表 (tableSwitch)、多 Shape 守卫以及扁平 Switch 守卫构建。
 */
public final class JSPolyGuards {
	private static final MethodHandles.Lookup LOOKUP = Magic.lookup;
	private static final Unsafe               UNSAFE = Unsafe.getUnsafe();

	/** JDK 17+ 是否可用 MethodHandles.tableSwitch（反射探测，类加载时确定）。 */
	public static final  boolean      SUPPORTS_TABLE_SWITCH;
	private static final Method       MTH_TABLE_SWITCH;
	private static final MethodHandle MH_IS_MATCH_PROP_INLINE;
	private static final MethodHandle MH_IS_MATCH_PROP_AND_BASE_TYPE_INLINE;
	private static final MethodHandle MH_IS_MATCH_PROP_AND_BASE_TYPE;
	private static final MethodHandle MH_IS_MATCH_PROP_AND_NUMERIC_INLINE;
	private static final MethodHandle MH_IS_MATCH_PROP_AND_NUMERIC;

	static {
		boolean ok = false;
		Method  m  = null;
		try {
			m = MethodHandles.class.getMethod("tableSwitch", MethodHandle.class, MethodHandle[].class);
			ok = true;
		} catch (NoSuchMethodException ignored) { }
		SUPPORTS_TABLE_SWITCH = ok;
		MTH_TABLE_SWITCH = m;
		try {
			MH_IS_MATCH_PROP_INLINE = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAtInline",
			 MethodType.methodType(boolean.class, int.class, long.class, Object.class)
			);
			MH_IS_MATCH_PROP_AND_BASE_TYPE_INLINE = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAndBaseTypeAtInline",
			 MethodType.methodType(boolean.class, int.class, byte.class, long.class, long.class, Object.class)
			);
			MH_IS_MATCH_PROP_AND_BASE_TYPE = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAndBaseTypeAt",
			 MethodType.methodType(boolean.class, int.class, int.class, byte.class, Object.class)
			);
			MH_IS_MATCH_PROP_AND_NUMERIC_INLINE = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAndNumericAtInline",
			 MethodType.methodType(boolean.class, int.class, long.class, long.class, Object.class)
			);
			MH_IS_MATCH_PROP_AND_NUMERIC = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAndNumericAt",
			 MethodType.methodType(boolean.class, int.class, int.class, Object.class)
			);
		} catch (Throwable t) {
			throw new ExceptionInInitializerError(t);
		}
	}

	/**
	 * 统一 tableSwitch 构造分发（兼容直接调用与反射调用）。
	 * @param defaultCase 当 selector 不在 [0, targets.length) 区间时的降级 Handle（首参数必须为 int）
	 * @param targets     各 index 对应的目标 Handle 数组（首参数必须为 int）
	 * @return 签名为 {@code (int selector, TrailingArgs...) -> ReturnType} 的 switch Handle
	 */
	public static MethodHandle invokeTableSwitch(MethodHandle defaultCase, MethodHandle[] targets) throws Throwable {
		if (MTH_TABLE_SWITCH != null) {
			return (MethodHandle) MTH_TABLE_SWITCH.invoke(null, new Object[]{defaultCase, targets});
		}
		throw new UnsupportedOperationException("MethodHandles.tableSwitch is not supported on current JVM");
	}

	/**
	 * 构建异槽多态扁平 Switch 守卫（Object getter 版）。
	 */
	public static MethodHandle buildFlatPolySwitchObject(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		// 小规模多态 (n <= 2) 展开式级联 GWT (纯指针比较，零掩码与归属校验开销) ──
		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				int off = offsets[i];
				MethodHandle fastGetter = off < 8
				 ? MH_GET_SLOT_OBJECT[off]
				 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT, 0, off);
				MethodHandle exactTest = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
				chain = MethodHandles.guardWithTest(exactTest, fastGetter.asType(fallback.type()), chain);
			}
			return chain;
		}

		// 多态/巨态按 Offset 分组聚合位掩码 (Offset-Class Mask Dispatch) ──
		MethodHandle maskChain = tryBuildOffsetMaskDispatchObject(shapes, offsets, n, snap.propId(), fallback);
		if (maskChain != null) {
			return maskChain;
		}

		// 路线 A：JDK 17+ 原生硬件跳转表
		if (SUPPORTS_TABLE_SWITCH) {
			try {
				int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
				for (JSShape s : shapes) {
					minId = Math.min(minId, s.id);
					maxId = Math.max(maxId, s.id);
				}
				int span = maxId - minId + 1;

				if (span <= n * 4 && span <= 64) {
					MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

					MethodHandle[] targets = new MethodHandle[span];
					Arrays.fill(targets, fallbackWithSel);

					for (int i = 0; i < n; i++) {
						int  idx  = shapes[i].id - minId;
						int  off  = offsets[i];
						byte type = types[i];

						MethodHandle fastGetter;
						if (JSShape.isNumericType(type)) {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_DOUBLE_AS_OBJ[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE_AS_OBJ, 0, off);
						} else {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_OBJECT[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT, 0, off);
						}

						targets[idx] = MethodHandles.dropArguments(fastGetter.asType(fallback.type()), 0, int.class);
					}

					MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
					MethodHandle selector = buildShapeIdSelector(minId, span);
					return MethodHandles.foldArguments(ts, selector);
				}
			} catch (Throwable ignored) { }
		}

		return buildFlatPolySwitchObjectLinear(shapes, offsets, n, fallback);
	}

	/** 构建异槽多态扁平 Switch 守卫（double getter 版）。签名 {@code (Object) -> double}。 */
	public static MethodHandle buildFlatPolySwitchDouble(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		// 小规模多态 (n <= 2) 展开式级联 GWT
		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				int  off  = offsets[i];
				byte type = types[i];
				MethodHandle fastGetter = JSShape.isNumericType(type)
				 ? (off < 8 ? MH_GET_SLOT_DOUBLE[off] : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off))
				 : MethodHandles.insertArguments(MH_GET_JS_DOUBLE_SLOT_DOUBLE, 0, off);
				MethodHandle exactTest = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
				chain = MethodHandles.guardWithTest(exactTest, fastGetter.asType(fallback.type()), chain);
			}
			return chain;
		}

		// 多态/巨态按 Offset 分组聚合位掩码
		MethodHandle maskChain = tryBuildOffsetMaskDispatchDouble(shapes, offsets, types, n, snap.propId(), fallback);
		if (maskChain != null) {
			return maskChain;
		}

		if (SUPPORTS_TABLE_SWITCH) {
			try {
				int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
				for (JSShape s : shapes) {
					minId = Math.min(minId, s.id);
					maxId = Math.max(maxId, s.id);
				}
				int span = maxId - minId + 1;

				if (span <= n * 4 && span <= 64) {
					MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

					MethodHandle[] targets = new MethodHandle[span];
					Arrays.fill(targets, fallbackWithSel);

					for (int i = 0; i < n; i++) {
						int  idx  = shapes[i].id - minId;
						int  off  = offsets[i];
						byte type = types[i];

						MethodHandle fastGetter;
						if (JSShape.isNumericType(type)) {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_DOUBLE[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
						} else {
							fastGetter = MethodHandles.insertArguments(MH_GET_JS_DOUBLE_SLOT_DOUBLE, 0, off);
						}

						targets[idx] = MethodHandles.dropArguments(fastGetter.asType(fallback.type()), 0, int.class);
					}

					MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
					MethodHandle selector = buildShapeIdSelector(minId, span);
					return MethodHandles.foldArguments(ts, selector);
				}
			} catch (Throwable ignored) { }
		}

		return buildFlatPolySwitchDoubleLinear(shapes, offsets, n, fallback);
	}

	private static MethodHandle fastIntGetterForSlot(int off, byte type) {
		byte base = (byte) (type & JSShape.TYPE_MASK);
		if (base == JSShape.TYPE_INT) {
			return (off < 8)
			 ? MH_GET_SLOT_INT[off]
			 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_EXACT_INT, 0, off);
		}
		if (base == JSShape.TYPE_DOUBLE && off < 8) {
			return MH_GET_SLOT_DOUBLE_AS_INT[off];
		}
		return MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_INT, 0, off);
	}

	/** 构建异槽多态扁平 Switch 守卫（int getter 版）。签名 {@code (Object) -> int}。 */
	public static MethodHandle buildFlatPolySwitchInt(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				MethodHandle fastGetter = fastIntGetterForSlot(offsets[i], types[i]);
				MethodHandle exactTest  = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
				chain = MethodHandles.guardWithTest(exactTest, fastGetter.asType(fallback.type()), chain);
			}
			return chain;
		}

		MethodHandle maskChain = tryBuildOffsetMaskDispatchInt(shapes, offsets, types, n, snap.propId(), fallback);
		if (maskChain != null) {
			return maskChain;
		}

		if (SUPPORTS_TABLE_SWITCH) {
			try {
				int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
				for (JSShape s : shapes) {
					minId = Math.min(minId, s.id);
					maxId = Math.max(maxId, s.id);
				}
				int span = maxId - minId + 1;

				if (span <= n * 4 && span <= 64) {
					MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

					MethodHandle[] targets = new MethodHandle[span];
					Arrays.fill(targets, fallbackWithSel);

					for (int i = 0; i < n; i++) {
						int          idx        = shapes[i].id - minId;
						MethodHandle fastGetter = fastIntGetterForSlot(offsets[i], types[i]);

						targets[idx] = MethodHandles.dropArguments(fastGetter.asType(fallback.type()), 0, int.class);
					}

					MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
					MethodHandle selector = buildShapeIdSelector(minId, span);
					return MethodHandles.foldArguments(ts, selector);
				}
			} catch (Throwable ignored) { }
		}

		return buildFlatPolySwitchIntLinear(shapes, offsets, n, fallback);
	}

	/** 构建异槽多态扁平 Switch 守卫（long getter 版）。签名 {@code (Object) -> long}。 */
	public static MethodHandle buildFlatPolySwitchLong(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				int          off        = offsets[i];
				MethodHandle fastGetter = MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_LONG, 0, off);
				MethodHandle exactTest  = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
				chain = MethodHandles.guardWithTest(exactTest, fastGetter.asType(fallback.type()), chain);
			}
			return chain;
		}

		MethodHandle maskChain = tryBuildOffsetMaskDispatchLong(shapes, offsets, n, snap.propId(), fallback);
		if (maskChain != null) {
			return maskChain;
		}

		if (SUPPORTS_TABLE_SWITCH) {
			try {
				int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
				for (JSShape s : shapes) {
					minId = Math.min(minId, s.id);
					maxId = Math.max(maxId, s.id);
				}
				int span = maxId - minId + 1;

				if (span <= n * 4 && span <= 64) {
					MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

					MethodHandle[] targets = new MethodHandle[span];
					Arrays.fill(targets, fallbackWithSel);

					for (int i = 0; i < n; i++) {
						int  idx  = shapes[i].id - minId;
						int  off  = offsets[i];
						byte type = types[i];

						MethodHandle fastGetter;
						if (JSShape.isNumericType(type)) {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_DOUBLE[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
						} else {
							fastGetter = MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_LONG, 0, off);
						}

						targets[idx] = MethodHandles.dropArguments(fastGetter.asType(fallback.type()), 0, int.class);
					}

					MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
					MethodHandle selector = buildShapeIdSelector(minId, span);
					return MethodHandles.foldArguments(ts, selector);
				}
			} catch (Throwable ignored) { }
		}

		return buildFlatPolySwitchLongLinear(shapes, offsets, n, fallback);
	}

	private static int[] collectDistinctOffsets(int[] offsets, int n) {
		int[] distinctOffsets = new int[8];
		int   count           = 0;
		for (int i = 0; i < n; i++) {
			int     off   = offsets[i];
			boolean found = false;
			for (int j = 0; j < count; j++) {
				if (distinctOffsets[j] == off) {
					found = true;
					break;
				}
			}
			if (!found) {
				if (count >= 8) return null;
				distinctOffsets[count++] = off;
			}
		}
		return Arrays.copyOf(distinctOffsets, count);
	}

	private static MethodHandle tryBuildOffsetMaskDispatchDouble(JSShape[] shapes, int[] offsets, byte[] types, int n,
	                                                             int propId,
	                                                             MethodHandle fallback) {
		if (propId < 0) return null;
		for (int i = 0; i < n; i++) {
			if (!JSShape.isNumericType(types[i])) {
				return null;
			}
		}
		int[] distinctOffsets = collectDistinctOffsets(offsets, n);
		if (distinctOffsets == null) return null;

		MethodHandle chain = fallback;
		for (int i = distinctOffsets.length - 1; i >= 0; i--) {
			int off = distinctOffsets[i];
			MethodHandle fastGetter = off < 8
			 ? MH_GET_SLOT_DOUBLE[off]
			 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
			MethodHandle test = buildMatchPropNumericGuard(propId, off);
			chain = MethodHandles.guardWithTest(test, fastGetter.asType(fallback.type()), chain);
		}
		return chain;
	}

	private static MethodHandle tryBuildOffsetMaskDispatchObject(JSShape[] shapes, int[] offsets, int n, int propId,
	                                                             MethodHandle fallback) {
		if (propId < 0) return null;
		int[] distinctOffsets = collectDistinctOffsets(offsets, n);
		if (distinctOffsets == null) return null;

		MethodHandle chain = fallback;
		for (int i = distinctOffsets.length - 1; i >= 0; i--) {
			int off = distinctOffsets[i];
			MethodHandle fastGetter = off < 8
			 ? MH_GET_SLOT_OBJECT[off]
			 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT, 0, off);
			MethodHandle test = buildMatchPropGuard(propId, off);
			chain = MethodHandles.guardWithTest(test, fastGetter.asType(fallback.type()), chain);
		}
		return chain;
	}

	private static MethodHandle tryBuildOffsetMaskDispatchInt(JSShape[] shapes, int[] offsets, byte[] types, int n,
	                                                          int propId, MethodHandle fallback) {
		if (propId < 0) return null;
		int[] distinctOffsets = collectDistinctOffsets(offsets, n);
		if (distinctOffsets == null) return null;

		boolean allInt = true;
		for (int i = 0; i < n; i++) {
			if ((types[i] & JSShape.TYPE_MASK) != JSShape.TYPE_INT) {
				allInt = false;
				break;
			}
		}

		MethodHandle chain = fallback;
		for (int i = distinctOffsets.length - 1; i >= 0; i--) {
			int off = distinctOffsets[i];
			MethodHandle fastGetter;
			MethodHandle test;
			if (allInt) {
				fastGetter = (off < 8)
				 ? MH_GET_SLOT_INT[off]
				 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_EXACT_INT, 0, off);
				test = buildMatchPropBaseTypeGuard(propId, off, JSShape.TYPE_INT);
			} else {
				fastGetter = MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_INT, 0, off);
				test = buildMatchPropGuard(propId, off);
			}
			chain = MethodHandles.guardWithTest(test, fastGetter.asType(fallback.type()), chain);
		}
		return chain;
	}

	private static MethodHandle tryBuildOffsetMaskDispatchLong(JSShape[] shapes, int[] offsets, int n, int propId,
	                                                           MethodHandle fallback) {
		if (propId < 0) return null;
		int[] distinctOffsets = collectDistinctOffsets(offsets, n);
		if (distinctOffsets == null) return null;

		MethodHandle chain = fallback;
		for (int i = distinctOffsets.length - 1; i >= 0; i--) {
			int          off        = distinctOffsets[i];
			MethodHandle fastGetter = MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_LONG, 0, off);
			MethodHandle test       = buildMatchPropGuard(propId, off);
			chain = MethodHandles.guardWithTest(test, fastGetter.asType(fallback.type()), chain);
		}
		return chain;
	}

	private static MethodHandle guardedSetterObjectForSlot(int off, byte type, MethodHandle fallback) {
		byte base = (byte) (type & JSShape.TYPE_MASK);
		if (base == JSShape.TYPE_INT) {
			MethodHandle raw = (off < 8)
			 ? MH_SET_SLOT_DOUBLE_AS_OBJ[off]
			 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE_AS_OBJ, 0, off);
			return MethodHandles.guardWithTest(MH_IS_INT32_SETTER_OBJECT, raw.asType(fallback.type()), fallback);
		}
		if (base == JSShape.TYPE_DOUBLE) {
			MethodHandle raw = (off < 8)
			 ? MH_SET_SLOT_DOUBLE_AS_OBJ[off]
			 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE_AS_OBJ, 0, off);
			return MethodHandles.guardWithTest(MH_IS_NUMBER_SETTER_OBJECT, raw.asType(fallback.type()), fallback);
		}
		if (base == JSShape.TYPE_OBJECT) {
			MethodHandle raw = (off < 8)
			 ? MH_SET_SLOT_OBJECT[off]
			 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT, 0, off);
			return MethodHandles.guardWithTest(MH_IS_NON_NUMBER_SETTER_OBJECT, raw.asType(fallback.type()), fallback);
		}
		return fallback;
	}

	/** 构建异槽多态扁平 Switch 守卫（Object setter 版）。签名 {@code (Object, Object) -> void}。 */
	public static MethodHandle buildFlatPolySwitchSetterObject(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes  = snap.shapes();
		int[]     offsets = snap.offsets();
		byte[]    types   = snap.types();
		int       n       = shapes.length;

		if (!SUPPORTS_TABLE_SWITCH || n == 0) {
			return buildFlatPolySwitchSetterObjectLinear(shapes, offsets, types, n, fallback);
		}

		try {
			int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
			for (JSShape s : shapes) {
				minId = Math.min(minId, s.id);
				maxId = Math.max(maxId, s.id);
			}
			int span = maxId - minId + 1;

			if (span <= n * 4 && span <= 64) {
				MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

				MethodHandle[] targets = new MethodHandle[span];
				Arrays.fill(targets, fallbackWithSel);

				for (int i = 0; i < n; i++) {
					int          idx        = shapes[i].id - minId;
					MethodHandle fastSetter = guardedSetterObjectForSlot(offsets[i], types[i], fallback);

					targets[idx] = MethodHandles.dropArguments(fastSetter.asType(fallback.type()), 0, int.class);
				}

				MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
				MethodHandle selector = buildShapeIdSelector(minId, span);

				return MethodHandles.foldArguments(ts, selector);
			}
		} catch (Throwable ignored) { }

		return buildFlatPolySwitchSetterObjectLinear(shapes, offsets, types, n, fallback);
	}

	/** 构建异槽多态扁平 Switch 守卫（double setter 版）。签名 {@code (Object, double) -> void}。 */
	public static MethodHandle buildFlatPolySwitchSetterDouble(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes  = snap.shapes();
		int[]     offsets = snap.offsets();
		byte[]    types   = snap.types();
		int       n       = shapes.length;

		if (!SUPPORTS_TABLE_SWITCH || n == 0) {
			return buildFlatPolySwitchSetterDoubleLinear(shapes, offsets, types, n, fallback);
		}

		try {
			int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
			for (JSShape s : shapes) {
				minId = Math.min(minId, s.id);
				maxId = Math.max(maxId, s.id);
			}
			int span = maxId - minId + 1;

			if (span <= n * 4 && span <= 64) {
				MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

				MethodHandle[] targets = new MethodHandle[span];
				Arrays.fill(targets, fallbackWithSel);

				for (int i = 0; i < n; i++) {
					int  idx  = shapes[i].id - minId;
					int  off  = offsets[i];
					byte base = (byte) (types[i] & JSShape.TYPE_MASK);
					MethodHandle fastSetter;
					if (base == JSShape.TYPE_DOUBLE) {
						fastSetter = off < 8
						 ? MH_SET_SLOT_DOUBLE[off]
						 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE, 0, off);
					} else if (base == JSShape.TYPE_INT) {
						MethodHandle raw = off < 8
						 ? MH_SET_SLOT_DOUBLE[off]
						 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE, 0, off);
						fastSetter = MethodHandles.guardWithTest(MH_IS_INT32_SETTER_DOUBLE, raw.asType(fallback.type()), fallback);
					} else {
						fastSetter = fallback;
					}

					targets[idx] = MethodHandles.dropArguments(fastSetter.asType(fallback.type()), 0, int.class);
				}

				MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
				MethodHandle selector = buildShapeIdSelector(minId, span);

				return MethodHandles.foldArguments(ts, selector);
			}
		} catch (Throwable ignored) { }

		return buildFlatPolySwitchSetterDoubleLinear(shapes, offsets, types, n, fallback);
	}

	/** 构建异槽多态扁平 Switch 守卫（int setter 版）。签名 {@code (Object, int) -> void}。 */
	public static MethodHandle buildFlatPolySwitchSetterInt(PolySnapshot snap, MethodHandle fallback) {
		JSShape[] shapes  = snap.shapes();
		int[]     offsets = snap.offsets();
		byte[]    types   = snap.types();
		int       n       = shapes.length;

		if (!SUPPORTS_TABLE_SWITCH || n == 0) {
			return buildFlatPolySwitchSetterIntLinear(shapes, offsets, types, n, fallback);
		}

		try {
			int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
			for (JSShape s : shapes) {
				minId = Math.min(minId, s.id);
				maxId = Math.max(maxId, s.id);
			}
			int span = maxId - minId + 1;

			if (span <= n * 4 && span <= 64) {
				MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);

				MethodHandle[] targets = new MethodHandle[span];
				Arrays.fill(targets, fallbackWithSel);

				for (int i = 0; i < n; i++) {
					int idx = shapes[i].id - minId;
					int off = offsets[i];
					MethodHandle fastSetter;
					if (JSShape.isNumericType(types[i])) {
						fastSetter = off < 8
						 ? MH_SET_SLOT_INT[off]
						 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_INT, 0, off);
					} else {
						fastSetter = fallback;
					}

					targets[idx] = MethodHandles.dropArguments(fastSetter.asType(fallback.type()), 0, int.class);
				}

				MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
				MethodHandle selector = buildShapeIdSelector(minId, span);

				return MethodHandles.foldArguments(ts, selector);
			}
		} catch (Throwable ignored) { }

		return buildFlatPolySwitchSetterIntLinear(shapes, offsets, types, n, fallback);
	}

	public static MethodHandle buildShapeIdSelector(int minId, int span) {
		return MethodHandles.insertArguments(
		 JSLinker.findStaticMH(JSPolyGuards.class, "shapeIdSelector", MethodType.methodType(int.class, int.class, int.class, Object.class)),
		 0, minId, span
		);
	}

	public static int shapeIdSelector(int minId, int span, Object target) {
		if (target instanceof JSObject jsObj) {
			int idx = jsObj.shape.id - minId;
			if (Integer.compareUnsigned(idx, span) < 0) return idx;
		}
		return -1;
	}

	public static int shapeIndexSelector(JSShape[] shapes, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) return i;
			}
		}
		return -1;
	}

	private static MethodHandle buildShapeIndexSelector(JSShape[] shapes) {
		return JSLinker.findStaticMH(JSPolyGuards.class, "shapeIndexSelector", MethodType.methodType(int.class, JSShape[].class, Object.class))
		 .bindTo(shapes);
	}

	/**
	 * 构建多态原型方法调用的扁平 tableSwitch 分发器（消除链式 guardWithTest 导致的 C2 recursive inlining too deep）。
	 */
	public static MethodHandle buildFlatPolyInvoke(JSShape[] shapes, MethodHandle[] entryTargets, int n,
	                                               MethodHandle fallback) {
		if (n <= 0) return fallback;
		MethodType siteType = fallback.type();
		if (SUPPORTS_TABLE_SWITCH) {
			try {
				int minId = Integer.MAX_VALUE, maxId = Integer.MIN_VALUE;
				for (int i = 0; i < n; i++) {
					int id = shapes[i].id;
					if (id < minId) minId = id;
					if (id > maxId) maxId = id;
				}
				int          span            = maxId - minId + 1;
				MethodHandle fallbackWithSel = MethodHandles.dropArguments(fallback, 0, int.class);
				if (span > 0 && span <= 64) {
					MethodHandle[] targets = new MethodHandle[span];
					Arrays.fill(targets, fallbackWithSel);
					for (int i = 0; i < n; i++) {
						int idx = shapes[i].id - minId;
						targets[idx] = MethodHandles.dropArguments(entryTargets[i].asType(siteType), 0, int.class);
					}
					MethodHandle ts = invokeTableSwitch(fallbackWithSel, targets);
					return MethodHandles.foldArguments(ts, buildShapeIdSelector(minId, span));
				}
				MethodHandle[] targets = new MethodHandle[n];
				for (int i = 0; i < n; i++) {
					targets[i] = MethodHandles.dropArguments(entryTargets[i].asType(siteType), 0, int.class);
				}
				MethodHandle ts = invokeTableSwitch(fallbackWithSel, targets);
				return MethodHandles.foldArguments(ts, buildShapeIndexSelector(Arrays.copyOf(shapes, n)));
			} catch (Throwable ignored) { }
		}

		MethodHandle chain = fallback;
		List<Class<?>> trailing = siteType.parameterCount() > 1
		 ? siteType.parameterList().subList(1, siteType.parameterCount())
		 : Collections.emptyList();
		for (int i = n - 1; i >= 0; i--) {
			MethodHandle test = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
			if (!trailing.isEmpty()) {
				test = MethodHandles.dropArguments(test, 1, trailing);
			}
			chain = MethodHandles.guardWithTest(test, entryTargets[i].asType(siteType), chain);
		}
		return chain;
	}

	public static Object polyGetObject(JSShape[] shapes, int[] offsets, MethodHandle fallback, Object target)
	 throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) return jsObj.getSlot(offsets[i]);
			}
		}
		return fallback.invoke(target);
	}

	public static double polyGetDouble(JSShape[] shapes, int[] offsets, MethodHandle fallback, Object target)
	 throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) return jsObj.getDoubleSlot(offsets[i]);
			}
		}
		return (double) fallback.invoke(target);
	}

	public static int polyGetInt(JSShape[] shapes, int[] offsets, MethodHandle fallback, Object target)
	 throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) {
					int off = offsets[i];
					return jsObj.isDoubleSlot(off) ? JSOps.toInt(jsObj.getDoubleSlot(off)) : JSOps.toInt(jsObj.getSlot(off));
				}
			}
		}
		return (int) fallback.invoke(target);
	}

	public static long polyGetLong(JSShape[] shapes, int[] offsets, MethodHandle fallback, Object target)
	 throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) return JSOps.toLong(jsObj.getSlot(offsets[i]));
			}
		}
		return (long) fallback.invoke(target);
	}

	public static MethodHandle buildFlatPolySwitchObjectLinear(JSShape[] shapes, int[] offsets, int n,
	                                                           MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polyGetObject",
			 MethodType.methodType(Object.class, JSShape[].class, int[].class, MethodHandle.class, Object.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static MethodHandle buildFlatPolySwitchDoubleLinear(JSShape[] shapes, int[] offsets, int n,
	                                                           MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polyGetDouble",
			 MethodType.methodType(double.class, JSShape[].class, int[].class, MethodHandle.class, Object.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static MethodHandle buildFlatPolySwitchIntLinear(JSShape[] shapes, int[] offsets, int n,
	                                                        MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polyGetInt",
			 MethodType.methodType(int.class, JSShape[].class, int[].class, MethodHandle.class, Object.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static MethodHandle buildFlatPolySwitchLongLinear(JSShape[] shapes, int[] offsets, int n,
	                                                         MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polyGetLong",
			 MethodType.methodType(long.class, JSShape[].class, int[].class, MethodHandle.class, Object.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static void polySetObject(JSShape[] shapes, int[] offsets, byte[] types, MethodHandle fallback, Object target,
	                                 Object value) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) {
					byte base = (byte) (types[i] & JSShape.TYPE_MASK);
					if (base == JSShape.TYPE_OBJECT && !(value instanceof Number)) {
						jsObj.setSlot(offsets[i], value);
						return;
					}
					if (base == JSShape.TYPE_DOUBLE && value instanceof Number num) {
						jsObj.setDoubleSlot(offsets[i], num.doubleValue());
						return;
					}
					if (base == JSShape.TYPE_INT && value instanceof Number num) {
						double d = num.doubleValue();
						if (JSShape.isExactInt32(d)) {
							jsObj.setDoubleSlot(offsets[i], d);
							return;
						}
					}
					break;
				}
			}
		}
		fallback.invoke(target, value);
	}

	public static void polySetDouble(JSShape[] shapes, int[] offsets, byte[] types, MethodHandle fallback, Object target,
	                                 double value) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) {
					byte base = (byte) (types[i] & JSShape.TYPE_MASK);
					if (base == JSShape.TYPE_DOUBLE || (base == JSShape.TYPE_INT && JSShape.isExactInt32(value))) {
						jsObj.setDoubleSlot(offsets[i], value);
						return;
					}
					break;
				}
			}
		}
		fallback.invoke(target, value);
	}

	public static MethodHandle buildFlatPolySwitchSetterObjectLinear(JSShape[] shapes, int[] offsets, byte[] types, int n,
	                                                                 MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polySetObject",
			 MethodType.methodType(void.class, JSShape[].class, int[].class, byte[].class, MethodHandle.class, Object.class, Object.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, types, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static MethodHandle buildFlatPolySwitchSetterDoubleLinear(JSShape[] shapes, int[] offsets, byte[] types, int n,
	                                                                 MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polySetDouble",
			 MethodType.methodType(void.class, JSShape[].class, int[].class, byte[].class, MethodHandle.class, Object.class, double.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, types, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static void polySetInt(JSShape[] shapes, int[] offsets, byte[] types, MethodHandle fallback, Object target,
	                              int value) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) {
					if (JSShape.isNumericType(types[i])) {
						jsObj.setDoubleSlot(offsets[i], (double) value);
						return;
					}
					break;
				}
			}
		}
		fallback.invoke(target, value);
	}

	public static MethodHandle buildFlatPolySwitchSetterIntLinear(JSShape[] shapes, int[] offsets, byte[] types, int n,
	                                                              MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polySetInt",
			 MethodType.methodType(void.class, JSShape[].class, int[].class, byte[].class, MethodHandle.class, Object.class, int.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, types, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static boolean isMatchPropAt(int propId, int offset, Object target) {
		return target instanceof JSObject jsObj && jsObj.shape.hasPropertyAt(propId, offset);
	}

	public static boolean isMatchPropAtInline(int propId, long keyFieldOffset, Object target) {
		return target instanceof JSObject jsObj && UNSAFE.getInt(jsObj.shape, keyFieldOffset) == propId;
	}

	public static boolean isMatchPropAndBaseTypeAtInline(int propId, byte expectedBaseType, long keyFieldOffset,
	                                                     long typeFieldOffset, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			return UNSAFE.getInt(s, keyFieldOffset) == propId
			       && (UNSAFE.getByte(s, typeFieldOffset) & (JSShape.TYPE_MASK | JSShape.FLAG_ACCESSOR)) == expectedBaseType;
		}
		return false;
	}

	public static boolean isMatchPropAndBaseTypeAt(int propId, int offset, byte expectedBaseType, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			return s.hasPropertyAt(propId, offset)
			       && (s.getSlotType(offset) & (JSShape.TYPE_MASK | JSShape.FLAG_ACCESSOR)) == expectedBaseType;
		}
		return false;
	}

	public static boolean isMatchPropAndNumericAtInline(int propId, long keyFieldOffset, long typeFieldOffset,
	                                                    Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			if (UNSAFE.getInt(s, keyFieldOffset) == propId) {
				byte t = UNSAFE.getByte(s, typeFieldOffset);
				return (t & JSShape.FLAG_ACCESSOR) == 0 && JSShape.isNumericType(t);
			}
		}
		return false;
	}

	public static boolean isMatchPropAndNumericAt(int propId, int offset, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			if (s.hasPropertyAt(propId, offset)) {
				byte t = s.getSlotType(offset);
				return (t & JSShape.FLAG_ACCESSOR) == 0 && JSShape.isNumericType(t);
			}
		}
		return false;
	}

	public static MethodHandle buildMatchPropGuard(int propId, int off) {
		if (off >= 0 && off < JSShape.INLINE_PROPERTY_CAPACITY) {
			return MethodHandles.insertArguments(MH_IS_MATCH_PROP_INLINE, 0, propId, JSShape.SHAPE_KEY_OFFSETS[off]);
		}
		return MethodHandles.insertArguments(MH_IS_MATCH_PROP, 0, propId, off);
	}

	public static MethodHandle buildMatchPropBaseTypeGuard(int propId, int off, byte expectedBaseType) {
		if (off >= 0 && off < JSShape.INLINE_PROPERTY_CAPACITY) {
			return MethodHandles.insertArguments(
			 MH_IS_MATCH_PROP_AND_BASE_TYPE_INLINE, 0,
			 propId, expectedBaseType, JSShape.SHAPE_KEY_OFFSETS[off], JSShape.SHAPE_TYPE_OFFSETS[off]
			);
		}
		return MethodHandles.insertArguments(MH_IS_MATCH_PROP_AND_BASE_TYPE, 0, propId, off, expectedBaseType);
	}

	public static MethodHandle buildMatchPropNumericGuard(int propId, int off) {
		if (off >= 0 && off < JSShape.INLINE_PROPERTY_CAPACITY) {
			return MethodHandles.insertArguments(
			 MH_IS_MATCH_PROP_AND_NUMERIC_INLINE, 0,
			 propId, JSShape.SHAPE_KEY_OFFSETS[off], JSShape.SHAPE_TYPE_OFFSETS[off]
			);
		}
		return MethodHandles.insertArguments(MH_IS_MATCH_PROP_AND_NUMERIC, 0, propId, off);
	}

	public static boolean isShapeN(JSShape[] shapes, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static MethodHandle buildMultiShapeGuard(JSShape[] shapes, int propId, int commonOff) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE.bindTo(shapes[0]);

		if (propId >= 0 && commonOff >= 0) {
			return buildMatchPropGuard(propId, commonOff);
		}

		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeN", MethodType.methodType(boolean.class, JSShape[].class, Object.class)).bindTo(shapes);
	}

	public static MethodHandle buildMultiShapeGuardBaseType(JSShape[] shapes, int propId, int commonOff,
	                                                        byte expectedBaseType) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE.bindTo(shapes[0]);

		if (propId >= 0 && commonOff >= 0) {
			return buildMatchPropBaseTypeGuard(propId, commonOff, expectedBaseType);
		}

		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeN", MethodType.methodType(boolean.class, JSShape[].class, Object.class)).bindTo(shapes);
	}

	public static MethodHandle buildMultiShapeGuardNumeric(JSShape[] shapes, int propId, int commonOff) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE.bindTo(shapes[0]);

		if (propId >= 0 && commonOff >= 0) {
			return buildMatchPropNumericGuard(propId, commonOff);
		}

		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeN", MethodType.methodType(boolean.class, JSShape[].class, Object.class)).bindTo(shapes);
	}

	public static boolean isShapeNSetterDouble(JSShape[] shapes, Object target, double val) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static boolean isShapeNSetterIntDouble(JSShape[] shapes, Object target, double val) {
		if (!JSShape.isExactInt32(val)) return false;
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static MethodHandle buildMultiShapeGuardSetterDouble(JSShape[] shapes) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE_SETTER_DOUBLE.bindTo(shapes[0]);
		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterDouble", MethodType.methodType(boolean.class, JSShape[].class, Object.class, double.class)).bindTo(shapes);
	}

	public static MethodHandle buildMultiShapeGuardSetterIntDouble(JSShape[] shapes) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE_AND_INT32_DOUBLE.bindTo(shapes[0]);
		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterIntDouble", MethodType.methodType(boolean.class, JSShape[].class, Object.class, double.class)).bindTo(shapes);
	}

	public static boolean isShapeNSetterInt(JSShape[] shapes, Object target, int val) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static MethodHandle buildMultiShapeGuardSetterInt(JSShape[] shapes) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE_SETTER_INT.bindTo(shapes[0]);
		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterInt", MethodType.methodType(boolean.class, JSShape[].class, Object.class, int.class)).bindTo(shapes);
	}

	public static boolean isShapeNSetterObject(JSShape[] shapes, Object target, Object val) {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static boolean isShapeNSetterTypedObject(JSShape[] shapes, byte expectedBaseType, Object target, Object val) {
		if (expectedBaseType == JSShape.TYPE_INT) {
			if (!(val instanceof Number num && JSShape.isExactInt32(num.doubleValue()))) return false;
		} else if (expectedBaseType == JSShape.TYPE_DOUBLE) {
			if (!(val instanceof Number)) return false;
		} else if (expectedBaseType == JSShape.TYPE_OBJECT) {
			if (val instanceof Number) return false;
		}
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (JSShape shape : shapes) {
				if (s == shape) return true;
			}
		}
		return false;
	}

	public static MethodHandle buildMultiShapeGuardSetterObject(JSShape[] shapes) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE_SETTER_OBJECT.bindTo(shapes[0]);
		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterObject", MethodType.methodType(boolean.class, JSShape[].class, Object.class, Object.class)).bindTo(shapes);
	}

	public static MethodHandle buildMultiShapeGuardSetterTypedObject(JSShape[] shapes, byte expectedBaseType) {
		int n = shapes.length;
		if (n == 1) {
			if (expectedBaseType == JSShape.TYPE_INT) return MH_IS_EXACT_SHAPE_AND_INT32_OBJECT.bindTo(shapes[0]);
			if (expectedBaseType == JSShape.TYPE_DOUBLE) return MH_IS_EXACT_SHAPE_AND_NUMBER_OBJECT.bindTo(shapes[0]);
			if (expectedBaseType == JSShape.TYPE_OBJECT) return MH_IS_EXACT_SHAPE_AND_NON_NUMBER_OBJECT.bindTo(shapes[0]);
			return MH_IS_EXACT_SHAPE_SETTER_OBJECT.bindTo(shapes[0]);
		}
		return MethodHandles.insertArguments(
		 JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterTypedObject",
		  MethodType.methodType(boolean.class, JSShape[].class, byte.class, Object.class, Object.class)),
		 0, shapes, expectedBaseType
		);
	}

	public static MethodHandle getAdaptiveFallback(ChainedCallSite site) {
		return (site.getPolyCount() < 64 && site.getInitialFallback() != null)
		 ? site.getInitialFallback()
		 : (site.getMegamorphicTarget() != null ? site.getMegamorphicTarget() : site.getTarget());
	}
}
