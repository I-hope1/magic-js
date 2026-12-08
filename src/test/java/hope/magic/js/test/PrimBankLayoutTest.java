package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * P9：JSObject 的 in-object double 槽位（prim 银行）缩减为 4 个，offset ≥ 4 的 double 槽改存
 * overflow 数组。这里锁定布局切换后的读写/类型迁移/删除/遍历语义。
 */
public class PrimBankLayoutTest {

	private Object eval(String src) {
		return new JSContext().eval(src);
	}

	private String str(String expr) {
		return String.valueOf(eval(expr));
	}

	@Test
	public void testManyDoubleProps() {
		Assertions.assertEquals("1.5,2.5,3.5,4.5,5.5,6.5,7.5,8.5", str("""
			var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5, f:6.5, g:7.5, h:8.5};
			[o.a, o.b, o.c, o.d, o.e, o.f, o.g, o.h].join();
			"""));
	}

	@Test
	public void testDoubleOverflowJson() {
		Assertions.assertEquals("{\"a\":1.5,\"e\":5.5,\"h\":8.5}", str("""
			var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5, f:6.5, g:7.5, h:8.5};
			JSON.stringify({a:o.a, e:o.e, h:o.h});
			"""));
	}

	@Test
	public void testWriteReadOverflowSlots() {
		Assertions.assertEquals("11.5,55.5,77.5", str("""
			var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5};
			o.a = 11.5; o.e = 55.5;
			var sum = 0;
			for (var i in o) sum += o[i];
			[o.a, o.e, sum].join();
			"""));
	}

	@Test
	public void testObjectDoubleTransition() {
		Assertions.assertEquals("99,true,str,true", str("""
			var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5, f:6.5};
			o.e = 99;        // overflow double -> 仍是 double
			var numOk = (typeof o.e === "number" && o.e === 99);
			o.f = "str";     // overflow double -> 对象引用（清除 double 标记）
			var strOk = (o.f === "str");
			[o.e, numOk, o.f, strOk].join();
			"""));
	}

	@Test
	public void testMixedTypesAtHighOffsets() {
		Assertions.assertEquals("1,s,3,t,5,u,7,v", str("""
			var o = {a:1, b:"s", c:3, d:"t", e:5, f:"u", g:7, h:"v"};
			[o.a,o.b,o.c,o.d,o.e,o.f,o.g,o.h].join();
			"""));
	}

	@Test
	public void testDeleteHighSlot() {
		Assertions.assertEquals("true,", str("""
			var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5, f:6.5, g:7.5};
			delete o.g;
			[(o.g === undefined), o.g].join();
			"""));
	}

	@Test
	public void testArrayElementsUnchanged() {
		Assertions.assertEquals("4,1,2,3,10", str("""
			var a = [1, 2, 3];
			a.push(10);
			[a.length, a[0], a[1], a[2], a[3]].join();
			"""));
	}

	@Test
	public void testManyDoublePropsInLoop() {
		Assertions.assertEquals("14000.0", str("""
			var sum = 0;
			for (var i = 0; i < 1000; i++) {
				var o = {a:1.5, b:2.5, c:3.5, d:4.5, e:5.5, f:6.5, g:7.5, h:8.5};
				sum += o.e + o.h;
			}
			sum;
			"""));
	}
}
