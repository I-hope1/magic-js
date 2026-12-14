package hope.magic.js.test;

import hope.magic.js.compiler.JSCompiler;
import hope.magic.js.runtime.*;
import org.junit.jupiter.api.Test;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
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
		direct.setShape(direct.shape.addProperty(pid, (byte) (JSShape.TYPE_DOUBLE | JSShape.FLAG_NOT_ENUMERABLE | JSShape.FLAG_NOT_CONFIGURABLE)));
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
	public void testExactInt32ClassificationAndUnifiedNumericShape() {
		assertTrue(JSCompiler.isExactInt32(0.0));
		assertFalse(JSCompiler.isExactInt32(-0.0), "-0.0 must not be classified as exact int32");
		assertTrue(JSCompiler.isExactInt32(1.0));
		assertTrue(JSCompiler.isExactInt32(-1.0));
		assertTrue(JSCompiler.isExactInt32(Integer.MAX_VALUE));
		assertTrue(JSCompiler.isExactInt32(Integer.MIN_VALUE));
		assertFalse(JSCompiler.isExactInt32((double) Integer.MAX_VALUE + 1.0));
		assertFalse(JSCompiler.isExactInt32((double) Integer.MIN_VALUE - 1.0));
		assertFalse(JSCompiler.isExactInt32(4294967295.0));
		assertFalse(JSCompiler.isExactInt32(1.5));
		assertFalse(JSCompiler.isExactInt32(Double.NaN));
		assertFalse(JSCompiler.isExactInt32(Double.POSITIVE_INFINITY));
		assertFalse(JSCompiler.isExactInt32(Double.NEGATIVE_INFINITY));

		JSObject o = new JSObject();
		o.put("x", 42);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(0));
		JSShape numShape = o.shape;

		o.putDouble("x", Integer.MIN_VALUE);
		assertSame(numShape, o.shape, "Writing another int32 keeps unified TYPE_DOUBLE shape");
		assertEquals(Integer.MIN_VALUE, FastAccessor.getSlot0DoubleAsInt(o));

		o.putDouble("x", -0.0);
		assertSame(numShape, o.shape, "Writing -0.0 keeps unified TYPE_DOUBLE shape");
		assertEquals(Double.doubleToRawLongBits(-0.0), Double.doubleToRawLongBits(o.getDoubleSlot(0)));

		o.putDouble("x", 7.0);
		assertSame(numShape, o.shape);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(0));

		// Overflow slot (>= 8)
		for (int i = 1; i <= 9; i++) {
			o.putDouble("p" + i, i);
		}
		int off9 = o.shape.getOffset("p9");
		assertEquals(9, off9);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(off9));
		assertEquals(9, FastAccessor.getJSObjSlotAsInt(off9, o));
		o.putDouble("p9", 9.25);
		assertEquals(JSShape.TYPE_DOUBLE, o.shape.getBaseType(off9));
	}

	@Test
	public void testNumericICAndBitwiseSemantics() {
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
		assertEquals(JSShape.TYPE_DOUBLE, tcb.shape.getBaseType(5));
		assertEquals(3.0, ((Number) cx.get("r1")).doubleValue());
		cx.eval("writeStateDouble(tcb, 5);");
		assertEquals(JSShape.TYPE_DOUBLE, tcb.shape.getBaseType(5));

		// 1. Numeric writes across -0, 2^31, 0xFFFFFFFF (ToInt32 == -1), 1.5, NaN, Infinity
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
	public void testDenseDoubleArrayB2SemanticsAndSafety() {
		JSContext cx = new JSContext();
		assertEquals(1.0, ((Number) cx.eval("""
			function runB2Suite() {
				// 1. Block-dominated var + dense double array stencil (navierDense pattern)
				var N = 32;
				var size = (N + 2) * (N + 2);
				var x = new Array(size);
				var x0 = new Array(size);
				for (var i = 0; i < size; i++) {
					x[i] = (i & 15) * 0.1;
					x0[i] = ((i * 3) & 7) * 0.25;
				}
				var row = N + 2;
				var a = 0.125;
				var invC = 1.0 / (1.0 + 4.0 * a);
				for (var iter = 0; iter < 50; iter++) {
					for (var j = 1; j <= N; j++) {
						var idx = j * row + 1;
						for (var k = 1; k <= N; k++) {
							x[idx] = (x0[idx] + a * (x[idx - 1] + x[idx + 1] + x[idx - row] + x[idx + row])) * invC;
							idx++;
						}
					}
				}
				if (!Number.isFinite(x[row * 16 + 16])) return -1;

				// 2. Sparse holes must produce undefined (and NaN in +), NOT 0
				function checkHoles() {
					var h = new Array(5);
					h[1] = 10;
					var v = h[0];
					if (v !== undefined || typeof v !== "undefined") return -2;
					if (!Number.isNaN((h[0] + h[1]) * 1)) return -3;
					if (!Number.isNaN((h[0] + h[2]) * 1)) return -4;
					return 1;
				}
				if (checkHoles() !== 1) return -5;

				// 3. Edge-case keys: -0, float, negative, NaN, out-of-bounds
				function checkEdgeKeys() {
					var arr = [10, 20, 30];
					arr[1.5] = 7.5;
					arr[-1] = 9.5;
					arr[NaN] = 11.5;
					var sum = (arr[-0] + arr[1.5]) * 1 + (arr[-1] + arr[NaN]) * 1;
					if (sum !== 10 + 7.5 + 9.5 + 11.5) return -6;
					var oob = arr[99];
					if (oob !== undefined) return -7;
					return 1;
				}
				if (checkEdgeKeys() !== 1) return -8;

				// 4. String concatenation preservation
				function checkStringConcat() {
					var sArr = ["1", "2"];
					if ((sArr[0] + sArr[1]) * 1 !== 12) return -9;
					var mixed = [1, "2"];
					if ((mixed[0] + mixed[1]) * 1 !== 12) return -10;
					var num = [1, 2];
					var s = "3";
					if ((num[0] + s) !== "13") return -11;
					if ((num[0] + "3") !== "13" || ("3" + num[0]) !== "31") return -12;
					return 1;
				}
				if (checkStringConcat() !== 1) return -13;

				// 5. Local & global Array constructor shadowing + escape disqualification
				function checkShadowLocal() {
					var Array = function() { return ["1", "2"]; };
					var arr = new Array(2);
					return (arr[0] + arr[1]) * 1;
				}
				if (checkShadowLocal() !== 12) return -14;

				function checkShadowGlobal() {
					var arr = new Array(2);
					return (arr[0] + arr[1]) * 1;
				}
				if (Number.isNaN(checkShadowGlobal()) !== true) return -15; // holes -> NaN when Array is real
				var OrigArray = globalThis.Array;
				try {
					globalThis.Array = function() { return ["1", "2"]; };
					if (checkShadowGlobal() !== 12) return -16;
				} finally {
					globalThis.Array = OrigArray;
				}

				function mutateOther(a) { a[0] = "9"; }
				function checkEscape() {
					var arr = [1, 2];
					mutateOther(arr);
					return (arr[0] + arr[1]) * 1;
				}
				if (checkEscape() !== 92) return -17;

				// 6. Array.prototype numeric key mutation guard (PROTO_NUMERIC_KEY_DIRTY)
				function readProtoHole() {
					var h = new Array(2);
					h[1] = 5;
					return h[0] + h[1];
				}
				// Warmup fast path first
				for (var w = 0; w < 5; w++) {
					if (!Number.isNaN(readProtoHole())) return -18;
				}
				try {
					Array.prototype[0] = "7";
					if (readProtoHole() !== "75") return -19;
				} finally {
					delete Array.prototype[0];
				}
				return 1;
			}
			runB2Suite();
		""")).doubleValue());
	}

	@Test
	public void testAdversarialPolyAlternationAndShapeFallback() throws Throwable {
		MethodHandles.Lookup lookup = MethodHandles.lookup();
		MethodType getObjType = MethodType.methodType(Object.class, Object.class);
		MethodType getDblType = MethodType.methodType(double.class, Object.class);
		MethodType setObjType = MethodType.methodType(void.class, Object.class, Object.class);
		MethodType setDblType = MethodType.methodType(void.class, Object.class, double.class);

		ChainedCallSite getObjSite = (ChainedCallSite) JSLinker.bootstrapGetProp(lookup, "getProp", getObjType, "cur");
		ChainedCallSite getDblSite = (ChainedCallSite) JSLinker.bootstrapGetPropDouble(lookup, "getPropDouble", getDblType, "num");
		ChainedCallSite setObjSite = (ChainedCallSite) JSLinker.bootstrapSetProp(lookup, "setProp", setObjType, "cur");
		ChainedCallSite setDblSite = (ChainedCallSite) JSLinker.bootstrapSetPropDouble(lookup, "setPropDouble", setDblType, "num");

		// Two shapes sharing offset for 'cur' (OBJECT) and 'num' (DOUBLE) with differing 'tag' base type -> offsetEquivalent 2-shape
		JSObject s1 = new JSObject();
		s1.put("cur", "tcb1");
		s1.put("num", 10.0);
		s1.put("tag", null);

		JSObject s2 = new JSObject();
		s2.put("cur", "tcb2");
		s2.put("num", 20.0);
		s2.put("tag", 42.0);

		JSObject s3 = new JSObject();
		s3.put("cur", "tcb3");
		s3.put("num", 30.0);
		s3.put("tag", true);
		s3.put("extra", 1.0);

		MethodHandle getObjMh = getObjSite.dynamicInvoker();
		MethodHandle getDblMh = getDblSite.dynamicInvoker();
		MethodHandle setObjMh = setObjSite.dynamicInvoker();
		MethodHandle setDblMh = setDblSite.dynamicInvoker();

		// 1. 50/50 2-shape alternation across get/set sites
		JSObject[] two = { s1, s2 };
		double sum = 0.0;
		for (int i = 0; i < 20_000; i++) {
			JSObject o = two[i & 1];
			setObjMh.invokeExact((Object) o, (Object) ((i & 1) == 0 ? "tcb1" : "tcb2"));
			setDblMh.invokeExact((Object) o, (double) ((i & 1) == 0 ? 10.0 : 20.0));
			Object cur = getObjMh.invokeExact((Object) o);
			assertEquals((i & 1) == 0 ? "tcb1" : "tcb2", cur);
			sum += (double) getDblMh.invokeExact((Object) o);
		}
		assertEquals(20_000 / 2.0 * 30.0, sum, 1e-6);
		assertEquals(2, getObjSite.getPolyCount());
		assertEquals(2, getDblSite.getPolyCount());
		assertEquals(2, setObjSite.getPolyCount());
		assertEquals(2, setDblSite.getPolyCount());
		assertTrue(getObjSite.isOffsetEquivalent());
		assertTrue(setObjSite.isOffsetEquivalent());
		assertTrue(getObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertTrue(setObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertFalse(getObjSite.isMegamorphic());
		assertFalse(setObjSite.isMegamorphic());

		// 2. Introduce 3rd offset-equivalent shape and rotate all 3 shapes cleanly
		//    (offset-equivalent sites already guarded by isMatchPropAndBaseTypeAtInline handle s3 directly with 0 relink!)
		JSObject[] three = { s1, s2, s3 };
		for (int i = 0; i < 15_000; i++) {
			JSObject o = three[i % 3];
			String expectedCur = "v" + (i % 3);
			double expectedNum = (i % 3) + 1.5;
			setObjMh.invokeExact((Object) o, (Object) expectedCur);
			setDblMh.invokeExact((Object) o, expectedNum);
			assertEquals(expectedCur, getObjMh.invokeExact((Object) o));
			assertEquals(expectedNum, (double) getDblMh.invokeExact((Object) o), 1e-9);
		}
		assertTrue(getObjSite.getPolyCount() >= 2 && getObjSite.getPolyCount() <= 3);
		assertTrue(getDblSite.getPolyCount() >= 2 && getDblSite.getPolyCount() <= 3);
		assertTrue(setObjSite.getPolyCount() >= 2 && setObjSite.getPolyCount() <= 3);
		assertTrue(setDblSite.getPolyCount() >= 2 && setDblSite.getPolyCount() <= 3);
		assertTrue(getObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertTrue(setObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertFalse(getObjSite.isMegamorphic());

		// 2b. Introduce 4th shape with DIFFERENT offset -> getter upgrades cleanly to flat poly switch without hitting megamorphic;
		//     offset-equivalent setters serve heterogeneous shapes cleanly through SET_MEGAMORPHIC / fallback.
		JSObject sDiff = new JSObject();
		sDiff.put("pad", 99.0);
		sDiff.put("cur", "tcbDiff");
		sDiff.put("num", 40.0);
		JSObject[] rotated = { s1, s2, sDiff };
		for (int i = 0; i < 9_000; i++) {
			JSObject o = rotated[i % 3];
			String expectedCur = "d" + (i % 3);
			double expectedNum = (i % 3) + 2.5;
			setObjMh.invokeExact((Object) o, (Object) expectedCur);
			setDblMh.invokeExact((Object) o, expectedNum);
			assertEquals(expectedCur, getObjMh.invokeExact((Object) o));
			assertEquals(expectedNum, (double) getDblMh.invokeExact((Object) o), 1e-9);
		}
		assertFalse(getObjSite.isOffsetEquivalent());
		assertTrue(getObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertTrue(setObjSite.getRelinkCount() <= 8, "relinkCount must stay bounded");
		assertFalse(getObjSite.isMegamorphic());

		// 2c. 8 distinct offset-equivalent shapes on setProp/setPropDouble (> MAX_CHAIN_DEPTH=5) must promote to megamorphic cleanly
		JSContext cxMega = new JSContext();
		Object megaRes = cxMega.eval("""
			var sum = 0;
			for (var r = 0; r < 8; r++) {
				function LocalState(v) { this.x = v; this.y = "s" + r; }
				var st = new LocalState(r);
				for (var k = 0; k < 500; k++) {
					st.x = st.x + 1;
				}
				sum += st.x;
			}
			sum;
		""");
		assertEquals(8 * 500 + 28.0, ((Number) megaRes).doubleValue(), 1e-9);

		// 3. End-to-end JS compiled 50/50 2-shape & 3-shape rotation (int, double, object get/set)
		JSContext cx = new JSContext();
		Object jsRes = cx.eval("""
			function makeA(v) { this.flag = null; this.x = v; this.ref = { v: v }; }
			function makeB(v) { this.flag = 1; this.x = v; this.ref = { v: v * 2 }; }
			function makeC(v) { this.flag = "c"; this.x = v; this.ref = { v: v * 3 }; }
			function step2(o, i) {
				var r = o.ref.v + (o.x | 0) + (o.x * 1.5);
				o.x = i & 7;
				o.ref = { v: i & 3 };
				return r;
			}
			var a = new makeA(1), b = new makeB(2), c = new makeC(3);
			var twoArr = [a, b];
			var acc = 0;
			for (var i = 0; i < 15000; i++) {
				acc += step2(twoArr[i & 1], i);
			}
			var threeArr = [a, b, c];
			for (var j = 0; j < 15000; j++) {
				acc += step2(threeArr[j % 3], j);
			}
			acc;
		""");
		assertTrue(((Number) jsRes).doubleValue() > 0.0);
	}

	@Test
	public void testTwoShapeMutationDeleteProtoAndSetterCombos() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function Base() {}
			Base.prototype.x = 100;
			function makeOne() { this.mode = null; this.x = 10; this.obj = "init"; }
			makeOne.prototype = Base.prototype;
			function makeTwo() { this.mode = 1; this.x = 20; this.obj = "init2"; }
			makeTwo.prototype = Base.prototype;

			function readObj(o) { return o.obj; }
			function readNum(o) { return o.x + 1; }
			function writeObj(o, v) { o.obj = v; }
			function writeNum(o, v) { o.x = v; }

			var o1 = new makeOne();
			var o2 = new makeTwo();
			// Warmup into 2-shape offsetEquivalent guards on both get and set
			for (var i = 0; i < 6000; i++) {
				var o = (i & 1) === 0 ? o1 : o2;
				writeObj(o, (i & 1) === 0 ? "a" : "b");
				writeNum(o, (i & 1) === 0 ? 10 : 20);
				if (readObj(o) !== ((i & 1) === 0 ? "a" : "b")) return -1;
				if (readNum(o) !== ((i & 1) === 0 ? 11 : 21)) return -2;
			}

			// 1. Null-to-number & number-to-object type transition on warmed 2-shape setters/getters
			writeObj(o1, 123);
			if (readObj(o1) !== 123) return -3;
			writeNum(o2, "str");
			if (readNum(o2) !== "str1") return -4;

			// 2. Delete property on one instance -> falls back cleanly to Base.prototype.x
			if (!delete o1.x) return -5;
			if (readNum(o1) !== 101) return -6;

			// 3. Mutate prototype value + verify read sees update
			Base.prototype.x = 250;
			if (readNum(o1) !== 251) return -7;

			// 4. Re-add deleted property and define accessor on o1.obj
			writeNum(o1, 77);
			if (readNum(o1) !== 78) return -8;
			var accVal = 0;
			Object.defineProperty(o1, "obj", {
				get: function() { return accVal + 5; },
				set: function(v) { accVal = v * 2; },
				configurable: true
			});
			writeObj(o1, 9);
			if (readObj(o1) !== 23) return -9;
			if (readObj(o2) !== "b") return -10;
			1;
		""");
		assertEquals(1.0, ((Number) res).doubleValue());
	}
}
