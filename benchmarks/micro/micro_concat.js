function build(i) {
  return "String for key " + i + " in leaf node";
}
function run(k) {
  var last = "";
  for (var i = 0; i < k; i++) { last = build(i & 1023); }
  return last;
}
for (var w = 0; w < 3; w++) run(1000000);
var t0 = Date.now();
var r = run(5000000);
console.log("CONCAT_MS " + (Date.now() - t0) + " r=" + r);
