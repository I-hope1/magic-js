package hope.magic.js.runtime;

/**
 * Abstract callable {@link JSObject} base class providing concrete {@code vtable} dispatch
 * ({@code invokevirtual}) for {@link #call} and fixed-arity {@code call0}..{@code call4}
 * without interface {@code itable} linear scans under megamorphic call sites.
 * Lambda / host implementations of {@link JSFunction} continue to work via the interface fallback.
 */
public abstract class JSCallableObject extends JSObject implements JSFunction {

	public JSCallableObject() {
		super();
	}

	public JSCallableObject(JSObject prototype) {
		super(prototype);
	}

	public JSCallableObject(JSShape shape, JSObject prototype) {
		super(shape, prototype);
	}

	@Override
	public Object call0(JSContext cx, Object thisObj) throws Throwable {
		return call(cx, thisObj, EMPTY_ARGS);
	}

	@Override
	public Object call1(JSContext cx, Object thisObj, Object a0) throws Throwable {
		return call(cx, thisObj, new Object[]{ a0 });
	}

	@Override
	public Object call2(JSContext cx, Object thisObj, Object a0, Object a1) throws Throwable {
		return call(cx, thisObj, new Object[]{ a0, a1 });
	}

	@Override
	public Object call3(JSContext cx, Object thisObj, Object a0, Object a1, Object a2) throws Throwable {
		return call(cx, thisObj, new Object[]{ a0, a1, a2 });
	}

	@Override
	public Object call4(JSContext cx, Object thisObj, Object a0, Object a1, Object a2, Object a3) throws Throwable {
		return call(cx, thisObj, new Object[]{ a0, a1, a2, a3 });
	}
}
