package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

/**
 * P12：全常量 double 数组字面量使用站点模板共享（写时复制）。这里锁定共享后的语义：
 * 每个字面量实例必须彼此独立，任何写入路径（下标写/方法写/长度截断/删除）都要先 COW。
 */
public class ArrayLiteralCowTest {

	private String str(String expr) {
		return String.valueOf(new JSContext().eval(expr));
	}

	@Test
	public void testReadOnlyLiteral() {
		Assertions.assertEquals("0,1,2,3,4,5,6,7,8,9|10|[0,1,2,3,4,5,6,7,8,9]",
			str("var a=[0,1,2,3,4,5,6,7,8,9]; [a.join(), a.length, JSON.stringify(a)].join('|');"));
	}

	@Test
	public void testIndexWriteIsolated() {
		Assertions.assertEquals("50,1,2,3|70,1,2,3|0,1,2,3",
			str("""
				function mk(n){ var t=[0,1,2,3]; t[0]=n*10; return t; }
				var r1=mk(5), r2=mk(7);
				[r1.join(), r2.join(), [0,1,2,3].join()].join('|');
				"""));
	}

	@Test
	public void testTwoInstancesIndependent() {
		Assertions.assertEquals("10,999,30|10,20,30",
			str("""
				function mk(){ return [10,20,30]; }
				var x=mk(); x[1]=999;
				var y=mk();
				[x.join(), y.join()].join('|');
				"""));
	}

	@Test
	public void testMethodWritesCopyOnWrite() {
		Assertions.assertEquals("3,2,1|1,2,3|0,1,2,3,1000",
			str("""
				var a=[1,2,3]; a.reverse();
				var b=[1,2,3]; b.push(1000);
				var c=[0,1,2,3,4]; c.forEach(function(v,i,ar){ if(i===0) ar[4]=1000; });
				[a.join(), [1,2,3].join(), c.join()].join('|');
				"""));
	}

	@Test
	public void testLengthTruncateAndDelete() {
		Assertions.assertEquals("1,2|1,2,3|1,,3|true",
			str("""
				var a=[1,2,3,4]; a.length=2;
				var b=[1,2,3,4]; b.length=3;
				var c=[1,2,3]; delete c[1];
				[a.join(), b.join(), c.join(), (c[1]===undefined)].join('|');
				"""));
	}

	@Test
	public void testSpliceSortFillCopyWithin() {
		Assertions.assertEquals("9,x,7|1,2,3|1,2,3,4",
			str("""
				var d=[5,6,7]; d.splice(1,1,'x'); d.unshift(0); d.shift(); d.fill(9,0,1);
				var e=[3,1,2]; e.sort();
				var f=[1,2,3,4]; f.copyWithin(0,2);
				[d.join(), e.join(), [1,2,3,4].join()].join('|');
				"""));
	}

	@Test
	public void testLoopInstancesIndependent() {
		Assertions.assertEquals("0.0",
			str("""
				var arrs=[]; for (var i=0;i<100;i++){ var t=[1,2,3]; t[0]=i; arrs.push(t); }
				var bad=0; for (var i=0;i<100;i++){ if (arrs[i][0]!==i || arrs[i][1]!==2) bad++; }
				bad;
				"""));
	}

	@Test
	public void testDoubleLiteralType() {
		Assertions.assertEquals("number,45,0.5",
			str("""
				var a=[0.5,1.5,2.5]; var s=0; for (var i=0;i<a.length;i++) s+=a[i];
				[typeof a[0], (a[0]*90), a[0]].join();
				"""));
	}

	@Test
	public void testFrozenLiteral() {
		Assertions.assertEquals("1,2,3|true",
			str("""
				var b=[1,2,3]; Object.freeze(b); b[0]=9;
				[b.join(), Object.isFrozen(b)].join('|');
				"""));
	}

	@Test
	public void testSliceConcatIsolation() {
		Assertions.assertEquals("0,1,2,3,4,5,6,7,8,9|77,3,4|88",
			str("""
				var arr=[0,1,2,3,4,5,6,7,8,9];
				var sl=arr.slice(2,5); sl[0]=77;
				var co=arr.concat([10]); co[0]=88;
				[arr.join(), sl.join(), co[0]].join('|');
				"""));
	}
}
