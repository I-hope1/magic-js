package hope.magic.example;

import hope.magic.js.runtime.JSObject;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.options.Options;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.util.concurrent.TimeUnit;

/**
 * prim 槽位读写的 C2 逃逸分析（EA）探针。
 *
 * <p>局部 {@link JSObject} 不逃逸时，如果 prim 银行为 {@code long} 字段却用 {@code Unsafe.getDouble/putDouble}
 * 访问（类型不匹配），C2 会放弃标量替换 → 对象被迫上堆（实测 48 B/op）；改成
 * {@code getLong/putLong + longBitsToDouble} 后应回到 ≈0 B/op。</p>
 *
 * <p>配合 {@code -prof gc} 观察 gc.alloc.rate.norm：{@code ≈0} 表示标量替换成功。</p>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Measurement(iterations = 5, time = 300, timeUnit = TimeUnit.MILLISECONDS)
@Fork(2)
@State(Scope.Thread)
public class PrimEaJmhBench {
	private double sink;

	/** 局部对象 + 常量槽位：应被 C2 完全标量替换（0 B/op）。 */
	@Benchmark
	public double localObjectPrimEa() {
		JSObject o = new JSObject();
		o.setDoubleSlot(0, 1.5);
		o.setDoubleSlot(2, 2.5);
		return o.getDoubleSlot(0) + o.getDoubleSlot(2);
	}

	/** 已逃逸对象热读写（对照组，EA 不适用，两个方向都应有分配）。 */
	@Benchmark
	public double escapedObjectPrim() {
		JSObject o = this.escaped;
		o.setDoubleSlot(1, 3.5);
		return o.getDoubleSlot(1) + o.getDoubleSlot(3);
	}

	private JSObject escaped = new JSObject();

	public static void main(String[] args) throws Exception {
		Options opt = new OptionsBuilder().include(PrimEaJmhBench.class.getSimpleName()).build();
		new Runner(opt).run();
	}
}
