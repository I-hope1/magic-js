package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import hope.magic.js.runtime.JSUndefined;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression suite for the lazy realm-builtin initialisation order.
 *
 * <p>覆盖四类曾被 a3bd553 及其后续补丁遗漏/破坏的机制：
 * <ol>
 *   <li>并发首次初始化死锁（LazyObject ↔ LazyFunction 环状 clinit 依赖）；</li>
 *   <li>JVM 级静态默认被首个活动 realm 捕获（含 Object.is 的 [[Prototype]]）；</li>
 *   <li>同一 JSContext 两线程首次初始化的 check-then-set 竞态；</li>
 *   <li>跨 realm 共享实例（arguments[Symbol.iterator]）。</li>
 * </ol>
 */
public class LazyInitOrderRegressionTest {

	// ---------- 1. class-init deadlock / cycle（全新 JVM 子进程） ----------

	@Test
	void noCircularClinitBetweenLazyObjectAndLazyFunction() throws Exception {
		runChild("edge");
	}

	@Test
	void staticDefaultsStayNeutralForEveryReachableFirstEval() throws Exception {
		// 修复前这些"首个 eval"会把 LazySymbol/LazyDate/JSRegExp 的 JVM 级静态默认捕获到该 realm。
		for (String expr : List.of(
			"Array.from([1])",
			"Array.of(1,2)",
			"Reflect.construct(function(){},[])",
			"/x/",
			"Symbol('x')",
			"new Date()",
			"Promise.resolve(1)",
			"JSON",
			"({})",
			"[]",
			"(function(){})",
			"new Error('x')")) {
			runChild("capture:" + expr);
		}
	}

	@Test
	void twoThreadsFirstInitDoNotDeadlock() throws Exception {
		for (String variant : new String[]{ "context", "host", "array", "static" }) {
			runChild(variant);
		}
	}

	private static void runChild(String variant) throws Exception {
		String javaHome = System.getProperty("java.home");
		String cp = System.getProperty("java.class.path");
		List<String> cmd = new ArrayList<>();
		cmd.add(javaHome + File.separator + "bin" + File.separator + "java");
		cmd.add("--add-exports=java.base/jdk.internal.misc=ALL-UNNAMED");
		cmd.add("--add-exports=java.base/jdk.internal.reflect=ALL-UNNAMED");
		cmd.add("-cp");
		cmd.add(cp);
		cmd.add(LazyInitDeadlockChild.class.getName());
		cmd.add(variant);
		ProcessBuilder pb = new ProcessBuilder(cmd);
		pb.redirectErrorStream(true);
		Process proc = pb.start();
		StringBuilder out = new StringBuilder();
		Thread reader = new Thread(() -> {
			try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
				String line;
				while ((line = br.readLine()) != null) out.append(line).append('\n');
			} catch (Exception ignored) { }
		});
		reader.setDaemon(true);
		reader.start();
		boolean finished = proc.waitFor(25, TimeUnit.SECONDS);
		if (!finished) {
			proc.destroyForcibly();
			fail("lazy-init child JVM hung (likely class-init deadlock), variant=" + variant + ", output=" + out);
		}
		assertEquals(0, proc.exitValue(),
			"lazy-init child JVM failed, variant=" + variant + ", output=" + out);
	}

	// ---------- 2. 静态默认必须 realm-neutral ----------

	@Test
	void jvmWideStaticDefaultsMustNotCaptureFirstRealm() throws Exception {
		JSContext ctxA = new JSContext();
		// 让 A 先成为“首个活动 realm”，并覆盖多个懒加载类。
		ctxA.eval("""
			Object.prototype.__onlyA__ = 1;
			var a = [1]; a.push(2);
			var f = Function; var p = Promise.resolve(1); var d = new Date(); var s = Symbol('x');
			var e = new Error('x'); var j = JSON; var m = Math; var r = /x/; var rf = Reflect;
			Array.from([1]); Array.of(1, 2); Reflect.construct(function(){}, []);
			""");
		Object aObjProto = ctxA.eval("Object.prototype");
		Object aFnProto = ctxA.eval("Function.prototype");

		Class<?> lazyObject = Class.forName("hope.magic.js.runtime.JSContext$LazyObject");
		Class<?> lazyFunction = Class.forName("hope.magic.js.runtime.JSContext$LazyFunction");
		Class<?> lazyArray = Class.forName("hope.magic.js.runtime.JSContext$LazyArray");
		Object staticObjProto = staticField(lazyObject, "OBJECT_PROTOTYPE");
		Object staticFnProto = staticField(lazyFunction, "FUNCTION_PROTOTYPE");
		Object staticArray = staticField(lazyArray, "ARRAY");

		JSObject fnProto = (JSObject) staticFnProto;
		assertNotSame(aObjProto, staticObjProto, "static default OBJECT_PROTOTYPE must not be realm A's prototype");
		assertNotSame(aFnProto, fnProto, "static default FUNCTION_PROTOTYPE must not be realm A's prototype");
		assertSame(staticObjProto, fnProto.getPrototype(),
			"static default Function.prototype must keep the neutral default Object.prototype");
		assertSame(staticFnProto, ((JSObject) staticArray).getPrototype(),
			"static default Array must keep the neutral default Function.prototype");

		// 复审 B1/B2 覆盖：LazySymbol / LazyDate / JSRegExp 的静态默认同样必须 realm-neutral。
		Class<?> lazySymbol = Class.forName("hope.magic.js.runtime.JSContext$LazySymbol");
		Class<?> lazyDate = Class.forName("hope.magic.js.runtime.JSContext$LazyDate");
		Class<?> jsRegExp = Class.forName("hope.magic.js.runtime.JSRegExp");
		JSObject symbolProto = (JSObject) staticField(lazySymbol, "SYMBOL_PROTOTYPE");
		JSObject dateProto = (JSObject) staticField(lazyDate, "DATE_PROTOTYPE");
		JSObject regexpProto = (JSObject) staticField(jsRegExp, "REGEXP_PROTOTYPE");
		assertSame(staticObjProto, symbolProto.getPrototype(), "static default Symbol.prototype must keep the neutral Object.prototype");
		assertSame(staticObjProto, dateProto.getPrototype(), "static default Date.prototype must keep the neutral Object.prototype");
		assertNull(assertBuiltinMethod(symbolProto, "toString").realm, "static default Symbol.prototype.toString must not belong to a realm");
		assertNull(assertBuiltinMethod(dateProto, "getTime").realm, "static default Date.prototype.getTime must not belong to a realm");
		assertNull(assertBuiltinMethod(regexpProto, "test").realm, "static default RegExp.prototype.test must not belong to a realm");
		assertSame(JSUndefined.INSTANCE, symbolProto.get("__onlyA__"), "static default Symbol.prototype must not see realm A writes");
		assertSame(JSUndefined.INSTANCE, dateProto.get("__onlyA__"), "static default Date.prototype must not see realm A writes");
		assertSame(JSUndefined.INSTANCE, regexpProto.get("__onlyA__"), "static default RegExp.prototype must not see realm A writes");

		// 静态默认上的内置方法也不得绑定 realm A。
		Object hasOwnProperty = ((JSObject) staticObjProto).get("hasOwnProperty");
		if (hasOwnProperty instanceof JSContext.JSBuiltinMethod m) {
			assertNull(m.realm, "static default builtin method realm must stay null");
		}

		// A 自己的 realm 仍必须正确。
		assertEquals("true", ctxA.eval("Object.getPrototypeOf(Function.prototype) === Object.prototype").toString());
		assertEquals(Boolean.TRUE, ctxA.eval("({}).constructor === Object"));
	}

	// ---------- 3. Object.is 的 [[Prototype]] ----------

	@Test
	void objectIsHasFunctionPrototype() {
		JSContext cx = new JSContext();
		assertEquals("true", cx.eval("Object.getPrototypeOf(Object.is) === Function.prototype").toString());
		assertEquals("true", cx.eval("Object.is instanceof Function").toString());
		assertEquals("function", cx.eval("typeof Object.is.call").toString());
		assertEquals("function", cx.eval("typeof Object.is.apply").toString());
		assertEquals("function", cx.eval("typeof Object.is.bind").toString());
		assertEquals(Boolean.TRUE, cx.eval("Object.is.call(null, 1, 1)"));

		// 跨 realm 观察 Object.is 时，[[Prototype]] 必须仍解析到其所属 realm 的 Function.prototype。
		JSContext a = new JSContext();
		JSContext b = new JSContext();
		Object isA = a.eval("Object.is");
		Object aFnProto = a.eval("Function.prototype");
		b.set("isA", isA);
		Object protoInB = b.eval("Object.getPrototypeOf(isA)");
		assertSame(aFnProto, protoInB, "cross-realm getPrototypeOf(Object.is) must resolve to the owning realm's Function.prototype");
	}

	// ---------- 4. arguments[Symbol.iterator] 必须 per-realm ----------

	@Test
	void argumentsIteratorIsPerRealmAndNotShared() {
		JSContext a = new JSContext();
		Object iterA = a.eval("(function(){ return arguments[Symbol.iterator]; })(1)");

		JSContext b = new JSContext();
		b.set("iterA", iterA);
		Object iterB = b.eval("(function(){ return arguments[Symbol.iterator]; })(1)");
		assertNotSame(iterA, iterB, "arguments[Symbol.iterator] must be a per-realm instance");
		assertEquals("true", b.eval("Object.getPrototypeOf((function(){return arguments[Symbol.iterator];})(1)) === Function.prototype").toString(),
			"realm B's arguments iterator must resolve to realm B's Function.prototype");

		// A 上的改动不得透过 B 新建的 arguments 看到。
		a.eval("(function(){ return arguments[Symbol.iterator]; })(1).__leak__ = 'fromA';");
		assertEquals("undefined",
			b.eval("(function(){ return arguments[Symbol.iterator]; })(1).__leak__").toString());
		// A 自己的实例仍可正常解析到 A 的 Function.prototype。
		assertEquals("true", a.eval("Object.getPrototypeOf((function(){return arguments[Symbol.iterator];})(1)) === Function.prototype").toString());
	}

	// ---------- 5. 同一 JSContext 两线程首次初始化竞态 ----------

	@Test
	void sameContextFirstInitIsSerialized() throws Exception {
		List<Function<JSContext, Object>> getters = List.of(
			JSContext::getObjectPrototype, JSContext::getObjectCtor,
			JSContext::getFunctionPrototype,
			JSContext::getArrayPrototypeInstance, JSContext::getArrayCtor,
			JSContext::getPromisePrototype, JSContext::getPromiseCtor,
			JSContext::getDatePrototype, JSContext::getDateCtor,
			JSContext::getStringPrototype, JSContext::getStringCtor,
			JSContext::getNumberPrototype, JSContext::getNumberCtor,
			JSContext::getBooleanPrototype, JSContext::getBooleanCtor,
			JSContext::getSymbolPrototype, JSContext::getSymbolCtor,
			JSContext::getRegExpPrototype, JSContext::getRegExpCtor,
			JSContext::getErrorCtor, JSContext::getTypeErrorCtor,
			JSContext::getMathObj, JSContext::getJsonObj, JSContext::getConsoleObj,
			JSContext::getArrayValuesFn
		);
		for (Function<JSContext, Object> getter : getters) {
			// 每个 round 用全新 JSContext，且只并发调用该 getter：确保异构建入口（尤其是 getObjectCtor）
			// 的首次初始化竞态真实发生，不被同 ctx 里其它 getter 的顺序初始化掩盖。
			for (int i = 0; i < 80; i++) {
				JSContext cx = new JSContext();
				CyclicBarrier bar = new CyclicBarrier(2);
				Object[] out = new Object[2];
				Throwable[] err = new Throwable[2];
				Thread t0 = new Thread(() -> { try { bar.await(); out[0] = getter.apply(cx); } catch (Throwable t) { err[0] = t; } });
				Thread t1 = new Thread(() -> { try { bar.await(); out[1] = getter.apply(cx); } catch (Throwable t) { err[1] = t; } });
				t0.start();
				t1.start();
				t0.join();
				t1.join();
				assertNull(err[0], "iteration " + i + ": " + err[0]);
				assertNull(err[1], "iteration " + i + ": " + err[1]);
				assertSame(out[0], out[1], "same realm must expose exactly one instance: " + getter);
			}
		}
		// Object.prototype.constructor 身份在首次初始化后必须自洽
		JSContext cx = new JSContext();
		Object proto = cx.getObjectPrototype();
		Object ctor = ((JSObject) proto).get("constructor");
		assertNotNull(ctor, "Object.prototype.constructor missing");
		assertNotSame(hope.magic.js.runtime.JSUndefined.INSTANCE, ctor, "Object.prototype.constructor undefined");
		assertSame(cx.eval("Object"), ctor, "Object.prototype.constructor must be the realm Object constructor");
	}

	// ---------- 5d. ctor getter 并发首次初始化不得暴露孤儿实例（pre-fix 必失败） ----------

	@Test
	void ctorGettersNeverExposeOrphanInstances() throws Exception {
		// 两个线程并发调用同一个 ctor getter：修复前 prototype getter 会先发布 ctor#1，ctor getter 再创建
		// ctor#2 覆盖，快路径可读到孤儿（Object 约 6%/轮，Array/Promise 约 0.05~0.1%/轮，故轮数不同）。
		raceSameCtorGetter(JSContext::getObjectCtor, 2000);
		raceSameCtorGetter(JSContext::getArrayCtor, 10000);
		raceSameCtorGetter(JSContext::getPromiseCtor, 10000);
	}

	private void raceSameCtorGetter(Function<JSContext, Object> getter, int rounds) throws Exception {
		for (int i = 0; i < rounds; i++) {
			JSContext cx = new JSContext();
			CyclicBarrier bar = new CyclicBarrier(2);
			Object[] out = new Object[2];
			Throwable[] err = new Throwable[2];
			Thread t0 = new Thread(() -> { try { bar.await(); out[0] = getter.apply(cx); } catch (Throwable t) { err[0] = t; } });
			Thread t1 = new Thread(() -> { try { bar.await(); out[1] = getter.apply(cx); } catch (Throwable t) { err[1] = t; } });
			t0.start();
			t1.start();
			t0.join();
			t1.join();
			assertNull(err[0], getter + " iteration " + i + ": " + err[0]);
			assertNull(err[1], getter + " iteration " + i + ": " + err[1]);
			assertSame(out[0], out[1], "same realm must expose exactly one constructor instance for " + getter + " (iteration " + i + ")");
		}
	}

	// ---------- 5c. host API 先解析 global ctor 时原型链接一致性 ----------

	@Test
	void hostResolvedGlobalCtorsKeepPrototypeConstructorLink() {
		JSContext cx = new JSContext();
		// host API 先行解析：可能触发 resolveLazyGlobal 的 ctor 创建路径，再 eval 检查链接。
		cx.get("Function");
		cx.get("Array");
		cx.get("Promise");
		assertEquals(Boolean.TRUE, cx.eval("Function.prototype.constructor === Function"),
			"Function.prototype.constructor must be the global Function after host-first resolution");
		assertEquals(Boolean.TRUE, cx.eval("[].constructor === Array"),
			"Array.prototype.constructor must be the global Array after host-first resolution");
		assertEquals(Boolean.TRUE, cx.eval("Promise.prototype.constructor === Promise"),
			"Promise.prototype.constructor must be the global Promise after host-first resolution");
		assertEquals(Boolean.TRUE, cx.eval("Object.getPrototypeOf(Function) === Function.prototype"));
		assertEquals(Boolean.TRUE, cx.eval("Object.getPrototypeOf(Array) === Function.prototype"));
	}

	// ---------- 5b. proto/ctor 成对 getter 的首次初始化一致性 ----------

	@Test
	void ctorAndPrototypeFirstInitAreConsistent() throws Exception {
		// 两个线程分别并发调用 ctor getter 与 prototype getter：prototype 的装配过程会发布 ctor，
		// ctor getter 必须复用同一实例，而不是再创建一个（否则并发调用者可能拿到孤儿 ctor）。
		raceCtorAgainstProto(JSContext::getObjectCtor, JSContext::getObjectPrototype);
		raceCtorAgainstProto(JSContext::getArrayCtor, JSContext::getArrayPrototypeInstance);
		raceCtorAgainstProto(JSContext::getPromiseCtor, JSContext::getPromisePrototype);
	}

	private void raceCtorAgainstProto(Function<JSContext, Object> ctorGetter,
	                                  Function<JSContext, Object> protoGetter) throws Exception {
		for (int i = 0; i < 80; i++) {
			JSContext cx = new JSContext();
			CyclicBarrier bar = new CyclicBarrier(2);
			Object[] out = new Object[2];
			Throwable[] err = new Throwable[2];
			Thread t0 = new Thread(() -> { try { bar.await(); out[0] = ctorGetter.apply(cx); } catch (Throwable t) { err[0] = t; } });
			Thread t1 = new Thread(() -> { try { bar.await(); out[1] = protoGetter.apply(cx); } catch (Throwable t) { err[1] = t; } });
			t0.start();
			t1.start();
			t0.join();
			t1.join();
			assertNull(err[0], "iterator " + i + ": " + err[0]);
			assertNull(err[1], "iterator " + i + ": " + err[1]);
			JSObject proto = (JSObject) out[1];
			assertSame(out[0], proto.get("constructor"),
				"constructor getter must return the instance published on the prototype (iteration " + i + ")");
		}
	}

	// ---------- 5e. Object.prototype/ctor 发布顺序：不得暴露 constructing==true 的 ctor ----------

	@Test
	void objectPrototypePublicationNeverExposesConstructingCtor() throws Exception {
		// 并发快路径的读者只能看到"完全装配好"的 Object.prototype/ctor：一旦 realmObjectProto 可见，
		// 其 constructor 必须已存在且 constructing==false（即 createObjectConstructor 的 finally 已执行）。
		java.lang.reflect.Field protoField = JSContext.class.getDeclaredField("realmObjectProto");
		protoField.setAccessible(true);
		java.lang.reflect.Field constructingField = JSContext.JSObjectConstructor.class.getDeclaredField("constructing");
		constructingField.setAccessible(true);
		for (int round = 0; round < 10000; round++) {
			JSContext cx = new JSContext();
			CyclicBarrier bar = new CyclicBarrier(2);
			Throwable[] err = new Throwable[2];
			Thread t1 = new Thread(() -> { try { bar.await(); cx.getObjectPrototype(); } catch (Throwable t) { err[0] = t; } });
			Thread t2 = new Thread(() -> {
				try {
					bar.await();
					while (readObjectProto(protoField, cx) == null) Thread.onSpinWait();
					JSObject p = readObjectProto(protoField, cx);
					Object ctor = p.get("constructor");
					if (ctor == null || ctor == JSUndefined.INSTANCE) {
						throw new AssertionError("published Object.prototype without constructor");
					}
					if (!(ctor instanceof JSObject)) {
						throw new AssertionError("Object.prototype.constructor is not a JSObject");
					}
					if (constructingField.getBoolean(ctor)) {
						throw new AssertionError("published Object constructor is still assembling (constructing==true)");
					}
				} catch (Throwable t) {
					err[1] = t;
				}
			});
			t1.start();
			t2.start();
			t1.join();
			t2.join();
			assertNull(err[0], "round " + round + ": " + err[0]);
			assertNull(err[1], "round " + round + ": " + err[1]);
		}
	}

	private static JSObject readObjectProto(java.lang.reflect.Field field, JSContext cx) {
		try {
			return (JSObject) field.get(cx);
		} catch (IllegalAccessException e) {
			throw new RuntimeException(e);
		}
	}

	// ---------- 6. 首访问顺序矩阵：realm 内原型身份不变量 ----------

	@Test
	void prototypeIdentityInvariantsHoldForAnyFirstAccess() {
		String[] entries = {
			"literal-object", "literal-array", "literal-function", "literal-class", "literal-regex",
			"promise", "date", "symbol", "error", "json", "math", "reflect",
			"getObjectPrototype", "getFunctionPrototype", "getArrayPrototypeInstance", "getObjectCtor", "getArrayCtor",
		};
		String expected = "true|true|true|true|true|true|true|true|true|true";
		for (String entry : entries) {
			JSContext cx = new JSContext();
			switch (entry) {
				case "literal-object" -> cx.eval("({})");
				case "literal-array" -> cx.eval("[]");
				case "literal-function" -> cx.eval("(function(){})");
				case "literal-class" -> cx.eval("(class{})");
				case "literal-regex" -> cx.eval("/x/");
				case "promise" -> cx.eval("Promise.resolve(1)");
				case "date" -> cx.eval("new Date()");
				case "symbol" -> cx.eval("Symbol('x')");
				case "error" -> cx.eval("new Error('x')");
				case "json" -> cx.eval("JSON");
				case "math" -> cx.eval("Math");
				case "reflect" -> cx.eval("Reflect");
				case "getObjectPrototype" -> cx.getObjectPrototype();
				case "getFunctionPrototype" -> cx.getFunctionPrototype();
				case "getArrayPrototypeInstance" -> cx.getArrayPrototypeInstance();
				case "getObjectCtor" -> cx.getObjectCtor();
				case "getArrayCtor" -> cx.getArrayCtor();
				default -> throw new IllegalArgumentException(entry);
			}
			String actual = String.valueOf(cx.eval("""
				var o = {}, arr = [];
				[o.constructor === Object,
				 arr.constructor === Array,
				 Object.getPrototypeOf(Function.prototype) === Object.prototype,
				 Object.getPrototypeOf(Object) === Function.prototype,
				 Object.getPrototypeOf(Array) === Function.prototype,
				 Object.getPrototypeOf(Array.prototype) === Object.prototype,
				 Object.getPrototypeOf(String.prototype) === Object.prototype,
				 Object.getPrototypeOf(Promise.prototype) === Object.prototype,
				 Object.getPrototypeOf(Error.prototype) === Object.prototype,
				 Object.getPrototypeOf(Object.is) === Function.prototype].join('|');
				"""));
			assertEquals(expected, actual, "prototype identity invariants broke when first access = " + entry);
		}
	}

	private static JSContext.JSBuiltinMethod assertBuiltinMethod(JSObject obj, String name) {
		Object v = obj.get(name);
		assertInstanceOf(JSContext.JSBuiltinMethod.class, v, name + " should be a builtin method");
		return (JSContext.JSBuiltinMethod) v;
	}

	private static Object staticField(Class<?> cls, String name) throws Exception {
		java.lang.reflect.Field f = cls.getDeclaredField(name);
		f.setAccessible(true);
		return f.get(null);
	}
}
