package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

public class ClinitOrderDiagTest {
	private static final jdk.internal.misc.Unsafe U = jdk.internal.misc.Unsafe.getUnsafe();
	private static Object sf(Class<?> c, String n) throws Exception { Field f=c.getDeclaredField(n); f.setAccessible(true); return f.get(null); }

	@Test
	void diag() throws Exception {
		Class<?> lo = Class.forName("hope.magic.js.runtime.JSContext$LazyObject", false, ClinitOrderDiagTest.class.getClassLoader());
		Class<?> lf = Class.forName("hope.magic.js.runtime.JSContext$LazyFunction", false, ClinitOrderDiagTest.class.getClassLoader());
		System.out.println("[diag] before: LazyObject init? " + !U.shouldBeInitialized(lo) + " LazyFunction init? " + !U.shouldBeInitialized(lf) + " CURRENT=" + JSContext.current());
		JSObject d = JSContext.currentObjectPrototype();
		System.out.println("[diag] after currentObjectPrototype: LazyObject init? " + !U.shouldBeInitialized(lo) + " LazyFunction init? " + !U.shouldBeInitialized(lf) + " CURRENT=" + JSContext.current());
		JSContext a = new JSContext();
		a.eval("Object.prototype.__onlyA__ = 1;");
		System.out.println("[diag] after A init: LazyFunction init? " + !U.shouldBeInitialized(lf));
		a.eval("Function");
		System.out.println("[diag] after A eval Function: LazyFunction init? " + !U.shouldBeInitialized(lf));
		JSObject aObj = (JSObject) a.eval("Object.prototype");
		JSObject sfp = (JSObject) sf(lf, "FUNCTION_PROTOTYPE");
		JSObject sop = (JSObject) sf(lo, "OBJECT_PROTOTYPE");
		System.out.println("[diag] staticFnProto.proto == staticObjProto ? " + (sfp.getPrototype() == sop));
		System.out.println("[diag] staticFnProto.proto == A objProto ? " + (sfp.getPrototype() == aObj));
		System.out.println("[diag] staticFnProto.proto=" + sfp.getPrototype());
	}
}
