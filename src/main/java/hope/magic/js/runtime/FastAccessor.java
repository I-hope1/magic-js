package hope.magic.js.runtime;

import jdk.internal.misc.Unsafe;

import java.lang.reflect.Field;

@SuppressWarnings("JavaExistingMethodCanBeUsed")
public class FastAccessor {
	private static final Unsafe UNSAFE = Unsafe.getUnsafe();

	private static char tc(Object value) {
		char c;
		if (value instanceof Character ch) {
			c = ch;
		} else if (value instanceof Number num) {
			c = (char) num.intValue();
		} else if (value != null && !value.toString().isEmpty()) {
			c = value.toString().charAt(0);
		} else {
			c = '\0';
		}
		return c;
	}
	public static Object getIntDirect(long offset, Object target) {
		return (double) UNSAFE.getInt(target, offset);
	}
	public static Object getDoubleDirect(long offset, Object target) {
		return UNSAFE.getDouble(target, offset);
	}
	public static Object getLongDirect(long offset, Object target) {
		return (double) UNSAFE.getLong(target, offset);
	}
	public static Object getFloatDirect(long offset, Object target) {
		return (double) UNSAFE.getFloat(target, offset);
	}
	public static Object getShortDirect(long offset, Object target) {
		return (double) UNSAFE.getShort(target, offset);
	}
	public static Object getByteDirect(long offset, Object target) {
		return (double) UNSAFE.getByte(target, offset);
	}
	public static Object getCharDirect(long offset, Object target) {
		return String.valueOf(UNSAFE.getChar(target, offset));
	}
	public static Object getBooleanDirect(long offset, Object target) {
		return UNSAFE.getBoolean(target, offset);
	}
	public static Object getObjectDirect(long offset, Object target) {
		return UNSAFE.getReference(target, offset);
	}
	// instanceof XXX xx 模式匹配的字节码会多一些
	public static void putIntDirect(long offset, Object target, Object val) {
		UNSAFE.putInt(target, offset, val instanceof Number ? ((Number) val).intValue() : JSOps.toInt(val));
	}
	public static void putDoubleDirect(long offset, Object target, Object val) {
		UNSAFE.putDouble(target, offset, val instanceof Number ? ((Number) val).doubleValue() : JSOps.toDouble(val));
	}
	public static void putLongDirect(long offset, Object target, Object val) {
		UNSAFE.putLong(target, offset, val instanceof Number ? ((Number) val).longValue() : JSOps.toLong(val));
	}
	public static void putFloatDirect(long offset, Object target, Object val) {
		UNSAFE.putFloat(target, offset, val instanceof Number ? ((Number) val).floatValue() : (float) JSOps.toDouble(val));
	}
	public static void putShortDirect(long offset, Object target, Object val) {
		UNSAFE.putShort(target, offset, val instanceof Number ? ((Number) val).shortValue() : (short) JSOps.toInt(val));
	}
	public static void putByteDirect(long offset, Object target, Object val) {
		UNSAFE.putByte(target, offset, val instanceof Number ? ((Number) val).byteValue() : (byte) JSOps.toInt(val));
	}
	public static void putCharDirect(long offset, Object target, Object val) {
		UNSAFE.putChar(target, offset, tc(val));
	}
	public static void putBooleanDirect(long offset, Object target, Object val) {
		UNSAFE.putBoolean(target, offset, JSOps.isTruthy(val));
	}
	public static void putObjectDirect(long offset, Object target, Object val) {
		UNSAFE.putReference(target, offset, val);
	}
	static void setFieldDirect(Object target, Field field, Object value) throws IllegalAccessException {
		Class<?> type = field.getType();
		if (type == int.class) {
			field.setInt(target, JSOps.toInt(value));
		} else if (type == double.class) {
			field.setDouble(target, JSOps.toDouble(value));
		} else if (type == long.class) {
			field.setLong(target, JSOps.toLong(value));
		} else if (type == float.class) {
			field.setFloat(target, (float) JSOps.toDouble(value));
		} else if (type == short.class) {
			field.setShort(target, (short) JSOps.toInt(value));
		} else if (type == byte.class) {
			field.setByte(target, (byte) JSOps.toInt(value));
		} else if (type == char.class) {
			char c = tc(value);
			field.setChar(target, c);
		} else if (type == boolean.class) {
			field.setBoolean(target, JSOps.isTruthy(value));
		} else {
			field.set(target, value);
		}
	}
	public static Object getJSObjSlot(int slot, Object target) {
		return ((JSObject) target).getSlot(slot);
	}
	public static Object getJSObjSlotDoubleAsObject(int slot, Object target) {
		return ((JSObject) target).getDoubleSlot(slot);
	}
	public static double getJSDoubleSlotDouble(int slot, Object target) {
		return ((JSObject) target).getDoubleSlot(slot);
	}
	public static void setJSObjSlot(int slot, Object target, Object val) {
		((JSObject) target).setSlot(slot, val);
	}
	public static void setJSObjSlotDouble(int slot, Object target, double val) {
		((JSObject) target).setDoubleSlot(slot, val);
	}
	public static void setJSObjSlotDoubleAsObject(int slot, Object target, Object val) {
		((JSObject) target).setDoubleSlot(slot, JSOps.toDouble(val));
	}
	// ----------------------------------------------------
	// 针对 In-Object Top 8 槽位的单层扁平方法 (内联深度为 1，直接发射单条 vmovsd 汇编指令)
	// ----------------------------------------------------
	public static double getSlot0Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim0); }
	public static double getSlot1Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim1); }
	public static double getSlot2Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim2); }
	public static double getSlot3Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim3); }
	public static double getSlot4Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim4); }
	public static double getSlot5Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim5); }
	public static double getSlot6Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim6); }
	public static double getSlot7Double(Object target) { return Double.longBitsToDouble(((JSObject) target).prim7); }
	public static int getSlot0DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim0)); }
	public static int getSlot1DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim1)); }
	public static int getSlot2DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim2)); }
	public static int getSlot3DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim3)); }
	public static int getSlot4DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim4)); }
	public static int getSlot5DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim5)); }
	public static int getSlot6DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim6)); }
	public static int getSlot7DoubleAsInt(Object target) { return JSOps.toInt(Double.longBitsToDouble(((JSObject) target).prim7)); }
	public static int getSlot0Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim0); }
	public static int getSlot1Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim1); }
	public static int getSlot2Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim2); }
	public static int getSlot3Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim3); }
	public static int getSlot4Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim4); }
	public static int getSlot5Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim5); }
	public static int getSlot6Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim6); }
	public static int getSlot7Int(Object target) { return (int) Double.longBitsToDouble(((JSObject) target).prim7); }
	// 安全性说明：如果该槽位之前存的是 Object，
	// 第一次变 Double 时走的是 setPropDoubleFallback -> jsObj.setDoubleSlot，
	// 在 fallback 里已经执行了 setDoubleMask 和 obj0 = null。因此在缓存命中（Fast Path）的热路径上，
	// 直接裸写 UNSAFE.putDouble 是完全安全的。
	public static void setSlot0Double(Object target, double val) { ((JSObject) target).prim0 = Double.doubleToRawLongBits(val); }
	public static void setSlot1Double(Object target, double val) { ((JSObject) target).prim1 = Double.doubleToRawLongBits(val); }
	public static void setSlot2Double(Object target, double val) { ((JSObject) target).prim2 = Double.doubleToRawLongBits(val); }
	public static void setSlot3Double(Object target, double val) { ((JSObject) target).prim3 = Double.doubleToRawLongBits(val); }
	public static void setSlot4Double(Object target, double val) { ((JSObject) target).prim4 = Double.doubleToRawLongBits(val); }
	public static void setSlot5Double(Object target, double val) { ((JSObject) target).prim5 = Double.doubleToRawLongBits(val); }
	public static void setSlot6Double(Object target, double val) { ((JSObject) target).prim6 = Double.doubleToRawLongBits(val); }
	public static void setSlot7Double(Object target, double val) { ((JSObject) target).prim7 = Double.doubleToRawLongBits(val); }
	public static void setSlot0Int(Object target, int val) { ((JSObject) target).prim0 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot1Int(Object target, int val) { ((JSObject) target).prim1 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot2Int(Object target, int val) { ((JSObject) target).prim2 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot3Int(Object target, int val) { ((JSObject) target).prim3 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot4Int(Object target, int val) { ((JSObject) target).prim4 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot5Int(Object target, int val) { ((JSObject) target).prim5 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot6Int(Object target, int val) { ((JSObject) target).prim6 = Double.doubleToRawLongBits((double) val); }
	public static void setSlot7Int(Object target, int val) { ((JSObject) target).prim7 = Double.doubleToRawLongBits((double) val); }
	public static Object getSlot0PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj0) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot1PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj1) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot2PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj2) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot3PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj3) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot4PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj4) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot5PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj5) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot6PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj6) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot7PureObject(Object obj) {
		Object val;
		if ((val = ((JSObject) obj).obj7) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static void setSlot0PureObject(Object obj, Object val) { ((JSObject) obj).obj0 = val; }
	public static void setSlot1PureObject(Object obj, Object val) { ((JSObject) obj).obj1 = val; }
	public static void setSlot2PureObject(Object obj, Object val) { ((JSObject) obj).obj2 = val; }
	public static void setSlot3PureObject(Object obj, Object val) { ((JSObject) obj).obj3 = val; }
	public static void setSlot4PureObject(Object obj, Object val) { ((JSObject) obj).obj4 = val; }
	public static void setSlot5PureObject(Object obj, Object val) { ((JSObject) obj).obj5 = val; }
	public static void setSlot6PureObject(Object obj, Object val) { ((JSObject) obj).obj6 = val; }
	public static void setSlot7PureObject(Object obj, Object val) { ((JSObject) obj).obj7 = val; }
	public static Object getSlot0DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim0);
	}
	public static Object getSlot1DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim1);
	}
	public static Object getSlot2DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim2);
	}
	public static Object getSlot3DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim3);
	}
	public static Object getSlot4DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim4);
	}
	public static Object getSlot5DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim5);
	}
	public static Object getSlot6DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim6);
	}
	public static Object getSlot7DoubleAsObject(Object obj) {
		return Double.longBitsToDouble(((JSObject) obj).prim7);
	}
	public static void setSlot0DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim0 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot1DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim1 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot2DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim2 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot3DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim3 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot4DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim4 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot5DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim5 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot6DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim6 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	public static void setSlot7DoubleAsObject(Object target, Object val) {
		((JSObject) target).prim7 = Double.doubleToRawLongBits(JSOps.toDouble(val));
	}
	private static Object boxDoubleBits(long bits) {
		return Double.longBitsToDouble(bits); // Double.valueOf(Double.longBitsToDouble(bits))
	}
	public static Object getSlot0Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 1) != 0) return boxDoubleBits(o.prim0);
		Object val;
		if ((val = o.obj0) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot1Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 2) != 0) return boxDoubleBits(o.prim1);
		Object val;
		if ((val = o.obj1) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot2Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 4) != 0) return boxDoubleBits(o.prim2);
		Object val;
		if ((val = o.obj2) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot3Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 8) != 0) return boxDoubleBits(o.prim3);
		Object val;
		if ((val = o.obj3) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot4Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 16) != 0) return boxDoubleBits(o.prim4);
		Object val;
		if ((val = o.obj4) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot5Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 32) != 0) return boxDoubleBits(o.prim5);
		Object val;
		if ((val = o.obj5) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot6Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 64) != 0) return boxDoubleBits(o.prim6);
		Object val;
		if ((val = o.obj6) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static Object getSlot7Object(Object obj) {
		JSObject o = (JSObject) obj;
		if (((int) o.doubleFieldMask & 128) != 0) return boxDoubleBits(o.prim7);
		Object val;
		if ((val = o.obj7) == JSObject.NOT_FOUND) return JSUndefined.INSTANCE;
		return val;
	}
	public static void setSlot0Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~1L;
		o.obj0 = val;
	}
	public static void setSlot1Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~2L;
		o.obj1 = val;
	}
	public static void setSlot2Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~4L;
		o.obj2 = val;
	}
	public static void setSlot3Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~8L;
		o.obj3 = val;
	}
	public static void setSlot4Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~16L;
		o.obj4 = val;
	}
	public static void setSlot5Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~32L;
		o.obj5 = val;
	}
	public static void setSlot6Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~64L;
		o.obj6 = val;
	}
	public static void setSlot7Object(Object target, Object val) {
		JSObject o = (JSObject) target;
		o.doubleFieldMask &= ~128L;
		o.obj7 = val;
	}

	public static boolean eqSlot0Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim0) == rhs; }
	public static boolean eqSlot1Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim1) == rhs; }
	public static boolean eqSlot2Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim2) == rhs; }
	public static boolean eqSlot3Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim3) == rhs; }
	public static boolean eqSlot4Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim4) == rhs; }
	public static boolean eqSlot5Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim5) == rhs; }
	public static boolean eqSlot6Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim6) == rhs; }
	public static boolean eqSlot7Double(Object target, double rhs) { return Double.longBitsToDouble(((JSObject) target).prim7) == rhs; }

	public static boolean eqSlot0DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim0)); }
	public static boolean eqSlot1DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim1)); }
	public static boolean eqSlot2DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim2)); }
	public static boolean eqSlot3DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim3)); }
	public static boolean eqSlot4DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim4)); }
	public static boolean eqSlot5DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim5)); }
	public static boolean eqSlot6DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim6)); }
	public static boolean eqSlot7DoubleLoose(Object target, Object rhs) { return JSOps.isEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim7)); }

	public static boolean eqSlot0DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim0)); }
	public static boolean eqSlot1DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim1)); }
	public static boolean eqSlot2DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim2)); }
	public static boolean eqSlot3DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim3)); }
	public static boolean eqSlot4DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim4)); }
	public static boolean eqSlot5DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim5)); }
	public static boolean eqSlot6DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim6)); }
	public static boolean eqSlot7DoubleStrict(Object target, Object rhs) { return JSOps.isStrictEqDouble(rhs, Double.longBitsToDouble(((JSObject) target).prim7)); }
	public static int getJSObjSlotAsInt(int slot, Object target) {
		JSObject obj = (JSObject) target;
		if (obj.isDoubleSlot(slot)) {
			return JSOps.toInt(obj.getDoubleSlot(slot));
		}
		return JSOps.toInt(obj.getSlot(slot));
	}
	public static int getJSObjSlotExactInt(int slot, Object target) {
		return (int) ((JSObject) target).getDoubleSlot(slot);
	}
	public static void setJSObjSlotInt(int slot, Object target, int val) {
		((JSObject) target).setDoubleSlot(slot, (double) val);
	}
	public static double getJSObjSlotAsDouble(int slot, Object target) {
		JSObject obj = (JSObject) target;
		if (obj.isDoubleSlot(slot)) {
			return obj.getDoubleSlot(slot);
		}
		return JSOps.toDouble(obj.getSlot(slot));
	}
	public static long getJSObjSlotAsLong(int slot, Object target) {
		JSObject obj = (JSObject) target;
		if (obj.isDoubleSlot(slot)) {
			return (long) obj.getDoubleSlot(slot);
		}
		return JSOps.toLong(obj.getSlot(slot));
	}

	public static int getIntDirectPrim(long offset, Object target) { return UNSAFE.getInt(target, offset); }
	public static int getDoubleAsIntPrim(long offset,
	                                     Object target) { return JSOps.toInt(UNSAFE.getDouble(target, offset)); }
	public static int getLongAsIntPrim(long offset, Object target) { return (int) UNSAFE.getLong(target, offset); }
	public static int getFloatAsIntPrim(long offset, Object target) { return (int) UNSAFE.getFloat(target, offset); }
	public static int getShortAsIntPrim(long offset, Object target) { return UNSAFE.getShort(target, offset); }
	public static int getByteAsIntPrim(long offset, Object target) { return UNSAFE.getByte(target, offset); }
	public static int getCharAsIntPrim(long offset, Object target) { return UNSAFE.getChar(target, offset); }
	// 在字节码层面就是 1 个字节（0x00 或 0x01）
	public static int getBooleanAsIntPrim(long offset,
	                                      Object target) { return UNSAFE.getByte(target, offset); }
	public static int getObjectAsIntPrim(long offset,
	                                     Object target) { return JSOps.toInt(UNSAFE.getReference(target, offset)); }
	public static double getDoubleDirectPrim(long offset, Object target) { return UNSAFE.getDouble(target, offset); }
	public static double getIntAsDoublePrim(long offset, Object target) { return (double) UNSAFE.getInt(target, offset); }
	public static double getLongAsDoublePrim(long offset,
	                                         Object target) { return (double) UNSAFE.getLong(target, offset); }
	public static double getFloatAsDoublePrim(long offset,
	                                          Object target) { return (double) UNSAFE.getFloat(target, offset); }
	public static double getShortAsDoublePrim(long offset,
	                                          Object target) { return (double) UNSAFE.getShort(target, offset); }
	public static double getByteAsDoublePrim(long offset,
	                                         Object target) { return (double) UNSAFE.getByte(target, offset); }
	public static double getCharAsDoublePrim(long offset,
	                                         Object target) { return (double) UNSAFE.getChar(target, offset); }
	// 在字节码层面就是 1 个字节（0x00 或 0x01）
	public static double getBooleanAsDoublePrim(long offset,
	                                            Object target) { return (double) UNSAFE.getByte(target, offset); }
	public static double getObjectAsDoublePrim(long offset,
	                                           Object target) { return JSOps.toDouble(UNSAFE.getReference(target, offset)); }
	public static long getLongDirectPrim(long offset, Object target) { return UNSAFE.getLong(target, offset); }
	public static long getIntAsLongPrim(long offset, Object target) { return (long) UNSAFE.getInt(target, offset); }
	public static long getDoubleAsLongPrim(long offset, Object target) { return (long) UNSAFE.getDouble(target, offset); }
	public static long getFloatAsLongPrim(long offset, Object target) { return (long) UNSAFE.getFloat(target, offset); }
	public static long getShortAsLongPrim(long offset, Object target) { return (long) UNSAFE.getShort(target, offset); }
	public static long getByteAsLongPrim(long offset, Object target) { return (long) UNSAFE.getByte(target, offset); }
	public static long getCharAsLongPrim(long offset, Object target) { return (long) UNSAFE.getChar(target, offset); }
	// 在字节码层面就是 1 个字节（0x00 或 0x01）
	public static long getBooleanAsLongPrim(long offset,
	                                        Object target) { return (long) UNSAFE.getByte(target, offset); }
	public static long getObjectAsLongPrim(long offset,
	                                       Object target) { return JSOps.toLong(UNSAFE.getReference(target, offset)); }
}
