package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import hope.magic.js.runtime.JSContext.JSBuiltinMethod;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lead probe: mechanism-level static-default capture.
 *
 * Mechanism C ("install custom realm first, then first access a special lazy class"):
 * if a JVM-wide static default (LazyObject/LazyFunction/LazyArray ...) is class-initialized
 * while CURRENT == ctxA, do its object graph / realm bindings capture ctxA?
 *
 * Expected clean behaviour: JVM-wide static defaults must NOT reference any per-context object
 * or bound realm. Failure demonstrates the initialisation-order mechanism is still broken.
 */
public class StaticCaptureProbeTest {

	private static Object staticField(Class<?> cls, String name) throws Exception {
		Field f = cls.getDeclaredField(name);
		f.setAccessible(true);
		return f.get(null);
	}

	@Test
	void staticDefaultsMustNotCaptureFirstRealm() throws Exception {
		// ---- Scenario C: a custom realm is installed and initialised FIRST ----
		JSContext ctxA = new JSContext();
		ctxA.eval("Object.prototype.__onlyA__ = 1; var arr = [1]; arr.push(2); var p = Promise.resolve(1);");

		JSObject aObjProto = (JSObject) ctxA.eval("Object.prototype");
		JSObject aFnProto  = (JSObject) ctxA.eval("Function.prototype");
		JSObject aArrProto = (JSObject) ctxA.eval("Array.prototype");

		Class<?> lazyObject   = Class.forName("hope.magic.js.runtime.JSContext$LazyObject");
		Class<?> lazyFunction = Class.forName("hope.magic.js.runtime.JSContext$LazyFunction");
		Class<?> lazyArray    = Class.forName("hope.magic.js.runtime.JSContext$LazyArray");

		JSObject staticObjProto  = (JSObject) staticField(lazyObject, "OBJECT_PROTOTYPE");
		JSObject staticObject    = (JSObject) staticField(lazyObject, "OBJECT");
		JSObject staticFnProto   = (JSObject) staticField(lazyFunction, "FUNCTION_PROTOTYPE");
		JSObject staticFunction  = (JSObject) staticField(lazyFunction, "FUNCTION");
		JSObject staticArrProto  = (JSObject) staticField(lazyArray, "ARRAY_PROTOTYPE");
		JSObject staticArray     = (JSObject) staticField(lazyArray, "ARRAY");

		System.out.println("[capture] static OBJECT_PROTOTYPE == ctxA Object.prototype ? " + (staticObjProto == aObjProto));
		System.out.println("[capture] static FUNCTION_PROTOTYPE.getPrototype() == static OBJECT_PROTOTYPE ? "
		 + (staticFnProto.getPrototype() == staticObjProto));
		System.out.println("[capture] static FUNCTION_PROTOTYPE.getPrototype() == ctxA Object.prototype ? "
		 + (staticFnProto.getPrototype() == aObjProto));
		System.out.println("[capture] static OBJECT.getPrototype() == static OBJECT_PROTOTYPE ? "
		 + (staticObject.getPrototype() == staticObjProto));
		System.out.println("[capture] static ARRAY.getPrototype() == static FUNCTION_PROTOTYPE ? "
		 + (staticArray.getPrototype() == staticFnProto));
		System.out.println("[capture] static ARRAY.getPrototype() == ctxA Function.prototype ? "
		 + (staticArray.getPrototype() == aFnProto));
		System.out.println("[capture] static ARRAY_PROTOTYPE.getPrototype() == static OBJECT_PROTOTYPE ? "
		 + (staticArrProto.getPrototype() == staticObjProto));
		System.out.println("[capture] static ARRAY_PROTOTYPE.getPrototype() == ctxA Array.prototype ? "
		 + (staticArrProto.getPrototype() == aArrProto));

		// realm binding captured inside JVM-wide static methods?
		Object staticToString = staticObjProto.get("hasOwnProperty");
		System.out.println("[capture] static OBJECT_PROTOTYPE.hasOwnProperty class = " + staticToString.getClass().getName());
		if (staticToString instanceof JSBuiltinMethod m) {
			System.out.println("[capture] static OBJECT_PROTOTYPE.hasOwnProperty.realm == ctxA ? " + (m.realm == ctxA));
		}
		Object staticIsArray = staticFunction.get("prototype"); // placeholder to avoid unused warning

		// ---- Desired invariant: no JVM-wide default may reference per-context state ----
		assertNotSame(aObjProto, staticObjProto,
		 "static default OBJECT_PROTOTYPE must not be ctxA's Object.prototype");
		assertSame(staticObjProto, staticFnProto.getPrototype(),
		 "static default FUNCTION_PROTOTYPE must keep the JVM-wide default Object.prototype as [[Prototype]]; "
		 + "actual captured=" + staticFnProto.getPrototype());
		assertSame(staticFnProto, staticArray.getPrototype(),
		 "static default ARRAY must keep the JVM-wide default Function.prototype as [[Prototype]]; "
		 + "actual captured=" + staticArray.getPrototype());
		if (staticToString instanceof JSBuiltinMethod m) {
			assertNull(m.realm,
			 "static default builtin method must not be bound to a per-context realm; actual realm=" + m.realm);
		}

		// ---- fresh realm B must be unaffected ----
		JSContext ctxB = new JSContext();
		Object bObjProto = ctxB.eval("Object.prototype");
		assertNotSame(bObjProto, aObjProto, "realm B Object.prototype must differ from realm A");
	}
}
