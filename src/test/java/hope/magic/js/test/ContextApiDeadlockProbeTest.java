package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/** Normal per-context API: thread A ctx.getObjectPrototype(), thread B ctx.getFunctionPrototype(). */
public class ContextApiDeadlockProbeTest {

	@Test
	void perContextGettersFirstInitDeadlock() throws Exception {
		CyclicBarrier bar = new CyclicBarrier(2);
		boolean[] done = new boolean[2];
		Thread t1 = new Thread(() -> { try { JSContext a = new JSContext(); bar.await(); a.getObjectPrototype(); done[0] = true; } catch (Throwable t) { done[0] = true; } }, "ctx-object-proto");
		Thread t2 = new Thread(() -> { try { JSContext b = new JSContext(); bar.await(); b.getFunctionPrototype(); done[1] = true; } catch (Throwable t) { done[1] = true; } }, "ctx-function-proto");
		t1.setDaemon(true); t2.setDaemon(true);
		t1.start(); t2.start();
		t1.join(12000); t2.join(12000);
		System.out.println("[ctxdeadlock] t1 alive=" + t1.isAlive() + " t2 alive=" + t2.isAlive() + " done=" + done[0] + "/" + done[1]);
		assertFalse(t1.isAlive() && t2.isAlive(), "per-context getter first-init deadlock");
	}
}
