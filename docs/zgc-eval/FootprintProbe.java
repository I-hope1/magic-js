import hope.magic.js.runtime.JSObject;
import hope.magic.runtime.Magic;

/**
 * 用"堆占用差值"粗略测量单个 JSObject 的实际内存占用。
 * 用法: java -Xms1g -Xmx1g -cp build/libs/magic-js-1.0.0-all.jar FootprintProbe.java 400000
 * 对比 -XX:+UseG1GC（压缩 oop）与 -XX:+UseZGC（无压缩 oop）的每对象字节数。
 */
public class FootprintProbe {

	public static void main(String[] args) throws Exception {
		int n = args.length > 0 ? Integer.parseInt(args[0]) : 400000;

		// 触发 JSObject 静态初始化（Magic 安装、Unsafe 偏移解析），不计入测量
		Object warm = new JSObject();
		if (warm == null) throw new AssertionError();

		int refScale = Magic.unsafe.arrayIndexScale(Object[].class);
		System.out.println("refArrayScale=" + refScale);

		Runtime rt = Runtime.getRuntime();
		long before = used(rt);

		Object[] keep = new Object[n];
		for (int i = 0; i < n; i++) keep[i] = new JSObject();

		long after = used(rt);
		long delta = after - before;
		// 引用数组自身开销：n * scale + 数组头(16) + 对齐余量(8)
		long refArray = (long) n * refScale + 24;
		double perObj = (delta - refArray) / (double) n;

		System.out.printf("n=%d delta=%d refArray~=%d perObject=%.2f bytes%n",
				n, delta, refArray, perObj);
		System.out.println("keep.size=" + keep.length);
	}

	static long used(Runtime rt) throws Exception {
		for (int i = 0; i < 3; i++) {
			System.gc();
			Thread.sleep(200);
		}
		return rt.totalMemory() - rt.freeMemory();
	}
}
