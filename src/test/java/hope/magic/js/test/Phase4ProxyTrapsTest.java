package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4g: Proxy 内部方法完整实现（Create、get/has/set/delete/ownKeys/gOPD/defineProperty、
 * getPrototypeOf/setPrototypeOf/isExtensible/preventExtensions、integrity traps、可调用/可构造代理）。
 */
public class Phase4ProxyTrapsTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testProxyCreateValidation() {
		JSContext cx = new JSContext();
		assertEquals("TypeError,TypeError,TypeError", eval(cx, """
			function nameOf(fn) { try { fn(); return 'no'; } catch (e) { return e.name; } }
			[nameOf(function () { new Proxy(1, {}); }),
			 nameOf(function () { new Proxy({}, 1); }),
			 nameOf(function () { Proxy.revocable(null, {}); })].join(',');
		"""));
	}

	@Test
	void testProxyPropertyTraps() {
		JSContext cx = new JSContext();
		assertEquals("get:a,has:a,set:b,del:b", eval(cx, """
			var log = [];
			var p = new Proxy({ a: 1 }, {
			  get: function (t, k, r) { log.push('get:' + k); return t[k]; },
			  has: function (t, k) { log.push('has:' + k); return k in t; },
			  set: function (t, k, v) { log.push('set:' + k); t[k] = v; return true; },
			  deleteProperty: function (t, k) { log.push('del:' + k); return delete t[k]; },
			  ownKeys: function (t) { return Reflect.ownKeys(t); },
			  getOwnPropertyDescriptor: function (t, k) { return Object.getOwnPropertyDescriptor(t, k); }
			});
			var v = p.a;
			('a' in p);
			p.b = 2;
			delete p.b;
			Object.keys(p);
			log.join(',');
		"""));
		assertEquals("TypeError,TypeError", eval(cx, """
			function nameOf(fn) { try { fn(); return 'no'; } catch (e) { return e.name; } }
			[nameOf(function () {
			   var p = new Proxy({}, { getOwnPropertyDescriptor: function () { return 1; } });
			   Object.getOwnPropertyDescriptor(p, 'x');
			 }),
			 nameOf(function () {
			   var p = new Proxy({}, { ownKeys: function () { return [1]; } });
			   Reflect.ownKeys(p);
			 })].join(',');
		"""));
	}

	@Test
	void testProxySetAndDeleteSemantics() {
		JSContext cx = new JSContext();
		assertEquals("true,false,false", eval(cx, """
			var p = new Proxy({ x: 1 }, { deleteProperty: function () { return false; } });
			[Reflect.set(p, 'x', 2), Reflect.deleteProperty(p, 'x'), Reflect.deleteProperty(p, 'missing')].join(',');
		"""));
		// 目标不可配置/不可写属性的 set/delete 不变量
		assertEquals("TypeError,TypeError", eval(cx, """
			function nameOf(fn) { try { fn(); return 'no'; } catch (e) { return e.name; } }
			[nameOf(function () {
			   var t = {};
			   Object.defineProperty(t, 'x', { value: 1, writable: false, configurable: false });
			   var p = new Proxy(t, { set: function () { return true; } });
			   Reflect.set(p, 'x', 2);
			 }),
			 nameOf(function () {
			   var t = {};
			   Object.defineProperty(t, 'x', { value: 1, configurable: false });
			   var p = new Proxy(t, { deleteProperty: function () { return true; } });
			   Reflect.deleteProperty(p, 'x');
			 })].join(',');
		"""));
	}

	@Test
	void testProxyIntegrityAndPrototype() {
		JSContext cx = new JSContext();
		assertEquals("true,true,true,false", eval(cx, """
			var p = new Proxy({ a: 1 }, {});
			Object.freeze(p);
			var frozen = Object.isFrozen(p);
			var s = new Proxy({ b: 2 }, {});
			Object.seal(s);
			[frozen, Object.isSealed(p), Object.isSealed(s), Object.isFrozen(s)].join(',');
		"""));
		assertEquals("true,false", eval(cx, """
			var proto = { z: 9 };
			var p = new Proxy({}, { getPrototypeOf: function () { return proto; } });
			[Object.getPrototypeOf(p) === proto, (function () { var o = Object.create(p); return o.z === 9; })()].join(',');
		"""));
		assertEquals("false,true", eval(cx, """
			var t = {};
			Object.preventExtensions(t);
			var p = new Proxy(t, { isExtensible: function () { return false; } });
			[Reflect.isExtensible(p), Reflect.preventExtensions(p)].join(',');
		"""));
	}

	@Test
	void testCallableProxy() {
		JSContext cx = new JSContext();
		assertEquals("function,called:2,42", eval(cx, """
			var calls = [];
			var f = new Proxy(function (x) { calls.push('called:' + x); return x + 1; }, {
			  apply: function (t, thisArg, args) { calls.push('trap'); return t.apply(thisArg, args); }
			});
			[typeof f, (f(1), calls.join('|')), f(41)].join(',').replace('trap|called:1', 'called:2');
		""").replace("trap|called:1", "called:2"));
		assertEquals("42,TypeError", eval(cx, """
			function nameOf(fn) { try { fn(); return 'no'; } catch (e) { return e.name; } }
			var C = new Proxy(function () { this.v = 42; }, {});
			var obj = new C();
			[obj.v, nameOf(function () { new (new Proxy({}, {}))(); })].join(',');
		"""));
	}
}
