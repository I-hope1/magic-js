package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mechanism A: two threads race the FIRST realm initialisation of the SAME JSContext.
 * Realm fields are plain (non-volatile) check-then-set; the guard only prevents overwrite.
 */
public class SameContextRaceProbeTest {

	@Test
	void sameContextFirstInitRace() throws Exception {
		AtomicInteger protoMismatch = new AtomicInteger();
		AtomicInteger ctorMismatch = new AtomicInteger();
		AtomicInteger missingCtor = new AtomicInteger();
		AtomicInteger exceptions = new AtomicInteger();
		String[] sample = new String[3];

		for (int i = 0; i < 500; i++) {
			JSContext cx = new JSContext();
			CyclicBarrier bar = new CyclicBarrier(2);
			JSObject[] out = new JSObject[2];
			Throwable[] err = new Throwable[2];
			Thread t0 = new Thread(() -> {
				try { bar.await(); out[0] = cx.getObjectPrototype(); } catch (Throwable t) { err[0] = t; }
			});
			Thread t1 = new Thread(() -> {
				try { bar.await(); out[1] = cx.getObjectPrototype(); } catch (Throwable t) { err[1] = t; }
			});
			t0.start(); t1.start(); t0.join(); t1.join();
			if (err[0] != null || err[1] != null) {
				exceptions.incrementAndGet();
				if (sample[0] == null) sample[0] = "iter=" + i + " " + err[0] + "/" + err[1];
				continue;
			}
			if (out[0] != out[1]) {
				protoMismatch.incrementAndGet();
				if (sample[1] == null) sample[1] = "iter=" + i + " two Object.prototype instances";
			}
			Object c0 = out[0] == null ? null : out[0].get("constructor");
			Object c1 = out[1] == null ? null : out[1].get("constructor");
			if (c0 == null || c0 == hope.magic.js.runtime.JSUndefined.INSTANCE
			 || c1 == null || c1 == hope.magic.js.runtime.JSUndefined.INSTANCE) {
				missingCtor.incrementAndGet();
				if (sample[2] == null) sample[2] = "iter=" + i + " Object.prototype.constructor missing (c0=" + c0 + ", c1=" + c1 + ")";
			} else if (c0 != c1) {
				ctorMismatch.incrementAndGet();
			}
		}
		System.out.println("[race] protoMismatch=" + protoMismatch.get()
		 + " ctorMismatch=" + ctorMismatch.get()
		 + " missingCtor=" + missingCtor.get()
		 + " exceptions=" + exceptions.get());
		System.out.println("[race] samples: " + sample[0] + " | " + sample[1] + " | " + sample[2]);
		assertEquals(0, protoMismatch.get(), "same realm must expose ONE Object.prototype: " + sample[1]);
		assertEquals(0, missingCtor.get(), "realm Object.prototype must own constructor: " + sample[2]);
	}
}
