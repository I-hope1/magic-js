function mk(i) { return { a: i, b: i + 1, c: i * 2, d: i - 1 }; }
function run(k) { var s = 0; for (var i = 0; i < k; i++) { var o = mk(i & 1023); s += o.a + o.b + o.c + o.d; } return s; }
for (var w = 0; w < 3; w++) run(2000000);
var t0 = Date.now();
var r = run(10000000);
console.log("LIT_MS " + (Date.now() - t0) + " r=" + r);
