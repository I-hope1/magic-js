package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

public class Phase3SealFreezeTest {

	@Test
	void testSealFreezePrimitivesAndEmptyObjects() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var rPrim =
				Object.seal(42) === 42 &&
				Object.freeze("hi") === "hi" &&
				Object.seal(null) === null &&
				Object.freeze(undefined) === undefined &&
				Object.isSealed(42) === true &&
				Object.isSealed("hi") === true &&
				Object.isSealed(null) === true &&
				Object.isSealed(undefined) === true &&
				Object.isFrozen(42) === true &&
				Object.isFrozen("hi") === true &&
				Object.isFrozen(null) === true &&
				Object.isFrozen(undefined) === true;

			var empty = {};
			var rEmptyBefore = !Object.isSealed(empty) && !Object.isFrozen(empty);
			Object.preventExtensions(empty);
			var rEmptyAfter = Object.isSealed(empty) && Object.isFrozen(empty);

			[rPrim, rEmptyBefore, rEmptyAfter].join(',');
		""");
		assertEquals("true,true,true", res);
	}

	@Test
	void testInlineAndOverflowSlotsSealAndFreeze() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function throwsTE(fn) {
				try { fn(); return false; } catch (e) { return e instanceof TypeError; }
			}
			// Build 12-property object (8 inline slots + 4 overflow slots)
			function make12() {
				return { p0: 0, p1: 1, p2: 2, p3: 3, p4: 4, p5: 5, p6: 6, p7: 7, p8: 8, p9: 9, p10: 10, p11: 11 };
			}

			// 1. Seal: inline + overflow writable, non-configurable, non-extensible
			var s = make12();
			Object.seal(s);
			var sFlags = Object.isSealed(s) && !Object.isFrozen(s) && !Object.isExtensible(s);
			s.p0 = 100;
			s.p11 = 1100;
			var sWriteOk = (s.p0 === 100 && s.p11 === 1100);
			delete s.p0;
			delete s.p11;
			var sNoDel = (s.p0 === 100 && s.p11 === 1100);
			s.p12 = 12;
			var sNoAdd = !s.hasOwnProperty('p12');

			// 2. Freeze: inline + overflow non-writable, non-configurable, non-extensible
			var f = make12();
			Object.freeze(f);
			var fFlags = Object.isFrozen(f) && Object.isSealed(f) && !Object.isExtensible(f);
			f.p0 = 999;
			f.p11 = 999;
			var fSloppyBlocked = (f.p0 === 0 && f.p11 === 11);
			var fStrictInline = throwsTE(function() { 'use strict'; f.p0 = 999; });
			var fStrictOverflow = throwsTE(function() { 'use strict'; f.p11 = 999; });
			var d0 = Object.getOwnPropertyDescriptor(f, 'p0');
			var d11 = Object.getOwnPropertyDescriptor(f, 'p11');
			var fDescOk = !d0.writable && !d0.configurable && !d11.writable && !d11.configurable;

			[sFlags, sWriteOk, sNoDel, sNoAdd, fFlags, fSloppyBlocked, fStrictInline, fStrictOverflow, fDescOk].join(',');
		""");
		assertEquals("true,true,true,true,true,true,true,true,true", res);
	}

	@Test
	void testFreezeAccessorPreservesAccessorSemantics() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var backed = 10;
			var o = {};
			Object.defineProperty(o, 'val', {
				get: function() { return backed; },
				set: function(v) { backed = v; },
				enumerable: true,
				configurable: true
			});
			Object.freeze(o);
			var rFrozen = Object.isFrozen(o) && Object.isSealed(o);
			// Accessor setter must still work even though object is frozen
			o.val = 42;
			var rSetterWorks = (o.val === 42 && backed === 42);
			// Reconfiguring accessor must throw TypeError
			var rNoReconfig = false;
			try { Object.defineProperty(o, 'val', { configurable: true }); } catch (e) { rNoReconfig = e instanceof TypeError; }
			var desc = Object.getOwnPropertyDescriptor(o, 'val');
			var rDesc = (typeof desc.get === 'function' && typeof desc.set === 'function' && desc.configurable === false && !('writable' in desc));
			[rFrozen, rSetterWorks, rNoReconfig, rDesc].join(',');
		""");
		assertEquals("true,true,true,true", res);
	}

	@Test
	void testBulkFreezeTransitionIsCanonicalFlyweight() {
		JSContext cx = new JSContext();
		JSObject o1 = (JSObject) cx.eval("var a = { x: 1, y: 2 }; Object.freeze(a); a;");
		JSObject o2 = (JSObject) cx.eval("var b = { x: 3, y: 4 }; Object.freeze(b); b;");
		assertSame(o1.shape, o2.shape, "Same-shape objects frozen via Object.freeze must share canonical frozen JSShape");
		JSObject s1 = (JSObject) cx.eval("var c = { x: 1, y: 2 }; Object.seal(c); c;");
		JSObject s2 = (JSObject) cx.eval("var d = { x: 3, y: 4 }; Object.seal(d); d;");
		assertSame(s1.shape, s2.shape, "Same-shape objects sealed via Object.seal must share canonical sealed JSShape");
		assertNotSame(o1.shape, s1.shape);
	}

	@Test
	void testStaleICInvalidatedAfterFreezeOwnAndPrototype() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function throwsTE(fn) {
				try { fn(); return false; } catch (e) { return e instanceof TypeError; }
			}
			// 1. Own property write IC warmed up before freeze
			function setXSloppy(o, v) { o.x = v; }
			function setXStrict(o, v) { 'use strict'; o.x = v; }
			var target = { x: 1 };
			for (var i = 0; i < 40; i++) {
				setXSloppy({ x: 0 }, i);
				setXStrict({ x: 0 }, i);
			}
			Object.freeze(target);
			setXSloppy(target, 999);
			var ownSloppyOk = (target.x === 1);
			var ownStrictOk = throwsTE(function() { setXStrict(target, 999); }) && target.x === 1;

			// 2. Child add-property IC warmed up before prototype is frozen
			var proto = { k: 5 };
			function setKSloppy(o, v) { o.k = v; }
			function setKStrict(o, v) { 'use strict'; o.k = v; }
			for (var j = 0; j < 40; j++) {
				setKSloppy(Object.create(proto), j);
				setKStrict(Object.create(proto), j);
			}
			Object.freeze(proto);
			var c1 = Object.create(proto);
			setKSloppy(c1, 77);
			var protoSloppyOk = !c1.hasOwnProperty('k') && c1.k === 5;
			var c2 = Object.create(proto);
			var protoStrictOk = throwsTE(function() { setKStrict(c2, 77); }) && !c2.hasOwnProperty('k') && c2.k === 5;

			[ownSloppyOk, ownStrictOk, protoSloppyOk, protoStrictOk].join(',');
		""");
		assertEquals("true,true,true,true", res);
	}

	@Test
	void testVirtualOwnPropertiesRegExpProxyAndArrayHonesty() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function throwsTE(fn) {
				try { fn(); return false; } catch (e) { return e instanceof TypeError; }
			}
			// 1. RegExp virtual lastIndex
			var r = /abc/g;
			Object.preventExtensions(r);
			var rPeNotFrozen = !Object.isFrozen(r);
			Object.freeze(r);
			var rNowFrozen = Object.isFrozen(r);
			r.lastIndex = 5; // sloppy ignored
			var rSloppyIgnored = (r.lastIndex === 0);
			var rStrictThrew = throwsTE(function() { 'use strict'; r.lastIndex = 5; });

			// 2. Proxy [[PreventExtensions]]/[[OwnPropertyKeys]] 完整实现：freeze/seal 按规范生效
			var p = new Proxy({ x: 1 }, {});
			Object.freeze(p);
			var pFreezeOk = Object.isFrozen(p) === true;
			var p2 = new Proxy({ y: 1 }, {});
			Object.seal(p2);
			var pSealOk = Object.isSealed(p2) === true && Object.isFrozen(p2) === false;

			// 3. Array: isSealed(preventExtensions([])) === true, isFrozen === false, freeze/seal implemented
			var emptyArr = Object.preventExtensions([]);
			var aEmptySealed = Object.isSealed(emptyArr) === true;
			var aEmptyNotFrozen = Object.isFrozen(emptyArr) === false;
			var aFrozen = Object.freeze([1, 2]);
			var aSealed = Object.seal([1, 2]);
			var aFreezeOk = Object.isFrozen(aFrozen) === true && Object.isSealed(aFrozen) === true;
			var aSealOk = Object.isSealed(aSealed) === true && Object.isFrozen(aSealed) === false;

			[rPeNotFrozen, rNowFrozen, rSloppyIgnored, rStrictThrew, pFreezeOk, pSealOk,
			 aEmptySealed, aEmptyNotFrozen, aFreezeOk, aSealOk].join(',');
		""");
		assertEquals("true,true,true,true,true,true,true,true,true,true", res);
	}

	@Test
	void testFreeze100kSameShapeHasExactlyOneCacheMiss() {
		JSContext cx = new JSContext();
		hope.magic.js.runtime.JSShape.FREEZE_CACHE_HITS.set(0);
		hope.magic.js.runtime.JSShape.FREEZE_CACHE_MISSES.set(0);
		Object sum = cx.eval(
		 "var ring = new Array(64); var s = 0;\n" +
		 "for (var i = 0; i < 100000; i++) {\n" +
		 "  var o = { fk_a: i, fk_b: i + 1, fk_c: i + 2 };\n" +
		 "  Object.freeze(o);\n" +
		 "  ring[i & 63] = o;\n" +
		 "  s += o.fk_a;\n" +
		 "}\n" +
		 "s + ring[0].fk_b;"
		);
		assertEquals(1L, hope.magic.js.runtime.JSShape.FREEZE_CACHE_MISSES.get(), "Expected exactly 1 freeze shape cache miss");
		assertEquals(99999L, hope.magic.js.runtime.JSShape.FREEZE_CACHE_HITS.get(), "Expected 99,999 freeze shape cache hits");
		assertTrue(((Number) sum).doubleValue() > 0);
	}
}
