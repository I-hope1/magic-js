package hope.magic.example;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSFunction;
import org.graalvm.polyglot.Context;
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
public class GuardrailBaselineJmhBench {

	private static final String R05_SRC = """
		var pool = [
		    { a: 1, x: 1, y: 2, z: 3 },
		    { b: 1, x: 2, y: 3, z: 4 },
		    { c: 1, x: 3, y: 4, z: 5 },
		    { d: 1, x: 4, y: 5, z: 6 },
		    { e: 1, x: 5, y: 6, z: 7 }
		];
		function polySum() {
		    var s = 0;
		    for (var i = 0; i < 10000; i++) {
		        var o = pool[i % 5];
		        s += o.x + o.y * 2 + o.z * 3;
		    }
		    return s;
		}
		""";

	private static final String PROTO_CHURN_SRC = """
		function benchPolyDeltaBlueChurn() {
		  function Strength(v) { this.val = v; }
		  function UnaryA(v, s) { this.v = v; this.strength = s; }
		  UnaryA.prototype.execute = function () { return (this.v.val + this.strength.val) | 0; };
		  function UnaryB(v, s) { this.v = v; this.strength = s; }
		  UnaryB.prototype.execute = function () { return ((this.v.val << 1) - this.strength.val) | 0; };
		  function BinaryA(a, b, s) { this.a = a; this.b = b; this.strength = s; }
		  BinaryA.prototype.execute = function () { return (this.a.val + this.b.val + this.strength.val) | 0; };
		  function BinaryB(a, b, s) { this.a = a; this.b = b; this.strength = s; }
		  BinaryB.prototype.execute = function () { return (this.a.val - this.b.val + (this.strength.val & 7)) | 0; };

		  var v0 = { val: 3 }, v1 = { val: 7 }, v2 = { val: 11 };
		  var s0 = new Strength(1), s1 = new Strength(2), s2 = new Strength(5);
		  var constraints = [
		    new UnaryA(v0, s0),
		    new UnaryB(v1, s1),
		    new BinaryA(v0, v1, s2),
		    new BinaryB(v1, v2, s1)
		  ];
		  var acc = 0;
		  for (var i = 0; i < 1000000; i++) {
		    var c = constraints[i & 3];
		    acc = (acc + c.execute()) | 0;
		    v0.val = (v0.val + 1) & 1023;
		    v1.val = (v1.val + 2) & 1023;
		  }
		  return acc;
		}
		""";

	private String deltaBlueSrc;
	private JSContext steadyMagicCtx;
	private JSFunction steadyMagicChurn;
	private Context steadyGraalCtx;
	private Value steadyGraalChurn;

	private static String loadFile(String relPath) throws Exception {
		Path p = Path.of(relPath);
		if (!Files.exists(p)) {
			p = Path.of("..").resolve(relPath);
		}
		return Files.readString(p, StandardCharsets.UTF_8);
	}

	private static void assertEq(String name, double actual, double expected) {
		if (Double.isNaN(actual) || Math.abs(actual - expected) > 1e-6) {
			throw new AssertionError(name + ": expected=" + expected + " actual=" + actual);
		}
	}

	@Setup(Level.Trial)
	public void setup() throws Exception {
		String baseJs = loadFile("src/test/resources/benchmarks/octane/base.js");
		String dbJs = loadFile("src/test/resources/benchmarks/octane/deltablue.js")
			.replace("Object.defineProperty(Object.prototype, \"inheritsFrom\",",
				"if (!Object.prototype.hasOwnProperty(\"inheritsFrom\")) Object.defineProperty(Object.prototype, \"inheritsFrom\",");
		this.deltaBlueSrc = "function alert(msg) { throw new Error(String(msg)); }\n" + baseJs + "\n" + dbJs;

		// Steady-state prototype-churn setup (only initialized when steady benchmarks run? Cheap enough at Trial level,
		// and SingleShot creates its own fresh context inside each benchmark method.)
		// Note: To keep SingleShot JVM completely cold for the target engine, we keep steady contexts lazy.
	}

	private void ensureSteadyMagic() throws Throwable {
		if (steadyMagicCtx == null) {
			steadyMagicCtx = new JSContext();
			steadyMagicCtx.eval(PROTO_CHURN_SRC);
			steadyMagicChurn = (JSFunction) steadyMagicCtx.get("benchPolyDeltaBlueChurn");
			double r = ((Number) steadyMagicChurn.call(steadyMagicCtx, null, new Object[0])).doubleValue();
			assertEq("steadyMagicChurn", r, 765157904.0);
		}
	}

	private void ensureSteadyGraal() {
		if (steadyGraalCtx == null) {
			steadyGraalCtx = Context.newBuilder("js").build();
			steadyGraalCtx.eval("js", PROTO_CHURN_SRC);
			steadyGraalChurn = steadyGraalCtx.getBindings("js").getMember("benchPolyDeltaBlueChurn");
			double r = steadyGraalChurn.execute().asDouble();
			assertEq("steadyGraalChurn", r, 765157904.0);
		}
	}

	@TearDown(Level.Trial)
	public void tearDown() {
		if (steadyGraalCtx != null) {
			steadyGraalCtx.close();
		}
	}

	// ==================== SingleShot Cold Start (Fresh Context + Eval + First Call) ====================

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss01_r10_deltablue_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(deltaBlueSrc);
		JSFunction fn = (JSFunction) ctx.get("deltaBlue");
		fn.call(ctx, null, new Object[0]);
		double sum = ((Number) ctx.eval("var _s=0; for(var _k=0;_k<10;_k++) _s+=_k; _s")).doubleValue();
		assertEq("ss01_magic", sum, 45.0);
		return sum;
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss01_r10_deltablue_cold_graal() {
		try (Context ctx = Context.newBuilder("js").build()) {
			ctx.eval("js", deltaBlueSrc);
			ctx.getBindings("js").getMember("deltaBlue").execute();
			double sum = ctx.eval("js", "var _s=0; for(var _k=0;_k<10;_k++) _s+=_k; _s").asDouble();
			assertEq("ss01_graal", sum, 45.0);
			return sum;
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss02_r05_poly_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(R05_SRC);
		JSFunction fn = (JSFunction) ctx.get("polySum");
		double r = ((Number) fn.call(ctx, null, new Object[0])).doubleValue();
		assertEq("ss02_magic", r, 260000.0);
		return r;
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss02_r05_poly_cold_graal() {
		try (Context ctx = Context.newBuilder("js").build()) {
			ctx.eval("js", R05_SRC);
			double r = ctx.getBindings("js").getMember("polySum").execute().asDouble();
			assertEq("ss02_graal", r, 260000.0);
			return r;
		}
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss03_proto_churn_cold_magic() throws Throwable {
		JSContext ctx = new JSContext();
		ctx.eval(PROTO_CHURN_SRC);
		JSFunction fn = (JSFunction) ctx.get("benchPolyDeltaBlueChurn");
		double r = ((Number) fn.call(ctx, null, new Object[0])).doubleValue();
		assertEq("ss03_magic", r, 765157904.0);
		return r;
	}

	@Benchmark
	@BenchmarkMode(Mode.SingleShotTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 0)
	@Measurement(iterations = 1)
	@Fork(5)
	public double ss03_proto_churn_cold_graal() {
		try (Context ctx = Context.newBuilder("js").build()) {
			ctx.eval("js", PROTO_CHURN_SRC);
			double r = ctx.getBindings("js").getMember("benchPolyDeltaBlueChurn").execute().asDouble();
			assertEq("ss03_graal", r, 765157904.0);
			return r;
		}
	}

	// ==================== Steady-State Non-Hoisted Constructor Prototype Churn ====================

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 8, time = 600, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
	@Fork(3)
	public double st01_proto_churn_steady_magic() throws Throwable {
		ensureSteadyMagic();
		return ((Number) steadyMagicChurn.call(steadyMagicCtx, null, new Object[0])).doubleValue();
	}

	@Benchmark
	@BenchmarkMode(Mode.AverageTime)
	@OutputTimeUnit(TimeUnit.MILLISECONDS)
	@Warmup(iterations = 8, time = 600, timeUnit = TimeUnit.MILLISECONDS)
	@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
	@Fork(3)
	public double st01_proto_churn_steady_graal() {
		ensureSteadyGraal();
		return steadyGraalChurn.execute().asDouble();
	}
}
