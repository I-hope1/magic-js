package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mechanism A': two threads race FIRST class initialisation of LazyObject vs LazyFunction.
 * At HEAD, LazyObject.<clinit> pulls LazyFunction (via JSObjectConstructor.getPrototype),
 * and LazyFunction.<clinit> pulls LazyObject (via currentObjectPrototype) => circular clinit.
 * JVM does not detect circular class-init deadlocks.
 */
public class ClinitDeadlockProbeTest {

	private static void dump(String name, Thread t) {
		try {
			java.lang.management.ThreadInfo ti = java.lang.management.ManagementFactory.getThreadMXBean()
			 .getThreadInfo(t.threadId(), 20);
			System.out.println("[deadlock] " + name + " state=" + (ti == null ? "?" : ti.getThreadState()) + " stack:");
			if (ti != null) for (StackTraceElement e : ti.getStackTrace()) System.out.println("[deadlock]   " + e);
		} catch (Throwable e) { System.out.println("[deadlock] dump failed: " + e); }
	}

	@Test
	void twoThreadsFirstInitObjectVsFunctionDeadlock() throws Exception {
		CyclicBarrier bar = new CyclicBarrier(2);
		Throwable[] err = new Throwable[2];
		boolean[] done = new boolean[2];

		Thread t1 = new Thread(() -> {
			try { bar.await(); JSContext.currentObjectPrototype(); done[0] = true; }
			catch (Throwable t) { err[0] = t; done[0] = true; }
		}, "first-obj-proto");
		Thread t2 = new Thread(() -> {
			try { bar.await(); JSContext.currentFunctionPrototype(); done[1] = true; }
			catch (Throwable t) { err[1] = t; done[1] = true; }
		}, "first-fn-proto");
		t1.setDaemon(true); t2.setDaemon(true);
		t1.start(); t2.start();
		t1.join(15000); t2.join(15000);
		System.out.println("[deadlock] t1 alive=" + t1.isAlive() + " t2 alive=" + t2.isAlive()
		 + " done=" + done[0] + "/" + done[1] + " err=" + err[0] + "/" + err[1]);
		dump("t1", t1); dump("t2", t2);
		assertFalse(t1.isAlive() && t2.isAlive(),
		 "CIRCULAR CLINIT DEADLOCK: both threads blocked (LazyObject <-> LazyFunction)");
	}
}
