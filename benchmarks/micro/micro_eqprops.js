var Direction = { NONE: -1, FORWARD: 1, BACKWARD: 2 };
function Constraint() { this.direction = Direction.NONE; this.v = 0; }
Constraint.prototype.isSatisfied = function () { return this.direction != Direction.NONE; };
Constraint.prototype.setForward = function () { this.direction = Direction.FORWARD; };
var c = new Constraint();
function run(k) { var t = 0; for (var i = 0; i < k; i++) { if (c.isSatisfied()) t++; c.setForward(); if (c.isSatisfied()) t++; } return t; }
for (var w = 0; w < 3; w++) run(2000000);
var t0 = Date.now();
var r = run(10000000);
console.log("EQP_MS " + (Date.now() - t0) + " r=" + r);
