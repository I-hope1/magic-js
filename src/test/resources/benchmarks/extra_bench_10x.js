// Extra multi-workload micro/kernel benchmark runnable identically on MagicJS CLI and Node.js
// Hoist constructor/prototype definitions out of loop functions so repeated invocations do not
// allocate fresh prototypes and shapes per call across engines.

function State(a, b, c, idx) {
  this.a = a | 0;
  this.b = b | 0;
  this.c = c | 0;
  this.idx = idx | 0;
}

function benchIntCrypto() {
  var table = new Array(256);
  for (var i = 0; i < 256; i++) {
    table[i] = (i * 0x9e3779b1) & 0x7fffffff;
  }
  var st = new State(0x1234567, 0x89abcde, 0x0fedcba, 0);
  var steps = 2000000;
  for (var k = 0; k < steps; k++) {
    // Mixes integer arithmetic (st.idx++, st.c += 1) with bitwise & indexing reads (table[st.idx & 255], st.a ^ ...)
    st.idx = (st.idx + 1) & 255;
    st.c++;
    var t = table[st.idx & 255];
    st.a = ((st.a ^ t) + (st.b >> 3)) | 0;
    st.b = ((st.b << 5) ^ (st.a & 0xffff) ^ st.c) | 0;
  }
  return (st.a ^ st.b ^ st.c) | 0;
}

function Strength(v) { this.val = v; }
function UnaryA(v, s) { this.v = v; this.strength = s; }
UnaryA.prototype.execute = function () { return (this.v.val + this.strength.val) | 0; };
function UnaryB(v, s) { this.v = v; this.strength = s; }
UnaryB.prototype.execute = function () { return ((this.v.val << 1) - this.strength.val) | 0; };
function BinaryA(a, b, s) { this.a = a; this.b = b; this.strength = s; }
BinaryA.prototype.execute = function () { return (this.a.val + this.b.val + this.strength.val) | 0; };
function BinaryB(a, b, s) { this.a = a; this.b = b; this.strength = s; }
BinaryB.prototype.execute = function () { return (this.a.val - this.b.val + (this.strength.val & 7)) | 0; };

function benchPolyDeltaBlue() {

  var v0 = { val: 3 }, v1 = { val: 7 }, v2 = { val: 11 };
  var s0 = new Strength(1), s1 = new Strength(2), s2 = new Strength(5);
  var constraints = [
    new UnaryA(v0, s0),
    new UnaryB(v1, s1),
    new BinaryA(v0, v1, s2),
    new BinaryB(v1, v2, s1)
  ];
  var acc = 0;
  for (var i = 0; i < 1000000; i++) {
    var c = constraints[i & 3];
    acc = (acc + c.execute()) | 0;
    v0.val = (v0.val + 1) & 1023;
    v1.val = (v1.val + 2) & 1023;
  }
  return acc;
}

function Vec(x, y, z) { this.x = x; this.y = y; this.z = z; }

function benchRayTrace() {
  var ro = new Vec(0.0, 1.5, -5.0);
  var rd = new Vec(0.25, -0.1, 0.96);
  var center = new Vec(0.5, 1.0, 2.0);
  var sum = 0.0;
  for (var i = 0; i < 1500000; i++) {
    var ocx = ro.x - center.x;
    var ocy = ro.y - center.y;
    var ocz = ro.z - center.z;
    var b = ocx * rd.x + ocy * rd.y + ocz * rd.z;
    var c = ocx * ocx + ocy * ocy + ocz * ocz - 4.0;
    var disc = b * b - c;
    if (disc > 0.0) {
      sum += -b - Math.sqrt(disc);
    }
    center.x = (center.x + 0.00001);
    if (center.x > 1.5) center.x = -0.5;
  }
  return Math.round(sum * 100);
}

function benchNavierDense() {
  var N = 32;
  var size = (N + 2) * (N + 2);
  var x = new Array(size);
  var x0 = new Array(size);
  for (var i = 0; i < size; i++) {
    x[i] = (i & 15) * 0.1;
    x0[i] = ((i * 3) & 7) * 0.25;
  }
  var row = N + 2;
  var a = 0.125;
  var invC = 1.0 / (1.0 + 4.0 * a);
  for (var iter = 0; iter < 1500; iter++) {
    for (var j = 1; j <= N; j++) {
      var idx = j * row + 1;
      for (var k = 1; k <= N; k++) {
        x[idx] = (x0[idx] + a * (x[idx - 1] + x[idx + 1] + x[idx - row] + x[idx + row])) * invC;
        idx++;
      }
    }
  }
  return Math.round(x[row * 16 + 16] * 1000000);
}

function bench(name, fn, warm, runs) {
  var check = 0;
  for (var w = 0; w < warm; w++) check = fn();
  var times = [];
  for (var r = 0; r < runs; r++) {
    var t0 = Date.now();
    check = fn();
    times.push(Date.now() - t0);
  }
  console.log(name + " check=" + check + " ms=" + times.join(","));
}

bench("intCrypto", benchIntCrypto, 3, 5);
bench("polyDeltaBlue", benchPolyDeltaBlue, 3, 5);
bench("rayTrace", benchRayTrace, 3, 5);
bench("navierDense", benchNavierDense, 3, 5);

