package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

/**
 * Probe: does the static shared LazyArray.VALUES_FN (injected into every JSArguments)
 * leak across realms? First realm A triggers LazyArray clinit, then realm B uses arguments
 * iterator. Checks object identity, [[Prototype]] resolution and property visibility.
 */
public class CrossRealmSharedProbeTest {

	@Test
	void argumentsIteratorFunctionIsSharedAcrossRealms() {
		JSContext a = new JSContext();
		// Trigger LazyArray clinit under realm A (CURRENT=A) and grab the arguments iterator fn.
		Object iterA = a.eval("(function(){ return arguments[Symbol.iterator]; })(1)");
		Object aFnProto = a.eval("Function.prototype");
		System.out.println("[xrealm] iterA class=" + iterA.getClass().getName());

		JSContext b = new JSContext();
		b.set("iterA", iterA);
		b.set("aFnProto", aFnProto);
		Object iterB = b.eval("(function(){ return arguments[Symbol.iterator]; })(1)");
		System.out.println("[xrealm] iterA == iterB (same shared object) ? " + (iterA == iterB));
		System.out.println("[xrealm] B: typeof iterA = " + b.eval("typeof iterA"));
		System.out.println("[xrealm] B: Object.getPrototypeOf(iterA) === B Function.prototype ? "
		 + b.eval("Object.getPrototypeOf(iterA) === Function.prototype"));
		System.out.println("[xrealm] B: Object.getPrototypeOf(iterA) === A Function.prototype ? "
		 + b.eval("Object.getPrototypeOf(iterA) === aFnProto"));
		System.out.println("[xrealm] B: iterA.name/len = " + b.eval("iterA.name + '/' + iterA.length"));

		// Direct cross-realm mutation visibility.
		a.eval("(function(){ return arguments[Symbol.iterator]; })(1).__leak__ = 'fromA';");
		System.out.println("[xrealm] B sees A's __leak__ on arguments iterator ? "
		 + b.eval("(function(){ return arguments[Symbol.iterator]; })(1).__leak__"));
		System.out.println("[xrealm] B: iterA.__leak__ = " + b.eval("iterA.__leak__"));
	}
}
