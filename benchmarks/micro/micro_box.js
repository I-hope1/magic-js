function Node(v) { this.v = v; this.w = v + 1; }
var n = new Node(3);
function f(x) { return x; }
function run(k) { var s = 0; for (var i = 0; i < k; i++) { s += f(n.v); s += f(n.w); } return s; }
for (var w = 0; w < 3; w++) run(2000000);
var t0 = Date.now();
var r = run(10000000);
console.log("BOX_MS " + (Date.now() - t0) + " r=" + r);
