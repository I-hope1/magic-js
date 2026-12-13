package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;

import java.util.concurrent.CyclicBarrier;

/**
 * Child JVM entry for class-initialisation deadlock / cycle regression checks.
 *
 * <p>JVM 级 class-init 每进程只发生一次，因此死锁/环检测必须在全新 JVM 中做，
 * 由 {@link LazyInitOrderRegressionTest} 通过 ProcessBuilder 拉起。
 *
 * <p>退出码：0=PASS，2=线程异常，3=死锁，4=发现 LazyObject → LazyFunction 初始化环。
 */
public final class LazyInitDeadlockChild {

	private LazyInitDeadlockChild() { }

	public static void main(String[] args) throws Exception {
		String variant = args.length > 0 ? args[0] : "context";
		if ("edge".equals(variant)) {
			checkNoInitCycle();
			return;
		}
		CyclicBarrier bar = new CyclicBarrier(2);
		Throwable[] err = new Throwable[2];
		boolean[] done = new boolean[2];
		Runnable r0;
		Runnable r1;
		switch (variant) {
			case "host" -> {
				r0 = () -> { try { bar.await(); new JSObject(); done[0] = true; } catch (Throwable t) { err[0] = t; done[0] = true; } };
				r1 = () -> { try { bar.await(); JSContext.currentFunctionPrototype(); done[1] = true; } catch (Throwable t) { err[1] = t; done[1] = true; } };
			}
			case "array" -> {
				r0 = () -> { try { bar.await(); new JSContext().getArrayPrototypeInstance(); done[0] = true; } catch (Throwable t) { err[0] = t; done[0] = true; } };
				r1 = () -> { try { bar.await(); new JSContext().getFunctionPrototype(); done[1] = true; } catch (Throwable t) { err[1] = t; done[1] = true; } };
			}
			case "static" -> {
				r0 = () -> { try { bar.await(); JSContext.currentObjectPrototype(); done[0] = true; } catch (Throwable t) { err[0] = t; done[0] = true; } };
				r1 = () -> { try { bar.await(); JSContext.currentFunctionPrototype(); done[1] = true; } catch (Throwable t) { err[1] = t; done[1] = true; } };
			}
			default -> {
				r0 = () -> { try { bar.await(); new JSContext().getObjectPrototype(); done[0] = true; } catch (Throwable t) { err[0] = t; done[0] = true; } };
				r1 = () -> { try { bar.await(); new JSContext().getFunctionPrototype(); done[1] = true; } catch (Throwable t) { err[1] = t; done[1] = true; } };
			}
		}
		Thread t0 = new Thread(r0, "lazy-init-0");
		Thread t1 = new Thread(r1, "lazy-init-1");
		t0.setDaemon(true);
		t1.setDaemon(true);
		t0.start();
		t1.start();
		t0.join(15_000);
		t1.join(15_000);
		if (t0.isAlive() && t1.isAlive()) {
			System.out.println("DEADLOCK variant=" + variant);
			System.exit(3);
		}
		if (err[0] != null || err[1] != null) {
			System.out.println("EXCEPTION variant=" + variant + " : " + err[0] + " / " + err[1]);
			System.exit(2);
		}
		if (!done[0] || !done[1]) {
			System.out.println("INCOMPLETE variant=" + variant);
			System.exit(2);
		}
		System.out.println("PASS variant=" + variant);
		System.exit(0);
	}

	/**
	 * 结构性回归检查：LazyObject.&lt;clinit&gt; 不得反向触发 LazyFunction.&lt;clinit&gt;，
	 * 否则与 LazyFunction.&lt;clinit&gt; → currentObjectPrototype() → LazyObject.&lt;clinit&gt;
	 * 构成环状 class-init 依赖（双线程首次初始化会互等死锁）。
	 */
	private static void checkNoInitCycle() throws Exception {
		jdk.internal.misc.Unsafe unsafe = jdk.internal.misc.Unsafe.getUnsafe();
		ClassLoader cl = LazyInitDeadlockChild.class.getClassLoader();
		Class<?> lazyObject = Class.forName("hope.magic.js.runtime.JSContext$LazyObject", false, cl);
		Class<?> lazyFunction = Class.forName("hope.magic.js.runtime.JSContext$LazyFunction", false, cl);
		if (!unsafe.shouldBeInitialized(lazyFunction)) {
			System.out.println("PRECONDITION-FAIL LazyFunction already initialised");
			System.exit(4);
		}
		Class.forName(lazyObject.getName(), true, cl);
		boolean functionInitialised = !unsafe.shouldBeInitialized(lazyFunction);
		if (functionInitialised) {
			System.out.println("CLINIT-CYCLE LazyObject.<clinit> initialised LazyFunction");
			System.exit(4);
		}
		// 反向边是允许的（LazyFunction → LazyObject），但 LazyObject 必须先完成。
		System.out.println("PASS variant=edge");
		System.exit(0);
	}
}
