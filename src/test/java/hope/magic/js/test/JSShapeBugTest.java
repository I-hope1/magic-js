package hope.magic.js.test;

import hope.magic.js.runtime.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class JSShapeBugTest {

	@Test
	public void testUpdatePropertyTypeCanonicalFlyweightAndParent() {
		JSObject o1 = new JSObject();
		o1.put("x", 1.5);
		o1.put("x", "a");

		JSObject o2 = new JSObject();
		o2.put("x", "a");

		assertSame(o1.shape, o2.shape, "Updated shape should share canonical flyweight with direct shape");

		o1.put("y", 2.0);
		o2.put("y", 2.0);
		assertSame(o1.shape, o2.shape, "Subsequent transitions after updatePropertyType should share canonical flyweight");

		o1.delete("y");
		assertSame(o2.shape.parent, o1.shape, "Deleting tail property after updatePropertyType should retain parent link");
	}

	@Test
	public void testRemovePropertyPreservesProtoInitShapeAndBuiltin() {
		JSContext cx = new JSContext();
		cx.eval("""
			class Foo {}
			var f1 = new Foo();
			f1.a = 1;
			f1.b = 2;
			delete f1.a;

			var f2 = new Foo();
			f2.b = 2;

			var fSingle = new Foo();
			fSingle.a = 1;
			delete fSingle.a;

			var fFresh = new Foo();
			var plain = { b: 2 };
		""");

		JSObject f1 = (JSObject) cx.get("f1");
		JSObject f2 = (JSObject) cx.get("f2");
		JSObject fSingle = (JSObject) cx.get("fSingle");
		JSObject fFresh = (JSObject) cx.get("fFresh");
		JSObject plain = (JSObject) cx.get("plain");

		assertSame(fFresh.shape, fSingle.shape, "Deleting sole property of instance must return to class init shape, not ROOT");
		assertNotSame(JSShape.ROOT, fSingle.shape);
		assertSame(f2.shape, f1.shape, "Deleting first property of class instance must replay from class init shape");
		assertNotSame(plain.shape, f1.shape, "Class instance after delete must not merge with plain object ROOT shape");

		JSShape builtin = JSShape.createStaticPrototypeShape(List.of("a", "b"));
		JSShape afterRemove = builtin.removeProperty(0);
		assertTrue(afterRemove.isBuiltin(), "removeProperty on builtin shape must preserve isBuiltin flag");
		assertEquals(1, afterRemove.propertyCount());
		assertEquals(SymbolTable.lookupId("b"), afterRemove.getPropertyId(0));
	}

	@Test
	public void testUpdatePropertyTypePreservesPropertyAttributes() {
		JSContext cx = new JSContext();
		cx.eval("""
			var obj = {};
			Object.defineProperty(obj, 'secret', {
				value: 1,
				writable: true,
				enumerable: false,
				configurable: false
			});
			function writeMixed(o, v) {
				o.secret = v;
			}
			for (var i = 0; i < 5; i++) {
				writeMixed(obj, 'str' + i);
			}
			delete obj.secret;
			var keysAfterStr = Object.keys(obj).join(',');
			var valAfterStr = obj.secret;

			var obj2 = {};
			Object.defineProperty(obj2, 'secret2', {
				value: 'init',
				writable: true,
				enumerable: false,
				configurable: false
			});
			function writeDouble(o, v) {
				o.secret2 = v + 0.5;
			}
			for (var j = 0; j < 5; j++) {
				writeDouble(obj2, j);
			}
			delete obj2.secret2;
			var keysAfterNum = Object.keys(obj2).join(',');
			var valAfterNum = obj2.secret2;
		""");

		assertEquals("", cx.eval("keysAfterStr;"));
		assertEquals("str4", cx.eval("valAfterStr;"));
		assertEquals("", cx.eval("keysAfterNum;"));
		assertEquals(4.5, ((Number) cx.eval("valAfterNum;")).doubleValue());

		// Also verify JSObject.put / putDouble directly
		JSObject direct = new JSObject();
		int pid = SymbolTable.id("fixedAttr");
		direct.shape = direct.shape.addProperty(pid, (byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_ENUMERABLE | JSShape.FLAG_NOT_CONFIGURABLE));
		direct.setDoubleSlot(0, 10.0);
		direct.put(pid, "text");
		assertFalse(direct.shape.isEnumerable(0));
		assertFalse(direct.shape.isConfigurable(0));
		direct.putDouble(pid, 20.0);
		assertFalse(direct.shape.isEnumerable(0));
		assertFalse(direct.shape.isConfigurable(0));
	}

	@Test
	public void testAddPropertyDuplicateIdDoesNotDuplicate() {
		JSShape s1 = JSShape.ROOT.addProperty("dupKey", JSShape.TYPE_DOUBLE);
		JSShape s2 = s1.addProperty("dupKey", JSShape.TYPE_OBJECT);
		assertEquals(1, s2.propertyCount());
		assertEquals(JSShape.TYPE_OBJECT, s2.getSlotType(0));
		assertSame(JSShape.ROOT.addProperty("dupKey", JSShape.TYPE_OBJECT), s2);

		JSShape overflow = JSShape.ROOT
			.addProperty("k0", JSShape.TYPE_DOUBLE)
			.addProperty("k1", JSShape.TYPE_DOUBLE)
			.addProperty("k2", JSShape.TYPE_DOUBLE)
			.addProperty("k3", JSShape.TYPE_DOUBLE)
			.addProperty("k4", JSShape.TYPE_DOUBLE)
			.addProperty("k5", JSShape.TYPE_DOUBLE);
		JSShape updatedOverflow = overflow.addProperty("k4", JSShape.TYPE_OBJECT);
		assertEquals(6, updatedOverflow.propertyCount());
		assertEquals(4, updatedOverflow.getOffset("k4"));
		assertEquals(JSShape.TYPE_OBJECT, updatedOverflow.getSlotType(4));
	}

	@Test
	public void testTypeIntClassificationAndMonotonicWidening() {
		assertTrue(JSShape.isExactInt32(0.0));
		assertFalse(JSShape.isExactInt32(-0.0), "-0.0 must not be classified as TYPE_INT");
		assertTrue(JSShape.isExactInt32(1.0));
		assertTrue(JSShape.isExactInt32(-1.0));
		assertTrue(JSShape.isExactInt32(Integer.MAX_VALUE));
		assertTrue(JSShape.isExactInt32(Integer.MIN_VALUE));
		assertFalse(JSShape.isExactInt32((double) Integer.MAX_VALUE + 1.0));
		assertFalse(JSShape.isExactInt32((double) Integer.MIN_VALUE - 1.0));
		assertFalse(JSShape.isExactInt32(4294967295.0));
		assertFalse(JSShape.isExactInt32(1.5));
		assertFalse(JSShape.isExactInt32(Double.NaN));
		assertFalse(JSShape.isExactInt32(Double.POSITIVE_INFINITY));
		assertFalse(JSShape.isExactInt32(Double.NEGATIVE_INFINITY));

		JSObject o = new JSObject();
		o.put("x", 42);
		assertEquals(JSShape.TYPE_INT, o.shape.getBaseType(0));
		JSShape intShape = o.shape;

		o.putDouble("x", Integer.MIN_VALUE);
		assertSame(intShape, o.shape, "Writing another int32 must keep TYPE_INT shape");
		assertEquals(Integer.MIN_VALUE, FastAccessor.getSlot0Int(o));

		o.putDouble("x", -0.0);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(0), "Writing -0.0 must widen TYPE_INT -> TYPE_DOUBLE");
		assertEquals(Double.doubleToRawLongBits(-0.0), Double.doubleToRawLongBits(o.getDoubleSlot(0)));
		JSShape widenedShape = o.shape;

		o.putDouble("x", 7.0);
		assertSame(widenedShape, o.shape, "TYPE_DOUBLE must never narrow back to TYPE_INT");
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(0));

		// Overflow slot (>= 8)
		for (int i = 1; i <= 9; i++) {
			o.putDouble("p" + i, i);
		}
		int off9 = o.shape.getOffset("p9");
		assertEquals(9, off9);
		assertEquals(JSShape.TYPE_INT, o.shape.getBaseType(off9));
		assertEquals(9, FastAccessor.getJSObjSlotExactInt(off9, o));
		o.putDouble("p9", 9.25);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(off9));
		o.putDouble("p9", 10.0);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(off9), "Overflow TYPE_DOUBLE must stay TYPE_DOUBLE");
	}

	@Test
	public void testTypeIntEndToEndICAndBitwiseSemantics() {
		JSContext cx = new JSContext();
		cx.eval("""
			function Tcb(a, b, c, d, e, state) {
				this.a = a; this.b = b; this.c = c; this.d = d; this.e = e;
				this.state = state;
			}
			var tcb = new Tcb(null, 1, 1000, null, null, 2);
			function readBits(o) { return (o.state & 4) | (o.state & 3); }
			function writeState(o, v) { o.state = v; }
			function writeStateInt(o, v) { o.state = v | 0; }
			function writeStateDouble(o, v) { o.state = v - 0; }
			var r1 = 0;
			for (var i = 0; i < 20; i++) {
				writeStateInt(tcb, i);
				r1 = readBits(tcb);
			}
		""");
		JSObject tcb = (JSObject) cx.get("tcb");
		assertEquals(5, tcb.shape.getOffset("state"));
		assertEquals(JSShape.TYPE_INT, tcb.shape.getBaseType(5), "tcb.state should stay TYPE_INT for setPropInt writes");
		assertEquals(3.0, ((Number) cx.get("r1")).doubleValue());
		cx.eval("writeStateDouble(tcb, 5);");
		assertEquals(JSShape.TYPE_DOUBLE, tcb.shape.getBaseType(5), "setPropDouble must widen TYPE_INT -> TYPE_DOUBLE without runtime int32 guard");

		// 1. Widening via setPropDouble & setProp: -0, 2^31, 0xFFFFFFFF (ToInt32 == -1), 1.5, NaN, Infinity
		assertEquals(1.0, ((Number) cx.eval("""
			function testWidening() {
				var o = {};
				o.x = 1;
				function setD(obj, v) { obj.x = v - 0; }
				function setO(obj, v) { obj.x = v; }
				function getI(obj) { return obj.x | 0; }
				for (var i = 0; i < 10; i++) {
					setD(o, i);
					if (getI(o) !== i) return -1;
				}
				// -0 must widen and preserve Object.is(-0)
				setD(o, -0);
				if (!Object.is(o.x, -0)) return -2;
				if (getI(o) !== 0) return -3;

				// 0xFFFFFFFF (4294967295): ToInt32 MUST be -1, not 2147483647
				var o2 = {};
				o2.x = 5;
				for (var j = 0; j < 10; j++) {
					setD(o2, j);
					if (getI(o2) !== j) return -4;
				}
				setD(o2, 4294967295);
				if (o2.x !== 4294967295) return -5;
				if (getI(o2) !== -1) return -6;

				// 2^31 (2147483648): ToInt32 MUST be -2147483648
				var o3 = {};
				o3.x = 5;
				setO(o3, 2147483648);
				if (getI(o3) !== -2147483648) return -7;

				// Fractional, NaN, Infinity via setO on warmed TYPE_INT site
				var o4 = {};
				o4.x = 10;
				for (var k = 0; k < 5; k++) setO(o4, k);
				setO(o4, 1.5);
				if (o4.x !== 1.5 || getI(o4) !== 1) return -8;
				setO(o4, NaN);
				if (!Number.isNaN(o4.x) || getI(o4) !== 0) return -9;
				setO(o4, Infinity);
				if (o4.x !== Infinity || getI(o4) !== 0) return -10;
				setO(o4, "42");
				if (o4.x !== "42" || getI(o4) !== 42) return -11;
				return 1;
			}
			testWidening();
		""")).doubleValue());

		// 2. copyProp: TYPE_DOUBLE (4294967295 / -0) -> TYPE_INT must widen dst
		assertEquals(1.0, ((Number) cx.eval("""
			function testCopyPropWidening() {
				function copy(dst, src) { dst.v = src.v; }
				function bits(o) { return o.v | 0; }
				var a = {}; a.v = 1;
				var b = {}; b.v = 2;
				for (var i = 0; i < 10; i++) {
					copy(a, b);
					if (bits(a) !== 2) return -1;
				}
				var dbl = {}; dbl.v = 4294967295;
				copy(a, dbl);
				if (a.v !== 4294967295) return -2;
				if (bits(a) !== -1) return -3;

				var negZero = {}; negZero.v = -0;
				var c = {}; c.v = 7;
				copy(c, negZero);
				if (!Object.is(c.v, -0)) return -4;
				return 1;
			}
			testCopyPropWidening();
		""")).doubleValue());

		// 3. Offset-equivalent & heterogenous polymorphic & megamorphic getPropInt / setPropDouble / setProp
		assertEquals(1.0, ((Number) cx.eval("""
			function testPolyAndMega() {
				function readInt(o) { return o.k | 0; }
				function readDbl(o) { return o.k + 0.5; }
				function writeDbl(o, v) { o.k = v + 0; }
				function writeObj(o, v) { o.k = v; }

				// Offset-equivalent: k at offset 0 with TYPE_INT, then TYPE_DOUBLE, then TYPE_OBJECT
				var s1 = {}; s1.k = 10; s1.a = 1;
				var s2 = {}; s2.k = 20; s2.b = 2;
				var s3 = {}; s3.k = 4294967295; s3.c = 3;
				var s4 = {}; s4.k = "77"; s4.d = 4;
				for (var i = 0; i < 5; i++) {
					if (readInt(s1) !== 10) return -1;
					if (readInt(s2) !== 20) return -2;
				}
				if (readInt(s3) !== -1) return -3;
				if (readInt(s4) !== 77) return -4;
				if (readDbl(s1) !== 10.5 || readDbl(s3) !== 4294967295.5) return -5;

				// Heterogenous offsets + megamorphic (> 6 shapes)
				var objs = [];
				for (var m = 0; m < 10; m++) {
					var obj = {};
					for (var p = 0; p < m; p++) obj["pad_" + m + "_" + p] = p;
					obj.k = m + 1;
					objs.push(obj);
				}
				for (var round = 0; round < 3; round++) {
					for (var m = 0; m < objs.length; m++) {
						writeDbl(objs[m], m + 100);
						if (readInt(objs[m]) !== m + 100) return -6;
					}
				}
				// Now widen one megamorphic TYPE_INT slot to TYPE_DOUBLE via writeDbl & another via writeObj
				writeDbl(objs[5], 4294967295);
				if (readInt(objs[5]) !== -1) return -7;
				writeObj(objs[6], 2147483648);
				if (readInt(objs[6]) !== -2147483648) return -8;
				writeObj(objs[7], "99");
				if (readInt(objs[7]) !== 99) return -9;

				// Index setter on TYPE_INT slot must widen properly
				var idxObj = {}; idxObj.k = 3;
				function setByKey(o, key, val) { o[key] = val; }
				for (var t = 0; t < 5; t++) setByKey(idxObj, "k", t);
				setByKey(idxObj, "k", 4294967295);
				if ((idxObj.k | 0) !== -1) return -10;

				// Object.defineProperty preserves / widens TYPE_INT cleanly
				var defObj = {};
				Object.defineProperty(defObj, "n", { value: 12, writable: true, enumerable: true, configurable: true });
				Object.defineProperty(defObj, "n", { enumerable: false });
				if ((defObj.n | 0) !== 12) return -11;
				Object.defineProperty(defObj, "n", { value: -0 });
				if (!Object.is(defObj.n, -0)) return -12;
				return 1;
			}
			testPolyAndMega();
		""")).doubleValue());
	}

	@Test
	public void testSetPropIntPathsAndMonotonicSemantics() {
		JSContext cx = new JSContext();
		cx.eval("""
			function runSetPropIntSuite() {
				var o = {};
				o.s = 1;
				// Bitwise direct & compound assignments + needResult
				var r1 = (o.s = o.s | 4);
				if (r1 !== 5 || typeof r1 !== "number") return -1;
				o.s &= 3;
				if (o.s !== 1) return -2;
				var r2 = (o.s |= 6);
				if (r2 !== 7 || o.s !== 7) return -3;
				o.s ^= 2;
				if (o.s !== 5) return -4;
				o.s <<= 2;
				if (o.s !== 20) return -5;
				o.s >>= 1;
				if (o.s !== 10) return -6;
				o.s = ~o.s;
				if (o.s !== -11) return -7;
				// >>>= must NOT go through signed setPropInt (produces 4294967295)
				o.u = -1;
				o.u >>>= 0;
				if (o.u !== 4294967295) return -8;

				// Accessor & non-writable via setPropInt
				var accLog = [];
				var accObj = {};
				Object.defineProperty(accObj, "p", {
					set: function(v) { accLog.push(typeof v + ":" + v); },
					configurable: true
				});
				for (var i = 0; i < 4; i++) accObj.p = i | 0;
				if (accLog.join(",") !== "number:0,number:1,number:2,number:3") return -9;

				var roObj = {};
				Object.defineProperty(roObj, "c", { value: 9, writable: false });
				for (var j = 0; j < 4; j++) roObj.c = j | 0;
				if (roObj.c !== 9) return -10;

				// Heterogenous & megamorphic setPropInt + overflow slot (>= 8)
				var objs = [];
				for (var m = 0; m < 10; m++) {
					var obj = {};
					for (var k = 0; k < m; k++) obj["q_" + m + "_" + k] = k;
					obj.v = 0;
					objs.push(obj);
				}
				function writeInt(t, x) { t.v = x | 0; }
				for (var round = 0; round < 3; round++) {
					for (var m = 0; m < objs.length; m++) {
						writeInt(objs[m], m * 7 + round);
						if ((objs[m].v | 0) !== m * 7 + round) return -11;
					}
				}

				// Boundary 1: -0 literal must NOT use setPropInt or classify slot as TYPE_INT
				var nz = { x: 1 };
				function setNegZeroLiteral(t) { t.x = -0; }
				for (var z = 0; z < 5; z++) setNegZeroLiteral(nz);
				if (!Object.is(nz.x, -0)) return -12;

				// Boundary 2: 2^31 literal must NOT use setPropInt (must preserve 2147483648, ToInt32 == -2147483648)
				var b31 = { x: 1 };
				function setPow2_31(t) { t.x = 2147483648; }
				for (var b = 0; b < 5; b++) setPow2_31(b31);
				if (b31.x !== 2147483648 || (b31.x | 0) !== -2147483648) return -13;

				// Boundary 3: += overflow across int32 max followed by setProp
				var ov = { n: 2147483647 };
				function setGenericProp(t, val) { t.n = val; }
				function readGenericInt(t) { return t.n | 0; }
				for (var w = 0; w < 5; w++) {
					setGenericProp(ov, 2147483647);
					if (readGenericInt(ov) !== 2147483647) return -14;
				}
				ov.n += 1;
				if (ov.n !== 2147483648 || readGenericInt(ov) !== -2147483648) return -15;
				setGenericProp(ov, 42);
				if (ov.n !== 42 || readGenericInt(ov) !== 42) return -16;
				setGenericProp(ov, 2147483649);
				if (ov.n !== 2147483649 || readGenericInt(ov) !== -2147483647) return -17;
				return 1;
			}
			var suiteRes = runSetPropIntSuite();

			// Monotonicity: TYPE_DOUBLE slot written via setPropInt must remain TYPE_DOUBLE
			var mono = {};
			mono.d = 1.5;
			function setBit(x, v) { x.d = v | 0; }
			for (var i = 0; i < 5; i++) setBit(mono, i);
		""");

		assertEquals(1.0, ((Number) cx.get("suiteRes")).doubleValue());
		JSObject mono = (JSObject) cx.get("mono");
		assertEquals(JSShape.TYPE_DOUBLE, mono.shape.getBaseType(0), "setPropInt must not narrow TYPE_DOUBLE back to TYPE_INT");
		assertEquals(4.0, mono.getDoubleSlot(0));
	}

	@Test
	public void testV8FieldGeneralizationAndDeprecatedOldInstanceAccess() {
		JSContext cx = new JSContext();
		// V8-style field generalization: once a constructor's TYPE_INT field widens to TYPE_DOUBLE,
		// subsequent instances should be born directly in TYPE_DOUBLE without transitional shape bloat,
		// AND pre-existing old instances holding deprecated TYPE_INT shapes must remain valid and migrate cleanly.
		cx.eval("""
			function Counter(v, tag) {
				this.n = v;
				this.tag = tag;
			}
			Counter.prototype.readN = function() { return this.n | 0; };
			Counter.prototype.readRaw = function() { return this.n; };

			var old1 = new Counter(10, 1);
			var old2 = new Counter(20, 2);
			function readInt(o) { return o.n | 0; }
			function readDbl(o) { return o.n + 0.25; }
			function writeInt(o, v) { o.n = v | 0; }
			function writeDyn(o, v) { o.n = v; }
			function writeDbl(o, v) { o.n = v - 0; }

			// Warm ICs on initial (TYPE_INT, TYPE_INT) shape
			var warmSum = 0;
			for (var i = 0; i < 10; i++) {
				writeInt(old1, 10 + i);
				warmSum += readInt(old1) + old1.readN();
			}

			// Widen old2.n to TYPE_DOUBLE -> deprecates the constructor's (TYPE_INT, TYPE_INT) shape chain
			old2.n = 1.5;
			var fresh = new Counter(5, 3);

			// Access stale deprecated old1 AFTER generalization across getPropInt / getPropDouble / proto call / setPropInt
			var oldReadIntAfter = readInt(old1);
			var oldReadDblAfter = readDbl(old1);
			var oldProtoAfter = old1.readN();
			writeInt(old1, 77);
			var oldReadIntAfterSetInt = readInt(old1);

			// Interleaved access across stale old1 + generalized fresh + old2
			var polyCheck = (fresh.readRaw() + old1.readRaw() + old2.readRaw());

			// Migrate old1 to TYPE_DOUBLE via warmed writeDbl & writeDyn(-0)
			writeDbl(old1, 3.25);
			var oldAfterWidenDbl = readDbl(old1);
			writeDyn(old1, -0);
			var oldIsNegZero = Object.is(old1.n, -0);
		""");

		JSObject old1 = (JSObject) cx.get("old1");
		JSObject old2 = (JSObject) cx.get("old2");
		JSObject fresh = (JSObject) cx.get("fresh");
		assertEquals(JSShape.TYPE_DOUBLE, fresh.shape.getBaseType(0), "Fresh instance after generalization must start with TYPE_DOUBLE");
		assertSame(old2.shape, fresh.shape, "Subsequent instance must be born directly in generalized TYPE_DOUBLE shape");
		assertSame(old2.shape, old1.shape, "Old deprecated instance after double write must converge to generalized shape");

		assertEquals(19.0, ((Number) cx.get("oldReadIntAfter")).doubleValue());
		assertEquals(19.25, ((Number) cx.get("oldReadDblAfter")).doubleValue());
		assertEquals(19.0, ((Number) cx.get("oldProtoAfter")).doubleValue());
		assertEquals(77.0, ((Number) cx.get("oldReadIntAfterSetInt")).doubleValue());
		assertEquals(5.0 + 77.0 + 1.5, ((Number) cx.get("polyCheck")).doubleValue());
		assertEquals(3.5, ((Number) cx.get("oldAfterWidenDbl")).doubleValue());
		assertEquals(Boolean.TRUE, cx.get("oldIsNegZero"));
	}
}
