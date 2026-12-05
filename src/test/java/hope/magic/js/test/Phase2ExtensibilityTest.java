package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class Phase2ExtensibilityTest {

	@Test
	void testPreventExtensionsAndIsExtensibleBasics() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var o = { a: 1 };
			var r1 = Object.isExtensible(o);
			var ret = Object.preventExtensions(o);
			var r2 = Object.isExtensible(o);
			var r3 = (ret === o);
			// Primitives (ES6+)
			var r4 = Object.isExtensible(42) === false && Object.isExtensible("hi") === false && Object.isExtensible(null) === false && Object.isExtensible(undefined) === false;
			var r5 = Object.preventExtensions(42) === 42 && Object.preventExtensions("hi") === "hi" && Object.preventExtensions(null) === null;
			// Existing writable property can still be updated
			o.a = 99;
			// Deleting a configurable property on non-extensible object keeps it non-extensible
			delete o.a;
			var r6 = (!o.hasOwnProperty('a')) && (!Object.isExtensible(o));
			// Re-adding deleted property fails in sloppy mode
			o.a = 123;
			var r7 = !o.hasOwnProperty('a');
			// Object.defineProperty on non-extensible object throws TypeError
			var dpThrew = false;
			try {
				Object.defineProperty(o, 'b', { value: 1 });
			} catch (e) {
				dpThrew = e instanceof TypeError;
			}
			[r1, r2, r3, r4, r5, r6, r7, dpThrew].join(',');
		""");
		assertEquals("true,false,true,true,true,true,true,true", res);
	}

	@Test
	void testStrictAndSloppyAddPropertyOnNonExtensibleObject() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			function addSloppyNum(o, v) { o.x = v; }
			function addSloppyObj(o, v) { o.y = v; }
			function addStrictNum(o, v) { 'use strict'; o.x = v; }
			function addStrictObj(o, v) { 'use strict'; o.y = v; }

			// Warm up ICs on extensible objects first
			for (var i = 0; i < 50; i++) {
				var e = {};
				addSloppyNum(e, i);
				addSloppyObj(e, "s" + i);
				var e2 = {};
				addStrictNum(e2, i);
				addStrictObj(e2, "s" + i);
			}

			var ne1 = Object.preventExtensions({});
			addSloppyNum(ne1, 42);
			addSloppyObj(ne1, "hello");
			var sloppyOk = !ne1.hasOwnProperty('x') && !ne1.hasOwnProperty('y') && ne1.x === undefined && ne1.y === undefined;

			var ne2 = Object.preventExtensions({});
			var strictNumThrew = false;
			try { addStrictNum(ne2, 42); } catch (e) { strictNumThrew = e instanceof TypeError; }
			var strictObjThrew = false;
			try { addStrictObj(ne2, "hello"); } catch (e) { strictObjThrew = e instanceof TypeError; }
			var strictNoAdd = !ne2.hasOwnProperty('x') && !ne2.hasOwnProperty('y');

			[sloppyOk, strictNumThrew, strictObjThrew, strictNoAdd].join(',');
		""");
		assertEquals("true,true,true,true", res);
	}

	@Test
	void testNonExtensiblePrototypeDoesNotBlockChildPropertyAddition() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			'use strict';
			var proto = Object.preventExtensions({ inherited: 10 });
			var child = Object.create(proto);
			child.ownNum = 42;
			child.ownStr = "ok";
			[
				Object.isExtensible(proto),
				Object.isExtensible(child),
				child.inherited,
				child.ownNum,
				child.ownStr,
				child.hasOwnProperty('ownNum'),
				child.hasOwnProperty('ownStr'),
				proto.hasOwnProperty('ownNum')
			].join(',');
		""");
		assertEquals("false,true,10,42,ok,true,true,false", res);
	}

	@Test
	void testSetPrototypeOfAndProtoSetterOnNonExtensibleObject() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			var p1 = { a: 1 };
			var p2 = { b: 2 };
			var o = Object.create(p1);
			Object.preventExtensions(o);

			// Setting to the SAME prototype must succeed (no-op per ES6 9.1.2.1)
			var sameOk = (Object.setPrototypeOf(o, p1) === o);
			o.__proto__ = p1;
			var sameProtoOk = (Object.getPrototypeOf(o) === p1);

			// Setting to a DIFFERENT prototype via Object.setPrototypeOf must throw TypeError
			var spoThrew = false;
			try { Object.setPrototypeOf(o, p2); } catch (e) { spoThrew = e instanceof TypeError; }

			// Setting to null must also throw TypeError
			var spoNullThrew = false;
			try { Object.setPrototypeOf(o, null); } catch (e) { spoNullThrew = e instanceof TypeError; }

			// Setting to a DIFFERENT prototype via __proto__ must throw TypeError
			var protoThrew = false;
			try { o.__proto__ = p2; } catch (e) { protoThrew = e instanceof TypeError; }

			[sameOk, sameProtoOk, spoThrew, spoNullThrew, protoThrew, Object.getPrototypeOf(o) === p1].join(',');
		""");
		assertEquals("true,true,true,true,true,true", res);
	}

	@Test
	void testStaleICInvalidatedWhenPrototypePropertyBecomesNonWritableOrAccessor() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			// Case A: Warm up add-property IC on child objects, then defineProperty non-writable on prototype
			var protoA = {};
			function setXSloppy(o, v) { o.x = v; }
			function setXStrict(o, v) { 'use strict'; o.x = v; }

			for (var i = 0; i < 40; i++) {
				var c1 = Object.create(protoA);
				setXSloppy(c1, i);
				var c2 = Object.create(protoA);
				setXStrict(c2, "v" + i);
			}

			// Now define non-writable x on protoA (simulating freeze / defineProperty)
			Object.defineProperty(protoA, 'x', { value: 777, writable: false, configurable: true });

			var childSloppy = Object.create(protoA);
			setXSloppy(childSloppy, 123);
			var aSloppyOk = (!childSloppy.hasOwnProperty('x')) && (childSloppy.x === 777);

			var childStrict = Object.create(protoA);
			var aStrictThrew = false;
			try { setXStrict(childStrict, "blocked"); } catch (e) { aStrictThrew = e instanceof TypeError; }
			var aStrictOk = aStrictThrew && (!childStrict.hasOwnProperty('x')) && (childStrict.x === 777);

			// Case B: Warm up add-property IC, then define accessor (setter & getter-only) on prototype
			var protoB = {};
			function setYSloppy(o, v) { o.y = v; }
			function setYStrict(o, v) { 'use strict'; o.y = v; }

			for (var j = 0; j < 40; j++) {
				setYSloppy(Object.create(protoB), j);
				setYStrict(Object.create(protoB), j);
			}

			var setterCalls = [];
			Object.defineProperty(protoB, 'y', {
				get: function() { return 55; },
				set: function(v) { setterCalls.push(v); },
				configurable: true
			});

			var bChild1 = Object.create(protoB);
			setYSloppy(bChild1, 99);
			var bChild2 = Object.create(protoB);
			setYStrict(bChild2, 100);
			var bSetterOk = (!bChild1.hasOwnProperty('y')) && (!bChild2.hasOwnProperty('y')) && (setterCalls.join(',') === '99,100');

			// Switch protoB.y to getter-only accessor
			Object.defineProperty(protoB, 'y', {
				get: function() { return 88; },
				set: undefined,
				configurable: true
			});
			var bChild3 = Object.create(protoB);
			setYSloppy(bChild3, 1);
			var bGetterOnlySloppyOk = (!bChild3.hasOwnProperty('y')) && (bChild3.y === 88);

			var bChild4 = Object.create(protoB);
			var bGetterOnlyStrictThrew = false;
			try { setYStrict(bChild4, 1); } catch (e) { bGetterOnlyStrictThrew = e instanceof TypeError; }

			// Case C: Non-extensible prototype with existing non-writable property (simulated freeze)
			var protoC = {};
			function setZ(o, v) { 'use strict'; o.z = v; }
			for (var k = 0; k < 40; k++) { setZ(Object.create(protoC), k); }
			Object.defineProperty(protoC, 'z', { value: 5, writable: false, configurable: false });
			Object.preventExtensions(protoC);
			var cChild = Object.create(protoC);
			var cThrew = false;
			try { setZ(cChild, 6); } catch (e) { cThrew = e instanceof TypeError; }
			var cOk = cThrew && !cChild.hasOwnProperty('z') && cChild.z === 5;

			[aSloppyOk, aStrictOk, bSetterOk, bGetterOnlySloppyOk, bGetterOnlyStrictThrew, cOk].join(',');
		""");
		assertEquals("true,true,true,true,true,true", res);
	}

	@Test
	void testContextCreationAndDisposalDoesNotLeakProtoSites() {
		List<WeakReference<JSContext>> refs = new ArrayList<>();
		for (int i = 0; i < 400; i++) {
			JSContext cx = new JSContext();
			cx.eval("function f(o, v) { o.p = v; } var a = {}; f(a, 1); f({}, 2);");
			refs.add(new WeakReference<>(cx));
		}
		for (int attempt = 0; attempt < 5; attempt++) {
			System.gc();
			try { Thread.sleep(30); } catch (InterruptedException ignored) {}
		}
		long collected = refs.stream().filter(r -> r.get() == null).count();
		assertTrue(collected >= 300, "Expected discarded JSContexts with registered protoSites to be GC'd, but only " + collected + "/400 were collected");
	}

	@Test
	void testArrayPreventExtensionsDenseHoleySparseAndPop() {
		JSContext cx = new JSContext();
		Object res = cx.eval("""
			// 1. Dense double array
			var a = [1, 2, 3];
			Object.preventExtensions(a);
			var r1 = !Object.isExtensible(a);
			a[0] = 10; // existing element update allowed
			var r2 = (a[0] === 10);
			a[3] = 40; // sloppy out-of-bounds add silently ignored
			var r3 = (a.length === 3 && a[3] === undefined);
			var pushThrew = false;
			try { a.push(99); } catch (e) { pushThrew = e instanceof TypeError; }
			var r4 = pushThrew && a.length === 3;

			// 2. pop() on non-extensible array preserves non-extensible invariant for subsequent push()
			var popped = a.pop();
			var pushAfterPopThrew = false;
			try { a.push(77); } catch (e) { pushAfterPopThrew = e instanceof TypeError; }
			var r5 = (popped === 3 && a.length === 2 && pushAfterPopThrew);

			// 3. delete creates a hole; writing back to that hole must be rejected
			delete a[0];
			a[0] = 555;
			var r6 = !(0 in a) && a[0] === undefined && a[1] === 2;

			// 4. Holey array at preventExtensions time
			var h = [1, 2, 3]; delete h[1];
			Object.preventExtensions(h);
			h[1] = 2; // hole cannot be filled
			h[0] = 11; // existing element can be updated
			var r7 = (h[0] === 11 && !(1 in h) && h[2] === 3);

			// 5. Sparse array
			var sp = [];
			sp[5000] = "ok";
			Object.preventExtensions(sp);
			sp[5000] = "updated";
			sp[5001] = "blocked";
			var r8 = (sp[5000] === "updated" && !(5001 in sp) && sp.length === 5001);

			// 6. Object.defineProperty on new index throws TypeError
			var dpThrew = false;
			try { Object.defineProperty(a, '9', { value: 1 }); } catch (e) { dpThrew = e instanceof TypeError; }

			[r1, r2, r3, r4, r5, r6, r7, r8, dpThrew].join(',');
		""");
		assertEquals("true,true,true,true,true,true,true,true,true", res);
	}

	@Test
	void testJsonParseProtoCreatesOwnDataProperty() {
		JSContext cx = new JSContext();
		Object res = cx.eval(
		 "var o = JSON.parse('{\"__proto__\": {\"polluted\": 1}}');\n" +
		 "[o.hasOwnProperty('__proto__'), o['__proto__'].polluted, o.polluted === undefined, Object.getPrototypeOf(o) === Object.prototype].join(',');"
		);
		assertEquals("true,1,true,true", res);
	}
}
