package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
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

	@Test
	void namedFunctionExpressionNonStrictArrowAndNestedFnDoNotOverwriteBinding() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var ref1 = function SelfArrow() {
			  (() => { SelfArrow = 1; })();
			  return SelfArrow === ref1;
			};
			var ref2 = function SelfNestedExpr() {
			  (function() { SelfNestedExpr = 2; })();
			  return SelfNestedExpr === ref2;
			};
			var ref3 = function SelfNestedDecl() {
			  function inner() { SelfNestedDecl = 3; }
			  inner();
			  return SelfNestedDecl === ref3;
			};
			ref1() + ',' + ref2() + ',' + ref3();
			""");
		assertEquals("true,true,true", res);
	}

	@Test
	void namedFunctionExpressionStrictThrowsTypeErrorInBodyArrowNestedAndDirectEval() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			'use strict';
			function catchName(fn) {
			  try { fn(); return 'NO_THROW'; } catch (e) { return e.name; }
			}
			var rBody = catchName(function SelfBody() { SelfBody = 1; });
			var rArrow = catchName(function SelfArrow() { (() => { SelfArrow = 1; })(); });
			var rNested = catchName(function SelfNested() { (function() { SelfNested = 1; })(); });
			var rEval = catchName(function SelfEval() { eval('SelfEval = 1'); });
			var rCompound = catchName(function SelfComp() { SelfComp += 1; });
			var rInc = catchName(function SelfInc() { SelfInc++; });
			rBody + ',' + rArrow + ',' + rNested + ',' + rEval + ',' + rCompound + ',' + rInc;
			""");
		assertEquals("TypeError,TypeError,TypeError,TypeError,TypeError,TypeError", res);
	}

	@Test
	void directEvalInheritsFunctionLevelStrictnessWhileIndirectEvalDoesNot() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var rStrictFnEval = (function() {
			  'use strict';
			  var f = function InnerStrict() {
			    try { eval('InnerStrict = 1'); return 'NO_THROW'; } catch (e) { return e.name; }
			  };
			  return f();
			})();
			var rSloppyFnEval = (function() {
			  var f = function InnerSloppy() {
			    eval('InnerSloppy = 1');
			    return InnerSloppy === f;
			  };
			  return f();
			})();
			var rIndirect = (function() {
			  'use strict';
			  var gEval = eval;
			  var f = function IndirectName() {
			    gEval('IndirectName = 99');
			    return (IndirectName === f) + ':' + globalThis.IndirectName;
			  };
			  return f();
			})();
			rStrictFnEval + '|' + rSloppyFnEval + '|' + rIndirect;
			""");
		assertEquals("TypeError|true|true:99", res);
	}

	@Test
	void nonStrictSelfAssignmentEvaluatesRhsSideEffectsAndReturnsRhsValue() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var side = 0;
			function rhs() { side++; return 42; }
			var ref = function SelfRhs() {
			  var assignVal = (SelfRhs = rhs());
			  var compVal = (SelfRhs += ('' + rhs()));
			  return (SelfRhs === ref) + ':' + side + ':' + assignVal + ':' + (compVal === (ref + '42'));
			};
			ref();
			""");
		assertEquals("true:2:42:true", res);
	}

	@Test
	void shadowedNamedFunctionExpressionCanBeReassignedEvenInStrictMode() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			'use strict';
			var f1 = function dup(dup) { dup = 10; return dup; };
			var f2 = function dup() { var dup = 1; dup = 20; return dup; };
			var f3 = function dup() {
			  return (function(dup) { dup = 30; return dup; })(5) + ':' + (dup === f3);
			};
			f1(1) + ',' + f2() + ',' + f3();
			""");
		assertEquals("10,20,30:true", res);
	}

	@Test
	void commaExpressionAndIndirectEvalGlobalScope() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var x = 0;
			var v = (x += 1, x += 2, x * 10);
			var forSum = 0;
			for (var i = 0, j = 10; i < 3; i++, j--) {
			  forSum += i + j;
			}
			var indirectRes = (function() {
			  'use strict';
			  var localVar = 'local';
			  (0, eval)('var indirectGlobal = 777;');
			  var fn = function SelfIndirect() {
			    // indirect eval does NOT inherit strict mode or SelfIndirect immutable binding
			    (0, eval)('SelfIndirect = 888');
			    return (SelfIndirect === fn) + ':' + globalThis.SelfIndirect;
			  };
			  return ((0, eval)('this') === globalThis) + ':' + globalThis.indirectGlobal + ':' + fn();
			})();
			v + '|' + forSum + '|' + indirectRes;
			""");
		assertEquals("30|30|true:777:true:888", res);
	}

	@Test
	void unicodeEscapeInIdentifiers() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval(
		 "var \\u0061 = 10;\n"
		 + "var b\\u0062 = 20;\n"
		 + "var \\u{63} = 30;\n"
		 + "var err1 = 'ok', err2 = 'ok';\n"
		 + "try { eval('var \\\\u0030 = 1;'); } catch (e) { err1 = e.name; }\n"
		 + "try { eval('var \\\\u{110000} = 1;'); } catch (e) { err2 = e.name; }\n"
		 + "(a + bb + c) + '|' + err1 + '|' + err2;\n"
		);
		assertEquals("60|SyntaxError|SyntaxError", res);
	}

	@Test
	void invalidRegExpPatternAndFlagsThrowSyntaxError() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			function check(fn) {
			  try { fn(); return 'NO_THROW'; } catch (e) { return (e instanceof SyntaxError) + ':' + e.name; }
			}
			var r1 = check(function() { new RegExp('['); });
			var r2 = check(function() { new RegExp('a', 'z'); });
			var r3 = check(function() { new RegExp('a', 'gg'); });
			r1 + '|' + r2 + '|' + r3;
			""");
		assertEquals("true:SyntaxError|true:SyntaxError|true:SyntaxError", res);
	}

	@Test
	void missingMethodThrowsCatchableJsTypeError() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			function check(fn) {
			  try { fn(); return 'NO_THROW'; } catch (e) { return (e instanceof TypeError) + ':' + e.name; }
			}
			var r1 = check(function() { ({}).noSuchMethod(1); });
			var r2 = check(function() { Object.noSuchStaticMethod(); });
			var r3 = check(function() { 'abc'.noSuchStringMethod(); });
			r1 + '|' + r2 + '|' + r3;
			""");
		assertEquals("true:TypeError|true:TypeError|true:TypeError", res);
	}

	@Test
	void mongolianVowelSeparatorIsNotIdentifierPart() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("var r = 'ok'; try { eval('var\\u180Ea = 1;'); } catch (e) { r = e.name; } r;");
		assertEquals("SyntaxError", res);
	}

	@Test
	void definePropertyThrowsTypeErrorAndReadsDescriptorFieldsOnceInSpecOrder() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			function catchType(fn) {
			  try { fn(); return 'NO_THROW'; } catch (e) { return (e instanceof TypeError) + ':' + e.name; }
			}
			var r1 = catchType(function() { Object.defineProperty(42, 'a', {}); });
			var r2 = catchType(function() { Object.defineProperty({}, 'a', null); });
			var r3 = catchType(function() { Object.defineProperty({}, 'a', { get: null }); });
			var r4 = catchType(function() { Object.defineProperty({}, 'a', { value: 1, get: function(){} }); });
			var obj = {};
			Object.defineProperty(obj, 'x', { value: 1, writable: false, configurable: false });
			var r5 = catchType(function() { Object.defineProperty(obj, 'x', { value: 2 }); });

			// Single-read & ES5 §8.10.5 order check on non-configurable redefinition
			var log = [];
			var desc = {};
			Object.defineProperty(desc, 'enumerable', { get: function() { log.push('e'); return false; } });
			Object.defineProperty(desc, 'configurable', { get: function() { log.push('c'); return false; } });
			Object.defineProperty(desc, 'value', { get: function() { log.push('v'); return 1; } });
			Object.defineProperty(desc, 'writable', { get: function() { log.push('w'); return false; } });
			Object.defineProperty(obj, 'x', desc);

			// Inherited descriptor properties via prototype
			var protoDesc = { value: 99, enumerable: true, configurable: true, writable: true };
			var childDesc = Object.create(protoDesc);
			var target2 = {};
			Object.defineProperty(target2, 'p', childDesc);

			// Generic descriptor on non-configurable accessor must succeed
			var accObj = {};
			var g = function() { return 7; };
			Object.defineProperty(accObj, 'a', { get: g, enumerable: true, configurable: false });
			Object.defineProperty(accObj, 'a', { enumerable: true });

			r1 + '|' + r2 + '|' + r3 + '|' + r4 + '|' + r5 + '|' + log.join('') + '|' + target2.p + '|' + accObj.a;
			""");
		assertEquals("true:TypeError|true:TypeError|true:TypeError|true:TypeError|true:TypeError|ecvw|99|7", res);
	}

	@Test
	void deletedPropertyIsNotReportedByHasOwnOrInOperator() {
		JSContext ctx = new JSContext();
		Object res = ctx.eval("""
			var proto = { get: function() { return 1; } };
			delete proto.get;
			var child = Object.create(proto);
			child.value = 42;
			var obj = {};
			Object.defineProperty(obj, 'k', child);
			proto.hasOwnProperty('get') + ',' + ('get' in proto) + ',' + ('get' in child) + ',' + obj.k;
			""");
		assertEquals("false,false,false,42", res);
	}
}
