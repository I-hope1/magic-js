function Ordered() { this.elms = [1,2,3,4,5,6,7,8,9,10]; }
Ordered.prototype.size = function () { return this.elms.length; };
Ordered.prototype.at = function (i) { return this.elms[i]; };
var o = new Ordered();
function run(k) { var s = 0; for (var i = 0; i < k; i++) { for (var j = 0; j < o.size(); j++) { s += o.at(j); } } return s; }
for (var w = 0; w < 3; w++) run(300000);
var t0 = Date.now();
var r = run(2000000);
console.log("PC_MS " + (Date.now() - t0) + " r=" + r);
