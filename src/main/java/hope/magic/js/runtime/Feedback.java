package hope.magic.js.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * P37：运行时类型反馈收集（P5 分层重编译原型的第一步）。
 *
 * <p>默认关闭，`-Dmagic.js.feedback=true` 开启。埋点只放在 IC 的 <b>fallback</b>（冷路径，首次调用或
 * 形状/目标变化时才会走到），不进入生成的 JS 热路径，因此开启后开销应当很小（实测见 docs/
 * benchmarks results）。</p>
 *
 * <p><b>语义警告（P40）：这里的计数是"冷路径解析次数"，不是调用热度。</b>一个执行上亿次的单态站点
 * 可能只计 1 次；一个执行几百次的多态站点可能计十几次。因此本采集只能用于<b>发现类型/形状候选</b>，
 * 不能估算动态命中率；热度请用 {@code magic.js.feedback.funcs} / {@code magic.js.feedback.loops}。
 * 接收者在 fallback 返回后可能已被调用修改 shape，所以接收者形态在<b>进入 fallback 之前</b>快照。</p>
 *
 * <p>记录内容：站点种类、方法名、站点 MethodType 描述符、接收者形态（JSObject → shape id/属性数；
 * 生成函数 → 类名）、实参类型、返回值类型。退出时按次数排序打印 {@code === FEEDBACK_BEGIN ===}，
 * 供后续"热点函数/站点特化重编译"挑选目标与设计守卫。</p>
 */
public final class Feedback {

	static final boolean ENABLED = Boolean.getBoolean("magic.js.feedback");
	/** 打印前 N 条（默认 120）。 */
	static final int TOP_N = Integer.getInteger("magic.js.feedback.top", 120);

	private static final ConcurrentHashMap<String, LongAdder> MAP = ENABLED ? new ConcurrentHashMap<>() : null;

	static {
		if (Boolean.getBoolean("magic.js.feedback") || Boolean.getBoolean("magic.js.feedback.loops")
		    || Boolean.getBoolean("magic.js.feedback.funcs")) {
			Runtime.getRuntime().addShutdownHook(new Thread(() -> {
				dump();
				exportJson();
			}, "magic-feedback-census"));
		}
	}

	private Feedback() {
	}

	private static void add(String key) {
		MAP.computeIfAbsent(key, k -> new LongAdder()).increment();
	}

	static String siteDesc(ChainedCallSite site) {
		if (site == null) return "?";
		return site.ownerSimpleName() + ":" + site.type().toMethodDescriptorString();
	}

	static String targetDesc(Object target) {
		if (target == null) return "null";
		if (target == JSUndefined.INSTANCE) return "undefined";
		// 注意：JSCallableObject extends JSObject，必须先判函数，否则 fn: 分支永远不可达（P40 修复）
		if (target instanceof JSCallableObject c) return "fn:" + c.getClass().getSimpleName();
		if (target instanceof JSObject o) {
			JSShape sh = o.shape;
			return "obj:" + (sh == null ? "?" : (sh.id + "/pc" + sh.propertyCount));
		}
		return "cls:" + target.getClass().getName();
	}

	static String argDesc(Object a) {
		if (a == null) return "null";
		if (a instanceof Double) return "D";
		if (a instanceof Integer) return "I";
		if (a instanceof Long) return "L";
		if (a instanceof String) return "S";
		if (a instanceof Boolean) return "B";
		if (a instanceof JSCallableObject c) return "F:" + c.getClass().getSimpleName();
		if (a instanceof JSObject o) {
			JSShape sh = o.shape;
			return "O:" + (sh == null ? "?" : ("pc" + sh.propertyCount));
		}
		return "C:" + a.getClass().getSimpleName();
	}

	static String argsDesc(Object[] args) {
		if (args == null || args.length == 0) return "()";
		StringBuilder sb = new StringBuilder("(");
		for (int i = 0; i < args.length; i++) {
			if (i > 0) sb.append(',');
			sb.append(argDesc(args[i]));
		}
		return sb.append(')').toString();
	}

	/** 在 fallback 调用<b>之前</b>快照接收者形态（调用过程中接收者 shape 可能变化）。 */
	public static String preTargetDesc(Object target) {
		return targetDesc(target);
	}

	private static String siteId(ChainedCallSite site) {
		return site == null ? "?" : ("s" + site.stableSiteId());
	}

	public static void invoke(ChainedCallSite site, String name, String recvPre, Object[] args, Object ret) {
		add("invoke|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre
		    + "|args=" + argsDesc(args) + "|ret=" + argDesc(ret));
	}

	public static void invokeD(ChainedCallSite site, String name, String recvPre, Object[] args, double ret) {
		add("invokeDouble|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre
		    + "|args=" + argsDesc(args) + "|ret=D");
	}

	public static void getProp(ChainedCallSite site, String name, String recvPre, Object value) {
		add("getProp|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre + "|val=" + argDesc(value));
	}

	public static void getPropD(ChainedCallSite site, String name, String recvPre, double value) {
		add("getPropDouble|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre + "|val=D");
	}

	public static void setProp(ChainedCallSite site, String name, String recvPre, Object value) {
		add("setProp|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre + "|val=" + argDesc(value));
	}

	public static void setPropD(ChainedCallSite site, String name, String recvPre, double value) {
		add("setPropDouble|" + name + "|" + siteId(site) + "|" + siteDesc(site) + "|recvPre=" + recvPre + "|val=D");
	}

	// ── P37 第二步：循环回边计数（-Dmagic.js.feedback.loops=true 时由编译器在回边插入 loopHit）──
	static final boolean LOOP_ENABLED = Boolean.getBoolean("magic.js.feedback.loops");
	private static final int MAX_LOOPS = 1 << 16;
	private static final int[] LOOP_HITS = LOOP_ENABLED ? new int[MAX_LOOPS] : null;
	private static final ConcurrentHashMap<Integer, String> LOOP_META = LOOP_ENABLED ? new ConcurrentHashMap<>() : null;
	private static final java.util.concurrent.atomic.AtomicInteger NEXT_LOOP_ID = new java.util.concurrent.atomic.AtomicInteger();

	public static synchronized int newLoopId(String function, int line) {
		int id = NEXT_LOOP_ID.getAndIncrement();
		if (LOOP_META != null) LOOP_META.put(id, (function == null ? "?" : function) + "@L" + line);
		return id;
	}

	/** 循环回边命中一次（非原子自增，仅用于热度采样）。 */
	public static void loopHit(int id) {
		int[] h = LOOP_HITS;
		if (h != null && id >= 0 && id < h.length) h[id]++;
	}

	// ── P37 第三步：函数入口调用计数（-Dmagic.js.feedback.funcs=true）──
	static final boolean FN_ENABLED = Boolean.getBoolean("magic.js.feedback.funcs");
	private static final int MAX_FNS = 1 << 14;
	private static final int[] FN_HITS = FN_ENABLED ? new int[MAX_FNS] : null;
	private static final ConcurrentHashMap<Integer, String> FN_META = FN_ENABLED ? new ConcurrentHashMap<>() : null;
	private static final java.util.concurrent.atomic.AtomicInteger NEXT_FN_ID = new java.util.concurrent.atomic.AtomicInteger();

	public static int newFuncId(String functionName, int line) {
		int id = NEXT_FN_ID.getAndIncrement();
		if (FN_META != null) FN_META.put(id, (functionName == null ? "<anon>" : functionName) + "@L" + line);
		return id;
	}

	/** 函数入口命中一次（非原子自增）。 */
	public static void fnHit(int id) {
		int[] h = FN_HITS;
		if (h != null && id >= 0 && id < h.length) h[id]++;
	}

	/** P41 前置：把采集结果导出成 JSON 文件（-Dmagic.js.feedback.out=/path/file.json），供离线特化使用。 */
	private static void exportJson() {
		String out = System.getProperty("magic.js.feedback.out");
		if (out == null || out.isEmpty() || MAP == null) return;
		try {
			StringBuilder sb = new StringBuilder(1 << 18);
			sb.append("{\"sites\":{");
			boolean first = true;
			for (Map.Entry<String, LongAdder> e : MAP.entrySet()) {
				if (!first) sb.append(',');
				first = false;
				sb.append('"').append(escape(e.getKey())).append("\":").append(e.getValue().sum());
			}
			sb.append("},\"loops\":{");
			if (LOOP_META != null) {
				first = true;
				for (Map.Entry<Integer, String> e : LOOP_META.entrySet()) {
					if (!first) sb.append(',');
					first = false;
					sb.append('"').append(escape(e.getValue())).append("\":").append(LOOP_HITS[e.getKey()]);
				}
			}
			sb.append("},\"funcs\":{");
			if (FN_META != null) {
				first = true;
				for (Map.Entry<Integer, String> e : FN_META.entrySet()) {
					if (!first) sb.append(',');
					first = false;
					sb.append('"').append(escape(e.getValue())).append("\":").append(FN_HITS[e.getKey()]);
				}
			}
			sb.append("}}");
			java.nio.file.Files.writeString(java.nio.file.Path.of(out), sb.toString());
			System.err.println("=== FEEDBACK_JSON_WRITTEN === " + out);
		} catch (Throwable t) {
			System.err.println("feedback export failed: " + t);
		}
	}

	private static String escape(String s) {
		return s.replace("\\", "\\\\").replace("\"", "\\\"");
	}

	private static void dump() {
		if (FN_META != null) {
			java.util.List<java.util.Map.Entry<Integer, String>> fs = new java.util.ArrayList<>(FN_META.entrySet());
			fs.sort((a, b) -> Integer.compare(FN_HITS[b.getKey()], FN_HITS[a.getKey()]));
			StringBuilder fb = new StringBuilder(1 << 14);
			fb.append("=== FUNC_FEEDBACK_BEGIN ===\n");
			int fn = 0;
			for (var e : fs) {
				if (fn++ >= TOP_N) break;
				fb.append("  ").append(FN_HITS[e.getKey()]).append("  id=").append(e.getKey())
				  .append("  ").append(e.getValue()).append('\n');
			}
			System.err.print(fb);
		}
		if (LOOP_META != null) {
			java.util.List<java.util.Map.Entry<Integer, String>> ls = new java.util.ArrayList<>(LOOP_META.entrySet());
			ls.sort((a, b) -> Integer.compare(LOOP_HITS[b.getKey()], LOOP_HITS[a.getKey()]));
			StringBuilder sb = new StringBuilder(1 << 14);
			sb.append("=== LOOP_FEEDBACK_BEGIN ===\n");
			int n = 0;
			for (var e : ls) {
				if (n++ >= TOP_N) break;
				sb.append("  ").append(LOOP_HITS[e.getKey()]).append("  id=").append(e.getKey())
				  .append("  ").append(e.getValue()).append('\n');
			}
			System.err.print(sb);
		}
		if (MAP == null) return;
		List<Map.Entry<String, LongAdder>> es = new ArrayList<>(MAP.entrySet());
		es.sort((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()));
		StringBuilder sb = new StringBuilder(1 << 16);
		sb.append("=== FEEDBACK_BEGIN ===\n");
		sb.append("CONFIG totalKeys=").append(es.size()).append(" top=").append(TOP_N).append('\n');
		int n = 0;
		for (Map.Entry<String, LongAdder> e : es) {
			if (n++ >= TOP_N) break;
			sb.append("  ").append(e.getValue().sum()).append("  ").append(e.getKey()).append('\n');
		}
		System.err.print(sb);
	}
}
