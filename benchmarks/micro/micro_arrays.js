function mk(i) { return { arr: [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], str: 'k' + (i & 1023), n: i }; }
function run(k) { var s = 0; for (var i = 0; i < k; i++) { var o = mk(i & 1023); s += o.arr[3] + o.n; } return s; }
for (var w = 0; w < 3; w++) run(1000000);
var t0 = Date.now();
var r = run(5000000);
console.log("ARR_MS " + (Date.now() - t0) + " r=" + r);
