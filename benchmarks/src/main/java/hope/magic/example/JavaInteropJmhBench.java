package hope.magic.example;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSFunction;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Value;
import org.openjdk.jmh.annotations.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 6, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 3, jvmArgsAppend = {
	"-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch",
	"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.reflect=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.vm.annotation=ALL-UNNAMED",
	"--add-opens=java.base/java.lang=ALL-UNNAMED",
	"--add-opens=java.base/java.lang.invoke=ALL-UNNAMED"
})
public class JavaInteropJmhBench {

	public static class HostBean {
		public double acc;
		public int count;

		public HostBean(double init) {
			this.acc = init;
			this.count = 0;
		}

		public double step(double x, double y) {
			this.acc = this.acc + x * y;
			this.count++;
			return this.acc;
		}

		public static double staticMix(double a, double b) {
			return a * 0.5 + b * 1.5;
		}

		public static double applyCallback(DoubleUnaryOperator fn, int n) {
			double sum = 0.0;
			for (int i = 0; i < n; i++) {
				sum += fn.applyAsDouble(i);
			}
			return sum;
		}
	}

	private static final String JS_INTEROP_SRC = """
		var HostBean = Java.type("hope.magic.example.JavaInteropJmhBench$HostBean");

		function benchFieldMethodStatic(bean) {
			bean.acc = 1.0;
			bean.count = 0;
			var sum = 0.0;
			for (var i = 0; i < 5000; i++) {
				var v = bean.step(i & 31, 0.25);
				sum += HostBean.staticMix(bean.acc, v);
			}
			return sum + bean.count;
		}

		var MAP_KEYS = ["k0","k1","k2","k3","k4","k5","k6","k7","k8","k9","k10","k11","k12","k13","k14","k15"];

		function benchListMap(list, map) {
			var n = list.size();
			var sum = 0.0;
			for (var pass = 0; pass < 10; pass++) {
				for (var i = 0; i < n; i++) {
					var v = list.get(i);
					var nv = v + 1.0;
					list.set(i, nv);
					var k = MAP_KEYS[i & 15];
					var mv = map.get(k);
					map.put(k, mv + 0.5);
					sum += nv + mv;
				}
			}
			return sum;
		}

		function benchLambdaCallback(javaOp) {
			var acc = 1.0;
			for (var i = 0; i < 2000; i++) {
				acc = javaOp.applyAsDouble(acc, i & 15);
			}
			var cbSum = HostBean.applyCallback(function(x) { return x * 2.0 + 1.0; }, 2000);
			return acc + cbSum;
		}
		""";

	private JSContext magicCtx;
	private JSFunction magicB1, magicB2, magicB3;
	private Context graalCtx;
	private Value graalB1, graalB2, graalB3;

	private HostBean magicBean, graalBean;
	private List<Double> magicList, graalList;
	private Map<String, Double> magicMap, graalMap;
	private DoubleBinaryOperator javaOp;

	private static List<Double> newList() {
		List<Double> l = new ArrayList<>(256);
		for (int i = 0; i < 256; i++) l.add((double) i);
		return l;
	}

	private static Map<String, Double> newMap() {
		Map<String, Double> m = new HashMap<>(32);
		for (int i = 0; i < 16; i++) m.put("k" + i, (double) i);
		return m;
	}

	private static void verifyMatch(String name, double m, double g) {
		if (Double.isNaN(m) || Double.isNaN(g) || Math.abs(m - g) > 1e-6 * Math.max(1.0, Math.abs(g))) {
			throw new AssertionError("Mismatch on " + name + ": magic=" + m + " vs graal=" + g);
		}
	}

	private boolean steadyInit;

	@Setup(Level.Trial)
	public void setup() {
		javaOp = (a, b) -> a * 0.75 + b * 0.25;
	}

	private void ensureSteady() throws Throwable {
		if (steadyInit) return;
		steadyInit = true;
		magicCtx = new JSContext();
		magicCtx.eval(JS_INTEROP_SRC);
		magicB1 = (JSFunction) magicCtx.get("benchFieldMethodStatic");
		magicB2 = (JSFunction) magicCtx.get("benchListMap");
		magicB3 = (JSFunction) magicCtx.get("benchLambdaCallback");

		graalCtx = Context.newBuilder("js")
			.allowHostAccess(HostAccess.ALL)
			.allowHostClassLookup(s -> true)
			.build();
		graalCtx.eval("js", JS_INTEROP_SRC);
		graalB1 = graalCtx.getBindings("js").getMember("benchFieldMethodStatic");
		graalB2 = graalCtx.getBindings("js").getMember("benchListMap");
		graalB3 = graalCtx.getBindings("js").getMember("benchLambdaCallback");

		magicBean = new HostBean(1.0);
		graalBean = new HostBean(1.0);
		magicList = newList();
		graalList = newList();
		magicMap = newMap();
		graalMap = newMap();

		// Strict correctness verification on all 3 boundaries
		verifyMatch("i01_field_method_static",
			((Number) magicB1.call(magicCtx, null, new Object[]{ magicBean })).doubleValue(),
			graalB1.execute(graalBean).asDouble());
		verifyMatch("i02_list_map",
			((Number) magicB2.call(magicCtx, null, new Object[]{ newList(), newMap() })).doubleValue(),
			graalB2.execute(newList(), newMap()).asDouble());
		verifyMatch("i03_lambda_callback",
			((Number) magicB3.call(magicCtx, null, new Object[]{ javaOp })).doubleValue(),
			graalB3.execute(javaOp).asDouble());
	}

	@TearDown(Level.Trial)
	public void tearDown() {
		if (graalCtx != null) graalCtx.close();
	}

	// ==================== Steady-State Interop ====================

	@Benchmark
	public double i01_field_method_static_magic() throws Throwable {
		ensureSteady();
		return ((Number) magicB1.call(magicCtx, null, new Object[]{ magicBean })).doubleValue();
	}

	@Benchmark
	public double i01_field_method_static_graal() throws Throwable {
		ensureSteady();
		return graalB1.execute(graalBean).asDouble();
	}

	@Benchmark
	public double i02_list_map_magic() throws Throwable {
		ensureSteady();
		return ((Number) magicB2.call(magicCtx, null, new Object[]{ magicList, magicMap })).doubleValue();
	}

	@Benchmark
	public double i02_list_map_graal() throws Throwable {
		ensureSteady();
		return graalB2.execute(graalList, graalMap).asDouble();
	}

	@Benchmark
	public double i03_lambda_callback_magic() throws Throwable {
		ensureSteady();
		return ((Number) magicB3.call(magicCtx, null, new Object[]{ javaOp })).doubleValue();
	}

	@Benchmark
	public double i03_lambda_callback_graal() throws Throwable {
		ensureSteady();
		return graalB3.execute(javaOp).asDouble();
	}

	// ==================== Cold-Start (SingleShot: Fresh Context + Eval + First Call) ====================

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i01_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(JS_INTEROP_SRC);
		JSFunction fn = (JSFunction) ctx.get("benchFieldMethodStatic");
		return ((Number) fn.call(ctx, null, new Object[]{ new HostBean(1.0) })).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i01_cold_graal() {
		try (Context ctx = Context.newBuilder("js").allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			ctx.eval("js", JS_INTEROP_SRC);
			return ctx.getBindings("js").getMember("benchFieldMethodStatic").execute(new HostBean(1.0)).asDouble();
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i02_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(JS_INTEROP_SRC);
		JSFunction fn = (JSFunction) ctx.get("benchListMap");
		return ((Number) fn.call(ctx, null, new Object[]{ newList(), newMap() })).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i02_cold_graal() {
		try (Context ctx = Context.newBuilder("js").allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			ctx.eval("js", JS_INTEROP_SRC);
			return ctx.getBindings("js").getMember("benchListMap").execute(newList(), newMap()).asDouble();
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i03_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(JS_INTEROP_SRC);
		JSFunction fn = (JSFunction) ctx.get("benchLambdaCallback");
		return ((Number) fn.call(ctx, null, new Object[]{ javaOp })).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double i03_cold_graal() {
		try (Context ctx = Context.newBuilder("js").allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			ctx.eval("js", JS_INTEROP_SRC);
			return ctx.getBindings("js").getMember("benchLambdaCallback").execute(javaOp).asDouble();
		}
	}
}
