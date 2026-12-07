package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4e: RegExp Unicode property escapes（ES2023 §22.2.1 UnicodeMatchProperty）。
 *
 * <p>覆盖：属性名/值校验（大小写敏感、拒绝非 ES 属性）、GC 长名/短码/别名、binary property
 * 别名、Script/Script_Extensions 别名、非 unicode 模式下的 IdentityEscape 语义，以及
 * parse-time 早期错误。</p>
 */
public class Phase4UnicodePropertyEscapesTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testGeneralCategory() {
		JSContext cx = new JSContext();
		assertEquals("true", eval(cx, "/\\p{Lu}/u.test('A')"));
		assertEquals("true", eval(cx, "/\\p{Uppercase_Letter}/u.test('A')"));
		assertEquals("false", eval(cx, "/\\p{Uppercase_Letter}/u.test('a')"));
		assertEquals("true/true", eval(cx, "/\\p{LC}/u.test('A') + '/' + /\\p{LC}/u.test('a')"));
		assertEquals("true", eval(cx, "/\\p{Letter}/u.test('x')"));
		assertEquals("true", eval(cx, "/\\p{digit}/u.test('7')"));
		assertEquals("true", eval(cx, "/\\p{General_Category=Decimal_Number}/u.test('7')"));
	}

	@Test
	void testBinaryProperties() {
		JSContext cx = new JSContext();
		assertEquals("true/false", eval(cx, "/\\p{ASCII}/u.test('a') + '/' + /\\p{ASCII}/u.test('\\u00e9')"));
		assertEquals("true/true", eval(cx, "/\\p{Hex}/u.test('f') + '/' + /\\p{Hex_Digit}/u.test('f')"));
		assertEquals("true/false", eval(cx, "/\\p{ASCII_Hex_Digit}/u.test('F') + '/' + /\\p{ASCII_Hex_Digit}/u.test('g')"));
		assertEquals("true/false", eval(cx, "/\\p{Alphabetic}/u.test('\\u00e9') + '/' + /\\p{Alpha}/u.test('1')"));
		assertEquals("true/false", eval(cx, "/\\p{Any}/u.test('x') + '/' + /\\P{Any}/u.test('x')"));
		assertEquals("true", eval(cx, "/\\p{Assigned}/u.test('a')"));
		assertEquals("true", eval(cx, "/\\P{ASCII}/u.test('\\u00e9')"));
	}

	@Test
	void testScriptAndExtensions() {
		JSContext cx = new JSContext();
		assertEquals("true", eval(cx, "/\\p{Script=Greek}/u.test('\\u03b1')"));
		assertEquals("true", eval(cx, "/\\p{Script=Grek}/u.test('\\u03b1')"));
		assertEquals("true", eval(cx, "/\\p{sc=Latin}/u.test('a')"));
		assertEquals("true", eval(cx, "/\\p{Script_Extensions=Greek}/u.test('\\u03b1')"));
		assertEquals("true", eval(cx, "/\\p{scx=Grek}/u.test('\\u03b1')"));
		assertEquals("true/true", eval(cx, "/\\p{Script=Unknown}/u.test('\\u0378') + '/' + /\\p{Script_Extensions=Unknown}/u.test('\\u0378')"));
	}

	@Test
	void testInvalidNamesAreRejected() {
		JSContext cx = new JSContext();
		String[] invalid = {
			"/\\p{ASCII=F}/u;", "/\\p{ASCII=Invalid}/u;", "/\\p{General_Category}/u;", "/\\p{Script}/u;",
			"/\\p{InAdlam}/u;", "/\\p{IsGreek}/u;", "/\\p{}/u;", "/\\p{lo}/u;", "/\\p{Alpha=Yes}/u;",
			"/\\p{Block=Adlam}/u;", "/\\p{Hyphen}/u;", "/\\p{Other_Alphabetic}/u;", "/\\p{alpha}/u;",
		};
		for (String src : invalid) {
			try {
				cx.eval(src);
				fail("expected parse-time SyntaxError for " + src);
			} catch (RuntimeException e) {
				assertTrue(String.valueOf(e.getMessage()).contains("SyntaxError"), "for " + src + " -> " + e.getMessage());
			}
		}
	}

	@Test
	void testNonUnicodeModeIdentityEscape() {
		JSContext cx = new JSContext();
		// 无 u/v 标志时 \p 是 IdentityEscape，整个模式匹配字面量 "p{L}"
		assertEquals("true", eval(cx, "/\\p{L}/.test('p{L}')"));
		assertEquals("false", eval(cx, "/\\p{L}/.test('A')"));
	}

	@Test
	void testPropertyEscapesInCharacterClass() {
		JSContext cx = new JSContext();
		assertEquals("true", eval(cx, "/[\\p{Hex}\\P{Hex}]/u.test('\\uD834\\uDF06')"));
		assertEquals("true", eval(cx, "/[^\\p{ASCII}]/u.test('\\u00e9')"));
	}
}
