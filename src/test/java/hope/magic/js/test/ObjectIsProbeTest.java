package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

public class ObjectIsProbeTest {
	@Test
	void objectIsSemantics() {
		JSContext cx = new JSContext();
		System.out.println("[objis] " + cx.eval("""
			var r = [];
			r.push('typeof.call=' + typeof Object.is.call);
			r.push('typeof.bind=' + typeof Object.is.bind);
			r.push('typeof.apply=' + typeof Object.is.apply);
			r.push('protoIsFn=' + (Object.getPrototypeOf(Object.is) === Function.prototype));
			r.push('instFn=' + (Object.is instanceof Function));
			r.push('fnProtoIsProto=' + Function.prototype.isPrototypeOf(Object.is));
			r.push('protoIsNull=' + (Object.getPrototypeOf(Object.is) === null));
			r.push('protoIsObjProto=' + (Object.getPrototypeOf(Object.is) === Object.prototype));
			r.push('callOk=' + Object.is.call(null, 1, 1));
			r.push('nameLen=' + Object.is.name + '/' + Object.is.length);
			r.empty = 1;
			r.join(' ');
			"""));
	}
}
