package hope.magic.js.test;

import hope.magic.js.compiler.JSCompiler;
import hope.magic.js.runtime.*;
import org.junit.jupiter.api.*;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class JSCompilerBugTest {

	@Test
	public void testBinaryComparisonAndLogicalTypeInference() {
		JSContext cx = new JSContext();
		assertEquals("boolean", cx.eval("let b = 1 < 2; typeof b;"));
		assertEquals(true, cx.eval("let b2 = 1 < 2; b2 === true;"));
		assertEquals(true, cx.eval("let c = (1 === 1); c === true;"));
		assertEquals(4294967295.0, ((Number) cx.eval("let u = (-1 >>> 0); u;")).doubleValue());
		assertTrue(Double.isNaN(((Number) cx.eval("let m = 5; let z = 0; let r = m % z; r;")).doubleValue()));
		assertEquals(true, cx.eval("let obj = { ok: 1 < 2 }; obj.ok;"));
		assertEquals(true, cx.eval("let arr = [1 < 2, 3 > 4]; arr[0] === true && arr[1] === false;"));
		assertEquals(1.8e19, ((Number) cx.eval("let big = 9000000000000000000 + 9000000000000000000; big;")).doubleValue(), 1e15);
		assertEquals(true, cx.eval("let cmp = 5000000000 < 6000000000; cmp === true;"));
		assertTrue(Double.isNaN(((Number) cx.eval("let lm = 5000000000 % 0; lm;")).doubleValue()));
	}

	@Test
	public void testLiteralNegativeZeroLargeDoubleAndUnaryInference() {
		JSContext cx = new JSContext();
		assertEquals(Double.NEGATIVE_INFINITY, ((Number) cx.eval("let nz = -0.0; 1 / nz;")).doubleValue());
		assertEquals(1e20, ((Number) cx.eval("let big = 1e20; big;")).doubleValue());
		assertEquals(Double.NEGATIVE_INFINITY, ((Number) cx.eval("let x = 0; let y = -x; 1 / y;")).doubleValue());
		assertEquals(2147483648.0, ((Number) cx.eval("let mn = -2147483648; let negMn = -mn; negMn;")).doubleValue());
		assertEquals(1.5, ((Number) cx.eval("let o = { a: 1.5 }; let y = o.a++; y;")).doubleValue());
		assertEquals(false, cx.eval("let o2 = { a: 1.5 }; (o2.a++ === 1);"));
		assertTrue(Double.isNaN(((Number) cx.eval("let o3 = { a: 'abc' }; let y3 = o3.a++; y3;")).doubleValue()));
	}

	@Test
	public void testModuloZeroEqualitySpecialization() {
		JSContext cx = new JSContext();
		assertEquals(false, cx.eval("let x = 2.5; x % 2 === 0;"));
		assertEquals(false, cx.eval("let y = NaN; y % 2 === 0;"));
		assertEquals(false, cx.eval("let z = Infinity; z % 2 === 0;"));
		assertEquals(false, cx.eval("let a = 4; a % 2.2 === 0;"));
		assertEquals(false, cx.eval("let b = 2; b % 4294967297 === 0;"));
	}

	@Test
	public void testIntAndDoubleArithmeticCoercion() {
		JSContext cx = new JSContext();
		assertEquals(0.0, ((Number) cx.eval("(1 / 0) | 0;")).doubleValue());
		assertEquals(0.0, ((Number) cx.eval("(5 % 0) | 0;")).doubleValue());
		assertEquals(11.0, ((Number) cx.eval("(5.5 / 0.5) | 0;")).doubleValue());
		assertEquals(0.0, ((Number) cx.eval("(5.5 % 2.5) | 0;")).doubleValue());
		assertEquals(12.0, ((Number) cx.eval("('1' + '2') | 0;")).doubleValue());
		assertEquals(3.0, ((Number) cx.eval("(1.5 + 1.5) | 0;")).doubleValue());
		assertEquals(3.0, ((Number) cx.eval("(1.5 * 2) | 0;")).doubleValue());
		assertEquals(2.0, ((Number) cx.eval("(5.2 - 2.8) | 0;")).doubleValue());
		assertEquals(-3.0, ((Number) cx.eval("-(1.5 + 1.5) | 0;")).doubleValue());
		assertEquals(12.0, ((Number) cx.eval("+('1' + '2');")).doubleValue());
		assertEquals(-12.0, ((Number) cx.eval("-('1' + '2');")).doubleValue());
		assertEquals(24.0, ((Number) cx.eval("('1' + '2') * 2;")).doubleValue());
		assertEquals(12345.0, ((Number) cx.eval("+(1 + ('2' + '3') + 4 + 5);")).doubleValue());
	}

	@Test
	public void testMathRoundEdgeCasesAndShadowedMath() {
		JSContext cx = new JSContext();
		assertTrue(Double.isNaN(((Number) cx.eval("Math.round(NaN);")).doubleValue()));
		assertEquals(Double.POSITIVE_INFINITY, ((Number) cx.eval("Math.round(Infinity);")).doubleValue());
		assertEquals(Double.NEGATIVE_INFINITY, ((Number) cx.eval("Math.round(-Infinity);")).doubleValue());
		assertEquals(Double.NEGATIVE_INFINITY, ((Number) cx.eval("1 / Math.round(-0.2);")).doubleValue());
		assertEquals(Double.NEGATIVE_INFINITY, ((Number) cx.eval("1 / Math.round(-0.5);")).doubleValue());
		assertEquals(1e20, ((Number) cx.eval("Math.round(1e20);")).doubleValue());
		assertEquals(0.0, ((Number) cx.eval("Math.round(0.49999999999999994);")).doubleValue());
		assertEquals(105.0, ((Number) cx.eval("""
			function useShadowedMath() {
				let Math = { abs: (v) => v + 100 };
				return () => Math.abs(5);
			}
			useShadowedMath()();
		""")).doubleValue());
		assertEquals(105.0, ((Number) cx.eval("""
			function useParamMath(Math) {
				return Math.abs(5);
			}
			useParamMath({ abs: (v) => v + 100 });
		""")).doubleValue());
	}

	@Test
	public void testPreScanHoistingAndVerifySafety() {
		JSContext cx = new JSContext();
		assertEquals("hello", cx.eval("""
			function dupVar() {
				var x = 'hello';
				var r = x;
				var x = 1;
				return r;
			}
			dupVar();
		"""));
		assertEquals(JSUndefined.INSTANCE, cx.eval("""
			function condVar(flag) {
				if (flag) {
					var x = 5;
				}
				return x;
			}
			condVar(false);
		"""));
		assertEquals(10.0, ((Number) cx.eval("""
			function varAndFunc() {
				var f = 10;
				function f() { return 42; }
				return f;
			}
			varAndFunc();
		""")).doubleValue());
		assertEquals(true, cx.eval("""
			var r = foo();
			var foo = 10;
			function foo() { return 42; }
			r === 42 && foo === 10;
		"""));
		assertEquals("undefined", cx.eval("""
			function condClass(flag) {
				if (flag) {
					class C { m() { return 7; } }
				}
				return typeof C;
			}
			condClass(false);
		"""));
		assertEquals(42.0, ((Number) cx.eval("""
			function paramCapturedVar(p) {
				var p;
				return () => p;
			}
			paramCapturedVar(42)();
		""")).doubleValue());
		assertEquals("str", cx.eval("""
			function assignInCall() {
				let i = 0;
				function take(v) { return v; }
				take(i = 'str');
				return i;
			}
			assignInCall();
		"""));
		assertEquals("str", cx.eval("""
			function assignInReturn() {
				let j = 0;
				return (j = 'str');
			}
			assignInReturn();
		"""));
		assertEquals(2147483648.0, ((Number) cx.eval("""
			function twoLoops() {
				for (var i = 0; i < 5; i++) {}
				i = 2147483647;
				i++;
				return i;
			}
			twoLoops();
		""")).doubleValue());
	}

	@Test
	public void testTryFinallyBreakContinueReturnAndCatchCapture() {
		JSContext cx = new JSContext();
		assertEquals(true, cx.eval("""
			let cleaned = false;
			for (let i = 0; i < 3; i++) {
				try {
					if (i === 1) break;
				} finally {
					cleaned = true;
				}
			}
			cleaned;
		"""));
		assertEquals(3.0, ((Number) cx.eval("""
			let count = 0;
			for (let i = 0; i < 3; i++) {
				try {
					if (i === 1) continue;
				} finally {
					count++;
				}
			}
			count;
		""")).doubleValue());
		assertEquals(true, cx.eval("""
			let swCleaned = false;
			switch (1) {
				case 1:
					try {
						break;
					} finally {
						swCleaned = true;
					}
			}
			swCleaned;
		"""));
		assertEquals(false, cx.eval("""
			let caught = false;
			function f() {
				try {
					return 1;
				} catch (e) {
					caught = true;
				} finally {
					throw 'err';
				}
			}
			try { f(); } catch (outer) {}
			caught;
		"""));
		assertEquals(1.0, ((Number) cx.eval("""
			let finCount = 0;
			function f2() {
				try {
					return 1;
				} finally {
					finCount++;
					throw 'err';
				}
			}
			try { f2(); } catch (outer) {}
			finCount;
		""")).doubleValue());
		assertEquals("boom", cx.eval("""
			function capCatch() {
				try {
					throw 'boom';
				} catch (e) {
					return () => e;
				}
			}
			capCatch()();
		"""));
	}

	@Test
	public void testClosuresForInEvalArgumentsAndSelfRecursion() {
		JSContext cx = new JSContext();
		assertEquals("a", cx.eval("""
			for (var k in { a: 1 }) {
				var fn = () => k;
			}
			fn();
		"""));
		assertEquals("a", cx.eval("""
			var g = 'init';
			function writeGlobal() {
				for (g in { a: 1 }) {}
			}
			writeGlobal();
			g;
		"""));
		assertEquals(99.0, ((Number) cx.eval("""
			var gvEval = 99;
			function outerEval() {
				return function innerEval() {
					return eval('gvEval');
				};
			}
			outerEval()();
		""")).doubleValue());
		assertEquals("x", cx.eval("""
			for (var v of ['x']) {
				var fnOf = () => v;
			}
			fnOf();
		"""));
		assertEquals(77.0, ((Number) cx.eval("""
			function f(f) {
				return f();
			}
			f(() => 77);
		""")).doubleValue());
		assertEquals(88.0, ((Number) cx.eval("""
			function g() {
				var g = () => 88;
				return g();
			}
			g();
		""")).doubleValue());
		assertEquals(true, cx.eval("""
			let fact = function self() {
				return self === fact;
			};
			fact();
		"""));
		assertEquals("object", cx.eval("""
			function hasArgTypeof() {
				return typeof arguments;
			}
			hasArgTypeof();
		"""));
	}

	@Test
	public void testAsyncNumericMethodObjectDupKeysSuperAndLoopNewExpr() {
		JSContext cx = new JSContext();
		Object asyncRes = cx.eval("""
			async function getNum() {
				return 42;
			}
			async function caller() {
				let pr = getNum();
				return await pr;
			}
			await caller();
		""");
		assertEquals(42.0, ((Number) asyncRes).doubleValue());

		assertEquals("1200", cx.eval("""
			function sneaky(x) {
				let d = x * 1;
				let z = x + 0;
				if (z > 0) return z + 0;
				return 0;
			}
			sneaky('12');
		"""));
		assertEquals("hello", cx.eval("let o = { a: 1, a: 'hello' }; o.a;"));
		assertEquals(3.0, ((Number) cx.eval("let o2 = { a: 1, a: 2, a: 3 }; o2.a;")).doubleValue());
		assertEquals(30.0, ((Number) cx.eval("""
			class Base {
				val() { return 10; }
			}
			class Sub extends Base {
				val() { return super.val() * 3; }
			}
			(new Sub()).val();
		""")).doubleValue());
		assertEquals(5.0, ((Number) cx.eval("""
			let gv = 1;
			function Mut() { gv = 2; }
			let sum = 0;
			for (let i = 0; i < 3; i++) {
				sum += gv;
				new Mut();
			}
			sum;
		""")).doubleValue());
	}

	@Test
	public void testLetConstBlockScopeAndForLoopClosure() {
		JSContext cx = new JSContext();
		assertEquals("outer:10|inner1:20|inner2:30", cx.eval("""
			function blockScope() {
				let x = 'outer';
				const c = 10;
				let fns = [];
				{
					let x = 'inner1';
					const c = 20;
					fns.push(() => x + ':' + c);
				}
				{
					let x = 'inner2';
					const c = 30;
					fns.push(() => x + ':' + c);
				}
				return x + ':' + c + '|' + fns[0]() + '|' + fns[1]();
			}
			blockScope();
		"""));

		assertThrows(RuntimeException.class, () -> cx.eval("""
			function reassignConst() {
				const k = 1;
				k = 2;
				return k;
			}
			reassignConst();
		"""));

		assertEquals("0,1,2", cx.eval("""
			function loopClosures() {
				let fns = [];
				for (let i = 0; i < 3; i++) {
					fns.push(() => i);
				}
				return fns[0]() + ',' + fns[1]() + ',' + fns[2]();
			}
			loopClosures();
		"""));

		assertEquals("0,11,22|10,20,30", cx.eval("""
			function loopBodyLetAndForOfConst() {
				let a = [];
				for (let i = 0; i < 3; i++) {
					let j = i * 10;
					a.push(() => i + j);
				}
				let b = [];
				for (const v of [10, 20, 30]) {
					b.push(() => v);
				}
				return a.map(f => f()).join(',') + '|' + b.map(f => f()).join(',');
			}
			loopBodyLetAndForOfConst();
		"""));

		assertEquals("0,1,2", cx.eval("""
			let topFns = [];
			for (let i = 0; i < 3; i++) {
				topFns.push(() => i);
			}
			topFns[0]() + ',' + topFns[1]() + ',' + topFns[2]();
		"""));
	}

	@Test
	public void testLoopHoistingWithGetterAndValueOf() {
		JSContext cx = new JSContext();
		assertEquals(35.0, ((Number) cx.eval("""
			let gGetter = 1;
			let holder = {
				get prop() {
					gGetter = 2;
					return 10;
				}
			};
			let sumGetter = 0;
			for (let i = 0; i < 3; i++) {
				sumGetter += gGetter + holder.prop;
			}
			sumGetter;
		""")).doubleValue());

		assertEquals(35.0, ((Number) cx.eval("""
			let gVal = 1;
			let weird = {
				valueOf() {
					gVal = 2;
					return 10;
				}
			};
			let sumVal = 0;
			for (let i = 0; i < 3; i++) {
				sumVal += gVal + (weird + 0);
			}
			sumVal;
		""")).doubleValue());

		assertEquals(35.0, ((Number) cx.eval("""
			let gIdx = 1;
			let dict = { k: 10 };
			let keyObj = {
				toString() {
					gIdx = 2;
					return 'k';
				}
			};
			let sumIdx = 0;
			for (let i = 0; i < 3; i++) {
				sumIdx += gIdx + dict[keyObj];
			}
			sumIdx;
		""")).doubleValue());
	}

	@Test
	public void testBalancedDoubleAddCancellationPrecision() {
		JSContext cx = new JSContext();
		assertEquals(2.0, ((Number) cx.eval("""
			function sumLeftToRightCancelFirst() {
				let a = 1.0;
				let b = 1e20;
				let c = -1e20;
				let d = 2.0;
				return a + b + c + d;
			}
			sumLeftToRightCancelFirst();
		""")).doubleValue());

		assertEquals(0.0, ((Number) cx.eval("""
			function sumLeftToRightSwallow() {
				let a = 1.0;
				let b = 2.0;
				let c = 1e20;
				let d = -1e20;
				return a + b + c + d;
			}
			sumLeftToRightSwallow();
		""")).doubleValue());

		assertEquals(2.0, ((Number) cx.eval("""
			function add4Numeric(a, b, c, d) {
				let x = +a;
				return x + b + c + d;
			}
			add4Numeric(1, 1e20, -1e20, 2);
		""")).doubleValue());

		assertEquals(0.0, ((Number) cx.eval("""
			function add4NumericSwallow(a, b, c, d) {
				let x = +a;
				return x + b + c + d;
			}
			add4NumericSwallow(1, 2, 1e20, -1e20);
		""")).doubleValue());
	}

	@Test
	public void testUnboxedPropertyIncDecAndCompoundAssign() {
		JSContext cx = new JSContext();

		assertEquals(64.0, ((Number) cx.eval("""
			function testProps() {
				let o = { a: 10, b: 1.5, c: 8, d: -8, s: "hi" };
				let p1 = o.a++;
				let p2 = ++o.a;
				let p3 = o.b--;
				let p4 = --o.b;
				o.a -= 2;
				o.a *= 3;
				o.a /= 2;
				o.a %= 10;
				o.c |= 3;
				o.c &= 9;
				o.c ^= 2;
				o.c <<= 1;
				o.d >>= 1;
				o.d >>>= 28;
				o["a"]++;
				o["b"] *= 2;
				o.s += 1;
				if (o.s !== "hi1") return -1;
				let k = (o.a -= 1);
				return p1 + p2 + p3 + p4 + o.a + o.b + o.c + o.d + (k - o.a);
			}
			testProps();
		""")).doubleValue());

		assertEquals(50.0, ((Number) cx.eval("""
			function testAccessorIncDec() {
				let backing = 10;
				let calls = 0;
				let o = {};
				Object.defineProperty(o, "v", {
					get() { calls++; return backing; },
					set(val) { backing = val; }
				});
				let r1 = o.v++;
				let r2 = ++o.v;
				o.v *= 2;
				return r1 + r2 + o.v + calls;
			}
			testAccessorIncDec();
		""")).doubleValue());

		assertEquals(29.5, ((Number) cx.eval("""
			function testArrayAndNegativeIndexIncDec() {
				let arr = [1, 2.5, 3];
				arr[-1] = 10;
				let i = 0;
				let a = arr[i++];
				let b = ++arr[i];
				arr[2]--;
				let k = 0;
				arr[k]++;
				let c = arr[-1]++;
				let d = arr[-1];
				return a + b + arr[2] + c + d + arr[0];
			}
			testArrayAndNegativeIndexIncDec();
		""")).doubleValue());
	}

	@Test
	public void testUnboxedPropEqCopyAndIndexAccess() {
		JSContext cx = new JSContext();

		assertEquals(1.0, ((Number) cx.eval("""
			var GLOBAL_TWO = 2;
			var GLOBAL_LIMIT = 4;
			function checkCompare() {
				let o = { n: 2, nul: null, s: "2", obj: { valueOf() { return 2; } } };
				if (!(o.n == GLOBAL_TWO)) return -1;
				if (!(GLOBAL_TWO === o.n)) return -2;
				if (!(o.n == 2 && 2 === o.n)) return -3;
				if (o.n === "2" || !(o.n == "2")) return -4;
				if (!(o.n == o.obj) || (o.n === o.obj)) return -5;
				if (o.nul == 0 || o.nul === 0 || !(o.nul == null)) return -6;
				if (o.missing == 0 || !(o.missing == undefined)) return -7;
				let acc = {};
				Object.defineProperty(acc, "n", { get() { return 2; } });
				if (!(acc.n == GLOBAL_TWO && GLOBAL_TWO === acc.n)) return -8;
				let localNum = 1 + 1;
				if (!(o.n === localNum && localNum == o.n)) return -9;
				return 1;
			}
			checkCompare();
		""")).doubleValue());

		assertEquals(1.0, ((Number) cx.eval("""
			function checkCopyAndIndex(flag) {
				let dst = { cur: null, a1: 0, extra: null };
				let src1 = { id: 1.5, tag: "ok" };
				let src2 = { extra: 2, id: 2 };
				dst.cur = src1.id;
				if (dst.cur !== 1.5) return -1;
				dst.cur = src2.id;
				if (dst.cur !== 2) return -2;
				dst.cur = src1.tag;
				if (dst.cur !== "ok") return -3;
				dst.cur = src1["id"];
				if (dst.cur !== 1.5) return -4;

				let arr = new Array(GLOBAL_LIMIT);
				if (flag) {
					for (var i = 0; i < GLOBAL_LIMIT; i++) {
						src2.id = i + 10.5;
						arr[i] = src2.id;
					}
				}
				dst.a1 = arr[2];
				if (dst.a1 !== 12.5) return -5;

				let blocks = ["b0", "b1", "b2", "b3"];
				blocks["1.5"] = "frac";
				let pkt = { idx: 2 };
				if (blocks[pkt.idx] !== "b2") return -6;
				pkt.idx = 1.5;
				if (blocks[pkt.idx] !== "frac") return -7;

				let sparse = new Array(3);
				sparse[0] = 10;
				sparse[2] = 30;
				let idx = 1;
				dst.a1 = sparse[idx];
				if (dst.a1 !== undefined) return -8;
				dst.a1 = sparse[2];
				if (dst.a1 !== 30) return -9;
				return 1;
			}
			checkCopyAndIndex(true);
		""")).doubleValue());
	}

	@Test
	public void testUnboxedDualPropRelationalCompare() {
		JSContext cx = new JSContext();

		assertEquals(1.0, ((Number) cx.eval("""
			function testDoubleAndSpecialNumbers() {
				let a = { p: 3, z: -0, nan: NaN };
				let b = { p: 2, z: 0, eq: 3, nan: 1 };
				if (!(a.p > b.p && b.p < a.p)) return -1;
				if (a.p <= b.p || b.p >= a.p) return -2;
				if (!(a.p >= b.eq && a.p <= b.eq)) return -3;
				if (a.z < b.z || a.z > b.z || !(a.z <= b.z) || !(a.z >= b.z)) return -4;
				if (a.nan < b.nan || a.nan <= b.nan || a.nan > b.nan || a.nan >= b.nan) return -5;
				let r1 = a.p > b.p;
				let r2 = a.p < b.p;
				if (r1 !== true || r2 !== false) return -6;
				let nested = { inner: { val: 5 } };
				if (!(nested.inner.val > a.p && a.p < nested.inner.val)) return -7;
				return 1;
			}
			testDoubleAndSpecialNumbers();
		""")).doubleValue());

		assertEquals(1.0, ((Number) cx.eval("""
			function testStringsMixedNullObjAndPoly() {
				let s1 = { v: "b", ten: "10", eq: "a" };
				let s2 = { v: "a", two: "2", eq: "a" };
				if (!(s1.v > s2.v && s2.v < s1.v)) return -1;
				if (s1.ten > s2.two) return -2;
				if (!(s2.eq <= s1.eq && s1.eq >= s2.eq)) return -3;

				let n = { v: 2, nul: null, undef: undefined };
				let m = { s10: "10", sabc: "abc", vo: { valueOf() { return 5; } } };
				if (!(n.v < m.s10 && m.s10 > n.v)) return -4;
				if (n.v < m.sabc || n.v > m.sabc || n.v <= m.sabc || n.v >= m.sabc) return -5;
				if (!(n.v > n.nul) || n.v < n.nul) return -6;
				if (n.v < n.undef || n.v > n.undef || n.v <= n.undef || n.v >= n.undef) return -7;
				if (!(n.v < m.vo && m.vo > n.v)) return -8;

				let acc = {};
				Object.defineProperty(acc, "v", { get() { return 9; } });
				if (!(acc.v > n.v && n.v < acc.v)) return -9;

				// Polymorphic shape & type transitions across calls
				function cmp(x, y) { return x.k > y.k; }
				let p1 = { k: 5 };
				let p2 = { pad: 1, k: 3 };
				let p3 = { k: "z" };
				if (!cmp(p1, p2)) return -10;
				if (!cmp(p3, s2)) {
					let p4 = { k: "a" };
					if (!cmp(p3, p4)) return -11;
				}
				p2.k = 10;
				if (cmp(p1, p2)) return -12;
				p1.k = null;
				if (cmp(p1, p2)) return -13;
				p1.k = 20;
				if (!cmp(p1, p2)) return -14;
				return 1;
			}
			testStringsMixedNullObjAndPoly();
		""")).doubleValue());

		assertEquals("getA,sideEffect", cx.eval("""
			function testEvalOrderWithCallRhs() {
				let log = [];
				let a = {};
				Object.defineProperty(a, "p", {
					get() { log.push("getA"); return 10; }
				});
				function sideEffect() {
					log.push("sideEffect");
					return { q: 5 };
				}
				let res = a.p > sideEffect().q;
				if (!res) return "badRes";
				return log.join(",");
			}
			testEvalOrderWithCallRhs();
		"""));
	}

	@Test
	public void testFlatPolyProtoInvokeInvalidationAndIndexSlowPaths() {
		JSContext cx = new JSContext();

		assertEquals(1.0, ((Number) cx.eval("""
			function T0(v) { this.v = v; }
			T0.prototype.run = function(x) { return this.v + x + 1; };
			function T1(v) { this.v = v; }
			T1.prototype.run = function(x) { return this.v + x + 2; };
			function T2(v) { this.v = v; }
			T2.prototype.run = function(x) { return this.v + x + 3; };
			function T3(v) { this.v = v; }
			T3.prototype.run = function(x) { return this.v + x + 4; };
			function T4(v) { this.v = v; }
			T4.prototype.run = function(x) { return this.v + x + 5; };

			function dispatch(obj, x) {
				return obj.run(x);
			}

			let objs = [new T0(10), new T1(10), new T2(10), new T3(10), new T4(10)];
			let sum = 0;
			for (let r = 0; r < 20; r++) {
				for (let i = 0; i < objs.length; i++) {
					sum += dispatch(objs[i], 1);
				}
			}
			// Per round: 12+13+14+15+16 = 70 -> 20 rounds = 1400
			if (sum !== 1400) return -1;

			// Mutate T2.prototype.run to verify SwitchPoint invalidation and clean relink
			T2.prototype.run = function(x) { return this.v + x + 100; };
			if (dispatch(objs[2], 1) !== 111) return -2;
			if (dispatch(objs[0], 1) !== 12) return -3;

			// Mixed receivers: plain object own method + Object.create(proto) + constructors
			let proto = { run(x) { return this.v + x + 20; } };
			let derived = Object.create(proto);
			derived.v = 10;
			let plainOwn = { v: 10, run(x) { return this.v + x + 30; } };
			if (dispatch(derived, 1) !== 31) return -4;
			if (dispatch(plainOwn, 1) !== 41) return -5;
			if (dispatch(objs[4], 1) !== 16) return -6;

			// JSIndexOps.getIndex/setIndex slow paths (JSObject, negative key, float key, JSArray)
			function setIdx(t, k, v) { t[k] = v; }
			function getIdx(t, k) { return t[k]; }
			let arr = [1, 2];
			let obj = {};
			setIdx(arr, 1, 9);
			setIdx(arr, -1, 77);
			setIdx(arr, "1.5", 88);
			setIdx(obj, 0, 5);
			setIdx(obj, "foo", 6);
			setIdx(obj, -2, 7);
			if (getIdx(arr, 1) !== 9 || getIdx(arr, -1) !== 77 || getIdx(arr, 1.5) !== 88) return -7;
			if (getIdx(obj, 0) !== 5 || getIdx(obj, "foo") !== 6 || getIdx(obj, -2) !== 7) return -8;
			return 1;
		""")).doubleValue());
	}

	@Test
	public void testDeCastDoubleAsIntAndRawCopy() {
		JSContext cx = new JSContext();

		assertEquals(1.0, ((Number) cx.eval("""
			function bitOr(o) {
				return o.x | 0;
			}
			// Same-offset polymorphic + distinct-offset polymorphic (tableSwitch / buildFlatPolySwitchInt)
			let a = { x: 0xFFFFFFFF }; // 4294967295 -> ToInt32 = -1
			let b = { pad: 1, x: -5.9 }; // -> -5
			let c = { p1: 1, p2: 2, x: 4294967296 + 7 }; // > 2^31 -> ToInt32 = 7
			let d = { p1: 1, p2: 2, p3: 3, x: NaN }; // -> 0
			for (let i = 0; i < 10; i++) {
				if (bitOr(a) !== -1) return -1;
				if (bitOr(b) !== -5) return -2;
				if (bitOr(c) !== 7) return -3;
				if (bitOr(d) !== 0) return -4;
			}

			// Copy raw 64-bit double bits across in-object slots (preserving -0.0 and NaN)
			let src = { v: -0, nanVal: NaN, normal: 3.25 };
			let dst = { a: 1, b: 2, c: 3 };
			for (let i = 0; i < 10; i++) {
				dst.a = src.v;
				dst.b = src.nanVal;
				dst.c = src.normal;
			}
			if (!Object.is(dst.a, -0)) return -5;
			if (!Number.isNaN(dst.b)) return -6;
			if (dst.c !== 3.25) return -7;
			return 1;
		""")).doubleValue());
	}

	@Test
	void testBlockLocalNumericMemberInitPromotionAndEscapeSafety() throws Exception {
		JSContext cx = new JSContext();

		assertEquals(1.0, ((Number) cx.eval("""
			function pick(obj, dst, arr) {
				if (obj != null) {
					var count = obj.a1;
					if (count < 4) {
						dst.a1 = arr[count];
						obj.a1 = count + 1;
						return obj.a1;
					}
					return -10;
				}
				return -20;
			}
			let arr = [10, 20, 30, 40];
			let dst = { a1: 0 };
			let obj = { a1: 0 };
			for (let i = 0; i < 4; i++) {
				let next = pick(obj, dst, arr);
				if (next !== i + 1) return -1;
				if (dst.a1 !== (i + 1) * 10) return -2;
			}
			if (pick(obj, dst, arr) !== -10) return -3;
			if (pick(null, dst, arr) !== -20) return -4;
			if (pick({ a1: NaN }, dst, arr) !== -10) return -5;

			// Boundary: escaping local read from property must NOT be coerced to double
			function escapeCheck(o) {
				if (o != null) {
					var x = o.p;
					return typeof x + ":" + (x === null) + ":" + String(x);
				}
				return "none";
			}
			if (escapeCheck({ p: null }) !== "object:true:null") return -6;
			if (escapeCheck({ p: "abc" }) !== "string:false:abc") return -7;
			if (escapeCheck({}) !== "undefined:false:undefined") return -8;
			return 1;
		""")).doubleValue());
	}

	@Test
	void testGlobalSlotSwitchPointFoldingAndInvalidation() throws Throwable {
		JSContext cx = new JSContext();
		assertEquals(1.0, ((Number) cx.eval("""
			var G = 42;
			function readG() {
				return G;
			}
			let sum = 0;
			for (let i = 0; i < 200; i++) {
				sum += readG();
			}
			if (sum !== 8400) return -1;

			// Mutate via direct assignment
			G = 99;
			if (readG() !== 99) return -2;

			// Mutate via globalThis
			globalThis.G = 123;
			if (readG() !== 123) return -3;

			// Delete via globalThis
			delete globalThis.G;
			if (typeof readG() !== "undefined") return -4;
			return 1;
		""")).doubleValue());

		// Realm isolation: same compiled JSScript across two JSContext instances
		JSScript shared = JSCompiler.compile("function getShared() { return SHARED_G; } getShared();", "shared_realm.js");
		JSContext cx1 = new JSContext();
		cx1.set("SHARED_G", 10.0);
		JSContext cx2 = new JSContext();
		cx2.set("SHARED_G", 20.0);
		assertEquals(10.0, ((Number) shared.run(cx1)).doubleValue());
		assertEquals(20.0, ((Number) shared.run(cx2)).doubleValue());
	}

	@Test
	void testProtoSiteDirectInvalidationAndMegamorphicFallback() throws Throwable {
		JSContext cx = new JSContext();
		assertEquals(1.0, ((Number) cx.eval("""
			function Grand() {}
			Grand.prototype.m = function () { return 1; };
			Grand.prototype.num = function (x) { return x + 10; };

			function Mid() {}
			Mid.prototype = Object.create(Grand.prototype);

			function LeafA() { this.a = 1; }
			LeafA.prototype = Object.create(Mid.prototype);
			function LeafB() { this.b = 2; }
			LeafB.prototype = Object.create(Mid.prototype);
			function LeafC() { this.c = 3; }
			LeafC.prototype = Object.create(Mid.prototype);

			function callM(o) { return o.m(); }
			function callNum(o, v) { return o.num(v) + 1; }

			var a = new LeafA(), b = new LeafB(), c = new LeafC();
			var arr = [a, b, c];
			var s = 0;
			for (var i = 0; i < 300; i++) {
				var cur = arr[i % 3];
				s += callM(cur) + callNum(cur, 2);
			}
			if (s !== 300 * 14) return -1;

			// 1. Mutate intermediate prototype (Mid.prototype) -> must invalidate & sync poly proto sites
			Mid.prototype.m = function () { return 5; };
			if (callM(a) !== 5 || callM(b) !== 5 || callM(c) !== 5) return -2;

			// 2. Mutate holder prototype (Grand.prototype) for invokeDouble site
			Grand.prototype.num = function (x) { return x + 20; };
			if (callNum(a, 2) !== 23 || callNum(b, 2) !== 23) return -3;

			// 3. Shadow method with own property on one instance
			b.m = function () { return 99; };
			if (callM(a) !== 5 || callM(b) !== 99 || callM(c) !== 5) return -4;

			// 4. Exceed MAX_RELINKS / polymorphic depth across many distinct prototypes/shapes
			function Poly(k) { this["p" + k] = k; }
			Poly.prototype = Object.create(Grand.prototype);
			Poly.prototype.m = function () { return 7; };
			var mega = 0;
			for (var k = 0; k < 20; k++) {
				var inst = new Poly(k);
				mega += callM(inst) + callNum(inst, k);
			}
			// expected: sum_{k=0..19} (7 + (k + 20 + 1)) = 20*28 + 190 = 750
			if (mega !== 750) return -5;
			return 1;
		""")).doubleValue());
	}

	@Test
	void testScriptGlobalConstantFastVariantInvalidationAndEdges() throws Throwable {
		// 1. Verify top-level constants (including bitwise |, ~, >>>, -0) specialize into callNFast / callNDoubleFast
		//    and properly invalidate on side effects after call, eval mutation, globalThis write/defineProperty/delete,
		//    and across getter definitions.
		JSContext cx1 = new JSContext();
		JSScript script1 = JSCompiler.compile("""
			var BASE_A = 1;
			var BASE_B = 4;
			var MASK = BASE_A | BASE_B;
			var NOT_B = ~BASE_B;
			var UMAX = -1 >>> 0;
			var NEG_Z = -0;

			function SideMutator() {}
			SideMutator.prototype.bump = function () { globalThis.BASE_A = 100; return 1; };

			function Worker(mut) { this.mut = mut; }
			Worker.prototype.readConst = function () { return MASK + NOT_B; }; // 5 + (-5) = 0
			Worker.prototype.readNegZero = function () { return NEG_Z; };
			Worker.prototype.readUnsigned = function () { return UMAX; };
			Worker.prototype.numConst = function (x) { return x + BASE_B; }; // numeric function -> call1DoubleFast
			Worker.prototype.earlyReturnThenConst = function (flag) {
				if (flag) return this.readConst();
				return BASE_A + BASE_B;
			};
			Worker.prototype.callThenReadConst = function () {
				this.mut.bump();
				return BASE_A; // after non-terminating call -> must NOT fold!
			};

			// Ordinary object getter must not break semantics or prevent normal execution
			var plain = { get tag() { return MASK; } };
			if (plain.tag !== 5) throw new Error("plain.tag");

			var w = new Worker(new SideMutator());
			var sum = 0;
			for (var i = 0; i < 300; i++) {
				sum += w.readConst() + (w.numConst(1) - 1) + w.earlyReturnThenConst(false);
			}
			// check call*Fast methods exist & ran correctly: sum = 300 * (0 + 4 + 5) = 2700
			if (sum !== 2700) throw new Error("sum=" + sum);
			if (!Object.is(w.readNegZero(), -0)) throw new Error("negZero");
			if (w.readUnsigned() !== 4294967295) throw new Error("umax=" + w.readUnsigned());

			// After non-terminating call that mutates BASE_A, must observe updated value 100 and invalidate callNFast sites!
			if (w.callThenReadConst() !== 100) throw new Error("callThenReadConst");
			if (w.earlyReturnThenConst(false) !== 104) throw new Error("postMutEarlyReturn");

			w;
		""", "const_fast_edges.js");

		Object resObj = script1.run(cx1);
		assertTrue(resObj instanceof JSObject);
		JSObject workerObj = (JSObject) resObj;
		JSObject workerProto = workerObj.getPrototype();
		Object readConstFnObj = workerProto.get("readConst");
		assertTrue(readConstFnObj instanceof JSFunction);
		JSFunction readConstFn = (JSFunction) readConstFnObj;
		assertNotNull(readConstFn.getScriptConstState(), "readConst should carry ScriptConstState");
		assertTrue(readConstFn.getScriptConstState().invalidated, "mutating BASE_A should invalidate ScriptConstState");

		// 2. Test eval("CONST = ...") and Object.defineProperty(globalThis, ...) and globalThis.CONST = ... invalidation
		JSScript script2 = JSCompiler.compile("""
			var C1 = 7;
			var C2 = 11;
			var C3 = 13;
			function Box() {}
			Box.prototype.getC1 = function () { return C1; };
			Box.prototype.getC2 = function (d) { return d + C2; };
			Box.prototype.getC3 = function () { return C3; };

			var box = new Box();
			var acc = 0;
			for (var i = 0; i < 300; i++) {
				acc += box.getC1() + (0 + box.getC2(0)) + box.getC3();
			}
			if (acc !== 300 * 31) throw new Error("acc=" + acc);

			// Mutate via Object.defineProperty(globalThis, "C1", { value: 50 })
			Object.defineProperty(globalThis, "C1", { value: 50, writable: true, configurable: true });
			if (box.getC1() !== 50) throw new Error("defineProperty value C1=" + box.getC1());

			// Redefine numeric constant used by invokeDouble (call1DoubleFast) via defineProperty
			Object.defineProperty(globalThis, "C2", { value: 200, writable: true, configurable: true });
			if ((0 + box.getC2(5)) !== 205) throw new Error("defineProperty numeric C2=" + box.getC2(5));

			// Mutate via globalThis assignment
			globalThis.C3 = 300;
			if (box.getC3() !== 300) throw new Error("globalThis assign C3=" + box.getC3());

			1;
		""", "const_fast_defineprop.js");
		JSContext cxProp = new JSContext();
		assertEquals(1.0, ((Number) script2.run(cxProp)).doubleValue());

		// 3. Test re-running same compiled JSScript on same & different JSContext, and Object.eval mutation
		JSScript scriptEval = JSCompiler.compile("""
			var EV = 9;
			function Holder() {}
			Holder.prototype.readEv = function () { return EV; };
			var h = new Holder();
			var t = 0;
			for (var i = 0; i < 200; i++) t += h.readEv();
			if (t !== 1800) throw new Error("before eval t=" + t);
			eval("EV = 77;");
			if (h.readEv() !== 77) throw new Error("after eval EV=" + h.readEv());
			h;
		""", "const_eval_skip.js");
		// Note: presence of direct eval disables folding safely; ensure exact result on repeated runs & across contexts
		JSContext cxEval1 = new JSContext();
		assertTrue(scriptEval.run(cxEval1) instanceof JSObject);
		JSContext cxEval2 = new JSContext();
		assertTrue(scriptEval.run(cxEval2) instanceof JSObject);

		// 4. Test re-running a fold-eligible JSScript twice on cxA then on cxB, including pre-init check
		JSScript preInit = JSCompiler.compile("""
			function earlyObj() { return new PreReader(); }
			function PreReader() {}
			PreReader.prototype.readLate = function () { return LATE; };
			var earlyVal = (function () { return earlyObj().readLate(); })();
			var LATE = 55;
			var sumLate = 0;
			var pr = earlyObj();
			for (var i = 0; i < 200; i++) sumLate += pr.readLate();
			if (typeof earlyVal !== "undefined") throw new Error("pre-init leaked constant: " + earlyVal);
			if (sumLate !== 200 * 55) throw new Error("sumLate=" + sumLate);
			pr;
		""", "const_pre_init.js");
		JSContext cxPre = new JSContext();
		assertTrue(preInit.run(cxPre) instanceof JSObject);

		JSScript reusable = JSCompiler.compile("""
			var K = 42;
			function Reader() {}
			Reader.prototype.getK = function () { return K; };
			var r = new Reader();
			var sum = 0;
			for (var i = 0; i < 200; i++) sum += r.getK();
			if (sum !== 8400) throw new Error("sum=" + sum);
			r;
		""", "const_reusable.js");
		JSContext cxA = new JSContext();
		JSObject r1 = (JSObject) reusable.run(cxA);
		JSFunction getK1 = (JSFunction) r1.getPrototype().get("getK");
		assertNotNull(getK1.getScriptConstState());
		assertTrue(getK1.getScriptConstState().valid);
		// Re-run on same cxA
		reusable.run(cxA);
		// Now mutate K globally on cxA and verify calling r1.getK() sees updated value
		cxA.set("r1", r1);
		assertEquals(88.0, ((Number) cxA.eval("K = 88; r1.getK();")).doubleValue());
		// And run same script on cxB -> must invalidate ScriptConstState across contexts safely
		JSContext cxB = new JSContext();
		reusable.run(cxB);
		assertTrue(getK1.getScriptConstState().invalidated);

		// 5. ClassDecl with side-effecting extends before a later constant must stop header constant collection
		JSScript classHeader = JSCompiler.compile("""
			var H1 = 10;
			function touchH1() { globalThis.H1 = 99; return Object; }
			class Sub extends touchH1() {}
			var H2 = 20;
			function readH1() { return H1; }
			readH1() + H2;
		""", "const_class_sideeffect.js");
		JSContext cxClass = new JSContext();
		assertEquals(119.0, ((Number) classHeader.run(cxClass)).doubleValue());

		// 6. Concurrent multi-thread / multi-context safety for call*Fast and ScriptConstState invalidation
		JSScript concurrentScript = JSCompiler.compile("""
			var CONC = 7;
			function Worker() {}
			Worker.prototype.getVal = function () { return CONC; };
			var w = new Worker();
			var sum = 0;
			for (var i = 0; i < 200; i++) sum += w.getVal();
			globalThis.CONC = 11;
			sum + w.getVal();
		""", "const_concurrent.js");
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
		try {
			java.util.List<java.util.concurrent.Future<Double>> futures = new java.util.ArrayList<>();
			for (int t = 0; t < 16; t++) {
				futures.add(pool.submit(() -> {
					try {
						JSContext threadCx = new JSContext();
						return ((Number) concurrentScript.run(threadCx)).doubleValue();
					} catch (Throwable e) {
						throw new RuntimeException(e);
					}
				}));
			}
			for (var fut : futures) {
				assertEquals(200 * 7 + 11.0, fut.get(15, TimeUnit.SECONDS));
			}
			// Independent per-thread scripts/contexts executing call*Fast simultaneously under multithreading
			java.util.List<java.util.concurrent.Future<Boolean>> indepFutures = new java.util.ArrayList<>();
			for (int t = 0; t < 4; t++) {
				final int tid  = t;
				final int cVal = 10 + t;
				indepFutures.add(pool.submit(() -> {
					try {
						JSScript s = JSCompiler.compile("""
							var TCONST = %d;
							function TWorker() {}
							TWorker.prototype.getT = function () { return TCONST; };
							var tw = new TWorker();
							var acc = 0;
							for (var i = 0; i < 300; i++) acc += tw.getT();
							if (acc !== 300 * %d) return false;
							globalThis.TCONST = %d;
							return tw.getT() === %d;
						""".formatted(cVal, cVal, cVal + 100, cVal + 100), "const_thread_" + tid + ".js");
						JSContext threadCx = new JSContext();
						return Boolean.TRUE.equals(s.run(threadCx));
					} catch (Throwable e) {
						throw new RuntimeException(e);
					}
				}));
			}
			for (var fut : indepFutures) {
				assertTrue(fut.get(15, TimeUnit.SECONDS));
			}
		} finally {
			pool.shutdownNow();
		}

		// 7. Repeated constant redefinition stress test: single ScriptConstState invalidation without deopt storm
		JSScript stormScript = JSCompiler.compile("""
			var STORM = 1;
			function S() {}
			S.prototype.read = function () { return STORM; };
			var s = new S();
			var total = 0;
			for (var w = 0; w < 200; w++) total += s.read();
			for (var i = 0; i < 500; i++) {
				globalThis.STORM = i + 2;
				total += s.read();
			}
			total;
		""", "const_storm.js");
		JSContext cxStorm = new JSContext();
		long expectedStorm = 200L + (500L * (2 + 501)) / 2;
		assertEquals((double) expectedStorm, ((Number) stormScript.run(cxStorm)).doubleValue());
	}

	@Test
	void testGetIndexStaticDirectDispatchEdgeCases() throws Throwable {
		JSContext cx = new JSContext();
		assertEquals(1.0, ((Number) cx.eval("""
			var arr = [10, 20, 30];
			arr[-1] = "neg";
			arr[1.5] = "frac";
			arr.tag = "hello";
			var sym = Symbol("k");
			arr[sym] = 777;

			function idxRead(a, i) { return a[i]; }
			var total = 0;
			for (var i = 0; i < 300; i++) {
				total += idxRead(arr, i % 3);
			}
			if (total !== 100 * (10 + 20 + 30)) return -1;
			if (idxRead(arr, -1) !== "neg") return -2;
			if (idxRead(arr, 1.5) !== "frac") return -3;
			if (idxRead(arr, -0) !== 10) return -4;
			if (idxRead(arr, "tag") !== "hello") return -5;
			if (idxRead(arr, sym) !== 777) return -6;
			if (idxRead(arr, 99) !== undefined) return -7;
			if (idxRead(null, 0) !== undefined) return -8;
			if (idxRead(undefined, 0) !== undefined) return -9;

			// JSObject prototype + getter indexed access
			var proto = { get dyn() { return 42; } };
			var obj = Object.create(proto);
			obj.p = 9;
			var k1 = "p", k2 = "dyn";
			if (idxRead(obj, k1) !== 9) return -10;
			if (idxRead(obj, k2) !== 42) return -11;

			// Sparse array near 2^32 - 2 boundary
			var sparse = [];
			sparse[4294967294] = 88;
			if (idxRead(sparse, 4294967294) !== 88) return -12;
			return 1;
		""")).doubleValue());

		// Also verify Java array & List via idxRead
		cx.set("jIntArr", new int[]{5, 6, 7});
		cx.set("jList", java.util.List.of("a", "b"));
		assertEquals("6:b", cx.eval("""
			function r(c, i) { return c[i]; }
			r(jIntArr, 1) + ":" + r(jList, 1);
		"""));
	}
}
