package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4f: 缺失内置对象/方法批量补齐（Object 静态方法、Reflect、Error.isError、
 * Date getYear/setYear、Array.toLocaleString、Math 扩展、__lookupGetter__ 等）。
 */
public class Phase4MissingBuiltinsTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testObjectStatics() {
		JSContext cx = new JSContext();
		assertEquals("true,false", eval(cx, "Object.hasOwn({ a: 1 }, 'a') + ',' + Object.hasOwn({ a: 1 }, 'b')"));
		assertEquals("{\"a\":1,\"b\":2}", eval(cx, "JSON.stringify(Object.assign({}, { a: 1 }, { b: 2 }))"));
		assertEquals("[\"1\",\"2\",\"a\"]", eval(cx,
		 "JSON.stringify(Object.entries({ a: 1, 2: 2, 1: 3 }).map(function (e) { return e[0]; }))"));
		assertEquals("[3,2,1]", eval(cx, "JSON.stringify(Object.values({ a: 1, 2: 2, 1: 3 }))"));
		assertEquals("{\"a\":1,\"b\":2}", eval(cx, "JSON.stringify(Object.fromEntries([['a', 1], ['b', 2]]))"));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { Object.hasOwn(null, 'a'); });
		"""));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			(function () {
			  var target = {};
			  Object.defineProperty(target, 'x', { value: 1, writable: false });
			  return err(function () { Object.assign(target, { x: 2 }); });
			})();
		"""));
	}

	@Test
	void testReflect() {
		JSContext cx = new JSContext();
		assertEquals("true", eval(cx, "Reflect.get({ a: 1 }, 'a') + '' === '1' ? 'true' : 'false'"));
		assertEquals("true,false", eval(cx, "Reflect.has({ a: 1 }, 'a') + ',' + Reflect.has({}, 'a')"));
		assertEquals("42.0", eval(cx, "Reflect.apply(function (x) { return x + 1; }, null, [41])"));
		assertEquals("true,true", eval(cx, "Reflect.set({}, 'x', 5) + ',' + Reflect.deleteProperty({ x: 1 }, 'x')"));
		assertEquals("true", eval(cx, "Reflect.defineProperty({}, 'x', { value: 1 })"));
		assertEquals("[\"1\",\"2\",\"a\"]", eval(cx,
		 "JSON.stringify(Reflect.ownKeys({ a: 1, 2: 2, 1: 3 }))"));
		assertEquals("true", eval(cx, "Reflect.getPrototypeOf({}) === Object.prototype"));
		assertEquals("true,true", eval(cx, "Reflect.preventExtensions({}) + ',' + Reflect.isExtensible({})"));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { Reflect.get(1, 'a'); });
		"""));
	}

	@Test
	void testErrorIsError() {
		JSContext cx = new JSContext();
		assertEquals("true,true,true,false", eval(cx, """
			[Error.isError(new Error('x')), Error.isError(new TypeError('t')),
			 Error.isError(new RangeError()), Error.isError({ message: 'x' })].join(',');
		"""));
	}

	@Test
	void testDateYearAndRegexpCompile() {
		JSContext cx = new JSContext();
		assertEquals("70.0", eval(cx, "new Date(0).getYear()"));
		assertEquals("1970.0", eval(cx, "(function () { var d = new Date(0); d.setYear(70); return d.getFullYear(); })()"));
		assertEquals("2000.0", eval(cx, "(function () { var d = new Date(0); d.setYear(2000); return d.getFullYear(); })()"));
		assertEquals("true,false", eval(cx, """
			(function () {
			  var r = /a/g;
			  r.compile('b', 'i');
			  return r.test('B') + ',' + r.global;
			})();
		"""));
	}

	@Test
	void testMiscBuiltins() {
		JSContext cx = new JSContext();
		assertEquals("1,2,3", eval(cx, "[1, 2, 3].toLocaleString()"));
		assertEquals("function", eval(cx, """
			var o = {};
			Object.defineProperty(o, 'x', { get: function () { return 1; } });
			typeof o.__lookupGetter__('x');
		"""));
		assertEquals("undefined", eval(cx, "typeof ({}).__lookupGetter__('x')"));
		assertEquals("0,0,0", eval(cx, "Math.expm1(0) + ',' + Math.acosh(1) + ',' + Math.sinh(0)"));
		assertEquals("0.30000000000000004", eval(cx, "Math.sumPrecise([0.1, 0.2]) + ''"));
	}
}
