package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** Supported contract: two threads, each its OWN JSContext, racing first initialisation. */
public class SeparateContextRaceProbeTest {

	private static String probe(JSContext cx) {
		return String.valueOf(cx.eval("""
			var o={}; var r=[];
			r.push(o.constructor===Object); r.push([].constructor===Array);
			r.push(Object.getPrototypeOf(Function.prototype)===Object.prototype);
			r.push(Object.getPrototypeOf(Object)===Function.prototype);
			r.push(Object.getPrototypeOf(Array.prototype)===Object.prototype);
			r.join('|');
			"""));
	}

	@Test
	void separateContextsFirstInitRace() throws Exception {
		AtomicInteger bad = new AtomicInteger();
		String[] sample = new String[1];
		for (int i = 0; i < 200; i++) {
			CyclicBarrier bar = new CyclicBarrier(2);
			JSContext a = new JSContext(), b = new JSContext();
			String[] res = new String[2];
			Throwable[] err = new Throwable[2];
			Thread t0 = new Thread(() -> { try { bar.await(); res[0] = probe(a); } catch (Throwable t) { err[0]=t; } });
			Thread t1 = new Thread(() -> { try { bar.await(); res[1] = probe(b); } catch (Throwable t) { err[1]=t; } });
			t0.start(); t1.start(); t0.join(); t1.join();
			String expected = "true|true|true|true|true";
			if (err[0] != null || err[1] != null || !expected.equals(res[0]) || !expected.equals(res[1])) {
				bad.incrementAndGet();
				if (sample[0] == null) sample[0] = "iter=" + i + " a=" + res[0] + " b=" + res[1] + " err=" + err[0] + "/" + err[1];
			}
		}
		System.out.println("[race2] bad=" + bad.get() + " sample=" + sample[0]);
		assertEquals(0, bad.get(), "separate-context concurrent first init must keep realm invariants: " + sample[0]);
	}
}
