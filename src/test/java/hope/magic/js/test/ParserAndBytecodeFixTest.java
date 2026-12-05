package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSOps;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class ParserAndBytecodeFixTest {

	@Test
	void nonStrictUndefinedAssignmentDoesNotThrowSyntaxError() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("undefined = 5; typeof undefined;");
		assertEquals("undefined", res);
	}

	@Test
	void invalidAssignmentAndUpdateTargetsThrowSyntaxError() {
		JSContext ctx = new JSContext();
		assertEquals("SyntaxError", ctx.eval("var r='ok'; try { eval('(1 ^ 2) = 1;'); } catch (e) { r = e.name; } r;"));
		assertEquals("SyntaxError", ctx.eval("var r='ok'; try { eval('foo()++;'); } catch (e) { r = e.name; } r;"));
	}

	@Test
	void objectSetterWithSameNameAsOuterVarDoesNotCorruptSlot0() {
		// Minimal reproducer from test262 built-ins/RegExp/prototype/Symbol.split/str-set-lastindex-match.js
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var lastIndex = 0;
			var indices = '';
			var fakeRe = {
			  set lastIndex(val) {
			    lastIndex = val;
			    indices += val + ',';
			  },
			  get lastIndex() {
			    return lastIndex;
			  }
			};
			fakeRe.lastIndex = 1;
			fakeRe.lastIndex = 2;
			indices + '|' + lastIndex;
			""");
		assertEquals("1,2,|2", res);
	}

	@Test
	void namedFunctionExpressionSelfAssignmentDoesNotCorruptSlot0() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var out = '';
			var f = function self(v) {
			  self = v;
			  out += typeof self;
			  return out;
			};
			f(42);
			""");
		assertEquals("function", res);
	}
}
