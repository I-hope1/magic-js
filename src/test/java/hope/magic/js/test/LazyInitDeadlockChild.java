package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import hope.magic.js.runtime.JSUndefined;

import java.util.Set;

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
		if (variant.startsWith("capture:")) {
			checkCapture(variant.substring("capture:".length()));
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
	 * 静态默认 realm-neutral 回归：在全新 JVM 中用给定的"首个 eval 表达式"触发懒加载，然后检查
	 * LazyObject/LazyFunction/LazyArray/LazySymbol/LazyDate/LazyPromise/LazyErrors/JSJSON/JSRegExp
	 * 的 JVM 级静态默认没有被首个 realm 捕获（内置方法 realm 必须为 null，原型链必须是中性默认链，
	 * 且不携带首个 realm 写入的哨兵属性）。
	 *
	 * <p>覆盖的已知捕获入口：Array.from/Array.of/Reflect.construct/spread new/new 慢路径 →
	 * JSJavaInterop.isBuiltinSymbolCtor/isBuiltinDateCtor；正则字面量 → JSCompiler 生成 new JSRegExp。
	 */
	private static void checkCapture(String expr) throws Exception {
		JSContext cx = new JSContext();
		cx.eval("Object.prototype.__onlyA__ = 1; Function.prototype.__fnOnlyA__ = 1;");
		cx.eval(expr);

		StringBuilder problems = new StringBuilder();
		JSObject objProto = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyObject", "OBJECT_PROTOTYPE");
		JSObject fnProto = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyFunction", "FUNCTION_PROTOTYPE");
		JSObject array = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyArray", "ARRAY");
		JSObject arrayProto = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyArray", "ARRAY_PROTOTYPE");
		JSObject symbolProto = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazySymbol", "SYMBOL_PROTOTYPE");
		JSObject symbol = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazySymbol", "SYMBOL");
		JSObject dateProto = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyDate", "DATE_PROTOTYPE");
		JSObject date = (JSObject) staticField("hope.magic.js.runtime.JSContext$LazyDate", "DATE");
		JSObject regexpProto = (JSObject) staticField("hope.magic.js.runtime.JSRegExp", "REGEXP_PROTOTYPE");
		JSObject json = (JSObject) staticField("hope.magic.js.runtime.JSJSON", "JSON");

		if (fnProto.getPrototype() != objProto) problems.append("FUNCTION_PROTOTYPE.proto!=neutral OBJECT_PROTOTYPE; ");
		if (array.getPrototype() != fnProto) problems.append("ARRAY.proto!=neutral FUNCTION_PROTOTYPE; ");
		if (arrayProto.getPrototype() != objProto) problems.append("ARRAY_PROTOTYPE.proto!=neutral OBJECT_PROTOTYPE; ");
		if (symbolProto.getPrototype() != objProto) problems.append("SYMBOL_PROTOTYPE.proto!=neutral OBJECT_PROTOTYPE; ");
		if (dateProto.getPrototype() != objProto) problems.append("DATE_PROTOTYPE.proto!=neutral OBJECT_PROTOTYPE; ");
		if (symbol.getPrototype() != fnProto) problems.append("SYMBOL.proto!=neutral FUNCTION_PROTOTYPE; ");
		if (date.getPrototype() != fnProto) problems.append("DATE.proto!=neutral FUNCTION_PROTOTYPE; ");

		checkNeutral("OBJECT_PROTOTYPE", objProto, problems);
		checkNeutral("FUNCTION_PROTOTYPE", fnProto, problems);
		checkNeutral("ARRAY_PROTOTYPE", arrayProto, problems);
		checkNeutral("SYMBOL_PROTOTYPE", symbolProto, problems);
		checkNeutral("DATE_PROTOTYPE", dateProto, problems);
		checkNeutral("REGEXP_PROTOTYPE", regexpProto, problems);
		checkNeutral("JSON", json, problems);

		if (problems.length() > 0) {
			System.out.println("CAPTURE variant=" + expr + " problems=" + problems);
			System.exit(5);
		}
		System.out.println("PASS variant=capture:" + expr);
		System.exit(0);
	}

	private static void checkNeutral(String label, JSObject obj, StringBuilder problems) {
		Set<String> keys;
		try {
			keys = obj.getOwnPropertyNames();
		} catch (Throwable t) {
			problems.append(label).append(".keys:").append(t).append("; ");
			return;
		}
		for (String key : keys) {
			Object v;
			try {
				v = obj.get(key);
			} catch (Throwable t) {
				continue;
			}
			if (v instanceof JSContext.JSBuiltinMethod m && m.realm != null) {
				problems.append(label).append('.').append(key).append(".realm!=null; ");
			}
			if (v instanceof JSObject jo) {
				if (jo.get("__onlyA__") != JSUndefined.INSTANCE) problems.append(label).append('.').append(key).append(" sees __onlyA__; ");
				if (jo.get("__fnOnlyA__") != JSUndefined.INSTANCE) problems.append(label).append('.').append(key).append(" sees __fnOnlyA__; ");
			}
		}
		if (obj.get("__onlyA__") != JSUndefined.INSTANCE) problems.append(label).append(" sees __onlyA__; ");
		if (obj.get("__fnOnlyA__") != JSUndefined.INSTANCE) problems.append(label).append(" sees __fnOnlyA__; ");
	}

	private static Object staticField(String className, String fieldName) throws Exception {
		Class<?> c = Class.forName(className, true, LazyInitDeadlockChild.class.getClassLoader());
		java.lang.reflect.Field f = c.getDeclaredField(fieldName);
		f.setAccessible(true);
		return f.get(null);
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
