function Node(v) { this.v = v; this.w = v * 2; this.x = v + 1; }
var n = new Node(3);
function readSum(k) {
  var s = 0;
  for (var i = 0; i < k; i++) { s += n.v; s += n.w; s += n.x; }
  return s;
}
function writeLoop(k) {
  var o = new Node(1);
  for (var i = 0; i < k; i++) { o.v = i & 1023; o.w = (i + 1) & 1023; }
  return o.v;
}
for (var w = 0; w < 3; w++) { readSum(2000000); writeLoop(2000000); }
var t0 = Date.now();
var r = readSum(10000000);
var t1 = Date.now();
var q = writeLoop(10000000);
console.log("READ_MS " + (t1 - t0) + " WRITE_MS " + (Date.now() - t1) + " r=" + r + " q=" + q);
