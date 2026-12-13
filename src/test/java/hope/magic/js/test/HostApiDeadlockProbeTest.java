package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/** Host-API flavour: thread A `new JSObject()`, thread B `JSContext.currentFunctionPrototype()`. */
public class HostApiDeadlockProbeTest {

	@Test
	void hostApiFirstInitDeadlock() throws Exception {
		CyclicBarrier bar = new CyclicBarrier(2);
		boolean[] done = new boolean[2];
		Thread t1 = new Thread(() -> { try { bar.await(); new JSObject(); done[0] = true; } catch (Throwable t) { done[0] = true; } }, "new-JSObject");
		Thread t2 = new Thread(() -> { try { bar.await(); JSContext.currentFunctionPrototype(); done[1] = true; } catch (Throwable t) { done[1] = true; } }, "fn-proto");
		t1.setDaemon(true); t2.setDaemon(true);
		t1.start(); t2.start();
		t1.join(12000); t2.join(12000);
		System.out.println("[hostdeadlock] t1 alive=" + t1.isAlive() + " t2 alive=" + t2.isAlive() + " done=" + done[0] + "/" + done[1]);
		assertFalse(t1.isAlive() && t2.isAlive(), "host API first-init deadlock");
	}
}
