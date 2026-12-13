package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Mechanism B+C combined: default (no-context) realm is assembled first, then a custom realm
 * is installed, then a *different* lazy class is first accessed. The static default graph can
 * end up mixing neutral defaults with objects captured from the custom realm.
 */
public class MixedCaptureProbeTest {

	private static Object sf(Class<?> c, String n) throws Exception {
		Field f = c.getDeclaredField(n); f.setAccessible(true); return f.get(null);
	}

	@Test
	void defaultFirstThenCustomRealmSpecialClass() throws Exception {
		// 1. Build the default realm without any JSContext (CURRENT == null).
		JSObject defaultObjProto = JSContext.currentObjectPrototype();
		System.out.println("[mixed] step1 default Object.prototype=" + defaultObjProto);

		// 2. Now a custom realm appears and is first to touch LazyFunction.
		JSContext a = new JSContext();
		a.eval("Object.prototype.__onlyA__ = 1; Function;");
		JSObject aObjProto = (JSObject) a.eval("Object.prototype");

		Class<?> lazyObject = Class.forName("hope.magic.js.runtime.JSContext$LazyObject");
		Class<?> lazyFunction = Class.forName("hope.magic.js.runtime.JSContext$LazyFunction");
		JSObject staticObjProto = (JSObject) sf(lazyObject, "OBJECT_PROTOTYPE");
		JSObject staticFnProto = (JSObject) sf(lazyFunction, "FUNCTION_PROTOTYPE");

		boolean sameProto = staticFnProto.getPrototype() == staticObjProto;
		boolean capturedA = staticFnProto.getPrototype() == aObjProto;
		System.out.println("[mixed] default OBJECT_PROTOTYPE == static default (neutral) ? " + (staticObjProto == defaultObjProto));
		System.out.println("[mixed] static FUNCTION_PROTOTYPE.getPrototype() == static OBJECT_PROTOTYPE ? " + sameProto);
		System.out.println("[mixed] static FUNCTION_PROTOTYPE.getPrototype() == ctxA Object.prototype ? " + capturedA);
		Object seen = staticFnProto.getPrototype() == null ? null : staticFnProto.getPrototype().get("__onlyA__");
		System.out.println("[mixed] no-context currentFunctionPrototype().getPrototype().__onlyA__ = " + seen);

		assertTrue(seen == null || seen == hope.magic.js.runtime.JSUndefined.INSTANCE,
		 "JVM-wide default Function.prototype must not expose realm A's Object.prototype; saw __onlyA__=" + seen);
		assertTrue(sameProto,
		 "static default FUNCTION_PROTOTYPE must keep neutral default Object.prototype, but captured realm A");
	}
}
