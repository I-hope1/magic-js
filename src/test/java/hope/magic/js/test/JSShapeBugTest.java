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
}
