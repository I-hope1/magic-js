function f(x) { return x + 1; }
function g(x) { return f(x) + f(x + 1); }
function run(n) {
  var acc = 0;
  for (var i = 0; i < n; i++) { acc += g(i & 1023); }
  return acc;
}
for (var w = 0; w < 3; w++) run(2000000);
var t0 = Date.now();
var r = run(10000000);
console.log("DIRECT_MS " + (Date.now() - t0) + " r=" + r);
