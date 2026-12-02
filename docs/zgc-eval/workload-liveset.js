// 大存活集场景：先驻留 ~120 万对象（模拟游戏/应用常驻数据），再做分配 churn。
// 用于观察 G1 在 mixed GC 下的停顿增长 vs ZGC 的恒定低停顿。
let live = [];
for (let i = 0; i < 1200000; i++) live.push({ a: i, b: "s" + i });

function allocChurn(n) {
	let sum = 0;
	for (let i = 0; i < n; i++) {
		let o = { a: i, b: i * 2, c: i * 0.5 };
		o.d = o.a + o.b;
		sum += o.d;
	}
	return sum;
}
function arrayChurn(n) {
	let sum = 0;
	for (let i = 0; i < n; i++) {
		let a = [i, i + 1, i + 2];
		a.push(i * 2);
		sum += a[0] + a[3];
	}
	return sum;
}
function round(n) {
	let t0 = Date.now();
	let a = allocChurn(n);
	let t1 = Date.now();
	let b = arrayChurn(n);
	let t2 = Date.now();
	return { alloc: t1 - t0, array: t2 - t1, total: t2 - t0 + ((a + b) === 0 ? 1 : 0) };
}
round(50000); round(100000);
let N = 1500000, total = 0;
for (let r = 0; r < 8; r++) {
	let m = round(N);
	total += m.total;
	console.log("round=" + r + " alloc=" + m.alloc + "ms array=" + m.array + "ms total=" + m.total + "ms");
}
console.log("live=" + live.length + " rounds-total=" + total + "ms");
console.log("done");
