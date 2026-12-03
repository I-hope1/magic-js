package hope.magic.js.test;

import hope.magic.js.compiler.JSCompiler;
import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Differential verification test comparing Spec ON (numeric specialization + call*Fast constants)
 * against Spec OFF (generic Object fallback), pinned Node-verified golden checksums, and live Node.js when available.
 */
public class SpecializationDifferentialTest {

	private static final double REL_TOL = 1e-9;

	private static String loadResource(String path) throws IOException {
		try (InputStream in = SpecializationDifferentialTest.class.getResourceAsStream(path)) {
			if (in == null) {
				throw new IllegalStateException("Missing test resource: " + path);
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	private static Object evalWithSpecs(String script, boolean numericSpec, boolean constFast, boolean sloppyGlobalThis) {
		boolean prevNumeric = JSCompiler.ENABLE_NUMERIC_SPECIALIZATION;
		boolean prevConst   = JSCompiler.ENABLE_CONST_FAST_VARIANTS;
		boolean prevSloppy  = JSCompiler.SLOPPY_GLOBAL_THIS;
		JSCompiler.ENABLE_NUMERIC_SPECIALIZATION = numericSpec;
		JSCompiler.ENABLE_CONST_FAST_VARIANTS = constFast;
		JSCompiler.SLOPPY_GLOBAL_THIS = sloppyGlobalThis;
		try {
			JSContext cx = new JSContext();
			return cx.eval(script);
		} finally {
			JSCompiler.ENABLE_NUMERIC_SPECIALIZATION = prevNumeric;
			JSCompiler.ENABLE_CONST_FAST_VARIANTS = prevConst;
			JSCompiler.SLOPPY_GLOBAL_THIS = prevSloppy;
		}
	}

	private static String buildOctaneScript(String file, String trailer) throws IOException {
		String base  = loadResource("/benchmarks/octane/base.js");
		String suite = loadResource("/benchmarks/octane/" + file);
		return "function alert(msg) { throw new Error(String(msg)); }\n"
		       + base + "\n" + suite + "\n" + trailer;
	}

	private static String evalOctane(String file, String trailer, boolean specOn, boolean sloppyGlobalThis) throws IOException {
		String full = buildOctaneScript(file, trailer);
		Object res  = evalWithSpecs(full, specOn, specOn, sloppyGlobalThis);
		return String.valueOf(res);
	}

	private static String buildExtraKernelsScript() throws IOException {
		String src      = loadResource("/benchmarks/extra_bench_10x.js");
		int    benchIdx = src.indexOf("function bench(");
		Assertions.assertTrue(benchIdx > 0, "Expected bench helper in extra_bench_10x.js");
		return src.substring(0, benchIdx)
		       + "\n[benchIntCrypto(), benchPolyDeltaBlue(), benchRayTrace(), benchNavierDense()].join(',');";
	}

	private static void assertRelClose(double expected, double actual, String label) {
		double tol = REL_TOL * Math.max(1.0, Math.abs(expected));
		Assertions.assertEquals(expected, actual, tol, label + " (expected=" + expected + ", actual=" + actual + ", tol=" + tol + ")");
	}

	private static String findNodeExecutable() {
		List<String> candidates = List.of(
		 "node",
		 "node.exe",
		 "E:\\Program Files\\nodejs\\node.exe",
		 "/usr/bin/node",
		 "/usr/local/bin/node"
		);
		for (String cand : candidates) {
			if (cand.contains(File.separator) && !Files.isExecutable(Path.of(cand))) {
				continue;
			}
			try {
				Process p = new ProcessBuilder(cand, "-v").redirectErrorStream(true).start();
				if (p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) {
					return cand;
				}
			} catch (Exception ignored) {
			}
		}
		return null;
	}

	private static String evalInNode(String nodeExe, String script) throws IOException, InterruptedException {
		Path tmp = Files.createTempFile("magic-js-diff-", ".js");
		try {
			String runner = script.contains("\n")
			 ? script
			 : script;
			// Replace trailing expression evaluation with stdout print.
			Files.writeString(tmp, runner, StandardCharsets.UTF_8);
			Process p = new ProcessBuilder(nodeExe, tmp.toAbsolutePath().toString())
			 .redirectErrorStream(true)
			 .start();
			boolean ok = p.waitFor(30, TimeUnit.SECONDS);
			String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
			Assertions.assertTrue(ok && p.exitValue() == 0, "Node execution failed: " + out);
			return out;
		} finally {
			Files.deleteIfExists(tmp);
		}
	}

	@Test
	public void testExtraKernelsSpecOnVsOffVsGoldenChecksums() throws IOException {
		String driver     = buildExtraKernelsScript();
		String specOnOut  = String.valueOf(evalWithSpecs(driver, true, true, false));
		String specOffOut = String.valueOf(evalWithSpecs(driver, false, false, false));

		// Node.js v24.18.0 verified golden outputs for all 4 kernels.
		String goldenNode = "-1145260544,765157904,695422601,310781";
		Assertions.assertEquals(goldenNode, specOnOut, "Spec ON checksum mismatch vs Node golden");
		Assertions.assertEquals(goldenNode, specOffOut, "Spec OFF checksum mismatch vs Node golden");
		Assertions.assertEquals(specOffOut, specOnOut, "Spec ON and Spec OFF diverged");
	}

	@Test
	public void testOctaneRichardsSpecOnVsOff() throws IOException {
		String trailer = """
		 for (var i = 0; i < 5; i++) runRichards();
		 EXPECTED_QUEUE_COUNT + ',' + EXPECTED_HOLD_COUNT;
		 """;
		String specOn  = evalOctane("richards.js", trailer, true, false);
		String specOff = evalOctane("richards.js", trailer, false, false);
		Assertions.assertEquals("2322,928", specOn);
		Assertions.assertEquals(specOn, specOff);
	}

	@Test
	public void testOctaneDeltaBlueSpecOnVsOff() throws IOException {
		String base  = loadResource("/benchmarks/octane/base.js");
		String suite = loadResource("/benchmarks/octane/deltablue.js")
		 .replace("Object.defineProperty(Object.prototype, \"inheritsFrom\",",
		  "if (!Object.prototype.hasOwnProperty(\"inheritsFrom\")) Object.defineProperty(Object.prototype, \"inheritsFrom\",");
		String full = "function alert(msg) { throw new Error(String(msg)); }\n" + base + "\n" + suite + "\n"
		              + """
		                for (var i = 0; i < 5; i++) deltaBlue();
		                'ok:' + planner.currentMark;
		                """;
		String specOn  = String.valueOf(evalWithSpecs(full, true, true, false));
		String specOff = String.valueOf(evalWithSpecs(full, false, false, false));
		Assertions.assertTrue(specOn.startsWith("ok:"), "Unexpected DeltaBlue result: " + specOn);
		Assertions.assertEquals(specOn, specOff);
	}

	@Test
	public void testOctaneSplaySpecOnVsOff() throws IOException {
		String trailer = """
		 var __prevRand = Math.random;
		 var __splayOut = "";
		 try {
		     BenchmarkSuite.ResetRNG();
		     SplaySetup();
		     for (var i = 0; i < 3; i++) SplayRun();
		     var keys = splayTree.exportKeys();
		     var sum = 0;
		     for (var i = 0; i < keys.length; i += 97) sum += keys[i];
		     SplayTearDown();
		     __splayOut = keys.length + ':' + Math.round(sum * 1e6);
		 } finally {
		     Math.random = __prevRand;
		 }
		 __splayOut;
		 """;
		String specOn  = evalOctane("splay.js", trailer, true, false);
		String specOff = evalOctane("splay.js", trailer, false, false);
		Assertions.assertTrue(specOn.startsWith("8000:"), "Unexpected Splay key count: " + specOn);
		Assertions.assertEquals(specOn, specOff);
	}

	private static String box2dChecksumTrailer() {
		return """
		 var world = MakeNewWorld();
		 for (var i = 0; i < 60; i++) world.Step(1 / 60, 10, 3);
		 var count = 0, sx = 0, sy = 0, sa = 0, svx = 0, svy = 0;
		 for (var b = world.GetBodyList(); b; b = b.GetNext()) {
		     count++;
		     var p = b.GetPosition();
		     var v = b.GetLinearVelocity();
		     sx += p.x; sy += p.y; sa += b.GetAngle();
		     svx += v.x; svy += v.y;
		 }
		 count + ',' + sx.toFixed(12) + ',' + sy.toFixed(12) + ',' + sa.toFixed(12)
		     + ',' + svx.toFixed(12) + ',' + svy.toFixed(12);
		 """;
	}

	@Test
	public void testOctaneBox2DSpecOnVsOffVsGoldenChecksum() throws IOException {
		String specOn  = evalOctane("box2d.js", box2dChecksumTrailer(), true, false);
		String specOff = evalOctane("box2d.js", box2dChecksumTrailer(), false, false);

		String[] onParts  = specOn.split(",");
		String[] offParts = specOff.split(",");
		Assertions.assertEquals(6, onParts.length);
		Assertions.assertEquals(52, Integer.parseInt(onParts[0]));
		Assertions.assertEquals(52, Integer.parseInt(offParts[0]));
		// Node.js v24.18.0 60-step 52-body physics golden checksum.
		double[] goldenNode = {52, -84.792408587845, 233.658444615423, -12.007867357613, 54.303241698911, -36.102633819823};
		for (int i = 1; i < 6; i++) {
			double vOn  = Double.parseDouble(onParts[i]);
			double vOff = Double.parseDouble(offParts[i]);
			assertRelClose(goldenNode[i], vOn, "Box2D Spec ON vs golden[" + i + "]");
			assertRelClose(goldenNode[i], vOff, "Box2D Spec OFF vs golden[" + i + "]");
			assertRelClose(vOff, vOn, "Box2D Spec ON vs OFF[" + i + "]");
		}
	}

	@Test
	public void testOctaneNavierStokesSloppyThisSpecOnVsOff() throws IOException {
		String trailer = """
		 setupNavierStokes();
		 for (var i = 0; i < 15; i++) runNavierStokes();
		 var d = solver.getDens();
		 nsFrameCounter + ',' + this.result + ',' + d[7000].toFixed(12);
		 """;
		String specOn  = evalOctane("navier-stokes.js", trailer, true, true);
		String specOff = evalOctane("navier-stokes.js", trailer, false, true);

		String[] onParts  = specOn.split(",");
		String[] offParts = specOff.split(",");
		Assertions.assertEquals("15", onParts[0]);
		Assertions.assertEquals("77", onParts[1]);
		Assertions.assertEquals("15", offParts[0]);
		Assertions.assertEquals("77", offParts[1]);
		double expectedD7000 = 0.6474598933161542;
		double vOn           = Double.parseDouble(onParts[2]);
		double vOff          = Double.parseDouble(offParts[2]);
		assertRelClose(expectedD7000, vOn, "NavierStokes d[7000] Spec ON vs golden");
		assertRelClose(expectedD7000, vOff, "NavierStokes d[7000] Spec OFF vs golden");
		assertRelClose(vOff, vOn, "NavierStokes d[7000] Spec ON vs OFF");
	}

	@Test
	public void testSloppyGlobalThisToggleBehavior() {
		String code = "function f() { return this === globalThis; } f();";
		Assertions.assertEquals(false, evalWithSpecs(code, true, true, false));
		Assertions.assertEquals(true, evalWithSpecs(code, true, true, true));
		Assertions.assertEquals(true, evalWithSpecs(code, false, false, true));
	}

	@Test
	public void testLiveNodeDifferentialCrossCheckWhenAvailable() throws IOException, InterruptedException {
		String nodeExe = findNodeExecutable();
		Assumptions.assumeTrue(nodeExe != null, "Node.js not available on PATH; skipping live Node comparison");

		// 1. Extra kernels live Node comparison
		String src      = loadResource("/benchmarks/extra_bench_10x.js");
		int    benchIdx = src.indexOf("function bench(");
		String extraJs = src.substring(0, benchIdx)
		                 + "\nconsole.log([benchIntCrypto(), benchPolyDeltaBlue(), benchRayTrace(), benchNavierDense()].join(','));";
		String nodeExtra = evalInNode(nodeExe, extraJs);
		String specOnExtra = String.valueOf(evalWithSpecs(buildExtraKernelsScript(), true, true, false));
		Assertions.assertEquals(nodeExtra, specOnExtra, "Spec ON diverged from live Node on extra kernels");

		// 2. Box2D 60-step 52-body live Node comparison (relative tolerance 1e-9)
		String boxScript = buildOctaneScript("box2d.js", """
		 var world = MakeNewWorld();
		 for (var i = 0; i < 60; i++) world.Step(1 / 60, 10, 3);
		 var count = 0, sx = 0, sy = 0, sa = 0, svx = 0, svy = 0;
		 for (var b = world.GetBodyList(); b; b = b.GetNext()) {
		     count++;
		     var p = b.GetPosition();
		     var v = b.GetLinearVelocity();
		     sx += p.x; sy += p.y; sa += b.GetAngle();
		     svx += v.x; svy += v.y;
		 }
		 console.log(count + ',' + sx.toFixed(12) + ',' + sy.toFixed(12) + ',' + sa.toFixed(12)
		     + ',' + svx.toFixed(12) + ',' + svy.toFixed(12));
		 """);
		String[] nodeBox  = evalInNode(nodeExe, boxScript).split(",");
		String[] specBox  = evalOctane("box2d.js", box2dChecksumTrailer(), true, false).split(",");
		Assertions.assertEquals(nodeBox[0], specBox[0]);
		for (int i = 1; i < 6; i++) {
			assertRelClose(Double.parseDouble(nodeBox[i]), Double.parseDouble(specBox[i]),
			 "Live Node vs Spec ON Box2D[" + i + "]");
		}
	}
}
