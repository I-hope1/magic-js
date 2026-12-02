import hope.magic.js.runtime.JSObject;
import hope.magic.runtime.Magic;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * 精确计算 JSObject / JSArray 的 shallow size（HotSpot 字段布局公式）：
 *   size = align8( max( offset(field) + sizeof(field) ) )，下限 16B
 * 引用宽度由 Unsafe.arrayIndexScale(Object[].class) 决定（压缩 oop=4，ZGC=8）；
 * 对象头 = mark word 8B + klass 指针（JDK 21/25 默认 UseCompressedClassPointers=true → 4B）。
 *
 * 用法:
 *   java -Xms1g -Xmx1g -XX:+UseG1GC -cp build/libs/magic-js-1.0.0-all.jar docs/zgc-eval/SizeProbe.java
 *   java -Xms1g -Xmx1g -XX:+UseZGC  -cp build/libs/magic-js-1.0.0-all.jar docs/zgc-eval/SizeProbe.java
 */
public class SizeProbe {

	/** klass 指针宽度：JDK 21/25 默认压缩类指针（4B）；如用 -XX:-UseCompressedClassPointers 传 8 */
	static final int KLASS_PTR = Integer.getInteger("magic.eval.klassPtrWidth", 4);

	public static void main(String[] args) throws Exception {
		sun.misc.Unsafe u = Magic.unsafe;
		int refScale = u.arrayIndexScale(Object[].class);

		System.out.println("refScale=" + refScale + " klassPtr=" + KLASS_PTR);
		System.out.println("Object  size=" + sizeOf(Object.class, refScale));
		System.out.println("JSObject size=" + sizeOf(JSObject.class, refScale));
		System.out.println("JSArray  size=" + sizeOf(hope.magic.js.runtime.JSArray.class, refScale));

		int refs = 0, longs = 0, others = 0;
		for (Field f : JSObject.class.getDeclaredFields()) {
			if (Modifier.isStatic(f.getModifiers())) continue;
			if (!f.getType().isPrimitive()) refs++;
			else if (f.getType() == long.class) longs++;
			else others++;
		}
		System.out.println("JSObject fields: refs=" + refs + " longs=" + longs + " others=" + others);
	}

	static int sizeOf(Class<?> cls, int refScale) throws Exception {
		sun.misc.Unsafe u = Magic.unsafe;
		int max = 8 + KLASS_PTR;
		for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
			for (Field f : c.getDeclaredFields()) {
				if (Modifier.isStatic(f.getModifiers())) continue;
				int off = (int) u.objectFieldOffset(f);
				max = Math.max(max, off + sizeOfType(f.getType(), refScale));
			}
		}
		return (max + 7) & ~7;
	}

	static int sizeOfType(Class<?> t, int refScale) {
		if (!t.isPrimitive()) return refScale;
		if (t == long.class || t == double.class) return 8;
		if (t == int.class || t == float.class) return 4;
		if (t == short.class || t == char.class) return 2;
		return 1;
	}
}
