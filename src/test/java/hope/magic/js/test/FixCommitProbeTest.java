package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import hope.magic.js.runtime.JSObject;
import org.junit.jupiter.api.Test;

/**
 * Lead probe at commit a3bd553 (the "re-entrancy" fix).
 * Records which spec-level prototype-identity invariants still fail at that commit.
 * Uses assertions only where we expect them to hold; for diagnostics we print values.
 */
public class FixCommitProbeTest {

	private static String probe(JSContext cx) {
		Object r = cx.eval("""
			var checks = {};
			checks.fnProtoOfFnProto = Object.getPrototypeOf(Function.prototype) === Object.prototype;
			checks.fnProtoOfObject   = Object.getPrototypeOf(Object) === Function.prototype;
			checks.fnProtoOfObjectIs = Object.getPrototypeOf(Object.is) === Function.prototype;
			checks.objectIsCallOk    = (function(){ try { return Object.is.call(null, 1, 1); } catch (e) { return 'THROW:' + e.name; } })();
			checks.objectIsIsFn      = typeof Object.is === 'function';
			checks.objCtorOk         = ({}).constructor === Object;
			checks.arrCtorOk         = [].constructor === Array;
			checks.protoNull         = Object.getPrototypeOf(Object.prototype) === null;
			JSON.stringify(checks);
			""");
		return String.valueOf(r);
	}

	@Test
	void reportFixCommitInvariants() {
		JSContext a = new JSContext();
		JSContext b = new JSContext();
		System.out.println("A#1=" + probe(a));
		System.out.println("B#1=" + probe(b));
		System.out.println("A#2=" + probe(a));
		System.out.println("B#2=" + probe(b));

		// Identity isolation between realms (this was already covered by ContextIsolationTest).
		JSObject aObjProto = (JSObject) a.eval("Object.prototype");
		JSObject bObjProto = (JSObject) b.eval("Object.prototype");
		JSObject aFnProto = (JSObject) a.eval("Function.prototype");
		JSObject bFnProto = (JSObject) b.eval("Function.prototype");
		JSObject aObjectCtor = (JSObject) a.eval("Object");
		JSObject bObjectCtor = (JSObject) b.eval("Object");
		System.out.println("identity: aObjProto==bObjProto -> " + (aObjProto == bObjProto));
		System.out.println("identity: aFnProto==bFnProto -> " + (aFnProto == bFnProto));
		System.out.println("identity: aObjectCtor==bObjectCtor -> " + (aObjectCtor == bObjectCtor));
		System.out.println("identity: bFnProto.proto==bObjProto -> " + (bFnProto.getPrototype() == bObjProto));
		System.out.println("identity: bObjectCtor.proto[" + bObjectCtor.getPrototype() + "] == bFnProto -> " + (bObjectCtor.getPrototype() == bFnProto));
	}
}
