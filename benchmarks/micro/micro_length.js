var arr = [1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16];
var obj = { n: 16 };
function run(n) {
  var s = 0;
  for (var i = 0; i < n; i++) { s += arr.length; }
  return s;
}
for (var w = 0; w < 3; w++) run(3000000);
var t0 = Date.now();
var r = run(20000000);
console.log("LEN_MS " + (Date.now() - t0) + " r=" + r);
