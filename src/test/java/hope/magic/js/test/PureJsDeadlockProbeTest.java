package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/** Pure JS two-thread first eval: thread A "[]" (LazyArray path), thread B "Function". */
public class PureJsDeadlockProbeTest {

	@Test
	void pureJsArrayVsFunctionFirstEval() throws Exception {
		CyclicBarrier bar = new CyclicBarrier(2);
		boolean[] done = new boolean[2];
		Thread t1 = new Thread(() -> { try { bar.await(); new JSContext().eval("[]"); done[0] = true; } catch (Throwable t) { done[0] = true; } }, "eval-array");
		Thread t2 = new Thread(() -> { try { bar.await(); new JSContext().eval("Function"); done[1] = true; } catch (Throwable t) { done[1] = true; } }, "eval-function");
		t1.setDaemon(true); t2.setDaemon(true);
		t1.start(); t2.start();
		t1.join(12000); t2.join(12000);
		System.out.println("[purejs] t1 alive=" + t1.isAlive() + " t2 alive=" + t2.isAlive() + " done=" + done[0] + "/" + done[1]);
		if (t1.isAlive() || t2.isAlive()) {
			for (Thread t : new Thread[]{t1, t2}) {
				java.lang.management.ThreadInfo ti = java.lang.management.ManagementFactory.getThreadMXBean().getThreadInfo(t.threadId(), 12);
				System.out.println("[purejs] " + t.getName() + " state=" + (ti == null ? "?" : ti.getThreadState()));
				if (ti != null) for (StackTraceElement e : ti.getStackTrace()) System.out.println("[purejs]   " + e);
			}
		}
		assertFalse(t1.isAlive() && t2.isAlive(), "pure JS two-thread first eval deadlock");
	}
}
