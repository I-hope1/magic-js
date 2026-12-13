package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

/**
 * First-access order matrix: the FIRST realm-builtin getter called in a fresh JVM varies via
 * env PROBE_GETTER. Records whether the realm's prototype identity invariants hold afterwards.
 * Run one entry per fresh JVM (gradle test worker).
 */
public class FirstAccessMatrixProbeTest {

	private static JSContext fresh() {
		return new JSContext();
	}

	@Test
	void firstAccessMatrix() throws Exception {
		String entry = System.getenv("PROBE_GETTER");
		if (entry == null || entry.isEmpty()) entry = "getObjectPrototype";
		JSContext cx = fresh();
		switch (entry) {
			case "getObjectPrototype" -> cx.getObjectPrototype();
			case "getFunctionPrototype" -> cx.getFunctionPrototype();
			case "getArrayPrototypeInstance" -> cx.getArrayPrototypeInstance();
			case "getObjectCtor" -> cx.getObjectCtor();
			case "getArrayCtor" -> cx.getArrayCtor();
			case "getRegExpPrototype" -> cx.getRegExpPrototype();
			case "getRegExpCtor" -> cx.getRegExpCtor();
			case "getPromisePrototype" -> cx.getPromisePrototype();
			case "getPromiseCtor" -> cx.getPromiseCtor();
			case "getDatePrototype" -> cx.getDatePrototype();
			case "getDateCtor" -> cx.getDateCtor();
			case "getStringPrototype" -> cx.getStringPrototype();
			case "getStringCtor" -> cx.getStringCtor();
			case "getNumberPrototype" -> cx.getNumberPrototype();
			case "getNumberCtor" -> cx.getNumberCtor();
			case "getBooleanPrototype" -> cx.getBooleanPrototype();
			case "getBooleanCtor" -> cx.getBooleanCtor();
			case "getSymbolPrototype" -> cx.getSymbolPrototype();
			case "getSymbolCtor" -> cx.getSymbolCtor();
			case "getErrorCtor" -> cx.getErrorCtor();
			case "getTypeErrorCtor" -> cx.getTypeErrorCtor();
			case "getMathObj" -> cx.getMathObj();
			case "getJsonObj" -> cx.getJsonObj();
			case "getConsoleObj" -> cx.getConsoleObj();
			case "eval" -> cx.eval("1");
			case "literalObject" -> cx.eval("({})");
			case "literalArray" -> cx.eval("[1]");
			case "literalFunction" -> cx.eval("(function(){})");
			case "literalArrow" -> cx.eval("(()=>1)");
			case "literalClass" -> cx.eval("(class{})");
			case "literalRegex" -> cx.eval("/x/");
			case "newPromise" -> cx.eval("Promise.resolve(1)");
			case "newDate" -> cx.eval("new Date()");
			case "staticObjectProto" -> System.out.println("[matrix] static currentObjectPrototype=" + JSContext.currentObjectPrototype());
			case "staticFunctionProto" -> System.out.println("[matrix] static currentFunctionPrototype=" + JSContext.currentFunctionPrototype());
			default -> throw new IllegalArgumentException("unknown PROBE_GETTER=" + entry);
		}
		String res = String.valueOf(cx.eval("""
			var o = {};
			var r = [];
			r.push('objCtor=' + (o.constructor === Object));
			r.push('arrCtor=' + ([].constructor === Array));
			r.push('fnProtoFn=' + (Object.getPrototypeOf(Function.prototype) === Object.prototype));
			r.push('fnProtoObj=' + (Object.getPrototypeOf(Object) === Function.prototype));
			r.push('fnProtoArr=' + (Object.getPrototypeOf(Array) === Function.prototype));
			r.push('arrProtoObj=' + (Object.getPrototypeOf(Array.prototype) === Object.prototype));
			r.push('strProtoObj=' + (Object.getPrototypeOf(String.prototype) === Object.prototype));
			r.push('promiseProtoObj=' + (Object.getPrototypeOf(Promise.prototype) === Object.prototype));
			r.push('errorProtoObj=' + (Object.getPrototypeOf(Error.prototype) === Object.prototype));
			r.push('objectIsProtoFn=' + (Object.getPrototypeOf(Object.is) === Function.prototype));
			r.push('objectIsInstFn=' + (Object.is instanceof Function));
			r.push('objInstFn=' + (Object instanceof Function));
			r.push('objProtoNull=' + (Object.getPrototypeOf(Object.prototype) === null));
			r.push('objectIsName=' + Object.is.name + ',' + Object.is.length);
			r.push('objectIsProtoUndef=' + (Object.getPrototypeOf(Object.is) === null ? 'NULL' : Object.getPrototypeOf(Object.is) === Object.prototype ? 'OBJPROTO' : Object.getPrototypeOf(Object.is) === Function.prototype ? 'FNPROTO' : 'OTHER'));
			r.join(' ');
			"""));
		System.out.println("[matrix] entry=" + entry + " -> " + res);
	}
}
