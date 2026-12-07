package hope.magic.js.test;

import hope.magic.js.runtime.JSContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 4b: ES2020/ES2023 Array.prototype 方法（at / copyWithin / findLast /
 * findLastIndex / flatMap / toReversed / toSorted / toSpliced / with / keys / entries）。
 *
 * <p>这些方法全部走通用 LengthOfArrayLike + HasProperty/Get 语义，并且
 * toReversed/toSorted/toSpliced 保持"不修改原数组"，其输出数组按规范对
 * 空洞的处理方式生成（toReversed/toSorted 保留空洞，toSpliced/with 用 Get 物化 undefined）。</p>
 */
public class Phase4ArrayMethodsTest {

	private static String eval(JSContext cx, String src) {
		return String.valueOf(cx.eval(src));
	}

	@Test
	void testAt() {
		JSContext cx = new JSContext();
		assertEquals("3,1,2,undefined,undefined", eval(cx,
			"[1,2,3].at(2) + ',' + [1,2,3].at(-3) + ',' + [1,2,3].at(-2) + ',' + [1,2,3].at(3) + ',' + [1,2,3].at(-4)"));
		assertEquals("x", eval(cx, "Array.prototype.at.call({length:3, 2:'x'}, 2)"));
		assertEquals("undefined", eval(cx, "Array.prototype.at.call({length:1}, 5)"));
		assertEquals("undefined", eval(cx, "[].at(0)"));
	}

	@Test
	void testCopyWithin() {
		JSContext cx = new JSContext();
		assertEquals("[1,2,1,2,3]", eval(cx, "JSON.stringify([1,2,3,4,5].copyWithin(2, 0))"));
		assertEquals("[1,2,3,1,2]", eval(cx, "JSON.stringify([1,2,3,4,5].copyWithin(-2, 0))"));
		assertEquals("[4,5,3,4,5]", eval(cx, "JSON.stringify([1,2,3,4,5].copyWithin(0, -2))"));
		// 源位置是空洞时删除目标位置（与 reverse 的空洞语义一致）
		assertEquals("false,true", eval(cx, """
			var a = [1,,3];
			a.copyWithin(0, 1);
			String(a.hasOwnProperty(0)) + ',' + String(a.hasOwnProperty(2));
		"""));
		// 重叠 copy 必须反向进行
		assertEquals("[1,2,3,1,2,3]", eval(cx, "JSON.stringify([1,2,3,4,5,6].copyWithin(3, 0, 3))"));
	}

	@Test
	void testFindLastAndFindLastIndex() {
		JSContext cx = new JSContext();
		assertEquals("8,3", eval(cx, """
			var a = [2,4,6,8];
			var found = a.findLast(function (v) { return v < 10; });
			var idx = a.findLastIndex(function (v) { return v > 4; });
			found + ',' + idx;
		"""));
		assertEquals("undefined,-1", eval(cx, """
			var a = [1,2,3];
			String(a.findLast(function (v) { return v > 9; })) + ',' + a.findLastIndex(function (v) { return v > 9; });
		"""));
		// 空洞被跳过（不调用回调）
		assertEquals("0,1", eval(cx, """
			var a = [1,,3]; delete a[2];
			var calls = [];
			a.findLastIndex(function (v, i) { calls.push(i); return v === 1; }) + ',' + calls.length;
		"""));
	}

	@Test
	void testFlatMap() {
		JSContext cx = new JSContext();
		assertEquals("[1,2,2,4]", eval(cx, "JSON.stringify([1,2].flatMap(function (x) { return [x, x * 2]; }))"));
		assertEquals("[1,2,3]", eval(cx, "JSON.stringify([1,[2,3]].flatMap(function (x) { return x; }))"));
		// 空洞被跳过
		assertEquals("[1,2]", eval(cx, "JSON.stringify([1,,2].flatMap(function (x) { return x; }))"));
		// 只展开一层
		assertEquals("[[2]]", eval(cx, "JSON.stringify([1].flatMap(function () { return [[2]]; }))"));
		// 长度被裁剪到实际元素数
		assertEquals("3", eval(cx, "String([1,[2,3]].flatMap(function (x) { return x; }).length)"));
	}

	@Test
	void testToReversed() {
		JSContext cx = new JSContext();
		assertEquals("[3,2,1]", eval(cx, "JSON.stringify([1,2,3].toReversed())"));
		assertEquals("[1,2,3]", eval(cx, "var a=[1,2,3]; a.toReversed(); JSON.stringify(a)"));
		// 空洞保留
		assertEquals("3,false", eval(cx, "var b=[1,,3].toReversed(); b[0] + ',' + String(b.hasOwnProperty(1))"));
	}

	@Test
	void testToSorted() {
		JSContext cx = new JSContext();
		assertEquals("[1,2,3]", eval(cx, "JSON.stringify([3,1,2].toSorted())"));
		assertEquals("[1,2,5,10]", eval(cx, "JSON.stringify([10,2,5,1].toSorted(function (a, b) { return a - b; }))"));
		assertEquals("[3,1,2]", eval(cx, "var a=[3,1,2]; a.toSorted(); JSON.stringify(a)"));
		// 空洞被压缩到尾部，输出长度不变
		assertEquals("3,true,false", eval(cx, "var b=[3,,1].toSorted(); b.length + ',' + String(b.hasOwnProperty(0)) + ',' + String(b.hasOwnProperty(2))"));
		// 稳定性
		assertEquals("c,a,b", eval(cx, """
			var items = [{k:1,v:'a'},{k:1,v:'b'},{k:0,v:'c'}];
			items.toSorted(function (x, y) { return x.k - y.k; }).map(function (o) { return o.v; }).join(',');
		"""));
		// 非函数比较器抛 TypeError
		assertEquals("TypeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { [1,2].toSorted(1); });
		"""));
	}

	@Test
	void testToSpliced() {
		JSContext cx = new JSContext();
		assertEquals("[1,2,3]", eval(cx, "JSON.stringify([1,2,3].toSpliced())"));
		assertEquals("[1,2,3]", eval(cx, "var a=[1,2,3]; a.toSpliced(1, 1); JSON.stringify(a)"));
		assertEquals("[1]", eval(cx, "JSON.stringify([1,2,3].toSpliced(1))"));
		assertEquals("[1,9,3]", eval(cx, "JSON.stringify([1,2,3].toSpliced(1, 1, 9))"));
		assertEquals("[1,2,9,10]", eval(cx, "JSON.stringify([1,2].toSpliced(2, 0, 9, 10))"));
		assertEquals("[1,2,9]", eval(cx, "JSON.stringify([1,2,3].toSpliced(-1, 1, 9))"));
		assertEquals("[1,2]", eval(cx, "JSON.stringify([1,2,3].toSpliced(-1, 1))"));
		// toSpliced 用 Get 读取，空洞物化为 undefined（具有自有属性）
		assertEquals("true", eval(cx, "String([1,,3].toSpliced(0, 0).hasOwnProperty(1))"));
		assertEquals("undefined", eval(cx, "String([1,,3].toSpliced(0, 0)[1])"));
	}

	@Test
	void testWith() {
		JSContext cx = new JSContext();
		assertEquals("[1,9,3]", eval(cx, "JSON.stringify([1,2,3].with(1, 9))"));
		assertEquals("[1,2,9]", eval(cx, "JSON.stringify([1,2,3].with(-1, 9))"));
		assertEquals("[9,2,3]", eval(cx, "JSON.stringify([1,2,3].with(-3, 9))"));
		assertEquals("[1,2,3]", eval(cx, "var a=[1,2,3]; a.with(0, 9); JSON.stringify(a)"));
		assertEquals("RangeError,RangeError", eval(cx, """
			function err(f) { try { f(); return 'no'; } catch (e) { return e.name; } }
			err(function () { [1,2,3].with(3, 9); }) + ',' + err(function () { [1,2,3].with(-4, 9); });
		"""));
		// with 用 Get 读取，空洞物化
		assertEquals("true", eval(cx, "String([1,,3].with(0, 1).hasOwnProperty(1))"));
	}

	@Test
	void testKeysAndEntriesIterators() {
		JSContext cx = new JSContext();
		assertEquals("0,1,2", eval(cx, """
			var out = [];
			for (var k of [10,20,30].keys()) out.push(k);
			out.join(',');
		"""));
		assertEquals("0=10|1=20", eval(cx, """
			var out = [];
			for (var pair of [10,20].entries()) out.push(pair[0] + '=' + pair[1]);
			out.join('|');
		"""));
		assertEquals("true", eval(cx, """
			var it = [1].entries();
			it[Symbol.iterator]() === it;
		"""));
		// 空洞：keys 迭代索引；values/entries 对空洞产出 undefined
		assertEquals("0,1,2", eval(cx, "var o=[]; for (var k of [,,3].keys()) o.push(k); o.join(',')"));
		assertEquals("undefined", eval(cx, "var it=[,,3].entries(); it.next().value[1]"));
	}

	@Test
	void testMethodPropertyDescriptors() {
		JSContext cx = new JSContext();
		assertEquals("true,false,true", eval(cx, """
			var desc = Object.getOwnPropertyDescriptor(Array.prototype, 'at');
			[desc.writable, desc.enumerable, desc.configurable].join(',');
		"""));
		assertEquals("true,false,true", eval(cx, """
			var desc = Object.getOwnPropertyDescriptor(Array.prototype, 'toSorted');
			[desc.writable, desc.enumerable, desc.configurable].join(',');
		"""));
		assertEquals("true,false,true", eval(cx, """
			var desc = Object.getOwnPropertyDescriptor(Array.prototype, 'keys');
			[desc.writable, desc.enumerable, desc.configurable].join(',');
		"""));
		// 规范 function.length
		assertEquals("1,2,1,1,1,0,1,2,2,0,0", eval(cx, """
			[Array.prototype.at.length, Array.prototype.copyWithin.length,
			 Array.prototype.findLast.length, Array.prototype.findLastIndex.length,
			 Array.prototype.flatMap.length, Array.prototype.toReversed.length,
			 Array.prototype.toSorted.length, Array.prototype.toSpliced.length,
			 Array.prototype.with.length, Array.prototype.keys.length,
			 Array.prototype.entries.length].join(',');
		"""));
	}
}
