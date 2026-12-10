package hope.magic.js.cli;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 默认运行时（JVM）配置调优。
 *
 * <p>MagicJS 的对象分配/晋升特征用分代 ZGC 明显优于 G1 默认策略（见
 * docs/PERF_NODEJS_ROADMAP.md §P14：deltablue -20%、splay -11%、richards -4%）。
 * 为了让"开箱即用"的命令行（{@code java -jar magic-js.jar script.js}）自动获得该配置，
 * 入口类在启动时按机器物理内存给出建议堆大小并用分代 ZGC 重新拉起自身。</p>
 *
 * <p>用户的显式 GC / 堆参数（-XX:+UseG1GC、-Xmn... 等）优先，不做任何覆盖。</p>
 */
public final class RuntimeTuning {

	/** 内部标记：当前进程已经是调优后的 JVM，避免无限重启。 */
	public static final String TUNED_PROP = "magic.runtime.tuned";

	private RuntimeTuning() {
	}

	/**
	 * 若非调优 JVM，则用推荐配置重新拉起 {@code mainClass} 并返回子进程退出码；否则返回 -1。
	 *
	 * @param args      原样转发给子进程的参数
	 * @param mainClass 入口类（与当前进程相同的 main 类）
	 */
	public static int maybeRelaunch(String[] args, Class<?> mainClass) {
		if (System.getProperty(TUNED_PROP) != null) return -1;
		try {
			List<String> userJvmArgs = ManagementFactory.getRuntimeMXBean().getInputArguments();
			boolean userHeap  = false;
			boolean userXmx   = false;
			for (String a : userJvmArgs) {
				String lower = a.toLowerCase(Locale.ROOT);
				if (lower.contains("useg1gc") || lower.contains("useserialgc") || lower.contains("useparallelgc")
				 || lower.contains("useshenandoahgc") || lower.contains("usezgc") || lower.startsWith("-xmn")) {
					return -1;
				}
				if (lower.startsWith("-xms")) userHeap = true;
				if (lower.startsWith("-xmx")) userXmx = true;
			}

			long memBytes = -1;
			try {
				java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
				if (os instanceof com.sun.management.OperatingSystemMXBean sunOs) {
					memBytes = sunOs.getTotalMemorySize();
				}
			} catch (Throwable ignored) {
				// 拿不到物理内存就退回 JVM 默认堆
			}

			List<String> cmd = new ArrayList<>();
			cmd.add(java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString());
			cmd.add("-XX:+UnlockExperimentalVMOptions");
			cmd.add("-XX:+UseZGC");
			cmd.add("-XX:+ZGenerational");
			// 用户一旦显式指定了 -Xms/-Xmx 就完全不注入堆默认值（避免与用户设置冲突）
			if (memBytes > 0 && !userHeap && !userXmx) {
				long g   = memBytes / (1024L * 1024L * 1024L);
				long xms = Math.max(1L, Math.min(2L, g / 8));
				long xmx = Math.max(2L, Math.min(8L, g / 2));
				cmd.add("-Xms" + xms + "g");
				cmd.add("-Xmx" + xmx + "g");
			}
			cmd.add("-D" + TUNED_PROP + "=1");
			cmd.addAll(userJvmArgs);
			cmd.add("-cp");
			cmd.add(System.getProperty("java.class.path"));
			cmd.add(mainClass.getName());
			for (String a : args) cmd.add(a);
			Process child = new ProcessBuilder(cmd).inheritIO().start();
			return child.waitFor();
		} catch (Throwable t) {
			return -1;
		}
	}
}
