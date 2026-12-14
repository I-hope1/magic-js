package hope.magic.js.runtime;

import hope.magic.js.runtime.JSLinker.PolySnapshot;
import hope.magic.runtime.Magic;
import jdk.internal.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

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
	private static final LongAdder CENSUS_ADAPTIVE_UNDER64    = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_ADAPTIVE_OVER64_MEGA = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_POLY_GET_MISS        = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_POLY_SET_MISS        = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_SWITCH_GET_MISS      = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_SWITCH_SET_MISS      = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final LongAdder CENSUS_SWITCH_INVOKE_MISS   = ChainedCallSite.CENSUS ? new LongAdder() : null;
	private static final MethodHandle MH_COUNT_SWITCH_GET_MISS;
	private static final MethodHandle MH_COUNT_SWITCH_SET_MISS;
	private static final MethodHandle MH_COUNT_SWITCH_INVOKE_MISS;
	private static final MethodHandle MH_MEGA_INVOKE_0;
	private static final MethodHandle MH_MEGA_INVOKE_1;
	private static final MethodHandle MH_MEGA_INVOKE_2;
	private static final MethodHandle MH_MEGA_INVOKE_3;
	private static final MethodHandle MH_MEGA_INVOKE_4;
	private static final MethodHandle MH_MEGA_INVOKE_N;
	private static final Object[]     NO_ARGS = new Object[0];

	public static void countSwitchGetMiss()    { if (CENSUS_SWITCH_GET_MISS != null) CENSUS_SWITCH_GET_MISS.increment(); }
	public static void countSwitchSetMiss()    { if (CENSUS_SWITCH_SET_MISS != null) CENSUS_SWITCH_SET_MISS.increment(); }
	public static void countSwitchInvokeMiss() { if (CENSUS_SWITCH_INVOKE_MISS != null) CENSUS_SWITCH_INVOKE_MISS.increment(); }

	public static String formatCensusCounters() {
		if (!ChainedCallSite.CENSUS) return "{}";
		return String.format("{adaptiveUnder64=%d, adaptiveOver64Mega=%d, polyGetMiss=%d, polySetMiss=%d, switchGetMiss=%d, switchSetMiss=%d, switchInvokeMiss=%d}",
		 CENSUS_ADAPTIVE_UNDER64.sum(), CENSUS_ADAPTIVE_OVER64_MEGA.sum(),
		 CENSUS_POLY_GET_MISS.sum(), CENSUS_POLY_SET_MISS.sum(),
		 CENSUS_SWITCH_GET_MISS.sum(), CENSUS_SWITCH_SET_MISS.sum(), CENSUS_SWITCH_INVOKE_MISS.sum());
	}

	private static MethodHandle wrapSwitchCensus(MethodHandle fallback, MethodHandle counter) {
		return (ChainedCallSite.CENSUS && counter != null) ? MethodHandles.foldArguments(fallback, counter) : fallback;
	}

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
			 MethodType.methodType(boolean.class, int.class, byte.class, long.class, int.class, Object.class)
			);
			MH_IS_MATCH_PROP_AND_BASE_TYPE = LOOKUP.findStatic(
			 JSPolyGuards.class,
			 "isMatchPropAndBaseTypeAt",
			 MethodType.methodType(boolean.class, int.class, int.class, byte.class, Object.class)
			);
			if (ChainedCallSite.CENSUS) {
				MH_COUNT_SWITCH_GET_MISS = LOOKUP.findStatic(JSPolyGuards.class, "countSwitchGetMiss", MethodType.methodType(void.class));
				MH_COUNT_SWITCH_SET_MISS = LOOKUP.findStatic(JSPolyGuards.class, "countSwitchSetMiss", MethodType.methodType(void.class));
				MH_COUNT_SWITCH_INVOKE_MISS = LOOKUP.findStatic(JSPolyGuards.class, "countSwitchInvokeMiss", MethodType.methodType(void.class));
			} else {
				MH_COUNT_SWITCH_GET_MISS = null;
				MH_COUNT_SWITCH_SET_MISS = null;
				MH_COUNT_SWITCH_INVOKE_MISS = null;
			}
			MH_MEGA_INVOKE_0 = LOOKUP.findStatic(JSPolyGuards.class, "megaInvoke0",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class));
			MH_MEGA_INVOKE_1 = LOOKUP.findStatic(JSPolyGuards.class, "megaInvoke1",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class, Object.class));
			MH_MEGA_INVOKE_2 = LOOKUP.findStatic(JSPolyGuards.class, "megaInvoke2",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class, Object.class, Object.class));
			MH_MEGA_INVOKE_3 = LOOKUP.findStatic(JSPolyGuards.class, "megaInvoke3",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class, Object.class, Object.class, Object.class));
			MH_MEGA_INVOKE_4 = LOOKUP.findStatic(JSPolyGuards.class, "megaInvoke4",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class, Object.class, Object.class, Object.class, Object.class));
			MH_MEGA_INVOKE_N = LOOKUP.findStatic(JSPolyGuards.class, "megaInvokeN",
			 MethodType.methodType(Object.class, ChainedCallSite.class, String.class, ChainedCallSite.MegaEntry[].class, Object.class, Object[].class));
		} catch (Throwable t) {
			throw new ExceptionInInitializerError(t);
		}
	}

	private static ChainedCallSite.MegaEntry lookupOrResolveMegaEntry(ChainedCallSite site, String methodName, Object target) {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			if (ChainedCallSite.MEGA_MRU) {
				ChainedCallSite.MegaEntry mru = site.mruMegaEntry;
				if (mru != null && mru.shape == shape
				    && (mru.expectedProto == null || mru.expectedProto == jsObj.getPrototype())) {
					return mru;
				}
			}
			ChainedCallSite.MegaEntry[] cache = site.megaInvokeCache;
			if (cache != null) {
				ChainedCallSite.MegaEntry entry = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
				if (entry != null && entry.shape == shape
				    && (entry.expectedProto == null || entry.expectedProto == jsObj.getPrototype())) {
					if (ChainedCallSite.MEGA_MRU) {
						site.mruMegaEntry = entry;
					}
					return entry;
				}
			}
			return site.resolveAndCacheMegaProtoEntry(jsObj, methodName);
		}
		return null;
	}

	private static Object megaInvokeSlow0(ChainedCallSite site, String methodName, Object target) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call0(null, target) : entry.func.call0(null, target);
		}
		return JSLinker.invokeGeneric(target, NO_ARGS, methodName);
	}

	private static Object megaInvokeSlow1(ChainedCallSite site, String methodName, Object target, Object a0) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call1(null, target, a0) : entry.func.call1(null, target, a0);
		}
		return JSLinker.invokeGeneric(target, new Object[]{a0}, methodName);
	}

	private static Object megaInvokeSlow2(ChainedCallSite site, String methodName, Object target, Object a0, Object a1) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call2(null, target, a0, a1) : entry.func.call2(null, target, a0, a1);
		}
		return JSLinker.invokeGeneric(target, new Object[]{a0, a1}, methodName);
	}

	private static Object megaInvokeSlow3(ChainedCallSite site, String methodName, Object target, Object a0, Object a1, Object a2) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call3(null, target, a0, a1, a2) : entry.func.call3(null, target, a0, a1, a2);
		}
		return JSLinker.invokeGeneric(target, new Object[]{a0, a1, a2}, methodName);
	}

	private static Object megaInvokeSlow4(ChainedCallSite site, String methodName, Object target, Object a0, Object a1, Object a2, Object a3) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call4(null, target, a0, a1, a2, a3) : entry.func.call4(null, target, a0, a1, a2, a3);
		}
		return JSLinker.invokeGeneric(target, new Object[]{a0, a1, a2, a3}, methodName);
	}

	public static Object megaInvoke0(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			ChainedCallSite.MegaEntry e = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
			if (e != null && e.shape == shape && e.expectedProto == null && e.callable != null) {
				return e.callable.call0(null, target);
			}
		}
		return megaInvokeSlow0(site, methodName, target);
	}

	public static Object megaInvoke1(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target, Object a0) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			ChainedCallSite.MegaEntry e = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
			if (e != null && e.shape == shape && e.expectedProto == null && e.callable != null) {
				return e.callable.call1(null, target, a0);
			}
		}
		return megaInvokeSlow1(site, methodName, target, a0);
	}

	public static Object megaInvoke2(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target, Object a0, Object a1) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			ChainedCallSite.MegaEntry e = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
			if (e != null && e.shape == shape && e.expectedProto == null && e.callable != null) {
				return e.callable.call2(null, target, a0, a1);
			}
		}
		return megaInvokeSlow2(site, methodName, target, a0, a1);
	}

	public static Object megaInvoke3(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target, Object a0, Object a1, Object a2) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			ChainedCallSite.MegaEntry e = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
			if (e != null && e.shape == shape && e.expectedProto == null && e.callable != null) {
				return e.callable.call3(null, target, a0, a1, a2);
			}
		}
		return megaInvokeSlow3(site, methodName, target, a0, a1, a2);
	}

	public static Object megaInvoke4(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target, Object a0, Object a1, Object a2, Object a3) throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape shape = jsObj.shape;
			ChainedCallSite.MegaEntry e = cache[(shape.id * ChainedCallSite.PHI_32) >>> 27];
			if (e != null && e.shape == shape && e.expectedProto == null && e.callable != null) {
				return e.callable.call4(null, target, a0, a1, a2, a3);
			}
		}
		return megaInvokeSlow4(site, methodName, target, a0, a1, a2, a3);
	}

	public static Object megaInvokeN(ChainedCallSite site, String methodName, ChainedCallSite.MegaEntry[] cache, Object target, Object[] args) throws Throwable {
		ChainedCallSite.MegaEntry entry = lookupOrResolveMegaEntry(site, methodName, target);
		if (entry != null) {
			JSCallableObject co = entry.callable;
			return co != null ? co.call(null, target, args) : entry.func.call(null, target, args);
		}
		return JSLinker.invokeGeneric(target, args, methodName);
	}

	/**
	 * 构建共享超态调用分派器：统一通过 JSCallableObject.call* invokevirtual 派发，避免继续按形态展开 switch 触发 C2 内联膨胀。
	 */
	public static MethodHandle buildPolyInvokeMega(ChainedCallSite site, String methodName, MethodType siteType) {
		int arity = siteType.parameterCount() - 1;
		MethodHandle raw = switch (arity) {
			case 0 -> MH_MEGA_INVOKE_0;
			case 1 -> MH_MEGA_INVOKE_1;
			case 2 -> MH_MEGA_INVOKE_2;
			case 3 -> MH_MEGA_INVOKE_3;
			case 4 -> MH_MEGA_INVOKE_4;
			default -> MH_MEGA_INVOKE_N.asCollector(4, Object[].class, arity);
		};
		MethodHandle bound = MethodHandles.insertArguments(raw, 0, site, methodName, site.getOrCreateMegaInvokeCache());
		if (siteType.returnType() == double.class) {
			bound = MethodHandles.filterReturnValue(bound, JSLinker.MH_TO_DOUBLE);
		}
		return bound.asType(siteType);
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
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_GET_MISS);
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
						if ((type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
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
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_GET_MISS);
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		// 小规模多态 (n <= 2) 展开式级联 GWT
		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				int off = offsets[i];
				MethodHandle fastGetter = off < 8
				 ? MH_GET_SLOT_DOUBLE[off]
				 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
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
						if ((type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_DOUBLE[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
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

		return buildFlatPolySwitchDoubleLinear(shapes, offsets, n, fallback);
	}

	/** 构建异槽多态扁平 Switch 守卫（int getter 版）。签名 {@code (Object) -> int}。 */
	public static MethodHandle buildFlatPolySwitchInt(PolySnapshot snap, MethodHandle fallback) {
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_GET_MISS);
		JSShape[] shapes = snap.shapes();
		int       n      = shapes.length;
		if (n == 0) return fallback;
		int[]  offsets = snap.offsets();
		byte[] types   = snap.types();

		if (n <= 2) {
			MethodHandle chain = fallback;
			for (int i = n - 1; i >= 0; i--) {
				int  off  = offsets[i];
				byte type = types[i];
				MethodHandle fastGetter = (off < 8 && (type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE)
				 ? MH_GET_SLOT_DOUBLE_AS_INT[off]
				 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_INT, 0, off);
				MethodHandle exactTest = MH_IS_EXACT_SHAPE.bindTo(shapes[i]);
				chain = MethodHandles.guardWithTest(exactTest, fastGetter.asType(fallback.type()), chain);
			}
			return chain;
		}

		MethodHandle maskChain = tryBuildOffsetMaskDispatchInt(shapes, offsets, n, snap.propId(), fallback);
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

						MethodHandle fastGetter = (off < 8 && (type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE)
						 ? MH_GET_SLOT_DOUBLE_AS_INT[off]
						 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_INT, 0, off);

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
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_GET_MISS);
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
						if ((type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
							fastGetter = (off < 8)
							 ? MH_GET_SLOT_DOUBLE[off]
							 : MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_DOUBLE, 0, off);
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
			if ((types[i] & JSShape.TYPE_MASK) != JSShape.TYPE_DOUBLE) {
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
			MethodHandle test = buildMatchPropGuard(propId, off);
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

	private static MethodHandle tryBuildOffsetMaskDispatchInt(JSShape[] shapes, int[] offsets, int n, int propId,
	                                                          MethodHandle fallback) {
		if (propId < 0) return null;
		int[] distinctOffsets = collectDistinctOffsets(offsets, n);
		if (distinctOffsets == null) return null;

		MethodHandle chain = fallback;
		for (int i = distinctOffsets.length - 1; i >= 0; i--) {
			int          off        = distinctOffsets[i];
			MethodHandle fastGetter = MethodHandles.insertArguments(MH_GET_JS_OBJ_SLOT_INT, 0, off);
			MethodHandle test       = buildMatchPropGuard(propId, off);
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

	/** 构建异槽多态扁平 Switch 守卫（Object setter 版）。签名 {@code (Object, Object) -> void}。 */
	public static MethodHandle buildFlatPolySwitchSetterObject(PolySnapshot snap, MethodHandle fallback) {
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_SET_MISS);
		JSShape[] shapes  = snap.shapes();
		int[]     offsets = snap.offsets();
		byte[]    types   = snap.types();
		int       n       = shapes.length;

		if (!SUPPORTS_TABLE_SWITCH || n == 0) return buildFlatPolySwitchSetterObjectLinear(shapes, offsets, types, n, fallback);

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
					int  idx      = shapes[i].id - minId;
					int  off      = offsets[i];
					byte base     = (byte) (types[i] & JSShape.TYPE_MASK);
					boolean isDbl = base == JSShape.TYPE_DOUBLE;
					MethodHandle fastSetter = isDbl
					 ? (off < 8 ? MH_SET_SLOT_DOUBLE_AS_OBJ[off] : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE_AS_OBJ, 0, off))
					 : (off < 8 ? MH_SET_SLOT_OBJECT[off] : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT, 0, off));
					MethodHandle guarded = fastSetter.asType(fallback.type());
					if (isDbl) {
						guarded = MethodHandles.guardWithTest(MH_IS_NUMBER_SETTER_OBJECT, guarded, fallback);
					} else if (base == JSShape.TYPE_OBJECT) {
						guarded = MethodHandles.guardWithTest(MH_IS_NON_NUMBER_SETTER_OBJECT, guarded, fallback);
					}

					targets[idx] = MethodHandles.dropArguments(guarded, 0, int.class);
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
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_SET_MISS);
		JSShape[] shapes  = snap.shapes();
		int[]     offsets = snap.offsets();
		int       n       = shapes.length;

		if (!SUPPORTS_TABLE_SWITCH || n == 0) return buildFlatPolySwitchSetterDoubleLinear(shapes, offsets, n, fallback);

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
					MethodHandle fastSetter = off < 8
					 ? MH_SET_SLOT_DOUBLE[off]
					 : MethodHandles.insertArguments(MH_SET_JS_OBJ_SLOT_DOUBLE, 0, off);

					targets[idx] = MethodHandles.dropArguments(fastSetter.asType(fallback.type()), 0, int.class);
				}

				MethodHandle ts       = invokeTableSwitch(fallbackWithSel, targets);
				MethodHandle selector = buildShapeIdSelector(minId, span);

				return MethodHandles.foldArguments(ts, selector);
			}
		} catch (Throwable ignored) { }

		return buildFlatPolySwitchSetterDoubleLinear(shapes, offsets, n, fallback);
	}

	public static MethodHandle buildShapeIdSelector(int minId, int span) {
		return MethodHandles.insertArguments(
		 JSLinker.findStaticMH(JSPolyGuards.class, "shapeIdSelector", MethodType.methodType(int.class, int.class, int.class, Object.class)),
		 0, minId, span
		);
	}

	public static int shapeIdSelector(int minId, int span, Object target) {
		if (target instanceof JSObject jsObj) {
			if (JSLinker.CHECK_SHAPE_ID) JSLinker.verifyShapeId(jsObj);
			int cur = JSLinker.USE_ID_SELECTOR ? jsObj.shapeId : jsObj.shape.id;   // P40-D：省一次间接 load 及其屏障
			int idx = cur - minId;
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
		if (ChainedCallSite.CENSUS) fallback = wrapSwitchCensus(fallback, MH_COUNT_SWITCH_INVOKE_MISS);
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
		if (ChainedCallSite.CENSUS) CENSUS_POLY_GET_MISS.increment();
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
		if (ChainedCallSite.CENSUS) CENSUS_POLY_GET_MISS.increment();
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
		if (ChainedCallSite.CENSUS) CENSUS_POLY_GET_MISS.increment();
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
		if (ChainedCallSite.CENSUS) CENSUS_POLY_GET_MISS.increment();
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
					if (base == JSShape.TYPE_DOUBLE && !(value instanceof Number)) break;
					if (base == JSShape.TYPE_OBJECT && (value instanceof Number)) break;
					if (base == JSShape.TYPE_DOUBLE) {
						jsObj.setDoubleSlot(offsets[i], JSOps.toDouble(value));
					} else {
						jsObj.setSlot(offsets[i], value);
					}
					return;
				}
			}
		}
		if (ChainedCallSite.CENSUS) CENSUS_POLY_SET_MISS.increment();
		fallback.invoke(target, value);
	}

	public static void polySetDouble(JSShape[] shapes, int[] offsets, MethodHandle fallback, Object target, double value)
	 throws Throwable {
		if (target instanceof JSObject jsObj) {
			JSShape s = jsObj.shape;
			for (int i = 0, n = shapes.length; i < n; i++) {
				if (s == shapes[i]) {
					jsObj.setDoubleSlot(offsets[i], value);
					return;
				}
			}
		}
		if (ChainedCallSite.CENSUS) CENSUS_POLY_SET_MISS.increment();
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

	public static MethodHandle buildFlatPolySwitchSetterDoubleLinear(JSShape[] shapes, int[] offsets, int n,
	                                                                 MethodHandle fallback) {
		try {
			MethodHandle base = LOOKUP.findStatic(JSPolyGuards.class, "polySetDouble",
			 MethodType.methodType(void.class, JSShape[].class, int[].class, MethodHandle.class, Object.class, double.class));
			return MethodHandles.insertArguments(base, 0, shapes, offsets, fallback);
		} catch (Throwable t) { throw new RuntimeException(t); }
	}

	public static boolean isMatchPropAt(int propId, int offset, Object target) {
		return target instanceof JSObject jsObj && jsObj.shape.hasPropertyAt(propId, offset);
	}

	public static boolean isMatchPropAtInline(int propId, long keyFieldOffset, Object target) {
		return target instanceof JSObject jsObj && UNSAFE.getInt(jsObj.shape, keyFieldOffset) == propId;
	}

	public static boolean isMatchPropAndBaseTypeAtInline(int propId, byte expectedBaseType, long keyFieldOffset,
	                                                    int typeShift, Object target) {
		return target instanceof JSObject jsObj
		       && UNSAFE.getInt(jsObj.shape, keyFieldOffset) == propId
		       && ((int) (jsObj.shape.slotTypes >>> typeShift) & JSShape.TYPE_MASK) == expectedBaseType;
	}

	public static boolean isMatchPropAndBaseTypeAt(int propId, int offset, byte expectedBaseType, Object target) {
		return target instanceof JSObject jsObj
		       && jsObj.shape.hasPropertyAt(propId, offset)
		       && jsObj.shape.getBaseType(offset) == expectedBaseType;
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
			 MH_IS_MATCH_PROP_AND_BASE_TYPE_INLINE,
			 0, propId, expectedBaseType, JSShape.SHAPE_KEY_OFFSETS[off], off << 3
			);
		}
		return MethodHandles.insertArguments(MH_IS_MATCH_PROP_AND_BASE_TYPE, 0, propId, off, expectedBaseType);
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

	public static MethodHandle buildMultiShapeGuardBaseType(JSShape[] shapes, int propId, int commonOff, byte expectedBaseType) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE.bindTo(shapes[0]);

		if (propId >= 0 && commonOff >= 0) {
			return buildMatchPropBaseTypeGuard(propId, commonOff, expectedBaseType);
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

	public static MethodHandle buildMultiShapeGuardSetterDouble(JSShape[] shapes) {
		int n = shapes.length;
		if (n == 1) return MH_IS_EXACT_SHAPE_SETTER_DOUBLE.bindTo(shapes[0]);
		return JSLinker.findStaticMH(JSPolyGuards.class, "isShapeNSetterDouble", MethodType.methodType(boolean.class, JSShape[].class, Object.class, double.class)).bindTo(shapes);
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
		if (expectedBaseType == JSShape.TYPE_DOUBLE) {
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

	public static MethodHandle buildMultiShapeGuardSetterTypedObject(JSShape[] shapes, byte expectedBaseType) {
		int n = shapes.length;
		if (n == 1) {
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
		if (ChainedCallSite.CENSUS) {
			if (site.getPolyCount() < 64 && site.getInitialFallback() != null) {
				CENSUS_ADAPTIVE_UNDER64.increment();
			} else {
				CENSUS_ADAPTIVE_OVER64_MEGA.increment();
			}
		}
		return (site.getPolyCount() < 64 && site.getInitialFallback() != null)
		 ? site.getInitialFallback()
		 : (site.getMegamorphicTarget() != null ? site.getMegamorphicTarget() : site.getTarget());
	}
}
