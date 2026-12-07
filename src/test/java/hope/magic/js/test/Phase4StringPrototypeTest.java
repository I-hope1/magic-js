package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4d: String.prototype ES2023 全套方法（含泛型 receiver、RegExp 交互、空串边界）。
 */
public class Phase4StringPrototypeTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testCharAccess() {
		JSContext cx = new JSContext();
		assertEquals("b", eval(cx, "'abc'.charAt(1)"));
		assertEquals("", eval(cx, "'abc'.charAt(-1)"));
		assertEquals("", eval(cx, "'abc'.charAt(3)"));
		assertEquals("98.0", eval(cx, "'abc'.charCodeAt(1)"));
		assertEquals("NaN", eval(cx, "'abc'.charCodeAt(9)"));
		assertEquals("128512.0", eval(cx, "'\uD83D\uDE00'.codePointAt(0)"));
		assertEquals("undefined", eval(cx, "'abc'.codePointAt(9)"));
		assertEquals("c", eval(cx, "'abc'.at(-1)"));
		assertEquals("undefined", eval(cx, "'abc'.at(9)"));
	}

	@Test
	void testSearchFamily() {
		JSContext cx = new JSContext();
		assertEquals("3.0", eval(cx, "'aXbXc'.indexOf('X', 2)"));
		assertEquals("3.0", eval(cx, "'abc'.indexOf('', 9)"));
		assertEquals("-1.0", eval(cx, "'abc'.indexOf('z')"));
		assertEquals("1.0", eval(cx, "'aXbXc'.lastIndexOf('X', 2)"));
		assertEquals("0.0", eval(cx, "'abc'.lastIndexOf('', -99)"));
		assertEquals("true", eval(cx, "'abc'.includes('bc')"));
		assertEquals("false", eval(cx, "'abc'.includes('bc', 2)"));
		assertEquals("true", eval(cx, "'abc'.startsWith('ab')"));
		assertEquals("true", eval(cx, "'abc'.endsWith('bc', 3)"));
		assertEquals("false", eval(cx, "'abc'.endsWith('bc', 2)"));
		assertEquals("true,true", eval(cx, """
			var t = 0, u = 0;
			try { 'a'.includes(/a/); } catch (e) { t = e.name; }
			try { 'a'.startsWith(/a/); } catch (e) { u = e.name; }
			(t === 'TypeError') + ',' + (u === 'TypeError');
		"""));
	}

	@Test
	void testSliceFamily() {
		JSContext cx = new JSContext();
		assertEquals("cd", eval(cx, "'abcde'.slice(-3, -1)"));
		assertEquals("", eval(cx, "'abcde'.slice(3, 1)"));
		assertEquals("bc", eval(cx, "'abcde'.substring(3, 1)"));
		assertEquals("", eval(cx, "'abcde'.substring(9)"));
		assertEquals("bc", eval(cx, "'abcde'.substr(1, 2)"));
		assertEquals("de", eval(cx, "'abcde'.substr(-2)"));
		assertEquals("a1truenull", eval(cx, "'a'.concat(1, true, null)"));
		assertEquals("ababab", eval(cx, "'ab'.repeat(3)"));
		assertEquals("RangeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { 'a'.repeat(-1); });
		"""));
		assertEquals("0005,5aba", eval(cx, "'5'.padStart(4, '0') + ',' + '5'.padEnd(4, 'ab')"));
	}

	@Test
	void testTrimAndCase() {
		JSContext cx = new JSContext();
		assertEquals("x y", eval(cx, "' \\t\\n\\u2028x y\\u00A0 '.trim()"));
		assertEquals("x |", eval(cx, "'  x '.trimStart() + '|'"));
		assertEquals("| x", eval(cx, "'|'+ ' x  '.trimEnd()"));
		assertEquals("abc|ABC", eval(cx, "'AbC'.toLowerCase() + '|' + 'AbC'.toUpperCase()"));
		assertEquals("true", eval(cx, "'e\\u0301'.normalize('NFC') === '\\u00e9'"));
		assertEquals("RangeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { ''.normalize('XX'); });
		"""));
	}

	@Test
	void testReplace() {
		JSContext cx = new JSContext();
		assertEquals("a+b-c", eval(cx, "'a-b-c'.replace('-', '+')"));
		assertEquals("a[b1]c", eval(cx, "'abc'.replace('b', function (m, i) { return '[' + m + i + ']'; })"));
		assertEquals("a[b|a|c]c", eval(cx, "'abc'.replace('b', '[$&|$`|$\\']')"));
		assertEquals("a#c", eval(cx, "'abc'.replace(/b/, '#')"));
		assertEquals("x-x-x", eval(cx, "'a-a-a'.replaceAll('a', 'x')"));
		assertEquals("a1b3c", eval(cx, "'aXbXc'.replaceAll('X', function (m, i) { return i; })"));
		assertEquals("a#b#", eval(cx, "'a1b2'.replaceAll(/\\d/g, '#')"));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { 'a1'.replaceAll(/\\d/, '#'); });
		"""));
		assertEquals("-a-", eval(cx, "'a'.replaceAll('', '-')"));
	}

	@Test
	void testSplit() {
		JSContext cx = new JSContext();
		assertEquals("[\"a\",\"b\",\"\",\"c\"]", eval(cx, "JSON.stringify('a,b,,c'.split(','))"));
		assertEquals("[\"a\",\"b\",\"c\"]", eval(cx, "JSON.stringify('abc'.split(''))"));
		assertEquals("[\"a\",\"b\"]", eval(cx, "JSON.stringify('a,b,c'.split(',', 2))"));
		assertEquals("[\"abc\"]", eval(cx, "JSON.stringify('abc'.split(undefined))"));
		assertEquals("[]", eval(cx, "JSON.stringify('a,b'.split(',', 0))"));
		assertEquals("[\"a\",\"b\",\"c\"]", eval(cx, "JSON.stringify('a1b2c'.split(/\\d/))"));
		assertEquals("[\"a\",\"1\",\"b\",\"2\",\"c\"]", eval(cx, "JSON.stringify('a1b2c'.split(/(\\d)/))"));
		assertEquals("[\"a\",\"\",\"\"]", eval(cx, "JSON.stringify('a,,'.split(','))"));
	}

	@Test
	void testMatchAndSearch() {
		JSContext cx = new JSContext();
		assertEquals("[\"1\"]", eval(cx, "JSON.stringify('a1b'.match(/\\d/))"));
		assertEquals("[\"1\",\"2\",\"3\"]", eval(cx, "JSON.stringify('a1b2c3'.match(/\\d/g))"));
		assertEquals("null", eval(cx, "'abc'.match(/\\d/)"));
		assertEquals("1.0", eval(cx, "'abc'.search(/b/)"));
		assertEquals("-1.0", eval(cx, "'abc'.search(/z/)"));
		assertEquals("[\"1:1\",\"2:2\"]", eval(cx,
		 "JSON.stringify(Array.from('a1b2'.matchAll(/(\\d)/g), function (m) { return m[0] + ':' + m[1]; }))"));
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { ''.matchAll(/a/); });
		"""));
	}

	@Test
	void testSpecEdgeCasesFromRegressionGate() {
		JSContext cx = new JSContext();
		// Annex B: trimLeft/trimRight 与 trimStart/trimEnd 是同一函数对象
		assertEquals("true,true", eval(cx,
		 "[String.prototype.trimLeft === String.prototype.trimStart, String.prototype.trimRight === String.prototype.trimEnd].join(',')"));
		// setPrototypeOf 对非对象 O 返回 O（ES2015 19.1.2.18）
		assertEquals("true,3,string", eval(cx,
		 "[Object.setPrototypeOf(true, null), Object.setPrototypeOf(3, null), Object.setPrototypeOf('string', null)].join(',')"));
		// match/search(null) 以 "null" 为模式（RegExpCreate 走 ToString）
		assertEquals("null", eval(cx, "var f = function () { return 'gnulluna'; }; f().match(null)[0]"));
		assertEquals("1.0", eval(cx, "var f = function () { return 'gnulluna'; }; f().search(null)"));
		// matchAll: flags 覆盖为 undefined 或缺失 'g' 时 TypeError
		assertEquals("TypeError,TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			var re = /a/g;
			Object.defineProperty(re, 'flags', { value: undefined });
			var a = err(function () { ''.matchAll(re); });
			var b = err(function () { ''.matchAll(/a/); });
			a + ',' + b;
		"""));
		// replaceAll 非函数替换值：ToString 只调用一次
		assertEquals("zz,1", eval(cx, """
			var called = 0;
			var rv = { toString: function () { called++; return 'z'; } };
			var r = 'aa'.replaceAll('a', rv);
			r + ',' + called;
		"""));
		// localeCompare: 非法 locales / options 时与 Intl.Collator 一样抛 TypeError（Intl 未实现阶段）
		assertEquals("TypeError,TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			var a = err(function () { ''.localeCompare('', null); });
			var b = err(function () { ''.localeCompare('', [], { usage: 'invalid' }); });
			a + ',' + b;
		"""));
		assertEquals("-1", eval(cx, "'a'.localeCompare('b', 'en') + ''"));
	}

	@Test
	void testGenericReceiverAndDescriptors() {
		JSContext cx = new JSContext();
		// 泛型方法：this 为对象时 ToString(this)
		assertEquals("x", eval(cx, "String.prototype.charAt.call({ toString: function () { return 'x'; } }, 0)"));
		assertEquals("TypeError,TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { String.prototype.charAt.call(null, 0); }) + ',' +
			err(function () { String.prototype.trim.call(undefined); });
		"""));
		assertEquals("zz", eval(cx, "String.prototype.toString.call(new String('zz'))"));
		assertEquals("true,false,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String.prototype, 'split');
			[d.writable, d.enumerable, d.configurable].join(',');
		"""));
		assertEquals("false,true,true", eval(cx, """
			var d = Object.getOwnPropertyDescriptor(String.prototype, 'at');
			[d.enumerable, d.configurable, d.writable].join(',');
		"""));
		assertEquals("true", eval(cx, "String.prototype.constructor === String"));
	}
}
