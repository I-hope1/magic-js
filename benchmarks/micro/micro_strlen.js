var strs = ["alpha", "beta", "gamma", "delta", "epsilon"];
function run(k) {
  var acc = 0;
  for (var i = 0; i < k; i++) {
    var s = strs[i & 4];
    if (s.length === 5) acc++;
    if (s.length > 4) acc++;
    if (s.length !== 3) acc++;
  }
  return acc;
}
for (var w = 0; w < 3; w++) run(500000);
var t0 = Date.now();
var r = run(3000000);
console.log("STRLEN_MS " + (Date.now() - t0) + " r=" + r);
