package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4a: 稀疏数组字面量空位（elision）语义。
 *
 * <p>ECMA-262 ArrayLiteral 中的 Elision 产生"空洞"（[[HasProperty]] === false），
 * 与显式 undefined 元素严格不同。本测试同时以 delete 造成的空洞作为差分基准，
 * 校验 [,,] / [1,,3] / [...a,,] / 解构赋值空位等路径与动态删除空洞行为一致。</p>
 */
public class Phase4SparseElisionTest {

	private static final String SNAPSHOT = """
		function snapshot(a) {
			var forOf = [];
			for (var x of a) forOf.push(x === undefined ? 'U' : String(x));
			return JSON.stringify({
				length: a.length,
				own0: a.hasOwnProperty(0),
				own1: a.hasOwnProperty(1),
				own2: a.hasOwnProperty(2),
				in0: 0 in a,
				in1: 1 in a,
				in2: 2 in a,
				get1: a[1] === undefined ? 'U' : String(a[1]),
				keys: Object.keys(a),
				join: a.join('|'),
				toString: a.toString(),
				forOf: forOf.join(','),
				forEach: (function () { var out = []; a.forEach(function (v, i) { out.push(i); }); return out; })(),
				map: a.map(function (v) { return v; }),
				filter: a.filter(function () { return true; }),
				slice: a.slice(),
				spread: [...a],
				json: JSON.stringify(a)
			});
		}
		function run() {
			var literal = [1,,3];
			var deleted = [1,2,3];
			delete deleted[1];
			return snapshot(literal) === snapshot(deleted);
		}
		run();
	""";

	@Test
	void testLiteralHoleMatchesDeletedHole() {
		JSContext cx = new JSContext();
		assertEquals(Boolean.TRUE, cx.eval(SNAPSHOT));
	}

	@Test
	void testLengthAndOwnership() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var r = [];
			r.push([,,].length);
			r.push([,,1].length);
			r.push([1,,].length);
			r.push([1,2,].length);
			r.push([,].length);
			r.push([].length);
			r.push([,,].hasOwnProperty(0));
			r.push([undefined].hasOwnProperty(0));
			r.push([1,,3].hasOwnProperty(1));
			r.push([,,1].hasOwnProperty(2));
			r.push(0 in [,,]);
			r.push(2 in [,,1]);
			r.join(',');
		""");
		assertEquals("2,3,2,2,1,0,false,true,false,true,false,true", res);
	}

	@Test
	void testTrailingElisionAndSpreadInteraction() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var a = [...[1,,3],,4];
			var b = [,,...[]];
			var c = [...[1,2],,];
			[
				a.length, a[0], a.hasOwnProperty(1), a.hasOwnProperty(3), String(a[3]),
				b.length, b.hasOwnProperty(0), b.hasOwnProperty(1),
				c.length, c.hasOwnProperty(2), String(c[2])
			].join('|');
		""");
		assertEquals("5|1|true|false|undefined|2|false|false|3|false|undefined", res);
	}

	@Test
	void testDestructuringAssignmentWithElision() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var x, y, z;
			[x,,y] = [10,20,30];
			var w;
			[,w] = [1,2];
			var out = [x, y, w];
			var arr = [1,2,3];
			var first, third;
			[first,,third] = arr;
			out.push(first, third);
			out.join(',');
		""");
		assertEquals("10,30,2,1,3", res);
	}

	@Test
	void testElisionsInsideFunctionsAndConstantFolding() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function make() {
				return [,'a',,];
			}
			var a = make();
			var b = [0,,2,,];
			[a.length, b.length, a.hasOwnProperty(0), a.hasOwnProperty(1),
			 b.hasOwnProperty(1), b.hasOwnProperty(3), a[1], b[2]].join(',');
		""");
		assertEquals("3,4,false,true,false,false,a,2", res);
	}

	@Test
	void testIterationAndHigherOrderBuiltinsSkipHoles() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var a = [1,,3];
			var forEach = [];
			a.forEach(function (v, i) { forEach.push(i + ':' + v); });
			var mapped = a.map(function (v) { return v * 2; });
			var found = 0;
			a.find(function (v) { found++; return false; });
			[
				forEach.join(','),
				mapped.length,
				mapped.hasOwnProperty(1),
				found,
				a.filter(function () { return true; }).length,
				a.reduce(function (acc, v) { return acc + v; }, 0)
			].join('|');
		""");
		assertEquals("0:1,2:3|3|false|2|2|4", res);
	}

	@Test
	void testInvalidArrayLiteralSyntaxStillRejected() {
		JSContext cx = new JSContext();
		assertThrows(RuntimeException.class, () -> cx.eval("[1 2]"));
		assertThrows(RuntimeException.class, () -> cx.eval("[1,,3"));
	}

	@Test
	void testNewArrayHolesStillDistinctFromExplicitUndefined() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var s = new Array(3);
			var u = [undefined, undefined, undefined];
			[s.length, s.hasOwnProperty(0), u.hasOwnProperty(0), s.join(','), String(s[0])].join('|');
		""");
		assertEquals("3|false|true|,,|undefined", res);
	}
}
