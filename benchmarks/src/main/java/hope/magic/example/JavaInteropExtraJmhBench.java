package hope.magic.example;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSFunction;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.openjdk.jmh.annotations.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@Fork(value = 3, jvmArgsAppend = {
	"-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch",
	"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.reflect=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.vm.annotation=ALL-UNNAMED",
	"--add-opens=java.base/java.lang=ALL-UNNAMED",
	"--add-opens=java.base/java.lang.invoke=ALL-UNNAMED"
})
public class JavaInteropExtraJmhBench {

	public static class EscapingSink {
		public final double[] out;
		public final JavaInteropJmhBench.HostBean[] beans;

		public EscapingSink(int size) {
			this.out = new double[size];
			this.beans = new JavaInteropJmhBench.HostBean[64];
			for (int i = 0; i < beans.length; i++) {
				beans[i] = new JavaInteropJmhBench.HostBean(1.0 + i * 0.1);
			}
		}

		public JavaInteropJmhBench.HostBean getBean(int idx) {
			return beans[idx & 63];
		}

		public void record(int idx, double v) {
			out[idx] = v;
		}

		public double checksum() {
			double s = 0.0;
			for (double v : out) s += v;
			return s;
		}
	}

	private static final String JS_ESCAPING_SRC = """
		var HostBean = Java.type("hope.magic.example.JavaInteropJmhBench$HostBean");

		function benchEscaping(sink) {
			var n = 5000;
			for (var i = 0; i < n; i++) {
				var b = sink.getBean(i);
				var v = b.step(i & 31, 0.25);
				var m = HostBean.staticMix(b.acc, v);
				sink.record(i, m);
			}
			return sink.checksum();
		}
		""";

	private static final String JS_I01_SRC = """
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
		""";

	private JSContext magicCtx;
	private JSFunction magicEscFn;
	private Context graalCtx;
	private Value graalEscFn;
	private EscapingSink magicSink, graalSink;

	// Shared-Engine GraalJS & warm-JVM new-Context comparison
	private Engine sharedEngine;
	private Source cachedI01Source;
	private Source cachedDeltaBlueSource;
	private String deltaBlueSrc;

	private static String loadFile(String relPath) throws Exception {
		Path p = Path.of(relPath);
		if (!Files.exists(p)) p = Path.of("..").resolve(relPath);
		return Files.readString(p, StandardCharsets.UTF_8);
	}

	private static void verifyMatch(String name, double m, double g) {
		if (Double.isNaN(m) || Double.isNaN(g) || Math.abs(m - g) > 1e-5 * Math.max(1.0, Math.abs(g))) {
			throw new AssertionError("Mismatch on " + name + ": magic=" + m + " vs graal=" + g);
		}
	}

	@Setup(Level.Trial)
	public void setup() throws Throwable {
		// 1. Escaping i01b steady state
		magicCtx = new JSContext();
		magicCtx.eval(JS_ESCAPING_SRC);
		magicEscFn = (JSFunction) magicCtx.get("benchEscaping");

		graalCtx = Context.newBuilder("js")
			.allowHostAccess(HostAccess.ALL)
			.allowHostClassLookup(s -> true)
			.build();
		graalCtx.eval("js", JS_ESCAPING_SRC);
		graalEscFn = graalCtx.getBindings("js").getMember("benchEscaping");

		magicSink = new EscapingSink(5000);
		graalSink = new EscapingSink(5000);

		verifyMatch("i01b_escaping",
			((Number) magicEscFn.call(magicCtx, null, new Object[]{ new EscapingSink(5000) })).doubleValue(),
			graalEscFn.execute(new EscapingSink(5000)).asDouble());

		// 2. Shared Engine + Cached Source for fair GraalJS cold-Context comparison
		String baseJs = loadFile("src/test/resources/benchmarks/octane/base.js");
		String dbJs = loadFile("src/test/resources/benchmarks/octane/deltablue.js")
			.replace("Object.defineProperty(Object.prototype, \"inheritsFrom\",",
				"if (!Object.prototype.hasOwnProperty(\"inheritsFrom\")) Object.defineProperty(Object.prototype, \"inheritsFrom\",");
		deltaBlueSrc = "function alert(msg) { throw new Error(String(msg)); }\n" + baseJs + "\n" + dbJs;

		sharedEngine = Engine.newBuilder("js").build();
		cachedI01Source = Source.newBuilder("js", JS_I01_SRC, "i01.js").cached(true).buildLiteral();
		cachedDeltaBlueSource = Source.newBuilder("js", deltaBlueSrc, "deltablue.js").cached(true).buildLiteral();

		// Pre-warm the shared Engine once so we measure fresh Context creation + eval(cachedSource) + first call
		try (Context warm = Context.newBuilder("js").engine(sharedEngine).allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			warm.eval(cachedI01Source);
			warm.getBindings("js").getMember("benchFieldMethodStatic").execute(new JavaInteropJmhBench.HostBean(1.0));
			warm.eval(cachedDeltaBlueSource);
			warm.getBindings("js").getMember("deltaBlue").execute();
		}
	}

	@TearDown(Level.Trial)
	public void tearDown() {
		if (graalCtx != null) graalCtx.close();
		if (sharedEngine != null) sharedEngine.close();
	}

	// ==================== i01b: Non-Escapable / Consumed HostBean Interop ====================

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MICROSECONDS)
	@Warmup(iterations = 6, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double i01b_escaping_magic() throws Throwable {
		return ((Number) magicEscFn.call(magicCtx, null, new Object[]{ magicSink })).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MICROSECONDS)
	@Warmup(iterations = 6, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double i01b_escaping_graal() {
		return graalEscFn.execute(graalSink).asDouble();
	}

	// ==================== Fair Cold-Context (Shared Engine + Cached Source vs Warm-JVM New JSContext) ====================

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double ctx_new_i01_graal_shared_engine() {
		try (Context ctx = Context.newBuilder("js").engine(sharedEngine)
				.allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			ctx.eval(cachedI01Source);
			return ctx.getBindings("js").getMember("benchFieldMethodStatic").execute(new JavaInteropJmhBench.HostBean(1.0)).asDouble();
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double ctx_new_i01_magic_new_ctx() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(JS_I01_SRC);
		JSFunction fn = (JSFunction) ctx.get("benchFieldMethodStatic");
		return ((Number) fn.call(ctx, null, new Object[]{ new JavaInteropJmhBench.HostBean(1.0) })).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double ctx_new_r10_graal_shared_engine() {
		try (Context ctx = Context.newBuilder("js").engine(sharedEngine).allowHostAccess(HostAccess.ALL).allowHostClassLookup(s -> true).build()) {
			ctx.eval(cachedDeltaBlueSource);
			ctx.getBindings("js").getMember("deltaBlue").execute();
			return 1.0;
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 400, timeUnit = TimeUnit.MILLISECONDS)
	public double ctx_new_r10_magic_new_ctx() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(deltaBlueSrc);
		JSFunction fn = (JSFunction) ctx.get("deltaBlue");
		fn.call(ctx, null, new Object[0]);
		return 1.0;
	}
}
