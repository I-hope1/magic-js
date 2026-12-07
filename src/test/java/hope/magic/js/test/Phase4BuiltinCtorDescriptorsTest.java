package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4c: ES 内置构造器自身 name / length / prototype 属性描述符。
 *
 * <p>规范要求（如 ES2023 20.1.2.4 String.prototype）：name/length 为
 * { writable:false, enumerable:false, configurable:true }，prototype 为
 * { writable:false, enumerable:false, configurable:false }。</p>
 */
public class Phase4BuiltinCtorDescriptorsTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testNameAndLengthDescriptors() {
		JSContext cx = new JSContext();
		assertEquals("false,false,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String, 'name');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("false,false,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String, 'length');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("false,false,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(Boolean, 'name');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
	}

	@Test
	void testPrototypeDescriptors() {
		JSContext cx = new JSContext();
		assertEquals("false,false,false", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String, 'prototype');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("false,false,false", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(Number, 'prototype');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("false,false,false", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(Boolean, 'prototype');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
	}

	@Test
	void testReadOnlyEnforcement() {
		JSContext cx = new JSContext();
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { 'use strict'; String.prototype = {}; });
		"""));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { 'use strict'; String.name = 'X'; });
		"""));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { Object.defineProperty(String, 'prototype', { value: {} }); });
		"""));
		// 原型对象不被替换
		assertEquals("true", eval(cx, "String.prototype === Object.getPrototypeOf('')"));
	}

	@Test
	void testPropertyIsEnumerableFalse() {
		JSContext cx = new JSContext();
		assertEquals("false,false", eval(cx, """
			String.propertyIsEnumerable('prototype') + ',' + String.propertyIsEnumerable('name');
		"""));
	}
}
