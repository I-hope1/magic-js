package hope.magic.js.runtime;

import hope.magic.js.runtime.JSLinker.PolySnapshot;

import java.lang.invoke.*;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

public class ChainedCallSite extends MutableCallSite {
	public static final int MAX_CHAIN_DEPTH = 5; // Shape 种类 <= 5 时使用链式 Guard (覆盖常见 4~5 形态多态), > 5 时自动演化为 Megamorphic 缓存表
	public static final int FLAT_INVOKE_CAP = clampCap(Integer.getInteger("magic.js.flat.invoke.cap", MAX_CHAIN_DEPTH));

	private static int clampCap(int val) {
		return (val < 0) ? 0 : Math.min(val, MAX_CHAIN_DEPTH);
	}
	private volatile    int          chainDepth      = 0;
	private volatile    boolean      megamorphic     = false;
	private             MethodHandle megamorphicTarget;

	private final List<WeakReference<Class<?>>> recordedClasses = new ArrayList<>(4);

	private volatile int       polyCount       = 0;
	// 惰性分配：只有真正记录到 shape 的调用点才需要这两个数组（每个 5 槽位数组 ≈ 56B，
	// 非压缩指针下 600+ 站点合计数十 KB，且与调用点数量成正比）。
	private JSShape[] recordedShapes;
	private long[]    recordedEntries;
	public static long packCacheEntry(int shapeId, byte type, int offset) {
		return ((long) shapeId << 32) | (((long) type & 0xFF) << 24) | (offset & 0xFFFFFFL);
	}
	public static int unpackShapeId(long entry) { return (int) (entry >>> 32); }
	public static byte unpackType(long entry) { return (byte) ((entry >>> 24) & 0xFF); }
	public static int unpackOffset(long entry) { return (int) (entry & 0xFFFFFFL); }

	// Offset-Equivalent IC (同偏移多态状态)
	private volatile int     commonOffset     = -1;
	private volatile byte    commonType       = -1;
	private volatile boolean offsetEquivalent = true;
	private volatile int     propId           = -1;
	private          boolean strict           = false;

	public boolean isStrict() { return strict; }
	public void setStrict(boolean strict) { this.strict = strict; }

	public void setPropId(int propId) {
		this.propId = propId;
	}

	public int getPropId() {
		return propId;
	}

	// Megamorphic 多槽直接映射表 (Direct Mapped Fast Shape->Offset Cache)
	public static final int CACHE_SIZE  = Integer.getInteger("magic.cache.size", 512);
	public static final int CACHE_SHIFT = 32 - Integer.numberOfTrailingZeros(CACHE_SIZE);
	public static final int PHI_32      = 0x9E3779B9; // 黄金比例常数

	public static final boolean   ENABLE_STATS = Boolean.getBoolean("magic.cache.stats");
	public static final LongAdder STATS_HITS   = new LongAdder();
	public static final LongAdder STATS_MISSES = new LongAdder();

	public static final int DEFAULT_C2_NESTED_FANOUT_LIMIT = 16;
	public static final int DEFAULT_GRAAL_NESTED_FANOUT_LIMIT = 0;

	/**
	 * 嵌套多态 invoke 扇出限流阈值：
	 * - 显式指定 {@code -Dmagic.js.nested.fanout.limit=<N>} 时始终优先生效；
	 * - 未显式指定时按当前 JIT 自适应：检测到 {@code UseJVMCICompiler=true} 默认为 {@code 0}（禁用），
	 *   否则回落为 {@code 6}（非 JVMCI JDK 抛出 {@code IllegalArgumentException} 等异常时同样回落为 {@code 6}）。
	 *
	 * <p>实测范围说明：
	 * - Graal JIT 默认 {@code 0} 目前仅在 Oracle GraalVM 21 (21.0.12+7-LTS-jvmci-23.1-b96) 上验证，
	 *   不代表所有 GraalVM 版本均一致；
	 * - P22 在 4 核 aarch64 上复测（同会话交错 6 reps 中位数）：6 -> 16 使 deltablue 7961 -> 7204 ms（-9.5%，
	 *   且 6 组样本与 16 组样本完全不重叠）、splay -0.1%、richards -1.0%，故 C2 默认值由 6 上调为 16；
	 *   提高该阈值让 3~5 形态的 invoke 站点保留扁平直调表，而不是被扇出限流提前降级为 megamorphic 缓存查找。
	 */
	public static final int NESTED_FANOUT_LIMIT = resolveNestedFanoutLimit(
	 System.getProperty("magic.js.nested.fanout.limit")
	);

	public static boolean isJvmciCompilerEnabled() {
		// 廉价前置过滤：HotSpot 仅在 EnableJVMCI 时导出 jdk.internal.vm.ci.enabled=true（JDK 21/24/25 均适用，不依赖易变的 java.vm.version 格式）。
		// 非 JVMCI JDK 在此处直接返回 false（~0 ms，不触发 ManagementFactory/JMX 类加载，独立 JVM 可省约 14 ms）。
		if (!isJvmciEnabledProperty(System.getProperty("jdk.internal.vm.ci.enabled"))) {
			return false;
		}
		try {
			com.sun.management.HotSpotDiagnosticMXBean mx =
			 java.lang.management.ManagementFactory.getPlatformMXBean(com.sun.management.HotSpotDiagnosticMXBean.class);
			if (mx == null) return false;
			com.sun.management.VMOption opt = mx.getVMOption("UseJVMCICompiler");
			return opt != null && "true".equalsIgnoreCase(opt.getValue());
		} catch (Throwable ignored) {
			// 非 JVMCI JDK 会抛出 IllegalArgumentException；缺少 jdk.management 时可能抛 LinkageError，统一保守回落
			return false;
		}
	}

	public static boolean isJvmciEnabledProperty(String propValue) {
		return "true".equalsIgnoreCase(propValue);
	}

	public static int resolveNestedFanoutLimit(String explicitProp) {
		if (explicitProp != null) {
			String trimmed = explicitProp.trim();
			if (!trimmed.isEmpty()) {
				try {
					return Integer.decode(trimmed);
				} catch (NumberFormatException ignored) {
				}
			}
		}
		return isJvmciCompilerEnabled() ? DEFAULT_GRAAL_NESTED_FANOUT_LIMIT : DEFAULT_C2_NESTED_FANOUT_LIMIT;
	}

	public static int resolveNestedFanoutLimit(String explicitProp, boolean jvmciEnabled) {
		if (explicitProp != null) {
			String trimmed = explicitProp.trim();
			if (!trimmed.isEmpty()) {
				try {
					return Integer.decode(trimmed);
				} catch (NumberFormatException ignored) {
					// 与 Integer.getInteger 行为一致：非法数字时回落到默认值
				}
			}
		}
		return jvmciEnabled ? DEFAULT_GRAAL_NESTED_FANOUT_LIMIT : DEFAULT_C2_NESTED_FANOUT_LIMIT;
	}
	public static final boolean CENSUS = Boolean.getBoolean("magic.js.ic.census");
	public static final String  FORCE_MEGA_SPEC = System.getProperty("magic.js.force.mega.sites", "").trim();
	public static final boolean TRACK_CALLER_META = CENSUS || !FORCE_MEGA_SPEC.isEmpty();
	private static final java.util.concurrent.ConcurrentLinkedQueue<WeakReference<ChainedCallSite>> CENSUS_SITES =
	 CENSUS ? new java.util.concurrent.ConcurrentLinkedQueue<>() : null;
	private static final java.util.concurrent.ConcurrentHashMap<String, String> CENSUS_FUNCTIONS =
	 CENSUS ? new java.util.concurrent.ConcurrentHashMap<>() : null;
	private static final java.util.concurrent.ConcurrentHashMap<String, CallerMeta> CALLER_META_MAP =
	 TRACK_CALLER_META ? new java.util.concurrent.ConcurrentHashMap<>() : null;

	private record CallerMeta(String name, int line) {}

	private record ForceRule(String selector, String method, int cap) {}

	private static final List<ForceRule> FORCE_MEGA_RULES = parseForceMegaRules(FORCE_MEGA_SPEC);

	private static List<ForceRule> parseForceMegaRules(String spec) {
		if (spec == null || spec.isEmpty()) return Collections.emptyList();
		List<ForceRule> rules = new ArrayList<>();
		for (String raw : spec.split(",")) {
			String tok = raw.trim();
			if (tok.isEmpty()) continue;
			int cap = 2;
			int slash = tok.lastIndexOf('/');
			if (slash > 0 && slash < tok.length() - 1) {
				try {
					cap = Math.max(0, Math.min(MAX_CHAIN_DEPTH, Integer.parseInt(tok.substring(slash + 1).trim())));
					tok = tok.substring(0, slash).trim();
				} catch (NumberFormatException ignored) { }
			}
			int colon = tok.indexOf(':');
			if (colon > 0) {
				rules.add(new ForceRule(tok.substring(0, colon).trim(), tok.substring(colon + 1).trim(), cap));
			} else {
				rules.add(new ForceRule("*", tok, cap));
			}
		}
		return rules;
	}

	public static void recordCensusFunction(String dotClassName, String name, String sourceFile, int line) {
		if (!TRACK_CALLER_META) return;
		String label = (name != null && !name.isEmpty()) ? name : "<anonymous>";
		if (CALLER_META_MAP != null) {
			CALLER_META_MAP.put(dotClassName, new CallerMeta(label, line));
		}
		if (CENSUS && CENSUS_FUNCTIONS != null) {
			String loc = (sourceFile != null ? sourceFile : "eval.js") + ":" + line;
			CENSUS_FUNCTIONS.put(dotClassName, label + " @ " + loc);
		}
	}

	static {
		if (CENSUS) {
			Runtime.getRuntime().addShutdownHook(new Thread(ChainedCallSite::dumpCensus, "magic-ic-census"));
		}
	}

	private static final java.util.concurrent.atomic.AtomicInteger STABLE_ID_SEQ = new java.util.concurrent.atomic.AtomicInteger();
	private int                stableSiteId = -1;

	private String             censusKind;
	private String             censusName;
	private String             invokeMethodName;
	private String             callerMetaDesc;
	private int                forcedInvokeCap = -1;
	private Class<?>           ownerClass;
	private volatile Class<?>[] polyInvokeTargetClasses;

	private static final class CallerGraphNode {
		final Class<?>                             fnClass;
		final List<WeakReference<ChainedCallSite>> ownedSites       = new ArrayList<>(8);
		final List<WeakReference<ChainedCallSite>> dependentCallers = new ArrayList<>(4);

		CallerGraphNode(Class<?> fnClass) {
			this.fnClass = fnClass;
		}

		synchronized void addOwnedSite(ChainedCallSite site) {
			compactAndAdd(ownedSites, site);
		}

		synchronized void addDependentCaller(ChainedCallSite site) {
			compactAndAdd(dependentCallers, site);
		}

		synchronized List<ChainedCallSite> snapshotOwned() {
			return snapshotList(ownedSites);
		}

		synchronized List<ChainedCallSite> snapshotDependents() {
			return snapshotList(dependentCallers);
		}

		private static void compactAndAdd(List<WeakReference<ChainedCallSite>> list, ChainedCallSite site) {
			for (int i = list.size() - 1; i >= 0; i--) {
				ChainedCallSite existing = list.get(i).get();
				if (existing == null) {
					list.remove(i);
				} else if (existing == site) {
					return;
				}
			}
			list.add(new WeakReference<>(site));
		}

		private static List<ChainedCallSite> snapshotList(List<WeakReference<ChainedCallSite>> list) {
			if (list.isEmpty()) return Collections.emptyList();
			List<ChainedCallSite> out = new ArrayList<>(list.size());
			for (int i = list.size() - 1; i >= 0; i--) {
				ChainedCallSite s = list.get(i).get();
				if (s == null) {
					list.remove(i);
				} else {
					out.add(s);
				}
			}
			return out;
		}
	}

	private static final ClassValue<CallerGraphNode> CALLER_GRAPH = new ClassValue<>() {
		@Override
		protected CallerGraphNode computeValue(Class<?> type) {
			return new CallerGraphNode(type);
		}
	};

	public void setOwnerClass(Class<?> cls) {
		if (NESTED_FANOUT_LIMIT <= 0 || cls == null) return;
		this.ownerClass = cls;
		CALLER_GRAPH.get(cls).addOwnedSite(this);
	}
	/** P37：反馈采集用 —— 返回该站点所属的生成类（调用者）简单名，未知时返回 "?"。 */
	public String ownerSimpleName() {
		Class<?> c = this.ownerClass;
		return c == null ? "?" : c.getSimpleName();
	}

	private static int computeClassWeight(Class<?> fnClass, int depth, Set<Class<?>> path) {
		if (fnClass == null || depth > 3 || !path.add(fnClass)) {
			return 1;
		}
		try {
			int                   weight = 1;
			List<ChainedCallSite> sites  = CALLER_GRAPH.get(fnClass).snapshotOwned();
			for (ChainedCallSite s : sites) {
				if (s.megamorphic) continue;
				if (s.invokeMethodName != null) {
					int        n       = s.polyInvokeCount;
					Class<?>[] targets = s.polyInvokeTargetClasses;
					if (n >= 2 && targets != null) {
						int limit = Math.min(n, targets.length);
						int sum   = 0;
						for (int i = 0; i < limit; i++) {
							sum += computeClassWeight(targets[i], depth + 1, path);
						}
						if (limit > 0) {
							weight += Math.max(1, sum - 1);
						}
					} else if (n == 1 && targets != null && targets.length > 0 && targets[0] != null) {
						weight += (computeClassWeight(targets[0], depth + 1, path) - 1);
					}
				} else if (!s.isOffsetEquivalent() && (s.polyCount >= 2 || s.chainDepth >= 2)) {
					weight += 1;
				}
			}
			return weight;
		} finally {
			path.remove(fnClass);
		}
	}

	private int computeProjectedSiteFanout(Class<?>[] targets, int count, Class<?> extraTarget) {
		Set<Class<?>> path = new HashSet<>(8);
		if (ownerClass != null) path.add(ownerClass);
		int sum = 0;
		if (targets != null) {
			int limit = Math.min(count, targets.length);
			for (int i = 0; i < limit; i++) {
				sum += computeClassWeight(targets[i], 1, path);
			}
		}
		if (extraTarget != null) {
			sum += computeClassWeight(extraTarget, 1, path);
		}
		return sum;
	}

	private static void notifyOwnerFanoutChanged(Class<?> startClass) {
		if (NESTED_FANOUT_LIMIT <= 0 || startClass == null) return;
		ArrayDeque<Class<?>> queue   = new ArrayDeque<>();
		Set<Class<?>>        visited = new HashSet<>();
		queue.add(startClass);
		visited.add(startClass);
		int steps = 0;
		while (!queue.isEmpty() && steps++ < 64) {
			Class<?>              cur     = queue.poll();
			List<ChainedCallSite> parents = CALLER_GRAPH.get(cur).snapshotDependents();
			for (ChainedCallSite p : parents) {
				p.recheckNestedFanout();
				Class<?> pOwner = p.ownerClass;
				if (pOwner != null && visited.add(pOwner)) {
					queue.add(pOwner);
				}
			}
		}
	}

	public boolean recheckNestedFanout() {
		if (NESTED_FANOUT_LIMIT <= 0 || megamorphic || polyInvokeCount < 2) {
			return false;
		}
		synchronized (this) {
			if (megamorphic || polyInvokeCount < 2) return false;
			int fanout = computeProjectedSiteFanout(polyInvokeTargetClasses, polyInvokeCount, null);
			if (fanout > NESTED_FANOUT_LIMIT) {
				if (relinkCount < MAX_RELINKS) {
					relinkCount++;
				}
				downgradePolyInvokeToMega();
				return true;
			}
		}
		return false;
	}

	private boolean downgradePolyInvokeToMega() {
		megamorphic = true;
		if (invokeMethodName != null && !"$invoke$".equals(invokeMethodName)) {
			MethodHandle mega = JSPolyGuards.buildPolyInvokeMega(this, invokeMethodName, type());
			if (mega != null) {
				setTarget(mega);
				return false;
			}
		}
		getOrCreateDirectCache();
		if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
		return false;
	}

	static final class MegaEntry {
		final JSShape          shape;
		final JSObject         expectedProto;
		final JSFunction       func;
		final JSCallableObject callable;

		MegaEntry(JSShape shape, JSObject expectedProto, JSFunction func) {
			this.shape = shape;
			this.expectedProto = expectedProto;
			this.func = func;
			this.callable = (func instanceof JSCallableObject co) ? co : null;
		}
	}

	public static final boolean MEGA_MRU = Boolean.getBoolean("magic.js.mega.mru");

	volatile MegaEntry   mruMegaEntry;
	volatile MegaEntry[] megaInvokeCache;

	public synchronized MegaEntry[] getOrCreateMegaInvokeCache() {
		MegaEntry[] c = this.megaInvokeCache;
		if (c == null) {
			c = new MegaEntry[32];
			this.megaInvokeCache = c;
		}
		return c;
	}

	public void setInvokeMethodName(String name) {
		this.invokeMethodName = name;
	}

	public synchronized JSFunction resolveAndCacheMegaProtoFunc(JSObject jsObj, String methodName) {
		if (jsObj == null || methodName == null || jsObj instanceof JSContext.JSProxy || jsObj.shape.getOffset(methodName) >= 0) {
			return null;
		}
		JSObject proto = jsObj.getPrototype();
		if (proto == null) return null;
		JSFunction foundFunc = null;
		JSObject   cur       = proto;
		while (cur != null) {
			if (cur instanceof JSContext.JSProxy) {
				return null;
			}
			cur.registerProtoSite(this);
			int off = cur.shape.getOffset(methodName);
			if (off >= 0 && !cur.isDoubleSlot(off)) {
				Object raw = cur.getRawObjectSlot(off);
				if (raw != JSObject.NOT_FOUND) {
					if (raw instanceof JSFunction fn) {
						foundFunc = fn;
					}
					break;
				}
			}
			cur = cur.getPrototype();
		}
		if (foundFunc == null) return null;
		MegaEntry[] cache = this.megaInvokeCache;
		if (cache == null) {
			cache = new MegaEntry[32];
			this.megaInvokeCache = cache;
		}
		JSObject  expectedProto = jsObj.hasUniqueProtoKeyedShape() ? null : proto;
		int       idx           = (jsObj.shape.id * PHI_32) >>> 27;
		MegaEntry entry         = new MegaEntry(jsObj.shape, expectedProto, foundFunc);
		cache[idx] = entry;
		if (MEGA_MRU) {
			this.mruMegaEntry = entry;
		}
		return foundFunc;
	}

	MegaEntry resolveAndCacheMegaProtoEntry(JSObject jsObj, String methodName) {
		if (resolveAndCacheMegaProtoFunc(jsObj, methodName) == null) return null;
		MegaEntry mru = this.mruMegaEntry;
		if (mru != null && mru.shape == jsObj.shape) return mru;
		MegaEntry[] cache = this.megaInvokeCache;
		return cache != null ? cache[(jsObj.shape.id * PHI_32) >>> 27] : null;
	}

	public void setCensusTag(String kind, String name) {
		if (CENSUS) {
			this.censusKind = kind;
			this.censusName = name;
		}
	}

	public void setInvokeCallerInfo(MethodHandles.Lookup caller, String methodName) {
		if (!TRACK_CALLER_META || caller == null) return;
		String cls = caller.lookupClass().getName();
		CallerMeta meta = CALLER_META_MAP != null ? CALLER_META_MAP.get(cls) : null;
		int line = meta != null ? meta.line() : -1;
		String fn = meta != null ? meta.name() : "<script>";
		if (CENSUS) {
			this.callerMetaDesc = (line >= 0 ? ("L" + line + ":" + fn) : cls);
		}
		if (!FORCE_MEGA_RULES.isEmpty() && methodName != null) {
			String lineStr = Integer.toString(line);
			String lLineStr = "L" + line;
			for (ForceRule r : FORCE_MEGA_RULES) {
				boolean methodMatch = "*".equals(r.method()) || r.method().equals(methodName);
				if (!methodMatch) continue;
				boolean selMatch = "*".equals(r.selector())
				 || (line >= 0 && (r.selector().equals(lineStr) || r.selector().equals(lLineStr)))
				 || r.selector().equals(fn)
				 || r.selector().equals(cls);
				if (selMatch) {
					this.forcedInvokeCap = r.cap();
					break;
				}
			}
		}
	}

	public synchronized int getPolyInvokeCount() {
		return polyInvokeCount;
	}

	public synchronized long[] getRecordedEntriesCopy() {
		long[] re = this.recordedEntries; // P18 起惰性分配：未记录过 shape 的站点为 null
		return (re == null) ? new long[0] : Arrays.copyOf(re, polyCount);
	}

	public synchronized JSShape[] getPolyInvokeShapesCopy() {
		return (polyInvokeShapes != null) ? Arrays.copyOf(polyInvokeShapes, polyInvokeCount) : new JSShape[0];
	}

	/** 极速 32 位黄金比例散列：单条 imul + 单条 shr 汇编指令 */
	public static int cacheIndex(int shapeId) {
		return (shapeId * PHI_32) >>> CACHE_SHIFT;
	}

	// directCache (惰性分配，避免海量单态/小多态 CallSite 空占数组堆内存)
	public static final VarHandle CACHE_VH = MethodHandles.arrayElementVarHandle(long[].class);
	public volatile     long[]    directCache;

	public long[] getOrCreateDirectCache() {
		long[] cache = directCache;
		if (cache == null) {
			synchronized (this) {
				cache = directCache;
				if (cache == null) {
					cache = new long[CACHE_SIZE];
					directCache = cache;
				}
			}
		}
		return cache;
	}


	public ChainedCallSite(MethodType type, MethodHandle megamorphicTarget) {
		super(type);
		this.megamorphicTarget = megamorphicTarget;
		if (CENSUS) {
			CENSUS_SITES.add(new WeakReference<>(this));
		}
	}

	public void setMegamorphicTarget(MethodHandle target) {
		this.megamorphicTarget = target;
	}

	public MethodHandle getMegamorphicTarget() {
		return this.megamorphicTarget;
	}

	private MethodHandle initialFallback;

	public void setInitialFallback(MethodHandle initialFallback) {
		this.initialFallback = initialFallback;
	}

	public MethodHandle getInitialFallback() {
		return initialFallback;
	}

	/** P40：站点稳定 id（同一次运行内唯一；用于把反馈精确归属到调用点）。 */
	public synchronized int stableSiteId() {
		if (stableSiteId < 0) stableSiteId = STABLE_ID_SEQ.getAndIncrement();
		return stableSiteId;
	}

	public boolean isMegamorphic() {
		return megamorphic;
	}

	public int getChainDepth() {
		return chainDepth;
	}

	public synchronized void recordShape(JSShape shape, int offset, byte type) {
		int shapeId = shape.id;

		JSShape[] shapes  = this.recordedShapes;
		long[]    entries = this.recordedEntries;
		if (shapes == null) {
			shapes = this.recordedShapes = new JSShape[MAX_CHAIN_DEPTH];
			entries = this.recordedEntries = new long[MAX_CHAIN_DEPTH];
		}

		// 检查是否已经记录过该 shape
		for (int i = 0; i < polyCount; i++) {
			if (unpackShapeId(entries[i]) == shapeId) {
				return; // 已经存在，不再重复处理
			}
		}

		// 维护 commonOffset 与 offsetEquivalent 状态
		if (commonOffset == -1) {
			commonOffset = offset;
			commonType = type;
		} else if (commonOffset != offset || commonType != type) {
			// 只有在【真正发现 offset 不同 或 type 不同】时，才判定为不等价！
			offsetEquivalent = false;
		}

		// 记录到数组（仅保留前 MAX_CHAIN_DEPTH 个用于生成特化 GWT / TableSwitch）
		if (polyCount < MAX_CHAIN_DEPTH) {
			shapes[polyCount] = shape;
			entries[polyCount] = packCacheEntry(shapeId, type, offset);
			polyCount++;
			if (polyCount == 2 && NESTED_FANOUT_LIMIT > 0 && ownerClass != null && !isOffsetEquivalent()) {
				notifyOwnerFanoutChanged(ownerClass);
			}
			return;
		}

		// 超过 MAX_CHAIN_DEPTH 且非同偏移等价，立即进化为 Megamorphic
		if (!offsetEquivalent) {
			megamorphic = true;
			getOrCreateDirectCache();
			if (megamorphicTarget != null) {
				setTarget(megamorphicTarget.asType(type()));
			}
		}
	}

	public boolean isOffsetEquivalent() {
		return offsetEquivalent && commonOffset >= 0 && polyCount >= 2;
	}

	public int getCommonOffset() {
		return commonOffset;
	}

	public byte getCommonType() {
		return commonType;
	}

	/** 返回已观测到的 Shape 数组（保持插入顺序）。 */
	public synchronized JSShape[] getRecordedShapesArray() {
		JSShape[] rs = this.recordedShapes;
		return (rs == null) ? new JSShape[0] : Arrays.copyOf(rs, polyCount);
	}
	public synchronized int getPolyCount() {
		return polyCount;
	}

	/** 快照当前所有 (JSShape, offset) 对（插入顺序），用于构建 tableSwitch。 */
	public synchronized PolySnapshot snapshotPoly() {
		int       n       = polyCount;
		JSShape[] src     = this.recordedShapes;
		long[]    entries = this.recordedEntries;
		JSShape[] shapes  = new JSShape[n];
		int[]     offsets = new int[n];
		byte[]    types   = new byte[n];

		for (int i = 0; i < n; i++) {
			shapes[i] = src[i];
			offsets[i] = unpackOffset(entries[i]);
			types[i] = unpackType(entries[i]);
		}
		return new PolySnapshot(shapes, offsets, types, propId);
	}

	public synchronized boolean installGuardOrSwitchMegamorphic(MethodHandle test, MethodHandle fastTarget) {
		if (megamorphic) return false;
		chainDepth++;
		if (chainDepth > MAX_CHAIN_DEPTH) {
			megamorphic = true;
			getOrCreateDirectCache();
			if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
			return false;
		}
		MethodHandle guard = MethodHandles.guardWithTest(test, fastTarget.asType(type()), getTarget());
		setTarget(guard);
		if (chainDepth == 2 && NESTED_FANOUT_LIMIT > 0 && ownerClass != null) {
			notifyOwnerFanoutChanged(ownerClass);
		}
		return true;
	}

	private boolean hasRecordedClass(Class<?> clazz) {
		for (WeakReference<Class<?>> recordedClass : recordedClasses) {
			Class<?> c = recordedClass.get();
			if (c == clazz) return true;
		}
		return false;
	}

	/**
	 * 已挂载的原型 SwitchPoint 列表（非按 shape 去重）。
	 * 只有当某个 SP 真正失效时才触发 reset()，而非"同一个 shape 再次出现"。
	 *
	 * <p><b>旧实现的问题：</b>用 {@code recordedProtoShapes.contains(shape)} 来判断
	 * "SwitchPoint 已失效，需要重置"。但当多个不同类的实例共享同一个 JSShape（如 ROOT
	 * shape 下的 Dog/Cat），每次交替调用都会命中 contains → 触发 reset()，形成
	 * install→reset→install 死循环，导致 JIT 无法稳定内联，runPoly 退化为 100s 量级。
	 *
	 * <p><b>正确判断：</b>检查已记录的 SwitchPoint 是否确实 {@link SwitchPoint#hasBeenInvalidated()}。
	 * 若否（SP 仍然有效），则直接追加新 guard，不做 reset。
	 * 若是（某个 SP 已失效），才触发 reset() 重建链，同时消耗一次 relink 预算，
	 * 超出 {@link #MAX_RELINKS} 后强制降级为 Megamorphic。
	 */
	private final List<SwitchPoint> recordedProtoSps = new ArrayList<>(4);

	/** 多态原型方法调用扁平分发表状态（惰性分配，避免普通 CallSite 空占堆内存）。 */
	private JSShape[]      polyInvokeShapes;
	private MethodHandle[] polyInvokeTargets;
	private int            polyInvokeCount = 0;

	/** 已发生的重链次数（不随 reset() 清零，用于限制振荡场景下的无限重链）。 */
	private int relinkCount = 0;

	public synchronized int getRelinkCount() {
		return relinkCount;
	}

	/** 最大允许重链次数：超出后强制降级 Megamorphic，避免 runPoly 类场景无限循环。 */
	private static final int MAX_RELINKS = 8;

	public synchronized boolean installProtoGuard(SwitchPoint sp, MethodHandle test, MethodHandle fastTarget) {
		// 单层原型访问（无中间链），allSps 仅含 holderSp
		List<SwitchPoint> allSps = (sp != null) ? Collections.singletonList(sp) : Collections.emptyList();
		return installProtoGuard(sp, allSps, test, fastTarget);
	}

	/**
	 * 带完整 SP 列表的原型守卫安装（深链路径使用）。
	 * @param allSps 链条中的全部 SwitchPoint（中间层 SP + holder SP），
	 *               用于检测任意一级失效。只有当 {@code allSps} 中某个 SP 确实
	 *               {@link SwitchPoint#hasBeenInvalidated()} 才触发 reset()。
	 */
	public synchronized boolean installProtoGuard(SwitchPoint holderSp,
	                                              List<SwitchPoint> allSps,
	                                              MethodHandle test, MethodHandle fastTarget) {
		// 先检查 megamorphic，避免 reset() 悄悄撤销已降级状态
		if (megamorphic) return false;

		// 扫描已挂载的 SP：只有真正失效的 SP 才需要重建链
		boolean anyInvalidated = false;
		for (SwitchPoint recordedProtoSp : recordedProtoSps) {
			if (recordedProtoSp.hasBeenInvalidated()) {
				anyInvalidated = true;
				break;
			}
		}
		if (anyInvalidated) {
			if (++relinkCount > MAX_RELINKS) {
				// 反复失效 → 场景不稳定，降级为 Megamorphic，不再重建
				megamorphic = true;
				getOrCreateDirectCache();
				if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
				return false;
			}
			reset(); // 清空链（内部会清 recordedProtoSps）
		}

		// 追加本次链条中的全部 SP（允许 reset 后重新添加）
		recordedProtoSps.addAll(allSps);

		// JS 原型方法 IC 不需要 globalSwitchPoint（globalSp 仅供 Java 类重载场景使用）
		return installGuardWithSwitchPoint(test, holderSp, fastTarget, /*useGlobalSp=*/false);
	}

	/**
	 * 扁平多态原型方法调用守卫安装：n == 1 使用单级 guardWithTest；n >= 2 改建 tableSwitch 扁平分发，
	 * 消除多态方法调用处的递归 GWT 导致的 C2 {@code recursive inlining too deep}。
	 */
	public synchronized boolean installPolyProtoInvoke(JSShape shape, SwitchPoint holderSp,
	                                                   List<SwitchPoint> allSps,
	                                                   MethodHandle test, MethodHandle exactCall) {
		if (megamorphic) return false;

		boolean anyInvalidated = false;
		for (SwitchPoint recordedProtoSp : recordedProtoSps) {
			if (recordedProtoSp != null && recordedProtoSp.hasBeenInvalidated()) {
				anyInvalidated = true;
				break;
			}
		}
		if (anyInvalidated) {
			if (++relinkCount > MAX_RELINKS) {
				megamorphic = true;
				getOrCreateDirectCache();
				if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
				return false;
			}
			reset();
		}

		if (shape == JSShape.ROOT || chainDepth != polyInvokeCount) {
			return installProtoGuard(holderSp, allSps, test, exactCall);
		}

		for (int i = 0; i < polyInvokeCount; i++) {
			if (polyInvokeShapes[i] == shape) {
				return true;
			}
		}

		int effectiveCap = (forcedInvokeCap >= 0) ? forcedInvokeCap : FLAT_INVOKE_CAP;
		if (polyInvokeCount >= effectiveCap) {
			megamorphic = true;
			if (effectiveCap < MAX_CHAIN_DEPTH && invokeMethodName != null) {
				MethodHandle mega = JSPolyGuards.buildPolyInvokeMega(this, invokeMethodName, type());
				if (mega != null) {
					setTarget(mega);
					return false;
				}
			}
			getOrCreateDirectCache();
			if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
			return false;
		}

		if (polyInvokeShapes == null) {
			polyInvokeShapes = new JSShape[MAX_CHAIN_DEPTH];
			polyInvokeTargets = new MethodHandle[MAX_CHAIN_DEPTH];
		}

		MethodType   siteType   = type();
		MethodHandle fbTyped    = (initialFallback != null) ? initialFallback.asType(siteType) : getTarget();
		MethodHandle guardedCall = exactCall.asType(siteType);
		if (allSps != null) {
			for (SwitchPoint sp : allSps) {
				if (sp != null) {
					guardedCall = sp.guardWithTest(guardedCall, fbTyped);
				}
			}
		}

		polyInvokeShapes[polyInvokeCount] = shape;
		polyInvokeTargets[polyInvokeCount] = guardedCall;
		polyInvokeCount++;
		chainDepth = polyInvokeCount;
		if (allSps != null) {
			for (SwitchPoint sp : allSps) {
				if (sp != null) recordedProtoSps.add(sp);
			}
		}

		if (polyInvokeCount == 1) {
			setTarget(MethodHandles.guardWithTest(test, guardedCall, fbTyped));
		} else {
			setTarget(JSPolyGuards.buildFlatPolyInvoke(polyInvokeShapes, polyInvokeTargets, polyInvokeCount, fbTyped).asType(siteType));
		}
		return true;
	}

	public synchronized boolean installJavaGuard(Class<?> clazz, MethodHandle test, MethodHandle fastTarget) {
		if (megamorphic) return false; // 先检查，避免 reset() 悄悄撤销已降级状态
		if (clazz != null && hasRecordedClass(clazz)) {
			// Java class 守卫：同一个类再次进入 fallback 说明其 classSp 或 globalSp 已失效，
			// 链条已断裂，需要重置重建。（与 installProtoGuard 不同，Java class 不存在
			// 多个不相关类共享同一 JSShape 的问题，所以重录即等价于 SP 失效。）
			reset();
		}
		if (clazz != null && !hasRecordedClass(clazz)) {
			recordedClasses.add(new WeakReference<>(clazz));
		}
		SwitchPoint classSp = (clazz != null) ? MagicJIT.getSwitchPoint(clazz) : null;
		return installGuardWithSwitchPoint(test, classSp, fastTarget);
	}

	public synchronized boolean installGuardWithSwitchPoint(MethodHandle test, SwitchPoint switchPoint,
	                                                        MethodHandle fastTarget) {
		return installGuardWithSwitchPoint(test, switchPoint, fastTarget, true);
	}

	/**
	 * @param useGlobalSp if false, skip the globalSwitchPoint wrapper (preferred for JS prototype
	 *                    method ICs where globalSp is irrelevant, saving one MH layer per call).
	 */
	public synchronized boolean installGuardWithSwitchPoint(MethodHandle test, SwitchPoint switchPoint,
	                                                        MethodHandle fastTarget, boolean useGlobalSp) {
		if (megamorphic) return false;
		chainDepth++;
		if (chainDepth > MAX_CHAIN_DEPTH) {
			megamorphic = true;
			getOrCreateDirectCache();
			if (megamorphicTarget != null) setTarget(megamorphicTarget.asType(type()));
			return false;
		}
		MethodHandle guardedTarget = fastTarget.asType(type());
		MethodHandle fb            = initialFallback;
		if (fb != null) {
			MethodHandle fbTyped = fb.asType(type());
			if (switchPoint != null) {
				guardedTarget = switchPoint.guardWithTest(guardedTarget, fbTyped);
			}
			if (useGlobalSp) {
				SwitchPoint globalSp = MagicJIT.getGlobalSwitchPoint();
				if (globalSp != null) {
					guardedTarget = globalSp.guardWithTest(guardedTarget, fbTyped);
				}
			}
		}
		MethodHandle guard = MethodHandles.guardWithTest(test, guardedTarget, getTarget());
		setTarget(guard);
		return true;
	}

	public synchronized boolean invalidateFromProto() {
		if (megamorphic) {
			this.mruMegaEntry = null;
			if (this.megaInvokeCache != null) {
				Arrays.fill(this.megaInvokeCache, null);
			}
			return false;
		}
		if (++relinkCount > MAX_RELINKS) {
			megamorphic = true;
			getOrCreateDirectCache();
			if (megamorphicTarget != null) {
				setTarget(megamorphicTarget.asType(type()));
				return true;
			}
			return false;
		}
		reset();
		return true;
	}

	public boolean installProtoSiteGuard(List<JSObject> watchedProtos, int[] epochs,
	                                     MethodHandle test, MethodHandle fastTarget) {
		return installProtoSiteGuard(watchedProtos, epochs, test, fastTarget, null, -1);
	}

	public boolean installProtoSiteGuard(List<JSObject> watchedProtos, int[] epochs,
	                                     MethodHandle test, MethodHandle fastTarget,
	                                     JSContext.ScriptConstState constState, int constEpoch) {
		for (int i = 0; i < watchedProtos.size(); i++) {
			watchedProtos.get(i).registerProtoSite(this);
		}
		return commitProtoSiteGuard(watchedProtos, epochs, test, fastTarget, constState, constEpoch);
	}

	private synchronized boolean commitProtoSiteGuard(List<JSObject> watchedProtos, int[] epochs,
	                                                  MethodHandle test, MethodHandle fastTarget,
	                                                  JSContext.ScriptConstState constState, int constEpoch) {
		if (megamorphic) return false;
		if (constState != null && !constState.isValidAtEpoch(constEpoch)) return false;
		for (int i = 0; i < watchedProtos.size(); i++) {
			if (watchedProtos.get(i).getProtoEpoch() != epochs[i]) return false;
		}
		return installGuardOrSwitchMegamorphic(test, fastTarget);
	}

	public boolean installPolyProtoInvokeDirect(JSShape shape, List<JSObject> watchedProtos, int[] epochs,
	                                            MethodHandle test, MethodHandle exactCall) {
		return installPolyProtoInvokeDirect(shape, watchedProtos, epochs, test, exactCall, null, -1);
	}

	public boolean installPolyProtoInvokeDirect(JSShape shape, List<JSObject> watchedProtos, int[] epochs,
	                                            MethodHandle test, MethodHandle exactCall,
	                                            JSContext.ScriptConstState constState, int constEpoch) {
		return installPolyProtoInvokeDirect(shape, watchedProtos, epochs, test, exactCall, constState, constEpoch, null);
	}

	public boolean installPolyProtoInvokeDirect(JSShape shape, List<JSObject> watchedProtos, int[] epochs,
	                                            MethodHandle test, MethodHandle exactCall,
	                                            JSContext.ScriptConstState constState, int constEpoch,
	                                            Class<?> targetFuncClass) {
		for (int i = 0; i < watchedProtos.size(); i++) {
			watchedProtos.get(i).registerProtoSite(this);
		}
		if (NESTED_FANOUT_LIMIT > 0 && targetFuncClass != null) {
			CALLER_GRAPH.get(targetFuncClass).addDependentCaller(this);
		}
		boolean becamePoly;
		boolean result;
		synchronized (this) {
			int prevCount = polyInvokeCount;
			result = commitPolyProtoInvokeDirectLocked(shape, watchedProtos, epochs, test, exactCall, constState, constEpoch, targetFuncClass);
			becamePoly = (result && polyInvokeCount >= 2 && polyInvokeCount != prevCount) || (!result && megamorphic);
		}
		if (becamePoly && NESTED_FANOUT_LIMIT > 0 && ownerClass != null) {
			notifyOwnerFanoutChanged(ownerClass);
		}
		return result;
	}

	private boolean commitPolyProtoInvokeDirectLocked(JSShape shape, List<JSObject> watchedProtos, int[] epochs,
	                                                  MethodHandle test, MethodHandle exactCall,
	                                                  JSContext.ScriptConstState constState, int constEpoch,
	                                                  Class<?> targetFuncClass) {
		if (megamorphic) return false;
		if (constState != null && !constState.isValidAtEpoch(constEpoch)) return false;
		for (int i = 0; i < watchedProtos.size(); i++) {
			if (watchedProtos.get(i).getProtoEpoch() != epochs[i]) return false;
		}
		if (shape.rootShape == JSShape.ROOT || JSObject.ANY_CUSTOM_PROTOTYPE || chainDepth != polyInvokeCount) {
			return installGuardOrSwitchMegamorphic(test, exactCall);
		}
		for (int i = 0; i < polyInvokeCount; i++) {
			if (polyInvokeShapes[i] == shape) {
				return true;
			}
		}
		int effectiveCap = (forcedInvokeCap >= 0) ? forcedInvokeCap : FLAT_INVOKE_CAP;
		if (polyInvokeCount >= effectiveCap) {
			// cap 已到（默认 5）时同样切到 shape->callee 的 mega 缓存分派，避免退化为
			// 每次调用都按 methodName 做通用属性解析（SymbolTable/CHM 哈希 + String.equals）。
			return downgradePolyInvokeToMega();
		}
		if (NESTED_FANOUT_LIMIT > 0 && polyInvokeCount >= 1 && forcedInvokeCap < 0) {
			int projected = computeProjectedSiteFanout(polyInvokeTargetClasses, polyInvokeCount, targetFuncClass);
			if (projected > NESTED_FANOUT_LIMIT) {
				return downgradePolyInvokeToMega();
			}
		}
		if (polyInvokeShapes == null) {
			polyInvokeShapes = new JSShape[MAX_CHAIN_DEPTH];
			polyInvokeTargets = new MethodHandle[MAX_CHAIN_DEPTH];
			polyInvokeTargetClasses = new Class<?>[MAX_CHAIN_DEPTH];
		}
		MethodType   siteType    = type();
		MethodHandle fbTyped     = (initialFallback != null) ? initialFallback.asType(siteType) : getTarget();
		MethodHandle directCall  = exactCall.asType(siteType);
		polyInvokeShapes[polyInvokeCount] = shape;
		polyInvokeTargets[polyInvokeCount] = directCall;
		if (polyInvokeTargetClasses != null) {
			polyInvokeTargetClasses[polyInvokeCount] = targetFuncClass;
		}
		polyInvokeCount++;
		chainDepth++;

		if (polyInvokeCount == 1) {
			setTarget(MethodHandles.guardWithTest(test, directCall, fbTyped));
		} else {
			setTarget(JSPolyGuards.buildFlatPolyInvoke(polyInvokeShapes, polyInvokeTargets, polyInvokeCount, fbTyped).asType(siteType));
		}
		return true;
	}

	public synchronized boolean installGuardWithConstState(MethodHandle test, MethodHandle fastTarget,
	                                                       JSContext.ScriptConstState constState, int constEpoch) {
		if (constState != null && !constState.isValidAtEpoch(constEpoch)) return false;
		return installGuardOrSwitchMegamorphic(test, fastTarget);
	}

	public synchronized void reset() {
		this.chainDepth = 0;
		this.megamorphic = false;
		this.polyCount = 0;
		this.commonOffset = -1;
		this.commonType = -1;
		this.offsetEquivalent = true;
		this.recordedClasses.clear();
		this.recordedProtoSps.clear();  // 清空 SP 列表，relinkCount 故意保留（跨 reset 限制总重链次数）
		this.polyInvokeCount = 0;
		if (this.polyInvokeShapes != null) Arrays.fill(this.polyInvokeShapes, null);
		if (this.polyInvokeTargets != null) Arrays.fill(this.polyInvokeTargets, null);
		if (this.polyInvokeTargetClasses != null) Arrays.fill(this.polyInvokeTargetClasses, null);
		this.mruMegaEntry = null;
		if (this.megaInvokeCache != null) Arrays.fill(this.megaInvokeCache, null);
		JSShape[] rs = this.recordedShapes;
		if (rs != null) Arrays.fill(rs, null);
		long[] re = this.recordedEntries;
		if (re != null) Arrays.fill(re, 0L);
		if (initialFallback != null) {
			setTarget(initialFallback.asType(type()));
		}
	}

	/**
	 * 挂载扁平多态 Jump-Table 守卫（单层 switch，彻底消除 N 层 LambdaForm 嵌套）。
	 * 仅在 chainDepth >= 2 && !offsetEquivalent 时由 Fallback 方法调用。
	 */
	public synchronized void installFlatPolyGuard(MethodHandle flatSwitch) {
		if (!megamorphic) setTarget(flatSwitch.asType(type()));
	}

	private static String censusTypeName(byte t) {
		return switch (t & JSShape.TYPE_MASK) {
			case JSShape.TYPE_DOUBLE -> "D";
			case JSShape.TYPE_INT -> "I";
			case JSShape.TYPE_OBJECT -> "O";
			default -> String.valueOf(t);
		};
	}

	public static void dumpCensus() {
		if (!CENSUS || CENSUS_SITES == null) return;
		List<ChainedCallSite> alive = new ArrayList<>();
		for (WeakReference<ChainedCallSite> ref : CENSUS_SITES) {
			ChainedCallSite s = ref.get();
			if (s != null) alive.add(s);
		}
		Map<String, int[]> byKind = new TreeMap<>();
		Map<Integer, Integer> relinkHist = new TreeMap<>();
		List<String> notable = new ArrayList<>();
		int[] total = new int[5]; // [unlinked, mono, offsetEqPoly, flatPoly, mega]

		for (ChainedCallSite s : alive) {
			String kind = s.censusKind != null ? s.censusKind : "other";
			int[] arr = byKind.computeIfAbsent(kind, k -> new int[6]); // +total at idx 5
			arr[5]++;

			boolean mega = s.isMegamorphic();
			int depth = s.getChainDepth();
			int pCount = s.getPolyCount();
			int piCount = s.getPolyInvokeCount();
			int relink = s.getRelinkCount();
			boolean offEq = s.isOffsetEquivalent();
			relinkHist.merge(relink, 1, Integer::sum);

			int bucket;
			String stateLabel;
			if (mega) {
				bucket = 4;
				stateLabel = "mega";
			} else if (depth >= 2 || pCount >= 2 || piCount >= 2) {
				if ((kind.startsWith("getProp") || kind.startsWith("setProp")) && offEq && pCount >= 2) {
					bucket = 2;
					stateLabel = "offsetEqPoly";
				} else {
					bucket = 3;
					stateLabel = "flatPoly";
				}
			} else if (depth == 1 || pCount == 1 || piCount == 1) {
				bucket = 1;
				stateLabel = "mono";
			} else {
				bucket = 0;
				stateLabel = "unlinked";
			}
			total[bucket]++;
			arr[bucket]++;

			String name = s.censusName != null ? s.censusName : "";
			boolean interestingName = name.equals("determinedBy") || name.equals("currentId") || name.equals("currentTcb") || name.equals("fn");
			if (bucket >= 2 || relink > 0 || interestingName) {
				long[] entries = s.getRecordedEntriesCopy();
				JSShape[] piShapes = s.getPolyInvokeShapesCopy();
				StringBuilder sb = new StringBuilder();
				if (entries.length > 0) {
					sb.append("shapes=[");
					for (int i = 0; i < entries.length; i++) {
						if (i > 0) sb.append(",");
						sb.append(unpackShapeId(entries[i])).append(":").append(censusTypeName(unpackType(entries[i]))).append("@").append(unpackOffset(entries[i]));
					}
					sb.append("]");
				} else if (piShapes.length > 0) {
					sb.append("invokeShapes=[");
					for (int i = 0; i < piShapes.length; i++) {
						if (i > 0) sb.append(",");
						sb.append(piShapes[i].id);
					}
					sb.append("]");
				}
				notable.add(String.format("  %-14s %-18s state=%-12s depth=%d poly=%d inv=%d offEq=%s relink=%d %s%s",
				 kind, name, stateLabel, depth, pCount, piCount, offEq, relink, sb.toString(),
				 s.callerMetaDesc != null ? (" caller=" + s.callerMetaDesc) : ""));
			}
		}

		System.out.println("=== IC_CENSUS_BEGIN ===");
		System.out.printf("CONFIG nestedFanoutLimit=%d jvmciEnabled=%s explicitProp=%s%n", NESTED_FANOUT_LIMIT, isJvmciCompilerEnabled(), System.getProperty("magic.js.nested.fanout.limit"));
		System.out.printf("TOTAL sites=%d unlinked=%d mono=%d offsetEqPoly=%d flatPoly=%d mega=%d%n",
		 alive.size(), total[0], total[1], total[2], total[3], total[4]);
		for (var e : byKind.entrySet()) {
			int[] a = e.getValue();
			System.out.printf("  kind=%-15s total=%4d unlinked=%4d mono=%4d offsetEqPoly=%3d flatPoly=%3d mega=%3d%n",
			 e.getKey(), a[5], a[0], a[1], a[2], a[3], a[4]);
		}
		System.out.println("RELINK_HIST=" + relinkHist);
		System.out.println("JSPOLYGUARDS=" + JSPolyGuards.formatCensusCounters());
		System.out.println("NOTABLE_SITES (count=" + notable.size() + "):");
		notable.stream().sorted().limit(200).forEach(System.out::println);
		System.out.println("=== IC_CENSUS_END ===");
		if (CENSUS_FUNCTIONS != null && !CENSUS_FUNCTIONS.isEmpty()) {
			String mapOut = System.getProperty("magic.js.ic.census.map");
			List<String> rows = CENSUS_FUNCTIONS.entrySet().stream()
			 .sorted(Map.Entry.comparingByKey())
			 .map(e -> e.getKey() + " -> " + e.getValue())
			 .toList();
			if (mapOut != null && !mapOut.isEmpty()) {
				try {
					java.nio.file.Files.write(java.nio.file.Path.of(mapOut), rows);
				} catch (java.io.IOException ignored) { }
			} else {
				System.out.println("=== FUNCTION_MAP_BEGIN (count=" + rows.size() + ") ===");
				rows.forEach(System.out::println);
				System.out.println("=== FUNCTION_MAP_END ===");
			}
		}
	}
}
