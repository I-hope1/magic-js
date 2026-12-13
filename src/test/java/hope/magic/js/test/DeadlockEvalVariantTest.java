package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/** Two threads, each its own JSContext, first eval racing object-literal vs Function.prototype. */
public class DeadlockEvalVariantTest {

	@Test
	void twoThreadsEvalObjectVsFunction() throws Exception {
		CyclicBarrier bar = new CyclicBarrier(2);
		boolean[] done = new boolean[2];
		Throwable[] err = new Throwable[2];
		Thread t1 = new Thread(() -> {
			try { bar.await(); new JSContext().eval("({})"); done[0] = true; }
			catch (Throwable t) { err[0] = t; done[0] = true; }
		}, "eval-object");
		Thread t2 = new Thread(() -> {
			try { bar.await(); new JSContext().eval("Function.prototype"); done[1] = true; }
			catch (Throwable t) { err[1] = t; done[1] = true; }
		}, "eval-function");
		t1.setDaemon(true); t2.setDaemon(true);
		t1.start(); t2.start();
		t1.join(15000); t2.join(15000);
		System.out.println("[deadlock2] t1 alive=" + t1.isAlive() + " t2 alive=" + t2.isAlive()
		 + " done=" + done[0] + "/" + done[1] + " err=" + err[0] + "/" + err[1]);
		if (t1.isAlive() || t2.isAlive()) {
			for (Thread t : new Thread[]{t1, t2}) {
				java.lang.management.ThreadInfo ti = java.lang.management.ManagementFactory.getThreadMXBean().getThreadInfo(t.threadId(), 12);
				System.out.println("[deadlock2] " + t.getName() + " state=" + (ti == null ? "?" : ti.getThreadState()));
				if (ti != null) for (StackTraceElement e : ti.getStackTrace()) System.out.println("[deadlock2]   " + e);
			}
		}
		assertFalse(t1.isAlive() && t2.isAlive(), "two-thread first-eval deadlock");
	}
}
