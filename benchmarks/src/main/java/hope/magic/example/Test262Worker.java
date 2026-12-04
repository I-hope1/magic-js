package hope.magic.example;

import hope.magic.js.runtime.JSContext;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Chunked in-process Test262 worker supporting both MagicJS and GraalJS reference runs.
 * Invoked by scripts/run_test262.py with a chunk manifest (e.g., 500 cases per JVM process)
 * to keep Metaspace bounded and enforce per-case watchdog timeouts.
 */
public class Test262Worker {

	private static final Pattern FRONTMATTER = Pattern.compile("^/\\*---([\\s\\S]*?)---\\*/", Pattern.MULTILINE);
	private static final Map<String, String> HARNESS_CACHE = new HashMap<>();
	private static final long TIMEOUT_MS = Long.getLong("test262.timeout.ms", 2000L);

	static class Meta {
		final List<String> includes = new ArrayList<>();
		final List<String> flags = new ArrayList<>();
		final List<String> features = new ArrayList<>();
		String negativePhase;
		String negativeType;
	}

	static Meta parseMeta(String src) {
		Meta m = new Meta();
		Matcher mat = FRONTMATTER.matcher(src);
		if (!mat.find()) return m;
		String[] lines = mat.group(1).split("\\R");
		String section = null;
		for (String raw : lines) {
			String trimmed = raw.trim();
			if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
			boolean indented = raw.startsWith(" ") || raw.startsWith("\t");
			if (!indented) {
				section = null;
				if (trimmed.startsWith("includes:")) {
					section = "includes";
					addInlineList(trimmed.substring("includes:".length()), m.includes);
				} else if (trimmed.startsWith("flags:")) {
					section = "flags";
					addInlineList(trimmed.substring("flags:".length()), m.flags);
				} else if (trimmed.startsWith("features:")) {
					section = "features";
					addInlineList(trimmed.substring("features:".length()), m.features);
				} else if (trimmed.startsWith("negative:")) {
					section = "negative";
				}
			} else if (section != null) {
				if ("negative".equals(section)) {
					if (trimmed.startsWith("phase:")) {
						m.negativePhase = stripQuotes(trimmed.substring("phase:".length()).trim());
					} else if (trimmed.startsWith("type:")) {
						m.negativeType = stripQuotes(trimmed.substring("type:".length()).trim());
					}
				} else if (trimmed.startsWith("-")) {
					String item = stripQuotes(trimmed.substring(1).trim());
					if (!item.isEmpty()) {
						if ("includes".equals(section)) m.includes.add(item);
						else if ("flags".equals(section)) m.flags.add(item);
						else if ("features".equals(section)) m.features.add(item);
					}
				}
			}
		}
		return m;
	}

	private static String stripQuotes(String s) {
		if ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'"))) {
			return s.substring(1, s.length() - 1);
		}
		return s;
	}

	private static void addInlineList(String raw, List<String> out) {
		String t = raw.trim();
		if (t.isEmpty()) return;
		if (t.startsWith("[") && t.endsWith("]")) {
			t = t.substring(1, t.length() - 1);
		}
		for (String part : t.split(",")) {
			String item = stripQuotes(part.trim());
			if (!item.isEmpty()) out.add(item);
		}
	}

	private static String stripFrontmatter(String src) {
		Matcher mat = FRONTMATTER.matcher(src);
		return mat.find() ? src.substring(mat.end()) : src;
	}

	private static String loadHarness(Path harnessDir, String name) {
		return HARNESS_CACHE.computeIfAbsent(name, k -> {
			try {
				Path p = harnessDir.resolve(k);
				return Files.exists(p) ? Files.readString(p, StandardCharsets.UTF_8) : "";
			} catch (Exception e) {
				return "";
			}
		});
	}

	private static String buildProgram(Path harnessDir, Meta meta, String body, boolean strict) {
		StringBuilder sb = new StringBuilder();
		if (strict) {
			sb.append("\"use strict\";\n");
		}
		if (!meta.flags.contains("raw")) {
			sb.append(loadHarness(harnessDir, "sta.js")).append('\n');
			sb.append(loadHarness(harnessDir, "assert.js")).append('\n');
			if (meta.flags.contains("async")) {
				sb.append("var __test262_done = false; var __test262_err = null;\n");
				sb.append("function $DONE(err) { __test262_done = true; if (err) { __test262_err = String(err); } }\n");
			}
			for (String inc : meta.includes) {
				if ("doneprintHandle.js".equals(inc) && meta.flags.contains("async")) continue;
				sb.append(loadHarness(harnessDir, inc)).append('\n');
			}
		}
		sb.append(body);
		if (meta.flags.contains("async") && !meta.flags.contains("raw")) {
			sb.append("\n;(function(){ if (__test262_err !== null) throw new Test262Error(__test262_err); if (!__test262_done) throw new Test262Error('async $DONE not called'); })();\n");
		}
		return sb.toString();
	}

	private static boolean errorMatchesType(String msg, String expectedType) {
		if (expectedType == null || expectedType.isEmpty()) return true;
		if (msg == null) return false;
		return msg.contains(expectedType);
	}

	static String[] runMagicOne(Path harnessDir, Path file, Meta meta, String body, boolean strict) {
		String program = buildProgram(harnessDir, meta, body, strict);
		try {
			JSContext ctx = new JSContext();
			ctx.eval(program, file.getFileName().toString());
			if (meta.negativeType != null) {
				return new String[]{"FAIL_DEFECT", "Expected " + meta.negativePhase + " error " + meta.negativeType + " but succeeded"};
			}
			return new String[]{"PASS", ""};
		} catch (Error err) {
			return new String[]{"FAIL_CRASH", err.getClass().getSimpleName() + ": " + safeMsg(err.getMessage())};
		} catch (Throwable t) {
			String msg = t.getClass().getSimpleName() + ": " + safeMsg(t.getMessage());
			if (meta.negativeType != null) {
				if (errorMatchesType(msg, meta.negativeType)) {
					return new String[]{"PASS", ""};
				}
				return new String[]{"FAIL_DEFECT", "Expected " + meta.negativeType + " got " + msg};
			}
			return new String[]{"FAIL_DEFECT", msg};
		}
	}

	static String[] runGraalOne(Engine sharedEngine, Path harnessDir, Path file, Meta meta, String body, boolean strict) {
		String program = buildProgram(harnessDir, meta, body, strict);
		boolean isModule = meta.flags.contains("module");
		try (Context ctx = Context.newBuilder("js").engine(sharedEngine).build()) {
			Source src = Source.newBuilder("js", program, isModule ? file.getFileName().toString().replace(".js", ".mjs") : file.getFileName().toString())
				.cached(false)
				.buildLiteral();
			ctx.eval(src);
			if (meta.negativeType != null) {
				return new String[]{"FAIL_DEFECT", "Expected " + meta.negativePhase + " error " + meta.negativeType + " but succeeded"};
			}
			return new String[]{"PASS", ""};
		} catch (PolyglotException pe) {
			String msg = safeMsg(pe.getMessage());
			if (meta.negativeType != null) {
				if (errorMatchesType(msg, meta.negativeType)) {
					return new String[]{"PASS", ""};
				}
				return new String[]{"FAIL_DEFECT", "Expected " + meta.negativeType + " got " + msg};
			}
			return new String[]{"FAIL_DEFECT", msg};
		} catch (Error err) {
			return new String[]{"FAIL_CRASH", err.getClass().getSimpleName() + ": " + safeMsg(err.getMessage())};
		} catch (Throwable t) {
			return new String[]{"FAIL_DEFECT", t.getClass().getSimpleName() + ": " + safeMsg(t.getMessage())};
		}
	}

	private static String safeMsg(String s) {
		if (s == null) return "";
		String clean = s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ');
		return clean.length() > 180 ? clean.substring(0, 180) : clean;
	}

	private static String jsonEsc(String s) {
		if (s == null) return "";
		StringBuilder sb = new StringBuilder(s.length());
		for (int i = 0; i < s.length(); i++) {
			char c = s.charAt(i);
			if (c == '\\') sb.append("\\\\");
			else if (c == '"') sb.append("\\\"");
			else if (c < 0x20 || c >= 0x7f) sb.append(String.format("\\u%04x", (int) c));
			else sb.append(c);
		}
		return sb.toString();
	}

	public static void main(String[] args) throws Exception {
		// Usage: Test262Worker <magic|graal> <test262Root> <manifestFile> <outJsonl>
		String engineName = args[0];
		Path root = Path.of(args[1]);
		Path manifest = Path.of(args[2]);
		Path outFile = Path.of(args[3]);
		Path harnessDir = root.resolve("harness");
		Path testRoot = root.resolve("test");

		List<String> lines = Files.readAllLines(manifest, StandardCharsets.UTF_8);
		Engine graalEngine = "graal".equals(engineName) ? Engine.newBuilder("js").build() : null;
		ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "t262-worker");
			t.setDaemon(true);
			return t;
		});

		StringBuilder out = new StringBuilder(lines.size() * 120);
		try {
			for (String line : lines) {
				if (line.isBlank()) continue;
				String[] parts = line.split("\t");
				String rel = parts[0];
				boolean strict = "1".equals(parts[1]);
				Path file = testRoot.resolve(rel);
				String src = Files.readString(file, StandardCharsets.UTF_8);
				Meta meta = parseMeta(src);
				String body = stripFrontmatter(src);

				long t0 = System.nanoTime();
				Future<String[]> fut = exec.submit(() ->
					"magic".equals(engineName)
						? runMagicOne(harnessDir, file, meta, body, strict)
						: runGraalOne(graalEngine, harnessDir, file, meta, body, strict)
				);
				String status;
				String msg;
				try {
					String[] res = fut.get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
					status = res[0];
					msg = res[1];
				} catch (TimeoutException te) {
					fut.cancel(true);
					status = "FAIL_TIMEOUT";
					msg = "Timeout > " + TIMEOUT_MS + " ms";
					// Replace stuck worker thread so subsequent tests aren't blocked
					exec.shutdownNow();
					exec = Executors.newSingleThreadExecutor(r -> {
						Thread t = new Thread(r, "t262-worker");
						t.setDaemon(true);
						return t;
					});
				} catch (Throwable t) {
					status = "FAIL_CRASH";
					msg = t.getClass().getSimpleName() + ": " + safeMsg(t.getMessage());
				}
				double ms = (System.nanoTime() - t0) / 1e6;
				out.append("{\"file\":\"").append(jsonEsc(rel))
				   .append("\",\"strict\":").append(strict)
				   .append(",\"status\":\"").append(status)
				   .append("\",\"ms\":").append(String.format(Locale.ROOT, "%.2f", ms))
				   .append(",\"msg\":\"").append(jsonEsc(msg)).append("\"}\n");
			}
		} finally {
			exec.shutdownNow();
			if (graalEngine != null) graalEngine.close();
		}

		Files.writeString(outFile, out.toString(), StandardCharsets.UTF_8);

		// Report Metaspace usage for this chunk
		for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
			if ("Metaspace".equals(pool.getName())) {
				var u = pool.getUsage();
				System.out.printf(Locale.ROOT, "[METASPACE %s] used=%.1f MB committed=%.1f MB cases=%d%n",
					engineName, u.getUsed() / (1024.0 * 1024.0), u.getCommitted() / (1024.0 * 1024.0), lines.size());
			}
		}
	}
}
