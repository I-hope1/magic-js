package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * P8：编译器把 {@code (<字面量> + x) + <字面量>} 融合成单次分配的 {@code JSOps.concat3}。
 * 这里锁定语义等价性（数字/字符串/对象/null/undefined/Symbol/求值顺序/链式与嵌套形态）。
 */
public class StringConcatFusionTest {

	private Object eval(String src) {
		return new JSContext().eval(src);
	}

	private String str(String expr) {
		return String.valueOf(eval(expr));
	}

	@Test
	public void testNumberMiddle() {
		Assertions.assertEquals("a5b", str("'a' + 5 + 'b';"));
		Assertions.assertEquals("v=1.5;", str("'v=' + 1.5 + ';';"));
		Assertions.assertEquals("z0z", str("'z' + (-0) + 'z';"));
		Assertions.assertEquals("v1e+21e", str("'v' + 1e21 + 'e';"));
		Assertions.assertEquals("n-7n", str("'n' + (-7) + 'n';"));
	}

	@Test
	public void testStringAndMixedMiddle() {
		Assertions.assertEquals("xyz", str("'x' + 'y' + 'z';"));
		Assertions.assertEquals("nnullm", str("'n' + null + 'm';"));
		Assertions.assertEquals("uundefinedv", str("'u' + undefined + 'v';"));
		Assertions.assertEquals("btruec", str("'b' + true + 'c';"));
	}

	@Test
	public void testObjectMiddleUsesDefaultHint() {
		Assertions.assertEquals("xOy", str("'x' + { toString: function () { return 'O'; } } + 'y';"));
		Assertions.assertEquals("a1b", str("'a' + { valueOf: function () { return 1; } } + 'b';"));
	}

	@Test
	public void testEvaluationOrder() {
		Object res = eval("""
			var log = [];
			var o = { valueOf: function () { log.push('v'); return 1; } };
			var s = 'a' + o + 'b';
			[log.join() === 'v', s].join('|');
			""");
		Assertions.assertEquals("true|a1b", String.valueOf(res));
	}

	@Test
	public void testNestedAndChained() {
		Assertions.assertEquals("a3b", str("'a' + (1 + 2) + 'b';"));
		Assertions.assertEquals("a1b", str("('a' + 1) + 'b';"));
		Assertions.assertEquals("a1b2", str("'a' + 1 + 'b' + 2;"));
		Assertions.assertEquals("0a0b", str("(0 + '') + 'a' + 0 + 'b';"));
	}

	@Test
	public void testSymbolThrowsTypeError() {
		Object res = eval("""
			var threw = false;
			try { 'a' + Symbol('s') + 'b'; } catch (e) { threw = e instanceof TypeError; }
			threw;
			""");
		Assertions.assertEquals(Boolean.TRUE, res);
	}

	@Test
	public void testLengthAfterConcat() {
		Assertions.assertEquals(Boolean.TRUE, eval("('Str' + 1 + 'ing').length === 7;"));
		Assertions.assertEquals(Boolean.TRUE, eval("('Str' + 1 + 'ing') === 'Str1ing';"));
	}
}
