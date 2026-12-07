package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4c (part 2): String 构造器静态方法 fromCharCode / fromCodePoint / raw。
 *
 * <p>这三个静态方法此前完全缺失，导致 Test262 harness（regExpUtils.js）中
 * `String.fromCodePoint.apply(null, [...])` 直接失败，进而使整个
 * `built-ins/RegExp/property-escapes` 目录（1,226 个展开用例）全数失败。</p>
 */
public class Phase4StringStaticsTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testFromCharCode() {
		JSContext cx = new JSContext();
		assertEquals("AB", eval(cx, "String.fromCharCode(65, 66)"));
		assertEquals("", eval(cx, "String.fromCharCode()"));
		// ToUint16: 0x10041 -> 0x0041, -1 -> 0xFFFF, NaN/Infinity -> 0
		assertEquals("A\uFFFF\u0000", eval(cx, "String.fromCharCode(0x10041, -1, NaN)"));
		assertEquals("1", eval(cx, "String.fromCharCode.length + ''"));
	}

	@Test
	void testFromCodePoint() {
		JSContext cx = new JSContext();
		assertEquals("\uD83D\uDE00", eval(cx, "String.fromCodePoint(0x1F600)"));
		assertEquals("A\uD83D\uDE00B", eval(cx, "String.fromCodePoint(65, 0x1F600, 66)"));
		assertEquals("", eval(cx, "String.fromCodePoint()"));
		assertEquals("RangeError,RangeError,RangeError,RangeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			[err(function () { String.fromCodePoint(0x110000); }),
			 err(function () { String.fromCodePoint(-1); }),
			 err(function () { String.fromCodePoint(1.5); }),
			 err(function () { String.fromCodePoint(NaN); })].join(',');
		"""));
	}

	@Test
	void testRaw() {
		JSContext cx = new JSContext();
		assertEquals("aXbYc", eval(cx, "String.raw({ raw: ['a', 'b', 'c'] }, 'X', 'Y')"));
		assertEquals("aXbc", eval(cx, "String.raw({ raw: ['a', 'b', 'c'] }, 'X')"));
		assertEquals("", eval(cx, "String.raw({ raw: [] })"));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { String.raw(undefined); });
		"""));
	}

	@Test
	void testPropertyDescriptors() {
		JSContext cx = new JSContext();
		assertEquals("true,false,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String, 'fromCodePoint');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("1,1,1", eval(cx, """
			[String.fromCharCode.length, String.fromCodePoint.length, String.raw.length].join(',');
		"""));
	}
}
