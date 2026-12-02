// magic-js GC 评估负载：混合"短命对象 / 数组 / 字符串 / 数值调用"四类分配 churn。
// 每轮结果以毫秒打印，便于外部对比不同 GC 配置下的吞吐与停顿表现。
// 用法: java <gc-flags> -Xms1g -Xmx1g -jar magic-js-all.jar workload.js

function allocChurn(n) {
	let sum = 0;
	for (let i = 0; i < n; i++) {
		let o = { a: i, b: i * 2, c: i * 0.5 };
		o.d = o.a + o.b;
		sum += o.d + o.c;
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

function stringChurn(n) {
	let s = "";
	for (let i = 0; i < n; i++) s = "x" + i;
	return s.length;
}

function callChurn(n) {
	let s = 0;
	for (let i = 0; i < n; i++) s += Math.sqrt(i) < 0 ? 0 : 1;
	return s;
}

function round(n) {
	let t0 = Date.now();
	let a = allocChurn(n);
	let t1 = Date.now();
	let b = arrayChurn(n);
	let t2 = Date.now();
	let c = stringChurn(n);
	let t3 = Date.now();
	let d = callChurn(n * 5);
	let t4 = Date.now();
	let sink = (a + b + c + d) === 0 ? 1 : 0;
	return { alloc: t1 - t0, array: t2 - t1, str: t3 - t2, call: t4 - t3, total: t4 - t0 + sink };
}

// 预热：让 JIT 编译与 shape/IC 稳定下来
round(50000);
round(200000);
round(200000);

let N = 2000000;
let rounds = 8;
let total = 0;
for (let r = 0; r < rounds; r++) {
	let m = round(N);
	total += m.total;
	console.log("round=" + r + " alloc=" + m.alloc + "ms array=" + m.array + "ms str=" + m.str + "ms call=" + m.call + "ms total=" + m.total + "ms");
}
console.log("rounds-total=" + total + "ms");
console.log("done");
