function A(){ this.v = 1; } A.prototype.m = function (x) { return this.v + x; };
function B(){ this.v = 2; } B.prototype.m = function (x) { return this.v + x; };
function C(){ this.v = 3; } C.prototype.m = function (x) { return this.v + x; };
function D(){ this.v = 4; } D.prototype.m = function (x) { return this.v + x; };
function E(){ this.v = 5; } E.prototype.m = function (x) { return this.v + x; };
function F(){ this.v = 6; } F.prototype.m = function (x) { return this.v + x; };
function G(){ this.v = 7; } G.prototype.m = function (x) { return this.v + x; };
function H(){ this.v = 8; } H.prototype.m = function (x) { return this.v + x; };

var poly = [new A(), new B(), new C(), new D(), new E(), new F(), new G(), new H()];
function callMega(o, x) { return o.m(x); }
function runMega(n) {
  var acc = 0;
  for (var i = 0; i < n; i++) { acc += callMega(poly[i & 7], i & 15); }
  return acc;
}
function runMono(n) {
  var a = poly[0];
  var acc = 0;
  for (var i = 0; i < n; i++) { acc += a.m(i & 15); }
  return acc;
}
function benchMega(n) { var t0 = Date.now(); var r = runMega(n); return (Date.now() - t0); }
function benchMono(n) { var t0 = Date.now(); var r = runMono(n); return (Date.now() - t0); }

var N = 5000000;
for (var w = 0; w < 3; w++) { benchMega(N); benchMono(N); }
console.log("MEGA_MS " + benchMega(N));
console.log("MONO_MS " + benchMono(N));
