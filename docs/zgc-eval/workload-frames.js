// 帧时间分布负载：驻留 ~120 万对象后，执行 800 个"帧"（每帧约数毫秒的分配+属性访问）。
// 用 Date.now() 记录每帧耗时，输出 p50/p95/p99/max —— 衡量 ZGC 的屏障/并发线程开销与 G1 的停顿毛刺。
let live = [];
for (let i = 0; i < 1200000; i++) live.push({ a: i, b: "s" + i });

function frameWork(n) {
	let sum = 0;
	for (let i = 0; i < n; i++) {
		let o = { x: i, y: i + 1, z: "t" + i };
		o.w = o.x + o.y;
		sum += o.w;
	}
	return sum;
}

// 预热
frameWork(150000);
frameWork(150000);

let times = [];
let busy = 0;
for (let f = 0; f < 800; f++) {
	let t0 = Date.now();
	busy += frameWork(150000);
	let dt = Date.now() - t0;
	times.push(dt);
}
let total = 0;
for (let i = 0; i < times.length; i++) total += times[i];
times.sort((a, b) => a - b);
function pct(p) {
	return times[Math.min(times.length - 1, Math.floor(times.length * p))];
}
console.log("frames=" + times.length + " p50=" + pct(0.5) + "ms p95=" + pct(0.95) + "ms p99=" + pct(0.99) + "ms max=" + times[times.length - 1] + "ms total=" + total + "ms live=" + live.length + " busy=" + busy);
console.log("done");
