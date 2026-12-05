package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSFunction;
import hope.magic.js.runtime.JSObject;
import hope.magic.js.runtime.JSUndefined;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Permanent cross-context realm isolation test.
 * Uses reflection to automatically discover all built-in global slots on JSContext,
 * mutates every built-in object, prototype, and method function object in Context A,
 * and verifies zero cross-context leakage into Context B.
 */
public class ContextIsolationTest {

	private static List<String> discoverAllBuiltinGlobalNames() throws Exception {
		List<String> names = new ArrayList<>();
		for (Field f : JSContext.class.getDeclaredFields()) {
			if (Modifier.isStatic(f.getModifiers()) && f.getType() == int.class && f.getName().startsWith("SLOT_")) {
				f.setAccessible(true);
				int slot = f.getInt(null);
				String name = JSContext.getGlobalSlotName(slot);
				if (name == null) continue;
				// Skip primitive constants, host class token, and per-eval special bindings
				if (name.equals("NaN") || name.equals("Infinity") || name.equals("undefined")
				    || name.equals("JSOps") || name.equals("globalThis") || name.equals("this")
				    || name.equals("window") || name.equals("global") || name.equals("$262")
				    || name.equals("require")) {
					continue;
				}
				names.add(name);
			}
		}
		assertTrue(names.size() >= 25, "Expected >= 25 built-in globals discovered via reflection, got " + names.size());
		return names;
	}

	@Test
	void allReflectedBuiltinsPrototypesAndMethodsAreIsolatedAcrossContexts() throws Exception {
		List<String> builtins = discoverAllBuiltinGlobalNames();
		JSContext ctxA = new JSContext();
		JSContext ctxB = new JSContext();

		// 1. Poison every discovered built-in global, its .prototype, and its own method objects in Context A
		for (String name : builtins) {
			Object objA = ctxA.eval(name);
			if (objA instanceof JSObject jsObjA) {
				// Poison the built-in object / constructor itself
				jsObjA.put("__poison__", "fromA_" + name);
				// Poison its .prototype if present
				Object protoA = jsObjA.get("prototype");
				if (protoA instanceof JSObject protoObjA) {
					protoObjA.put("__poison__", "protoFromA_" + name);
					// Poison one own method object on the prototype (e.g. Object.prototype.toString.__poison__)
					for (String mName : protoObjA.getOwnPropertyNames()) {
						Object mVal = protoObjA.get(mName);
						if (mVal instanceof JSObject mObj && mVal instanceof JSFunction) {
							mObj.put("__method_poison__", "mFromA_" + name + "." + mName);
						}
					}
				}
				// Poison one own method object on the constructor/namespace itself (e.g. Object.keys.__poison__)
				for (String mName : jsObjA.getOwnPropertyNames()) {
					Object mVal = jsObjA.get(mName);
					if (mVal instanceof JSObject mObj && mVal instanceof JSFunction) {
						mObj.put("__method_poison__", "cFromA_" + name + "." + mName);
					}
				}
			}
		}

		// 2. Verify Context B sees ZERO poison on every single discovered built-in, prototype, and method
		for (String name : builtins) {
			Object objB = ctxB.eval(name);
			if (objB instanceof JSObject jsObjB) {
				assertFalse(jsObjB.hasOwnProperty("__poison__"),
				 "Cross-context own-property leak on built-in global: " + name);
				if (!jsObjB.getClass().getSimpleName().equals("PackageObject")) {
					assertEquals(JSUndefined.INSTANCE, jsObjB.get("__poison__"),
					 "Cross-context leak on built-in global: " + name);
				}
				Object protoB = jsObjB.get("prototype");
				if (protoB instanceof JSObject protoObjB && !protoObjB.getClass().getSimpleName().equals("PackageObject")) {
					assertEquals(JSUndefined.INSTANCE, protoObjB.get("__poison__"),
					 "Cross-context leak on " + name + ".prototype");
					for (String mName : protoObjB.getOwnPropertyNames()) {
						Object mVal = protoObjB.get(mName);
						if (mVal instanceof JSObject mObj && mVal instanceof JSFunction) {
							assertEquals(JSUndefined.INSTANCE, mObj.get("__method_poison__"),
							 "Cross-context leak on method object " + name + ".prototype." + mName);
						}
					}
				}
				for (String mName : jsObjB.getOwnPropertyNames()) {
					Object mVal = jsObjB.get(mName);
					if (mVal instanceof JSObject mObj && mVal instanceof JSFunction) {
						assertEquals(JSUndefined.INSTANCE, mObj.get("__method_poison__"),
						 "Cross-context leak on static method object " + name + "." + mName);
					}
				}
			}
		}
	}

	@Test
	void objectPrototypeValuePoisonAndSymbolRegistryDoNotLeakAcrossContexts() {
		JSContext ctxA = new JSContext();
		ctxA.eval("""
			Object.prototype.value = 'arguments';
			Array.prototype.push = function() { return -999; };
			Object.keys.foo = 'leaked';
			Math.sin = function() { return 12345; };
			JSON.parse = function() { return 'hacked'; };
			RegExp.prototype.test = function() { return false; };
			var sA = Symbol.for('tenant_secret');
			""");

		JSContext ctxB = new JSContext();
		Object res = ctxB.eval("""
			var o = {};
			Object.defineProperty(o, 'x', { get: function() { return 42; } });
			var arr = [1];
			arr.push(2);
			var r1 = o.x;
			var r2 = arr.length;
			var r3 = typeof Object.keys.foo;
			var r4 = Math.sin(0);
			var r5 = JSON.parse('{"a":7}').a;
			var r6 = /abc/.test('abc');
			var r7 = ('value' in {});
			var r8 = Symbol.keyFor(Symbol.for('tenant_secret'));
			r1 + '|' + r2 + '|' + r3 + '|' + r4 + '|' + r5 + '|' + r6 + '|' + r7 + '|' + r8;
			""");
		assertEquals("42|2|undefined|0|7|true|false|tenant_secret", res);

		// Also verify Symbol.for in ctxA and ctxB return distinct JSSymbol instances (no shared registry)
		Object symA = ctxA.eval("Symbol.for('tenant_secret')");
		Object symB = ctxB.eval("Symbol.for('tenant_secret')");
		assertNotSame(symA, symB, "Symbol.for registry must be isolated per JSContext");
	}

	@Test
	void errorRealmConsistencyAcrossBuiltinsLinkerParserInteropAndAlternatingContexts() {
		String probe = """
			function check(fn, Ctor) {
			  try { fn(); return 'NO_THROW'; } catch (e) { return (e instanceof Ctor) + ':' + e.name; }
			}
			var rBuiltin = check(function() { Object.defineProperty(1, 'a', {}); }, TypeError);
			var rRegExp  = check(function() { RegExp.prototype.exec.call({}); }, TypeError);
			var rLinker  = check(function() { ({}).noSuchMethod(); }, TypeError);
			var rParser  = check(function() { eval('['); }, SyntaxError);
			var rInterop = check(function() { new RegExp('['); }, SyntaxError);
			var rRange   = check(function() { new Array(-1); }, RangeError);
			var rCtor    = (({}).constructor === Object) + ':' + ([].constructor === Array) + ':' + (Object.getPrototypeOf(Function.prototype) === Object.prototype) + ':' + (Object.getPrototypeOf(Object) === Function.prototype);
			rBuiltin + '|' + rRegExp + '|' + rLinker + '|' + rParser + '|' + rInterop + '|' + rRange + '|' + rCtor;
			""";
		String expected = "true:TypeError|true:TypeError|true:TypeError|true:SyntaxError|true:SyntaxError|true:RangeError|true:true:true:true";

		JSContext ctxA = new JSContext();
		JSContext ctxB = new JSContext();

		// Alternate A -> B -> A -> B on the same thread to verify CURRENT and error realm consistency
		assertEquals(expected, ctxA.eval(probe));
		assertEquals(expected, ctxB.eval(probe));
		assertEquals(expected, ctxA.eval(probe));
		assertEquals(expected, ctxB.eval(probe));

		// Verify error thrown in A is NOT instanceof B's TypeError, and vice versa
		Object errA = ctxA.eval("var err; try { ({}).noSuch(); } catch (e) { err = e; } err;");
		Object errB = ctxB.eval("var err; try { ({}).noSuch(); } catch (e) { err = e; } err;");
		ctxA.set("errA", errA);
		ctxA.set("errB", errB);
		ctxB.set("errA", errA);
		ctxB.set("errB", errB);
		assertEquals(Boolean.TRUE, ctxA.eval("errA instanceof TypeError"));
		assertEquals(Boolean.FALSE, ctxA.eval("errB instanceof TypeError"));
		assertEquals(Boolean.TRUE, ctxB.eval("errB instanceof TypeError"));
		assertEquals(Boolean.FALSE, ctxB.eval("errA instanceof TypeError"));
	}

	@Test
	void concurrentTwoThreadContextsShapeTransitionsAndIsolation() throws Exception {
		Throwable[] errors = new Throwable[2];
		Runnable task0 = () -> {
			try {
				for (int iter = 0; iter < 20; iter++) {
					JSContext cx = new JSContext();
					Object res = cx.eval("""
						Object.prototype.thread0Poison = 't0';
						function make(k) {
						  var o = { a: k };
						  if (k % 2 === 0) { o.b = k * 2; o.c = k + 1; }
						  else { o.c = k + 1; o.b = k * 2; o.d = k - 1; }
						  return o;
						}
						var sum = 0;
						for (var i = 0; i < 200; i++) {
						  var x = make(i);
						  sum += x.a + x.b + x.c;
						}
						sum + ':' + ('thread1Poison' in {});
						""");
					assertEquals("79800:false", res);
				}
			} catch (Throwable t) {
				errors[0] = t;
			}
		};
		Runnable task1 = () -> {
			try {
				for (int iter = 0; iter < 20; iter++) {
					JSContext cx = new JSContext();
					Object res = cx.eval("""
						Object.prototype.thread1Poison = 't1';
						function make(k) {
						  var o = { a: k };
						  if (k % 2 === 0) { o.b = k * 2; o.c = k + 1; }
						  else { o.c = k + 1; o.b = k * 2; o.d = k - 1; }
						  return o;
						}
						var sum = 0;
						for (var i = 0; i < 200; i++) {
						  var x = make(i);
						  sum += x.a + x.b + x.c;
						}
						sum + ':' + ('thread0Poison' in {});
						""");
					assertEquals("79800:false", res);
				}
			} catch (Throwable t) {
				errors[1] = t;
			}
		};
		Thread t0 = new Thread(task0, "iso-t0");
		Thread t1 = new Thread(task1, "iso-t1");
		t0.start();
		t1.start();
		t0.join(30000);
		t1.join(30000);
		assertFalse(t0.isAlive(), "Thread 0 timed out");
		assertFalse(t1.isAlive(), "Thread 1 timed out");
		if (errors[0] != null) throw new AssertionError("Thread 0 failed", errors[0]);
		if (errors[1] != null) throw new AssertionError("Thread 1 failed", errors[1]);
	}

	@Test
	void cyclicBarrierConcurrentRootShapeTransitionsStressTest() throws Exception {
		// Force two threads to race on the EXACT same root JSShape simultaneously across 30 repetitions x 50 rounds
		for (int rep = 0; rep < 30; rep++) {
			final int repId = rep;
			final CyclicBarrier barrier = new CyclicBarrier(2);
			final Throwable[] errors = new Throwable[2];
			Runnable worker0 = () -> {
				try {
					JSContext cx = new JSContext();
					for (int round = 0; round < 50; round++) {
						String kA = "cb_r" + repId + "_a_" + round;
						String kB = "cb_r" + repId + "_b_" + round;
						barrier.await();
						Object res = cx.eval("var o = {}; o." + kA + " = 1; o." + kB + " = 2; o." + kA + " + o." + kB + ";");
						assertEquals(3.0, ((Number) res).doubleValue(), 1e-9);
					}
				} catch (Throwable t) {
					errors[0] = t;
				}
			};
			Runnable worker1 = () -> {
				try {
					JSContext cx = new JSContext();
					for (int round = 0; round < 50; round++) {
						String kB = "cb_r" + repId + "_b_" + round;
						String kA = "cb_r" + repId + "_a_" + round;
						barrier.await();
						Object res = cx.eval("var o = {}; o." + kB + " = 10; o." + kA + " = 20; o." + kA + " + o." + kB + ";");
						assertEquals(30.0, ((Number) res).doubleValue(), 1e-9);
					}
				} catch (Throwable t) {
					errors[1] = t;
				}
			};
			Thread t0 = new Thread(worker0, "shape-race-0");
			Thread t1 = new Thread(worker1, "shape-race-1");
			t0.start();
			t1.start();
			t0.join(30000);
			t1.join(30000);
			assertFalse(t0.isAlive(), "worker0 timed out at rep " + rep);
			assertFalse(t1.isAlive(), "worker1 timed out at rep " + rep);
			if (errors[0] != null) throw new AssertionError("worker0 failed at rep " + rep, errors[0]);
			if (errors[1] != null) throw new AssertionError("worker1 failed at rep " + rep, errors[1]);
		}
	}

	@Test
	void testForOfArrayExpandFastAndSlowPathMatch() {
		String script =
		 "var a = [1, 2]; var seen = [];\n" +
		 "for (var x of a) {\n" +
		 "  seen.push(x);\n" +
		 "  if (x === 1) a.push(3);\n" +
		 "  if (x === 3) a.push(4);\n" +
		 "}\n" +
		 "seen.join(',');";

		// 1. Fast path (fresh context, Array.prototype untouched)
		JSContext fastCx = new JSContext();
		assertEquals("1,2,3,4", fastCx.eval(script));

		// 2. Slow path forced via explicit Array.prototype.values() iterator
		JSContext iterCx = new JSContext();
		Object iterRes = iterCx.eval(
		 "var a = [1, 2]; var it = a[Symbol.iterator](); var seen = [];\n" +
		 "for (var step = it.next(); !step.done; step = it.next()) {\n" +
		 "  seen.push(step.value);\n" +
		 "  if (step.value === 1) a.push(3);\n" +
		 "  if (step.value === 3) a.push(4);\n" +
		 "}\n" +
		 "a.push(99);\n" + // Exhausted iterator must stay done even after further push
		 "seen.join(',') + '|' + it.next().done;"
		);
		assertEquals("1,2,3,4|true", iterRes);

		// 3. Slow path forced via Array.prototype mutation invalidating iterator fast path
		JSContext slowCx = new JSContext();
		slowCx.eval("Array.prototype.__forceSlowIter = 1;");
		assertEquals("1,2,3,4", slowCx.eval(script));
	}

	@Test
	void testArraySpeciesCreateNonArrayDoesNotAccessConstructor() {
		JSContext cx = new JSContext();
		cx.eval("Array.prototype.__invalidateSpecies = 1;");
		Object res = cx.eval(
		 "var obj = { length: 0 }; var calls = 0;\n" +
		 "Object.defineProperty(obj, 'constructor', { get: function() { calls++; return Array; } });\n" +
		 "var c = Array.prototype.concat.call(obj);\n" +
		 "var s = Array.prototype.slice.call(obj);\n" +
		 "calls + ':' + Array.isArray(c) + ':' + c.length + ':' + Array.isArray(s) + ':' + s.length;"
		);
		assertEquals("0:true:1:true:0", res);
	}

	@Test
	void testRegExpPrototypeToString() {
		JSContext cx = new JSContext();
		assertEquals("/abc/gi", cx.eval("(/abc/gi).toString()"));
		assertEquals("/x/g", cx.eval("RegExp.prototype.toString.call({ source: 'x', flags: 'g' })"));
		assertEquals(Boolean.TRUE, cx.eval(
		 "var ok = false; try { RegExp.prototype.toString.call(null); } catch (e) { ok = e instanceof TypeError; } ok;"
		));
		assertEquals(Boolean.TRUE, cx.eval(
		 "var ok = false; try { var fn = RegExp.prototype.toString; fn(); } catch (e) { ok = e instanceof TypeError; } ok;"
		));
	}

	@Test
	void testPerContextBuiltinProtectorIsolation() {
		JSContext ctxA = new JSContext();
		JSContext ctxB = new JSContext();

		assertTrue(ctxA.isArrayProtoValid());
		assertTrue(ctxA.isIteratorValid());
		assertTrue(ctxA.isArraySpeciesValid());
		assertTrue(ctxA.isMathProtectorValid());
		assertTrue(ctxB.isArrayProtoValid());
		assertTrue(ctxB.isIteratorValid());
		assertTrue(ctxB.isArraySpeciesValid());
		assertTrue(ctxB.isMathProtectorValid());

		// Warm up B's fast paths
		assertEquals(3.0, ((Number) ctxB.eval("var a = [1, 2]; a.push(3); a.length;")).doubleValue(), 1e-9);
		assertEquals(20.0, ((Number) ctxB.eval("Math.max(10, 20)")).doubleValue(), 1e-9);

		// Context A aggressively mutates Array.prototype, Array[Symbol.species], and Math
		ctxA.eval(
		 "Array.prototype.push = function() { return 999; };\n" +
		 "Array.prototype[Symbol.iterator] = function() { return { next: function() { return { value: 42, done: true }; } }; };\n" +
		 "Object.defineProperty(Array, Symbol.species, { get: function() { return Array; } });\n" +
		 "Math.max = function() { return -1; };"
		);

		// Context A's protectors MUST be invalidated
		assertFalse(ctxA.isArrayProtoValid());
		assertFalse(ctxA.isIteratorValid());
		assertFalse(ctxA.isArraySpeciesValid());
		assertFalse(ctxA.isMathProtectorValid());
		assertEquals(999.0, ((Number) ctxA.eval("[1].push(2)")).doubleValue(), 1e-9);
		assertEquals(-1.0, ((Number) ctxA.eval("Math.max(10, 20)")).doubleValue(), 1e-9);

		// Context B's protectors AND observable behavior MUST remain 100% intact
		assertTrue(ctxB.isArrayProtoValid(), "Context A must not invalidate Context B's arrayProtoValid");
		assertTrue(ctxB.isIteratorValid(), "Context A must not invalidate Context B's iteratorValid");
		assertTrue(ctxB.isArraySpeciesValid(), "Context A must not invalidate Context B's arraySpeciesValid");
		assertTrue(ctxB.isMathProtectorValid(), "Context A must not invalidate Context B's mathProtectorValid");
		assertEquals(2.0, ((Number) ctxB.eval("var b = [1]; b.push(2); b.length;")).doubleValue(), 1e-9);
		assertEquals("1,2,3", ctxB.eval("var s = []; for (var v of [1, 2, 3]) s.push(v); s.join(',');"));
		assertEquals(20.0, ((Number) ctxB.eval("Math.max(10, 20)")).doubleValue(), 1e-9);
	}

	@Test
	void testArraySpeciesOwnConstructorRespectedWhenProtectorValid() {
		JSContext cx = new JSContext();
		assertTrue(cx.isArraySpeciesValid());
		Object res = cx.eval(
		 "var a = [1, 2]; var hits = 0;\n" +
		 "Object.defineProperty(a, 'constructor', { get: function() { hits++; throw new TypeError('poisoned'); } });\n" +
		 "var threw = false;\n" +
		 "try { a.slice(); } catch (e) { threw = e instanceof TypeError; }\n" +
		 "hits + ':' + threw;"
		);
		assertEquals("1:true", res);
		assertTrue(cx.isArraySpeciesValid(), "Own property on array instance must not invalidate realm species protector");
	}
}
