package hope.magic.example;

import hope.magic.js.runtime.JSShape;
import hope.magic.js.runtime.SymbolTable;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.util.concurrent.TimeUnit;

/**
 * Shape/Layout 过渡 + seal + 终态查找的分配模型（对齐另一台设备上的对照实验）。
 *
 * <p>每次 op 都从**全新 root shape** 出发（{@code createInitShapeForProto()}），因此迁移不会被全局
 * canonical 缓存命中，能真实反映「N 个连续 addProperty + 1 次 seal + 2 次 getOffset」的分配与耗时。</p>
 *
 * <p>仅使用 P14/P15 共同的公共 API，因此同一个 benchmark 类可以在不同版本的 jar 上跑。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Fork(1)
@State(Scope.Thread)
public class ShapeTransitionJmhBench {
	private static final int[]  IDS6  = new int[6];
	private static final int[]  IDS16 = new int[16];
	private static final byte   TYPE_DOUBLE = JSShape.TYPE_DOUBLE;

	static {
		for (int i = 0; i < 6; i++) IDS6[i] = SymbolTable.id("p6_" + i);
		for (int i = 0; i < 16; i++) IDS16[i] = SymbolTable.id("p16_" + i);
	}

	@Benchmark
	public int shape6_transitionSealLookup() {
		JSShape s = JSShape.createInitShapeForProto();
		for (int id : IDS6) s = s.addProperty(id, TYPE_DOUBLE);
		JSShape sealed = s.seal();
		return sealed.getOffset(IDS6[2]) + sealed.getOffset(IDS6[5]);
	}

	@Benchmark
	public int shape16_transitionSealLookup() {
		JSShape s = JSShape.createInitShapeForProto();
		for (int id : IDS16) s = s.addProperty(id, TYPE_DOUBLE);
		JSShape sealed = s.seal();
		return sealed.getOffset(IDS16[5]) + sealed.getOffset(IDS16[13]);
	}

	public static void main(String[] args) throws Exception {
		Options opt = new OptionsBuilder()
		 .include(ShapeTransitionJmhBench.class.getSimpleName())
		 .build();
		new Runner(opt).run();
	}
}
