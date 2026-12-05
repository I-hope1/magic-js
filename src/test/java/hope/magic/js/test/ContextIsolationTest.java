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
}
