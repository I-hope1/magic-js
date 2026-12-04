package hope.magic.example;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSFunction;
import org.openjdk.jmh.annotations.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 8, time = 600, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 500, timeUnit = TimeUnit.MILLISECONDS)
@Fork(value = 3, jvmArgsAppend = {
	"-Xms1g", "-Xmx1g", "-XX:+AlwaysPreTouch",
	"--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.reflect=ALL-UNNAMED",
	"--add-exports=java.base/jdk.internal.vm.annotation=ALL-UNNAMED",
	"--add-opens=java.base/java.lang=ALL-UNNAMED",
	"--add-opens=java.base/java.lang.invoke=ALL-UNNAMED"
})
public class OctaneFanoutJmhBench {

	private JSContext richardsCtx;
	private JSFunction richardsFn;

	private JSContext box2dCtx;
	private JSFunction box2dFn;

	private JSContext splayCtx;
	private JSFunction splayFn;

	private static String loadFile(String relPath) throws Exception {
		Path p = Path.of(relPath);
		if (!Files.exists(p)) {
			p = Path.of("..").resolve(relPath);
		}
		return Files.readString(p, StandardCharsets.UTF_8);
	}

	@Setup(Level.Trial)
	public void setup() throws Exception {
		String baseJs = loadFile("src/test/resources/benchmarks/octane/base.js");
		String alertStub = "function alert(msg) { throw new Error(String(msg)); }\n";

		// 1. Richards (internally verifies queueCount & holdCount on every call)
		String richardsJs = loadFile("src/test/resources/benchmarks/octane/richards.js");
		richardsCtx = new JSContext();
		richardsCtx.eval(alertStub + baseJs + "\n" + richardsJs);
		richardsFn = (JSFunction) richardsCtx.get("runRichards");

		// 2. Box2D (heavy polymorphic OOP physics engine)
		String box2dJs = loadFile("src/test/resources/benchmarks/octane/box2d.js");
		box2dCtx = new JSContext();
		box2dCtx.eval(alertStub + baseJs + "\n" + box2dJs + "\nsetupBox2D();\n");
		box2dFn = (JSFunction) box2dCtx.get("runBox2D");

		// 3. Splay
		String splayJs = loadFile("src/test/resources/benchmarks/octane/splay.js");
		splayCtx = new JSContext();
		splayCtx.eval(alertStub + baseJs + "\n" + splayJs + "\nSplaySetup();\n");
		splayFn = (JSFunction) splayCtx.get("SplayRun");
	}

	@Benchmark
	public Object o01_richards_magic() throws Throwable {
		return richardsFn.call(richardsCtx, null, new Object[0]);
	}

	@Benchmark
	public Object o02_box2d_magic() throws Throwable {
		return box2dFn.call(box2dCtx, null, new Object[0]);
	}

	@Benchmark
	public Object o03_splay_magic() throws Throwable {
		return splayFn.call(splayCtx, null, new Object[0]);
	}
}
