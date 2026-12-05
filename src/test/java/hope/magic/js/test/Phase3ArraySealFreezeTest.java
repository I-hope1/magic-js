package hope.magic.js.test;

import hope.magic.js.runtime.JSArray;
import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class Phase3ArraySealFreezeTest {

	@Test
	void testDifferentialReadOnlyAndMutatingBuiltinsOnFrozenArrays() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function snapshotReadOnly(a) {
				var forOf = [];
				for (var x of a) forOf.push(x === undefined ? 'U' : x);
				var spread = [...a].map(function(v) { return v === undefined ? 'U' : v; });
				var [d0, d1] = a;
				var fe = [];
				a.forEach(function(v, i) { fe.push(i + ':' + v); });
				return JSON.stringify({
					join: a.join('|'),
					slice: a.slice(1),
					concat: a.concat([99]),
					indexOf: a.indexOf(a[1]),
					lastIndexOf: a.lastIndexOf(a[0]),
					includes: a.includes(a[0]),
					forEach: fe.join(','),
					map: a.map(function(v) { return v; }),
					filter: a.filter(function(v) { return v !== undefined; }),
					reduce: a.reduce(function(acc, v) { return acc + ':' + v; }, ''),
					every: a.every(function(v) { return v !== null; }),
					some: a.some(function(v) { return v === a[0]; }),
					find: a.find(function(v) { return v !== undefined; }),
					findIndex: a.findIndex(function(v) { return v !== undefined; }),
					flat: a.flat(),
					forOf: forOf.join(','),
					spread: spread.join(','),
					destr: d0 + ',' + d1,
					from: Array.from(a),
					keys: Object.keys(a),
					json: JSON.stringify(a)
				});
			}

			// 1. Double-backed array
			var nDbl = [1, 2, 3];
			var fDbl = Object.freeze([1, 2, 3]);
			var dblMatch = snapshotReadOnly(nDbl) === snapshotReadOnly(fDbl);

			// 2. Object-backed array
			var nObj = ['a', 'b', 'c'];
			var fObj = Object.freeze(['a', 'b', 'c']);
			var objMatch = snapshotReadOnly(nObj) === snapshotReadOnly(fObj);

			// 3. Holey array
			var nHole = [10, 20, 30]; delete nHole[1];
			var fHole = [10, 20, 30]; delete fHole[1]; Object.freeze(fHole);
			var holeMatch = snapshotReadOnly(nHole) === snapshotReadOnly(fHole);

			// 4. All mutating methods must throw TypeError on frozen arrays (even when already sorted/palindromic!) and leave array intact
			function throwsTE(fn) {
				try { fn(); return false; } catch (e) { return e instanceof TypeError; }
			}
			var pal = Object.freeze([1, 1]);
			var m1 = throwsTE(function() { pal.push(2); });
			var m2 = throwsTE(function() { pal.pop(); });
			var m3 = throwsTE(function() { pal.shift(); });
			var m4 = throwsTE(function() { pal.unshift(0); });
			var m5 = throwsTE(function() { pal.splice(0, 1); });
			var m6 = throwsTE(function() { pal.sort(); });
			var m7 = throwsTE(function() { pal.reverse(); });
			var m8 = throwsTE(function() { pal.fill(1); });
			var intact = (pal.length === 2 && pal[0] === 1 && pal[1] === 1);

			[dblMatch, objMatch, holeMatch, m1, m2, m3, m4, m5, m6, m7, m8, intact].join(',');
		""");
		assertEquals("true,true,true,true,true,true,true,true,true,true,true,true", res);
	}

	@Test
	void testArrayPrototypePollutionWithFrozenDenseAndHoleyArrays() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			Array.prototype[0] = 'p';
			var frozenDense = Object.freeze([1]);
			var frozenObj = Object.freeze(['real']);
			var holey = [1, 2];
			delete holey[0];
			Object.freeze(holey);

			var r1 = (frozenDense[0] === 1);
			var r2 = (frozenObj[0] === 'real');
			var r3 = (holey[0] === 'p' && holey[1] === 2);
			[r1, r2, r3].join(',');
		""");
		assertEquals("true,true,true", res);
	}

	@Test
	void testSealedAndFrozenArraySemanticBoundaries() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function throwsTE(fn) {
				try { fn(); return false; } catch (e) { return e instanceof TypeError; }
			}
			// 1. Empty and holes-only non-extensible arrays: isSealed === true, isFrozen === false
			var emptyPE = Object.preventExtensions([]);
			var holesOnly = new Array(3);
			Object.preventExtensions(holesOnly);
			var rEmpty = Object.isSealed(emptyPE) === true && Object.isFrozen(emptyPE) === false;
			var rHoles = Object.isSealed(holesOnly) === true && Object.isFrozen(holesOnly) === false;

			// 2. Frozen array: a.length = 0 (strict), push, pop throw TypeError
			var fr = Object.freeze([1, 2]);
			var rFrLenStrict = throwsTE(function() { 'use strict'; fr.length = 0; }) && fr.length === 2;
			fr.length = 0; // sloppy ignored
			var rFrLenSloppy = (fr.length === 2);
			var rFrWriteStrict = throwsTE(function() { 'use strict'; fr[0] = 9; }) && fr[0] === 1;
			fr[0] = 9; // sloppy ignored
			var rFrWriteSloppy = (fr[0] === 1);

			// 3. Sealed array length: grow allowed; shrink stops at first undeletable element (+ throws in strict)
			var s = Object.seal([1, 2]);
			s.length = 5;
			var rSealGrow = (s.length === 5);
			s.length = 0; // sloppy: shrinks trailing holes, stops at index 1 => length 2
			var rSealShrinkSloppy = (s.length === 2 && s[0] === 1 && s[1] === 2);
			s.length = 5;
			var rSealShrinkStrict = throwsTE(function() { 'use strict'; s.length = 0; }) && s.length === 2;

			// 4. Sealed double array type conversion (doubleElements -> elements) preserves non-extensible invariant
			var sd = Object.seal([1, 2]);
			sd[0] = 'x';
			sd[sd.length] = 99; // sloppy must NOT add
			var rConvSloppy = (sd[0] === 'x' && sd.length === 2 && !(2 in sd));
			var rConvStrict = throwsTE(function() { 'use strict'; sd[sd.length] = 99; });

			[rEmpty, rHoles, rFrLenStrict, rFrLenSloppy, rFrWriteStrict, rFrWriteSloppy,
			 rSealGrow, rSealShrinkSloppy, rSealShrinkStrict, rConvSloppy, rConvStrict].join(',');
		""");
		assertEquals("true,true,true,true,true,true,true,true,true,true,true", res);
	}

	@Test
	void testFreezeReleasesOriginalBackingArrays() {
		JSContext cx = new JSContext();
		JSArray dbl = (JSArray) cx.eval("var a = [1, 2, 3, 4]; Object.freeze(a); a;");
		assertNull(dbl.doubleElements, "doubleElements must be nulled after freeze so memory is not doubled");
		assertEquals(0, dbl.elements.length, "elements must be empty after freeze");
		assertEquals(0, dbl.denseSize, "denseSize must be 0 after freeze");
		assertEquals(4L, dbl.length());
		assertEquals(3.0, ((Number) dbl.getElement(2)).doubleValue(), 1e-9);

		JSArray obj = (JSArray) cx.eval("var b = ['a', 'b', 'c']; Object.freeze(b); b;");
		assertNull(obj.doubleElements);
		assertEquals(0, obj.elements.length, "elements must be nulled/empty after freeze");
		assertEquals(0, obj.denseSize);
		assertEquals("b", obj.getElement(1));
	}
}
