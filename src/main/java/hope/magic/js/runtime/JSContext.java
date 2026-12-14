package hope.magic.js.runtime;

import hope.magic.js.ast.*;
import hope.magic.js.compiler.JSCompiler;
import hope.magic.js.module.*;
import hope.magic.js.module.JSModuleManager.RequireFunction;
import hope.magic.js.parser.*;
import hope.magic.runtime.Magic;

import java.lang.invoke.MutableCallSite;
import java.lang.invoke.SwitchPoint;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.stream.BaseStream;

public class JSContext {
	static {
		Magic.install();
	}

	public static final     int                                INITIAL_GLOBAL_SLOTS_CAPACITY = 64;
	private static final    ConcurrentHashMap<String, Integer> GLOBAL_SLOT_REGISTRY          = new ConcurrentHashMap<>();
	private static final    AtomicInteger                      NEXT_GLOBAL_SLOT              = new AtomicInteger(0);
	private static volatile String[]                           GLOBAL_SLOT_NAMES             = new String[INITIAL_GLOBAL_SLOTS_CAPACITY];

	public static int getGlobalSlot(String name) {
		return GLOBAL_SLOT_REGISTRY.computeIfAbsent(name, k -> {
			int slot = NEXT_GLOBAL_SLOT.getAndIncrement();
			recordGlobalSlotName(slot, k);
			return slot;
		});
	}

	private static synchronized void recordGlobalSlotName(int slot, String name) {
		if (slot >= GLOBAL_SLOT_NAMES.length) {
			GLOBAL_SLOT_NAMES = Arrays.copyOf(GLOBAL_SLOT_NAMES, Math.max(GLOBAL_SLOT_NAMES.length * 2, slot + 1));
		}
		GLOBAL_SLOT_NAMES[slot] = name;
	}

	public static String getGlobalSlotName(int slot) {
		String[] names = GLOBAL_SLOT_NAMES;
		return (slot >= 0 && slot < names.length) ? names[slot] : null;
	}

	private static final Object NULL_VALUE = new Object();

	public volatile Object[]      globalSlots            = new Object[INITIAL_GLOBAL_SLOTS_CAPACITY];
	private volatile SwitchPoint[] globalSlotSwitchPoints = new SwitchPoint[INITIAL_GLOBAL_SLOTS_CAPACITY];
	private volatile boolean[]     globalSlotMutable      = new boolean[INITIAL_GLOBAL_SLOTS_CAPACITY];
	// 架构优化说明：
	// 原 globals 采用 ConcurrentHashMap<String, Object> 作为实例字段，
	// 导致每个 JSContext 实例化时均需要分配包含并发分段/计数器单元的重型哈希表，增加了堆分配与 GC 压力。
	// 实际上，JS 执行的热点全局变量均由 globalSlots[] 密集数组直接索引（1 指令寻址），
	// 仅在首次冷加载或反射兜底时才会访问 globals。
	// 故将其替换为轻量 HashMap<String, Object>，写操作集中在 synchronized 的 set() 中，
	// 读操作通过 synchronized (globals) 块保证复合原子性与线程安全，大幅减少 Context 创建开销。
	private final   Map<String, Object> globals            = new HashMap<>();
	private final   Set<String>         negativeClassCache = new HashSet<>();
	private final   List<String>        importedPackages   = new CopyOnWriteArrayList<>();

	public static final class ScriptConstState {
		public volatile boolean                              valid;
		public volatile boolean                              invalidated;
		public volatile int                                  epoch;
		public          JSContext                            ownerCx;
		public final    int[]                                watchedSlots;
		private         List<WeakReference<ChainedCallSite>> sites;

		public ScriptConstState(int[] watchedSlots) {
			this.watchedSlots = watchedSlots;
		}

		public boolean isValidAtEpoch(int expectedEpoch) {
			return this.valid && !this.invalidated && this.epoch == expectedEpoch;
		}

		public int tryRegisterSite(ChainedCallSite site, JSContext cx) {
			if (site == null || !this.valid || this.invalidated) {
				return -1;
			}
			if (cx == null && multipleContextsCreated) {
				return -1;
			}
			synchronized (this) {
				if (!this.valid || this.invalidated) {
					return -1;
				}
				if (cx == null) {
					if (multipleContextsCreated || this.ownerCx == null) {
						return -1;
					}
				} else if (this.ownerCx != cx) {
					this.invalidated = true;
					this.valid = false;
					this.epoch++;
					return -1;
				}
				if (this.sites == null) {
					this.sites = new ArrayList<>(4);
				} else if (this.sites.size() > 16) {
					this.sites.removeIf(r -> r.get() == null);
				}
				for (WeakReference<ChainedCallSite> ref : this.sites) {
					if (ref.get() == site) return this.epoch;
				}
				this.sites.add(new WeakReference<>(site));
				return this.epoch;
			}
		}

		public void invalidate() {
			List<WeakReference<ChainedCallSite>> toReset;
			synchronized (this) {
				if (this.invalidated && !this.valid && this.sites == null) return;
				this.epoch++;
				this.invalidated = true;
				this.valid = false;
				toReset = this.sites;
				this.sites = null;
			}
			if (toReset != null && !toReset.isEmpty()) {
				List<MutableCallSite> toSync = new ArrayList<>(toReset.size());
				for (WeakReference<ChainedCallSite> ref : toReset) {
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
	}

	private static final AtomicInteger                         CONTEXT_COUNT           = new AtomicInteger(0);
	private static volatile boolean                            multipleContextsCreated = false;
	private static final List<WeakReference<ScriptConstState>> ACTIVE_CONST_STATES     = new ArrayList<>();

	private volatile boolean                                            hasWatchedScriptConsts    = false;
	private volatile boolean                                            hasDynamicAccessorOrProxy = false;
	private final    Map<Integer, List<WeakReference<ScriptConstState>>> watchedScriptConsts       = new HashMap<>();
	private final    List<WeakReference<ScriptConstState>>               allWatchedScriptConsts    = new ArrayList<>();

	public boolean hasWatchedScriptConsts() {
		return hasWatchedScriptConsts;
	}

	private static void registerGlobalActiveConstState(ScriptConstState state) {
		synchronized (ACTIVE_CONST_STATES) {
			if (ACTIVE_CONST_STATES.size() > 16) {
				ACTIVE_CONST_STATES.removeIf(r -> r.get() == null);
			}
			ACTIVE_CONST_STATES.add(new WeakReference<>(state));
		}
	}

	private static void invalidateAllActiveConstStatesGlobally() {
		List<ScriptConstState> snapshot = new ArrayList<>();
		synchronized (ACTIVE_CONST_STATES) {
			for (WeakReference<ScriptConstState> ref : ACTIVE_CONST_STATES) {
				ScriptConstState s = ref.get();
				if (s != null) snapshot.add(s);
			}
			ACTIVE_CONST_STATES.clear();
		}
		for (ScriptConstState s : snapshot) {
			s.invalidate();
		}
	}

	public static void onDynamicAccessorWithoutCurrentContext() {
		invalidateAllActiveConstStatesGlobally();
	}

	public void onScriptBegin(ScriptConstState state) {
		if (state == null || state.invalidated) return;
		boolean needInvalidate = false;
		synchronized (this) {
			if (state.ownerCx == null) {
				state.ownerCx = this;
			} else if (state.ownerCx != this) {
				needInvalidate = true;
			}
			state.valid = false;
		}
		if (needInvalidate) {
			state.invalidate();
		}
	}

	public void armScriptConstants(ScriptConstState state) {
		if (state == null || state.invalidated || hasDynamicAccessorOrProxy) {
			if (state != null) state.invalidate();
			return;
		}
		synchronized (this) {
			if (state.invalidated || state.ownerCx != this || hasDynamicAccessorOrProxy) {
				state.valid = false;
				return;
			}
			for (int slot : state.watchedSlots) {
				if (isSlotMutable(slot)) {
					state.invalidate();
					return;
				}
			}
			if (!hasWatchedScriptConsts) {
				hasWatchedScriptConsts = true;
			}
			WeakReference<ScriptConstState> ref = new WeakReference<>(state);
			allWatchedScriptConsts.add(ref);
			for (int slot : state.watchedSlots) {
				watchedScriptConsts.computeIfAbsent(slot, k -> new ArrayList<>(2)).add(ref);
			}
			state.valid = true;
		}
		registerGlobalActiveConstState(state);
	}

	public void onDynamicAccessorOrProxy() {
		List<ScriptConstState> toInvalidate = null;
		synchronized (this) {
			hasDynamicAccessorOrProxy = true;
			if (!allWatchedScriptConsts.isEmpty()) {
				toInvalidate = new ArrayList<>(allWatchedScriptConsts.size());
				for (WeakReference<ScriptConstState> ref : allWatchedScriptConsts) {
					ScriptConstState s = ref.get();
					if (s != null) toInvalidate.add(s);
				}
				allWatchedScriptConsts.clear();
				watchedScriptConsts.clear();
			}
		}
		if (toInvalidate != null) {
			for (ScriptConstState s : toInvalidate) {
				s.invalidate();
			}
		}
	}

	public synchronized void invalidateWatchedGlobalPropId(int propId) {
		String name = SymbolTable.name(propId);
		if (name != null) {
			int slot = getGlobalSlot(name);
			ensureGlobalSlotCapacity(slot);
			globalSlotMutable[slot] = true;
			invalidateSlotSwitchPoint(slot, true);
			invalidateWatchedSlot(slot);
		}
	}

	private void invalidateWatchedSlot(int slot) {
		if (!hasWatchedScriptConsts) return;
		List<ScriptConstState> toInvalidate = null;
		synchronized (this) {
			List<WeakReference<ScriptConstState>> refs = watchedScriptConsts.get(slot);
			if (refs == null || refs.isEmpty()) return;
			Iterator<WeakReference<ScriptConstState>> it = refs.iterator();
			while (it.hasNext()) {
				ScriptConstState s = it.next().get();
				if (s == null) {
					it.remove();
				} else if (s.valid) {
					if (toInvalidate == null) toInvalidate = new ArrayList<>(2);
					toInvalidate.add(s);
					it.remove();
				}
			}
			if (refs.isEmpty()) {
				watchedScriptConsts.remove(slot);
			}
		}
		if (toInvalidate != null) {
			for (ScriptConstState s : toInvalidate) {
				s.invalidate();
			}
		}
	}

	public void addImportedPackage(String packageName) {
		if (packageName != null && !packageName.isEmpty() && !importedPackages.contains(packageName)) {
			importedPackages.add(packageName);
			synchronized (globals) {
				negativeClassCache.clear();
			}
		}
	}

	public List<String> getImportedPackages() {
		return importedPackages;
	}

	public static class JSMathFunction extends JSCallableObject {
		private static final List<String> MATH_FN_PROPS = List.of("name", "length");
		private static final JSShape MATH_FN_SHAPE = JSShape.createStaticPrototypeShape(
		 MATH_FN_PROPS,
		 new byte[]{
			(byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
			(byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE)
		 }
		);
		public static final int OP_ABS    = 0;
		public static final int OP_SQRT   = 1;
		public static final int OP_FLOOR  = 2;
		public static final int OP_CEIL   = 3;
		public static final int OP_ROUND  = 4;
		public static final int OP_SIN    = 5;
		public static final int OP_COS    = 6;
		public static final int OP_TAN    = 7;
		public static final int OP_ASIN   = 8;
		public static final int OP_ACOS   = 9;
		public static final int OP_ATAN   = 10;
		public static final int OP_EXP    = 11;
		public static final int OP_LOG    = 12;
		public static final int OP_LOG10  = 13;
		public static final int OP_LOG2   = 14;
		public static final int OP_CBRT   = 15;
		public static final int OP_SIGN   = 16;
		public static final int OP_TRUNC  = 17;
		public static final int OP_RANDOM = 18;
		public static final int OP_MAX    = 19;
		public static final int OP_MIN    = 20;
		public static final int OP_POW    = 21;
		public static final int OP_ATAN2  = 22;
		public static final int OP_HYPOT  = 23;
		public static final int OP_IMUL   = 24;
		public static final int OP_CLZ32  = 25;
		public static final int OP_FROUND = 26;

		private static final double LN2 = 0.6931471805599453; // Math.log(2)

		private final int op;
		public JSMathFunction(int op, String name, int length) {
			super(MATH_FN_SHAPE, null);
			this.op = op;
			this.obj0 = name;
			this.prim1 = Double.doubleToRawLongBits((double) length);
			this.doubleFieldMask = (1L << 1);
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			return p != null ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) {
			return switch (op) {
				case OP_MAX -> {
					if (args.length == 0) yield Double.NEGATIVE_INFINITY;
					double max = Double.NEGATIVE_INFINITY;
					for (Object arg : args) {
						max = Math.max(max, JSOps.toDouble(arg));
					}
					yield max;
				}
				case OP_MIN -> {
					if (args.length == 0) yield Double.POSITIVE_INFINITY;
					double min = Double.POSITIVE_INFINITY;
					for (Object arg : args) {
						min = Math.min(min, JSOps.toDouble(arg));
					}
					yield min;
				}
				case OP_HYPOT -> {
					if (args.length == 0) yield 0.0;
					if (args.length == 1) yield Math.abs(JSOps.toDouble(args[0]));
					if (args.length == 2) yield Math.hypot(JSOps.toDouble(args[0]), JSOps.toDouble(args[1]));
					boolean hasNan = false;
					double max = 0.0;
					for (Object arg : args) {
						double d = Math.abs(JSOps.toDouble(arg));
						if (Double.isInfinite(d)) yield Double.POSITIVE_INFINITY;
						if (Double.isNaN(d)) hasNan = true;
						if (d > max) max = d;
					}
					if (hasNan) yield Double.NaN;
					if (max == 0.0) yield 0.0;
					double sum = 0.0;
					for (Object arg : args) {
						double d = JSOps.toDouble(arg) / max;
						sum += d * d;
					}
					yield Math.sqrt(sum) * max;
				}
				case OP_IMUL -> {
					int a = args.length > 0 ? JSOps.toInt(args[0]) : 0;
					int b = args.length > 1 ? JSOps.toInt(args[1]) : 0;
					yield (double) (a * b);
				}
				case OP_CLZ32 -> {
					int val = args.length > 0 ? JSOps.toInt(args[0]) : 0;
					yield (double) Integer.numberOfLeadingZeros(val);
				}
				case OP_FROUND -> {
					double val = args.length > 0 ? JSOps.toDouble(args[0]) : Double.NaN;
					yield (double) (float) val;
				}
				default -> {
					double a0 = args.length > 0 ? JSOps.toDouble(args[0]) : Double.NaN;
					double a1 = args.length > 1 ? JSOps.toDouble(args[1]) : Double.NaN;
					yield evalDouble(a0, a1);
				}
			};
		}

		@Override
		public Object call0(JSContext cx, Object thisObj) {
			return call0Double(cx, thisObj);
		}

		@Override
		public Object call1(JSContext cx, Object thisObj, Object a0) {
			return call1Double(cx, thisObj, JSOps.toDouble(a0));
		}

		@Override
		public Object call2(JSContext cx, Object thisObj, Object a0, Object a1) {
			return call2Double(cx, thisObj, JSOps.toDouble(a0), JSOps.toDouble(a1));
		}

		@Override
		public Object call3(JSContext cx, Object thisObj, Object a0, Object a1, Object a2) {
			return call3Double(cx, thisObj, JSOps.toDouble(a0), JSOps.toDouble(a1), JSOps.toDouble(a2));
		}

		@Override
		public Object call4(JSContext cx, Object thisObj, Object a0, Object a1, Object a2, Object a3) {
			return call4Double(cx, thisObj, JSOps.toDouble(a0), JSOps.toDouble(a1), JSOps.toDouble(a2), JSOps.toDouble(a3));
		}

		@Override
		public double callDouble(JSContext cx, Object thisObj, Object[] args) {
			return ((Number) call(cx, thisObj, args)).doubleValue();
		}

		@Override
		public double call0Double(JSContext cx, Object thisObj) {
			return switch (op) {
				case OP_RANDOM -> Math.random();
				case OP_MAX -> Double.NEGATIVE_INFINITY;
				case OP_MIN -> Double.POSITIVE_INFINITY;
				case OP_HYPOT, OP_IMUL -> 0.0;
				case OP_CLZ32 -> 32.0;
				default -> Double.NaN;
			};
		}

		@Override
		public double call1Double(JSContext cx, Object thisObj, double a0) {
			return switch (op) {
				case OP_MAX, OP_MIN -> a0;
				case OP_HYPOT -> Math.abs(a0);
				case OP_IMUL -> 0.0;
				case OP_CLZ32 -> (double) Integer.numberOfLeadingZeros(JSOps.toInt(a0));
				case OP_FROUND -> (double) (float) a0;
				default -> evalDouble(a0, Double.NaN);
			};
		}

		@Override
		public double call2Double(JSContext cx, Object thisObj, double a0, double a1) {
			return evalDouble(a0, a1);
		}

		@Override
		public double call3Double(JSContext cx, Object thisObj, double a0, double a1, double a2) {
			return switch (op) {
				case OP_MAX -> Math.max(Math.max(a0, a1), a2);
				case OP_MIN -> Math.min(Math.min(a0, a1), a2);
				case OP_HYPOT -> {
					if (Double.isInfinite(a0) || Double.isInfinite(a1) || Double.isInfinite(a2)) {
						yield Double.POSITIVE_INFINITY;
					}
					if (Double.isNaN(a0) || Double.isNaN(a1) || Double.isNaN(a2)) {
						yield Double.NaN;
					}
					double max = Math.max(Math.max(Math.abs(a0), Math.abs(a1)), Math.abs(a2));
					if (max == 0.0) yield 0.0;
					double s0 = a0 / max, s1 = a1 / max, s2 = a2 / max;
					yield Math.sqrt(s0 * s0 + s1 * s1 + s2 * s2) * max;
				}
				default -> evalDouble(a0, a1);
			};
		}

		@Override
		public double call4Double(JSContext cx, Object thisObj, double a0, double a1, double a2, double a3) {
			return switch (op) {
				case OP_MAX -> Math.max(Math.max(Math.max(a0, a1), a2), a3);
				case OP_MIN -> Math.min(Math.min(Math.min(a0, a1), a2), a3);
				case OP_HYPOT -> {
					if (Double.isInfinite(a0) || Double.isInfinite(a1) || Double.isInfinite(a2) || Double.isInfinite(a3)) {
						yield Double.POSITIVE_INFINITY;
					}
					if (Double.isNaN(a0) || Double.isNaN(a1) || Double.isNaN(a2) || Double.isNaN(a3)) {
						yield Double.NaN;
					}
					double max = Math.max(Math.max(Math.max(Math.abs(a0), Math.abs(a1)), Math.abs(a2)), Math.abs(a3));
					if (max == 0.0) yield 0.0;
					double s0 = a0 / max, s1 = a1 / max, s2 = a2 / max, s3 = a3 / max;
					yield Math.sqrt(s0 * s0 + s1 * s1 + s2 * s2 + s3 * s3) * max;
				}
				default -> evalDouble(a0, a1);
			};
		}

		private double evalDouble(double a0, double a1) {
			return switch (op) {
				case OP_ABS -> Math.abs(a0);
				case OP_SQRT -> Math.sqrt(a0);
				case OP_FLOOR -> Math.floor(a0);
				case OP_CEIL -> Math.ceil(a0);
				case OP_ROUND -> JSOps.mathRound(a0);
				case OP_SIN -> Math.sin(a0);
				case OP_COS -> Math.cos(a0);
				case OP_TAN -> Math.tan(a0);
				case OP_ASIN -> Math.asin(a0);
				case OP_ACOS -> Math.acos(a0);
				case OP_ATAN -> Math.atan(a0);
				case OP_EXP -> Math.exp(a0);
				case OP_LOG -> Math.log(a0);
				case OP_LOG10 -> Math.log10(a0);
				case OP_LOG2 -> Math.log(a0) / LN2;
				case OP_CBRT -> Math.cbrt(a0);
				case OP_SIGN -> Math.signum(a0);
				case OP_TRUNC -> a0 < 0 ? Math.ceil(a0) : Math.floor(a0);
				case OP_RANDOM -> Math.random();
				case OP_MAX -> Math.max(a0, a1);
				case OP_MIN -> Math.min(a0, a1);
				case OP_POW -> Math.pow(a0, a1);
				case OP_ATAN2 -> Math.atan2(a0, a1);
				case OP_HYPOT -> Math.hypot(a0, a1);
				case OP_IMUL -> (double) (JSOps.toInt(a0) * JSOps.toInt(a1));
				case OP_CLZ32 -> (double) Integer.numberOfLeadingZeros(JSOps.toInt(a0));
				case OP_FROUND -> (double) (float) a0;
				default -> Double.NaN;
			};
		}
	}

	public static class JSObjectIsFunction extends JSObject implements JSFunction {
		public static final JSObjectIsFunction INSTANCE = new JSObjectIsFunction();

		/**
		 * 构造/装配期间为 true：此时 getPrototype() 不得解析 currentFunctionPrototype()。
		 * 否则 LazyObject.&lt;clinit&gt; 装配 Object 构造器时会反向触发 LazyFunction.&lt;clinit&gt;，
		 * 与 LazyFunction.&lt;clinit&gt; → currentObjectPrototype() → LazyObject.&lt;clinit&gt; 形成
		 * 环状类初始化依赖，两个线程分别首次初始化时互等 class-init 锁 → 死锁。
		 */
		private boolean constructing = true;

		public JSObjectIsFunction() {
			super((JSObject) null);
			// 与 JSBuiltinMethod 一致：[[Prototype]] 解析用创建时 realm，而不是读取线程的 CURRENT，
			// 否则跨 realm 观察 Object.is 时会错误解析到观察者 realm 的 Function.prototype。
			realm = CURRENT.get();
			put("name", "is");
			put("length", 2);
			constructing = false;
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			if (p != null) return p;
			if (constructing) return null;  // 装配期不得解析 Function.prototype（避免 clinit 环）
			// 内置函数（Object.is）的 [[Prototype]] 必须是其所属 realm 的 Function.prototype，
			// 与 JSBuiltinMethod 等同类一致；realm==null 的静态默认走 currentFunctionPrototype()
			// （CURRENT==null 时中性静态默认、CURRENT!=null 时该 realm 的 prototype），
			// 既避免未 ensure 直接读 LazyFunction 静态字段，也与 JSBuiltinMethod 的 fallback 语义一致。
			return realm != null ? realm.getFunctionPrototype() : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) {
			Object a0 = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			Object a1 = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
			return JSOps.sameValue(a0, a1);
		}

		@Override
		public Object call0(JSContext cx, Object thisObj) {
			return Boolean.TRUE;
		}

		@Override
		public Object call1(JSContext cx, Object thisObj, Object a0) {
			return JSOps.sameValue(a0, JSUndefined.INSTANCE);
		}

		@Override
		public Object call2(JSContext cx, Object thisObj, Object a0, Object a1) {
			return JSOps.sameValue(a0, a1);
		}

		@Override
		public String toString() {
			return "function is() { [native code] }";
		}
	}

	public static class JSObjectConstructor extends JSObject implements JSFunction {
		/**
		 * createObjectConstructor 装配期间为 true：此时 getPrototype() 直接返回原始原型，不得解析
		 * currentFunctionPrototype()。否则 LazyObject.&lt;clinit&gt; 内装配 Object 构造器（put → getPrototype）
		 * 会反向触发 LazyFunction.&lt;clinit&gt;，与 LazyFunction.&lt;clinit&gt; → currentObjectPrototype() → LazyObject.&lt;clinit&gt;
		 * 构成环状 class-init 依赖，并发首次初始化会死锁。
		 */
		boolean constructing = true;

		public JSObjectConstructor(JSObject prototype) {
			super(prototype);
		}

		public JSObjectConstructor(JSShape shape, JSObject prototype) {
			super(shape, prototype);
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			if (constructing) return p;
			return (p != null && !p.isObjectPrototype()) ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) {
			if (args.length > 0 && args[0] != null && args[0] != JSUndefined.INSTANCE) {
				if (args[0] instanceof JSObject) {
					return args[0];
				}
				return args[0];
			}
			return new JSObject(currentObjectPrototype());
		}

		@Override
		public Object call0(JSContext cx, Object thisObj) {
			return new JSObject(currentObjectPrototype());
		}

		@Override
		public Object call1(JSContext cx, Object thisObj, Object a0) {
			if (a0 != null && a0 != JSUndefined.INSTANCE) {
				return a0;
			}
			return new JSObject(currentObjectPrototype());
		}

		@Override
		public String toString() {
			return "function Object() { [native code] }";
		}
	}

	public static class JSArrayConstructor extends JSObject implements JSFunction {
		public JSArrayConstructor(JSObject prototype) {
			super(prototype);
		}

		public JSArrayConstructor(JSShape shape, JSObject prototype) {
			super(shape, prototype);
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			return (p != null && !p.isObjectPrototype()) ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) {
			if (args.length == 1 && args[0] instanceof Number num) {
				return createSizedArray(num.doubleValue());
			}
			JSArray arr = new JSArray();
			for (Object arg : args) {
				arr.push(arg);
			}
			return arr;
		}

		@Override
		public Object call0(JSContext cx, Object thisObj) {
			return new JSArray();
		}

		@Override
		public Object call1(JSContext cx, Object thisObj, Object a0) {
			if (a0 instanceof Number num) {
				return createSizedArray(num.doubleValue());
			}
			JSArray arr = new JSArray();
			arr.push(a0);
			return arr;
		}

		@Override
		public Object call2(JSContext cx, Object thisObj, Object a0, Object a1) {
			JSArray arr = new JSArray();
			arr.push(a0);
			arr.push(a1);
			return arr;
		}

		private static JSArray createSizedArray(double len) {
			if (!Double.isFinite(len) || len < 0 || len > 4294967295L || len != Math.floor(len)) {
				throw new RuntimeException("RangeError: Invalid array length");
			}
			JSArray arr = new JSArray((int) Math.min(len, 65536));
			arr.setLength(len);
			return arr;
		}

		boolean speciesInitDone = false;

		private void invalidateOwnArraySpecies() {
			if (!speciesInitDone) return;
			JSContext owner = this.realm != null ? this.realm : JSContext.current();
			if (owner != null) {
				owner.invalidateArraySpeciesProtector();
			} else {
				BuiltinProtector.invalidateArraySpeciesProtector();
			}
		}

		@Override
		public void put(int propId, Object value) {
			if (propId == JSSymbol.SPECIES.getSymbolId()) {
				invalidateOwnArraySpecies();
			}
			super.put(propId, value);
		}

		@Override
		public void put(JSSymbol sym, Object value) {
			if (sym == JSSymbol.SPECIES) {
				invalidateOwnArraySpecies();
			}
			super.put(sym, value);
		}

		@Override
		public void delete(int propId) {
			if (propId == JSSymbol.SPECIES.getSymbolId()) {
				invalidateOwnArraySpecies();
			}
			super.delete(propId);
		}

		@Override
		public void delete(JSSymbol sym) {
			if (sym == JSSymbol.SPECIES) {
				invalidateOwnArraySpecies();
			}
			super.delete(sym);
		}

		@Override
		public void onStructuralOrPropertyChange() {
			super.onStructuralOrPropertyChange();
			// 当且仅当修改 Array 构造函数自身时，精确触发当前上下文的 species 失效
			invalidateOwnArraySpecies();
		}

		@Override
		public String toString() {
			return "function Array() { [native code] }";
		}
	}

	public static final int SLOT_NAN             = getGlobalSlot("NaN");
	public static final int SLOT_INFINITY        = getGlobalSlot("Infinity");
	public static final int SLOT_UNDEFINED       = getGlobalSlot("undefined");
	public static final int SLOT_JSOPS           = getGlobalSlot("JSOps");
	public static final int SLOT_PRINT           = getGlobalSlot("print");
	public static final int SLOT_CONSOLE         = getGlobalSlot("console");
	public static final int SLOT_MATH            = getGlobalSlot("Math");
	public static final int SLOT_IMPORT_CLASS    = getGlobalSlot("importClass");
	public static final int SLOT_IMPORT_PACKAGE  = getGlobalSlot("importPackage");
	public static final int SLOT_IMPORT_PACKAGES = getGlobalSlot("importPackages");
	public static final int SLOT_PACKAGES        = getGlobalSlot("Packages");
	public static final int SLOT_REGEXP          = getGlobalSlot("RegExp");
	public static final int SLOT_OBJECT          = getGlobalSlot("Object");
	public static final int SLOT_ARRAY           = getGlobalSlot("Array");
	public static final int SLOT_JAVA            = getGlobalSlot("Java");
	public static final int SLOT_JAVA_PKG        = getGlobalSlot("java");
	public static final int SLOT_JAVAX_PKG       = getGlobalSlot("javax");
	public static final int SLOT_ERROR           = getGlobalSlot("Error");
	public static final int SLOT_TYPE_ERROR      = getGlobalSlot("TypeError");
	public static final int SLOT_RANGE_ERROR     = getGlobalSlot("RangeError");
	public static final int SLOT_SYNTAX_ERROR    = getGlobalSlot("SyntaxError");
	public static final int SLOT_REFERENCE_ERROR = getGlobalSlot("ReferenceError");
	public static final int SLOT_URI_ERROR       = getGlobalSlot("URIError");
	public static final int SLOT_EVAL_ERROR      = getGlobalSlot("EvalError");
	public static final int SLOT_BOOLEAN         = getGlobalSlot("Boolean");
	public static final int SLOT_NUMBER          = getGlobalSlot("Number");
	public static final int SLOT_STRING          = getGlobalSlot("String");
	public static final int SLOT_FUNCTION        = getGlobalSlot("Function");
	public static final int SLOT_PROXY           = getGlobalSlot("Proxy");
	public static final int SLOT_REFLECT         = getGlobalSlot("Reflect");
	public static final int SLOT_DATE            = getGlobalSlot("Date");
	public static final int SLOT_PROMISE         = getGlobalSlot("Promise");
	public static final int SLOT_QUEUE_MICROTASK = getGlobalSlot("queueMicrotask");
	public static final int SLOT_GLOBAL_THIS     = getGlobalSlot("globalThis");
	public static final int SLOT_THIS            = getGlobalSlot("this");
	public static final int SLOT_WINDOW          = getGlobalSlot("window");
	public static final int SLOT_GLOBAL          = getGlobalSlot("global");
	public static final int SLOT_DOLLAR_262      = getGlobalSlot("$262");
	public static final int SLOT_SYMBOL          = getGlobalSlot("Symbol");
	public static final int SLOT_REQUIRE         = getGlobalSlot("require");
	public static final int SLOT_JSON            = getGlobalSlot("JSON");
	public static final int SLOT_PARSE_INT       = getGlobalSlot("parseInt");
	public static final int SLOT_PARSE_FLOAT     = getGlobalSlot("parseFloat");
	public static final int SLOT_IS_NAN          = getGlobalSlot("isNaN");
	public static final int SLOT_IS_FINITE       = getGlobalSlot("isFinite");
	public static final int SLOT_EVAL            = getGlobalSlot("eval");

	public static volatile Consumer<JSContext> realmCreatedListener;

	public static class JSBuiltinMethod extends JSCallableObject {
		private static final List<String> BUILTIN_METHOD_PROPS = List.of("name", "length");
		private static final JSShape      METHOD_SHAPE         = JSShape.createStaticPrototypeShape(
		 BUILTIN_METHOD_PROPS,
		 new byte[]{
			(byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
			(byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE)
		 }
		);

		// CreateBuiltinFunction 规范顺序 "length", "name"（Proxy revocation function 使用）
		private static final List<String> BUILTIN_METHOD_PROPS_LENGTH_FIRST = List.of("length", "name");
		private static final JSShape      METHOD_SHAPE_LENGTH_FIRST = JSShape.createStaticPrototypeShape(
		 BUILTIN_METHOD_PROPS_LENGTH_FIRST,
		 new byte[]{
			(byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
			(byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE)
		 }
		);

		private final JSFunction fn;

		public JSBuiltinMethod(String name, int length, JSFunction fn) {
			super(METHOD_SHAPE, null);
			this.realm = CURRENT.get();
			this.obj0 = name;
			this.prim1 = Double.doubleToRawLongBits((double) length);
			this.doubleFieldMask = (1L << 1);
			this.fn = fn;
		}

		/** length 先于 name 的内置函数（如 Proxy revocation function）。 */
		public JSBuiltinMethod(String name, int length, JSFunction fn, boolean lengthFirst) {
			super(lengthFirst ? METHOD_SHAPE_LENGTH_FIRST : METHOD_SHAPE, null);
			this.realm = CURRENT.get();
			if (lengthFirst) {
				this.obj1 = name;
				this.prim0 = Double.doubleToRawLongBits((double) length);
				this.doubleFieldMask = 1L;
			} else {
				this.obj0 = name;
				this.prim1 = Double.doubleToRawLongBits((double) length);
				this.doubleFieldMask = (1L << 1);
			}
			this.fn = fn;
		}

		public String getMethodName() {
			return obj0 instanceof String s ? s : "";
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			if (p != null) return p;
			return this.realm != null ? this.realm.getFunctionPrototype() : currentFunctionPrototype();
		}

		private static JSContext ensureCx(JSContext cx) {
			return cx != null ? cx : JSContext.current();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) throws Throwable {
			return fn.call(ensureCx(cx), thisObj, args);
		}

		@Override
		public Object call0(JSContext cx, Object thisObj) throws Throwable {
			return fn.call0(ensureCx(cx), thisObj);
		}

		@Override
		public Object call1(JSContext cx, Object thisObj, Object a0) throws Throwable {
			return fn.call1(ensureCx(cx), thisObj, a0);
		}

		@Override
		public Object call2(JSContext cx, Object thisObj, Object a0, Object a1) throws Throwable {
			return fn.call2(ensureCx(cx), thisObj, a0, a1);
		}

		@Override
		public Object call3(JSContext cx, Object thisObj, Object a0, Object a1, Object a2) throws Throwable {
			return fn.call3(ensureCx(cx), thisObj, a0, a1, a2);
		}

		@Override
		public Object call4(JSContext cx, Object thisObj, Object a0, Object a1, Object a2, Object a3) throws Throwable {
			return fn.call4(ensureCx(cx), thisObj, a0, a1, a2, a3);
		}

		@Override
		public double call0Double(JSContext cx, Object thisObj) throws Throwable {
			return fn.call0Double(ensureCx(cx), thisObj);
		}

		@Override
		public double call1Double(JSContext cx, Object thisObj, double a0) throws Throwable {
			return fn.call1Double(ensureCx(cx), thisObj, a0);
		}

		@Override
		public double call2Double(JSContext cx, Object thisObj, double a0, double a1) throws Throwable {
			return fn.call2Double(ensureCx(cx), thisObj, a0, a1);
		}

		@Override
		public double call3Double(JSContext cx, Object thisObj, double a0, double a1, double a2) throws Throwable {
			return fn.call3Double(ensureCx(cx), thisObj, a0, a1, a2);
		}

		@Override
		public double call4Double(JSContext cx, Object thisObj, double a0, double a1, double a2, double a3)
		 throws Throwable {
			return fn.call4Double(ensureCx(cx), thisObj, a0, a1, a2, a3);
		}

		@Override
		public String toString() {
			return "function " + obj0 + "() { [native code] }";
		}
	}

	public static JSBuiltinMethod makeMethod(String name, int length, JSFunction fn) {
		return new JSBuiltinMethod(name, length, fn);
	}

	/** 在 JSObject 上定义内置静态属性：{ writable:true, enumerable:false, configurable:true }。 */
	public static void defineBuiltinStatic(JSObject obj, String key, Object value) {
		obj.put(key, value);
		int off = obj.shape.getOffset(SymbolTable.id(key));
		if (off < 0) return;
		byte t = obj.shape.getSlotType(off);
		byte base = (value instanceof Number) ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
		obj.setShape(obj.shape.updatePropertyType(off, (byte) ((t & ~JSShape.TYPE_MASK) | base | JSShape.FLAG_NOT_ENUMERABLE)));
	}

	public static class BoundFunction extends JSCallableObject {
		private final JSFunction target;
		private final Object     boundThis;
		private final Object[]   boundArgs;

		public BoundFunction(JSFunction target, Object boundThis, Object[] boundArgs, JSObject prototype) {
			super(prototype);
			this.target = target;
			this.boundThis = boundThis;
			this.boundArgs = boundArgs;
			put("name", "bound ");
			put("length", 0);
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			return p != null ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) throws Throwable {
			Object[] fullArgs = new Object[boundArgs.length + args.length];
			System.arraycopy(boundArgs, 0, fullArgs, 0, boundArgs.length);
			System.arraycopy(args, 0, fullArgs, boundArgs.length, args.length);
			return target.call(cx, boundThis, fullArgs);
		}

		@Override
		public String toString() {
			return "function () { [native code] }";
		}
	}

	public static class JSArguments extends JSObject {
		public JSArguments(JSFunction callee, Object[] args) {
			super(currentObjectPrototype());
			int len = (args != null) ? args.length : 0;
			put("length", (double) len);
			if (callee != null) {
				put("callee", callee);
			}
			if (args != null) {
				for (int i = 0; i < len; i++) {
					Object v = args[i];
					put(String.valueOf(i), v != null ? v : JSUndefined.INSTANCE);
				}
			}
			put(JSSymbol.ITERATOR, JSContext.currentArrayValuesFn());
		}
	}

	public static class JSBuiltinConstructor extends JSObject implements JSFunction {
		// ES 内置构造器自身的 name / length / prototype 属性描述符：
		// name/length = { writable:false, enumerable:false, configurable:true }
		// prototype   = { writable:false, enumerable:false, configurable:false }
		private static final List<String> BUILTIN_CTOR_PROPS = List.of("name", "length", "prototype");
		// 初始 shape 必须可写，构造器内部先写入值，再批量收紧描述符（put() 会静默忽略只读写入）。
		private static final JSShape BUILTIN_CTOR_SHAPE = JSShape.createStaticPrototypeShape(BUILTIN_CTOR_PROPS);
		private static final byte BUILTIN_NAME_TYPE =
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE);
		private static final byte BUILTIN_LENGTH_TYPE =
		 (byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE);
		private static final byte BUILTIN_PROTO_TYPE =
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE | JSShape.FLAG_NOT_CONFIGURABLE);

		private final JSFunction fn;

		public JSBuiltinConstructor(String name, int length, JSObject prototype, JSFunction fn) {
			super(BUILTIN_CTOR_SHAPE, currentFunctionPrototype());
			put("name", name);
			put("length", length);
			put("prototype", prototype);
			setShape(shape.updatePropertyType(shape.getOffset(SymbolTable.id("name")), BUILTIN_NAME_TYPE));
			setShape(shape.updatePropertyType(shape.getOffset(SymbolTable.id("length")), BUILTIN_LENGTH_TYPE));
			setShape(shape.updatePropertyType(shape.getOffset(SymbolTable.id("prototype")), BUILTIN_PROTO_TYPE));
			if (prototype != null) {
				prototype.put("constructor", this);
			}
			this.fn = fn;
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			return (p != null && !p.isObjectPrototype()) ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) throws Throwable {
			return fn.call(cx, thisObj, args);
		}

		@Override
		public String toString() {
			return "function " + get("name") + "() { [native code] }";
		}
	}

	static class LazyMisc {
		static final JSFunction PRINT = (cx, thisObj, args) -> {
			StringBuilder sb = new StringBuilder();
			for (int i = 0; i < args.length; i++) {
				if (i > 0) sb.append(" ");
				sb.append(JSOps.toStr(args[i]));
			}
			System.out.println(sb);
			return JSUndefined.INSTANCE;
		};

		static final JSFunction IMPORT_CLASS = (cx, thisObj, args) -> {
			if (args.length > 0) {
				if (args[0] instanceof Class<?>) {
					Class<?> c = (Class<?>) args[0];
					cx.set(c.getSimpleName(), c);
				} else if (args[0] instanceof String) {
					try {
						Class<?> c = Class.forName((String) args[0]);
						cx.set(c.getSimpleName(), c);
					} catch (ClassNotFoundException e) {
						throw new RuntimeException(e);
					}
				}
			}
			return JSUndefined.INSTANCE;
		};

		static final JSFunction IMPORT_PACKAGE = (cx, thisObj, args) -> {
			for (Object arg : args) {
				if (arg instanceof PackageObject po) {
					String p = po.getPrefix();
					if (p != null && !p.isEmpty()) {
						cx.addImportedPackage(p);
					}
				} else if (arg instanceof String s) {
					if (!s.isEmpty()) {
						cx.addImportedPackage(s);
					}
				} else if (arg instanceof Class<?> c) {
					cx.set(c.getSimpleName(), c);
				}
			}
			return JSUndefined.INSTANCE;
		};

		public static class PackageObject extends JSObject {
			private final String prefix;

			public PackageObject(String prefix) {
				this.prefix = prefix;
			}

			public String getPrefix() {
				return prefix;
			}

			@Override
			public Object get(String name) {
				String fullName = (prefix == null || prefix.isEmpty()) ? name : prefix + "." + name;
				try {
					return Class.forName(fullName);
				} catch (ClassNotFoundException e) {
					Object existing = super.get(name);
					if (existing != JSUndefined.INSTANCE) return existing;
					return new PackageObject(fullName);
				}
			}

			@Override
			public String toString() {
				return "[JavaPackage " + (prefix == null || prefix.isEmpty() ? "<root>" : prefix) + "]";
			}
		}

		static final JSObject PACKAGES  = new PackageObject("");
		static final JSObject JAVA_PKG  = new PackageObject("java");
		static final JSObject JAVAX_PKG = new PackageObject("javax");
		static final JSObject JAVA      = createJavaObject();

		static JSObject createJavaObject() {
			JSObject javaObj = new JSObject();
			javaObj.put("type", makeMethod("type", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || args[0] == null) {
					throw new IllegalArgumentException("Java.type() requires a class name");
				}
				String className = JSOps.toStr(args[0]);
				return resolveJavaType(className);
			}));

			javaObj.put("from", makeMethod("from", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
					return JSUndefined.INSTANCE;
				}
				Object arg = args[0];
				if (arg instanceof JSObject) return arg;
				if (arg.getClass().isArray()) {
					int     len   = Array.getLength(arg);
					JSArray jsArr = new JSArray(len);
					for (int i = 0; i < len; i++) {
						jsArr.push(Array.get(arg, i));
					}
					return jsArr;
				}
				if (arg instanceof Iterable<?> iterable) {
					JSArray jsArr = new JSArray();
					for (Object item : iterable) {
						jsArr.push(item);
					}
					return jsArr;
				}
				if (arg instanceof Map<?, ?> map) {
					JSObject obj = new JSObject();
					for (Map.Entry<?, ?> entry : map.entrySet()) {
						obj.put(String.valueOf(entry.getKey()), entry.getValue());
					}
					return obj;
				}
				if (arg instanceof Map.Entry<?, ?> entry) {
					JSArray jsArr = new JSArray(2);
					jsArr.push(entry.getKey());
					jsArr.push(entry.getValue());
					return jsArr;
				}
				if (arg instanceof BaseStream<?, ?> stream) {
					JSArray jsArr = new JSArray();
					var     it    = stream.iterator();
					while (it.hasNext()) {
						jsArr.push(it.next());
					}
					return jsArr;
				}
				if (arg instanceof Enumeration<?> en) {
					JSArray jsArr = new JSArray();
					while (en.hasMoreElements()) {
						jsArr.push(en.nextElement());
					}
					return jsArr;
				}
				return arg;
			}));

			javaObj.put("to", makeMethod("to", 2, (cx, thisObj, args) -> {
				if (args.length == 0) return JSUndefined.INSTANCE;
				Object   jsVal       = args[0];
				Class<?> targetClass = Object[].class;
				if (args.length > 1 && args[1] != null) {
					if (args[1] instanceof Class<?> c) {
						targetClass = c;
					} else if (args[1] instanceof String s) {
						targetClass = resolveJavaType(s);
					}
				}
				if (!targetClass.isArray()) {
					targetClass = Array.newInstance(targetClass, 0).getClass();
				}
				Class<?> comp = targetClass.getComponentType();
				if (jsVal instanceof JSArray jsArr) {
					int    len = (int) jsArr.length();
					Object arr = Array.newInstance(comp, len);
					for (int i = 0; i < len; i++) {
						Array.set(arr, i, JSOps.castValue(jsArr.getElement(i), comp));
					}
					return arr;
				}
				if (jsVal instanceof Collection<?> col) {
					int    len = col.size();
					Object arr = Array.newInstance(comp, len);
					int    idx = 0;
					for (Object item : col) {
						Array.set(arr, idx++, JSOps.castValue(item, comp));
					}
					return arr;
				}
				Object arr = Array.newInstance(comp, 1);
				Array.set(arr, 0, JSOps.castValue(jsVal, comp));
				return arr;
			}));

			javaObj.put("extend", makeMethod("extend", 2, (cx, thisObj, args) -> {
				if (args.length == 0 || !(args[0] instanceof Class<?> targetClass)) {
					throw new IllegalArgumentException("Java.extend() requires a Java Class as the first argument");
				}
				Map<String, JSFunction> methods = new LinkedHashMap<>();
				if (args.length > 1 && args[1] instanceof JSObject overrides) {
					for (String key : overrides.keys()) {
						Object val = overrides.get(key);
						if (val instanceof JSFunction fn) {
							methods.put(key, fn);
						}
					}
				}
				return JavaClassExtender.createClassConstructor(cx, targetClass, methods, null);
			}));

			return javaObj;
		}

		public static Class<?> resolveJavaType(String typeName) {
			if (typeName == null || typeName.isEmpty()) {
				throw new IllegalArgumentException("Java.type() requires a non-empty class name");
			}
			typeName = typeName.trim();
			// 1. 基础数据类型映射
			switch (typeName) {
				case "int":
					return int.class;
				case "boolean":
					return boolean.class;
				case "byte":
					return byte.class;
				case "char":
					return char.class;
				case "short":
					return short.class;
				case "long":
					return long.class;
				case "float":
					return float.class;
				case "double":
					return double.class;
				case "void":
					return void.class;
			}

			// 2. 数组类型判断 (e.g. "int[]", "java.lang.String[][]")
			if (typeName.endsWith("[]")) {
				int    dims     = 0;
				String baseName = typeName;
				while (baseName.endsWith("[]")) {
					dims++;
					baseName = baseName.substring(0, baseName.length() - 2).trim();
				}
				Class<?> elemClass = resolveJavaType(baseName);
				return Array.newInstance(elemClass, new int[dims]).getClass();
			}

			// 3. 类名查找 (支持上下文 ClassLoader 与内部类 Outer.Inner -> Outer$Inner 降级)
			ClassLoader cl = Thread.currentThread().getContextClassLoader();
			if (cl == null) cl = JSContext.class.getClassLoader();

			try {
				return Class.forName(typeName, false, cl);
			} catch (ClassNotFoundException ignored) {
			}

			// 内部类降级尝试: 从最后一个点依次尝试替换为 $
			int dotIndex = typeName.lastIndexOf('.');
			while (dotIndex > 0) {
				String innerName = typeName.substring(0, dotIndex) + "$" + typeName.substring(dotIndex + 1);
				try {
					return Class.forName(innerName, false, cl);
				} catch (ClassNotFoundException ignored) {
					dotIndex = typeName.lastIndexOf('.', dotIndex - 1);
				}
			}

			throw new RuntimeException("ClassNotFoundException: " + typeName, new ClassNotFoundException(typeName));
		}

		static final JSFunction REGEXP = (cx, thisObj, args) -> {
			if (args.length == 0) return new JSRegExp("", "");
			if (args[0] instanceof JSRegExp oldReg) {
				String flags = args.length > 1 && args[1] != null && args[1] != JSUndefined.INSTANCE ? JSOps.toStr(args[1]) : oldReg.getFlags();
				return new JSRegExp(oldReg.getPattern(), flags);
			}
			// ES 22.2.3.1: pattern 为 undefined 时用空模式（而非字符串 "undefined"）
			String pat   = (args[0] == JSUndefined.INSTANCE) ? "" : JSOps.toStr(args[0]);
			String flags = args.length > 1 && args[1] != null && args[1] != JSUndefined.INSTANCE ? JSOps.toStr(args[1]) : "";
			return new JSRegExp(pat, flags);
		};

		static final JSBuiltinMethod PARSE_INT = makeMethod("parseInt", 2, (cx, thisObj, args) -> {
			Object s = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			Object r = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
			return JSOps.parseInt(s, r);
		});

		static final JSBuiltinMethod PARSE_FLOAT = makeMethod("parseFloat", 1, (cx, thisObj, args) -> {
			Object s = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			return JSOps.parseFloat(s);
		});

		static final JSBuiltinMethod IS_NAN = makeMethod("isNaN", 1, (cx, thisObj, args) -> {
			Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			return JSOps.isNaN(v);
		});

		static final JSBuiltinMethod IS_FINITE = makeMethod("isFinite", 1, (cx, thisObj, args) -> {
			Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
			return JSOps.isFinite(v);
		});

		static final JSBuiltinMethod EVAL = makeMethod("eval", 1, (cx, thisObj, args) -> {
			if (args.length == 0) return JSUndefined.INSTANCE;
			Object arg = args[0];
			if (!(arg instanceof String s)) {
				return arg;
			}
			return (cx != null ? cx : JSContext.current()).eval(s);
		});

		static JSBuiltinMethod createPrint() { return makeMethod("print", 1, PRINT); }
		static JSBuiltinMethod createImportClass() { return makeMethod("importClass", 1, IMPORT_CLASS); }
		static JSBuiltinMethod createImportPackage() { return makeMethod("importPackage", 1, IMPORT_PACKAGE); }
		static JSObject createRegExp(JSObject regExpProto) {
			JSBuiltinConstructor ctor = new JSBuiltinConstructor("RegExp", 2, regExpProto, REGEXP);
			regExpProto.put("constructor", ctor);
			installLegacyRegExpAccessors(ctor);
			return ctor;
		}

		/** Annex B B.2.4: RegExp.input/$_、lastMatch/$&、lastParen/$+、leftContext/$`、rightContext/$'、$1-$9 */
		private static void installLegacyRegExpAccessors(JSObject ctor) {
			installLegacyAccessor(ctor, "input", true, (cx, thisObj, args) -> legacyState(cx).legacyRegExpInput);
			installLegacyAccessor(ctor, "$_", true, (cx, thisObj, args) -> legacyState(cx).legacyRegExpInput);
			installLegacyAccessor(ctor, "lastMatch", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLastMatch);
			installLegacyAccessor(ctor, "$&", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLastMatch);
			installLegacyAccessor(ctor, "lastParen", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLastParen);
			installLegacyAccessor(ctor, "$+", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLastParen);
			installLegacyAccessor(ctor, "leftContext", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLeftContext);
			installLegacyAccessor(ctor, "$`", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpLeftContext);
			installLegacyAccessor(ctor, "rightContext", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpRightContext);
			installLegacyAccessor(ctor, "$'", false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpRightContext);
			for (int i = 1; i <= 9; i++) {
				final int index = i;
				installLegacyAccessor(ctor, "$" + i, false, (cx, thisObj, args) -> legacyState(cx).legacyRegExpParens[index]);
			}
		}

		private static JSContext legacyState(JSContext cx) {
			JSContext effective = cx != null ? cx : JSContext.current();
			return effective != null ? effective : new JSContext();
		}

		private static void installLegacyAccessor(JSObject ctor, String name, boolean writable,
		 JSFunction getter) {
			// 描述符对象必须无原型，避免被 Object.prototype 上的同名属性污染（ToPropertyDescriptor 的 HasProperty 沿原型链）
			JSObject desc = new JSObject((JSObject) null);
			desc.put("get", makeMethod("get " + name, 0, (cx, thisObj, args) -> {
				if (thisObj != ctor) {
					throw makeTypeError("RegExp." + name + " getter called on incompatible receiver");
				}
				return getter.call(cx, thisObj, args);
			}));
			desc.put("enumerable", Boolean.FALSE);
			desc.put("configurable", Boolean.TRUE);
			if (writable) {
				desc.put("set", makeMethod("set " + name, 1, (cx, thisObj, args) -> {
					if (thisObj != ctor) {
						throw makeTypeError("RegExp." + name + " setter called on incompatible receiver");
					}
					legacyState(cx).legacyRegExpInput =
					 args.length > 0 && args[0] != JSUndefined.INSTANCE ? JSOps.toStr(args[0]) : "undefined";
					return JSUndefined.INSTANCE;
				}));
			}
			LazyObject.definePropertyCore(null, ctor, name, desc);
		}
		static JSBuiltinMethod createParseInt() {
			return makeMethod("parseInt", 2, (cx, thisObj, args) -> {
				Object s = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object r = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				return JSOps.parseInt(s, r);
			});
		}
		static JSBuiltinMethod createParseFloat() {
			return makeMethod("parseFloat", 1, (cx, thisObj, args) -> {
				Object s = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.parseFloat(s);
			});
		}
		static JSBuiltinMethod createIsNaN() {
			return makeMethod("isNaN", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.isNaN(v);
			});
		}
		static JSBuiltinMethod createIsFinite() {
			return makeMethod("isFinite", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.isFinite(v);
			});
		}
		static JSBuiltinMethod createEval() {
			return makeMethod("eval", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return JSUndefined.INSTANCE;
				Object arg = args[0];
				if (!(arg instanceof String s)) {
					return arg;
				}
				return (cx != null ? cx : JSContext.current()).eval(s);
			});
		}
	}

	static class LazyConsole {
		private static final JSShape CONSOLE_SHAPE = JSShape.createStaticPrototypeShape(List.of("log"));
		static final JSObject CONSOLE = createConsole(LazyMisc.PRINT, null);
		static JSObject createConsole(JSFunction printFn, JSObject objectProto) {
			JSObject c = new JSObject(CONSOLE_SHAPE, objectProto);
			c.put("log", printFn);
			return c;
		}
	}

	static class LazyMath {
		private static final List<String> MATH_PROPS = List.of(
		 "PI", "E", "abs", "sqrt", "floor", "ceil", "round",
		 "sin", "cos", "tan", "asin", "acos", "atan", "exp",
		 "log", "log10", "log2", "cbrt", "sign", "trunc",
		 "random", "max", "min", "pow", "atan2", "hypot",
		 "imul", "clz32", "fround"
		);
		private static final JSShape      MATH_SHAPE = JSShape.createStaticPrototypeShape(MATH_PROPS);
		static final         JSObject     MATH       = createMath();

		static JSObject createMath() {
			JSObject math = new JSObject(MATH_SHAPE, null);
			math.put("PI", Math.PI);
			math.put("E", Math.E);
			math.put("abs", new JSMathFunction(JSMathFunction.OP_ABS, "abs", 1));
			math.put("sqrt", new JSMathFunction(JSMathFunction.OP_SQRT, "sqrt", 1));
			math.put("floor", new JSMathFunction(JSMathFunction.OP_FLOOR, "floor", 1));
			math.put("ceil", new JSMathFunction(JSMathFunction.OP_CEIL, "ceil", 1));
			math.put("round", new JSMathFunction(JSMathFunction.OP_ROUND, "round", 1));
			math.put("sin", new JSMathFunction(JSMathFunction.OP_SIN, "sin", 1));
			math.put("cos", new JSMathFunction(JSMathFunction.OP_COS, "cos", 1));
			math.put("tan", new JSMathFunction(JSMathFunction.OP_TAN, "tan", 1));
			math.put("asin", new JSMathFunction(JSMathFunction.OP_ASIN, "asin", 1));
			math.put("acos", new JSMathFunction(JSMathFunction.OP_ACOS, "acos", 1));
			math.put("atan", new JSMathFunction(JSMathFunction.OP_ATAN, "atan", 1));
			math.put("exp", new JSMathFunction(JSMathFunction.OP_EXP, "exp", 1));
			math.put("log", new JSMathFunction(JSMathFunction.OP_LOG, "log", 1));
			math.put("log10", new JSMathFunction(JSMathFunction.OP_LOG10, "log10", 1));
			math.put("log2", new JSMathFunction(JSMathFunction.OP_LOG2, "log2", 1));
			math.put("cbrt", new JSMathFunction(JSMathFunction.OP_CBRT, "cbrt", 1));
			math.put("sign", new JSMathFunction(JSMathFunction.OP_SIGN, "sign", 1));
			math.put("trunc", new JSMathFunction(JSMathFunction.OP_TRUNC, "trunc", 1));
			math.put("random", new JSMathFunction(JSMathFunction.OP_RANDOM, "random", 0));
			math.put("max", new JSMathFunction(JSMathFunction.OP_MAX, "max", 2));
			math.put("min", new JSMathFunction(JSMathFunction.OP_MIN, "min", 2));
			math.put("pow", new JSMathFunction(JSMathFunction.OP_POW, "pow", 2));
			math.put("atan2", new JSMathFunction(JSMathFunction.OP_ATAN2, "atan2", 2));
			math.put("hypot", new JSMathFunction(JSMathFunction.OP_HYPOT, "hypot", 2));
			math.put("imul", new JSMathFunction(JSMathFunction.OP_IMUL, "imul", 2));
			math.put("expm1", makeMethod("expm1", 1, (cx, thisObj, args) ->
			 Math.expm1(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE))));
			math.put("log1p", makeMethod("log1p", 1, (cx, thisObj, args) ->
			 Math.log1p(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE))));
			math.put("sinh", makeMethod("sinh", 1, (cx, thisObj, args) ->
			 Math.sinh(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE))));
			math.put("cosh", makeMethod("cosh", 1, (cx, thisObj, args) ->
			 Math.cosh(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE))));
			math.put("tanh", makeMethod("tanh", 1, (cx, thisObj, args) ->
			 Math.tanh(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE))));
			math.put("asinh", makeMethod("asinh", 1, (cx, thisObj, args) ->
			 Math.log(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE)
			  + Math.sqrt(Math.pow(JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE), 2) + 1))));
			math.put("acosh", makeMethod("acosh", 1, (cx, thisObj, args) -> {
				double x = JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				return Math.log(x + Math.sqrt(x * x - 1));
			}));
			math.put("atanh", makeMethod("atanh", 1, (cx, thisObj, args) -> {
				double x = JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				return 0.5 * Math.log((1 + x) / (1 - x));
			}));
			math.put("sumPrecise", makeMethod("sumPrecise", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
					throw makeTypeError("Math.sumPrecise requires an iterable argument");
				}
				Iterator<?> it = JSOps.toIterator(cx != null ? cx : JSContext.current(), args[0]);
				java.math.BigDecimal sum = java.math.BigDecimal.ZERO;
				boolean sawNaN = false, sawPosInf = false, sawNegInf = false;
				while (it.hasNext()) {
					double d = JSOps.toDouble(it.next());
					if (Double.isNaN(d)) { sawNaN = true; continue; }
					if (d == Double.POSITIVE_INFINITY) { sawPosInf = true; continue; }
					if (d == Double.NEGATIVE_INFINITY) { sawNegInf = true; continue; }
					if (sawNaN || sawPosInf || sawNegInf) continue;
					sum = sum.add(new java.math.BigDecimal(d));
				}
				if (sawNaN || (sawPosInf && sawNegInf)) return Double.NaN;
				if (sawPosInf) return Double.POSITIVE_INFINITY;
				if (sawNegInf) return Double.NEGATIVE_INFINITY;
				return sum.doubleValue();
			}));
			math.put("clz32", new JSMathFunction(JSMathFunction.OP_CLZ32, "clz32", 1));
			math.put("fround", new JSMathFunction(JSMathFunction.OP_FROUND, "fround", 1));
			math.setProtectedMathObject(true);
			return math;
		}
	}

	static class LazyObject {
		private static final List<String> OBJECT_PROTO_PROPS = List.of(
		 "hasOwnProperty", "toString", "valueOf", "constructor", "propertyIsEnumerable", "isPrototypeOf",
		 "__lookupGetter__", "__lookupSetter__"
		);
		private static final List<String> OBJECT_CTOR_PROPS  = List.of(
		 "name", "length", "prototype", "is", "getPrototypeOf", "setPrototypeOf", "create", "getOwnPropertyNames",
		 "defineProperty", "defineProperties", "getOwnPropertyDescriptor", "getOwnPropertyDescriptors", "keys",
		 "preventExtensions", "isExtensible", "seal", "freeze", "isSealed", "isFrozen",
		 "hasOwn", "assign", "entries", "values", "fromEntries"
		);

		private static final JSShape OBJECT_PROTO_SHAPE = JSShape.createStaticPrototypeShape(OBJECT_PROTO_PROPS);
		private static final JSShape OBJECT_CTOR_SHAPE  = JSShape.createStaticPrototypeShape(OBJECT_CTOR_PROPS);

		static final JSObject            OBJECT_PROTOTYPE = createObjectPrototype();
		static final JSObjectConstructor OBJECT           = createObjectConstructor(OBJECT_PROTOTYPE, null);

		static JSObject createObjectPrototype() {
			// 原型链顶端：Object.prototype 原型严格为 null，共享不可变终态 Shape
			JSObject proto = new JSObject(OBJECT_PROTO_SHAPE, null);
			proto.setIsObjectPrototype(true);
			proto.put("hasOwnProperty", makeMethod("hasOwnProperty", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return Boolean.FALSE;
				String key = JSOps.toPropertyKey(args[0]);
				if (thisObj instanceof JSObject jsObj) {
					return jsObj.hasOwnProperty(key);
				}
				return Boolean.FALSE;
			}));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
					return "[object Undefined]";
				}

				// 2. Built-in tag checks:
				String tag;
				if (thisObj instanceof JSArray) {
					tag = "Array";
				} else if (thisObj instanceof JSFunction) {
					tag = "Function";
				} else if (thisObj instanceof JSDate) { // adjust to your class names
					tag = "Date";
				} else if (thisObj instanceof JSRegExp) {
					tag = "RegExp";
				} else if (thisObj instanceof JSSymbol) {
					tag = "Symbol";
				} else {
					tag = "Object";
				}

				return "[object " + tag + "]";
			}));
			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> thisObj));
			proto.put("propertyIsEnumerable", makeMethod("propertyIsEnumerable", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || !(thisObj instanceof JSObject jsObj)) return Boolean.FALSE;
				String key = JSOps.toPropertyKey(args[0]);
				if (thisObj instanceof JSGlobalThis globalThis) {
					if (globalThis.deletedGlobals.contains(key)) return Boolean.FALSE;
					int symId = SymbolTable.lookupId(key);
					if (symId != SymbolTable.NO_SYMBOL) {
						int offset = jsObj.shape.getOffset(symId);
						if (offset >= 0 && (jsObj.isDoubleSlot(offset) || jsObj.getRawObjectSlot(offset) != JSObject.NOT_FOUND)) {
							return jsObj.shape.isEnumerable(offset) ? Boolean.TRUE : Boolean.FALSE;
						}
					}
					if (globalThis.isBuiltinGlobal(key)) return Boolean.FALSE;
					return globalThis.hasOwnProperty(key) ? Boolean.TRUE : Boolean.FALSE;
				}
				int symId = SymbolTable.lookupId(key);
				if (symId == SymbolTable.NO_SYMBOL) return Boolean.FALSE;
				int offset = jsObj.shape.getOffset(symId);
				if (offset < 0 || (!jsObj.isDoubleSlot(offset) && jsObj.getRawObjectSlot(offset) == JSObject.NOT_FOUND)) {
					return Boolean.FALSE;
				}
				return jsObj.shape.isEnumerable(offset) ? Boolean.TRUE : Boolean.FALSE;
			}));
			proto.put("isPrototypeOf", makeMethod("isPrototypeOf", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || !(args[0] instanceof JSObject target)) return Boolean.FALSE;
				if (!(thisObj instanceof JSObject protoObj)) return Boolean.FALSE;
				JSObject p = target.getPrototype();
				while (p != null) {
					if (p == protoObj) return Boolean.TRUE;
					p = p.getPrototype();
				}
				return Boolean.FALSE;
			}));
			proto.defineAccessor("__proto__",
			 makeMethod("get __proto__", 0, (cx, thisObj, args) -> {
				if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
					throw makeTypeError("Cannot convert undefined or null to object");
				}
				if (thisObj instanceof JSObject jsObj) {
					return jsObj.getPrototype();
				}
				JSContext eff = cx != null ? cx : JSContext.current();
				if (thisObj instanceof String) return eff != null ? eff.getStringPrototype() : LazyPrimitiveConstructors.STRING_PROTOTYPE;
				if (thisObj instanceof Number) return eff != null ? eff.getNumberPrototype() : LazyPrimitiveConstructors.NUMBER_PROTOTYPE;
				if (thisObj instanceof Boolean) return eff != null ? eff.getBooleanPrototype() : LazyPrimitiveConstructors.BOOLEAN_PROTOTYPE;
				if (thisObj instanceof JSSymbol) return eff != null ? eff.getSymbolPrototype() : LazySymbol.SYMBOL_PROTOTYPE;
				return null;
			 }),
			 makeMethod("set __proto__", 1, (cx, thisObj, args) -> {
				if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
					throw makeTypeError("Cannot convert undefined or null to object");
				}
				if (!(thisObj instanceof JSObject jsObj)) {
					return JSUndefined.INSTANCE;
				}
				if (args.length == 0) {
					return JSUndefined.INSTANCE;
				}
				Object nextProto = args[0];
				if (nextProto != null && !(nextProto instanceof JSObject)) {
					return JSUndefined.INSTANCE;
				}
				jsObj.setPrototype((JSObject) nextProto);
				return JSUndefined.INSTANCE;
			 }),
			 false
			);
			proto.put("__lookupGetter__", makeMethod("__lookupGetter__", 1, (cx, thisObj, args) ->
			 lookupAccessorProperty(thisObj, args.length > 0 ? args[0] : JSUndefined.INSTANCE, true)));
			proto.put("__lookupSetter__", makeMethod("__lookupSetter__", 1, (cx, thisObj, args) ->
			 lookupAccessorProperty(thisObj, args.length > 0 ? args[0] : JSUndefined.INSTANCE, false)));
			return proto;
		}

		static JSObjectConstructor createObjectConstructor(JSObject proto, JSObject funcProto) {
			JSObjectConstructor ctor  = new JSObjectConstructor(OBJECT_CTOR_SHAPE, funcProto != null ? funcProto : proto);
			ctor.constructing = true;
			try {
				proto.put("constructor", ctor);

				// 固有属性 (Own Properties)
				ctor.put("name", "Object");
				ctor.put("length", 1);
				ctor.put("prototype", proto);
				ctor.put("is", new JSObjectIsFunction());

				// 元编程静态方法
				ctor.put("getPrototypeOf", makeMethod("getPrototypeOf", 1, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw new RuntimeException("TypeError: Cannot convert undefined or null to object");
					}
					Object target = args[0];
					if (target instanceof JSObject jsObj) {
						return jsObj.getPrototype();
					}
					// ES2015 19.1.2.9: ToObject(O) 后取 [[Prototype]]，因此原生字符串/数字/布尔/符号
					// 分别返回对应 realm 的包装原型。
					if (target instanceof CharSequence) return currentStringPrototype();
					if (target instanceof Number) return currentNumberPrototype();
					if (target instanceof Boolean) return currentBooleanPrototype();
					if (target instanceof JSSymbol) return currentSymbolPrototype();
					return null;
				}));

				ctor.put("setPrototypeOf", makeMethod("setPrototypeOf", 2, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw makeTypeError("Object.setPrototypeOf called on null or undefined");
					}
					if (args.length < 2) {
						throw makeTypeError("Object prototype may only be an Object or null: undefined");
					}
					Object p = args[1];
					if (p != null && p != JSUndefined.INSTANCE && !(p instanceof JSObject)) {
						throw makeTypeError("Object prototype may only be an Object or null");
					}
					if (!(args[0] instanceof JSObject jsObj)) {
						// ES2015 19.1.2.18 step 4: Type(O) 不是 Object 时直接返回 O
						return args[0];
					}
					JSObject newProto = p == null || p == JSUndefined.INSTANCE ? null : (JSObject) p;
					if (!jsObj.setPrototypeOfChecked(newProto)) {
						throw makeTypeError("Cannot set prototype of non-extensible object to a different prototype");
					}
					return args[0];
				}));

				ctor.put("create", makeMethod("create", 2, (cx, thisObj, args) -> {
					if (args.length == 0) throw makeTypeError("Object.create requires at least 1 argument");
					Object p = args[0];
					if (p != null && !(p instanceof JSObject)) {
						throw makeTypeError("Object prototype may only be an Object or null");
					}
					JSObject res = new JSObject(p == null ? null : (JSObject) p);
					if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
						if (args[1] == null) {
							throw makeTypeError("Cannot convert undefined or null to object");
						}
						if (args[1] instanceof JSObject props) {
							for (String k : props.keys()) {
								definePropertyCore(cx, res, k, props.get(k));
							}
						}
					}
					return res;
				}));

				ctor.put("getOwnPropertyNames", makeMethod("getOwnPropertyNames", 1, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					if (args[0] instanceof JSObject jsObj) {
						JSArray arr = new JSArray();
						for (String k : jsObj.getOwnPropertyNames()) {
							arr.push(k);
						}
						return arr;
					}
					return new JSArray();
				}));

				ctor.put("keys", makeMethod("keys", 1, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					if (args[0] instanceof JSObject jsObj) {
						JSArray arr = new JSArray();
						for (String k : jsObj.keys()) {
							arr.push(k);
						}
						return arr;
					}
					return new JSArray();
				}));

				ctor.put("defineProperty", makeMethod("defineProperty", 3, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					Object prop   = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
					Object desc   = args.length > 2 ? args[2] : JSUndefined.INSTANCE;
					return definePropertyCore(cx, target, prop, desc);
				}));

				ctor.put("defineProperties", makeMethod("defineProperties", 2, (cx, thisObj, args) -> {
					if (args.length == 0 || !(args[0] instanceof JSObject || args[0] instanceof JSBridgedObject)) {
						throw makeTypeError("Object.defineProperties called on non-object");
					}
					Object target   = args[0];
					Object propsObj = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
					if (propsObj == null || propsObj == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					if (propsObj instanceof JSObject props) {
						for (String k : props.keys()) {
							definePropertyCore(cx, target, k, props.get(k));
						}
					}
					return target;
				}));

				ctor.put("getOwnPropertyDescriptor", makeMethod("getOwnPropertyDescriptor", 2, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					Object prop   = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
					return getOwnPropertyDescriptorCore(cx, target, prop);
				}));

				ctor.put("getOwnPropertyDescriptors", makeMethod("getOwnPropertyDescriptors", 1, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					Object target = args[0];
					JSObject jsObj = (target instanceof JSBridgedObject bridged)
					 ? bridged.getJSObject()
					 : (target instanceof JSObject obj ? obj : null);
					JSObject res = new JSObject();
					if (jsObj != null) {
						for (String k : jsObj.getOwnPropertyNames()) {
							Object d = getOwnPropertyDescriptorCore(cx, target, k);
							if (d != JSUndefined.INSTANCE) {
								res.put(k, d);
							}
						}
						for (JSSymbol sym : jsObj.getOwnPropertySymbols()) {
							Object d = getOwnPropertyDescriptorCore(cx, target, sym);
							if (d != JSUndefined.INSTANCE) {
								res.put(sym.getKey(), d);
							}
						}
					}
					return res;
				}));

				ctor.put("getOwnPropertySymbols", makeMethod("getOwnPropertySymbols", 1, (cx, thisObj, args) -> {
					if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					Object target = args[0];
					JSObject jsObj = (target instanceof JSBridgedObject bridged)
					 ? bridged.getJSObject()
					 : (target instanceof JSObject obj ? obj : null);
					JSArray res = new JSArray();
					if (jsObj != null) {
						for (JSSymbol sym : jsObj.getOwnPropertySymbols()) {
							res.push(sym);
						}
					}
					return res;
				}));

				ctor.put("preventExtensions", makeMethod("preventExtensions", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						if (jsObj != null && !jsObj.preventExtensionsChecked()) {
							throw makeTypeError("Cannot prevent extensions");
						}
						return target;
					}
					if (target instanceof JSObject jsObj) {
						if (!jsObj.preventExtensionsChecked()) throw makeTypeError("Cannot prevent extensions");
					}
					return target;
				}));

				ctor.put("isExtensible", makeMethod("isExtensible", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						return jsObj != null && jsObj.isExtensible() ? Boolean.TRUE : Boolean.FALSE;
					}
					if (target instanceof JSObject jsObj) {
						return jsObj.isExtensible() ? Boolean.TRUE : Boolean.FALSE;
					}
					return Boolean.FALSE;
				}));

				ctor.put("seal", makeMethod("seal", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						if (jsObj != null) jsObj.seal();
						return target;
					}
					if (target instanceof JSObject jsObj) {
						jsObj.seal();
					}
					return target;
				}));

				ctor.put("freeze", makeMethod("freeze", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						if (jsObj != null) jsObj.freeze();
						return target;
					}
					if (target instanceof JSObject jsObj) {
						jsObj.freeze();
					}
					return target;
				}));

				ctor.put("isSealed", makeMethod("isSealed", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						return (jsObj == null || jsObj.isSealed()) ? Boolean.TRUE : Boolean.FALSE;
					}
					if (target instanceof JSObject jsObj) {
						return jsObj.isSealed() ? Boolean.TRUE : Boolean.FALSE;
					}
					return Boolean.TRUE;
				}));

				ctor.put("isFrozen", makeMethod("isFrozen", 1, (cx, thisObj, args) -> {
					Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
					if (target instanceof JSBridgedObject bridged) {
						JSObject jsObj = bridged.getJSObject();
						return (jsObj == null || jsObj.isFrozen()) ? Boolean.TRUE : Boolean.FALSE;
					}
					if (target instanceof JSObject jsObj) {
						return jsObj.isFrozen() ? Boolean.TRUE : Boolean.FALSE;
					}
					return Boolean.TRUE;
				}));

				ctor.put("hasOwn", makeMethod("hasOwn", 2, (cx, thisObj, args) ->
				 objectHasOwn(args.length > 0 ? args[0] : JSUndefined.INSTANCE, args.length > 1 ? args[1] : JSUndefined.INSTANCE)));
				ctor.put("assign", makeMethod("assign", 2, (cx, thisObj, args) -> {
					if (args.length == 0) throw makeTypeError("Cannot convert undefined or null to object");
					Object[] sources = args.length > 1 ? java.util.Arrays.copyOfRange(args, 1, args.length) : new Object[0];
					return objectAssign(cx, args[0], sources);
				}));
				ctor.put("entries", makeMethod("entries", 1, (cx, thisObj, args) ->
				 objectEntries(args.length > 0 ? args[0] : JSUndefined.INSTANCE)));
				ctor.put("values", makeMethod("values", 1, (cx, thisObj, args) ->
				 objectValues(args.length > 0 ? args[0] : JSUndefined.INSTANCE)));
				ctor.put("fromEntries", makeMethod("fromEntries", 1, (cx, thisObj, args) ->
				 objectFromEntries(cx, args.length > 0 ? args[0] : JSUndefined.INSTANCE)));

			} finally {
				// 异常路径也必须退出装配窗口，避免 constructing 永久为 true 导致 getPrototype 不再解析 Function.prototype。
				ctor.constructing = false;
			}
			return ctor;
		}

		// ---- ES2023 Object static methods (Phase 4f) ----

		/** 22.1.3.5 Object.hasOwn(O, P) */
		private static Object objectHasOwn(Object target, Object propKey) {
			JSObject jsObj = requireObject(target, "Object.hasOwn");
			if (propKey instanceof JSSymbol sym) return jsObj.hasOwnProperty(sym.getKey());
			return jsObj.hasOwnProperty(JSOps.toPropertyKey(propKey));
		}

		/** OrdinaryOwnPropertyKeys 排序：整数索引升序在前，其余按创建顺序（ES 10.1.11.1）。 */
		static List<String> orderedPropertyKeys(JSObject obj, boolean enumerableOnly) {
			if (obj instanceof JSProxy) {
				// Proxy ownKeys trap 的顺序必须原样保留，不做整数索引重排
				return new ArrayList<>(enumerableOnly ? obj.keys() : obj.getOwnPropertyNames());
			}
			Collection<String> names = enumerableOnly ? obj.keys() : obj.getOwnPropertyNames();
			List<Long>   indices = new ArrayList<>();
			List<String> others  = new ArrayList<>();
			for (String key : names) {
				Long index = JSArray.parseIndex(key);
				if (index != null) indices.add(index);
				else others.add(key);
			}
			Collections.sort(indices);
			List<String> ordered = new ArrayList<>(names.size());
			for (Long index : indices) ordered.add(Long.toString(index));
			ordered.addAll(others);
			return ordered;
		}

		/** 20.1.2.1 Object.assign(target, ...sources) */
		private static Object objectAssign(JSContext cx, Object target, Object[] sources) {
			JSObject to = requireObject(target, "Object.assign");
			for (Object source : sources) {
				if (source == null || source == JSUndefined.INSTANCE) continue;
				if (source instanceof JSObject from) {
					for (String key : orderedPropertyKeys(from, true)) {
						setWithThrow(to, key, from.get(key));
					}
					for (JSSymbol sym : from.getOwnPropertySymbols()) {
						int symOffset = from.shape.getOffset(sym.getSymbolId());
						if (symOffset >= 0 && from.shape.isEnumerable(symOffset)) {
							setWithThrow(to, sym.getKey(), from.get(sym.getKey()));
						}
					}
				}
			}
			return to;
		}

		/** 20.1.2.5 Object.entries(O) */
		private static Object objectEntries(Object target) {
			JSObject  to     = requireObject(target, "Object.entries");
			JSArray   result = new JSArray();
			for (String key : orderedPropertyKeys(to, true)) {
				JSArray pair = new JSArray();
				pair.push(key);
				pair.push(to.get(key));
				result.push(pair);
			}
			return result;
		}

		/** 20.1.2.23 Object.values(O) */
		private static Object objectValues(Object target) {
			JSObject to     = requireObject(target, "Object.values");
			JSArray  result = new JSArray();
			for (String key : orderedPropertyKeys(to, true)) result.push(to.get(key));
			return result;
		}

		/** 20.1.2.2 Object.fromEntries(iterable) */
		private static Object objectFromEntries(JSContext cx, Object iterable) {
			if (iterable == null || iterable == JSUndefined.INSTANCE) {
				throw makeTypeError("Cannot convert undefined or null to object");
			}
			JSObject result = new JSObject(currentObjectPrototype());
			Iterator<?> it = JSOps.toIterator(cx != null ? cx : JSContext.current(), iterable);
			while (it.hasNext()) {
				Object entry = it.next();
				if (!(entry instanceof JSObject entryObj)) {
					throw makeTypeError("Iterator value " + entry + " is not an entry object");
				}
				Object key   = entryObj.get("0");
				Object value = entryObj.get("1");
				if (key instanceof JSSymbol sym) {
					result.put(sym.getKey(), value);
				} else {
					result.put(JSOps.toPropertyKey(key), value);
				}
			}
			return result;
		}

		/** 22.1.2.1 / 7.3.4 Set(O, P, V, true)：非可写/不可扩展目标必须抛 TypeError。 */
		private static void setWithThrow(JSObject target, String key, Object value) {
			int propId  = SymbolTable.id(key);
			int offset  = target.shape.getOffset(propId);
			boolean exists = offset >= 0 && (target.isDoubleSlot(offset) || target.getRawObjectSlot(offset) != JSObject.NOT_FOUND);
			if (!exists) {
				if (!target.isExtensible()) {
					throw makeTypeError("Cannot add property " + key + ", object is not extensible");
				}
				target.put(key, value);
				return;
			}
			if (target.shape.isAccessor(offset)) {
				Object raw = target.getRawObjectSlot(offset);
				if (raw instanceof PropertyAccessor accessor && accessor.setter != null) {
					try {
						accessor.setter.call(null, target, new Object[]{ value });
					} catch (RuntimeException | Error e) {
						throw e;
					} catch (Throwable t) {
						throw new RuntimeException(t);
					}
					return;
				}
				throw makeTypeError("Cannot set property " + key + " of object which has only a getter");
			}
			if (!target.shape.isWritable(offset)) {
				throw makeTypeError("Cannot assign to read only property '" + key + "' of object");
			}
			target.put(key, value);
		}

		/** 普通对象/桥接对象 -> JSObject；原语按 ToObject 语义返回包装原型无关的空壳（仅用于属性读取路径以外的调用）。 */
		private static JSObject requireObject(Object value, String method) {
			if (value == null || value == JSUndefined.INSTANCE) {
				throw makeTypeError(method + " called on null or undefined");
			}
			if (value instanceof JSBridgedObject bridged && bridged.getJSObject() != null) {
				return bridged.getJSObject();
			}
			if (value instanceof JSObject jsObj) return jsObj;
			throw makeTypeError(method + " called on non-object");
		}

		/** Annex B B.2.2.1/B.2.2.2 Object.prototype.__lookupGetter__/__lookupSetter__ */
		private static Object lookupAccessorProperty(Object thisObj, Object propKey, boolean getter) {
			if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
				throw makeTypeError("Cannot convert undefined or null to object");
			}
			String name;
			int    propId;
			if (propKey instanceof JSSymbol sym) {
				name = sym.getKey();
				propId = sym.getSymbolId();
			} else {
				name = JSOps.toPropertyKey(propKey);
				propId = SymbolTable.id(name);
			}
			for (JSObject current = (thisObj instanceof JSObject o ? o : null); current != null; current = current.getPrototype()) {
				int offset = current.shape.getOffset(propId);
				if (offset < 0) continue;
				Object raw = current.getRawObjectSlot(offset);
				if (raw == JSObject.NOT_FOUND) continue;
				if (current.shape.isAccessor(offset) && raw instanceof PropertyAccessor accessor) {
					JSFunction fn = getter ? accessor.getter : accessor.setter;
					return fn != null ? fn : JSUndefined.INSTANCE;
				}
				return JSUndefined.INSTANCE;
			}
			return JSUndefined.INSTANCE;
		}

		static Object definePropertyCore(JSContext cx, Object target, Object propKey, Object descObj) {
			if (!(target instanceof JSObject || target instanceof JSBridgedObject)) {
				throw makeTypeError("Object.defineProperty called on non-object");
			}
			JSObject jsObj = (target instanceof JSBridgedObject bridged) ? bridged.getJSObject() : (JSObject) target;
			if (jsObj == null) {
				throw makeTypeError("Object.defineProperty called on non-object");
			}
			if (jsObj instanceof JSProxy proxy) {
				// ToPropertyDescriptor（ES 7.3.4 读取顺序）+ FromPropertyDescriptor（只含当前已存在字段）
				if (descObj == null || descObj == JSUndefined.INSTANCE || !(descObj instanceof JSObject desc)) {
					throw makeTypeError("Property description must be an object: " + descObj);
				}
				JSObject fromDesc = new JSObject();
				boolean hasEnumerable   = desc.has("enumerable");
				boolean descEnumerable  = hasEnumerable && JSOps.toBoolean(desc.get("enumerable"));
				boolean hasConfigurable = desc.has("configurable");
				boolean descConfigurable = hasConfigurable && JSOps.toBoolean(desc.get("configurable"));
				boolean hasValue        = desc.has("value");
				Object  descValue       = hasValue ? desc.get("value") : JSUndefined.INSTANCE;
				boolean hasWritable     = desc.has("writable");
				boolean descWritable    = hasWritable && JSOps.toBoolean(desc.get("writable"));
				boolean hasGet          = desc.has("get");
				Object  getVal          = hasGet ? desc.get("get") : JSUndefined.INSTANCE;
				boolean hasSet          = desc.has("set");
				Object  setVal          = hasSet ? desc.get("set") : JSUndefined.INSTANCE;
				if (hasGet && getVal != JSUndefined.INSTANCE && !(getVal instanceof JSFunction)) {
					throw makeTypeError("Getter must be a function: " + getVal);
				}
				if (hasSet && setVal != JSUndefined.INSTANCE && !(setVal instanceof JSFunction)) {
					throw makeTypeError("Setter must be a function: " + setVal);
				}
				boolean isAccessorDesc = hasGet || hasSet;
				boolean isDataDesc     = hasValue || hasWritable;
				if (isAccessorDesc && isDataDesc) {
					throw makeTypeError("Invalid property descriptor. Cannot both specify accessors and a value or writable attribute");
				}
				if (isAccessorDesc) {
					if (hasGet) fromDesc.put("get", getVal);
					if (hasSet) fromDesc.put("set", setVal);
				} else {
					if (hasValue) fromDesc.put("value", descValue);
					if (hasWritable) fromDesc.put("writable", descWritable);
				}
				if (hasEnumerable) fromDesc.put("enumerable", descEnumerable);
				if (hasConfigurable) fromDesc.put("configurable", descConfigurable);
				if (!proxy.definePropertyTrap(propKey, fromDesc)) {
					throw makeTypeError("Proxy defineProperty trap returned false");
				}
				return jsObj;
			}

			String key;
			int    propId;
			if (propKey instanceof JSSymbol sym) {
				key = sym.getKey();
				propId = sym.getSymbolId();
			} else {
				key = JSOps.toPropertyKey(propKey);
				propId = SymbolTable.id(key);
			}

			// ES5 §8.10.5 ToPropertyDescriptor(descObj):
			// Check HasProperty (walking prototype chain) and read each present field AT MOST ONCE in spec order:
			// enumerable -> configurable -> value -> writable -> get -> set
			if (descObj == null || descObj == JSUndefined.INSTANCE || !(descObj instanceof JSObject desc)) {
				throw makeTypeError("Property description must be an object: " + descObj);
			}

			boolean    hasEnumerable   = desc.has("enumerable");
			boolean    descEnumerable  = hasEnumerable && JSOps.toBoolean(desc.get("enumerable"));

			boolean    hasConfigurable = desc.has("configurable");
			boolean    descConfigurable = hasConfigurable && JSOps.toBoolean(desc.get("configurable"));

			boolean    hasValue        = desc.has("value");
			Object     descValue       = hasValue ? desc.get("value") : JSUndefined.INSTANCE;

			boolean    hasWritable     = desc.has("writable");
			boolean    descWritable    = hasWritable && JSOps.toBoolean(desc.get("writable"));

			boolean    hasGet          = desc.has("get");
			JSFunction getter          = null;
			if (hasGet) {
				Object getVal = desc.get("get");
				if (getVal != JSUndefined.INSTANCE) {
					if (!(getVal instanceof JSFunction fn)) {
						throw makeTypeError("Getter must be a function: " + getVal);
					}
					getter = fn;
				}
			}

			boolean    hasSet          = desc.has("set");
			JSFunction setter          = null;
			if (hasSet) {
				Object setVal = desc.get("set");
				if (setVal != JSUndefined.INSTANCE) {
					if (!(setVal instanceof JSFunction fn)) {
						throw makeTypeError("Setter must be a function: " + setVal);
					}
					setter = fn;
				}
			}

			boolean isAccessorDesc = hasGet || hasSet;
			boolean isDataDesc     = hasValue || hasWritable;
			if (isAccessorDesc && isDataDesc) {
				throw makeTypeError("Invalid property descriptor. Cannot both specify accessors and a value or writable attribute");
			}

			int     offset = jsObj.shape.getOffset(propId);
			boolean exists = offset >= 0 && (jsObj.isDoubleSlot(offset) || jsObj.getRawObjectSlot(offset) != JSObject.NOT_FOUND);
			if (!exists && jsObj instanceof JSArray arr) {
				if ("length".equals(key)) {
					exists = true;
				} else {
					Long arrIdx = JSArray.parseIndex(key);
					if (arrIdx != null && arr.hasElement(arrIdx)) {
						exists = true;
					}
				}
			}
			if (!exists && !jsObj.isExtensible()) {
				throw makeTypeError("Cannot define property " + key + ", object is not extensible");
			}

			if (jsObj instanceof JSGlobalThis globalThis) {
				globalThis.deletedGlobals.remove(key);
				JSContext effCxG = (cx != null) ? cx : JSContext.current();
				if (effCxG != null) {
					int gSlot = getGlobalSlot(key);
					synchronized (effCxG) {
						effCxG.ensureGlobalSlotCapacity(gSlot);
						effCxG.globalSlotMutable[gSlot] = true;
					}
					effCxG.invalidateWatchedSlot(gSlot);
				} else {
					onDynamicAccessorWithoutCurrentContext();
				}
				if (!exists && globalThis.hasOwnProperty(key)) {
					Object  curVal    = globalThis.get(key);
					boolean isBuiltin = globalThis.isBuiltinGlobal(key);
					boolean nonConfig = isBuiltin && globalThis.isNonConfigurable(key);
					byte    type      = (curVal instanceof Number) ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
					if (nonConfig) {
						type |= (JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE | JSShape.FLAG_NOT_CONFIGURABLE);
					} else if (isBuiltin) {
						type |= JSShape.FLAG_NOT_ENUMERABLE;
					}
					jsObj.setShape(jsObj.shape.addProperty(propId, type));
					offset = jsObj.shape.getOffset(propId);
					if ((type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
						jsObj.setDoubleSlot(offset, JSOps.toDouble(curVal));
					} else {
						jsObj.setSlot(offset, curVal);
					}
					exists = true;
				}
			}

			if (!exists) {
				int targetOffset;
				if (isAccessorDesc) {
					byte type = JSShape.FLAG_ACCESSOR;
					if (!descEnumerable) type |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!descConfigurable) type |= JSShape.FLAG_NOT_CONFIGURABLE;

					if (offset >= 0) {
						jsObj.setShape(jsObj.shape.updatePropertyType(offset, type));
						targetOffset = offset;
					} else {
						jsObj.setShape(jsObj.shape.addProperty(propId, type));
						targetOffset = jsObj.shape.getOffset(propId);
					}
					jsObj.setSlot(targetOffset, new PropertyAccessor(getter, setter));
				} else {
					byte type = (descValue instanceof Number) ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
					if (!descWritable) type |= JSShape.FLAG_NOT_WRITABLE;
					if (!descEnumerable) type |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!descConfigurable) type |= JSShape.FLAG_NOT_CONFIGURABLE;

					if (offset >= 0) {
						jsObj.setShape(jsObj.shape.updatePropertyType(offset, type));
						targetOffset = offset;
					} else {
						jsObj.setShape(jsObj.shape.addProperty(propId, type));
						targetOffset = jsObj.shape.getOffset(propId);
					}
					if ((type & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
						jsObj.setDoubleSlot(targetOffset, JSOps.toDouble(descValue));
					} else {
						jsObj.setSlot(targetOffset, descValue);
					}
				}
			} else {
				byte             currentType         = jsObj.shape.getSlotType(offset);
				boolean          currentIsAccessor   = (currentType & JSShape.FLAG_ACCESSOR) != 0;
				boolean          currentWritable     = (currentType & JSShape.FLAG_NOT_WRITABLE) == 0;
				boolean          currentEnumerable   = (currentType & JSShape.FLAG_NOT_ENUMERABLE) == 0;
				boolean          currentConfigurable = (currentType & JSShape.FLAG_NOT_CONFIGURABLE) == 0;
				Object           currentValue        = currentIsAccessor ? null : jsObj.getSlot(offset);
				PropertyAccessor currentAcc          = currentIsAccessor ? (PropertyAccessor) jsObj.getRawObjectSlot(offset) : null;

				if (!currentConfigurable) {
					if (hasConfigurable && descConfigurable) {
						throw makeTypeError("Cannot redefine property: " + key);
					}
					if (hasEnumerable && descEnumerable != currentEnumerable) {
						throw makeTypeError("Cannot redefine property: " + key);
					}
					if ((isAccessorDesc && !currentIsAccessor) || (isDataDesc && currentIsAccessor)) {
						throw makeTypeError("Cannot redefine property: " + key);
					}
					if (currentIsAccessor) {
						if (hasGet && getter != (currentAcc != null ? currentAcc.getter : null)) {
							throw makeTypeError("Cannot redefine property: " + key);
						}
						if (hasSet && setter != (currentAcc != null ? currentAcc.setter : null)) {
							throw makeTypeError("Cannot redefine property: " + key);
						}
					} else if (!currentWritable) {
						if (hasWritable && descWritable) {
							throw makeTypeError("Cannot redefine property: " + key);
						}
						if (hasValue && !JSOps.sameValue(descValue, currentValue)) {
							throw makeTypeError("Cannot redefine property: " + key);
						}
					}
				}

				boolean newConfigurable = hasConfigurable ? descConfigurable : currentConfigurable;
				boolean newEnumerable   = hasEnumerable ? descEnumerable : currentEnumerable;

				if (isAccessorDesc && !currentIsAccessor) {
					JSFunction newGetter = hasGet ? getter : null;
					JSFunction newSetter = hasSet ? setter : null;
					byte       newType   = JSShape.FLAG_ACCESSOR;
					if (!newEnumerable) newType |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!newConfigurable) newType |= JSShape.FLAG_NOT_CONFIGURABLE;

					jsObj.setShape(jsObj.shape.updatePropertyType(offset, newType));
					jsObj.clearDoubleMask(offset);
					jsObj.setSlot(offset, new PropertyAccessor(newGetter, newSetter));
				} else if (isDataDesc && currentIsAccessor) {
					Object  newValue    = hasValue ? descValue : JSUndefined.INSTANCE;
					boolean newWritable = hasWritable && descWritable;
					byte    newType     = (newValue instanceof Number) ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
					if (!newWritable) newType |= JSShape.FLAG_NOT_WRITABLE;
					if (!newEnumerable) newType |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!newConfigurable) newType |= JSShape.FLAG_NOT_CONFIGURABLE;

					jsObj.setShape(jsObj.shape.updatePropertyType(offset, newType));
					if ((newType & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
						jsObj.setDoubleSlot(offset, JSOps.toDouble(newValue));
					} else {
						jsObj.setSlot(offset, newValue);
					}
				} else if (currentIsAccessor) {
					JSFunction newGetter = hasGet ? getter : (currentAcc != null ? currentAcc.getter : null);
					JSFunction newSetter = hasSet ? setter : (currentAcc != null ? currentAcc.setter : null);
					byte       newType   = JSShape.FLAG_ACCESSOR;
					if (!newEnumerable) newType |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!newConfigurable) newType |= JSShape.FLAG_NOT_CONFIGURABLE;

					jsObj.setShape(jsObj.shape.updatePropertyType(offset, newType));
					jsObj.setSlot(offset, new PropertyAccessor(newGetter, newSetter));
				} else {
					boolean newWritable = hasWritable ? descWritable : currentWritable;
					Object  newValue    = hasValue ? descValue : currentValue;
					byte    newType     = (newValue instanceof Number) ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
					if (!newWritable) newType |= JSShape.FLAG_NOT_WRITABLE;
					if (!newEnumerable) newType |= JSShape.FLAG_NOT_ENUMERABLE;
					if (!newConfigurable) newType |= JSShape.FLAG_NOT_CONFIGURABLE;

					jsObj.setShape(jsObj.shape.updatePropertyType(offset, newType));
					if (hasValue) {
						if ((newType & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE) {
							jsObj.setDoubleSlot(offset, JSOps.toDouble(newValue));
						} else {
							jsObj.setSlot(offset, newValue);
						}
					}
				}
			}

			if (jsObj instanceof JSGlobalThis globalThis) {
				if (hasValue) {
					JSContext setCx = (cx != null) ? cx : globalThis.cx;
					if (setCx != null) {
						setCx.set(key, descValue);
					}
				}
			}

			jsObj.checkProtoNumericKey(propId);
			jsObj.onStructuralOrPropertyChange();
			return target;
		}

		static Object getOwnPropertyDescriptorCore(JSContext cx, Object target, Object propKey) {
			if (target == null || target == JSUndefined.INSTANCE) {
				throw makeTypeError("Cannot convert undefined or null to object");
			}
			JSObject jsObj = (target instanceof JSBridgedObject bridged)
			 ? bridged.getJSObject()
			 : (target instanceof JSObject obj ? obj : null);
			if (jsObj == null) return JSUndefined.INSTANCE;
			if (jsObj instanceof JSProxy proxy) {
				return proxy.getOwnPropertyDescriptorTrap(propKey);
			}

			String key;
			int    propId;
			if (propKey instanceof JSSymbol sym) {
				key = sym.getKey();
				propId = sym.getSymbolId();
			} else {
				key = JSOps.toPropertyKey(propKey);
				propId = SymbolTable.id(key);
			}

			if (jsObj instanceof JSGlobalThis globalThis) {
				if (globalThis.deletedGlobals.contains(key)) {
					return JSUndefined.INSTANCE;
				}
				int offset = jsObj.shape.getOffset(propId);
				if (offset >= 0 && (jsObj.isDoubleSlot(offset) || jsObj.getRawObjectSlot(offset) != JSObject.NOT_FOUND)) {
					JSObject desc = new JSObject();
					if (jsObj.shape.isAccessor(offset)) {
						PropertyAccessor acc = (PropertyAccessor) jsObj.getRawObjectSlot(offset);
						desc.put("get", acc != null && acc.getter != null ? acc.getter : JSUndefined.INSTANCE);
						desc.put("set", acc != null && acc.setter != null ? acc.setter : JSUndefined.INSTANCE);
						desc.put("enumerable", jsObj.shape.isEnumerable(offset));
						desc.put("configurable", jsObj.shape.isConfigurable(offset));
					} else {
						desc.put("value", jsObj.getSlot(offset));
						desc.put("writable", jsObj.shape.isWritable(offset));
						desc.put("enumerable", jsObj.shape.isEnumerable(offset));
						desc.put("configurable", jsObj.shape.isConfigurable(offset));
					}
					return desc;
				}
				if (globalThis.hasOwnProperty(key)) {
					Object   val       = globalThis.get(key);
					boolean  isBuiltin = globalThis.isBuiltinGlobal(key);
					boolean  nonConfig = isBuiltin && globalThis.isNonConfigurable(key);
					JSObject desc      = new JSObject();
					desc.put("value", val);
					desc.put("writable", !nonConfig);
					desc.put("enumerable", !isBuiltin);
					desc.put("configurable", !nonConfig);
					return desc;
				}
				return JSUndefined.INSTANCE;
			}

			int offset = jsObj.shape.getOffset(propId);
			if (offset < 0 || (!jsObj.isDoubleSlot(offset) && jsObj.getRawObjectSlot(offset) == JSObject.NOT_FOUND)) {
				return JSUndefined.INSTANCE;
			}

			JSObject desc = new JSObject();
			if (jsObj.shape.isAccessor(offset)) {
				PropertyAccessor acc = (PropertyAccessor) jsObj.getRawObjectSlot(offset);
				desc.put("get", acc != null && acc.getter != null ? acc.getter : JSUndefined.INSTANCE);
				desc.put("set", acc != null && acc.setter != null ? acc.setter : JSUndefined.INSTANCE);
				desc.put("enumerable", jsObj.shape.isEnumerable(offset));
				desc.put("configurable", jsObj.shape.isConfigurable(offset));
			} else {
				desc.put("value", jsObj.getSlot(offset));
				desc.put("writable", jsObj.shape.isWritable(offset));
				desc.put("enumerable", jsObj.shape.isEnumerable(offset));
				desc.put("configurable", jsObj.shape.isConfigurable(offset));
			}
			return desc;
		}
	}

	static class LazyArray {
		private static final List<String> ARRAY_PROTO_PROPS = List.of(
		 "constructor", "length", "reduce", "reduceRight", "filter", "sort",
		 "map", "forEach", "find", "findIndex", "some", "every",
		 "includes", "indexOf", "lastIndexOf", "slice", "splice",
		 "concat", "push", "pop", "shift", "unshift", "reverse",
		 "fill", "flat", "toString", "join", "toLocaleString",
		 "at", "copyWithin", "findLast", "findLastIndex", "flatMap",
		 "toReversed", "toSorted", "toSpliced", "with", "keys", "entries"
		);
		private static final List<String> ARRAY_CTOR_PROPS  = List.of(
		 "name", "length", "prototype", "isArray", "of", "from"
		);

		private static final byte[] ARRAY_CTOR_TYPES = new byte[]{
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
		 (byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE | JSShape.FLAG_NOT_CONFIGURABLE),
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_ENUMERABLE),
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_ENUMERABLE),
		 (byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_ENUMERABLE),
		 };

		static final JSBuiltinMethod    VALUES_FN       = createValuesFn();

		/** 每次调用返回新实例：per-realm 使用（arguments[Symbol.iterator] 不得跨 realm 共享）。 */
		static JSBuiltinMethod createValuesFn() {
			return JSContext.makeMethod("values", 0, (cx, thisObj, args) -> new JSArrayIterator(toObject(thisObj)));
		}
		private static final JSShape    ARRAY_PROTO_SHAPE = JSShape.createStaticPrototypeShape(ARRAY_PROTO_PROPS);
		private static final JSShape    ARRAY_CTOR_SHAPE  = JSShape.createStaticPrototypeShape(ARRAY_CTOR_PROPS, ARRAY_CTOR_TYPES);
		static final JSArray            ARRAY_PROTOTYPE = createArrayPrototype(LazyObject.OBJECT_PROTOTYPE);
		static final JSArrayConstructor ARRAY           = createArrayConstructor(ARRAY_PROTOTYPE, null);

		static JSArray createArrayPrototype(JSObject objectProto) {
			JSObject parent = objectProto != null ? objectProto : currentObjectPrototype();
			JSArray  arrProto = new JSArray(ARRAY_PROTO_SHAPE, parent);
			arrProto.put("length", 0.0);
			mountArrayPrototypeMethods(arrProto);
			arrProto.setIsArrayPrototype(true);
			return arrProto;
		}

		static boolean isArray(Object arg) {
			Object cur = arg;
			while (cur instanceof JSProxy proxy) {
				if (proxy.revoked) {
					throw makeTypeError("Cannot perform 'isArray' on a revoked proxy");
				}
				cur = proxy.target;
			}
			return cur instanceof JSArray;
		}

		static JSArrayConstructor createArrayConstructor(JSObject proto, JSObject funcProto) {
			JSArrayConstructor ctor = new JSArrayConstructor(ARRAY_CTOR_SHAPE, funcProto != null ? funcProto : currentFunctionPrototype());
			proto.setIsArrayPrototype(false);
			proto.put("constructor", ctor);
			proto.setIsArrayPrototype(true);

			ctor.setSlot(0, "Array");
			ctor.setDoubleSlot(1, 1.0);
			ctor.setSlot(2, proto);
			ctor.setSlot(3, makeMethod("isArray", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return Boolean.FALSE;
				return isArray(args[0]) ? Boolean.TRUE : Boolean.FALSE;
			}));
			ctor.setSlot(4, makeMethod("of", 0, (cx, thisObj, args) -> {
				Object res;
				if (JSLinker.isConstructor(thisObj)) {
					try {
						res = JSLinker.newGeneric(thisObj, new Object[]{(double) args.length});
					} catch (Throwable t) {
						if (t instanceof RuntimeException re) throw re;
						throw new RuntimeException(t);
					}
				} else {
					res = new JSArray(args.length);
				}
				for (int i = 0; i < args.length; i++) {
					createDataPropertyOrThrow(res, i, args[i]);
				}
				setLengthOrThrow(res, args.length);
				return res;
			}));
			ctor.setSlot(5, makeMethod("from", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || args[0] == null || args[0] == JSUndefined.INSTANCE) {
					throw makeTypeError("Cannot convert undefined or null to object");
				}
				Object     items = args[0];
				JSFunction mapFn = null;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					if (args[1] instanceof JSFunction fn) {
						mapFn = fn;
					} else {
						throw makeTypeError("Array.from: mapfn is not callable");
					}
				}
				JSContext currentCx = cx != null ? cx : JSContext.current();
				Object thisArg = (args.length > 2 && args[2] != null && args[2] != JSUndefined.INSTANCE)
				 ? args[2]
				 : currentCx.getGlobalThis();
				boolean isCtor = JSLinker.isConstructor(thisObj);

				Object usingIterator = JSUndefined.INSTANCE;
				if (items instanceof JSObject jo) {
					usingIterator = jo.get(JSSymbol.ITERATOR);
				} else if (items instanceof CharSequence) {
					usingIterator = currentCx.getStringPrototype().get(JSSymbol.ITERATOR);
				}
				if (usingIterator != JSUndefined.INSTANCE && usingIterator != null) {
					if (!(usingIterator instanceof JSFunction itFn)) {
						throw makeTypeError("Result of the Symbol.iterator method is not a function");
					}
					Object res;
					if (isCtor) {
						try {
							res = JSLinker.newGeneric(thisObj, JSFunction.EMPTY_ARGS);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					} else {
						res = new JSArray();
					}

					Object iterator;
					try {
						iterator = itFn.call(currentCx, items, JSFunction.EMPTY_ARGS);
					} catch (Throwable t) {
						if (t instanceof RuntimeException re) throw re;
						throw new RuntimeException(t);
					}
					if (iterator == null || !(iterator instanceof JSObject itObj)) {
						throw makeTypeError("Iterator result is not an object");
					}
					Object nextProp = itObj.get("next");
					if (!(nextProp instanceof JSFunction nextFn)) {
						throw makeTypeError("iterator.next is not a function");
					}
					long k = 0;
					while (true) {
						Object nextResult;
						try {
							nextResult = nextFn.call(currentCx, iterator, JSFunction.EMPTY_ARGS);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
						if (nextResult == null || !(nextResult instanceof JSObject nextObj)) {
							throw makeTypeError("Iterator next result is not an object");
						}
						Object done = nextObj.get("done");
						if (JSOps.isTruthy(done)) {
							break;
						}
						Object val = nextObj.get("value");
						if (mapFn != null) {
							try {
								val = mapFn.call2(currentCx, thisArg, val, (double) k);
							} catch (Throwable t) {
								if (t instanceof RuntimeException re) throw re;
								throw new RuntimeException(t);
							}
						}
						createDataPropertyOrThrow(res, k, val);
						k++;
					}
					if (!(res instanceof JSArray)) {
						setLength(res, k);
					}
					return res;
				}
				if (items instanceof Iterable<?> it) {
					Object res;
					if (isCtor) {
						try {
							res = JSLinker.newGeneric(thisObj, JSFunction.EMPTY_ARGS);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					} else {
						res = new JSArray();
					}
					long idx = 0;
					for (Object item : it) {
						Object val = item;
						if (mapFn != null) {
							try {
								val = mapFn.call2(currentCx, thisArg, val, (double) idx);
							} catch (Throwable t) {
								if (t instanceof RuntimeException re) throw re;
								throw new RuntimeException(t);
							}
						}
						createDataPropertyOrThrow(res, idx, val);
						idx++;
					}
					if (!(res instanceof JSArray)) {
						setLength(res, idx);
					}
					return res;
				}
				long   len = toLength(items);
				Object res;
				if (isCtor) {
					try {
						res = JSLinker.newGeneric(thisObj, new Object[]{(double) len});
					} catch (Throwable t) {
						if (t instanceof RuntimeException re) throw re;
						throw new RuntimeException(t);
					}
				} else {
					res = new JSArray((int) Math.min(len, Integer.MAX_VALUE));
				}
				for (long k = 0; k < len; k++) {
					Object val = getProperty(items, k);
					if (mapFn != null) {
						try {
							val = mapFn.call2(currentCx, thisArg, val, (double) k);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
					createDataPropertyOrThrow(res, k, val);
				}
				if (!(res instanceof JSArray)) {
					setLength(res, len);
				}
				return res;
			}));

			// Array[Symbol.species] = get [Symbol.species]() { return this; }
			// Per ECMAScript spec 23.1.2.5: Array[Symbol.species] is an accessor
			// whose getter returns `this`, allowing subclasses to override which
			// constructor is used in map/filter/slice/concat/flat.
			// Overriding this property invalidates the arraySpeciesSwitchPoint.
			ctor.defineAccessor(JSSymbol.SPECIES,
			 (cx2, thisObj2, args2) -> thisObj2,
			 null, false);
			ctor.speciesInitDone = true;

			return ctor;
		}

		private static void mountArrayPrototypeMethods(JSObject proto) {
			proto.put("reduce", makeMethod("reduce", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				if (O instanceof JSArray jsArr && jsArr.isDense()) {
					return fastDenseReduce(cx, jsArr, callback, args);
				}
				return genericReduce(cx, O, callback, args);
			}));

			proto.put("reduceRight", makeMethod("reduceRight", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				long    len            = toLength(O);
				long    k              = len - 1;
				Object  accumulator    = null;
				boolean hasAccumulator = false;
				if (args.length > 1) {
					accumulator = args[1];
					hasAccumulator = true;
				}
				if (!hasAccumulator) {
					while (k >= 0) {
						if (hasProperty(O, k)) {
							accumulator = getProperty(O, k);
							hasAccumulator = true;
							k--;
							break;
						}
						k--;
					}
					if (!hasAccumulator) {
						throw new RuntimeException("TypeError: Reduce of empty array with no initial value");
					}
				}
				while (k >= 0) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							accumulator = callback.call4(cx, JSUndefined.INSTANCE, accumulator, kValue, (double) k, O);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
					k--;
				}
				return accumulator;
			}));

			proto.put("filter", makeMethod("filter", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				if (O instanceof JSArray jsArr && jsArr.isDense()) {
					return fastDenseFilter(cx, jsArr, callback, thisArg, O);
				}
				return genericFilter(cx, O, callback, thisArg);
			}));

			proto.put("sort", makeMethod("sort", 1, (cx, thisObj, args) -> {
				Object     O         = toObject(thisObj);
				JSFunction compareFn = null;
				if (args.length > 0 && args[0] != null && args[0] != JSUndefined.INSTANCE) {
					if (!(args[0] instanceof JSFunction)) {
						throw new RuntimeException("TypeError: The comparison function must be either a function or undefined");
					}
					compareFn = (JSFunction) args[0];
				}
				long len = toLength(O);
				if (len <= 1) return O;

				List<Object> definedItems   = new ArrayList<>();
				int          undefinedCount = 0;
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object val = getProperty(O, k);
						if (val == JSUndefined.INSTANCE) {
							undefinedCount++;
						} else {
							definedItems.add(val);
						}
					}
				}

				final JSFunction cmp = compareFn;
				if (cmp != null) {
					definedItems.sort((a, b) -> {
						try {
							Object res = cmp.call2(cx, JSUndefined.INSTANCE, a, b);
							double d   = JSOps.toDouble(res);
							if (Double.isNaN(d)) return 0;
							return Double.compare(d, 0.0);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					});
				} else {
					definedItems.sort((a, b) -> JSOps.toStr(a).compareTo(JSOps.toStr(b)));
				}

				long idx = 0;
				if (O instanceof JSArray arr && arr.isElementsFrozen()) {
					throw makeTypeError("Cannot assign to read only property of object '[object Array]'");
				}
				for (Object item : definedItems) {
					setPropertyOrThrow(O, idx++, item);
				}
				for (int i = 0; i < undefinedCount; i++) {
					setPropertyOrThrow(O, idx++, JSUndefined.INSTANCE);
				}
				for (; idx < len; idx++) {
					deleteProperty(O, idx);
				}
				return O;
			}));

			proto.put("map", makeMethod("map", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object  thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long     len     = toLength(O);
				JSObject result;
				try { result = speciesConstruct(cx, O, len); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				if (result instanceof JSArray arr && arr.isExtensible() && arr.length() != len) {
					arr.setLength((double) len);
				}
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							Object mapped = callback.call3(cx, thisArg, kValue, (double) k, O);
							createDataPropertyOrThrow(result, k, mapped);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return result;
			}));

			proto.put("forEach", makeMethod("forEach", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long   len     = toLength(O);
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							callback.call3(cx, thisArg, kValue, (double) k, O);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return JSUndefined.INSTANCE;
			}));

			proto.put("find", makeMethod("find", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long   len     = toLength(O);
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return kValue;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return JSUndefined.INSTANCE;
			}));

			proto.put("findIndex", makeMethod("findIndex", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long   len     = toLength(O);
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return (double) k;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return -1.0;
			}));

			proto.put("some", makeMethod("some", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long   len     = toLength(O);
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return Boolean.TRUE;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return Boolean.FALSE;
			}));

			proto.put("every", makeMethod("every", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw new RuntimeException("TypeError: " + (args.length > 0 ? args[0] : "undefined") + " is not a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				long   len     = toLength(O);
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (!JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return Boolean.FALSE;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return Boolean.TRUE;
			}));

			proto.put("indexOf", makeMethod("indexOf", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (len == 0 || args.length == 0) return -1.0;
				Object searchElement = args[0];
				long   fromIndex     = 0;
				if (args.length > 1) {
					double from = JSOps.toDouble(args[1]);
					if (Double.isNaN(from)) from = 0;
					if (from < 0) from = Math.max(0, len + (long) from);
					fromIndex = (long) from;
				}
				for (long k = fromIndex; k < len; k++) {
					if (hasProperty(O, k)) {
						Object val = getProperty(O, k);
						if (JSOps.isStrictEq(val, searchElement)) {
							return (double) k;
						}
					}
				}
				return -1.0;
			}));

			proto.put("lastIndexOf", makeMethod("lastIndexOf", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (len == 0 || args.length == 0) return -1.0;
				Object searchElement = args[0];
				long   fromIndex     = len - 1;
				if (args.length > 1) {
					double from = JSOps.toDouble(args[1]);
					if (Double.isNaN(from)) from = len - 1;
					if (from < 0) from = len + from;
					fromIndex = Math.min((long) from, len - 1);
				}
				for (long k = fromIndex; k >= 0; k--) {
					if (hasProperty(O, k)) {
						Object val = getProperty(O, k);
						if (JSOps.isStrictEq(val, searchElement)) {
							return (double) k;
						}
					}
				}
				return -1.0;
			}));

			proto.put("includes", makeMethod("includes", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (len == 0 || args.length == 0) return Boolean.FALSE;
				Object searchElement = args[0];
				long   fromIndex     = 0;
				if (args.length > 1) {
					double from = JSOps.toDouble(args[1]);
					if (Double.isNaN(from)) from = 0;
					if (from < 0) from = Math.max(0, len + (long) from);
					fromIndex = (long) from;
				}
				for (long k = fromIndex; k < len; k++) {
					Object val = getProperty(O, k);
					if (val == searchElement) return Boolean.TRUE;
					if (val instanceof Number n1 && searchElement instanceof Number n2) {
						double d1 = n1.doubleValue();
						double d2 = n2.doubleValue();
						if (Double.isNaN(d1) && Double.isNaN(d2)) return Boolean.TRUE;
						if (d1 == d2) return Boolean.TRUE;
					} else if (Objects.equals(val, searchElement)) {
						return Boolean.TRUE;
					}
				}
				return Boolean.FALSE;
			}));

			proto.put("toLocaleString", makeMethod("toLocaleString", 0, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				long len = toLength(O);
				StringBuilder sb = new StringBuilder();
				for (long i = 0; i < len; i++) {
					if (i > 0) sb.append(',');
					Object el = getProperty(O, i);
					if (el == null || el == JSUndefined.INSTANCE) continue;
					Object fn = el instanceof JSObject eo ? eo.get("toLocaleString") : JSUndefined.INSTANCE;
					if (fn instanceof JSFunction f) {
						try {
							el = f.call(cx, el, new Object[0]);
						} catch (RuntimeException | Error ex) {
							throw ex;
						} catch (Throwable t) {
							throw new RuntimeException(t);
						}
					}
					sb.append(JSOps.toStr(el));
				}
				return sb.toString();
			}));
			proto.put("join", makeMethod("join", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				String sep = args.length > 0 && args[0] != JSUndefined.INSTANCE ? JSOps.toStr(args[0]) : ",";
				if (len == 0) return "";
				StringBuilder sb = new StringBuilder();
				for (long k = 0; k < len; k++) {
					if (k > 0) sb.append(sep);
					Object val = getProperty(O, k);
					if (val != null && val != JSUndefined.INSTANCE) {
						sb.append(JSOps.toStr(val));
					}
				}
				return sb.toString();
			}));

			proto.put("slice", makeMethod("slice", 2, (cx, thisObj, args) -> {
				Object O     = toObject(thisObj);
				long   len   = toLength(O);
				long   start = 0;
				if (args.length > 0 && args[0] != JSUndefined.INSTANCE) {
					double d = JSOps.toDouble(args[0]);
					if (Double.isNaN(d)) d = 0;
					start = d < 0 ? Math.max(0, len + (long) d) : Math.min(len, (long) d);
				}
				long end = len;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					double d = JSOps.toDouble(args[1]);
					if (Double.isNaN(d)) d = 0;
					end = d < 0 ? Math.max(0, len + (long) d) : Math.min(len, (long) d);
				}
				long     count  = Math.max(0L, end - start);
				JSObject result;
				try { result = speciesConstruct(cx, O, count); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				long n = 0;
				for (long k = start; k < end; k++) {
					if (hasProperty(O, k)) {
						createDataPropertyOrThrow(result, n, getProperty(O, k));
					}
					n++;
				}
				setLengthOrThrow(result, n);
				return result;
			}));

			proto.put("splice", makeMethod("splice", 2, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (args.length == 0) return new JSArray();

				double startDouble = JSOps.toDouble(args[0]);
				if (Double.isNaN(startDouble)) startDouble = 0;
				long actualStart = startDouble < 0 ? Math.max(0, len + (long) startDouble) : Math.min(len, (long) startDouble);

				long actualDeleteCount;
				if (args.length == 1) {
					actualDeleteCount = len - actualStart;
				} else {
					double dcDouble = JSOps.toDouble(args[1]);
					if (Double.isNaN(dcDouble) || dcDouble < 0) dcDouble = 0;
					actualDeleteCount = Math.min((long) dcDouble, len - actualStart);
				}

				JSObject deleted;
				try { deleted = speciesConstruct(cx, O, actualDeleteCount); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				for (long k = 0; k < actualDeleteCount; k++) {
					long from = actualStart + k;
					if (hasProperty(O, from)) {
						createDataPropertyOrThrow(deleted, k, getProperty(O, from));
					}
				}
				setLengthOrThrow(deleted, actualDeleteCount);

				int  insertCount = Math.max(0, args.length - 2);
				long newLen      = len - actualDeleteCount + insertCount;
				if (insertCount < actualDeleteCount) {
					for (long k = actualStart; k < len - actualDeleteCount; k++) {
						long from = k + actualDeleteCount;
						long to   = k + insertCount;
						if (hasProperty(O, from)) {
							setPropertyOrThrow(O, to, getProperty(O, from));
						} else {
							deleteProperty(O, to);
						}
					}
					for (long k = len; k > newLen; k--) {
						deleteProperty(O, k - 1);
					}
				} else if (insertCount > actualDeleteCount) {
					for (long k = len - actualDeleteCount; k > actualStart; k--) {
						long from = k + actualDeleteCount - 1;
						long to   = k + insertCount - 1;
						if (hasProperty(O, from)) {
							setPropertyOrThrow(O, to, getProperty(O, from));
						} else {
							deleteProperty(O, to);
						}
					}
				}

				for (int i = 0; i < insertCount; i++) {
					setPropertyOrThrow(O, actualStart + i, args[2 + i]);
				}

				setLengthOrThrow(O, newLen);
				return deleted;
			}));

			proto.put("concat", makeMethod("concat", 1, (cx, thisObj, args) -> {
				Object   O = toObject(thisObj);
				JSObject result;
				try { result = speciesConstruct(cx, O, 0); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				long n = appendConcatItem(result, O, 0);
				for (Object arg : args) {
					n = appendConcatItem(result, arg, n);
				}
				setLengthOrThrow(result, n);
				return result;
			}));

			proto.put("push", makeMethod("push", 1, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (O instanceof JSArray arr) {
					for (Object arg : args) arr.push(arg);
					return (double) arr.length();
				}
				long len = toLength(O);
				for (Object arg : args) {
					setPropertyOrThrow(O, len++, arg);
				}
				setLengthOrThrow(O, len);
				return (double) len;
			}));

			proto.put("pop", makeMethod("pop", 0, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (O instanceof JSArray arr) return arr.pop();
				long len = toLength(O);
				if (len == 0) {
					if (O instanceof JSObject jsObj) jsObj.put("length", 0.0);
					return JSUndefined.INSTANCE;
				}
				long   newLen = len - 1;
				Object val    = getProperty(O, newLen);
				deleteProperty(O, newLen);
				if (O instanceof JSObject jsObj) jsObj.put("length", (double) newLen);
				return val;
			}));

			proto.put("shift", makeMethod("shift", 0, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (len == 0) {
					setLengthOrThrow(O, 0);
					return JSUndefined.INSTANCE;
				}
				Object first = getProperty(O, 0);
				for (long k = 1; k < len; k++) {
					if (hasProperty(O, k)) {
						setPropertyOrThrow(O, k - 1, getProperty(O, k));
					} else {
						if (O instanceof JSArray arr && arr.isElementsSealed() && arr.hasElement(k - 1)) {
							throw makeTypeError("Cannot delete property '" + (k - 1) + "' of [object Array]");
						}
						deleteProperty(O, k - 1);
					}
				}
				if (O instanceof JSArray arr && arr.isElementsSealed() && arr.hasElement(len - 1)) {
					throw makeTypeError("Cannot delete property '" + (len - 1) + "' of [object Array]");
				}
				deleteProperty(O, len - 1);
				setLengthOrThrow(O, len - 1);
				return first;
			}));

			proto.put("unshift", makeMethod("unshift", 1, (cx, thisObj, args) -> {
				Object O        = toObject(thisObj);
				long   len      = toLength(O);
				int    argCount = args.length;
				if (argCount > 0) {
					for (long k = len; k > 0; k--) {
						long from = k - 1;
						long to   = k + argCount - 1;
						if (hasProperty(O, from)) {
							setPropertyOrThrow(O, to, getProperty(O, from));
						} else {
							deleteProperty(O, to);
						}
					}
					for (int j = 0; j < argCount; j++) {
						setPropertyOrThrow(O, j, args[j]);
					}
				}
				long newLen = len + argCount;
				setLengthOrThrow(O, newLen);
				return (double) newLen;
			}));

			proto.put("reverse", makeMethod("reverse", 0, (cx, thisObj, args) -> {
				Object O      = toObject(thisObj);
				long   len    = toLength(O);
				long   middle = len / 2;
				for (long lower = 0; lower < middle; lower++) {
					long    upper       = len - lower - 1;
					boolean lowerExists = hasProperty(O, lower);
					boolean upperExists = hasProperty(O, upper);
					Object  lowerVal    = lowerExists ? getProperty(O, lower) : null;
					Object  upperVal    = upperExists ? getProperty(O, upper) : null;
					if (lowerExists && upperExists) {
						setPropertyOrThrow(O, lower, upperVal);
						setPropertyOrThrow(O, upper, lowerVal);
					} else if (!lowerExists && upperExists) {
						setPropertyOrThrow(O, lower, upperVal);
						if (O instanceof JSArray arr && arr.isElementsSealed()) {
							throw makeTypeError("Cannot delete property '" + upper + "' of [object Array]");
						}
						deleteProperty(O, upper);
					} else if (lowerExists && !upperExists) {
						if (O instanceof JSArray arr && arr.isElementsSealed()) {
							throw makeTypeError("Cannot delete property '" + lower + "' of [object Array]");
						}
						deleteProperty(O, lower);
						setPropertyOrThrow(O, upper, lowerVal);
					}
				}
				return O;
			}));

			proto.put("fill", makeMethod("fill", 1, (cx, thisObj, args) -> {
				Object O     = toObject(thisObj);
				long   len   = toLength(O);
				Object value = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				long   start = 0;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					double d = JSOps.toDouble(args[1]);
					if (Double.isNaN(d)) d = 0;
					start = d < 0 ? Math.max(0, len + (long) d) : Math.min(len, (long) d);
				}
				long end = len;
				if (args.length > 2 && args[2] != JSUndefined.INSTANCE) {
					double d = JSOps.toDouble(args[2]);
					if (Double.isNaN(d)) d = 0;
					end = d < 0 ? Math.max(0, len + (long) d) : Math.min(len, (long) d);
				}
				if (start < end && O instanceof JSArray arr && arr.isElementsFrozen()) {
					throw makeTypeError("Cannot assign to read only property of object '[object Array]'");
				}
				for (long k = start; k < end; k++) {
					setPropertyOrThrow(O, k, value);
				}
				return O;
			}));

			proto.put("flat", makeMethod("flat", 0, (cx, thisObj, args) -> {
				Object   O     = toObject(thisObj);
				double   depth = args.length > 0 && args[0] != JSUndefined.INSTANCE ? JSOps.toDouble(args[0]) : 1.0;
				if (Double.isNaN(depth) || depth < 0) depth = 0;
				JSObject result;
				try { result = speciesConstruct(cx, O, 0); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				flattenIntoArray(cx, result, O, (int) Math.min(depth, 1000), 0);
				return result;
			}));

			// ES2020 Array.prototype.at(index)
			proto.put("at", makeMethod("at", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				long   rel = toIntegerOrInfinity(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long   k;
				if (rel < 0) {
					if (rel < -len) return JSUndefined.INSTANCE;
					k = len + rel;
				} else {
					k = rel;
				}
				return k < len ? getProperty(O, k) : JSUndefined.INSTANCE;
			}));

			proto.put("copyWithin", makeMethod("copyWithin", 2, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				long   to  = relativeIndex(len, args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long   from = relativeIndex(len, args.length > 1 ? args[1] : JSUndefined.INSTANCE);
				long   fin  = args.length > 2 && args[2] != JSUndefined.INSTANCE ? relativeIndex(len, args[2]) : len;
				long   count = Math.min(fin - from, len - to);
				if (count > 0 && O instanceof JSArray arr && arr.isElementsFrozen()) {
					throw makeTypeError("Cannot assign to read only property of object '[object Array]'");
				}
				if (from < to && to < from + count) {
					long f = from + count - 1;
					long t = to + count - 1;
					while (count-- > 0) {
						copyWithinElement(O, f, t);
						f--;
						t--;
					}
				} else {
					long f = from;
					long t = to;
					for (long i = 0; i < count; i++) {
						copyWithinElement(O, f, t);
						f++;
						t++;
					}
				}
				return O;
			}));

			proto.put("findLast", makeMethod("findLast", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw makeTypeError("predicate must be a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				for (long k = len - 1; k >= 0; k--) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return kValue;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return JSUndefined.INSTANCE;
			}));

			proto.put("findLastIndex", makeMethod("findLastIndex", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw makeTypeError("predicate must be a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				for (long k = len - 1; k >= 0; k--) {
					if (hasProperty(O, k)) {
						Object kValue = getProperty(O, k);
						try {
							if (JSOps.toBoolean(callback.call3(cx, thisArg, kValue, (double) k, O))) {
								return (double) k;
							}
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return -1.0;
			}));

			proto.put("flatMap", makeMethod("flatMap", 1, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				if (args.length == 0 || !(args[0] instanceof JSFunction callback)) {
					throw makeTypeError("callback must be a function");
				}
				Object thisArg = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				JSObject result;
				try { result = speciesConstruct(cx, O, 0); } catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
				long targetIndex = 0;
				for (long k = 0; k < len; k++) {
					if (!hasProperty(O, k)) continue;
					Object kValue = getProperty(O, k);
					Object mapped;
					try {
						mapped = callback.call3(cx, thisArg, kValue, (double) k, O);
					} catch (Throwable t) {
						if (t instanceof RuntimeException re) throw re;
						throw new RuntimeException(t);
					}
					if (mapped instanceof JSArray mappedArr) {
						for (long j = 0; j < mappedArr.length(); j++) {
							if (mappedArr.hasElement(j)) {
								createDataPropertyOrThrow(result, targetIndex++, mappedArr.getElement(j));
							}
						}
					} else {
						createDataPropertyOrThrow(result, targetIndex++, mapped);
					}
				}
				setLengthOrThrow(result, targetIndex);
				return result;
			}));

			proto.put("toReversed", makeMethod("toReversed", 0, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				JSArray A  = arrayCreate(len);
				for (long k = 0; k < len; k++) {
					long fromKey = len - k - 1;
					if (hasProperty(O, fromKey)) {
						createDataPropertyOrThrow(A, k, getProperty(O, fromKey));
					}
				}
				return A;
			}));

			proto.put("toSorted", makeMethod("toSorted", 1, (cx, thisObj, args) -> {
				Object     O   = toObject(thisObj);
				long       len = toLength(O);
				JSFunction cmp = null;
				if (args.length > 0 && args[0] != JSUndefined.INSTANCE) {
					if (!(args[0] instanceof JSFunction fn)) {
						throw makeTypeError("The comparison function must be either a function or undefined");
					}
					cmp = fn;
				}
				List<Object> items = new ArrayList<>();
				for (long k = 0; k < len; k++) {
					if (hasProperty(O, k)) items.add(getProperty(O, k));
				}
				final JSFunction comparator = cmp;
				items.sort((a, b) -> sortCompare(cx, comparator, a, b));
				JSArray A = arrayCreate(len);
				long j = 0;
				for (Object item : items) {
					createDataPropertyOrThrow(A, j++, item);
				}
				return A;
			}));

			proto.put("toSpliced", makeMethod("toSpliced", 2, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				long   actualStart;
				long   actualDeleteCount;
				if (args.length == 0) {
					actualStart = 0;
					actualDeleteCount = 0;
				} else if (args.length == 1) {
					actualStart = relativeIndex(len, args[0]);
					actualDeleteCount = len - actualStart;
				} else {
					actualStart = relativeIndex(len, args[0]);
					long dc = toIntegerOrInfinity(args[1]);
					if (dc < 0) dc = 0;
					actualDeleteCount = Math.min(dc, len - actualStart);
				}
				long itemCount = Math.max(args.length - 2, 0);
				long newLen    = len - actualDeleteCount + itemCount;
				JSArray A = arrayCreate(newLen);
				long k = 0;
				for (long i = 0; i < actualStart; i++) {
					createDataPropertyOrThrow(A, k++, getProperty(O, i));
				}
				for (long i = 0; i < itemCount; i++) {
					createDataPropertyOrThrow(A, k++, args[(int) i + 2]);
				}
				long r = actualStart + actualDeleteCount;
				while (r < len) {
					createDataPropertyOrThrow(A, k++, getProperty(O, r));
					r++;
				}
				return A;
			}));

			proto.put("with", makeMethod("with", 2, (cx, thisObj, args) -> {
				Object O   = toObject(thisObj);
				long   len = toLength(O);
				long   rel = toIntegerOrInfinity(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long   actual;
				if (rel < 0) {
					if (rel < -len) throw makeRangeError("Invalid index");
					actual = len + rel;
				} else {
					actual = rel;
				}
				if (actual < 0 || actual >= len) throw makeRangeError("Invalid index");
				Object value = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				JSArray A = arrayCreate(len);
				long k = 0;
				while (k < len) {
					Object fromValue = getProperty(O, k);
					createDataPropertyOrThrow(A, k, k == actual ? value : fromValue);
					k++;
				}
				return A;
			}));

			proto.put("keys", makeMethod("keys", 0, (cx, thisObj, args) -> new JSArrayIterator(toObject(thisObj), JSArrayIterator.KIND_KEYS)));

			proto.put("entries", makeMethod("entries", 0, (cx, thisObj, args) -> new JSArrayIterator(toObject(thisObj), JSArrayIterator.KIND_ENTRIES)));

			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				Object O = toObject(thisObj);
				if (O instanceof JSObject jsObj) {
					Object joinFn = jsObj.get("join");
					if (joinFn instanceof JSFunction fn) {
						try {
							return fn.call0(cx, O);
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
				return "[object Array]";
			}));

			JSObject valuesFn = makeMethod("values", 0, (cx, thisObj, args) -> new JSArrayIterator(toObject(thisObj)));
			proto.put("values", valuesFn);
			proto.put(JSSymbol.ITERATOR, valuesFn);
		}

		/**
		 * ECMAScript ArraySpeciesCreate (section 9.4.2.3 / 23.1.1.1.1).
		 * Fast path: if the arraySpeciesSwitchPoint is still valid (Array[Symbol.species] was never
		 * overridden), allocate a plain JSArray directly — zero branches, zero virtual dispatch.
		 * Slow path: perform full species lookup:
		 * 1. if O.constructor is Array (the built-in), return new JSArray(size)
		 * 2. if O.constructor[Symbol.species] is null/undefined/not-a-function, return new JSArray(size)
		 * 3. otherwise invoke the species constructor with `size` as argument
		 */
		static JSObject speciesConstruct(JSContext cx, Object O, long size) throws Throwable {
			// ES6 9.4.2.3 step 3-4: non-Array receivers ignore constructor and return plain Array
			if (!(O instanceof JSArray jsO)) {
				return size > 0 ? new JSArray((int) Math.min(size, 1 << 20)) : new JSArray();
			}
			JSContext effCx = cx != null ? cx : JSContext.current();
			if ((effCx != null ? effCx.isArraySpeciesValid() : BuiltinProtector.isArraySpeciesValid())
			    && (jsO.shape.propertyCount == 0 || !jsO.hasOwn("constructor"))
			    && (effCx == null || jsO.getPrototype() == effCx.getArrayPrototypeInstance())) {
				// Common 99.999% case: plain Array with untouched constructor/prototype/species
				return size > 0 ? new JSArray((int) Math.min(size, 1 << 20)) : new JSArray();
			}
			// Slow path: look up O.constructor[Symbol.species]
			{
				Object ctor = jsO.get("constructor");
				if (ctor instanceof JSObject jsCtor) {
					if (ctor instanceof JSArrayConstructor) {
						// Explicitly the built-in Array constructor — fast exit
						return size > 0 ? new JSArray((int) Math.min(size, 1 << 20)) : new JSArray();
					}
					Object species = jsCtor.get(JSSymbol.SPECIES);
					if (species != null && species != JSUndefined.INSTANCE) {
						if (!(species instanceof JSFunction speciesFn)) {
							throw makeTypeError("Symbol.species must be a constructor");
						}
						try {
							Object result = JSLinker.newGeneric(speciesFn, new Object[]{(double) size});
							if (result instanceof JSObject resObj) return resObj;
							throw makeTypeError("Symbol.species constructor did not return an object");
						} catch (Throwable t) {
							if (t instanceof RuntimeException re) throw re;
							throw new RuntimeException(t);
						}
					}
				}
			}
			return size > 0 ? new JSArray((int) Math.min(size, 1 << 20)) : new JSArray();
		}

		private static Object fastDenseReduce(JSContext cx, JSArray jsArr, JSFunction callback, Object[] args)
		 throws Throwable {
			long    len            = jsArr.length();
			int     k              = 0;
			Object  accumulator    = null;
			boolean hasAccumulator = false;
			if (args.length > 1) {
				accumulator = args[1];
				hasAccumulator = true;
			} else {
				while (k < len && k < jsArr.denseSize) {
					if (jsArr.hasElement(k)) {
						accumulator = jsArr.getElement(k);
						hasAccumulator = true;
						k++;
						break;
					}
					k++;
				}
				if (!hasAccumulator) {
					throw new RuntimeException("TypeError: Reduce of empty array with no initial value");
				}
			}
			while (k < len) {
				if (!jsArr.isDense() || k >= jsArr.denseSize) {
					while (k < len) {
						if (hasProperty(jsArr, k)) {
							Object kVal = getProperty(jsArr, k);
							accumulator = callback.call4(cx, JSUndefined.INSTANCE, accumulator, kVal, (double) k, jsArr);
						}
						k++;
					}
					return accumulator;
				}
				if (jsArr.hasElement(k)) {
					Object kVal = jsArr.getElement(k);
					accumulator = callback.call4(cx, JSUndefined.INSTANCE, accumulator, kVal, (double) k, jsArr);
				}
				k++;
			}
			return accumulator;
		}

		private static Object genericReduce(JSContext cx, Object O, JSFunction callback, Object[] args) throws Throwable {
			long    len            = toLength(O);
			long    k              = 0;
			Object  accumulator    = null;
			boolean hasAccumulator = false;
			if (args.length > 1) {
				accumulator = args[1];
				hasAccumulator = true;
			}
			if (!hasAccumulator) {
				while (k < len) {
					if (hasProperty(O, k)) {
						accumulator = getProperty(O, k);
						hasAccumulator = true;
						k++;
						break;
					}
					k++;
				}
				if (!hasAccumulator) {
					throw new RuntimeException("TypeError: Reduce of empty array with no initial value");
				}
			}
			while (k < len) {
				if (hasProperty(O, k)) {
					Object kValue = getProperty(O, k);
					accumulator = callback.call4(cx, JSUndefined.INSTANCE, accumulator, kValue, (double) k, O);
				}
				k++;
			}
			return accumulator;
		}

		private static JSObject fastDenseFilter(JSContext cx, JSArray jsArr, JSFunction callback, Object thisArg, Object O)
		 throws Throwable {
			long     len    = jsArr.length();
			JSObject result = speciesConstruct(cx, O, 0);
			long     to     = 0;
			for (int i = 0; i < len; i++) {
				if (!jsArr.isDense() || i >= jsArr.denseSize) {
					for (long k = i; k < len; k++) {
						if (hasProperty(jsArr, k)) {
							Object kValue   = getProperty(jsArr, k);
							Object selected = callback.call3(cx, thisArg, kValue, (double) k, jsArr);
							if (JSOps.toBoolean(selected)) createDataPropertyOrThrow(result, to++, kValue);
						}
					}
					return result;
				}
				if (!jsArr.hasElement(i)) continue;
				Object kValue   = jsArr.getElement(i);
				Object selected = callback.call3(cx, thisArg, kValue, (double) i, jsArr);
				if (JSOps.toBoolean(selected)) {
					createDataPropertyOrThrow(result, to++, kValue);
				}
			}
			return result;
		}

		private static JSObject genericFilter(JSContext cx, Object O, JSFunction callback, Object thisArg) throws Throwable {
			long     len    = toLength(O);
			JSObject result = speciesConstruct(cx, O, 0);
			long     to     = 0;
			for (long k = 0; k < len; k++) {
				if (hasProperty(O, k)) {
					Object kValue   = getProperty(O, k);
					Object selected = callback.call3(cx, thisArg, kValue, (double) k, O);
					if (JSOps.toBoolean(selected)) {
						createDataPropertyOrThrow(result, to++, kValue);
					}
				}
			}
			return result;
		}

		private static JSObject makeMethod(String name, int length, JSFunction fn) {
			return new JSBuiltinMethod(name, length, fn);
		}

		private static Object toObject(Object value) {
			if (value == null || value == JSUndefined.INSTANCE) {
				throw new RuntimeException("TypeError: Cannot convert undefined or null to object");
			}
			return value;
		}

		private static long toLength(Object obj) {
			if (obj instanceof JSArray arr) return arr.length();
			if (obj instanceof CharSequence seq) return seq.length();
			if (obj instanceof List<?> list) return list.size();
			if (obj instanceof JSObject jsObj) {
				Object lenVal = jsObj.get("length");
				if (lenVal == null || lenVal == JSUndefined.INSTANCE) return 0;
				double d = JSOps.toDouble(lenVal);
				if (Double.isNaN(d) || d <= 0) return 0;
				if (d >= 9007199254740991.0) return 9007199254740991L;
				return (long) d;
			}
			return 0;
		}

		/** ES2020 ToIntegerOrInfinity (saturating to long bounds for the ±Infinity cases). */
		private static long toIntegerOrInfinity(Object value) {
			double d = (value == null || value == JSUndefined.INSTANCE) ? 0.0 : JSOps.toDouble(value);
			if (Double.isNaN(d) || d == 0.0) return 0;
			if (d == Double.POSITIVE_INFINITY) return Long.MAX_VALUE;
			if (d == Double.NEGATIVE_INFINITY) return Long.MIN_VALUE;
			if (d >= 9.223372036854775807E18) return Long.MAX_VALUE;
			if (d <= -9.223372036854775808E18) return Long.MIN_VALUE;
			return (long) d;
		}

		/** ES2023 ComputeRelativeIndex: clamp a relative index into [0, len]. */
		private static long relativeIndex(long len, Object value) {
			long rel = toIntegerOrInfinity(value);
			if (rel == Long.MIN_VALUE) return 0;
			if (rel < 0) {
				if (rel < -len) return 0;
				return len + rel;
			}
			return Math.min(rel, len);
		}

		/** ArrayCreate(len): a fresh Array with the given length and no elements yet. */
		private static JSArray arrayCreate(long len) {
			JSArray arr = new JSArray();
			if (len > 0) arr.setLength((double) len);
			return arr;
		}

		/** copyWithin 单个位置：存在则 Set，不存在则 DeletePropertyOrThrow。 */
		private static void copyWithinElement(Object obj, long from, long to) {
			if (hasProperty(obj, from)) {
				setPropertyOrThrow(obj, to, getProperty(obj, from));
			} else {
				if (obj instanceof JSObject jsObj) {
					String key = String.valueOf(to);
					int    pid = SymbolTable.lookupId(key);
					if (pid != SymbolTable.NO_SYMBOL) {
						int off = jsObj.shape.getOffset(pid);
						if (off >= 0 && (jsObj.isDoubleSlot(off) || jsObj.getRawObjectSlot(off) != JSObject.NOT_FOUND)
						    && !jsObj.shape.isConfigurable(off)) {
							throw makeTypeError("Cannot delete property '" + key + "' of object");
						}
					}
					if (jsObj instanceof JSArray arr && arr.isElementsSealed()) {
						throw makeTypeError("Cannot delete property '" + key + "' of [object Array]");
					}
				}
				deleteProperty(obj, to);
			}
		}

		/** 与 Array.prototype.sort 一致的比较语义（默认按字符串 code unit 比较）。 */
		private static int sortCompare(JSContext cx, JSFunction cmp, Object a, Object b) {
			if (cmp == null) return JSOps.toStr(a).compareTo(JSOps.toStr(b));
			try {
				Object res = cmp.call2(cx, JSUndefined.INSTANCE, a, b);
				double d   = JSOps.toDouble(res);
				if (Double.isNaN(d) || d == 0.0) return 0;
				return d < 0 ? -1 : 1;
			} catch (Throwable t) {
				if (t instanceof RuntimeException re) throw re;
				throw new RuntimeException(t);
			}
		}

		private static boolean hasProperty(Object obj, long index) {
			if (obj instanceof JSArray arr) return arr.has(index);
			if (obj instanceof CharSequence seq) return index >= 0 && index < seq.length();
			if (obj instanceof List<?> list) return index >= 0 && index < list.size();
			if (obj instanceof JSObject jsObj) return jsObj.has(String.valueOf(index));
			return false;
		}

		private static Object getProperty(Object obj, long index) {
			if (obj instanceof JSArray arr) return arr.getElement(index);
			if (obj instanceof CharSequence seq) {
				return (index >= 0 && index < seq.length()) ? String.valueOf(seq.charAt((int) index)) : JSUndefined.INSTANCE;
			}
			if (obj instanceof List<?> list) {
				return (index >= 0 && index < list.size()) ? list.get((int) index) : JSUndefined.INSTANCE;
			}
			if (obj instanceof JSObject jsObj) return jsObj.get(String.valueOf(index));
			return JSUndefined.INSTANCE;
		}

		/**
		 * ES6 §7.3.6 CreateDataPropertyOrThrow(O, P, V):
		 * Defines an own {writable:true, enumerable:true, configurable:true} data property,
		 * throwing TypeError if O is non-extensible (for new property) or existing property is non-configurable.
		 */
		private static void createDataPropertyOrThrow(Object obj, long index, Object value) {
			if (obj instanceof JSArray arr) {
				if (arr.isExtensible() && arr.shape.propertyCount == 0) {
					arr.setElement(index, value);
					return;
				}
				String key = String.valueOf(index);
				int pid = SymbolTable.lookupId(key);
				if (pid != SymbolTable.NO_SYMBOL) {
					int off = arr.shape.getOffset(pid);
					if (off >= 0 && (arr.isDoubleSlot(off) || arr.getRawObjectSlot(off) != JSObject.NOT_FOUND)) {
						if (!arr.shape.isConfigurable(off)) {
							throw makeTypeError("Cannot redefine property: " + key);
						}
						arr.defineOwnDataProperty(key, value);
						return;
					}
				}
				if (arr.isElementsSealed()) {
					throw makeTypeError("Cannot redefine property: " + key);
				}
				if (!arr.isExtensible() && !arr.hasElement(index)) {
					throw makeTypeError("Cannot define property " + key + ", object is not extensible");
				}
				arr.setElement(index, value);
				return;
			}
			if (obj instanceof JSObject jsObj) {
				String key = String.valueOf(index);
				int pid = SymbolTable.id(key);
				int off = jsObj.shape.getOffset(pid);
				boolean exists = off >= 0 && (jsObj.isDoubleSlot(off) || jsObj.getRawObjectSlot(off) != JSObject.NOT_FOUND);
				if (exists) {
					if (!jsObj.shape.isConfigurable(off)) {
						throw makeTypeError("Cannot redefine property: " + key);
					}
				} else if (!jsObj.isExtensible()) {
					throw makeTypeError("Cannot define property " + key + ", object is not extensible");
				}
				jsObj.defineOwnDataProperty(key, value);
				return;
			}
			JSLinker.setIndex(obj, (int) index, value);
		}

		/** ES6 §7.3.3 Set(O, P, V, true): strict property write that throws TypeError on non-extensible / read-only / getter-only. */
		private static void setPropertyOrThrow(Object obj, long index, Object value) {
			if (obj instanceof JSArray arr) {
				if (arr.isElementsFrozen()) {
					throw makeTypeError("Cannot assign to read only property '" + index + "' of object '[object Array]'");
				}
				if (!arr.isExtensible() && !arr.hasElement(index)) {
					throw makeTypeError("Cannot add property " + index + ", object is not extensible");
				}
				arr.setElement(index, value);
			} else if (obj instanceof JSObject jsObj) {
				jsObj.putStrict(String.valueOf(index), value);
			} else {
				JSLinker.setIndex(obj, (int) index, value);
			}
		}

		private static void setLengthOrThrow(Object obj, long len) {
			if (obj instanceof JSArray arr) {
				if (arr.isLengthReadOnly()) {
					throw makeTypeError("Cannot assign to read only property 'length' of object '[object Array]'");
				}
				if (arr.length() != len) {
					arr.setLengthStrict(len);
				}
			} else if (obj instanceof JSObject jsObj) {
				jsObj.putStrict("length", (double) len);
			} else {
				JSLinker.setPropGeneric(obj, (double) len, "length");
			}
		}

		private static void setProperty(Object obj, long index, Object value) {
			if (obj instanceof JSArray arr) {
				arr.setElement(index, value);
			} else if (obj instanceof JSObject jsObj) {
				jsObj.put(String.valueOf(index), value);
			} else {
				JSLinker.setIndex(obj, (int) index, value);
			}
		}

		private static void setLength(Object obj, long len) {
			if (obj instanceof JSArray arr) {
				if (arr.length() != len) {
					arr.setLength(len);
				}
			} else if (obj instanceof JSObject jsObj) {
				jsObj.put("length", (double) len);
			} else {
				JSLinker.setPropGeneric(obj, (double) len, "length");
			}
		}

		private static void deleteProperty(Object obj, long index) {
			if (obj instanceof JSArray arr) {
				arr.deleteElement(index);
			} else if (obj instanceof JSObject jsObj) {
				jsObj.delete(String.valueOf(index));
			}
		}

		private static long appendConcatItem(JSObject result, Object item, long n) {
			boolean spreadable;
			if (item instanceof JSObject jo) {
				Object prop = jo.get(JSSymbol.IS_CONCAT_SPREADABLE);
				spreadable = (prop != JSUndefined.INSTANCE) ? JSOps.isTruthy(prop) : (item instanceof JSArray);
			} else {
				spreadable = false;
			}
			if (spreadable) {
				if (item instanceof JSArray arr) {
					long len = arr.length();
					for (long k = 0; k < len; k++) {
						if (arr.hasElement(k)) {
							createDataPropertyOrThrow(result, n, arr.getElement(k));
						}
						n++;
					}
				} else {
					long len = toLength(item);
					for (long k = 0; k < len; k++) {
						if (hasProperty(item, k)) {
							createDataPropertyOrThrow(result, n, getProperty(item, k));
						}
						n++;
					}
				}
			} else {
				createDataPropertyOrThrow(result, n, item);
				n++;
			}
			return n;
		}

		private static long flattenIntoArray(JSContext cx, JSObject target, Object source, int depth, long targetIndex) {
			long len = toLength(source);
			for (long k = 0; k < len; k++) {
				if (hasProperty(source, k)) {
					Object val = getProperty(source, k);
					if (depth > 0 && (val instanceof JSArray)) {
						targetIndex = flattenIntoArray(cx, target, val, depth - 1, targetIndex);
					} else {
						createDataPropertyOrThrow(target, targetIndex, val);
						targetIndex++;
					}
				}
			}
			return targetIndex;
		}

		public static class JSArrayIterator extends JSObject {
			public static final int KIND_VALUES  = 0;
			public static final int KIND_KEYS    = 1;
			public static final int KIND_ENTRIES = 2;

			private final Object  target;
			private final int     kind;
			private       long    index = 0;
			private       boolean done  = false;

			public JSArrayIterator(Object target) {
				this(target, KIND_VALUES);
			}

			public JSArrayIterator(Object target, int kind) {
				super(currentObjectPrototype());
				this.target = target;
				this.kind   = kind;
				put("next", makeMethod("next", 0, (cx, thisObj, args) -> {
					JSObject res = new JSObject();
					if (done) {
						res.put("value", JSUndefined.INSTANCE);
						res.put("done", Boolean.TRUE);
					} else {
						long len = toLength(target);
						if (index >= len) {
							done = true;
							res.put("value", JSUndefined.INSTANCE);
							res.put("done", Boolean.TRUE);
						} else {
							long idx = index;
							index++;
							if (kind == KIND_KEYS) {
								res.put("value", (double) idx);
							} else if (kind == KIND_ENTRIES) {
								res.put("value", JSArray.fromElements(new Object[]{(double) idx, getProperty(target, idx)}));
							} else {
								res.put("value", getProperty(target, idx));
							}
							res.put("done", Boolean.FALSE);
						}
					}
					return res;
				}));
				put(JSSymbol.ITERATOR, makeMethod("[Symbol.iterator]", 0, (cx, thisObj, args) -> this));
			}
		}

		public static class JSStringIterator extends JSObject {
			private final String  str;
			private       int     index = 0;
			private       boolean done  = false;

			public JSStringIterator(String str) {
				super(currentObjectPrototype());
				this.str = str;
				put("next", makeMethod("next", 0, (cx, thisObj, args) -> {
					JSObject res = new JSObject();
					if (index >= str.length() || done) {
						done = true;
						res.put("value", JSUndefined.INSTANCE);
						res.put("done", Boolean.TRUE);
					} else {
						int    cp = Character.codePointAt(str, index);
						String ch = new String(Character.toChars(cp));
						index += Character.charCount(cp);
						res.put("value", ch);
						res.put("done", Boolean.FALSE);
					}
					return res;
				}));
				put(JSSymbol.ITERATOR, makeMethod("[Symbol.iterator]", 0, (cx, thisObj, args) -> this));
			}
		}
	}

	public long rawReturnBits;

	public final double getReturnDouble() {
		return Double.longBitsToDouble(rawReturnBits);
	}
	public final int getReturnInt() {
		return (int) rawReturnBits;
	}

	public static final ThreadLocal<JSContext> CURRENT = new ThreadLocal<>();

	public static JSContext current() {
		return CURRENT.get();
	}

	private ArrayDeque<Runnable> microtaskQueue = new ArrayDeque<>();
	private ArrayDeque<Runnable> drainQueue     = new ArrayDeque<>();
	private final   Object       microtaskLock  = new Object();
	private volatile boolean     hasMicrotasks  = false;
	private boolean              isDraining     = false;
	private int                  microtaskWaiters = 0;

	public void queueMicrotask(Runnable task) {
		if (task == null) return;
		synchronized (microtaskLock) {
			microtaskQueue.add(task);
			hasMicrotasks = true;
			if (microtaskWaiters > 0) {
				microtaskLock.notifyAll();
			}
		}
	}

	public void waitForMicrotasksOrDone(BooleanSupplier isDone) throws InterruptedException {
		synchronized (microtaskLock) {
			if (hasMicrotasks || isDone.getAsBoolean()) return;
			microtaskWaiters++;
			try {
				while (!hasMicrotasks && !isDone.getAsBoolean()) {
					microtaskLock.wait();
				}
			} finally {
				microtaskWaiters--;
			}
		}
	}

	public void notifyMicrotaskWaiters() {
		synchronized (microtaskLock) {
			if (microtaskWaiters > 0) {
				microtaskLock.notifyAll();
			}
		}
	}

	public void drainMicrotasks() {
		if (!hasMicrotasks || isDraining) return;
		drainMicrotasksSlow();
	}

	private void drainMicrotasksSlow() {
		isDraining = true;
		JSContext old = CURRENT.get();
		CURRENT.set(this);
		try {
			while (true) {
				ArrayDeque<Runnable> local;
				synchronized (microtaskLock) {
					if (microtaskQueue.isEmpty()) {
						hasMicrotasks = false;
						break;
					}
					local = microtaskQueue;
					microtaskQueue = drainQueue;
					drainQueue = local;
				}

				while (!local.isEmpty()) {
					Runnable task = local.poll();
					try {
						task.run();
					} catch (Throwable ignored) {
					}
				}
			}
		} finally {
			isDraining = false;
			CURRENT.set(old);
		}
	}

	public JSContext() {
		// 100% 零成本实例化：按需懒加载所有 Built-in 对象，首调 0 类加载突发
		if (CONTEXT_COUNT.incrementAndGet() > 1 && !multipleContextsCreated) {
			multipleContextsCreated = true;
		}
	}

	public static class LazyBuiltins {
		public static final JSObject            OBJECT_PROTOTYPE  = LazyObject.OBJECT_PROTOTYPE;
		public static final JSObject            ARRAY_PROTOTYPE   = LazyArray.ARRAY_PROTOTYPE;
		public static final JSObjectConstructor OBJECT            = LazyObject.OBJECT;
		public static final JSArrayConstructor  ARRAY             = LazyArray.ARRAY;
		public static final JSObject            CONSOLE           = LazyConsole.CONSOLE;
		public static final JSObject            MATH              = LazyMath.MATH;
		public static final JSFunction          PRINT             = LazyMisc.PRINT;
		public static final JSFunction          IMPORT_CLASS      = LazyMisc.IMPORT_CLASS;
		public static final JSFunction          IMPORT_PACKAGE    = LazyMisc.IMPORT_PACKAGE;
		public static final JSFunction          IMPORT_PACKAGES   = LazyMisc.IMPORT_PACKAGE;
		public static final JSObject            PACKAGES          = LazyMisc.PACKAGES;
		public static final JSFunction          REGEXP            = LazyMisc.REGEXP;
		public static final JSObject            JAVA              = LazyMisc.JAVA;
		public static final JSObject            JAVA_PKG          = LazyMisc.JAVA_PKG;
		public static final JSObject            JAVAX_PKG         = LazyMisc.JAVAX_PKG;
		public static final JSObject            ERROR             = LazyErrors.ERROR;
		public static final JSObject            TYPE_ERROR        = LazyErrors.TYPE_ERROR;
		public static final JSObject            RANGE_ERROR       = LazyErrors.RANGE_ERROR;
		public static final JSObject            SYNTAX_ERROR      = LazyErrors.SYNTAX_ERROR;
		public static final JSObject            REFERENCE_ERROR   = LazyErrors.REFERENCE_ERROR;
		public static final JSObject            URI_ERROR         = LazyErrors.URI_ERROR;
		public static final JSObject            EVAL_ERROR        = LazyErrors.EVAL_ERROR;
		public static final JSObject            PROMISE_PROTOTYPE = LazyPromise.PROMISE_PROTOTYPE;
		public static final JSObject            PROMISE           = LazyPromise.PROMISE;
		public static final JSFunction          QUEUE_MICROTASK   = LazyPromise.QUEUE_MICROTASK;
		public static final JSObject            JSON              = JSJSON.JSON;
		public static final JSFunction          PARSE_INT         = LazyMisc.PARSE_INT;
		public static final JSFunction          PARSE_FLOAT       = LazyMisc.PARSE_FLOAT;
		public static final JSFunction          IS_NAN            = LazyMisc.IS_NAN;
		public static final JSFunction          IS_FINITE         = LazyMisc.IS_FINITE;
		public static final JSFunction          EVAL              = LazyMisc.EVAL;
	}

	public static JSOps.JSException makeTypeError(String message) {
		ensureNeutralLazyInit(LazyErrors.class);
		return new JSOps.JSException(LazyErrors.createErrorInstance(currentTypeErrorCtor(), message));
	}

	public static JSOps.JSException makeRangeError(String message) {
		ensureNeutralLazyInit(LazyErrors.class);
		return new JSOps.JSException(LazyErrors.createErrorInstance(currentRangeErrorCtor(), message));
	}

	public static JSOps.JSException makeError(String message) {
		ensureNeutralLazyInit(LazyErrors.class);
		return new JSOps.JSException(LazyErrors.createErrorInstance(currentErrorCtor(), message));
	}

	public static JSOps.JSException makeSyntaxError(String message) {
		ensureNeutralLazyInit(LazyErrors.class);
		return new JSOps.JSException(LazyErrors.createErrorInstance(currentSyntaxErrorCtor(), message));
	}

	public static class LazyErrors {
		public static final JSObject ERROR           = createErrorConstructor("Error");
		public static final JSObject TYPE_ERROR      = createErrorConstructor("TypeError");
		public static final JSObject RANGE_ERROR     = createErrorConstructor("RangeError");
		public static final JSObject SYNTAX_ERROR    = createErrorConstructor("SyntaxError");
		public static final JSObject REFERENCE_ERROR = createErrorConstructor("ReferenceError");
		public static final JSObject URI_ERROR       = createErrorConstructor("URIError");
		public static final JSObject EVAL_ERROR      = createErrorConstructor("EvalError");

		/**
		 * V8-compatible statics that live on the Error constructor only (not on TypeError etc.).
		 * Must be installed on every per-realm Error constructor after context isolation; the
		 * static {@link #ERROR} instance is only the fallback used when no context is current.
		 */
		/** 判断对象原型链上是否存在 name/message/toString 形态的 Error 原型（Error.isError 兜底）。 */
		private static boolean isErrorPrototypeChain(JSObject obj) {
			for (JSObject current = obj.getPrototype(); current != null; current = current.getPrototype()) {
				Object name = current.get("name");
				if (name != JSUndefined.INSTANCE && name != null && current.hasOwnProperty("message")
				 && current.hasOwnProperty("toString")) {
					return true;
				}
			}
			return false;
		}

		static void installErrorStatics(JSObject ctor) {
			// ES2025 Error.isError(arg)（含跨 realm 的 Error 实例判定）
			ctor.put("isError", makeMethod("isError", 1, (cx, thisObj, args) -> {
				Object value = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(value instanceof JSObject obj)) return Boolean.FALSE;
				String tag = JSOps.toStr(obj.get(JSSymbol.TO_STRING_TAG.getKey()));
				if ("Error".equals(tag)) return Boolean.TRUE;
				return obj.hasOwnProperty("message") && obj.getPrototype() != null
				 && obj.getPrototype().hasOwnProperty("toString")
				 && isErrorPrototypeChain(obj);
			}));
			ctor.put("captureStackTrace", makeMethod("captureStackTrace", 2, (cx, thisObj, args) -> {
				if (args.length > 0 && args[0] instanceof JSObject target) {
					Object ctorOpt = args.length > 1 ? args[1] : null;
					JSStackTrace.captureStackTrace(target, ctorOpt);
				}
				return JSUndefined.INSTANCE;
			}));
			ctor.put("stackTraceLimit", JSStackTrace.DEFAULT_STACK_TRACE_LIMIT);
		}

		public static JSObject createErrorInstance(JSObject constructor, String message) {
			try {
				if (constructor instanceof JSFunction fn) {
					Object res = fn.call(null, null, new Object[]{message});
					if (res instanceof JSObject o) return o;
				}
			} catch (Throwable ignored) { }
			JSObject err = new JSObject();
			err.put("message", message);
			return err;
		}

		public static JSObject createErrorConstructor(String errorName) {
			JSObject proto;
			if (!"Error".equals(errorName)) {
				Object errProto = currentErrorCtor().get("prototype");
				proto = (errProto instanceof JSObject ep) ? new JSObject(ep) : new JSObject();
			} else {
				proto = new JSObject();
			}
			proto.put("name", errorName);
			proto.put("message", "");
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSObject o) {
					Object n       = o.get("name");
					Object m       = o.get("message");
					String nameStr = (n != JSUndefined.INSTANCE && n != null) ? JSOps.toStr(n) : errorName;
					String msgStr  = (m != JSUndefined.INSTANCE && m != null) ? JSOps.toStr(m) : "";
					return msgStr.isEmpty() ? nameStr : nameStr + ": " + msgStr;
				}
				return errorName;
			}));

			class JSErrorConstructor extends JSObject implements JSFunction {
				public JSErrorConstructor() {
					super(currentFunctionPrototype());
					put("prototype", proto);
					put("name", errorName);
					put("length", 1);
					proto.put("constructor", this);
				}

				@Override
				public JSObject getPrototype() {
					JSObject p = super.getPrototype();
					return (p != null && !p.isObjectPrototype()) ? p : currentFunctionPrototype();
				}

				@Override
				public String toString() {
					return "function " + errorName + "() { [native code] }";
				}

				@Override
				public Object call(JSContext cx, Object thisObj, Object[] args) {
					JSObject err = (thisObj instanceof JSObject o && o.getPrototype() == proto) ? o : new JSObject(proto);
					err.put("name", errorName);
					if (args.length > 0 && args[0] != JSUndefined.INSTANCE && args[0] != null) {
						err.put("message", JSOps.toStr(args[0]));
					} else {
						err.put("message", "");
					}
					JSStackTrace.attach(err, new Throwable(), 1);
					return err;
				}
			}

			JSErrorConstructor ctor = new JSErrorConstructor();
			if ("Error".equals(errorName)) installErrorStatics(ctor);
			return ctor;
		}
	}

	// Annex B B.2.4 遗留 RegExp 静态属性状态（每 realm 一份）
	String legacyRegExpInput = "";
	String legacyRegExpLastMatch = "";
	String legacyRegExpLastParen = "";
	String legacyRegExpLeftContext = "";
	String legacyRegExpRightContext = "";
	final String[] legacyRegExpParens = new String[10];

	/** 由 JSRegExp.exec 在成功匹配后更新遗留静态属性状态。 */
	public static void updateLegacyRegExpState(java.util.regex.Matcher matcher, String input) {
		JSContext cx = CURRENT.get();
		if (cx == null) return;
		cx.legacyRegExpInput = input;
		cx.legacyRegExpLastMatch = matcher.group();
		int start = matcher.start();
		int end = matcher.end();
		cx.legacyRegExpLeftContext = input.substring(0, Math.min(start, input.length()));
		cx.legacyRegExpRightContext = input.substring(Math.min(end, input.length()));
		String lastParen = "";
		int groupCount = matcher.groupCount();
		for (int i = 1; i <= 9; i++) {
			String value = i <= groupCount ? matcher.group(i) : null;
			cx.legacyRegExpParens[i] = value != null ? value : "";
			if (i <= groupCount && value != null) lastParen = value;
		}
		cx.legacyRegExpLastParen = lastParen;
	}

	public static class JSProxy extends JSObject {
		public Object  target;
		public Object  handler;
		public boolean revoked;

		public JSProxy(Object target, Object handler) {
			super(currentObjectPrototype());
			this.target = target;
			this.handler = handler;
		}

		//region 基础工具

		JSObject handlerObject() { return handler instanceof JSObject h ? h : null; }
		JSObject targetObject() { return target instanceof JSObject t ? t : null; }

		Object trapValue(String name) {
			JSObject h = handlerObject();
			return h != null ? h.get(name) : JSUndefined.INSTANCE;
		}

		JSFunction trapMethod(String name) {
			Object value = trapValue(name);
			if (value == null || value == JSUndefined.INSTANCE) return null;
			if (!(value instanceof JSFunction fn)) {
				throw makeTypeError("Proxy trap '" + name + "' is not a function");
			}
			return fn;
		}

		static Object callTrap(JSFunction trapFn, Object thisArg, Object[] args) {
			try {
				return trapFn.call(JSContext.current(), thisArg, args);
			} catch (RuntimeException | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		}

		static JSObject targetOwnDescriptor(JSObject targetObj, Object propKey) {
			Object desc = LazyObject.getOwnPropertyDescriptorCore(null, targetObj, propKey);
			return desc instanceof JSObject o ? o : null;
		}

		private static boolean descField(JSObject desc, String field) {
			return desc != null && JSOps.toBoolean(desc.get(field));
		}

		private static Object descValue(JSObject desc, String field) {
			return desc != null ? desc.get(field) : JSUndefined.INSTANCE;
		}

		private static boolean isDataDescriptor(JSObject desc) {
			return desc != null && (desc.hasOwnProperty("value") || desc.hasOwnProperty("writable"));
		}

		private static boolean isAccessorDescriptor(JSObject desc) {
			return desc != null && (desc.hasOwnProperty("get") || desc.hasOwnProperty("set"));
		}

		static JSArray argsToArray(Object[] args) {
			JSArray array = new JSArray();
			for (Object arg : args) array.push(arg);
			return array;
		}

		private static Object[] arrayLikeToArray(Object value) {
			return createListFromArrayLike(value, false);
		}

		private static boolean isObjectLike(Object value) {
			return value instanceof JSObject || value instanceof JSBridgedObject;
		}

		//endregion
		//region [[GetPrototypeOf]] / [[SetPrototypeOf]] / [[IsExtensible]] / [[PreventExtensions]]

		@Override
		public boolean setPrototypeOfChecked(JSObject prototype) {
			if (revoked) throw makeTypeError("Cannot perform 'setPrototypeOf' on a revoked proxy");
			JSObject handlerObj = handlerObject();
			Object trap = handlerObj != null ? handlerObj.get("setPrototypeOf") : JSUndefined.INSTANCE;
			JSObject targetObj = targetObject();
			if (trap == null || trap == JSUndefined.INSTANCE) {
				return targetObj != null && targetObj.setPrototypeOfChecked(prototype);
			}
			if (!(trap instanceof JSFunction trapFn)) {
				throw makeTypeError("Proxy setPrototypeOf trap is not callable");
			}
			boolean result = JSOps.toBoolean(callTrap(trapFn, handlerObj, new Object[]{ target, prototype }));
			if (!result) return false;
			if (targetObj != null && isExtensibleOrdinary(targetObj)) return true;
			JSObject targetProto = targetObj == null ? null : getPrototypeOfOrdinary(targetObj);
			if (prototype == targetProto) return true;
			throw makeTypeError("Proxy setPrototypeOf invariant violated: non-extensible target with different prototype");
		}

		@Override
		public void setPrototype(JSObject prototype) {
			setPrototypeOfChecked(prototype);
		}

		/** target.[[GetPrototypeOf]]（target 本身是 proxy 时需运行其 getPrototypeOf trap）。 */
		static JSObject getPrototypeOfOrdinary(JSObject obj) {
			if (obj instanceof JSProxy proxy) return proxy.getPrototypeOfTrap();
			return obj.getPrototype();
		}

		/** target.[[IsExtensible]]（target 本身是 proxy 时需运行其 isExtensible trap）。 */
		static boolean isExtensibleOrdinary(JSObject obj) {
			if (obj instanceof JSProxy proxy) return proxy.isExtensibleTrap();
			return obj.isExtensible();
		}

		/** Proxy [[GetPrototypeOf]]。 */
		public JSObject getPrototypeOfTrap() {
			if (revoked) throw makeTypeError("Cannot perform 'getPrototypeOf' on a revoked proxy");
			JSFunction trapFn = trapMethod("getPrototypeOf");
			if (trapFn != null) {
				Object result = callTrap(trapFn, handlerObject(), new Object[]{ target });
				if (result == null || result == JSUndefined.INSTANCE) {
					if (target instanceof JSObject t && !isExtensibleOrdinary(t)) {
						throw makeTypeError("Proxy getPrototypeOf trap returned null for non-extensible target");
					}
					return null;
				}
				if (!(result instanceof JSObject resultObj)) {
					throw makeTypeError("Proxy getPrototypeOf trap must return an object or null");
				}
				if (target instanceof JSObject t && !isExtensibleOrdinary(t)) {
					JSObject targetProto = getPrototypeOfOrdinary(t);
					if (targetProto != resultObj) {
						throw makeTypeError("Proxy getPrototypeOf invariant violated for non-extensible target");
					}
				}
				return resultObj;
			}
			return target instanceof JSObject t ? getPrototypeOfOrdinary(t) : null;
		}

		@Override
		public JSObject getPrototype() { return getPrototypeOfTrap(); }

		@Override
		public boolean isExtensible() { return isExtensibleTrap(); }

		/** 转发 [[PreventExtensions]] 到 target（target 为 proxy 时递归运行其 trap）。 */
		static void preventExtensionsOrdinary(JSObject obj) {
			if (obj instanceof JSProxy proxy) proxy.preventExtensions();
			else obj.preventExtensions();
		}

		@Override
		public boolean preventExtensionsChecked() {
			if (revoked) throw makeTypeError("Cannot perform 'preventExtensions' on a revoked proxy");
			JSFunction trapFn = trapMethod("preventExtensions");
			if (trapFn != null) {
				boolean result = JSOps.toBoolean(callTrap(trapFn, handlerObject(), new Object[]{ target }));
				if (!result) return false;
				if (target instanceof JSObject t && isExtensibleOrdinary(t)) {
					throw makeTypeError("Proxy preventExtensions invariant violated: target is still extensible");
				}
				return true;
			}
			if (target instanceof JSObject t) preventExtensionsOrdinary(t);
			if (target instanceof JSObject t && isExtensibleOrdinary(t)) {
				throw makeTypeError("Proxy preventExtensions invariant violated: target is still extensible");
			}
			return true;
		}

		@Override
		public void preventExtensions() {
			preventExtensionsChecked();
		}

		/** Proxy [[IsExtensible]]。 */
		public boolean isExtensibleTrap() {
			if (revoked) throw makeTypeError("Cannot perform 'isExtensible' on a revoked proxy");
			JSFunction trapFn = trapMethod("isExtensible");
			if (trapFn != null) {
				boolean result = JSOps.toBoolean(callTrap(trapFn, handlerObject(), new Object[]{ target }));
				boolean actual = target instanceof JSObject t && isExtensibleOrdinary(t);
				if (result != actual) {
					throw makeTypeError("Proxy isExtensible trap result does not match target");
				}
				return result;
			}
			return target instanceof JSObject t && isExtensibleOrdinary(t);
		}

		//endregion
		//region [[Get]] / [[Has]]

		private Object proxyGet(String key, Object receiver) {
			if (revoked) throw makeTypeError("Cannot perform 'get' on a revoked proxy");
			JSFunction trap = trapMethod("get");
			if (trap == null) {
				JSObject targetObj = targetObject();
				if (targetObj == null) return super.get(key, receiver);
				// JSArray/JSRegExp 的虚拟属性通过 1 参 get 覆盖实现（length/lastIndex 等）
				if (targetObj instanceof JSArray || targetObj instanceof JSRegExp) return targetObj.get(key);
				return targetObj.get(key, receiver);
			}
			Object result = callTrap(trap, handlerObject(), new Object[]{ target, key, receiver });
			if (target instanceof JSObject t) {
				JSObject td = targetOwnDescriptor(t, key);
				if (td != null && !descField(td, "configurable")) {
					if (isDataDescriptor(td) && !descField(td, "writable")
					 && !JSOps.sameValue(result, descValue(td, "value"))) {
						throw makeTypeError("Proxy get invariant violated for non-configurable non-writable property");
					}
					if (isAccessorDescriptor(td) && descValue(td, "get") == JSUndefined.INSTANCE
					 && result != JSUndefined.INSTANCE) {
						throw makeTypeError("Proxy get invariant violated for non-configurable accessor without getter");
					}
				}
			}
			return result;
		}

		@Override public Object get(String key) { return proxyGet(key, this); }

		@Override public Object get(String key, Object receiver) { return proxyGet(key, receiver); }

		@Override
		public Object get(int propId, Object receiver) {
			String name = SymbolTable.name(propId);
			if (name != null) return proxyGet(name, receiver);
			if (revoked) throw makeTypeError("Cannot perform 'get' on a revoked proxy");
			return target instanceof JSObject jo ? jo.get(propId, receiver) : super.get(propId, receiver);
		}

		private boolean proxyHas(String name) {
			if (revoked) throw makeTypeError("Cannot perform 'has' on a revoked proxy");
			JSFunction trap = trapMethod("has");
			if (trap == null) {
				return target instanceof JSObject jo && jo.has(name);
			}
			boolean result = JSOps.toBoolean(callTrap(trap, handlerObject(), new Object[]{ target, name }));
			if (!result && target instanceof JSObject t) {
				JSObject td = targetOwnDescriptor(t, name);
				if (td != null && (!descField(td, "configurable") || !isExtensibleOrdinary(t))) {
					throw makeTypeError("Proxy has invariant violated: non-configurable or non-extensible target property hidden");
				}
			}
			return result;
		}

		@Override
		public boolean has(int propId) {
			String name = SymbolTable.name(propId);
			if (name != null) return proxyHas(name);
			if (revoked) throw makeTypeError("Cannot perform 'has' on a revoked proxy");
			return target instanceof JSObject jo && jo.has(propId);
		}

		@Override public boolean has(String key) { return proxyHas(key); }

		//endregion
		//region [[Set]] / [[Delete]]

		@Override
		public boolean setChecked(String key, Object value, Object receiver) {
			if (revoked) throw makeTypeError("Cannot perform 'set' on a revoked proxy");
			JSFunction trap = trapMethod("set");
			if (trap == null) {
				JSObject targetObj = targetObject();
				if (targetObj == null) return false;
				return ordinarySetWithReceiver(targetObj, key, value, receiver);
			}
			boolean result = JSOps.toBoolean(callTrap(trap, handlerObject(), new Object[]{ target, key, value, receiver }));
			if (!result) return false;
			if (target instanceof JSObject t) {
				JSObject td = targetOwnDescriptor(t, key);
				if (td != null && !descField(td, "configurable")) {
					if (isDataDescriptor(td) && !descField(td, "writable")
					 && !JSOps.sameValue(value, descValue(td, "value"))) {
						throw makeTypeError("Proxy set invariant violated for non-configurable non-writable property");
					}
					if (isAccessorDescriptor(td) && descValue(td, "set") == JSUndefined.INSTANCE) {
						throw makeTypeError("Proxy set invariant violated for non-configurable accessor without setter");
					}
				}
			}
			return true;
		}

		/** OrdinarySet(O, P, V, Receiver)（10.1.9.2）：原型链访问器 setter 用 Receiver 作为 this。 */
		boolean ordinarySetWithReceiver(JSObject obj, String key, Object value, Object receiver) {
			JSObject own = targetOwnDescriptor(obj, key);
			if (own == null) {
				JSObject parent = obj.internalGetPrototype();
				if (parent == null) {
					// 默认 writable data descriptor
					own = new JSObject();
					own.put("writable", Boolean.TRUE);
				} else if (parent instanceof JSProxy parentProxy) {
					return parentProxy.setChecked(key, value, receiver);
				} else {
					return ordinarySetWithReceiver(parent, key, value, receiver);
				}
			}
			if (isAccessorDescriptor(own)) {
				Object setter = descValue(own, "set");
				if (setter == JSUndefined.INSTANCE || setter == null) return false;
				if (!(setter instanceof JSFunction setterFn)) return false;
				try {
					setterFn.call(JSContext.current(), receiver, new Object[]{ value });
				} catch (RuntimeException | Error e) {
					throw e;
				} catch (Throwable t) {
					throw new RuntimeException(t);
				}
				return true;
			}
			if (!descField(own, "writable")) return false;
			if (!(receiver instanceof JSObject rec)) return false;
			JSObject existing = targetOwnDescriptor(rec, key);
			if (existing == null) {
				JSObject desc = new JSObject();
				desc.put("value", value);
				desc.put("writable", Boolean.TRUE);
				desc.put("enumerable", Boolean.TRUE);
				desc.put("configurable", Boolean.TRUE);
				if (rec instanceof JSProxy recProxy) return recProxy.definePropertyTrap(key, desc);
				LazyObject.definePropertyCore(null, rec, key, desc);
				return true;
			}
			if (isAccessorDescriptor(existing) || !descField(existing, "writable")) return false;
			JSObject desc = new JSObject();
			desc.put("value", value);
			if (rec instanceof JSProxy recProxy) return recProxy.definePropertyTrap(key, desc);
			LazyObject.definePropertyCore(null, rec, key, desc);
			return true;
		}

		@Override public void put(int propId, Object value) {
			String name = SymbolTable.name(propId);
			if (name == null) { super.put(propId, value); return; }
			setChecked(name, value, this);
		}

		@Override public void putStrict(String key, Object value) {
			if (!setChecked(key, value, this)) {
				throw makeTypeError("Cannot assign to read only property '" + key + "' of proxy");
			}
		}

		@Override public void putStrict(int propId, Object value) {
			String name = SymbolTable.name(propId);
			if (name == null) { super.putStrict(propId, value); return; }
			putStrict(name, value);
		}

		@Override public void putDoubleStrict(int propId, double value) {
			String name = SymbolTable.name(propId);
			if (name == null) { super.putDoubleStrict(propId, value); return; }
			putStrict(name, value);
		}

		@Override
		public boolean deleteChecked(String key) {
			if (revoked) throw makeTypeError("Cannot perform 'delete' on a revoked proxy");
			JSFunction trap = trapMethod("deleteProperty");
			if (trap == null) {
				return target instanceof JSObject t && t.deleteChecked(key);
			}
			boolean result = JSOps.toBoolean(callTrap(trap, handlerObject(), new Object[]{ target, key }));
			if (!result) return false;
			if (target instanceof JSObject t) {
				JSObject td = targetOwnDescriptor(t, key);
				if (td != null) {
					if (!descField(td, "configurable")) {
						throw makeTypeError("Proxy deleteProperty invariant violated: property is non-configurable");
					}
					if (!isExtensibleOrdinary(t)) {
						throw makeTypeError("Proxy deleteProperty invariant violated: target is non-extensible");
					}
				}
			}
			return true;
		}

		@Override public void delete(int propId) {
			String name = SymbolTable.name(propId);
			if (name != null) deleteChecked(name);
			else super.delete(propId);
		}

		@Override public void delete(String key) { deleteChecked(key); }

		//endregion
		//region [[OwnPropertyKeys]] / [[GetOwnProperty]] / [[DefineOwnProperty]]

		/** ownKeys trap 结果（JSArray，元素为 String 或 JSSymbol），含完整性不变量校验。 */
		JSArray ownKeysTrapArray() {
			if (revoked) throw makeTypeError("Cannot perform 'ownKeys' on a revoked proxy");
			JSFunction trap = trapMethod("ownKeys");
			JSArray  result;
			if (trap == null) {
				result = new JSArray();
				if (target instanceof JSObject t) {
					for (Object key : ordinaryOwnKeys(t)) result.push(key);
				}
				return result;
			}
			Object trapResult = callTrap(trap, handlerObject(), new Object[]{ target });
			Object[] keys = arrayLikeToArray(trapResult);
			result = new JSArray();
			java.util.Set<Object> seen = new java.util.HashSet<>();
			for (Object key : keys) {
				if (!(key instanceof String) && !(key instanceof JSSymbol)) {
					throw makeTypeError("Proxy ownKeys trap must return only strings and symbols");
				}
				if (!seen.add(key)) throw makeTypeError("Proxy ownKeys trap returned duplicate keys");
				result.push(key);
			}
			if (target instanceof JSObject t) {
				boolean extensible = isExtensibleOrdinary(t);
				java.util.Set<Object> trapKeys = seen;
				for (String key : LazyObject.orderedPropertyKeys(t, false)) {
					JSObject td = targetOwnDescriptor(t, key);
					if (td != null && (!extensible || !descField(td, "configurable")) && !trapKeys.contains(key)) {
						throw makeTypeError("Proxy ownKeys invariant violated: missing target key " + key);
					}
				}
				for (String key : t.getOwnPropertyNames()) {
					// 非可扩展 target：trap 不得报告 target 上不存在的 key
				}
				if (!extensible) {
					for (Object key : keys) {
						JSObject td = targetOwnDescriptor(t, key);
						if (td == null) throw makeTypeError("Proxy ownKeys invariant violated: new key on non-extensible target");
					}
				}
			}
			return result;
		}

		/** 普通对象/数组的 OrdinaryOwnPropertyKeys（整数索引升序，其余按创建顺序，最后 symbol）。 */
		static java.util.List<Object> ordinaryOwnKeys(JSObject obj) {
			if (obj instanceof JSProxy proxy) {
				java.util.List<Object> keys = new java.util.ArrayList<>();
				for (Object key : proxy.ownKeysTrapArray().toArray()) keys.add(key);
				return keys;
			}
			java.util.List<Object> out = new java.util.ArrayList<>();
			if (obj instanceof JSArray arr) {
				long len = arr.length();
				for (long i = 0; i < len; i++) {
					if (arr.hasElement(i)) out.add(Long.toString(i));
				}
			}
			for (String key : LazyObject.orderedPropertyKeys(obj, false)) {
				Long index = JSArray.parseIndex(key);
				if (obj instanceof JSArray && index != null) continue;
				out.add(key);
			}
			for (JSSymbol sym : obj.getOwnPropertySymbols()) out.add(sym);
			return out;
		}

		@Override
		public java.util.Set<String> keys() {
			java.util.Set<String> out = new java.util.LinkedHashSet<>();
			for (Object key : ownKeysTrapArray().toArray()) {
				if (!(key instanceof String name)) continue;
				Object desc = getOwnPropertyDescriptorTrap(name);
				if (desc instanceof JSObject d && descField(d, "enumerable")) out.add(name);
			}
			return out;
		}

		@Override
		public java.util.Set<String> getOwnPropertyNames() {
			java.util.Set<String> out = new java.util.LinkedHashSet<>();
			for (Object key : ownKeysTrapArray().toArray()) {
				if (key instanceof String name) out.add(name);
			}
			return out;
		}

		@Override
		public java.util.List<JSSymbol> getOwnPropertySymbols() {
			java.util.List<JSSymbol> out = new java.util.ArrayList<>();
			for (Object key : ownKeysTrapArray().toArray()) {
				if (key instanceof JSSymbol sym) out.add(sym);
			}
			return out;
		}

		/** [[GetOwnProperty]]（gOPD trap + 完整性不变量）。 */
		public Object getOwnPropertyDescriptorTrap(Object propKey) {
			if (revoked) throw makeTypeError("Cannot perform 'getOwnPropertyDescriptor' on a revoked proxy");
			JSFunction trap = trapMethod("getOwnPropertyDescriptor");
			String key = propKey instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(propKey);
			if (trap == null) {
				return target instanceof JSObject t
				 ? LazyObject.getOwnPropertyDescriptorCore(null, t, propKey)
				 : JSUndefined.INSTANCE;
			}
			Object result = callTrap(trap, handlerObject(), new Object[]{ target, key });
			JSObject targetObj = targetObject();
			JSObject td = targetObj != null ? targetOwnDescriptor(targetObj, propKey) : null;
			boolean targetExtensible = targetObj != null && isExtensibleOrdinary(targetObj);
			if (result == JSUndefined.INSTANCE) {
				if (td != null && (!descField(td, "configurable") || !targetExtensible)) {
					throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: existing non-configurable property reported undefined");
				}
				return JSUndefined.INSTANCE;
			}
			if (result == null || !(result instanceof JSObject descObj)) {
				throw makeTypeError("Proxy getOwnPropertyDescriptor trap must return an object or undefined");
			}
			JSObject complete = new JSObject();
			boolean hasGet = descObj.has("get");
			boolean hasSet = descObj.has("set");
			boolean hasValue = descObj.has("value");
			boolean hasWritable = descObj.has("writable");
			boolean accessor = hasGet || hasSet;
			if (accessor && (hasValue || hasWritable)) {
				throw makeTypeError("Proxy getOwnPropertyDescriptor trap returned an invalid descriptor");
			}
			if (accessor) {
				Object getter = hasGet ? descObj.get("get") : JSUndefined.INSTANCE;
				Object setter = hasSet ? descObj.get("set") : JSUndefined.INSTANCE;
				if (getter != JSUndefined.INSTANCE && !(getter instanceof JSFunction)) {
					throw makeTypeError("Proxy getOwnPropertyDescriptor trap returned an invalid getter");
				}
				if (setter != JSUndefined.INSTANCE && !(setter instanceof JSFunction)) {
					throw makeTypeError("Proxy getOwnPropertyDescriptor trap returned an invalid setter");
				}
				complete.put("get", getter);
				complete.put("set", setter);
			} else {
				complete.put("value", hasValue ? descObj.get("value") : JSUndefined.INSTANCE);
				complete.put("writable", hasWritable && JSOps.toBoolean(descObj.get("writable")));
			}
			complete.put("enumerable", descObj.has("enumerable") && JSOps.toBoolean(descObj.get("enumerable")));
			complete.put("configurable", descObj.has("configurable") && JSOps.toBoolean(descObj.get("configurable")));
			boolean resultConfigurable = descField(complete, "configurable");
			// 22. resultDesc 不可配置时：targetDesc 必须存在且不可配置
			if (!resultConfigurable) {
				if (td == null || descField(td, "configurable")) {
					throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: non-configurable result for configurable/absent target property");
				}
			}
			// 17.b: 结果为不可配置且不可写，而 targetDesc 可写 -> TypeError
			if (td != null && !resultConfigurable && descField(td, "configurable") == false
			 && isDataDescriptor(td) && descField(td, "writable")
			 && complete.hasOwnProperty("writable") && !descField(complete, "writable")) {
				throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: non-configurable non-writable result for writable target property");
			}
			// 17. targetDesc 不可配置时，结果不得放宽不可配置属性
			if (td != null && !descField(td, "configurable")) {
				if (isDataDescriptor(td)) {
					if (!descField(td, "writable")) {
						if (descField(complete, "writable")) {
							throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: writable mismatch");
						}
						if (hasValue && !JSOps.sameValue(descValue(complete, "value"), descValue(td, "value"))) {
							throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: value mismatch");
						}
					}
				} else if (isAccessorDescriptor(td)) {
					if (!JSOps.sameValue(descValue(complete, "get"), descValue(td, "get"))
					 || !JSOps.sameValue(descValue(complete, "set"), descValue(td, "set"))) {
						throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: accessor mismatch");
					}
				}
			} else if (!targetExtensible) {
				// 20. 非可扩展 target：结果必须与 target 上已存在的属性兼容
				if (td == null) {
					throw makeTypeError("Proxy getOwnPropertyDescriptor invariant violated: new property on non-extensible target");
				}
			}
			return complete;
		}

		/** [[DefineOwnProperty]]（defineProperty trap + 10.5.6 不变量）。 */
		public boolean definePropertyTrap(Object propKey, Object descObj) {
			if (revoked) throw makeTypeError("Cannot perform 'defineProperty' on a revoked proxy");
			String key = propKey instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(propKey);
			if (descObj == null || descObj == JSUndefined.INSTANCE || !(descObj instanceof JSObject desc)) {
				throw makeTypeError("Property description must be an object: " + descObj);
			}
			boolean hasGet = desc.has("get");
			boolean hasSet = desc.has("set");
			boolean hasValue = desc.has("value");
			boolean hasWritable = desc.has("writable");
			boolean hasConfigurable = desc.has("configurable");
			boolean accessor = hasGet || hasSet;
			if (accessor && (hasValue || hasWritable)) {
				throw makeTypeError("Invalid property descriptor. Cannot both specify accessors and a value or writable attribute");
			}
			boolean descConfigurable = hasConfigurable && JSOps.toBoolean(desc.get("configurable"));
			boolean descWritable = hasWritable && JSOps.toBoolean(desc.get("writable"));
			boolean settingConfigFalse = hasConfigurable && !descConfigurable;
			Object getter = hasGet ? desc.get("get") : JSUndefined.INSTANCE;
			Object setter = hasSet ? desc.get("set") : JSUndefined.INSTANCE;
			if (getter != JSUndefined.INSTANCE && !(getter instanceof JSFunction)) {
				throw makeTypeError("Getter must be a function: " + getter);
			}
			if (setter != JSUndefined.INSTANCE && !(setter instanceof JSFunction)) {
				throw makeTypeError("Setter must be a function: " + setter);
			}
			JSObject fromDesc = desc;

			JSFunction trap = trapMethod("defineProperty");
			JSObject targetObj = targetObject();
			if (trap == null) {
				if (targetObj == null) return false;
				LazyObject.definePropertyCore(null, targetObj, propKey, fromDesc);
				return true;
			}
			boolean result = JSOps.toBoolean(callTrap(trap, handlerObject(), new Object[]{ target, key, fromDesc }));
			if (!result) return false;
			if (targetObj == null) return true;
			JSObject td = targetOwnDescriptor(targetObj, propKey);
			boolean extensible = isExtensibleOrdinary(targetObj);
			if (td == null) {
				if (!extensible) {
					throw makeTypeError("Proxy defineProperty invariant violated: cannot add property to non-extensible target");
				}
			} else {
				if (settingConfigFalse && descField(td, "configurable")) {
					throw makeTypeError("Proxy defineProperty invariant violated: cannot set configurable to false while target property is configurable");
				}
				if (!descField(td, "configurable")) {
					if (hasConfigurable && descConfigurable) {
						throw makeTypeError("Proxy defineProperty invariant violated: non-configurable property cannot become configurable");
					}
					if (isDataDescriptor(td) && !descField(td, "writable")) {
						if (hasWritable && descWritable) {
							throw makeTypeError("Proxy defineProperty invariant violated: non-writable property cannot become writable");
						}
						if (hasValue && !JSOps.sameValue(desc.get("value"), descValue(td, "value"))) {
							throw makeTypeError("Proxy defineProperty invariant violated: non-writable value mismatch");
						}
					}
					if (isAccessorDescriptor(td)) {
						if (hasGet && !JSOps.sameValue(getter, descValue(td, "get"))) {
							throw makeTypeError("Proxy defineProperty invariant violated: getter mismatch");
						}
						if (hasSet && !JSOps.sameValue(setter, descValue(td, "set"))) {
							throw makeTypeError("Proxy defineProperty invariant violated: setter mismatch");
						}
					}
				}
				if (isDataDescriptor(td) && !descField(td, "configurable") && descField(td, "writable")
				 && hasWritable && !descWritable) {
					throw makeTypeError("Proxy defineProperty invariant violated: cannot make writable property non-writable");
				}
			}
			return true;
		}

		//endregion
		//region Object.seal / freeze / isSealed / isFrozen

		private void defineOnTargetOrTrap(Object propKey, JSObject desc) {
			if (trapMethod("defineProperty") != null) {
				if (!definePropertyTrap(propKey, desc)) {
					throw makeTypeError("Proxy defineProperty trap returned false during seal/freeze");
				}
				return;
			}
			if (target instanceof JSObject t) LazyObject.definePropertyCore(null, t, propKey, desc);
		}

		@Override
		public void seal() {
			if (revoked) throw makeTypeError("Cannot perform 'seal' on a revoked proxy");
			JSArray keys = ownKeysTrapArray();
			if (!preventExtensionsChecked()) throw makeTypeError("Proxy preventExtensions trap returned false");
			for (Object key : keys.toArray()) {
				JSObject desc = new JSObject();
				desc.put("configurable", Boolean.FALSE);
				defineOnTargetOrTrap(key, desc);
			}
		}

		@Override
		public void freeze() {
			if (revoked) throw makeTypeError("Cannot perform 'freeze' on a revoked proxy");
			JSArray keys = ownKeysTrapArray();
			if (!preventExtensionsChecked()) throw makeTypeError("Proxy preventExtensions trap returned false");
			for (Object key : keys.toArray()) {
				JSObject desc = new JSObject();
				desc.put("configurable", Boolean.FALSE);
				Object current = getOwnPropertyDescriptorTrap(key);
				if (current instanceof JSObject c && (c.hasOwnProperty("value") || c.hasOwnProperty("writable"))) {
					desc.put("writable", Boolean.FALSE);
				}
				defineOnTargetOrTrap(key, desc);
			}
		}

		@Override
		public boolean isSealed() {
			if (revoked) throw makeTypeError("Cannot perform 'isSealed' on a revoked proxy");
			if (isExtensibleTrap()) return false;
			for (Object key : ownKeysTrapArray().toArray()) {
				Object desc = getOwnPropertyDescriptorTrap(key);
				if (desc != null && desc != JSUndefined.INSTANCE && desc instanceof JSObject d && descField(d, "configurable")) {
					return false;
				}
			}
			return true;
		}

		@Override
		public boolean isFrozen() {
			if (revoked) throw makeTypeError("Cannot perform 'isFrozen' on a revoked proxy");
			if (isExtensibleTrap()) return false;
			for (Object key : ownKeysTrapArray().toArray()) {
				Object desc = getOwnPropertyDescriptorTrap(key);
				if (desc != null && desc != JSUndefined.INSTANCE && desc instanceof JSObject d) {
					if (descField(d, "configurable")) return false;
					if (isDataDescriptor(d) && descField(d, "writable")) return false;
				}
			}
			return true;
		}

	/** Proxy [[Construct]]（construct trap）。 */
	public Object constructTrap(Object[] args, Object newTarget) {
		if (revoked) throw makeTypeError("Cannot perform 'construct' on a revoked proxy");
		if (!JSLinker.isConstructor(target)) {
			throw makeTypeError("Proxy target is not a constructor");
		}
		JSFunction trap = trapMethod("construct");
		if (trap == null) {
			try {
				return JSLinker.newGeneric(target, args, newTarget);
			} catch (RuntimeException | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		}
		Object result = callTrap(trap, handlerObject(), new Object[]{ target, argsToArray(args), newTarget });
		if (!isObjectLike(result)) {
			throw makeTypeError("Proxy construct trap must return an object");
		}
		return result;
	}

		//endregion
	}

	/** 可调用且可能可构造的 Proxy（target 为函数时使用）。 */
	public static class JSProxyFunction extends JSProxy implements JSFunction {
		public JSProxyFunction(Object target, Object handler) {
			super(target, handler);
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) throws Throwable {
			if (revoked) throw makeTypeError("Cannot perform 'apply' on a revoked proxy");
			JSFunction trap = trapMethod("apply");
			if (trap == null) {
				if (target instanceof JSFunction fn) return fn.call(cx, thisObj, args);
				throw makeTypeError("Proxy target is not callable");
			}
			return callTrap(trap, handlerObject(), new Object[]{ target, thisObj, argsToArray(args) });
		}
	}

	static JSProxy proxyCreate(Object target, Object handler) {
		boolean targetIsObject  = target instanceof JSObject || target instanceof JSBridgedObject;
		boolean handlerIsObject = handler instanceof JSObject || handler instanceof JSBridgedObject;
		if (!targetIsObject) throw makeTypeError("Cannot create proxy with a non-object as target");
		if (!handlerIsObject) throw makeTypeError("Cannot create proxy with a non-object as handler");
		if (target instanceof JSFunction) return new JSProxyFunction(target, handler);
		return new JSProxy(target, handler);
	}

	public static class ProxyConstructor extends JSObject implements JSFunction {
		// CreateBuiltinFunction 顺序：length, name；两者均 non-writable/non-enumerable/configurable
		private static final java.util.List<String> REVOKE_PROPS = java.util.List.of("length", "name");
		private static final JSShape REVOKE_SHAPE = JSShape.createStaticPrototypeShape(
		 REVOKE_PROPS,
		 new byte[]{
			(byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE),
			(byte) (JSShape.TYPE_OBJECT | JSShape.FLAG_NOT_WRITABLE | JSShape.FLAG_NOT_ENUMERABLE)
		 }
		);

		static JSObject createRevokeFunction(JSProxy proxy) {
			JSFunction body = (c, t, a) -> {
				proxy.revoked = true;
				proxy.target = null;
				proxy.handler = null;
				return JSUndefined.INSTANCE;
			};
			return new JSBuiltinMethod("", 0, body, true);
		}

		public ProxyConstructor() {
			super(currentFunctionPrototype());
			put("name", "Proxy");
			put("length", 2);
			put("revocable", makeMethod("revocable", 2, (cx, thisObj, args) -> {
				if (args.length < 2) throw makeTypeError("Cannot create proxy with less than 2 arguments");
				JSContext effCx = (cx != null) ? cx : JSContext.current();
				if (effCx != null) effCx.onDynamicAccessorOrProxy();
				JSProxy  proxy  = proxyCreate(args[0], args[1]);
				JSObject result = new JSObject();
				result.put("proxy", proxy);
				result.put("revoke", createRevokeFunction(proxy));
				return result;
			}));
		}

		@Override
		public JSObject getPrototype() {
			JSObject p = super.getPrototype();
			return (p != null && !p.isObjectPrototype()) ? p : currentFunctionPrototype();
		}

		@Override
		public Object call(JSContext cx, Object thisObj, Object[] args) {
			if (args.length < 2) throw makeTypeError("Cannot create proxy with less than 2 arguments");
			JSContext effCx = (cx != null) ? cx : JSContext.current();
			if (effCx != null) effCx.onDynamicAccessorOrProxy();
			return proxyCreate(args[0], args[1]);
		}
	}

	public static class LazyProxy {
		public static final JSObject PROXY = new ProxyConstructor();
	}

	static final int MAX_APPLY_ARGS = 131072;

	/** ECMA-262 §7.3.19 CreateListFromArrayLike: supports JSArray, Object[], JSArguments, and arbitrary array-like JSObjects. */
	private static Object[] createListFromArrayLike(Object argArray, boolean allowNullOrUndefined) {
		if (allowNullOrUndefined && (argArray == null || argArray == JSUndefined.INSTANCE)) {
			return JSFunction.EMPTY_ARGS;
		}
		if (argArray instanceof JSArray arr) {
			if (arr.length() > MAX_APPLY_ARGS) {
				throw makeRangeError("Maximum call stack size exceeded");
			}
			return arr.toArray();
		}
		if (argArray instanceof Object[] oa) {
			if (oa.length > MAX_APPLY_ARGS) {
				throw makeRangeError("Maximum call stack size exceeded");
			}
			return oa;
		}
		if (argArray instanceof JSObject jo) {
			double rawLen = JSOps.toDouble(jo.get("length"));
			if (Double.isNaN(rawLen) || rawLen <= 0) {
				return JSFunction.EMPTY_ARGS;
			}
			if (rawLen > MAX_APPLY_ARGS) {
				throw makeRangeError("Maximum call stack size exceeded");
			}
			int      len = (int) rawLen;
			Object[] out = new Object[len];
			for (int i = 0; i < len; i++) {
				out[i] = jo.get(JSOps.fastIntToString(i));
			}
			return out;
		}
		throw makeTypeError("CreateListFromArrayLike called on non-object");
	}

	public static class LazyReflect {
		public static final JSObject REFLECT = createReflect();

		static JSObject createReflect() {
			JSObject reflect = new JSObject();
			reflect.put("construct", makeMethod("construct", 2, (cx, thisObj, args) -> {
				if (args.length < 2) throw makeTypeError("Reflect.construct requires at least 2 arguments");
				Object target = args[0];
				if (target instanceof JSBuiltinMethod || !(target instanceof JSFunction)) {
					throw makeTypeError("Target is not a constructor");
				}
				Object newTarget = args.length > 2 ? args[2] : target;
				if (newTarget instanceof JSBuiltinMethod || !(newTarget instanceof JSFunction)) {
					throw makeTypeError("newTarget is not a constructor");
				}
				Object[] constructArgs = createListFromArrayLike(args[1], false);
				try {
					return JSLinker.newGeneric(target, constructArgs, newTarget);
				} catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
			}));

			reflect.put("apply", makeMethod("apply", 3, (cx, thisObj, args) -> {
				if (args.length < 3) throw makeTypeError("Reflect.apply requires 3 arguments");
				Object target = args[0];
				if (!(target instanceof JSFunction fn) || target instanceof JSBuiltinConstructor) {
					throw makeTypeError("Reflect.apply target must be a function");
				}
				Object[] callArgs = createListFromArrayLike(args[2], false);
				try {
					return fn.call(cx, args[1], callArgs);
				} catch (Throwable t) {
					if (t instanceof RuntimeException re) throw re;
					throw new RuntimeException(t);
				}
			}));

			reflect.put("defineProperty", makeMethod("defineProperty", 3, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject)) throw makeTypeError("Reflect.defineProperty called on non-object");
				if (target instanceof JSProxy proxy) {
					// Proxy 不变量违规必须抛 TypeError（不能被 Reflect 的 false 语义吞掉）
					return proxy.definePropertyTrap(args.length > 1 ? args[1] : JSUndefined.INSTANCE,
					 args.length > 2 ? args[2] : JSUndefined.INSTANCE) ? Boolean.TRUE : Boolean.FALSE;
				}
				try {
					LazyObject.definePropertyCore(cx, target, args.length > 1 ? args[1] : JSUndefined.INSTANCE,
					 args.length > 2 ? args[2] : JSUndefined.INSTANCE);
					return Boolean.TRUE;
				} catch (JSOps.JSException e) {
					Object name = e.value instanceof JSObject err ? err.get("name") : null;
					if (name != null && name != JSUndefined.INSTANCE && "TypeError".equals(JSOps.toStr(name))) {
						return Boolean.FALSE;
					}
					throw e;
				}
			}));

			reflect.put("deleteProperty", makeMethod("deleteProperty", 2, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.deleteProperty called on non-object");
				Object key = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				String name = key instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(key);
				return jsObj.deleteChecked(name) ? Boolean.TRUE : Boolean.FALSE;
			}));

			reflect.put("get", makeMethod("get", 2, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.get called on non-object");
				Object key = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				String name = key instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(key);
				Object receiver = args.length > 2 ? args[2] : jsObj;
				return jsObj.get(name, receiver);
			}));

			reflect.put("getOwnPropertyDescriptor", makeMethod("getOwnPropertyDescriptor", 2, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject)) throw makeTypeError("Reflect.getOwnPropertyDescriptor called on non-object");
				return LazyObject.getOwnPropertyDescriptorCore(cx, target, args.length > 1 ? args[1] : JSUndefined.INSTANCE);
			}));

			reflect.put("getPrototypeOf", makeMethod("getPrototypeOf", 1, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.getPrototypeOf called on non-object");
				return jsObj.getPrototype();
			}));

			reflect.put("has", makeMethod("has", 2, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.has called on non-object");
				Object key = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				return jsObj.has(key instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(key));
			}));

			reflect.put("isExtensible", makeMethod("isExtensible", 1, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.isExtensible called on non-object");
				return jsObj.isExtensible();
			}));

			reflect.put("ownKeys", makeMethod("ownKeys", 1, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.ownKeys called on non-object");
				JSArray keys = new JSArray();
				for (String name : LazyObject.orderedPropertyKeys(jsObj, false)) keys.push(name);
				for (JSSymbol sym : jsObj.getOwnPropertySymbols()) keys.push(sym);
				return keys;
			}));

			reflect.put("preventExtensions", makeMethod("preventExtensions", 1, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.preventExtensions called on non-object");
				return jsObj.preventExtensionsChecked() ? Boolean.TRUE : Boolean.FALSE;
			}));

			reflect.put("set", makeMethod("set", 3, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.set called on non-object");
				Object key = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				Object value = args.length > 2 ? args[2] : JSUndefined.INSTANCE;
				String name = key instanceof JSSymbol sym ? sym.getKey() : JSOps.toPropertyKey(key);
				Object receiver = args.length > 3 ? args[3] : jsObj;
				if (jsObj instanceof JSProxy proxy) {
					return proxy.setChecked(name, value, receiver) ? Boolean.TRUE : Boolean.FALSE;
				}
				int propId = SymbolTable.id(name);
				int offset = jsObj.shape.getOffset(propId);
				if (receiver != jsObj && offset >= 0 && jsObj.shape.isAccessor(offset)
				 && jsObj.getRawObjectSlot(offset) instanceof PropertyAccessor accessor && accessor.setter != null) {
					try {
						accessor.setter.call(null, receiver, new Object[]{ value });
					} catch (RuntimeException | Error e) {
						throw e;
					} catch (Throwable t) {
						throw new RuntimeException(t);
					}
					return Boolean.TRUE;
				}
				jsObj.put(name, value);
				return Boolean.TRUE;
			}));

			reflect.put("setPrototypeOf", makeMethod("setPrototypeOf", 2, (cx, thisObj, args) -> {
				Object target = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (!(target instanceof JSObject jsObj)) throw makeTypeError("Reflect.setPrototypeOf called on non-object");
				Object proto = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				if (proto != null && !(proto instanceof JSObject)) {
					throw makeTypeError("Object prototype may only be an Object or null");
				}
				return jsObj.setPrototypeOfChecked(proto == null ? null : (JSObject) proto) ? Boolean.TRUE : Boolean.FALSE;
			}));

			return reflect;
		}
	}

	public static class LazySymbol {
		public static final JSObject SYMBOL_PROTOTYPE = createSymbolPrototype();
		public static final JSObject SYMBOL           = createSymbolConstructor(SYMBOL_PROTOTYPE);

		private static final Map<String, JSSymbol> SYMBOL_REGISTRY = new ConcurrentHashMap<>();

		static JSObject createSymbolPrototype() {
			JSObject proto = new JSObject(currentObjectPrototype());
			proto.put("constructor", currentObjectPrototype());
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSSymbol sym) return sym.toString();
				throw makeTypeError("Symbol.prototype.toString requires that 'this' be a Symbol");
			}));
			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSSymbol sym) return sym;
				throw makeTypeError("Symbol.prototype.valueOf requires that 'this' be a Symbol");
			}));
			proto.put(JSSymbol.TO_STRING_TAG.getKey(), "Symbol");
			proto.put(JSSymbol.TO_PRIMITIVE.getKey(), makeMethod("[Symbol.toPrimitive]", 1, (cx, thisObj, args) -> {
				if (thisObj instanceof JSSymbol sym) return sym;
				throw makeTypeError("Symbol.prototype[Symbol.toPrimitive] requires that 'this' be a Symbol");
			}));
			return proto;
		}

		static JSObject createSymbolConstructor(JSObject proto) {
			JSBuiltinConstructor ctor = new JSBuiltinConstructor("Symbol", 0, proto, (cx, thisObj, args) -> {
				String desc = (args.length > 0 && args[0] != JSUndefined.INSTANCE && args[0] != null) ? JSOps.toStr(args[0]) : null;
				return new JSSymbol(desc);
			});
			proto.put("constructor", ctor);

			ctor.put("iterator", JSSymbol.ITERATOR);
			ctor.put("asyncIterator", JSSymbol.ASYNC_ITERATOR);
			ctor.put("toStringTag", JSSymbol.TO_STRING_TAG);
			ctor.put("hasInstance", JSSymbol.HAS_INSTANCE);
			ctor.put("isConcatSpreadable", JSSymbol.IS_CONCAT_SPREADABLE);
			ctor.put("species", JSSymbol.SPECIES);
			ctor.put("toPrimitive", JSSymbol.TO_PRIMITIVE);
			ctor.put("unscopables", JSSymbol.UNSCOPABLES);
			ctor.put("match", JSSymbol.MATCH);
			ctor.put("replace", JSSymbol.REPLACE);
			ctor.put("search", JSSymbol.SEARCH);
			ctor.put("split", JSSymbol.SPLIT);

			ctor.put("for", makeMethod("for", 1, (cx, thisObj, args) -> {
				String keyStr = (args.length > 0 && args[0] != JSUndefined.INSTANCE && args[0] != null) ? JSOps.toStr(args[0]) : "undefined";
				JSContext eff = cx != null ? cx : JSContext.current();
				Map<String, JSSymbol> reg = eff != null ? eff.getSymbolRegistry() : SYMBOL_REGISTRY;
				return reg.computeIfAbsent(keyStr, JSSymbol::new);
			}));

			ctor.put("keyFor", makeMethod("keyFor", 1, (cx, thisObj, args) -> {
				if (args.length == 0 || !(args[0] instanceof JSSymbol sym)) {
					throw makeTypeError("Symbol.keyFor requires that argument be a symbol");
				}
				JSContext eff = cx != null ? cx : JSContext.current();
				Map<String, JSSymbol> reg = eff != null ? eff.getSymbolRegistry() : SYMBOL_REGISTRY;
				for (Map.Entry<String, JSSymbol> entry : reg.entrySet()) {
					if (entry.getValue() == sym) return entry.getKey();
				}
				return JSUndefined.INSTANCE;
			}));

			return ctor;
		}
	}

	public static class LazyPrimitiveConstructors {
		private static final List<String> STRING_PROTO_PROPS = List.of(
		 "name", "constructor", "valueOf", "toString",
		 "charAt", "charCodeAt", "codePointAt", "at", "indexOf", "lastIndexOf",
		 "includes", "startsWith", "endsWith", "slice", "substring", "substr",
		 "concat", "repeat", "padStart", "padEnd", "trim", "trimStart", "trimEnd", "trimLeft", "trimRight",
		 "toLowerCase", "toUpperCase", "toLocaleLowerCase", "toLocaleUpperCase",
		 "localeCompare", "normalize", "replace", "replaceAll", "split",
		 "match", "matchAll", "search"
		);
		private static final JSShape STRING_PROTO_SHAPE = JSShape.createStaticPrototypeShape(STRING_PROTO_PROPS);

		public static final JSObject BOOLEAN_PROTOTYPE = createBooleanPrototype();
		public static final JSObject BOOLEAN           = createBooleanConstructor(BOOLEAN_PROTOTYPE);

		public static final JSObject NUMBER_PROTOTYPE = createNumberPrototype();
		public static final JSObject NUMBER           = createNumberConstructor(NUMBER_PROTOTYPE);

		public static final JSObject STRING_PROTOTYPE = createStringPrototype();
		public static final JSObject STRING           = createStringConstructor(STRING_PROTOTYPE);

		static JSObject createBooleanPrototype() {
			JSObject proto = new JSObject(currentObjectPrototype());
			proto.put("name", "Boolean");
			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof Boolean b) return b;
				if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) {
					return jo.get("[[PrimitiveValue]]");
				}
				throw new RuntimeException("TypeError: Boolean.prototype.valueOf requires that 'this' be a Boolean");
			}));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof Boolean b) return b.toString();
				if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) {
					return JSOps.toStr(jo.get("[[PrimitiveValue]]"));
				}
				throw new RuntimeException("TypeError: Boolean.prototype.toString requires that 'this' be a Boolean");
			}));
			return proto;
		}

		static JSObject createBooleanConstructor(JSObject proto) {
			return new JSBuiltinConstructor("Boolean", 1, proto, (cx, thisObj, args) -> {
				boolean b = args.length > 0 && JSOps.isTruthy(args[0]);
				if (thisObj instanceof JSObject jo && jo.getPrototype() == proto) {
					jo.put("[[PrimitiveValue]]", b);
					return jo;
				}
				return b ? Boolean.TRUE : Boolean.FALSE;
			});
		}

		static JSObject createNumberPrototype() {
			JSObject proto = new JSObject(currentObjectPrototype());
			proto.put("name", "Number");
			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof Number n) return n;
				if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) {
					return jo.get("[[PrimitiveValue]]");
				}
				throw new RuntimeException("TypeError: Number.prototype.valueOf requires that 'this' be a Number");
			}));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof Number n) return JSOps.toStr(n);
				if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) {
					return JSOps.toStr(jo.get("[[PrimitiveValue]]"));
				}
				throw new RuntimeException("TypeError: Number.prototype.toString requires that 'this' be a Number");
			}));
			proto.put("toFixed", makeMethod("toFixed", 1, (cx, thisObj, args) -> {
				double d;
				if (thisObj instanceof Number n) d = n.doubleValue();
				else if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) d = JSOps.toDouble(jo.get("[[PrimitiveValue]]"));
				else throw new RuntimeException("TypeError: Number.prototype.toFixed requires that 'this' be a Number");

				int digits = args.length > 0 && args[0] != JSUndefined.INSTANCE ? JSOps.toInt(args[0]) : 0;
				if (digits < 0 || digits > 100) {
					throw JSContext.makeRangeError("toFixed() digits argument must be between 0 and 100");
				}
				if (Double.isNaN(d)) return "NaN";
				if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
				if (Math.abs(d) >= 1e21) return JSOps.numberToString(d);
				return hope.magic.js.runtime.doubleconv.DoubleConversion.toFixed(d, digits);
			}));
			proto.put("toPrecision", makeMethod("toPrecision", 1, (cx, thisObj, args) -> {
				double d;
				if (thisObj instanceof Number n) d = n.doubleValue();
				else if (thisObj instanceof JSObject jo && jo.has("[[PrimitiveValue]]")) d = JSOps.toDouble(jo.get("[[PrimitiveValue]]"));
				else throw new RuntimeException("TypeError: Number.prototype.toPrecision requires that 'this' be a Number");

				if (args.length == 0 || args[0] == JSUndefined.INSTANCE) return JSOps.numberToString(d);
				int precision = JSOps.toInt(args[0]);
				if (Double.isNaN(d)) return "NaN";
				if (Double.isInfinite(d)) return d > 0 ? "Infinity" : "-Infinity";
				if (precision < 1 || precision > 100) {
					throw JSContext.makeRangeError("toPrecision() argument must be between 1 and 100");
				}
				return hope.magic.js.runtime.doubleconv.DoubleConversion.toPrecision(d, precision);
			}));
			return proto;
		}

		static JSObject createNumberConstructor(JSObject proto) {
			JSObject ctor = new JSBuiltinConstructor("Number", 1, proto, (cx, thisObj, args) -> {
				double d = args.length > 0 ? JSOps.toDouble(args[0]) : 0.0;
				if (thisObj instanceof JSObject jo && jo.getPrototype() == proto) {
					jo.put("[[PrimitiveValue]]", d);
					return jo;
				}
				return d;
			});
			ctor.put("NaN", Double.NaN);
			ctor.put("POSITIVE_INFINITY", Double.POSITIVE_INFINITY);
			ctor.put("NEGATIVE_INFINITY", Double.NEGATIVE_INFINITY);
			ctor.put("MAX_VALUE", Double.MAX_VALUE);
			ctor.put("MIN_VALUE", Double.MIN_VALUE);
			ctor.put("EPSILON", JSOps.EPSILON);
			ctor.put("MAX_SAFE_INTEGER", (double) JSOps.MAX_SAFE_INTEGER);
			ctor.put("MIN_SAFE_INTEGER", (double) JSOps.MIN_SAFE_INTEGER);
			ctor.put("parseInt", CURRENT.get() != null ? CURRENT.get().getParseIntFn() : LazyMisc.createParseInt());
			ctor.put("parseFloat", CURRENT.get() != null ? CURRENT.get().getParseFloatFn() : LazyMisc.createParseFloat());
			ctor.put("isNaN", makeMethod("isNaN", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.numberIsNaN(v);
			}));
			ctor.put("isFinite", makeMethod("isFinite", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.numberIsFinite(v);
			}));
			ctor.put("isInteger", makeMethod("isInteger", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.numberIsInteger(v);
			}));
			ctor.put("isSafeInteger", makeMethod("isSafeInteger", 1, (cx, thisObj, args) -> {
				Object v = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSOps.numberIsSafeInteger(v);
			}));
			return ctor;
		}

		/** RequireObjectCoercible(this) + ToString(this)，String.prototype 泛型方法入口。 */
		private static String coerceString(Object thisObj) {
			if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
				throw makeTypeError("String.prototype method called on null or undefined");
			}
			return JSOps.toStr(thisObj);
		}

		/** 22.1.3.27 thisStringValue：String 原生值或 String 包装对象的 [[PrimitiveValue]]。 */
		private static String thisStringValue(Object thisObj, String method) {
			if (thisObj instanceof CharSequence cs) return cs.toString();
			if (thisObj instanceof JSObject jo) {
				Object v = jo.get("[[PrimitiveValue]]");
				if (v instanceof CharSequence cs) return cs.toString();
			}
			throw makeTypeError("String.prototype." + method + " requires that 'this' be a String");
		}

		/** ES2023 ComputeRelativeIndex。 */
		private static long stringRelativeIndex(long len, Object value) {
			double d = (value == null || value == JSUndefined.INSTANCE) ? 0.0 : JSOps.toDouble(value);
			if (Double.isNaN(d) || d == 0.0) return 0;
			if (Double.isInfinite(d)) return d > 0 ? len : 0;
			long rel = (long) d;
			if (rel < 0) return Math.max(len + rel, 0);
			return Math.min(rel, len);
		}

		/** ES2023 ToIntegerOrInfinity（饱和到 long，字符串长度上限内足够）。 */
		private static long toIntegerOrInfinityLong(Object value) {
			double d = (value == null || value == JSUndefined.INSTANCE) ? 0.0 : JSOps.toDouble(value);
			if (Double.isNaN(d) || d == 0.0) return 0;
			if (d == Double.POSITIVE_INFINITY) return Long.MAX_VALUE;
			if (d == Double.NEGATIVE_INFINITY) return Long.MIN_VALUE;
			if (d >= 9.223372036854775807E18) return Long.MAX_VALUE;
			if (d <= -9.223372036854775808E18) return Long.MIN_VALUE;
			return (long) d;
		}

		private static boolean isJsWhitespace(char c) {
			if (c == '\t' || c == '\u000B' || c == '\f' || c == ' ' || c == '\u00A0' || c == '\uFEFF'
			    || c == '\n' || c == '\r' || c == '\u2028' || c == '\u2029') {
				return true;
			}
			return Character.getType(c) == Character.SPACE_SEPARATOR;
		}

		private static JSRegExp toRegExpForStringMethod(Object arg) {
			if (arg instanceof JSRegExp r) return r;
			// RegExpCreate(undefined) 等价空模式；null 走 ToString -> "null"（ES 22.1.3.12/22.1.3.20）
			String pattern = (arg == JSUndefined.INSTANCE) ? "" : JSOps.toStr(arg);
			return new JSRegExp(pattern, "");
		}

		private static boolean regexHasUnicodeMode(JSRegExp reg) {
			String f = reg.getFlags();
			return f != null && (f.indexOf('u') >= 0 || f.indexOf('v') >= 0);
		}

		/** 空匹配时按规范前进一个码点（unicode 模式下代理对前进 2）。 */
		private static int advanceStringIndex(String s, int index, boolean unicode) {
			if (!unicode) return index + 1;
			if (index + 1 >= s.length()) return index + 1;
			char c = s.charAt(index);
			if (Character.isHighSurrogate(c) && Character.isLowSurrogate(s.charAt(index + 1))) return index + 2;
			return index + 1;
		}

		/** GetSubstitution，仅用于字符串 searchValue（无捕获组）：$$ / $& / $` / $'。 */
		private static String expandStringReplacement(String repl, String matched, int position, String whole) {
			if (repl == null || repl.indexOf('$') < 0) return repl;
			StringBuilder out = new StringBuilder(repl.length() + matched.length());
			for (int i = 0; i < repl.length(); i++) {
				char c = repl.charAt(i);
				if (c == '$' && i + 1 < repl.length()) {
					char n = repl.charAt(i + 1);
					switch (n) {
						case '&' -> { out.append(matched); i++; }
						case '`' -> { out.append(whole, 0, position); i++; }
						case '\'' -> { out.append(whole.substring(Math.min(whole.length(), position + matched.length()))); i++; }
						case '$' -> { out.append('$'); i++; }
						default -> out.append('$');
					}
				} else {
					out.append(c);
				}
			}
			return out.toString();
		}

		static JSObject createStringPrototype() {
			JSObject proto = new JSObject(STRING_PROTO_SHAPE, currentObjectPrototype());
			proto.put("name", "String");

			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> thisStringValue(thisObj, "valueOf")));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> thisStringValue(thisObj, "toString")));

			proto.put("charAt", makeMethod("charAt", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long pos = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (pos < 0 || pos >= s.length()) return "";
				return String.valueOf(s.charAt((int) pos));
			}));

			proto.put("charCodeAt", makeMethod("charCodeAt", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long pos = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (pos < 0 || pos >= s.length()) return Double.NaN;
				return (double) s.charAt((int) pos);
			}));

			proto.put("codePointAt", makeMethod("codePointAt", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long pos = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (pos < 0 || pos >= s.length()) return JSUndefined.INSTANCE;
				return (double) s.codePointAt((int) pos);
			}));

			proto.put("at", makeMethod("at", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long len = s.length();
				long rel = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long k;
				if (rel < 0) {
					if (rel < -len) return JSUndefined.INSTANCE;
					k = len + rel;
				} else {
					k = rel;
				}
				return k < len ? String.valueOf(s.charAt((int) k)) : JSUndefined.INSTANCE;
			}));

			proto.put("indexOf", makeMethod("indexOf", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				String search = JSOps.toStr(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long len = s.length();
				long pos = toIntegerOrInfinityLong(args.length > 1 ? args[1] : JSUndefined.INSTANCE);
				if (pos < 0) pos = 0;
				if (pos > len) return search.isEmpty() ? (double) len : -1.0;
				return (double) s.indexOf(search, (int) pos);
			}));

			proto.put("lastIndexOf", makeMethod("lastIndexOf", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				String search = JSOps.toStr(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long len = s.length();
				long pos = Long.MAX_VALUE;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					pos = toIntegerOrInfinityLong(args[1]);
				}
				if (pos > len) pos = len;
				if (pos < 0) pos = 0;
				return (double) s.lastIndexOf(search, (int) pos);
			}));

			proto.put("includes", makeMethod("includes", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object searchObj = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (searchObj instanceof JSRegExp) throw makeTypeError("First argument must not be a regular expression");
				String search = JSOps.toStr(searchObj);
				long pos = toIntegerOrInfinityLong(args.length > 1 ? args[1] : JSUndefined.INSTANCE);
				if (pos < 0) pos = 0;
				if (pos > s.length()) return Boolean.FALSE;
				return s.indexOf(search, (int) pos) >= 0;
			}));

			proto.put("startsWith", makeMethod("startsWith", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object searchObj = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (searchObj instanceof JSRegExp) throw makeTypeError("First argument must not be a regular expression");
				String search = JSOps.toStr(searchObj);
				long pos = stringRelativeIndex(s.length(), args.length > 1 ? args[1] : JSUndefined.INSTANCE);
				return s.startsWith(search, (int) pos);
			}));

			proto.put("endsWith", makeMethod("endsWith", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object searchObj = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (searchObj instanceof JSRegExp) throw makeTypeError("First argument must not be a regular expression");
				String search = JSOps.toStr(searchObj);
				long end = s.length();
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					long raw = toIntegerOrInfinityLong(args[1]);
					end = raw < 0 ? 0 : Math.min(raw, s.length());
				}
				if ((long) search.length() > end) return Boolean.FALSE;
				return s.regionMatches((int) (end - search.length()), search, 0, search.length());
			}));

			proto.put("slice", makeMethod("slice", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long len = s.length();
				long from = stringRelativeIndex(len, args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long to = args.length > 1 && args[1] != JSUndefined.INSTANCE ? stringRelativeIndex(len, args[1]) : len;
				if (from >= to) return "";
				return s.substring((int) from, (int) to);
			}));

			proto.put("substring", makeMethod("substring", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long len = s.length();
				long start = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				long end = args.length > 1 && args[1] != JSUndefined.INSTANCE ? toIntegerOrInfinityLong(args[1]) : len;
				start = Math.max(0, Math.min(start, len));
				end = Math.max(0, Math.min(end, len));
				if (start > end) { long t = start; start = end; end = t; }
				return s.substring((int) start, (int) end);
			}));

			proto.put("substr", makeMethod("substr", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long len = s.length();
				long start = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (start < 0) start = Math.max(len + start, 0);
				else start = Math.min(start, len);
				long count = len - start;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					count = toIntegerOrInfinityLong(args[1]);
					if (count < 0) count = 0;
					count = Math.min(count, len - start);
				}
				if (count <= 0) return "";
				return s.substring((int) start, (int) (start + count));
			}));

			proto.put("concat", makeMethod("concat", 1, (cx, thisObj, args) -> {
				StringBuilder sb = new StringBuilder(coerceString(thisObj));
				for (Object arg : args) sb.append(JSOps.toStr(arg));
				return sb.toString();
			}));

			proto.put("repeat", makeMethod("repeat", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				long count = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (count < 0 || count == Long.MAX_VALUE) throw makeRangeError("Invalid count value: " + count);
				if (count == 0 || s.isEmpty()) return "";
				if (count * (long) s.length() > Integer.MAX_VALUE - 8) throw makeRangeError("Invalid string length");
				return s.repeat((int) count);
			}));

			proto.put("padStart", makeMethod("padStart", 2, (cx, thisObj, args) -> stringPad(cx, thisObj, args, true)));
			proto.put("padEnd", makeMethod("padEnd", 2, (cx, thisObj, args) -> stringPad(cx, thisObj, args, false)));

			proto.put("trim", makeMethod("trim", 0, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				int start = 0;
				int end = s.length();
				while (start < end && isJsWhitespace(s.charAt(start))) start++;
				while (end > start && isJsWhitespace(s.charAt(end - 1))) end--;
				return s.substring(start, end);
			}));

			JSFunction trimStartFn = makeMethod("trimStart", 0, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				int start = 0;
				while (start < s.length() && isJsWhitespace(s.charAt(start))) start++;
				return s.substring(start);
			});
			JSFunction trimEndFn = makeMethod("trimEnd", 0, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				int end = s.length();
				while (end > 0 && isJsWhitespace(s.charAt(end - 1))) end--;
				return s.substring(0, end);
			});
			proto.put("trimStart", trimStartFn);
			proto.put("trimEnd", trimEndFn);
			// Annex B: trimLeft/trimRight 是 trimStart/trimEnd 的同一函数对象引用
			proto.put("trimLeft", trimStartFn);
			proto.put("trimRight", trimEndFn);

			proto.put("toLowerCase", makeMethod("toLowerCase", 0, (cx, thisObj, args) -> coerceString(thisObj).toLowerCase(Locale.ROOT)));
			proto.put("toUpperCase", makeMethod("toUpperCase", 0, (cx, thisObj, args) -> coerceString(thisObj).toUpperCase(Locale.ROOT)));
			proto.put("toLocaleLowerCase", makeMethod("toLocaleLowerCase", 1, (cx, thisObj, args) -> coerceString(thisObj).toLowerCase(Locale.ROOT)));
			proto.put("toLocaleUpperCase", makeMethod("toLocaleUpperCase", 1, (cx, thisObj, args) -> coerceString(thisObj).toUpperCase(Locale.ROOT)));

			proto.put("localeCompare", makeMethod("localeCompare", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				String that = JSOps.toStr(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				validateLocaleCompareArgs(args);
				int cmp = s.compareTo(that);
				return cmp < 0 ? -1.0 : (cmp > 0 ? 1.0 : 0.0);
			}));

			proto.put("normalize", makeMethod("normalize", 0, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				String form = (args.length > 0 && args[0] != JSUndefined.INSTANCE) ? JSOps.toStr(args[0]) : "NFC";
				java.text.Normalizer.Form shape = switch (form) {
					case "NFC" -> java.text.Normalizer.Form.NFC;
					case "NFD" -> java.text.Normalizer.Form.NFD;
					case "NFKC" -> java.text.Normalizer.Form.NFKC;
					case "NFKD" -> java.text.Normalizer.Form.NFKD;
					default -> throw makeRangeError("The normalization form should be one of NFC, NFD, NFKC, NFKD.");
				};
				return java.text.Normalizer.normalize(s, shape);
			}));

			proto.put("replace", makeMethod("replace", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object search = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object replacement = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				if (search instanceof JSRegExp reg) {
					return replaceWithRegExpSafe(s, reg, replacement, false);
				}
				String searchStr = JSOps.toStr(search);
				int pos = s.indexOf(searchStr);
				if (pos < 0) return s;
				String repl;
				if (replacement instanceof JSFunction fn) {
					try {
						repl = JSOps.toStr(fn.call(null, JSUndefined.INSTANCE, new Object[]{searchStr, (double) pos, s}));
					} catch (Throwable t) {
						if (t instanceof RuntimeException re) throw re;
						throw new RuntimeException(t);
					}
				} else {
					repl = expandStringReplacement(JSOps.toStr(replacement), searchStr, pos, s);
				}
				return s.substring(0, pos) + repl + s.substring(pos + searchStr.length());
			}));

			proto.put("replaceAll", makeMethod("replaceAll", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object search = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object replacement = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				if (search instanceof JSRegExp reg) {
					if (!reg.isGlobal()) throw makeTypeError("String.prototype.replaceAll called with a non-global RegExp argument");
					return replaceWithRegExpSafe(s, reg, replacement, true);
				}
				String searchStr = JSOps.toStr(search);
				JSFunction replacerFn = replacement instanceof JSFunction fn ? fn : null;
				// 非函数替换时 ToString(replaceValue) 只执行一次 (ES 22.1.3.17 step 6)
				String replacementTemplate = replacerFn == null ? JSOps.toStr(replacement) : null;
				if (searchStr.isEmpty()) {
					StringBuilder out = new StringBuilder();
					for (int i = 0; i <= s.length(); i++) {
						out.append(replacerFn != null
						 ? callStringReplacer(replacerFn, "", i, s)
						 : expandStringReplacement(replacementTemplate, "", i, s));
						if (i < s.length()) out.append(s.charAt(i));
					}
					return out.toString();
				}
				StringBuilder out = new StringBuilder();
				int p = 0;
				while (true) {
					int q = s.indexOf(searchStr, p);
					if (q < 0) { out.append(s, p, s.length()); break; }
					out.append(s, p, q);
					out.append(replacerFn != null
					 ? callStringReplacer(replacerFn, searchStr, q, s)
					 : expandStringReplacement(replacementTemplate, searchStr, q, s));
					p = q + searchStr.length();
				}
				return out.toString();
			}));

			proto.put("split", makeMethod("split", 2, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object separator = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				long limit = Long.MAX_VALUE;
				if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
					long raw = toIntegerOrInfinityLong(args[1]);
					limit = raw <= 0 ? 0 : Math.min(raw, 4294967295L);
				}
				if (separator == null || separator == JSUndefined.INSTANCE) {
					JSArray only = new JSArray();
					if (limit != 0) only.push(s);
					return only;
				}
				if (separator instanceof JSRegExp reg) return regexpSplit(s, reg, limit);
				return stringSplit(s, JSOps.toStr(separator), limit);
			}));

			proto.put("match", makeMethod("match", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				JSRegExp reg = toRegExpForStringMethod(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (!reg.isGlobal()) return reg.exec(s);
				JSArray result = new JSArray();
				boolean unicode = regexHasUnicodeMode(reg);
				int from = 0;
				while (from <= s.length()) {
					java.util.regex.Matcher m = reg.getCompiledPattern().matcher(s);
					if (!m.find(from)) break;
					result.push(m.group(0));
					int end = m.end();
					from = (end == m.start()) ? advanceStringIndex(s, end, unicode) : end;
				}
				return result.length() > 0 ? result : null;
			}));

			proto.put("matchAll", makeMethod("matchAll", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				Object arg = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				JSRegExp reg;
				if (arg instanceof JSRegExp r) {
					// ES 22.1.3.14 step 2: Get(regexp, "flags") 必须可强制转换且包含 'g'
					Object flagsValue = regExpFlagsForMatchAll(r);
					if (flagsValue == null || flagsValue == JSUndefined.INSTANCE) {
						throw makeTypeError("Cannot convert undefined or null to object");
					}
					if (JSOps.toStr(flagsValue).indexOf('g') < 0) {
						throw makeTypeError("String.prototype.matchAll called with a non-global RegExp argument");
					}
					reg = r;
				} else {
					String pattern = (arg == JSUndefined.INSTANCE) ? "" : JSOps.toStr(arg);
					reg = new JSRegExp(pattern, "g");
				}
				return new JSStringMatchAllIterator(s, reg);
			}));

			proto.put("search", makeMethod("search", 1, (cx, thisObj, args) -> {
				String s = coerceString(thisObj);
				JSRegExp reg = toRegExpForStringMethod(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				java.util.regex.Matcher m = reg.getCompiledPattern().matcher(s);
				return m.find() ? (double) m.start() : -1.0;
			}));

			proto.put(JSSymbol.ITERATOR, makeMethod("[Symbol.iterator]", 0, (cx, thisObj, args) -> new LazyArray.JSStringIterator(thisStringValue(thisObj, "[Symbol.iterator]"))));
			return proto;
		}

		private static Object replaceWithRegExpSafe(String s, JSRegExp reg, Object replacement, boolean forceAll) {
			try {
				return JSJavaInterop.replaceWithRegExp(s, reg, replacement, forceAll);
			} catch (RuntimeException | Error e) {
				throw e;
			} catch (Throwable t) {
				throw new RuntimeException(t);
			}
		}

		private static String callStringReplacer(JSFunction fn, String matched, int position, String whole) {
			try {
				Object res = fn.call(null, JSUndefined.INSTANCE, new Object[]{matched, (double) position, whole});
				return JSOps.toStr(res);
			} catch (Throwable t) {
				if (t instanceof RuntimeException re) throw re;
				throw new RuntimeException(t);
			}
		}

		private static String stringPad(JSContext cx, Object thisObj, Object[] args, boolean start) {
			String s = coerceString(thisObj);
			long targetLength = toIntegerOrInfinityLong(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
			if (targetLength <= s.length()) return s;
			if (targetLength > Integer.MAX_VALUE - 8) throw makeRangeError("Invalid string length");
			String filler = (args.length > 1 && args[1] != JSUndefined.INSTANCE) ? JSOps.toStr(args[1]) : " ";
			if (filler.isEmpty()) return s;
			int fillLen = (int) (targetLength - s.length());
			StringBuilder fill = new StringBuilder(fillLen);
			while (fill.length() < fillLen) fill.append(filler);
			fill.setLength(fillLen);
			return start ? fill + s : s + fill;
		}

		/** 22.1.3.14 step 2.a.i: Get(regexp, "flags")，需尊重 own 属性与 RegExp.prototype 上的 getter 覆盖。 */
		private static Object regExpFlagsForMatchAll(JSRegExp reg) {
			if (reg.hasOwnProperty("flags")) return reg.get("flags");
			JSObject proto = reg.getPrototype();
			if (proto != null && proto.hasOwnProperty("flags")) return proto.get("flags", reg);
			return reg.get("flags");
		}

		/** localeCompare 的 locales/options 校验：Intl 未实现阶段与 Intl.Collator 的错误类型保持一致（TypeError）。 */
		private static void validateLocaleCompareArgs(Object[] args) {
			if (args.length > 1 && args[1] != JSUndefined.INSTANCE) {
				Object locales = args[1];
				if (locales == null || !isValidLocaleList(locales)) {
					throw makeTypeError("Invalid language tag");
				}
			}
			if (args.length > 2 && args[2] != JSUndefined.INSTANCE) {
				Object options = args[2];
				if (options == null || !isValidCollatorOptions(options)) {
					throw makeTypeError("Invalid Collator options");
				}
			}
		}

		private static boolean isValidLocaleList(Object locales) {
			if (locales instanceof CharSequence) return isValidLocaleTag(locales.toString());
			if (locales instanceof JSArray arr) {
				for (long i = 0; i < arr.length(); i++) {
					Object item = arr.getElement(i);
					if (!(item instanceof CharSequence) || !isValidLocaleTag(item.toString())) return false;
				}
				return true;
			}
			return false;
		}

		private static boolean isValidLocaleTag(String tag) {
			if (tag.isEmpty()) return false;
			// 语言 2-3 个字母，后续子标签 2-8 位字母数字；拒绝下划线/单字母等非法形式。
			if (!tag.matches("[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*")) return false;
			return true;
		}

		private static boolean isValidCollatorOptions(Object options) {
			if (!(options instanceof JSObject obj)) return true;
			return optionIn(obj, "localeMatcher", "lookup", "best fit")
			    && optionIn(obj, "usage", "sort", "search")
			    && optionIn(obj, "sensitivity", "base", "accent", "case", "variant");
		}

		/** GetOption：键存在且非 undefined 时 ToString(value) 必须命中允许集合（null 会 ToString 成 "null" -> 非法）。 */
		private static boolean optionIn(JSObject obj, String key, String... allowed) {
			if (!obj.has(key)) return true;
			Object value = obj.get(key);
			if (value == JSUndefined.INSTANCE) return true;
			String str = JSOps.toStr(value);
			for (String candidate : allowed) {
				if (candidate.equals(str)) return true;
			}
			return false;
		}

		private static JSArray stringSplit(String s, String separator, long limit) {
			JSArray result = new JSArray();
			if (limit == 0) return result;
			if (separator.isEmpty()) {
				for (int i = 0; i < s.length() && result.length() < limit; i++) result.push(String.valueOf(s.charAt(i)));
				return result;
			}
			int p = 0;
			while (p < s.length()) {
				int q = s.indexOf(separator, p);
				if (q < 0) break;
				result.push(s.substring(p, q));
				if (result.length() >= limit) return result;
				p = q + separator.length();
			}
			result.push(s.substring(p));
			return result;
		}

		private static JSArray regexpSplit(String s, JSRegExp reg, long limit) {
			JSArray result = new JSArray();
			if (limit == 0) return result;
			boolean unicode = regexHasUnicodeMode(reg);
			java.util.regex.Matcher m = reg.getCompiledPattern().matcher(s);
			int p = 0;
			if (s.isEmpty()) {
				if (m.find(0)) return result;
				result.push("");
				return result;
			}
			while (p < s.length()) {
				if (!m.find(p)) break;
				int matchStart = m.start();
				int matchEnd   = m.end();
				if (matchEnd == p) {
					p = advanceStringIndex(s, p, unicode);
					continue;
				}
				result.push(s.substring(p, matchStart));
				if (result.length() >= limit) return result;
				for (int g = 1; g <= m.groupCount(); g++) {
					String groupVal = m.group(g);
					result.push(groupVal != null ? groupVal : JSUndefined.INSTANCE);
					if (result.length() >= limit) return result;
				}
				p = matchEnd;
			}
			result.push(s.substring(Math.min(p, s.length())));
			return result;
		}

		/** String.prototype.matchAll 迭代器：惰性产出 RegExpExec 结果数组。 */
		public static class JSStringMatchAllIterator extends JSObject {
			private final String s;
			private final JSRegExp reg;
			private final boolean unicode;
			private int from = 0;
			private boolean done = false;

			public JSStringMatchAllIterator(String s, JSRegExp reg) {
				super(currentObjectPrototype());
				this.s = s;
				this.reg = reg;
				this.unicode = regexHasUnicodeMode(reg);
				put("next", makeMethod("next", 0, (cx, thisObj, args) -> {
					JSObject res = new JSObject();
					if (done) {
						res.put("value", JSUndefined.INSTANCE);
						res.put("done", Boolean.TRUE);
						return res;
					}
					java.util.regex.Matcher m = reg.getCompiledPattern().matcher(s);
					if (!m.find(from)) {
						done = true;
						res.put("value", JSUndefined.INSTANCE);
						res.put("done", Boolean.TRUE);
						return res;
					}
					int matchStart = m.start();
					int matchEnd   = m.end();
					JSArray match = new JSArray();
					match.push(m.group(0));
					for (int g = 1; g <= m.groupCount(); g++) {
						String gv = m.group(g);
						match.push(gv != null ? gv : JSUndefined.INSTANCE);
					}
					match.put("index", (double) matchStart);
					match.put("input", s);
					from = (matchEnd == matchStart) ? advanceStringIndex(s, matchEnd, unicode) : matchEnd;
					res.put("value", match);
					res.put("done", Boolean.FALSE);
					return res;
				}));
				put(JSSymbol.ITERATOR, makeMethod("[Symbol.iterator]", 0, (cx, thisObj, args) -> this));
			}
		}

		static JSObject createStringConstructor(JSObject proto) {
			JSObject ctor = new JSBuiltinConstructor("String", 1, proto, (cx, thisObj, args) -> {
				String s;
				if (args.length == 0) {
					s = "";
				} else if (args[0] instanceof JSSymbol sym) {
					s = sym.toString();
				} else {
					s = JSOps.toStr(args[0]);
				}
				if (thisObj instanceof JSObject jo && jo.getPrototype() == proto) {
					jo.put("[[PrimitiveValue]]", s);
					return jo;
				}
				return s;
			});

			// ES2023 22.1.2.1 String.fromCharCode(...codeUnits)
			defineBuiltinStatic(ctor, "fromCharCode", makeMethod("fromCharCode", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return "";
				StringBuilder sb = new StringBuilder(args.length);
				for (Object arg : args) {
					sb.append((char) toUint16(arg));
				}
				return sb.toString();
			}));

			// ES2023 22.1.2.2 String.fromCodePoint(...codePoints)
			defineBuiltinStatic(ctor, "fromCodePoint", makeMethod("fromCodePoint", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return "";
				StringBuilder sb = new StringBuilder(args.length);
				for (Object arg : args) {
					double d = (arg == null || arg == JSUndefined.INSTANCE) ? Double.NaN : JSOps.toDouble(arg);
					if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.floor(d) || d < 0 || d > 0x10FFFF) {
						throw makeRangeError("Invalid code point " + JSOps.toStr(arg));
					}
					sb.appendCodePoint((int) d);
				}
				return sb.toString();
			}));

			// ES2023 22.1.2.4 String.raw(template, ...substitutions)
			defineBuiltinStatic(ctor, "raw", makeMethod("raw", 1, (cx, thisObj, args) -> {
				Object template = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				if (template == null || template == JSUndefined.INSTANCE) {
					throw makeTypeError("Cannot convert undefined or null to object");
				}
				Object raw = template instanceof JSObject jsObj ? jsObj.get("raw") : JSUndefined.INSTANCE;
				if (raw == null || raw == JSUndefined.INSTANCE) {
					throw makeTypeError("Cannot convert undefined or null to object");
				}
				long length;
				if (raw instanceof JSArray arr) length = arr.length();
				else if (raw instanceof JSObject ro) length = (long) JSOps.toDouble(ro.get("length"));
				else length = 0;
				if (length < 0) length = 0;
				StringBuilder sb = new StringBuilder();
				for (long i = 0; i < length; i++) {
					Object segment = raw instanceof JSArray arr ? arr.getElement(i)
					 : (raw instanceof JSObject ro ? ro.get(String.valueOf(i)) : JSUndefined.INSTANCE);
					sb.append(JSOps.toStr(segment));
					if (i + 1 < length && i + 1 < args.length) {
						sb.append(JSOps.toStr(args[(int) (i + 1)]));
					}
				}
				return sb.toString();
			}));

			return ctor;
		}

		/** ES2023 7.1.7 ToUint16（对有限双精度浮点按截断后取模 2^16）。 */
		private static int toUint16(Object value) {
			double d = (value == null || value == JSUndefined.INSTANCE) ? 0.0 : JSOps.toDouble(value);
			if (Double.isNaN(d) || Double.isInfinite(d) || d == 0.0) return 0;
			double mod = d % 65536.0;
			return ((int) mod) & 0xFFFF;
		}
	}

	public static class JSDate extends JSObject {
		private double time;

		public JSDate(double time, JSObject prototype) {
			super(prototype);
			this.time = time;
		}

		public double getTime() {
			return time;
		}

		public void setTime(double time) {
			this.time = time;
		}

		@Override
		public String toString() {
			if (Double.isNaN(time)) return "Invalid Date";
			return new Date((long) time).toString();
		}
	}

	public static boolean lazyDateLoaded = false;
	public static class LazyDate {
		static { lazyDateLoaded = true; }

		private static final List<String> DATE_PROTO_PROPS = List.of(
		 "constructor", "getTime", "valueOf", "toString", "toUTCString", "toGMTString",
		 "toISOString", "toJSON", "toDateString", "toTimeString",
		 "getFullYear", "getUTCFullYear", "getMonth", "getUTCMonth", "getDate", "getUTCDate",
		 "getDay", "getUTCDay", "getYear", "getHours", "getUTCHours", "getMinutes", "getUTCMinutes",
		 "getSeconds", "getUTCSeconds", "getMilliseconds", "getUTCMilliseconds", "getTimezoneOffset",
		 "setTime", "setMilliseconds", "setUTCMilliseconds", "setSeconds", "setUTCSeconds",
		 "setMinutes", "setUTCMinutes", "setHours", "setUTCHours", "setDate", "setUTCDate",
		 "setMonth", "setUTCMonth", "setFullYear", "setUTCFullYear", "setYear"
		);

		private static final DateTimeFormatter UTC_FORMATTER = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).withZone(ZoneOffset.UTC);

		private static final JSShape DATE_PROTO_SHAPE = JSShape.createStaticPrototypeShape(DATE_PROTO_PROPS);
		public static final JSObject DATE_PROTOTYPE = createDatePrototype();
		public static final JSObject DATE           = createDateConstructor(DATE_PROTOTYPE);

		static JSObject createDatePrototype() {
			JSObject proto = new JSObject(DATE_PROTO_SHAPE, currentObjectPrototype());

			proto.put("getTime", makeMethod("getTime", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSDate d) return d.getTime();
				throw makeTypeError("this is not a Date object");
			}));
			proto.put("valueOf", makeMethod("valueOf", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSDate d) return d.getTime();
				throw makeTypeError("this is not a Date object");
			}));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSDate d) return d.toString();
				throw makeTypeError("this is not a Date object");
			}));
			proto.put("toDateString", makeMethod("toDateString", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return "Invalid Date";
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return String.format(Locale.US, "%ta %tb %02d %tY", cal, cal, cal.get(Calendar.DAY_OF_MONTH), cal);
			}));
			proto.put("toTimeString", makeMethod("toTimeString", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return "Invalid Date";
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return String.format(Locale.US, "%02d:%02d:%02d GMT%tz", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND), cal);
			}));
			JSBuiltinMethod toUTCStringMethod = makeMethod("toUTCString", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return "Invalid Date";
				Instant instant = Instant.ofEpochMilli((long) t);
				return UTC_FORMATTER.format(instant);
			});
			proto.put("toUTCString", toUTCStringMethod);
			proto.put("toGMTString", toUTCStringMethod);

			proto.put("toISOString", makeMethod("toISOString", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) throw makeRangeError("Invalid time value");
				return Instant.ofEpochMilli((long) t).toString();
			}));
			proto.put("toJSON", makeMethod("toJSON", 1, (cx, thisObj, args) -> {
				if (thisObj instanceof JSDate d) {
					double t = d.getTime();
					if (Double.isNaN(t)) return null;
					return Instant.ofEpochMilli((long) t).toString();
				}
				if (thisObj instanceof JSObject jo) {
					Object toISO = jo.get("toISOString");
					if (toISO instanceof JSFunction fn) {
						return fn.call(cx, thisObj, JSFunction.EMPTY_ARGS);
					}
				}
				throw makeTypeError("this is not a Date object");
			}));
			proto.put("getFullYear", makeMethod("getFullYear", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.YEAR);
			}));
			proto.put("getUTCFullYear", makeMethod("getUTCFullYear", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.YEAR);
			}));
			proto.put("getMonth", makeMethod("getMonth", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MONTH);
			}));
			proto.put("getUTCMonth", makeMethod("getUTCMonth", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MONTH);
			}));
			proto.put("getDate", makeMethod("getDate", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.DAY_OF_MONTH);
			}));
			proto.put("getUTCDate", makeMethod("getUTCDate", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.DAY_OF_MONTH);
			}));
			proto.put("getDay", makeMethod("getDay", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) (cal.get(Calendar.DAY_OF_WEEK) - 1);
			}));
			proto.put("getUTCDay", makeMethod("getUTCDay", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) (cal.get(Calendar.DAY_OF_WEEK) - 1);
			}));
			proto.put("getHours", makeMethod("getHours", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.HOUR_OF_DAY);
			}));
			proto.put("getUTCHours", makeMethod("getUTCHours", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.HOUR_OF_DAY);
			}));
			proto.put("getMinutes", makeMethod("getMinutes", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MINUTE);
			}));
			proto.put("getUTCMinutes", makeMethod("getUTCMinutes", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MINUTE);
			}));
			proto.put("getSeconds", makeMethod("getSeconds", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.SECOND);
			}));
			proto.put("getUTCSeconds", makeMethod("getUTCSeconds", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.SECOND);
			}));
			proto.put("getMilliseconds", makeMethod("getMilliseconds", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MILLISECOND);
			}));
			proto.put("getUTCMilliseconds", makeMethod("getUTCMilliseconds", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				return (double) cal.get(Calendar.MILLISECOND);
			}));
			proto.put("getTimezoneOffset", makeMethod("getTimezoneOffset", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				TimeZone tz = TimeZone.getDefault();
				return (double) (-tz.getOffset((long) t) / 60000);
			}));
			proto.put("setTime", makeMethod("setTime", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = args.length > 0 ? JSOps.toDouble(args[0]) : Double.NaN;
				d.setTime(t);
				return t;
			}));
			proto.put("setMilliseconds", makeMethod("setMilliseconds", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[0]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCMilliseconds", makeMethod("setUTCMilliseconds", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[0]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setSeconds", makeMethod("setSeconds", 2, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.SECOND, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[1]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCSeconds", makeMethod("setUTCSeconds", 2, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.SECOND, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[1]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setMinutes", makeMethod("setMinutes", 3, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MINUTE, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.SECOND, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[2]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCMinutes", makeMethod("setUTCMinutes", 3, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MINUTE, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.SECOND, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[2]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setHours", makeMethod("setHours", 4, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.HOUR_OF_DAY, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MINUTE, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.SECOND, JSOps.toInt(args[2]));
				if (args.length > 3) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[3]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCHours", makeMethod("setUTCHours", 4, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.HOUR_OF_DAY, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MINUTE, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.SECOND, JSOps.toInt(args[2]));
				if (args.length > 3) cal.set(Calendar.MILLISECOND, JSOps.toInt(args[3]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setDate", makeMethod("setDate", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[0]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCDate", makeMethod("setUTCDate", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[0]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setMonth", makeMethod("setMonth", 2, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MONTH, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[1]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCMonth", makeMethod("setUTCMonth", 2, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.MONTH, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[1]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("getYear", makeMethod("getYear", 0, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) return Double.NaN;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				return (double) (cal.get(Calendar.YEAR) - 1900);
			}));
			proto.put("setYear", makeMethod("setYear", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double t = d.getTime();
				if (Double.isNaN(t)) { d.setTime(Double.NaN); return Double.NaN; }
				double y = JSOps.toDouble(args.length > 0 ? args[0] : JSUndefined.INSTANCE);
				if (Double.isNaN(y)) { d.setTime(Double.NaN); return Double.NaN; }
				long year = (long) y;
				if (year >= 0 && year <= 99) year += 1900;
				Calendar cal = Calendar.getInstance();
				cal.setTimeInMillis((long) t);
				cal.set(Calendar.YEAR, (int) year);
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setFullYear", makeMethod("setFullYear", 3, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double   t   = d.getTime();
				Calendar cal = Calendar.getInstance();
				if (!Double.isNaN(t)) cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.YEAR, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MONTH, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[2]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put("setUTCFullYear", makeMethod("setUTCFullYear", 3, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSDate d)) throw makeTypeError("this is not a Date object");
				double   t   = d.getTime();
				Calendar cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				if (!Double.isNaN(t)) cal.setTimeInMillis((long) t);
				if (args.length > 0) cal.set(Calendar.YEAR, JSOps.toInt(args[0]));
				if (args.length > 1) cal.set(Calendar.MONTH, JSOps.toInt(args[1]));
				if (args.length > 2) cal.set(Calendar.DAY_OF_MONTH, JSOps.toInt(args[2]));
				double newT = (double) cal.getTimeInMillis();
				d.setTime(newT);
				return newT;
			}));
			proto.put(JSSymbol.TO_PRIMITIVE, makeMethod("[Symbol.toPrimitive]", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSObject jo)) {
					throw makeTypeError("Date.prototype[Symbol.toPrimitive] requires that 'this' be an Object");
				}
				if (args.length == 0 || !(args[0] instanceof String hintStr)) {
					throw makeTypeError("Invalid hint");
				}
				boolean preferString;
				if ("string".equals(hintStr) || "default".equals(hintStr)) {
					preferString = true;
				} else if ("number".equals(hintStr)) {
					preferString = false;
				} else {
					throw makeTypeError("Invalid hint: " + hintStr);
				}
				return JSOps.ordinaryToPrimitive(jo, preferString);
			}));
			return proto;
		}

		static JSObject createDateConstructor(JSObject proto) {
			JSBuiltinConstructor ctor = new JSBuiltinConstructor("Date", 7, proto, (cx, thisObj, args) -> {
				double time;
				if (args.length == 0) {
					time = (double) System.currentTimeMillis();
				} else if (args.length == 1) {
					time = JSOps.toDouble(args[0]);
				} else {
					int      year  = JSOps.toInt(args[0]);
					int      month = JSOps.toInt(args[1]);
					int      day   = args.length > 2 ? JSOps.toInt(args[2]) : 1;
					int      hour  = args.length > 3 ? JSOps.toInt(args[3]) : 0;
					int      min   = args.length > 4 ? JSOps.toInt(args[4]) : 0;
					int      sec   = args.length > 5 ? JSOps.toInt(args[5]) : 0;
					int      ms    = args.length > 6 ? JSOps.toInt(args[6]) : 0;
					Calendar cal   = Calendar.getInstance();
					cal.set(year < 100 ? 1900 + year : year, month, day, hour, min, sec);
					cal.set(Calendar.MILLISECOND, ms);
					time = (double) cal.getTimeInMillis();
				}
				if (thisObj == null || thisObj == JSUndefined.INSTANCE || thisObj instanceof JSContext.JSGlobalThis) {
					return new Date((long) time).toString();
				}
				if (thisObj instanceof JSDate d) {
					d.setTime(time);
					return d;
				}
				return new JSDate(time, proto);
			});
			proto.put("constructor", ctor);
			ctor.put("now", makeMethod("now", 0, (cx, thisObj, args) -> (double) System.currentTimeMillis()));
			ctor.put("parse", makeMethod("parse", 1, (cx, thisObj, args) -> {
				if (args.length == 0) return Double.NaN;
				String s = JSOps.toStr(args[0]);
				try {
					return (double) Instant.parse(s).toEpochMilli();
				} catch (Exception ignored) {
					try {
						return (double) Date.parse(s);
					} catch (Exception e) {
						return Double.NaN;
					}
				}
			}));
			ctor.put("UTC", makeMethod("UTC", 7, (cx, thisObj, args) -> {
				if (args.length == 0) return Double.NaN;
				int      year  = JSOps.toInt(args[0]);
				int      month = args.length > 1 ? JSOps.toInt(args[1]) : 0;
				int      day   = args.length > 2 ? JSOps.toInt(args[2]) : 1;
				int      hour  = args.length > 3 ? JSOps.toInt(args[3]) : 0;
				int      min   = args.length > 4 ? JSOps.toInt(args[4]) : 0;
				int      sec   = args.length > 5 ? JSOps.toInt(args[5]) : 0;
				int      ms    = args.length > 6 ? JSOps.toInt(args[6]) : 0;
				Calendar cal   = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
				cal.set(year < 100 ? 1900 + year : year, month, day, hour, min, sec);
				cal.set(Calendar.MILLISECOND, ms);
				return (double) cal.getTimeInMillis();
			}));
			return ctor;
		}
	}

	public static class LazyFunction {
		public static final JSObject FUNCTION_PROTOTYPE = createFunctionPrototype();
		public static final JSObject FUNCTION           = createFunctionConstructor(null);

		static JSObject createFunctionPrototype() {
			JSObject proto = new JSObject(currentObjectPrototype());
			proto.put("name", "");
			proto.put("length", 0);
			proto.put("call", makeMethod("call", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSFunction fn)) {
					throw new RuntimeException("TypeError: Function.prototype.call called on non-function");
				}
				Object   newThis = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object[] newArgs = args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : JSFunction.EMPTY_ARGS;
				return fn.call(cx, newThis, newArgs);
			}));
			proto.put("apply", makeMethod("apply", 2, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSFunction fn)) {
					throw new RuntimeException("TypeError: Function.prototype.apply called on non-function");
				}
				Object   newThis = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object[] newArgs = (args.length > 1)
				 ? createListFromArrayLike(args[1], true)
				 : JSFunction.EMPTY_ARGS;
				return fn.call(cx, newThis, newArgs);
			}));
			proto.put("bind", makeMethod("bind", 1, (cx, thisObj, args) -> {
				if (!(thisObj instanceof JSFunction fn)) {
					throw new RuntimeException("TypeError: Function.prototype.bind called on non-function");
				}
				Object   boundThis = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				Object[] boundArgs = args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : JSFunction.EMPTY_ARGS;
				return new BoundFunction(fn, boundThis, boundArgs, proto);
			}));
			proto.put("toString", makeMethod("toString", 0, (cx, thisObj, args) -> {
				if (thisObj instanceof JSFunction) {
					return "function () { [native code] }";
				}
				throw new RuntimeException("TypeError: Function.prototype.toString requires that 'this' be a Function");
			}));
			return proto;
		}

		public static JSObject createFunctionConstructor(JSContext realm) {
			JSObject fnProto = realm != null ? realm.getFunctionPrototype() : FUNCTION_PROTOTYPE;
			JSBuiltinConstructor ctor = new JSBuiltinConstructor("Function", 1, fnProto, (cx, thisObj, args) -> {
				StringBuilder sb = new StringBuilder("(function anonymous(");
				for (int i = 0; i < args.length - 1; i++) {
					if (i > 0) sb.append(", ");
					sb.append(JSOps.toStr(args[i]));
				}
				sb.append(") {\n");
				if (args.length > 0) sb.append(JSOps.toStr(args[args.length - 1]));
				sb.append("\n})");
				JSScript  script = JSCompiler.compile(sb.toString());
				JSContext evalCx = (realm != null) ? realm : (cx != null ? cx : JSContext.current());
				Object    fn     = script.run(evalCx);
				if (fn instanceof JSObject jo) {
					jo.realm = evalCx;
				}
				return fn;
			});
			ctor.realm = realm;
			return ctor;
		}
	}

	public static class LazyPromise {
		public static final JSObject   PROMISE_PROTOTYPE = createPromisePrototype();
		public static final JSObject   PROMISE           = createPromiseConstructor(PROMISE_PROTOTYPE);
		public static final JSFunction QUEUE_MICROTASK   = (cx, thisObj, args) -> {
			if (args.length > 0 && args[0] instanceof JSFunction fn) {
				JSContext current = cx != null ? cx : JSContext.current();
				if (current != null) {
					current.queueMicrotask(() -> {
						try {
							fn.call0(current, null);
						} catch (Throwable ignored) {
						}
					});
				}
			}
			return JSUndefined.INSTANCE;
		};

		static JSObject createPromisePrototype() {
			JSObject proto = new JSObject(currentObjectPrototype());
			proto.put("name", "Promise");
			proto.put("then", makeMethod("then", 2, (cx, thisObj, args) -> {
				if (thisObj instanceof JSPromise p) {
					JSContext current = cx != null ? cx : (p.cx != null ? p.cx : JSContext.current());
					Object    onF     = args.length > 0 ? args[0] : null;
					Object    onR     = args.length > 1 ? args[1] : null;
					return p.then(current, onF, onR);
				}
				throw makeTypeError("Promise.prototype.then called on non-promise");
			}));
			proto.put("catch", makeMethod("catch", 1, (cx, thisObj, args) -> {
				if (thisObj instanceof JSPromise p) {
					JSContext current = cx != null ? cx : (p.cx != null ? p.cx : JSContext.current());
					Object    onR     = args.length > 0 ? args[0] : null;
					return p.catch_(current, onR);
				}
				throw makeTypeError("Promise.prototype.catch called on non-promise");
			}));
			proto.put("finally", makeMethod("finally", 1, (cx, thisObj, args) -> {
				if (thisObj instanceof JSPromise p) {
					JSContext current = cx != null ? cx : (p.cx != null ? p.cx : JSContext.current());
					Object    onFin   = args.length > 0 ? args[0] : null;
					return p.finally_(current, onFin);
				}
				throw makeTypeError("Promise.prototype.finally called on non-promise");
			}));
			return proto;
		}

		static JSObject createPromiseConstructor(JSObject proto) {
			JSBuiltinConstructor ctor = new JSBuiltinConstructor("Promise", 1, proto, (cx, thisObj, args) -> {
				if (args.length == 0 || !(args[0] instanceof JSFunction executor)) {
					throw makeTypeError("Promise resolver undefined is not a function");
				}
				JSContext     current = cx != null ? cx : JSContext.current();
				JSPromise     promise = (thisObj instanceof JSPromise p && p.getPrototype() == proto) ? p : new JSPromise(current, proto);
				AtomicBoolean called  = new AtomicBoolean(false);
				JSFunction resolveFn = (c, self, a) -> {
					if (called.compareAndSet(false, true)) {
						promise.resolve(a.length > 0 ? a[0] : JSUndefined.INSTANCE);
					}
					return JSUndefined.INSTANCE;
				};
				JSFunction rejectFn = (c, self, a) -> {
					if (called.compareAndSet(false, true)) {
						promise.reject(a.length > 0 ? a[0] : JSUndefined.INSTANCE);
					}
					return JSUndefined.INSTANCE;
				};
				try {
					executor.call2(current, null, resolveFn, rejectFn);
				} catch (Throwable t) {
					if (called.compareAndSet(false, true)) {
						promise.reject(t instanceof JSOps.JSException je ? je.value : t);
					}
				}
				return promise;
			});

			ctor.put("resolve", makeMethod("resolve", 1, (cx, thisObj, args) -> {
				JSContext current = cx != null ? cx : JSContext.current();
				Object    val     = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSPromise.resolve(current, val);
			}));
			ctor.put("reject", makeMethod("reject", 1, (cx, thisObj, args) -> {
				JSContext current = cx != null ? cx : JSContext.current();
				Object    reason  = args.length > 0 ? args[0] : JSUndefined.INSTANCE;
				return JSPromise.reject(current, reason);
			}));
			ctor.put("all", makeMethod("all", 1, (cx, thisObj, args) -> {
				JSContext current  = cx != null ? cx : JSContext.current();
				Object    iterable = args.length > 0 ? args[0] : null;
				return JSPromise.all(current, iterable);
			}));
			ctor.put("allSettled", makeMethod("allSettled", 1, (cx, thisObj, args) -> {
				JSContext current  = cx != null ? cx : JSContext.current();
				Object    iterable = args.length > 0 ? args[0] : null;
				return JSPromise.allSettled(current, iterable);
			}));
			ctor.put("race", makeMethod("race", 1, (cx, thisObj, args) -> {
				JSContext current  = cx != null ? cx : JSContext.current();
				Object    iterable = args.length > 0 ? args[0] : null;
				return JSPromise.race(current, iterable);
			}));
			ctor.put("any", makeMethod("any", 1, (cx, thisObj, args) -> {
				JSContext current  = cx != null ? cx : JSContext.current();
				Object    iterable = args.length > 0 ? args[0] : null;
				return JSPromise.any(current, iterable);
			}));
			// Promise[Symbol.species] = get [Symbol.species]() { return this; }
			// Per ECMAScript spec 25.6.4.5: Promise[@@species] is an accessor whose
			// getter returns `this`. Overriding invalidates the promiseSpeciesSwitchPoint.
			ctor.defineAccessor(JSSymbol.SPECIES,
			 (cx2, thisObj2, args2) -> thisObj2,
			 null, false);
			return ctor;
		}
	}

	public static class JSGlobalThis extends JSObject {
		private final JSContext   cx;
		public final  Set<String> deletedGlobals = new HashSet<>();

		private static final Set<String> BUILTIN_GLOBALS = Set.of(
		 "NaN", "Infinity", "undefined",
		 "Object", "Function", "Array", "String", "Boolean", "Number", "Symbol",
		 "Date", "RegExp", "Error", "EvalError", "RangeError", "ReferenceError",
		 "SyntaxError", "TypeError", "URIError", "Math", "JSON",
		 "Promise", "Proxy", "Reflect",
		 "console", "print", "queueMicrotask",
		 "parseInt", "parseFloat", "isNaN", "isFinite", "eval",
		 "globalThis", "window", "global",
		 "Packages", "Java", "java", "javax", "importClass", "importPackage", "importPackages", "JSOps", "$262"
		);

		public boolean isBuiltinGlobal(String name) {
			return BUILTIN_GLOBALS.contains(name);
		}

		public boolean isNonConfigurable(String key) {
			return "NaN".equals(key) || "Infinity".equals(key) || "undefined".equals(key);
		}

		public JSGlobalThis(JSContext cx) {
			super(currentObjectPrototype());
			this.cx = cx;
		}

		@Override
		public Object get(String name) {
			return get(name, this);
		}

		@Override
		public Object get(int propId) {
			return get(propId, this);
		}

		@Override
		public Object get(int propId, Object receiver) {
			String name = SymbolTable.name(propId);
			if (name != null) {
				return get(name, receiver);
			}
			Object ownVal = getOwn(propId, receiver, cx);
			if (ownVal != NOT_FOUND) return ownVal;
			JSObject proto = getPrototype();
			return proto != null ? proto.get(propId, receiver) : JSUndefined.INSTANCE;
		}

		@Override
		public Object get(String key, Object receiver) {
			if (deletedGlobals.contains(key)) return JSUndefined.INSTANCE;
			Object ownVal = getOwn(key, receiver, cx);
			if (ownVal != NOT_FOUND) return ownVal;
			Object val = cx.get(key);
			if (val != JSUndefined.INSTANCE) return val;
			JSObject proto = getPrototype();
			return proto != null ? proto.get(key, receiver) : JSUndefined.INSTANCE;
		}

		@Override
		public void put(String name, Object value) {
			deletedGlobals.remove(name);
			int symId  = SymbolTable.id(name);
			int offset = shape.getOffset(symId);
			if (offset >= 0) {
				if (shape.hasAccessors && (shape.getSlotType(offset) & JSShape.FLAG_ACCESSOR) != 0) {
					PropertyAccessor acc = (PropertyAccessor) getRawObjectSlot(offset);
					if (acc != null && acc.setter != null) {
						acc.callSetter(cx, this, value);
						return;
					}
					return;
				}
				if (!shape.isWritable(offset)) {
					return;
				}
				if ((shape.getSlotType(offset) & JSShape.TYPE_MASK) == JSShape.TYPE_DOUBLE && (value instanceof Number)) {
					setDoubleSlot(offset, JSOps.toDouble(value));
				} else {
					setSlot(offset, value);
				}
			}
			cx.set(name, value);
		}

		@Override
		public void put(int propId, Object value) {
			String name = SymbolTable.name(propId);
			if (name != null) {
				put(name, value);
			} else {
				super.put(propId, value);
			}
		}

		@Override
		public void putDouble(int propId, double value) {
			put(propId, (Double) value);
		}

		@Override
		public void putDouble(String key, double value) {
			put(key, (Double) value);
		}

		@Override
		public void delete(String key) {
			if (isNonConfigurable(key)) return;
			int symId = SymbolTable.lookupId(key);
			if (symId != SymbolTable.NO_SYMBOL) {
				int offset = shape.getOffset(symId);
				if (offset >= 0 && !shape.isConfigurable(offset)) {
					return;
				}
				super.delete(symId);
			}
			deletedGlobals.add(key);
			cx.set(key, JSUndefined.INSTANCE);
			int slot = GLOBAL_SLOT_REGISTRY.getOrDefault(key, -1);
			if (slot >= 0) {
				cx.setSlot(slot, JSUndefined.INSTANCE);
			}
			cx.getGlobals().remove(key);
		}

		@Override
		public void delete(int propId) {
			String name = SymbolTable.name(propId);
			if (name != null) {
				delete(name);
			} else {
				super.delete(propId);
			}
		}

		@Override
		public boolean hasOwnProperty(String key) {
			if (deletedGlobals.contains(key)) return false;
			int symId = SymbolTable.lookupId(key);
			if (symId != SymbolTable.NO_SYMBOL) {
				int offset = shape.getOffset(symId);
				if (offset >= 0) {
					if (isDoubleSlot(offset)) return true;
					return getRawObjectSlot(offset) != NOT_FOUND;
				}
			}
			if (isBuiltinGlobal(key)) return true;
			synchronized (cx.getGlobals()) {
				if (cx.getGlobals().containsKey(key)) {
					return cx.getGlobals().get(key) != JSUndefined.INSTANCE;
				}
			}
			int slot = GLOBAL_SLOT_REGISTRY.getOrDefault(key, -1);
			if (slot >= 0) {
				Object[] slots = cx.globalSlots;
				if (slot < slots.length && slots[slot] != null && slots[slot] != JSUndefined.INSTANCE) {
					return true;
				}
			}
			return false;
		}

		@Override
		public boolean hasOwnProperty(int propId) {
			String name = SymbolTable.name(propId);
			if (name != null) return hasOwnProperty(name);
			return super.hasOwnProperty(propId);
		}

		@Override
		public boolean has(String key) {
			if (hasOwnProperty(key)) return true;
			return super.has(key);
		}

		@Override
		public boolean has(int propId) {
			String name = SymbolTable.name(propId);
			if (name != null && hasOwnProperty(name)) return true;
			return super.has(propId);
		}

		@Override
		public Set<String> keys() {
			Set<String> activeKeys = new LinkedHashSet<>();
			int         count      = shape.propertyCount;
			for (int i = 0; i < count; i++) {
				if (shape.isEnumerable(i) && (isDoubleSlot(i) || getRawObjectSlot(i) != NOT_FOUND)) {
					int    keyId = shape.getKeyId(i);
					String name  = SymbolTable.name(keyId);
					if (name != null && !deletedGlobals.contains(name)) {
						activeKeys.add(name);
					}
				}
			}
			synchronized (cx.getGlobals()) {
				for (Map.Entry<String, Object> entry : cx.getGlobals().entrySet()) {
					String k = entry.getKey();
					if (!deletedGlobals.contains(k) && !isBuiltinGlobal(k) && entry.getValue() != JSUndefined.INSTANCE) {
						activeKeys.add(k);
					}
				}
			}
			return activeKeys;
		}

		@Override
		public Set<String> getOwnPropertyNames() {
			Set<String> allKeys = new LinkedHashSet<>();
			int         count   = shape.propertyCount;
			for (int i = 0; i < count; i++) {
				if (isDoubleSlot(i) || getRawObjectSlot(i) != NOT_FOUND) {
					int    keyId = shape.getKeyId(i);
					String name  = SymbolTable.name(keyId);
					if (name != null && !deletedGlobals.contains(name)) {
						allKeys.add(name);
					}
				}
			}
			for (String builtin : BUILTIN_GLOBALS) {
				if (!deletedGlobals.contains(builtin)) {
					allKeys.add(builtin);
				}
			}
			synchronized (cx.getGlobals()) {
				for (Map.Entry<String, Object> entry : cx.getGlobals().entrySet()) {
					String k = entry.getKey();
					if (!deletedGlobals.contains(k) && entry.getValue() != JSUndefined.INSTANCE) {
						allKeys.add(k);
					}
				}
			}
			return allKeys;
		}
	}

	public static class Dollar262 extends JSObject {
		public Dollar262(JSContext cx) {
			super(currentObjectPrototype());
			put("global", cx.getGlobalThis());
			put("destroy", makeMethod("destroy", 0, (c, thisObj, args) -> JSUndefined.INSTANCE));
			put("gc", makeMethod("gc", 0, (c, thisObj, args) -> {
				System.gc();
				return JSUndefined.INSTANCE;
			}));
			put("evalScript", makeMethod("evalScript", 1, (c, thisObj, args) -> {
				if (args.length == 0 || args[0] == null) return JSUndefined.INSTANCE;
				String src = JSOps.toStr(args[0]);
				try {
					JSScript script = JSCompiler.compile(src);
					Object   val    = script.run(c);
					JSObject res    = new JSObject();
					res.put("type", "normal");
					res.put("value", val);
					return res;
				} catch (Throwable t) {
					JSObject res = new JSObject();
					res.put("type", "throw");
					res.put("value", t);
					return res;
				}
			}));
			put("getGlobal", makeMethod("getGlobal", 1, (c, thisObj, args) -> {
				String name = args.length > 0 ? JSOps.toStr(args[0]) : "";
				return c.get(name);
			}));
			put("setGlobal", makeMethod("setGlobal", 2, (c, thisObj, args) -> {
				String name = args.length > 0 ? JSOps.toStr(args[0]) : "";
				Object val  = args.length > 1 ? args[1] : JSUndefined.INSTANCE;
				c.set(name, val);
				return JSUndefined.INSTANCE;
			}));
			put("createRealm", makeMethod("createRealm", 0, (c, thisObj, args) -> {
				JSContext realmCtx = new JSContext();
				if (realmCreatedListener != null) {
					realmCreatedListener.accept(realmCtx);
				}
				return realmCtx.get("$262");
			}));
			put("drainMicrotasks", makeMethod("drainMicrotasks", 0, (c, thisObj, args) -> {
				c.drainMicrotasks();
				return JSUndefined.INSTANCE;
			}));
		}
	}

	private JSObject globalThisObject;

	public synchronized JSObject getGlobalThis() {
		if (globalThisObject == null) {
			globalThisObject = new JSGlobalThis(this);
		}
		return globalThisObject;
	}

	/**
	 * Resolves {@code this} for function calls when sloppy global-this mode is enabled.
	 */
	public static Object resolveSloppyThis(JSContext cx, Object thisObj) {
		if (thisObj == null || thisObj == JSUndefined.INSTANCE) {
			return cx.getGlobalThis();
		}
		return thisObj;
	}


	// ==================== Per-JSContext Isolated Realm Built-ins (Lazy) ====================
	private volatile JSObject            realmObjectProto;
	/**
	 * 仅在 getObjectPrototype() 的 monitor 内读写：装配 Object.prototype 期间（ctor 尚未完成）用于同线程重入守卫。
	 * 不是发布字段（不 volatile、快路径不读），跨线程不可见，因此不会把 constructing==true 的 ctor 暴露出去。
	 */
	private JSObject                     realmObjectProtoBuilding;
	private volatile JSObjectConstructor realmObjectCtor;
	private volatile JSObject            realmFunctionProto;
	private volatile JSObject            realmFunctionCtor;
	private static final SwitchPoint INVALIDATED_SP;
	static {
		INVALIDATED_SP = new SwitchPoint();
		SwitchPoint.invalidateAll(new SwitchPoint[]{ INVALIDATED_SP });
	}

	private volatile boolean     arrayProtoValid        = true;
	private volatile boolean     iteratorValid          = true;
	private volatile boolean     arraySpeciesValid      = true;
	private volatile boolean     promiseSpeciesValid    = true;
	private volatile boolean     mathProtectorValid     = true;
	private volatile SwitchPoint mathProtectorSwitchPoint;

	public boolean isArrayProtoValid() { return arrayProtoValid; }
	public void invalidateArrayProtector() { arrayProtoValid = false; }

	public boolean isIteratorValid() { return iteratorValid; }
	public void invalidateIteratorProtector() { iteratorValid = false; }

	public boolean isArraySpeciesValid() { return arraySpeciesValid; }
	public void invalidateArraySpeciesProtector() { arraySpeciesValid = false; }

	public boolean isPromiseSpeciesValid() { return promiseSpeciesValid; }
	public void invalidatePromiseSpeciesProtector() { promiseSpeciesValid = false; }

	public boolean isMathProtectorValid() { return mathProtectorValid; }
	public SwitchPoint getMathProtectorSwitchPoint() {
		if (!mathProtectorValid) return INVALIDATED_SP;
		SwitchPoint sp = mathProtectorSwitchPoint;
		if (sp == null) {
			synchronized (this) {
				if (!mathProtectorValid) return INVALIDATED_SP;
				sp = mathProtectorSwitchPoint;
				if (sp == null) {
					mathProtectorSwitchPoint = sp = new SwitchPoint();
				}
			}
		}
		return sp;
	}
	public synchronized void invalidateMathProtector() {
		mathProtectorValid = false;
		SwitchPoint sp = mathProtectorSwitchPoint;
		if (sp != null && !sp.hasBeenInvalidated()) {
			SwitchPoint.invalidateAll(new SwitchPoint[]{ sp });
		}
	}

	public static boolean isCurrentArrayProtoValid() {
		JSContext cx = CURRENT.get();
		return cx != null ? cx.isArrayProtoValid() : BuiltinProtector.isArrayProtoValid();
	}
	public static boolean isCurrentIteratorValid() {
		JSContext cx = CURRENT.get();
		return cx != null ? cx.isIteratorValid() : BuiltinProtector.isIteratorValid();
	}
	public static boolean isCurrentArraySpeciesValid() {
		JSContext cx = CURRENT.get();
		return cx != null ? cx.isArraySpeciesValid() : BuiltinProtector.isArraySpeciesValid();
	}
	public static boolean isCurrentMathProtectorValid() {
		JSContext cx = CURRENT.get();
		return cx != null ? cx.isMathProtectorValid() : BuiltinProtector.isMathProtectorValid();
	}

	private volatile JSArray             realmArrayProto;
	private volatile JSArrayConstructor  realmArrayCtor;
	private volatile JSBuiltinMethod     realmArrayValuesFn;
	private volatile JSObject            realmRegExpProto;
	private volatile JSObject            realmRegExpCtor;
	private volatile JSObject            realmPromiseProto;
	private volatile JSObject            realmPromiseCtor;
	private volatile JSObject            realmDateProto;
	private volatile JSObject            realmDateCtor;
	private volatile JSObject            realmBooleanProto;
	private volatile JSObject            realmBooleanCtor;
	private volatile JSObject            realmNumberProto;
	private volatile JSObject            realmNumberCtor;
	private volatile JSObject            realmStringProto;
	private volatile JSObject            realmStringCtor;
	private volatile JSObject            realmSymbolProto;
	private volatile JSObject            realmSymbolCtor;
	private volatile Map<String, JSSymbol> realmSymbolRegistry;
	private volatile JSObject            realmProxyCtor;
	private volatile JSObject            realmReflectObj;
	private volatile JSObject            realmMathObj;
	private volatile JSObject            realmJsonObj;
	private volatile JSObject            realmConsoleObj;
	private volatile JSObject            realmJavaObj;
	private volatile JSObject            realmPackagesObj;
	private volatile JSObject            realmJavaPkgObj;
	private volatile JSObject            realmJavaxPkgObj;
	private volatile JSObject            realmErrorCtor;
	private volatile JSObject            realmTypeErrorCtor;
	private volatile JSObject            realmRangeErrorCtor;
	private volatile JSObject            realmSyntaxErrorCtor;
	private volatile JSObject            realmReferenceErrorCtor;
	private volatile JSObject            realmUriErrorCtor;
	private volatile JSObject            realmEvalErrorCtor;
	private volatile JSBuiltinMethod     realmEvalFn;
	private volatile JSBuiltinMethod     realmParseIntFn;
	private volatile JSBuiltinMethod     realmParseFloatFn;
	private volatile JSBuiltinMethod     realmIsNaNFn;
	private volatile JSBuiltinMethod     realmIsFiniteFn;
	private volatile JSBuiltinMethod     realmPrintFn;
	private volatile JSBuiltinMethod     realmImportClassFn;
	private volatile JSBuiltinMethod     realmImportPackageFn;
	private volatile JSBuiltinMethod     realmQueueMicrotaskFn;

	/**
	 * 触发 JVM 级静态默认类（Lazy* / JSRegExp / JSJSON）在“无 realm”环境（CURRENT==null）下完成类初始化。
	 *
	 * <p>静态默认对象是 JVM 级共享数据。若首次 clinit 发生在某个 JSContext 内，
	 * {@code currentObjectPrototype()/currentFunctionPrototype()} 会把该 realm 的 prototype 永久捕获，
	 * {@code JSBuiltinMethod} 也会把 realm 钉死，造成跨 realm 污染（且让首个 context 无法回收）。
	 * 因此所有可能触发 Lazy* clinit 的首次访问入口，都必须先经过本方法以“无 realm”方式初始化。
	 */
	/**
	 * JSRegExp 的静态默认必须在无 realm 上下文中装配：正则字面量在 eval 内首次执行时，JVM 会先因
	 * {@code new JSRegExp} 字节码触发 {@code JSRegExp.<clinit>}；若此刻 CURRENT 是某个 realm，
	 * 静态 REGEXP_PROTOTYPE 的内置方法会被钉在该 realm（realm 捕获）。静态字段的初始化式通过本方法
	 * 在 CURRENT=null 下创建，保证静态默认始终 realm-neutral。
	 */
	static JSObject createNeutralRegExpPrototype() {
		JSContext prev = CURRENT.get();
		if (prev != null) CURRENT.set(null);
		try {
			return JSRegExp.createRegExpPrototype(null);
		} finally {
			if (prev != null) CURRENT.set(prev);
		}
	}

	static void ensureNeutralLazyInit(Class<?> lazyClass) {
		JSContext prev = CURRENT.get();
		if (prev != null) CURRENT.set(null);
		try {
			// Class.forName(..., initialize=true) 触发 clinit；同线程已在 clinit 中时立即返回；已初始化时为快速 no-op。
			ClassLoader      loader = lazyClass.getClassLoader();
			Class.forName(lazyClass.getName(), true, loader);
		} catch (ClassNotFoundException e) {
			throw new ExceptionInInitializerError(e);
		} finally {
			if (prev != null) CURRENT.set(prev);
		}
	}

	public JSObject getObjectPrototype() {
		JSObject p = realmObjectProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmObjectProto;
			if (p != null) return p;
			// 同线程重入守卫：仅在装配期有效（其他线程拿不到 monitor，读不到该非发布字段）。
			JSObject building = realmObjectProtoBuilding;
			if (building != null) return building;
			ensureNeutralLazyInit(LazyObject.class);
			JSContext prev = CURRENT.get();
			CURRENT.set(this);
			try {
				JSObject created = LazyObject.createObjectPrototype();
				if (realmObjectProto != null) {
					return realmObjectProto;
				}
				realmObjectProtoBuilding = created;
				try {
					JSObjectConstructor ctor = realmObjectCtor;
					if (ctor == null) {
						ctor = LazyObject.createObjectConstructor(created, null);
					}
					// 发布顺序要求：必须等 createObjectConstructor 走完（finally 已把 constructing 置 false）
					// 之后，才把这些对象写入 volatile 字段。否则无锁快路径可能读到"已发布但仍在装配"的
					// Object.prototype / Object 构造器（proto.constructor 指向 constructing==true 的 ctor，
					// getPrototype() 会错误返回 raw proto 而不是 Function.prototype）。
					realmObjectProto = created;
					realmObjectCtor = ctor;
				} finally {
					realmObjectProtoBuilding = null;
				}
				p = created;
			} finally {
				CURRENT.set(prev);
			}
			return p;
		}
	}

	public JSObject getFunctionPrototype() {
		JSObject p = realmFunctionProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmFunctionProto;
			if (p != null) return p;
			ensureNeutralLazyInit(LazyFunction.class);
			JSContext prev = CURRENT.get();
			CURRENT.set(this);
			try {
				JSObject created = LazyFunction.createFunctionPrototype();
				if (realmFunctionProto != null) {
					return realmFunctionProto;
				}
				p = created;
				realmFunctionProto = p;
				JSObject ctor = LazyFunction.createFunctionConstructor(this);
				realmFunctionCtor = ctor;
				p.put("constructor", ctor);
			} finally {
				CURRENT.set(prev);
			}
			return p;
		}
	}

	public JSObjectConstructor getObjectCtor() {
		JSObjectConstructor c = realmObjectCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmObjectCtor;
			if (c != null) return c;
			// Object constructor 的唯一创建/发布路径在 getObjectPrototype() 里：创建 prototype 时一并装配
			// 并发布 realmObjectCtor。这里只负责触发它并复用，避免"临时 ctor + 第二个 ctor 覆盖发布"导致
			// 并发调用者拿到孤儿实例（同一 realm 暴露两个 Object 构造器）。
			getObjectPrototype();
			c = realmObjectCtor;
			if (c == null) {
				// 防御分支：正常不可达（getObjectPrototype 必装配 ctor；重入 guard 提前返回时也已装配）。
				ensureNeutralLazyInit(LazyObject.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyObject.createObjectConstructor(getObjectPrototype(), null);
					realmObjectCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			}
			return c;
		}
	}

	public JSArray getArrayPrototypeInstance() {
		JSArray p = realmArrayProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmArrayProto;
			if (p != null) return p;
			ensureNeutralLazyInit(LazyArray.class);
			JSContext prev = CURRENT.get();
			CURRENT.set(this);
			try {
				JSArray created = LazyArray.createArrayPrototype(getObjectPrototype());
				if (realmArrayProto != null) {
					return realmArrayProto;
				}
				p = created;
				p.realm = this;
				realmArrayProto = p;
				if (realmArrayCtor == null) {
					JSArrayConstructor ac = LazyArray.createArrayConstructor(p, null);
					ac.realm = this;
					realmArrayCtor = ac;
				}
			} finally {
				CURRENT.set(prev);
			}
			return p;
		}
	}

	public JSArrayConstructor getArrayCtor() {
		JSArrayConstructor c = realmArrayCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmArrayCtor;
			if (c != null) return c;
			// Array constructor 的唯一创建/发布路径在 getArrayPrototypeInstance()；这里只触发并复用，
			// 避免第二个 ctor 覆盖发布导致并发调用者拿到孤儿实例。
			getArrayPrototypeInstance();
			c = realmArrayCtor;
			if (c == null) {
				// 防御分支：正常不可达。
				ensureNeutralLazyInit(LazyArray.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyArray.createArrayConstructor(getArrayPrototypeInstance(), getFunctionPrototype());
					c.realm = this;
					realmArrayCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			}
			return c;
		}
	}

	public JSObject getRegExpPrototype() {
		JSObject p = realmRegExpProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmRegExpProto;
			if (p != null) return p;
				ensureNeutralLazyInit(JSRegExp.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = JSRegExp.createRegExpPrototype(getObjectPrototype());
					realmRegExpProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getRegExpCtor() {
		JSObject c = realmRegExpCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmRegExpCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyMisc.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyMisc.createRegExp(getRegExpPrototype());
					realmRegExpCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getPromisePrototype() {
		JSObject p = realmPromiseProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmPromiseProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazyPromise.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazyPromise.createPromisePrototype();
					realmPromiseProto = p;
					if (realmPromiseCtor == null) {
						realmPromiseCtor = LazyPromise.createPromiseConstructor(p);
					}
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getPromiseCtor() {
		JSObject c = realmPromiseCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmPromiseCtor;
			if (c != null) return c;
			// Promise constructor 的唯一创建/发布路径在 getPromisePrototype()；这里只触发并复用，
			// 避免第二个 ctor 覆盖发布导致并发调用者拿到孤儿实例。
			getPromisePrototype();
			c = realmPromiseCtor;
			if (c == null) {
				// 防御分支：正常不可达。
				ensureNeutralLazyInit(LazyPromise.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyPromise.createPromiseConstructor(getPromisePrototype());
					realmPromiseCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			}
			return c;
		}
	}

	public JSObject getDatePrototype() {
		JSObject p = realmDateProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmDateProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazyDate.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazyDate.createDatePrototype();
					realmDateProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getDateCtor() {
		JSObject c = realmDateCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmDateCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyDate.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyDate.createDateConstructor(getDatePrototype());
					realmDateCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getBooleanPrototype() {
		JSObject p = realmBooleanProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmBooleanProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazyPrimitiveConstructors.createBooleanPrototype();
					realmBooleanProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getBooleanCtor() {
		JSObject c = realmBooleanCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmBooleanCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyPrimitiveConstructors.createBooleanConstructor(getBooleanPrototype());
					realmBooleanCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getNumberPrototype() {
		JSObject p = realmNumberProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmNumberProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazyPrimitiveConstructors.createNumberPrototype();
					realmNumberProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getNumberCtor() {
		JSObject c = realmNumberCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmNumberCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyPrimitiveConstructors.createNumberConstructor(getNumberPrototype());
					realmNumberCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getStringPrototype() {
		JSObject p = realmStringProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmStringProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazyPrimitiveConstructors.createStringPrototype();
					realmStringProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getStringCtor() {
		JSObject c = realmStringCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmStringCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyPrimitiveConstructors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyPrimitiveConstructors.createStringConstructor(getStringPrototype());
					realmStringCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getSymbolPrototype() {
		JSObject p = realmSymbolProto;
		if (p != null) return p;
		synchronized (this) {
			p = realmSymbolProto;
			if (p != null) return p;
				ensureNeutralLazyInit(LazySymbol.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					p = LazySymbol.createSymbolPrototype();
					realmSymbolProto = p;
				} finally {
					CURRENT.set(prev);
				}
			return p;
		}
	}

	public JSObject getSymbolCtor() {
		JSObject c = realmSymbolCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmSymbolCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazySymbol.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazySymbol.createSymbolConstructor(getSymbolPrototype());
					realmSymbolCtor = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public Map<String, JSSymbol> getSymbolRegistry() {
		Map<String, JSSymbol> r = realmSymbolRegistry;
		if (r != null) return r;
		synchronized (this) {
			r = realmSymbolRegistry;
			if (r == null) {
				r = new java.util.concurrent.ConcurrentHashMap<>();
				realmSymbolRegistry = r;
			}
			return r;
		}
	}

	public JSObject getMathObj() {
		JSObject m = realmMathObj;
		if (m != null) return m;
		synchronized (this) {
			m = realmMathObj;
			if (m != null) return m;
				ensureNeutralLazyInit(LazyMath.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					m = LazyMath.createMath();
					m.realm = this;
					realmMathObj = m;
				} finally {
					CURRENT.set(prev);
				}
			return m;
		}
	}

	public JSObject getJsonObj() {
		JSObject j = realmJsonObj;
		if (j != null) return j;
		synchronized (this) {
			j = realmJsonObj;
			if (j != null) return j;
				ensureNeutralLazyInit(JSJSON.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					j = JSJSON.createJSONObject(getObjectPrototype());
					realmJsonObj = j;
				} finally {
					CURRENT.set(prev);
				}
			return j;
		}
	}

	public JSObject getConsoleObj() {
		JSObject c = realmConsoleObj;
		if (c != null) return c;
		synchronized (this) {
			c = realmConsoleObj;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyConsole.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try {
					c = LazyConsole.createConsole(getPrintFn(), getObjectPrototype());
					realmConsoleObj = c;
				} finally {
					CURRENT.set(prev);
				}
			return c;
		}
	}

	public JSObject getErrorCtor() {
		JSObject c = realmErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("Error"); realmErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getTypeErrorCtor() {
		JSObject c = realmTypeErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmTypeErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("TypeError"); realmTypeErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getRangeErrorCtor() {
		JSObject c = realmRangeErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmRangeErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("RangeError"); realmRangeErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getSyntaxErrorCtor() {
		JSObject c = realmSyntaxErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmSyntaxErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("SyntaxError"); realmSyntaxErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getReferenceErrorCtor() {
		JSObject c = realmReferenceErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmReferenceErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("ReferenceError"); realmReferenceErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getUriErrorCtor() {
		JSObject c = realmUriErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmUriErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("URIError"); realmUriErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}
	public JSObject getEvalErrorCtor() {
		JSObject c = realmEvalErrorCtor;
		if (c != null) return c;
		synchronized (this) {
			c = realmEvalErrorCtor;
			if (c != null) return c;
				ensureNeutralLazyInit(LazyErrors.class);
				JSContext prev = CURRENT.get();
				CURRENT.set(this);
				try { c = LazyErrors.createErrorConstructor("EvalError"); realmEvalErrorCtor = c; } finally { CURRENT.set(prev); }
			return c;
		}
	}

	public JSBuiltinMethod getPrintFn() {
		JSBuiltinMethod f = realmPrintFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmPrintFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmPrintFn = f = LazyMisc.createPrint();
			return f;
		}
	}
	public JSBuiltinMethod getImportClassFn() {
		JSBuiltinMethod f = realmImportClassFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmImportClassFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmImportClassFn = f = LazyMisc.createImportClass();
			return f;
		}
	}
	public JSBuiltinMethod getImportPackageFn() {
		JSBuiltinMethod f = realmImportPackageFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmImportPackageFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmImportPackageFn = f = LazyMisc.createImportPackage();
			return f;
		}
	}
	public JSBuiltinMethod getParseIntFn() {
		JSBuiltinMethod f = realmParseIntFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmParseIntFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmParseIntFn = f = LazyMisc.createParseInt();
			return f;
		}
	}
	public JSBuiltinMethod getParseFloatFn() {
		JSBuiltinMethod f = realmParseFloatFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmParseFloatFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmParseFloatFn = f = LazyMisc.createParseFloat();
			return f;
		}
	}
	public JSBuiltinMethod getIsNaNFn() {
		JSBuiltinMethod f = realmIsNaNFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmIsNaNFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmIsNaNFn = f = LazyMisc.createIsNaN();
			return f;
		}
	}
	public JSBuiltinMethod getIsFiniteFn() {
		JSBuiltinMethod f = realmIsFiniteFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmIsFiniteFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmIsFiniteFn = f = LazyMisc.createIsFinite();
			return f;
		}
	}
	public JSBuiltinMethod getEvalFn() {
		JSBuiltinMethod f = realmEvalFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmEvalFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyMisc.class);
			realmEvalFn = f = LazyMisc.createEval();
			return f;
		}
	}
	public JSBuiltinMethod getQueueMicrotaskFn() {
		JSBuiltinMethod f = realmQueueMicrotaskFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmQueueMicrotaskFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyPromise.class);
			realmQueueMicrotaskFn = f = makeMethod("queueMicrotask", 1, LazyPromise.QUEUE_MICROTASK);
			return f;
		}
	}

	/** arguments[Symbol.iterator]：每个 realm 独立实例（不要共享 JVM 级 LazyArray.VALUES_FN，否则跨 realm 可见/可改）。 */
	public JSBuiltinMethod getArrayValuesFn() {
		JSBuiltinMethod f = realmArrayValuesFn;
		if (f != null) return f;
		synchronized (this) {
			f = realmArrayValuesFn;
			if (f != null) return f;
			ensureNeutralLazyInit(LazyArray.class);
			JSContext prev = CURRENT.get();
			CURRENT.set(this);
			try {
				f = LazyArray.createValuesFn();
				f.realm = this;
				realmArrayValuesFn = f;
			} finally {
				CURRENT.set(prev);
			}
			return f;
		}
	}

	public static JSBuiltinMethod currentArrayValuesFn() {
		JSContext cx = CURRENT.get();
		if (cx != null) return cx.getArrayValuesFn();
		ensureNeutralLazyInit(LazyArray.class);
		return LazyArray.VALUES_FN;
	}

	public static JSObject currentObjectPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getObjectPrototype() : LazyObject.OBJECT_PROTOTYPE; }
	public static JSArray  currentArrayPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getArrayPrototypeInstance() : LazyArray.ARRAY_PROTOTYPE; }
	public static JSObject currentFunctionPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getFunctionPrototype() : LazyFunction.FUNCTION_PROTOTYPE; }
	public static JSObject currentRegExpPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getRegExpPrototype() : JSRegExp.REGEXP_PROTOTYPE; }
	public static JSObject currentPromisePrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getPromisePrototype() : LazyPromise.PROMISE_PROTOTYPE; }
	public static JSObject currentDatePrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getDatePrototype() : LazyDate.DATE_PROTOTYPE; }
	public static JSObject currentBooleanPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getBooleanPrototype() : LazyPrimitiveConstructors.BOOLEAN_PROTOTYPE; }
	public static JSObject currentNumberPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getNumberPrototype() : LazyPrimitiveConstructors.NUMBER_PROTOTYPE; }
	public static JSObject currentStringPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getStringPrototype() : LazyPrimitiveConstructors.STRING_PROTOTYPE; }
	public static JSObject currentSymbolPrototype() { JSContext cx = CURRENT.get(); return cx != null ? cx.getSymbolPrototype() : LazySymbol.SYMBOL_PROTOTYPE; }
	public static JSObject currentMath() { JSContext cx = CURRENT.get(); return cx != null ? cx.getMathObj() : LazyMath.MATH; }
	public static JSObject currentErrorCtor() { JSContext cx = CURRENT.get(); return cx != null ? cx.getErrorCtor() : LazyErrors.ERROR; }
	public static JSObject currentTypeErrorCtor() { JSContext cx = CURRENT.get(); return cx != null ? cx.getTypeErrorCtor() : LazyErrors.TYPE_ERROR; }
	public static JSObject currentRangeErrorCtor() { JSContext cx = CURRENT.get(); return cx != null ? cx.getRangeErrorCtor() : LazyErrors.RANGE_ERROR; }
	public static JSObject currentSyntaxErrorCtor() { JSContext cx = CURRENT.get(); return cx != null ? cx.getSyntaxErrorCtor() : LazyErrors.SYNTAX_ERROR; }
	public static JSObject currentReferenceErrorCtor() { JSContext cx = CURRENT.get(); return cx != null ? cx.getReferenceErrorCtor() : LazyErrors.REFERENCE_ERROR; }
	public static boolean  isBuiltinDateCtor(Object ctor) {
		if (ctor == null) return false;
		JSContext cx = CURRENT.get();
		if (cx != null && cx.realmDateCtor != null && ctor == cx.realmDateCtor) return true;
		// 静态默认比较只在无 realm 上下文中成立；先中性 clinit，避免首个 realm 捕获 LazyDate
		// （可达路径：Array.from/of、Reflect.construct、spread-new、new 慢路径 → JSLinker.newGeneric）。
		ensureNeutralLazyInit(LazyDate.class);
		return ctor == LazyDate.DATE;
	}
	public static boolean  isBuiltinSymbolCtor(Object ctor) {
		if (ctor == null) return false;
		JSContext cx = CURRENT.get();
		if (cx != null && cx.realmSymbolCtor != null && ctor == cx.realmSymbolCtor) return true;
		// 同 isBuiltinDateCtor：静态默认比较前先中性 clinit，避免 LazySymbol 静态默认被首个 realm 捕获。
		ensureNeutralLazyInit(LazySymbol.class);
		return ctor == LazySymbol.SYMBOL;
	}
	public static boolean  isBuiltinEval(JSContext cx, Object fn) {
		if (fn == null) return false;
		JSContext eff = cx != null ? cx : CURRENT.get();
		if (eff != null && eff.realmEvalFn != null && fn == eff.realmEvalFn) return true;
		ensureNeutralLazyInit(LazyMisc.class);
		return fn == LazyMisc.EVAL;
	}

	private Object resolveLazyGlobal(int slot) {
		Object val = null;
		if (slot == SLOT_NAN) { val = Double.NaN; } else if (slot == SLOT_INFINITY) {
			val = Double.POSITIVE_INFINITY;
		} else if (slot == SLOT_UNDEFINED) {
			val = JSUndefined.INSTANCE;
		} else if (slot == SLOT_JSOPS) {
			val = JSOps.class;
		} else if (slot == SLOT_PRINT) {
			val = getPrintFn();
		} else if (slot == SLOT_CONSOLE) {
			val = getConsoleObj();
		} else if (slot == SLOT_MATH) {
			val = getMathObj();
		} else if (slot == SLOT_IMPORT_CLASS) {
			val = getImportClassFn();
		} else if (slot == SLOT_PACKAGES) {
			synchronized (this) {
				if (realmPackagesObj == null) realmPackagesObj = new LazyMisc.PackageObject("");
				val = realmPackagesObj;
			}
		} else if (slot == SLOT_REGEXP) {
			val = getRegExpCtor();
		} else if (slot == SLOT_OBJECT) {
			val = getObjectCtor();
		} else if (slot == SLOT_ARRAY) {
			val = getArrayCtor();
		} else if (slot == SLOT_JAVA) {
			ensureNeutralLazyInit(LazyMisc.class);
			synchronized (this) {
				if (realmJavaObj == null) realmJavaObj = LazyMisc.createJavaObject();
				val = realmJavaObj;
			}
		} else if (slot == SLOT_JAVA_PKG) {
			synchronized (this) {
				if (realmJavaPkgObj == null) realmJavaPkgObj = new LazyMisc.PackageObject("java");
				val = realmJavaPkgObj;
			}
		} else if (slot == SLOT_JAVAX_PKG) {
			synchronized (this) {
				if (realmJavaxPkgObj == null) realmJavaxPkgObj = new LazyMisc.PackageObject("javax");
				val = realmJavaxPkgObj;
			}
		} else if (slot == SLOT_ERROR) {
			val = getErrorCtor();
		} else if (slot == SLOT_TYPE_ERROR) {
			val = getTypeErrorCtor();
		} else if (slot == SLOT_RANGE_ERROR) {
			val = getRangeErrorCtor();
		} else if (slot == SLOT_SYNTAX_ERROR) {
			val = getSyntaxErrorCtor();
		} else if (slot == SLOT_REFERENCE_ERROR) {
			val = getReferenceErrorCtor();
		} else if (slot == SLOT_URI_ERROR) {
			val = getUriErrorCtor();
		} else if (slot == SLOT_EVAL_ERROR) {
			val = getEvalErrorCtor();
		} else if (slot == SLOT_BOOLEAN) {
			val = getBooleanCtor();
		} else if (slot == SLOT_NUMBER) {
			val = getNumberCtor();
		} else if (slot == SLOT_STRING) {
			val = getStringCtor();
		} else if (slot == SLOT_FUNCTION) {
			ensureNeutralLazyInit(LazyFunction.class);
			synchronized (this) {
				// Function.prototype 的装配（getFunctionPrototype，CURRENT=this）是 realm Function ctor 的
				// 唯一创建/发布路径。这里只触发并复用：若直接调用 createFunctionConstructor(this)，
				// 其内部 super(currentFunctionPrototype()) 会跟随解析线程的 CURRENT（可能为 null），
				// 得到 neutral/其它 realm 的 Function.prototype，并覆盖发布成第二个 ctor
				//（Function.prototype.constructor !== Function）。
				if (realmFunctionCtor == null) {
					getFunctionPrototype();
					if (realmFunctionCtor == null) {
						// 防御分支：正常不可达；仍在 CURRENT=this 下创建，保证 [[Prototype]] 正确。
						JSContext prev = CURRENT.get();
						CURRENT.set(this);
						try {
							realmFunctionCtor = LazyFunction.createFunctionConstructor(this);
						} finally {
							CURRENT.set(prev);
						}
					}
				}
				val = realmFunctionCtor;
			}
		} else if (slot == SLOT_PROXY) {
			ensureNeutralLazyInit(LazyProxy.class);
			synchronized (this) {
				if (realmProxyCtor == null) realmProxyCtor = new ProxyConstructor();
				val = realmProxyCtor;
			}
		} else if (slot == SLOT_REFLECT) {
			ensureNeutralLazyInit(LazyReflect.class);
			synchronized (this) {
				if (realmReflectObj == null) realmReflectObj = LazyReflect.createReflect();
				val = realmReflectObj;
			}
		} else if (slot == SLOT_DATE) {
			val = getDateCtor();
		} else if (slot == SLOT_PROMISE) {
			val = getPromiseCtor();
		} else if (slot == SLOT_QUEUE_MICROTASK) {
			val = getQueueMicrotaskFn();
		} else if (slot == SLOT_GLOBAL_THIS || slot == SLOT_THIS || slot == SLOT_WINDOW || slot == SLOT_GLOBAL) {
			val = getGlobalThis();
		} else if (slot == SLOT_DOLLAR_262) {
			val = new Dollar262(this);
		} else if (slot == SLOT_SYMBOL) {
			val = getSymbolCtor();
		} else if (slot == SLOT_REQUIRE) {
			val = getModuleManager().getRequireFunction();
		} else if (slot == SLOT_IMPORT_PACKAGE || slot == SLOT_IMPORT_PACKAGES) {
			val = getImportPackageFn();
		} else if (slot == SLOT_JSON) {
			val = getJsonObj();
		} else if (slot == SLOT_PARSE_INT) {
			val = getParseIntFn();
		} else if (slot == SLOT_PARSE_FLOAT) {
			val = getParseFloatFn();
		} else if (slot == SLOT_IS_NAN) {
			val = getIsNaNFn();
		} else if (slot == SLOT_IS_FINITE) {
			val = getIsFiniteFn();
		} else if (slot == SLOT_EVAL) {
			val = getEvalFn();
		}

		if (val != null) {
			ensureGlobalSlotCapacity(slot);
			globalSlots[slot] = val;
			invalidateSlotSwitchPoint(slot, false);
			return val;
		}

		String name = getGlobalSlotName(slot);
		if (name != null) {
			Object resolved = resolveVariableByName(name, slot);
			if (resolved != JSUndefined.INSTANCE) {
				return resolved;
			}
		}

		return JSUndefined.INSTANCE;
	}

	private Object resolveVariableByName(String name, int slot) {
		// 1. 首字母大写命名启发式前置拦截 (PascalCase Heuristic)
		// Java 类名规范绝大多数首字母大写；普通 JS 小写变量 (如 i, count, foo) 0 耗时瞬间跳过，杜绝 99.9% 无用异常探测
		if (name.isEmpty() || !Character.isUpperCase(name.charAt(0))) {
			return JSUndefined.INSTANCE;
		}

		// 2. 负缓存检查 (Negative Cache / Absence Cache)
		// 若此前已探明该名称在所有已导入包中均不存在，直接 O(1) 快退，绝不重复调用 Class.forName
		synchronized (globals) {
			if (negativeClassCache.contains(name)) {
				return JSUndefined.INSTANCE;
			}
		}

		// 3. 遍历 importedPackages 按导入顺序探测
		if (!importedPackages.isEmpty()) {
			for (String pkg : importedPackages) {
				String fqcn = pkg + "." + name;
				try {
					Class<?> c = Class.forName(fqcn);
					synchronized (globals) {
						globals.put(name, c);
					}
					if (slot >= 0) {
						ensureGlobalSlotCapacity(slot);
						globalSlots[slot] = c;
						invalidateSlotSwitchPoint(slot, false);
					}
					return c;
				} catch (ClassNotFoundException ignored) {
				}
			}
		}

		// 4. 全限定类名探测 (例如直接写 java.util.ArrayList 或 com.example.Foo)
		try {
			Class<?> c = Class.forName(name);
			synchronized (globals) {
				globals.put(name, c);
			}
			if (slot >= 0) {
				ensureGlobalSlotCapacity(slot);
				globalSlots[slot] = c;
				invalidateSlotSwitchPoint(slot, false);
			}
			return c;
		} catch (ClassNotFoundException ignored) {
		}

		// 5. 探明不存在：计入负缓存，避免后续重复触发异常与反射开销
		synchronized (globals) {
			negativeClassCache.add(name);
		}

		return JSUndefined.INSTANCE;
	}

	private synchronized void ensureGlobalSlotCapacity(int slot) {
		if (slot >= globalSlots.length) {
			int newLen = Math.max(globalSlots.length * 2, slot + 1);
			globalSlots = Arrays.copyOf(globalSlots, newLen);
			globalSlotSwitchPoints = Arrays.copyOf(globalSlotSwitchPoints, newLen);
			globalSlotMutable = Arrays.copyOf(globalSlotMutable, newLen);
		}
	}

	public boolean isSlotMutable(int slot) {
		boolean[] m = this.globalSlotMutable;
		return slot >= 0 && slot < m.length && m[slot];
	}

	public synchronized SwitchPoint getStableSlotSwitchPoint(int slot) {
		if (slot < 0 || slot >= globalSlots.length || globalSlots[slot] == null || globalSlotMutable[slot]) {
			return null;
		}
		SwitchPoint sp = globalSlotSwitchPoints[slot];
		if (sp == null || sp.hasBeenInvalidated()) {
			sp = new SwitchPoint();
			globalSlotSwitchPoints[slot] = sp;
		}
		return sp;
	}

	private synchronized void invalidateSlotSwitchPoint(int slot, boolean markMutableIfObserved) {
		if (slot >= 0 && slot < globalSlotSwitchPoints.length) {
			SwitchPoint sp = globalSlotSwitchPoints[slot];
			if (sp != null && !sp.hasBeenInvalidated()) {
				if (markMutableIfObserved) {
					globalSlotMutable[slot] = true;
				}
				globalSlotSwitchPoints[slot] = null;
				SwitchPoint.invalidateAll(new SwitchPoint[]{ sp });
			}
		}
	}

	public synchronized void set(String name, Object value) {
		synchronized (globals) {
			globals.put(name, value == null ? NULL_VALUE : value);
			negativeClassCache.remove(name);
		}
		int slot = getGlobalSlot(name);
		ensureGlobalSlotCapacity(slot);
		globalSlots[slot] = value == null ? NULL_VALUE : value;
		invalidateSlotSwitchPoint(slot, true);
		invalidateWatchedSlot(slot);
		if (slot == SLOT_MATH) {
			invalidateMathProtector();
		}
	}

	public Object get(String name) {
		int      slot  = GLOBAL_SLOT_REGISTRY.getOrDefault(name, -1);
		Object[] slots = this.globalSlots;
		if (slot >= 0 && slot < slots.length) {
			Object val = slots[slot];
			if (val == NULL_VALUE) return null;
			if (val != null) return val;
		}
		Object val;
		synchronized (globals) {
			val = globals.get(name);
		}
		if (val != null) {
			if (val == NULL_VALUE) return null;
			if (slot >= 0) {
				ensureGlobalSlotCapacity(slot);
				globalSlots[slot] = val;
				invalidateSlotSwitchPoint(slot, false);
			}
			return val;
		}
		if (slot >= 0) {
			Object resolved = resolveLazyGlobal(slot);
			if (resolved != JSUndefined.INSTANCE) {
				return resolved;
			}
		} else {
			Object resolved = resolveVariableByName(name, -1);
			if (resolved != JSUndefined.INSTANCE) {
				return resolved;
			}
		}
		return JSUndefined.INSTANCE;
	}

	public static JSObject getArrayPrototype() {
		return currentArrayPrototype();
	}

	public final Object getSlot(int slot) {
		return getSlotFast(slot);
	}

	public final Object getSlotFast(int slot) {
		Object[] slots = this.globalSlots;
		if (slot >= 0 && slot < slots.length) {
			Object val = slots[slot];
			if (val == NULL_VALUE) return null;
			if (val != null) return val;
		}
		return resolveLazyGlobal(slot);
	}

	public synchronized final void setSlot(int slot, Object value) {
		ensureGlobalSlotCapacity(slot);
		globalSlots[slot] = value == null ? NULL_VALUE : value;
		invalidateSlotSwitchPoint(slot, true);
		invalidateWatchedSlot(slot);
		if (slot == SLOT_MATH) {
			invalidateMathProtector();
		}
	}

	public Map<String, Object> getGlobals() {
		return globals;
	}

	public static Object getBuiltinEval() {
		ensureNeutralLazyInit(LazyMisc.class);
		return LazyMisc.EVAL;
	}

	public Object eval(String code) {
		return eval(code, "eval.js");
	}

	public Object evalDirect(String code, boolean callerStrict,
	                         java.util.Set<String> callerImmutableFnNames,
	                         java.util.Set<String> callerConstVars) {
		JSContext old = CURRENT.get();
		CURRENT.set(this);
		try {
			JSLexer      lexer   = new JSLexer(code);
			List<Token>  tokens  = lexer.tokenize();
			JSParser     parser  = new JSParser(tokens);
			Node.Program program = parser.parse();
			JSScript     script  = JSCompiler.compileDirectEval(program, "eval.js", callerStrict, callerImmutableFnNames, callerConstVars);
			return script.run(this);
		} catch (Throwable t) {
			if (t instanceof RuntimeException) {
				throw (RuntimeException) t;
			}
			throw new RuntimeException("Script execution error: " + t.getMessage(), t);
		} finally {
			CURRENT.set(old);
		}
	}

	public Object eval(String code, String sourceFile) {
		JSContext old = CURRENT.get();
		CURRENT.set(this);
		try {
			JSLexer      lexer   = new JSLexer(code);
			List<Token>  tokens  = lexer.tokenize();
			JSParser     parser  = new JSParser(tokens);
			Node.Program program = parser.parse();

			if (ModuleTransformer.hasModuleSyntax(program)) {
				return evalModule(code, sourceFile != null ? sourceFile : "eval_module.js");
			}

			JSScript script = JSCompiler.compile(program, sourceFile != null ? sourceFile : "eval.js");
			return script.run(this);
		} catch (Throwable t) {
			if (t instanceof RuntimeException) {
				throw (RuntimeException) t;
			}
			throw new RuntimeException("Script execution error: " + t.getMessage(), t);
		} finally {
			CURRENT.set(old);
		}
	}

	public Object evalModule(String code) {
		return evalModule(code, "eval_module.js");
	}

	public Object evalModule(String code, String filename) {
		JSContext old = CURRENT.get();
		CURRENT.set(this);
		try {
			String fn = (filename != null && !filename.isEmpty()) ? filename : "eval_module.js";
			JSFunction moduleFunc = JSCompiler.compileModule(code, fn);
			JSObject   exports    = new JSObject();
			JSModule   module     = new JSModule("eval_module", fn, "", null);
			module.setExports(exports);
			RequireFunction localRequire = getModuleManager().createRequireFunction(module);
			Object[] args = new Object[]{
			 exports,
			 localRequire,
			 module,
			 fn,
			 ""
			};
			moduleFunc.call(this, exports, args);
			return module.getExports();
		} catch (Throwable t) {
			if (t instanceof RuntimeException re) throw re;
			throw new RuntimeException("Error evaluating module: " + t.getMessage(), t);
		} finally {
			CURRENT.set(old);
		}
	}

	private volatile JSModuleManager moduleManager;

	public JSModuleManager getModuleManager() {
		JSModuleManager mgr = this.moduleManager;
		if (mgr == null) {
			synchronized (this) {
				mgr = this.moduleManager;
				if (mgr == null) {
					mgr = new JSModuleManager(this);
					this.moduleManager = mgr;
				}
			}
		}
		return mgr;
	}

	public void setModuleManager(JSModuleManager moduleManager) {
		this.moduleManager = moduleManager;
	}

	public Object require(String specifier) {
		return getModuleManager().require(specifier, null);
	}

	public JSModule loadModule(String specifier) {
		return getModuleManager().load(specifier, null);
	}

	public void registerModule(String id, String code) {
		ModuleResolver resolver = getModuleManager().getResolver();
		if (resolver instanceof CompositeModuleResolver cmr) {
			cmr.getVirtualResolver().register(id, code);
		} else if (resolver instanceof VirtualModuleResolver vmr) {
			vmr.register(id, code);
		} else {
			CompositeModuleResolver cmr = new CompositeModuleResolver();
			cmr.addResolverFirst(resolver);
			cmr.getVirtualResolver().register(id, code);
			setModuleManager(new JSModuleManager(this, cmr));
		}
	}

	public void registerModuleInstance(String id, Object instance) {
		ModuleResolver resolver = getModuleManager().getResolver();
		if (resolver instanceof CompositeModuleResolver cmr) {
			cmr.getVirtualResolver().registerInstance(id, instance);
		} else if (resolver instanceof VirtualModuleResolver vmr) {
			vmr.registerInstance(id, instance);
		} else {
			CompositeModuleResolver cmr = new CompositeModuleResolver();
			cmr.addResolverFirst(resolver);
			cmr.getVirtualResolver().registerInstance(id, instance);
			setModuleManager(new JSModuleManager(this, cmr));
		}
	}
}
