package hope.magic.js.runtime;

import java.lang.invoke.*;

public final class SlotMH {
	private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

	public static final MethodHandle[] MH_GET_SLOT_DOUBLE        = new MethodHandle[8];
	public static final MethodHandle[] MH_GET_SLOT_DOUBLE_AS_INT = new MethodHandle[8];
	public static final MethodHandle[] MH_GET_SLOT_INT           = new MethodHandle[8];
	public static final MethodHandle[] MH_SET_SLOT_DOUBLE        = new MethodHandle[8];
	public static final MethodHandle[] MH_SET_SLOT_INT           = new MethodHandle[8];
	public static final MethodHandle[] MH_GET_SLOT_OBJECT        = new MethodHandle[8];
	public static final MethodHandle[] MH_SET_SLOT_OBJECT        = new MethodHandle[8];
	public static final MethodHandle[] MH_GET_SLOT_PURE_OBJECT   = new MethodHandle[8];
	public static final MethodHandle[] MH_SET_SLOT_PURE_OBJECT   = new MethodHandle[8];
	public static final MethodHandle[] MH_GET_SLOT_DOUBLE_AS_OBJ = new MethodHandle[8];
	public static final MethodHandle[] MH_SET_SLOT_DOUBLE_AS_OBJ = new MethodHandle[8];
	public static final MethodHandle[] MH_EQ_SLOT_DOUBLE         = new MethodHandle[8];
	public static final MethodHandle[] MH_EQ_SLOT_DOUBLE_LOOSE   = new MethodHandle[8];
	public static final MethodHandle[] MH_EQ_SLOT_DOUBLE_STRICT  = new MethodHandle[8];
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT;
	public static final MethodHandle   MH_SET_JS_OBJ_SLOT;
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT_INT;
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT_EXACT_INT;
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT_DOUBLE;
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT_LONG;
	public static final MethodHandle   MH_SET_JS_OBJ_SLOT_DOUBLE;
	public static final MethodHandle   MH_SET_JS_OBJ_SLOT_INT;
	public static final MethodHandle   MH_GET_JS_OBJ_SLOT_DOUBLE_AS_OBJ;
	public static final MethodHandle   MH_SET_JS_OBJ_SLOT_DOUBLE_AS_OBJ;
	public static final MethodHandle   MH_GET_JS_DOUBLE_SLOT_DOUBLE;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_SETTER_DOUBLE;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_SETTER_INT;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_SETTER_OBJECT;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_AND_INT32_DOUBLE;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_AND_INT32_OBJECT;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_AND_NUMBER_OBJECT;
	public static final MethodHandle   MH_IS_EXACT_SHAPE_AND_NON_NUMBER_OBJECT;
	public static final MethodHandle   MH_IS_INT32_SETTER_DOUBLE;
	public static final MethodHandle   MH_IS_INT32_SETTER_OBJECT;
	public static final MethodHandle   MH_IS_NUMBER_SETTER_OBJECT;
	public static final MethodHandle   MH_IS_NON_NUMBER_SETTER_OBJECT;
	public static final MethodHandle   MH_IS_MATCH_PROP;

	static {
		try {
			MH_GET_JS_OBJ_SLOT = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlot", MethodType.methodType(Object.class, int.class, Object.class));
			MH_SET_JS_OBJ_SLOT = LOOKUP.findStatic(FastAccessor.class, "setJSObjSlot", MethodType.methodType(void.class, int.class, Object.class, Object.class));
			MH_GET_JS_OBJ_SLOT_INT = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlotAsInt", MethodType.methodType(int.class, int.class, Object.class));
			MH_GET_JS_OBJ_SLOT_EXACT_INT = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlotExactInt", MethodType.methodType(int.class, int.class, Object.class));
			MH_GET_JS_OBJ_SLOT_DOUBLE = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlotAsDouble", MethodType.methodType(double.class, int.class, Object.class));
			MH_GET_JS_OBJ_SLOT_LONG = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlotAsLong", MethodType.methodType(long.class, int.class, Object.class));
			MH_SET_JS_OBJ_SLOT_DOUBLE = LOOKUP.findStatic(FastAccessor.class, "setJSObjSlotDouble", MethodType.methodType(void.class, int.class, Object.class, double.class));
			MH_SET_JS_OBJ_SLOT_INT = LOOKUP.findStatic(FastAccessor.class, "setJSObjSlotInt", MethodType.methodType(void.class, int.class, Object.class, int.class));
			MH_GET_JS_OBJ_SLOT_DOUBLE_AS_OBJ = LOOKUP.findStatic(FastAccessor.class, "getJSObjSlotDoubleAsObject", MethodType.methodType(Object.class, int.class, Object.class));
			MH_SET_JS_OBJ_SLOT_DOUBLE_AS_OBJ = LOOKUP.findStatic(FastAccessor.class, "setJSObjSlotDoubleAsObject", MethodType.methodType(void.class, int.class, Object.class, Object.class));
			MH_GET_JS_DOUBLE_SLOT_DOUBLE = LOOKUP.findStatic(FastAccessor.class, "getJSDoubleSlotDouble", MethodType.methodType(double.class, int.class, Object.class));
			for (int i = 0; i < 8; i++) {
				MH_GET_SLOT_DOUBLE[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "Double", MethodType.methodType(double.class, Object.class));
				MH_GET_SLOT_DOUBLE_AS_INT[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "DoubleAsInt", MethodType.methodType(int.class, Object.class));
				MH_GET_SLOT_INT[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "Int", MethodType.methodType(int.class, Object.class));
				MH_SET_SLOT_DOUBLE[i] = LOOKUP.findStatic(FastAccessor.class, "setSlot" + i + "Double", MethodType.methodType(void.class, Object.class, double.class));
				MH_SET_SLOT_INT[i] = LOOKUP.findStatic(FastAccessor.class, "setSlot" + i + "Int", MethodType.methodType(void.class, Object.class, int.class));
				MH_GET_SLOT_OBJECT[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "Object", MethodType.methodType(Object.class, Object.class));
				MH_SET_SLOT_OBJECT[i] = LOOKUP.findStatic(FastAccessor.class, "setSlot" + i + "Object", MethodType.methodType(void.class, Object.class, Object.class));
				MH_GET_SLOT_PURE_OBJECT[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "PureObject", MethodType.methodType(Object.class, Object.class));
				MH_SET_SLOT_PURE_OBJECT[i] = LOOKUP.findStatic(FastAccessor.class, "setSlot" + i + "PureObject", MethodType.methodType(void.class, Object.class, Object.class));
				MH_GET_SLOT_DOUBLE_AS_OBJ[i] = LOOKUP.findStatic(FastAccessor.class, "getSlot" + i + "DoubleAsObject", MethodType.methodType(Object.class, Object.class));
				MH_SET_SLOT_DOUBLE_AS_OBJ[i] = LOOKUP.findStatic(FastAccessor.class, "setSlot" + i + "DoubleAsObject", MethodType.methodType(void.class, Object.class, Object.class));
				MH_EQ_SLOT_DOUBLE[i] = LOOKUP.findStatic(FastAccessor.class, "eqSlot" + i + "Double", MethodType.methodType(boolean.class, Object.class, double.class));
				MH_EQ_SLOT_DOUBLE_LOOSE[i] = LOOKUP.findStatic(FastAccessor.class, "eqSlot" + i + "DoubleLoose", MethodType.methodType(boolean.class, Object.class, Object.class));
				MH_EQ_SLOT_DOUBLE_STRICT[i] = LOOKUP.findStatic(FastAccessor.class, "eqSlot" + i + "DoubleStrict", MethodType.methodType(boolean.class, Object.class, Object.class));
			}

			MH_IS_EXACT_SHAPE_SETTER_DOUBLE = LOOKUP.findStatic(JSLinker.class, "isExactShapeSetterDouble", MethodType.methodType(boolean.class, JSShape.class, Object.class, double.class));
			MH_IS_EXACT_SHAPE_SETTER_INT = LOOKUP.findStatic(JSLinker.class, "isExactShapeSetterInt", MethodType.methodType(boolean.class, JSShape.class, Object.class, int.class));
			MH_IS_EXACT_SHAPE_SETTER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isExactShapeSetterObject", MethodType.methodType(boolean.class, JSShape.class, Object.class, Object.class));
			MH_IS_EXACT_SHAPE_AND_INT32_DOUBLE = LOOKUP.findStatic(JSLinker.class, "isExactShapeAndInt32Double", MethodType.methodType(boolean.class, JSShape.class, Object.class, double.class));
			MH_IS_EXACT_SHAPE_AND_INT32_OBJECT = LOOKUP.findStatic(JSLinker.class, "isExactShapeAndInt32Object", MethodType.methodType(boolean.class, JSShape.class, Object.class, Object.class));
			MH_IS_EXACT_SHAPE_AND_NUMBER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isExactShapeAndNumberObject", MethodType.methodType(boolean.class, JSShape.class, Object.class, Object.class));
			MH_IS_EXACT_SHAPE_AND_NON_NUMBER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isExactShapeAndNonNumberObject", MethodType.methodType(boolean.class, JSShape.class, Object.class, Object.class));
			MH_IS_INT32_SETTER_DOUBLE = LOOKUP.findStatic(JSLinker.class, "isInt32SetterDouble", MethodType.methodType(boolean.class, Object.class, double.class));
			MH_IS_INT32_SETTER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isInt32SetterObject", MethodType.methodType(boolean.class, Object.class, Object.class));
			MH_IS_NUMBER_SETTER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isNumberSetterObject", MethodType.methodType(boolean.class, Object.class, Object.class));
			MH_IS_NON_NUMBER_SETTER_OBJECT = LOOKUP.findStatic(JSLinker.class, "isNonNumberSetterObject", MethodType.methodType(boolean.class, Object.class, Object.class));
			MH_IS_MATCH_PROP = LOOKUP.findStatic(JSPolyGuards.class, "isMatchPropAt", MethodType.methodType(boolean.class, int.class, int.class, Object.class));
		} catch (Throwable e) {
			throw new ExceptionInInitializerError(e);
		}
	}
}
