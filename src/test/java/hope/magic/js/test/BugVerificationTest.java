package hope.magic.js.test;

import hope.magic.js.compiler.JSCompiler;
import hope.magic.js.runtime.*;
import hope.magic.runtime.*;
import org.junit.jupiter.api.*;

import java.nio.file.*;

public class BugVerificationTest {

	@Test
	public void testMagicInvokerClassLoader() {
		Magic.install();

		Assertions.assertNull(MagicInvoker.class.getClassLoader(), "MagicInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity0Invoker.class.getClassLoader(), "Arity0Invoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity1Invoker.class.getClassLoader(), "Arity1Invoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity2Invoker.class.getClassLoader(), "Arity2Invoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity3Invoker.class.getClassLoader(), "Arity3Invoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(GenericInvoker.class.getClassLoader(), "GenericInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity0CtorInvoker.class.getClassLoader(), "Arity0CtorInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity1CtorInvoker.class.getClassLoader(), "Arity1CtorInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity2CtorInvoker.class.getClassLoader(), "Arity2CtorInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Arity3CtorInvoker.class.getClassLoader(), "Arity3CtorInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(GenericCtorInvoker.class.getClassLoader(), "GenericCtorInvoker must be loaded by BootstrapClassLoader");
		Assertions.assertNull(BootStableHolder.class.getClassLoader(), "BootStableHolder must be loaded by BootstrapClassLoader");
		Assertions.assertNull(BootTestStableHolder.class.getClassLoader(), "BootTestStableHolder must be loaded by BootstrapClassLoader");
		Assertions.assertNull(Schubfach.class.getClassLoader(), "Schubfach must be loaded by BootstrapClassLoader");
	}

	@Test
	public void testBug01_ShapeAndSlotTypeMismatchInIC() {
		JSContext cx = new JSContext();
		String script = """
		 function readVal(o) {
		 	return o.val;
		 }
		 let obj = { val: 1.5 };
		 // 1. 预热 IC 使其绑定 Double 槽位快速读取
		 let first = readVal(obj);
		 // 2. 将属性重写为字符串
		 obj.val = "hello";
		 // 3. 再次通过 IC 读取
		 let second = readVal(obj);
		 second;
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals("hello", res, "IC should return updated String value instead of 0.0 or old double bits");
	}

	@Test
	public void testBug03A_TryFinallyWithReturn() {
		JSContext cx = new JSContext();
		String script = """
		 var cleaned = false;
		 function testReturn() {
		 	try {
		 		return 42;
		 	} finally {
		 		cleaned = true;
		 	}
		 }
		 var res = testReturn();
		 [res, cleaned];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(42.0, ((Number) cx.eval("res;")).doubleValue());
		Assertions.assertEquals(true, cx.eval("cleaned;"), "finally block must be executed even if return statement is in try block");
	}

	@Test
	public void testBug03B_PureTryFinallyWithException() {
		JSContext cx = new JSContext();
		String script = """
		 var cleaned = false;
		 try {
		 	try {
		 		throw new Error("boom");
		 	} finally {
		 		cleaned = true;
		 	}
		 } catch (e) {
		 	// caught
		 }
		 cleaned;
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(true, res, "finally block must be executed when exception is thrown in try without catch");
	}

	@Test
	public void testBug06_ConstantFolderVarHoistingErasure() {
		JSContext cx = new JSContext();
		String script = """
		 var x = 99;
		 function f() {
		 	if (false) {
		 		var x = 1;
		 	}
		 	return x;
		 }
		 f();
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(JSUndefined.INSTANCE, res, "var x in dead if-branch should be hoisted to local scope, shadowing global x and returning undefined");
	}

	@Test
	public void testBug09_ObjectLiteralFollowedByDivision() {
		JSContext cx = new JSContext();
		String script = """
		 let res = { a: 10 } / 2;
		 res;
		 """;
		Object res = cx.eval(script);
		Assertions.assertTrue(Double.isNaN(((Number) res).doubleValue()));
	}

	@Test
	public void testBug07_IntAdditionOverflow() {
		JSContext cx = new JSContext();
		String script = """
		 let a = 2000000000;
		 let b = 2000000000;
		 let c = a + b;
		 c;
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(4000000000.0, ((Number) res).doubleValue(), "2000000000 + 2000000000 should overflow to 4000000000.0, not negative int");
	}

	@Test
	public void testBug02_NestedClosureScope() {
		JSContext cx = new JSContext();
		String script = """
		 function makeCounter() {
		 	let count = 0;
		 	return function() {
		 		count = count + 1;
		 		return count;
		 	};
		 }
		 let c1 = makeCounter();
		 let c2 = makeCounter();
		 let a1 = c1();
		 let a2 = c1();
		 let b1 = c2();
		 [a1, a2, b1];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(1.0, ((Number) cx.eval("a1;")).doubleValue());
		Assertions.assertEquals(2.0, ((Number) cx.eval("a2;")).doubleValue());
		Assertions.assertEquals(1.0, ((Number) cx.eval("b1;")).doubleValue(), "c2 should have its own independent closure state, starting from 1");
	}

	@Test
	public void testBug02_MultiLevelNestedClosures() {
		JSContext cx = new JSContext();
		String script = """
		 function outer(x) {
		 	return function(y) {
		 		return function(z) {
		 			return x + y + z;
		 		};
		 	};
		 }
		 let f = outer(10)(20);
		 let r1 = f(30);
		 let r2 = f(40);
		 [r1, r2];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(60.0, ((Number) cx.eval("r1;")).doubleValue());
		Assertions.assertEquals(70.0, ((Number) cx.eval("r2;")).doubleValue());
	}

	@Test
	public void testBug02_SharedMutatedClosureState() {
		JSContext cx = new JSContext();
		String script = """
		 function createAccount(initialBalance) {
		 	let balance = initialBalance;
		 	return {
		 		deposit: function(amt) { balance = balance + amt; return balance; },
		 		withdraw: function(amt) { balance = balance - amt; return balance; },
		 		getBalance: function() { return balance; }
		 	};
		 }
		 let acc = createAccount(100);
		 let d1 = acc.deposit(50);
		 let w1 = acc.withdraw(20);
		 let b = acc.getBalance();
		 [d1, w1, b];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals(150.0, ((Number) cx.eval("d1;")).doubleValue());
		Assertions.assertEquals(130.0, ((Number) cx.eval("w1;")).doubleValue());
		Assertions.assertEquals(130.0, ((Number) cx.eval("b;")).doubleValue());
	}

	@Test
	public void testClassInheritanceWithClosures() {
		JSContext cx = new JSContext();
		String script = """
		 function createInheritanceFactory(basePrefix, derivedSuffix) {
		 	class Base {
		 		constructor(val) {
		 			this.val = val;
		 		}
		 		greet() {
		 			return basePrefix + ":" + this.val;
		 		}
		 	}
		 	class Derived extends Base {
		 		constructor(val, extra) {
		 			super(val);
		 			this.extra = extra;
		 		}
		 		greet() {
		 			return super.greet() + ":" + derivedSuffix + ":" + this.extra;
		 		}
		 	}
		 	return Derived;
		 }
		 let Cls1 = createInheritanceFactory("Hello", "World");
		 let Cls2 = createInheritanceFactory("Hi", "Earth");
		 let o1 = new Cls1("Alice", 1);
		 let o2 = new Cls2("Bob", 2);
		 let r1 = o1.greet();
		 let r2 = o2.greet();
		 [r1, r2];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals("Hello:Alice:World:1", cx.eval("r1;"));
		Assertions.assertEquals("Hi:Bob:Earth:2", cx.eval("r2;"));
	}

	@Test
	public void testClassCapturedByNameInClosure() {
		JSContext cx = new JSContext();
		String script = """
		 function makeFactory(prefix) {
		 	class Product {
		 		constructor(id) {
		 			this.name = prefix + ":" + id;
		 		}
		 		getName() {
		 			return this.name;
		 		}
		 	}
		 	return function(id) {
		 		return new Product(id);
		 	};
		 }
		 let factory1 = makeFactory("A");
		 let factory2 = makeFactory("B");
		 let p1 = factory1(1);
		 let p2 = factory2(2);
		 let r1 = p1.getName();
		 let r2 = p2.getName();
		 [r1, r2];
		 """;
		Object res = cx.eval(script);
		Assertions.assertEquals("A:1", cx.eval("r1;"));
		Assertions.assertEquals("B:2", cx.eval("r2;"));
	}

	@Test
	public void testClassInheritanceFullClosureScenario() {
		JSContext cx = new JSContext();
		String script = """
		 function createZoo(zooName) {
		 	let totalAnimals = 0;
		 
		 	class Animal {
		 		constructor(kind) {
		 			this.kind = kind;
		 			totalAnimals++;
		 		}
		 		info() {
		 			return zooName + " animal: " + this.kind;
		 		}
		 	}
		 
		 	class Bird extends Animal {
		 		constructor(name, wingspan) {
		 			super("Bird:" + name);
		 			this.wingspan = wingspan;
		 		}
		 		info() {
		 			return super.info() + " [span=" + this.wingspan + "m, total=" + totalAnimals + "]";
		 		}
		 	}
		 
		 	return function(name, wingspan) {
		 		return new Bird(name, wingspan);
		 	};
		 }
		 
		 let zooA = createZoo("London Zoo");
		 let zooB = createZoo("Beijing Zoo");
		 
		 let eagleA = zooA("Eagle", 2.1);
		 let parrotA = zooA("Parrot", 0.5);
		 
		 let craneB = zooB("Crane", 1.8);
		 
		 let rA1 = eagleA.info();
		 let rA2 = parrotA.info();
		 let rB1 = craneB.info();
		 [rA1, rA2, rB1];
		 """;
		cx.eval(script);
		Assertions.assertEquals("London Zoo animal: Bird:Eagle [span=2.1m, total=2]", cx.eval("rA1;"));
		Assertions.assertEquals("London Zoo animal: Bird:Parrot [span=0.5m, total=2]", cx.eval("rA2;"));
		Assertions.assertEquals("Beijing Zoo animal: Bird:Crane [span=1.8m, total=1]", cx.eval("rB1;"));
	}

	@Test
	public void testLoopInvariantSlotHoisting() {
		JSContext cx = new JSContext();
		String script = """
		 var multiplier = 3;
		 function compute(arr) {
		 	var sum = 0;
		 	for (var i = 0; i < arr.length; i++) {
		 		sum += arr[i] * multiplier;
		 	}
		 	return sum;
		 }
		 var list = [1, 2, 3, 4, 5];
		 var res = compute(list);
		 """;
		cx.eval(script);
		Assertions.assertEquals(45.0, ((Number) cx.eval("res;")).doubleValue());

		// While loop test
		String whileScript = """
		 var factor = 2;
		 var i = 0;
		 var acc = 0;
		 while (i < 5) {
		 	acc += i * factor;
		 	i++;
		 }
		 acc;
		 """;
		Assertions.assertEquals(20.0, ((Number) cx.eval(whileScript)).doubleValue());

		// Re-assigned variable should not break semantics
		String mutateScript = """
		 var step = 1;
		 var total = 0;
		 for (var j = 0; j < 3; j++) {
		 	total += step;
		 	step = step * 2;
		 }
		 total;
		 """;
		Assertions.assertEquals(7.0, ((Number) cx.eval(mutateScript)).doubleValue());
	}

	@Test
	public void testDumpPolyBytecode() throws Exception {
		JSCompiler.ENABLE_INTEGER_MOD_SPECIALIZATION = true;
		JSCompiler.CLASS_DUMP_HOOK = (name, bytes) -> {
			if (name.contains("Function")) {
				try {
					Files.writeString(Path.of("poly_disasm.txt"), JSCompiler.disassemble(bytes));
				} catch (Exception e) {
					e.printStackTrace();
				}
			}
		};
		JSContext cx = new JSContext();
		String init_poly = """
		 var pool = [
		     { type: 1, val: 10, tag: 5 },
		     { type: 2, val: 20.5, meta: 3.14 },
		     { type: 3, val: 30, flag: 1, note: 100 },
		     { type: 4, val: 40, extra: { base: 200 } },
		     { type: 5, val: 50.25, delta: 1.75 }
		 ];
		 """;
		String code_poly = """
		 var total = 0;
		 var factor = 1;
		 
		 for (var i = 0; i < 2000; i++) {
		     var item = pool[i % 5];
		     var t = item.type;
		 
		     if (i % 2 === 0) {
		         factor = i % 10;
		     } else {
		         factor = (i % 10) + 0.5;
		     }
		 
		     var contribution = 0;
		     if (t === 1) {
		         contribution = item.val * factor + item.tag;
		     } else if (t === 2) {
		         contribution = item.val * 1.5 + factor * item.meta;
		     } else if (t === 3) {
		         contribution = (item.val + factor) * item.flag + item.note;
		     } else if (t === 4) {
		         contribution = item.extra.base + item.val * factor;
		     } else {
		         contribution = item.val * factor - item.delta;
		     }
		 
		     total = total + contribution;
		 }
		 return total;
		 """;
		cx.eval(init_poly);
		cx.eval("(function() {\n" + code_poly + "\n})");
		JSCompiler.CLASS_DUMP_HOOK = null;
	}

	@Test
	public void testDistinctOffsetShapes() {
		for (int n : new int[]{1, 2, 4, 8, 64}) {
			JSContext     cx = new JSContext();
			StringBuilder sb = new StringBuilder();
			sb.append("pool_").append(n).append(" = [\n");
			for (int i = 0; i < n; i++) {
				sb.append("    { ");
				for (int p = 0; p < i; p++) {
					sb.append("dummy_").append(p).append(": 0, ");
				}
				sb.append("val: ").append(10.5 + i)
				 .append(", prop_").append(i).append(": ").append(i * 10)
				 .append(" }");
				if (i < n - 1) sb.append(",\n");
			}
			sb.append("\n];\n\n");
			sb.append("test_data_").append(n).append(" = [];\n");
			sb.append("for (var i = 0; i < 2000; i++) {\n");
			sb.append("    test_data_").append(n).append("[i] = pool_").append(n).append("[i % ").append(n).append("];\n");
			sb.append("}\n");
			cx.eval(sb.toString());

			String access = """
			 var data = test_data_%d;
			 var total = 0;
			 for (var i = 0; i < 2000; i++) {
			     total = total + data[i].val;
			 }
			 total;
			 """.formatted(n);
			Object res = cx.eval(access);
			double expected = switch (n) {
				case 1 -> 21000.0;
				case 2 -> 22000.0;
				case 4 -> 24000.0;
				case 8 -> 28000.0;
				case 64 -> 83616.0;
				default -> 0.0;
			};
			Assertions.assertEquals(expected, ((Number) res).doubleValue(), 1e-6);
		}
	}

	@Test
	public void testBugA_OffsetCollisionWithDifferentTypes() {
		JSContext cx = new JSContext();
		String script = """
		 function readVal(o) {
		 	return o.val;
		 }
		 let objA = { val: 12.5 };
		 let objB = { dummy: 1, val: 25.0 };
		 let objC = { val: "text_data", tag: 99 };
		 
		 // 预热多态 IC: 依次读 objA 和 objB (促成以 double 为主的多态状态)
		 let a = readVal(objA);
		 let b = readVal(objB);
		 
		 // 现在读 objC: offset 为 0，但类型是 String (TYPE_OBJECT)
		 let c = readVal(objC);
		 [a, b, c];
		 """;
		cx.eval(script);
		Assertions.assertEquals(12.5, ((Number) cx.eval("a;")).doubleValue());
		Assertions.assertEquals(25.0, ((Number) cx.eval("b;")).doubleValue());
		Assertions.assertEquals("text_data", cx.eval("c;"), "Must correctly return String, not 0.0 or corrupted double bits from prim0!");
	}

	@Test
	public void testBugB_SetterNotPrematurelyMegamorphicAtThreeShapes() {
		JSContext cx = new JSContext();
		String script = """
		 function writeVal(o, v) {
		 	o.val = v;
		 }
		 let o1 = { val: 1.0 };
		 let o2 = { d1: 0, val: 2.0 };
		 let o3 = { d1: 0, d2: 0, val: 3.0 };
		 let o4 = { d1: 0, d2: 0, d3: 0, val: 4.0 };
		 let o5 = { d1: 0, d2: 0, d3: 0, d4: 0, val: 5.0 };
		 
		 writeVal(o1, 10.0);
		 writeVal(o2, 20.0);
		 writeVal(o3, 30.0);
		 writeVal(o4, 40.0);
		 writeVal(o5, 50.0);
		 
		 [o1.val, o2.val, o3.val, o4.val, o5.val];
		 """;
		cx.eval(script);
		Assertions.assertEquals(10.0, ((Number) cx.eval("o1.val;")).doubleValue());
		Assertions.assertEquals(20.0, ((Number) cx.eval("o2.val;")).doubleValue());
		Assertions.assertEquals(30.0, ((Number) cx.eval("o3.val;")).doubleValue());
		Assertions.assertEquals(40.0, ((Number) cx.eval("o4.val;")).doubleValue());
		Assertions.assertEquals(50.0, ((Number) cx.eval("o5.val;")).doubleValue());
	}

	@Test
	public void testBugC_MegamorphicSetterTypeTransition() {
		JSContext     cx   = new JSContext();
		StringBuilder init = new StringBuilder();
		init.append("""
		 function setVal(o, v) {
		 	o.val = v;
		 }
		 """);
		for (int i = 0; i < 10; i++) {
			init.append("let s_").append(i).append(" = { ");
			for (int p = 0; p < i; p++) init.append("d_").append(p).append(": 0, ");
			init.append("val: ").append(i * 1.0).append(" };\n");
			init.append("setVal(s_").append(i).append(", ").append(i * 10.0).append(");\n");
		}
		init.append("""
		 let strObj = { val: "initial_string" };
		 setVal(strObj, 999.5);
		 let finalVal = strObj.val;
		 """);
		cx.eval(init.toString());
		Assertions.assertEquals(999.5, ((Number) cx.eval("finalVal;")).doubleValue());
		hope.magic.js.runtime.JSObject jsObj  = (hope.magic.js.runtime.JSObject) cx.eval("strObj;");
		int                            offset = jsObj.shape.getOffset("val");
		Assertions.assertEquals(hope.magic.js.runtime.JSShape.TYPE_DOUBLE, jsObj.shape.getBaseType(offset),
		 "strObj's shape must transition to TYPE_DOUBLE instead of remaining TYPE_OBJECT");
	}

	@Test
	public void testPrototypeMethodDispatchDifferentClassesSameShape() {
		JSContext cx = new JSContext();
		String script = """
		 	class Dog {
		 		speak() { return "woof"; }
		 	}
		 	class Cat {
		 		speak() { return "meow"; }
		 	}
		 	function makeNoise(animal) {
		 		return animal.speak();
		 	}
		 	let dogResult = makeNoise(new Dog());
		 	let catResult = makeNoise(new Cat());
		 	[dogResult, catResult];
		 """;
		cx.eval(script);
		Assertions.assertEquals("woof", cx.eval("dogResult;"));
		Assertions.assertEquals("meow", cx.eval("catResult;"));
	}

	@Test
	public void testPrototypeMethodCallPerformance() {
		JSContext cx = new JSContext();
		String script = """
		 class Dog { speak() { return 1; } }
		 class Cat { speak() { return 2; } }
		 
		 function runMono(d, n) {
		     let sum = 0;
		     for (let i = 0; i < n; i++) sum += d.speak();
		     return sum;
		 }
		 function runPoly(d, c, n) {
		     let sum = 0;
		     for (let i = 0; i < n; i++) {
		         let obj = (i % 2 === 0) ? d : c;
		         sum += obj.speak();
		     }
		     return sum;
		 }
		 let d = new Dog();
		 let c = new Cat();
		 // 1. 核心改进：把具体的测量抽象为一个接受循环次数 n 的函数
		 function measure(n) {
		     let t0 = java.lang.System.nanoTime();
		     let s1 = runMono(d, n);
		     let t1 = java.lang.System.nanoTime();
		     let s2 = runPoly(d, c, n);
		     let t2 = java.lang.System.nanoTime();
		     return [(t1 - t0) / n, (t2 - t1) / n, s1, s2];
		 }
		 		 // 2. 真正的 CallSite 预热：
		 // 用极小步长（比如 n = 10）调用 measure() 5 次！
		 // 这会强制让 measure 内部的 runMono、runPoly、System.nanoTime 全部在几微秒内完成首次链接与 Target 替换！
		 for (let w = 0; w < 5; w++) {
		     measure(10);
		 }
		 		 // 3. 此时 measure 内部的所有 CallSite 已经 100% 是 FastPath
		 // 正式发起 500 万次压力测试
		 let res = measure(5000000);
		 function runLoopOnly(n) {            // 没有方法调用
		   let sum = 0;
		   for (let i = 0; i < n; i++) sum += 1;
		   return sum;
		 }
		 function runPolyCtl(d, n) {          // 有 % 和三元，但始终是同一个类
		   let sum = 0;
		   for (let i = 0; i < n; i++) {
		     let obj = (i % 2 === 0) ? d : d;
		     sum += obj.speak();
		   }
		   return sum;
		 }
		 let t0 = java.lang.System.nanoTime();
		 runLoopOnly(5000000);
		 let t1 = java.lang.System.nanoTime();
		 runPolyCtl(d, 5000000);
		 let t2 = java.lang.System.nanoTime();
		 "mono: " + res[0] + " ns/op, poly: " + res[1] + " ns/op, s1=" + res[2] + ", s2=" + res[3];
		 """;
		var res = (String) cx.eval(script);
		System.out.println("PROTOTYPE IC RESULT: " + res);
		Assertions.assertTrue(res.contains("s1=5000000"));
		Assertions.assertTrue(res.contains("s2=7500000"));
	}
	@Test
	public void testClassPolyPerformance() {
		JSCompiler.ENABLE_INTEGER_MOD_SPECIALIZATION = true;
		try {
			JSContext cx = new JSContext();
			cx.eval("""
		 class Dog { speak() { return 1; } }
		 class Cat { speak() { return 2; } }
		 
		 function runMono(d, n) {
		     let sum = 0;
		     for (let i = 0; i < n; i++) sum += d.speak();
		     return sum;
		 }
		 function runPoly(d, c, n) {
		     let sum = 0;
		     for (let i = 0; i < n; i++) {
		         let obj = (i % 2 === 0) ? d : c;
		         sum += obj.speak();
		     }
		     return sum;
		 }
		 let d = new Dog();
		 let c = new Cat();
		 function runLoopOnly(n) {            // 没有方法调用
		   let sum = 0;
		   for (let i = 0; i < n; i++) sum += 1;
		   return sum;
		 }
		 function runPolyCtl(d, n) {          // 有 % 和三元，但始终是同一个类
		   let sum = 0;
		   for (let i = 0; i < n; i++) {
		     let obj = (i % 2 === 0) ? d : d;
		     sum += obj.speak();
		   }
		   return sum;
		 }
		 function bench(f, n) {
		     let t0 = java.lang.System.nanoTime();
		     let s = f(n);
		     return [(java.lang.System.nanoTime() - t0) / n, s];
		 }
		 let fs = [
		   ["loopOnly", n => runLoopOnly(n)],
		   ["mono",     n => runMono(d, n)],
		   ["polyCtl",  n => runPolyCtl(d, n)],
		   ["poly",     n => runPoly(d, c, n)],
		 ];
		 for (let r = 0; r < 20; r++) {
		     for (let k = 0; k < fs.length; k++) {
		         let [name, f] = fs[(k + r) % fs.length];   // 每轮轮换起点
		         let [ns, s] = bench(f, 2000000);
		         if (r >= 8) print(name + " " + ns);        // 前 8 轮只预热，不记录
		     }
		 }
		 """);
		} finally {
			JSCompiler.CLASS_DUMP_HOOK = null;
			JSCompiler.ENABLE_INTEGER_MOD_SPECIALIZATION = false;
		}
		// System.out.println(Runtime.version());
	}

	@Test
	public void testLargeNumberSum() {
		JSContext cx     = new JSContext();
		Object    result = cx.eval("let s=0; for(let i=0;i<4;i++) s+=2147483647; s");
		Assertions.assertEquals(8589934588L, ((Number) result).longValue());
	}

	@Test
	public void testSpecializationFallback() {
		JSCompiler.CLASS_DUMP_HOOK = (name, bytes) -> {
			try {
				Files.writeString(Path.of(name.replace('/', '_') + "_poly_disasm.txt"), JSCompiler.disassemble(bytes));
			} catch (Exception e) {
				e.printStackTrace();
			}
		};
		JSContext cx = new JSContext();
		// 中途切换成字符串
		Object result = cx.eval(
		 """
			class Box { constructor(v){ this.v = v; } get() { return this.v; } }
			let b = new Box(1);
			let sum = 0;
			for (let i = 0; i < 10; i++) {
			  if (i === 5) b.v = 'x';
			  sum += b.get();
			}
			sum
			"""
		);
		// 前5次: 0+1*5=5 (number), 第6次起变成字符串拼接
		Assertions.assertEquals("5xxxxx", String.valueOf(result));

		cx = new JSContext();
		cx.eval("""
		 class Box { constructor(v){ this.v = v; } get() { return this.v; } }
		 let sum = 0;
		 let b = new Box(1);
		 externalArr = []; // 全局数组
		 """);
		result = cx.eval("""
		 for (let i = 0; i < 10; i++) {
		     if (i === 5) { b.v = "x"; }
		     externalArr.push(i); // <-- 全局副作用！
		     sum += b.get();
		 }
		 externalArr
		 """);
		Assertions.assertEquals("[0.0, 1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0, 9.0]", String.valueOf(result));

		JSCompiler.CLASS_DUMP_HOOK = null;
	}
	@Test
	public void testIntegerOverflowBug() {
		JSContext cx = new JSContext();
		Object result = cx.eval("""
		 let a = 2000000000; // 20亿，能放进 int
		 a += 2000000000;    // 再加 20 亿
		 a
		 """);

		// JS 规范标准答案必须是 4000000000
		Assertions.assertEquals(4000000000.0, ((Number) result).doubleValue());


		result = cx.eval("""
		 let x = 2147483647 | 0;
		 x++;
		 x;
		 """);

		Assertions.assertEquals(2147483648.0, ((Number) result).doubleValue());
	}
	@Test
	public void testFunctionSpecializationBug() {
		JSContext cx = new JSContext();
		Object result = cx.eval("""
		 function addZero(x) {
		     if (x > 0) {
		         return x + 0;
		     }
		     return 0;
		 }
		 
		 addZero("12");
		 """);

		// 标准 JS 预期是字符串 "120"
		// 但你的引擎因为触发了 call2Double，把参数强转为了 1.0 和 2.0，实际算出来的是 3.0！
		Assertions.assertEquals("120", String.valueOf(result));
	}
	@Test
	public void testNegativeZeroBug() {
		JSContext cx = new JSContext();
		Object result = cx.eval("""
		 let x = 0;
		 let y = x * -1; // JS 规范中 0 * -1 必须是 -0
		 1 / y;          // 1 / -0 必须是 -Infinity
		 """);

		Assertions.assertEquals("-Infinity", String.valueOf(result));
		result = cx.eval("""
		     let x = 0 | 0;
		     x *= -1;
		     1 / x;
		 """);

		Assertions.assertEquals("-Infinity", String.valueOf(result));
	}

	@Test
	public void testInfinityMulZero() {
		JSContext cx = new JSContext();
		Object result = cx.eval("""
		 let x = Infinity;
		 let y = 0;
		 x * y;
		 """);

		Assertions.assertEquals("NaN", String.valueOf(result));
	}

	@Test
	public void testRelationalLoopPerformance() {
		JSContext cx = new JSContext();
		String script = """
		 	function runParamLimit(n) {
		 		let sum = 0;
		 		for (let i = 0; i < n; i++) {
		 			sum += (i & 1);
		 		}
		 		return sum;
		 	}
		 	function runConstLimit() {
		 		let sum = 0;
		 		for (let i = 0; i < 5000000; i++) {
		 			sum += (i & 1);
		 		}
		 		return sum;
		 	}
		 	function runIfCompareParam(n) {
		 		let cnt = 0;
		 		for (let i = 0; i < 5000000; i++) {
		 			if (i < n) cnt++;
		 		}
		 		return cnt;
		 	}
		 	// Warmup
		 	for (let w = 0; w < 5; w++) {
		 		runParamLimit(200000);
		 		runConstLimit();
		 		runIfCompareParam(200000);
		 	}
		 	let t0 = java.lang.System.nanoTime();
		 	let s1 = runConstLimit();
		 	let t1 = java.lang.System.nanoTime();
		 	let s2 = runParamLimit(5000000);
		 	let t2 = java.lang.System.nanoTime();
		 	let s3 = runIfCompareParam(5000000);
		 	let t3 = java.lang.System.nanoTime();
		 	let constNs = (t1 - t0) / 5000000.0;
		 	let paramNs = (t2 - t1) / 5000000.0;
		 	let ifParamNs = (t3 - t2) / 5000000.0;
		 	"constLimit: " + constNs + " ns/op, paramLimit: " + paramNs + " ns/op, ifParam: " + ifParamNs + " ns/op, s1=" + s1 + ", s2=" + s2 + ", s3=" + s3;
		 """;
		Object res = cx.eval(script);
		System.out.println("RELATIONAL BENCHMARK RESULT: " + res);
		Assertions.assertEquals(2500000.0, ((Number) cx.eval("s1;")).doubleValue());
		Assertions.assertEquals(2500000.0, ((Number) cx.eval("s2;")).doubleValue());
		Assertions.assertEquals(5000000.0, ((Number) cx.eval("s3;")).doubleValue());
	}

	@Test
	public void testMixedNumericEqualitySpecialization() {
		JSContext cx = new JSContext();
		String script = """
		 	function checkEq(i, d) {
		 		return [i === d, i !== d, i == d, i != d];
		 	}
		 	let res1 = checkEq(42, 42.0);
		 	let res2 = checkEq(42, 43.5);
		 	let res3 = checkEq(NaN, NaN);
		 	let res4 = checkEq(0, -0.0);
		 	[res1, res2, res3, res4];
		 """;
		cx.eval(script);
		Assertions.assertEquals(true, cx.eval("res1[0];"));
		Assertions.assertEquals(false, cx.eval("res1[1];"));
		Assertions.assertEquals(true, cx.eval("res1[2];"));
		Assertions.assertEquals(false, cx.eval("res1[3];"));

		Assertions.assertEquals(false, cx.eval("res2[0];"));
		Assertions.assertEquals(true, cx.eval("res2[1];"));
		Assertions.assertEquals(false, cx.eval("res2[2];"));
		Assertions.assertEquals(true, cx.eval("res2[3];"));

		// NaN === NaN is false in JS
		Assertions.assertEquals(false, cx.eval("res3[0];"));
		Assertions.assertEquals(true, cx.eval("res3[1];"));

		// 0 === -0 is true in JS
		Assertions.assertEquals(true, cx.eval("res4[0];"));
		Assertions.assertEquals(false, cx.eval("res4[1];"));
	}

	@Test
	public void testDenseArrayPerformance() {
		JSContext cx = new JSContext();
		String script = """
		 	function fillArray(arr, n) {
		 		for (let i = 0; i < n; i++) {
		 			arr[i] = i * 1.5;
		 		}
		 	}
		 	function sumArray(arr, n) {
		 		let sum = 0;
		 		for (let i = 0; i < n; i++) {
		 			sum += arr[i];
		 		}
		 		return sum;
		 	}
		 	let n = 20000;
		 	let arr = new Array(n);
		 	// Warmup
		 	for (let w = 0; w < 5; w++) {
		 		fillArray(arr, n);
		 		sumArray(arr, n);
		 	}
		 	let t0 = java.lang.System.nanoTime();
		 	for (let r = 0; r < 20; r++) {
		 		fillArray(arr, n);
		 	}
		 	let t1 = java.lang.System.nanoTime();
		 	let sum = 0;
		 	for (let r = 0; r < 20; r++) {
		 		sum += sumArray(arr, n);
		 	}
		 	let t2 = java.lang.System.nanoTime();
		 	let fillNs = (t1 - t0) / (20.0 * n);
		 	let sumNs = (t2 - t1) / (20.0 * n);
		 	"denseFill: " + fillNs + " ns/op, denseSum: " + sumNs + " ns/op, sum=" + sum;
		 """;
		Object res = cx.eval(script);
		System.out.println("ARRAY BENCHMARK RESULT: " + res);
		Assertions.assertTrue(((String) res).contains("denseFill:"));
		Assertions.assertTrue(((String) res).contains("denseSum:"));
	}

	@Test
	public void testMathPerformance() {
		JSContext cx = new JSContext();
		String script = """
		 	function runMath(n) {
		 		let s = 0.0;
		 		for (let i = 0; i < n; i++) {
		 			s += Math.abs(Math.floor(i * 1.5) - Math.ceil(i * 0.5));
		 		}
		 		return s;
		 	}
		 	let n = 20000;
		 	// Warmup
		 	for (let w = 0; w < 5; w++) {
		 		runMath(n);
		 	}
		 	let t0 = java.lang.System.nanoTime();
		 	let sum = 0;
		 	for (let r = 0; r < 20; r++) {
		 		sum += runMath(n);
		 	}
		 	let t1 = java.lang.System.nanoTime();
		 	let mathNs = (t1 - t0) / (20.0 * n);
		 	"mathBench: " + mathNs + " ns/op, sum=" + sum;
		 """;
		Object res = cx.eval(script);
		System.out.println("MATH BENCHMARK RESULT: " + res);
		Assertions.assertTrue(((String) res).contains("mathBench:"));
	}

	@Test
	public void testNumericArrayLiteralSpecialization() {
		JSContext cx = new JSContext();
		cx.eval("var arr = [1.5, 2.5, 3.5, 4.5];");
		JSArray arr = (JSArray) cx.get("arr");
		Assertions.assertNotNull(arr.doubleElements, "doubleElements should be non-null for numeric literal");
		Assertions.assertNull(arr.elements, "elements should be null for numeric literal");
		Assertions.assertEquals(4, arr.length());
		Assertions.assertEquals(1.5, arr.getElementDouble(0));
		Assertions.assertEquals(2.5, arr.getElementDouble(1));
		Assertions.assertEquals(3.5, arr.getElementDouble(2));
		Assertions.assertEquals(4.5, arr.getElementDouble(3));

		// Mixed literal degrades to Object[]
		cx.eval("var mixed = [1.5, 'hello', 3.5];");
		JSArray mixed = (JSArray) cx.get("mixed");
		Assertions.assertNull(mixed.doubleElements, "doubleElements should be null for mixed literal");
		Assertions.assertNotNull(mixed.elements, "elements should be non-null for mixed literal");
		Assertions.assertEquals("hello", mixed.getElement(1));
	}

	@Test
	public void testInObjectFieldCountIsPositivePowerOfTwo() {
		int count = JSObject.IN_OBJECT_FIELD_COUNT;
		// 1. 断言为正的 2 的幂
		Assertions.assertTrue(count > 0 && (count & (count - 1)) == 0,
				"IN_OBJECT_FIELD_COUNT must be a positive power of 2, actual: " + count);

		// 2. 验证位运算掩码数学恒等式：(offset & -count) == 0 当且仅当 0 <= offset < count
		for (int offset = -1000; offset <= 1000; offset++) {
			boolean expected = (offset >= 0 && offset < count);
			boolean actual = ((offset & -count) == 0);
			Assertions.assertEquals(expected, actual, "Bitwise mask mismatch for offset: " + offset);
		}
	}

	@Test
	public void testJSShapeInlinePropertyCapacityAndAccess() {
		int cap = JSShape.INLINE_PROPERTY_CAPACITY;
		Assertions.assertTrue(cap > 0 && (cap & (cap - 1)) == 0,
				"INLINE_PROPERTY_CAPACITY must be a positive power of 2, actual: " + cap);

		// 验证 JSShape 的属性类型与键读取
		JSShape s = JSShape.ROOT;
		s = s.addProperty(10, JSShape.TYPE_DOUBLE);
		s = s.addProperty(20, JSShape.TYPE_INT);
		s = s.addProperty(30, JSShape.TYPE_OBJECT);
		s = s.addProperty(40, JSShape.FLAG_ACCESSOR);
		// 溢出属性
		s = s.addProperty(50, JSShape.TYPE_INT);

		Assertions.assertEquals(10, s.getPropertyId(0));
		Assertions.assertEquals(JSShape.TYPE_DOUBLE, s.getSlotType(0));
		Assertions.assertEquals(20, s.getPropertyId(1));
		Assertions.assertEquals(JSShape.TYPE_INT, s.getSlotType(1));
		Assertions.assertEquals(30, s.getPropertyId(2));
		Assertions.assertEquals(JSShape.TYPE_OBJECT, s.getSlotType(2));
		Assertions.assertEquals(40, s.getPropertyId(3));
		Assertions.assertEquals(JSShape.FLAG_ACCESSOR, s.getSlotType(3));
		Assertions.assertEquals(50, s.getPropertyId(4));
		Assertions.assertEquals(JSShape.TYPE_INT, s.getSlotType(4));

		// 越界与负数测试
		Assertions.assertEquals(SymbolTable.NO_SYMBOL, s.getPropertyId(-1));
		Assertions.assertEquals(JSShape.TYPE_UNKNOWN, s.getSlotType(-1));
		Assertions.assertEquals(SymbolTable.NO_SYMBOL, s.getPropertyId(100));
		Assertions.assertEquals(JSShape.TYPE_UNKNOWN, s.getSlotType(100));
	}

	@Test
	public void testGradientShapeSpecialization() throws Throwable {
		StringBuilder sb = new StringBuilder();
		JSCompiler.CLASS_DUMP_HOOK = (name, bytes) -> {
			if (name.contains("MagicJSFunction")) {
				sb.append(JSCompiler.disassemble(bytes));
			}
		};
		try {
			JSContext cx = new JSContext();
			cx.eval("""
				test_data_1 = [];
				for (var i = 0; i < 2000; i++) {
					test_data_1[i] = { val: 10.5 };
				}
			""");
			String accessCode = """
				var data = test_data_1;
				var total = 0;
				for (var i = 0; i < 2000; i++) {
					var item = data[i];
					total = total + item.val;
				}
				return total;
			""";
			JSFunction magicFunc = (JSFunction) cx.eval("(function() {\n" + accessCode + "\n})");

			// 1. 验证是否直接在生成类上声明了 call0Double 原生方法 (不能走接口默认方法)
			var m = Assertions.assertDoesNotThrow(() -> magicFunc.getClass().getDeclaredMethod("call0Double", JSContext.class, Object.class),
					"Specialized double method call0Double must be generated directly on " + magicFunc.getClass());
			Assertions.assertEquals(double.class, m.getReturnType(), "call0Double return type must be primitive double");

			// 2. 验证计算结果正确性
			double res = magicFunc.call0Double(cx, null);
			Assertions.assertEquals(21000.0, res, 1e-6);

			// 3. 严格字节码断言：确保 0 装箱、原生 int 索引、原生 double 累加
			String disasm = sb.toString();
			// ① 必须生成 call0Double 方法签名
			Assertions.assertTrue(disasm.contains("call0Double(Lhope/magic/js/runtime/JSContext;Ljava/lang/Object;)D"),
					"Bytecode must declare call0Double with (JSContext, Object)D");
			// ② 循环计数器必须为原生 int (IINC 递增)
			Assertions.assertTrue(disasm.contains("IINC"), "Loop induction variable must use IINC");
			// ③ 数组访问必须走 JSArray.getElement(int) 原生快径
			Assertions.assertTrue(disasm.contains("INVOKEVIRTUAL hope/magic/js/runtime/JSArray.getElement (I)Ljava/lang/Object;"),
					"Array index access must directly invoke JSArray.getElement(int)");
			// ④ 属性访问必须走 getPropDouble 零装箱直读
			Assertions.assertTrue(disasm.contains("getPropDouble(Ljava/lang/Object;)D"),
					"Property access must use getPropDouble(Object)D invokedynamic");
			// ⑤ 累加必须为原生浮点 DADD
			Assertions.assertTrue(disasm.contains("DADD"), "Accumulator addition must use DADD");
			// ⑥ 返回必须为原生 DRETURN
			Assertions.assertTrue(disasm.contains("DRETURN"), "Method return must use DRETURN");
			// ⑦ call0Double 方法体内绝不能有 Double.valueOf 装箱
			int call0DoubleIdx = disasm.indexOf("call0Double(");
			int call0Idx = disasm.indexOf("call0(", call0DoubleIdx);
			String call0DoubleBody = (call0DoubleIdx >= 0 && call0Idx > call0DoubleIdx)
					? disasm.substring(call0DoubleIdx, call0Idx)
					: disasm;
			Assertions.assertFalse(call0DoubleBody.contains("java/lang/Double.valueOf"),
					"call0Double method body must have ZERO java/lang/Double.valueOf heap allocations");
		} finally {
			JSCompiler.CLASS_DUMP_HOOK = null;
		}
	}

	@Test
	public void testDateToNumberAndArithmetic() {
		JSContext cx = new JSContext();
		Assertions.assertEquals(750.0, ((Number) cx.eval("new Date(1000) - new Date(250);")).doubleValue(), 1e-9);
		Assertions.assertEquals(42.0, ((Number) cx.eval("var s = new Date(5000); var e = new Date(5042); e - s;")).doubleValue(), 1e-9);
		Assertions.assertEquals(1234.0, ((Number) cx.eval("+new Date(1234);")).doubleValue(), 1e-9);
		Assertions.assertEquals(1234.0, ((Number) cx.eval("Number(new Date(1234));")).doubleValue(), 1e-9);
		Assertions.assertEquals(true, cx.eval("new Date(1000) < new Date(2000) && !(new Date(2000) < new Date(1000));"));
		Assertions.assertEquals(false, cx.eval("new Date(1000) == 1000;"));
		Assertions.assertEquals(true, cx.eval("var d = new Date(1000); d == d.toString() && (typeof (d + 1) === 'string') && (d + 1 === d.toString() + '1') && ('' + d === d.toString());"));
		Assertions.assertEquals(true, cx.eval("""
		 var d = new Date(1000);
		 var symOk = (typeof d[Symbol.toPrimitive] === 'function')
		     && (d[Symbol.toPrimitive]('number') === 1000)
		     && (d[Symbol.toPrimitive]('default') === d.toString())
		     && (d[Symbol.toPrimitive]('string') === d.toString());
		 var badHint = false;
		 try { d[Symbol.toPrimitive]('bad'); } catch (e) { badHint = e.name === 'TypeError'; }
		 var hints = [];
		 var co = {};
		 co[Symbol.toPrimitive] = function(hint) { hints.push(hint); return hint === 'string' ? '7' : 7; };
		 var coOk = (co - 0 === 7) && (+co === 7) && (co < 10) && (co + 1 === 8) && (co == 7)
		     && hints.join('|') === 'number|number|number|default|default';
		 var badSym = {};
		 badSym[Symbol.toPrimitive] = 123;
		 var nonCallableThrew = false;
		 try { badSym + 1; } catch (e) { nonCallableThrew = e.name === 'TypeError'; }
		 symOk && badHint && coOk && nonCallableThrew;
		 """));
	}

	@Test
	public void testApplyAndReflectConstructArrayLike() {
		JSContext cx = new JSContext();
		String script = """
		 function Body() {
		     Body.init.apply(this, arguments);
		     this.constructor === Body && this.protoInit.apply(this, arguments);
		 }
		 Body.init = function() { this.world = null; };
		 Body.prototype.protoInit = function(def, world) {
		     this.def = def;
		     this.world = world;
		 };
		 var b = new Body({ id: 7 }, { locked: false });
		 function sum3(a, b, c) { return a + b + c; }
		 var r1 = sum3.apply(null, { length: 3, 0: 10, 1: 20, 2: 30 });
		 function Pair(x, y) { this.sum = x * 10 + y; }
		 var p1 = Reflect.construct(Pair, { length: 2, 0: 4, 1: 5 });
		 function wrap() { return Reflect.construct(Pair, arguments); }
		 var p2 = wrap(6, 7);

		 function checkAll(a, b, c) {
		     var callOk = (function(x, y, z) { return x + ':' + y + ':' + z; }).call(null, arguments[0], arguments[1], arguments[2]) === '1:3:2';
		     var bound = (function(p, x, y, z) { return p + ':' + x + ':' + y + ':' + z; }).bind(null, 99);
		     var bindOk = bound.apply(null, arguments) === '99:1:3:2';
		     var sliceOk = Array.prototype.slice.call(arguments).join(',') === '1,3,2';
		     var conc = [9].concat(arguments);
		     var concatOk = conc.length === 2 && conc[1] === arguments && !Array.isArray(conc[1]);
		     arguments[Symbol.isConcatSpreadable] = true;
		     var spreadableConcatOk = [9].concat(arguments).join(',') === '9,1,3,2';
		     var fromOk = Array.from(arguments).join(',') === '1,3,2';
		     var spreadArrOk = [0, ...arguments, 4].join(',') === '0,1,3,2,4';
		     var fn3 = function(x, y, z) { return x * 100 + y * 10 + z; };
		     var spreadCallOk = fn3(...arguments) === 132;
		     var holder = { k: 1000, add: function(x, y, z) { return this.k + x + y + z; } };
		     var spreadMemberOk = holder.add(...arguments) === 1006;
		     var [firstArg, ...restArgs] = arguments;
		     var destrOk = firstArg === 1 && restArgs.join(',') === '3,2';
		     var mathMaxOk = Math.max.apply(null, arguments) === 3 && Math.max.call(null, 4, 8, 2) === 8 && Math.max.bind(null, 50)(7, 9) === 50;
		     return callOk && bindOk && sliceOk && concatOk && spreadableConcatOk && fromOk
		         && spreadArrOk && spreadCallOk && spreadMemberOk && destrOk && mathMaxOk;
		 }
		 var edgeOk = true;
		 var recv = function() { return Array.prototype.slice.call(arguments).join(','); };
		 edgeOk = edgeOk && recv.apply(null, null) === '' && recv.apply(null, undefined) === '';
		 var errs = 0;
		 try { recv.apply(null, 123); } catch (e) { if (e.name === 'TypeError') errs++; }
		 try { recv.apply(null, 'abc'); } catch (e) { if (e.name === 'TypeError') errs++; }
		 try { Reflect.construct(Pair, null); } catch (e) { if (e.name === 'TypeError') errs++; }
		 try { Reflect.construct(Pair, undefined); } catch (e) { if (e.name === 'TypeError') errs++; }
		 try { Reflect.construct(Pair, 123); } catch (e) { if (e.name === 'TypeError') errs++; }
		 try { recv.apply(null, { length: 1e9 }); } catch (e) { if (e.name === 'RangeError') errs++; }
		 var log = [];
		 var getterRes = recv.apply(null, {
		     get length() { log.push('len'); return 2; },
		     get 0() { log.push('0'); return 'x'; },
		     get 1() { log.push('1'); return 'y'; }
		 });
		 b.world.locked === false && b.def.id === 7 && r1 === 60 && p1.sum === 45 && p2.sum === 67
		     && checkAll(1, 3, 2) && edgeOk && errs === 6 && getterRes === 'x,y' && log.join(',') === 'len,0,1';
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testBox2DRelationalObjectsNumericThisAndInvokeDouble() {
		JSContext cx = new JSContext();
		String script = """
		 var a = {}, c = {};
		 var plainObjRelOk = (a < c) === false && (a >= c) === true && (a <= c) === true && (a > c) === false;
		 var valObj1 = { valueOf: function() { return 10; } };
		 var valObj2 = { valueOf: function() { return 25; } };
		 var valOfRelOk = (valObj1 < valObj2) === true && (valObj1 >= valObj2) === false && (valObj2 > valObj1) === true && (valObj1 < 15) === true;
		 var primSymRelOk = ({ [Symbol.toPrimitive]: function() { return 'a'; } } < 'b');
		 function Vec(x, y) { this.x = x; this.y = y; }
		 Vec.prototype.len = function() { return Math.sqrt(this.x * this.x + this.y * this.y); };
		 var v1 = new Vec(3, 4);
		 var mathObj = { cross: function(p, q) { return p.x * q.y - p.y * q.x; } };
		 var v2 = new Vec(1, 5);
		 var crossPositive = false;
		 for (var i = 0; i < 20; i++) {
		     crossPositive = mathObj.cross(v1, v2) > 0;
		 }
		 plainObjRelOk && valOfRelOk && primSymRelOk && v1.len() === 5 && crossPositive;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testPolyInvokeAndRelinkCapSemantics() {
		JSContext cx = new JSContext();
		String script = """
		 function P0() {} P0.prototype.m = function(a, b) { return a + b + 1; };
		 function P1() {} P1.prototype.m = function(a, b) { return a + b + 2; };
		 function P2() {} P2.prototype.m = function(a, b) { return a + b + 3; };
		 function P3() {} P3.prototype.m = function(a, b) { return a + b + 4; };
		 function P4() {} P4.prototype.m = function(a, b) { return a + b + 5; };
		 function P5() {} P5.prototype.m = function(a, b) { return a + b + 6; };
		 var objs = [new P0(), new P1(), new P2(), new P3(), new P4(), new P5()];
		 function callSite(o, a, b) { return o.m(a, b); }
		 var sum6 = 0;
		 for (var i = 0; i < 600; i++) {
		     sum6 += callSite(objs[i % 6], 10, 20);
		 }
		 // Exceed MAX_RELINKS via repeated prototype mutations on a polymorphic/megamorphic site.
		 function relinkSite(o) { return o.m(1, 2); }
		 var rSum = 0;
		 for (var k = 0; k < 20; k++) {
		     P0.prototype.m = (function(delta) { return function(a, b) { return a + b + delta; }; })(k);
		     for (var j = 0; j < 6; j++) {
		         rSum += relinkSite(objs[j]);
		     }
		 }
		 // Also check 3-target -> prototype mutation on own callSite
		 var mutOk = true;
		 P5.prototype.m = function(a, b) { return a + b + 100; };
		 if (callSite(objs[5], 1, 2) !== 103) mutOk = false;
		 // Verify 6-target sum: 100 * (31+32+33+34+35+36) = 100 * 201 = 20100
		 // rSum: sum_{k=0..19} ((3 + k) + (5 + 6 + 7 + 8 + 9)) = sum_{k=0..19} (38 + k) = 20*38 + 190 = 950
		 sum6 === 20100 && rSum === 950 && mutOk;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testClosureCtorsAndObjectCreateDoNotCollideShapesAcrossPrototypes() {
		JSContext cx = new JSContext();
		String script = """
		 // 1. Nested closure constructors exceeding newFallback MAX_CHAIN_DEPTH (> 5 calls)
		 function runClosureCtors() {
		     function UnaryA(v, s) { this.v = v; this.s = s; }
		     UnaryA.prototype.exec = function() { return this.v + this.s; };
		     function UnaryB(v, s) { this.v = v; this.s = s; }
		     UnaryB.prototype.exec = function() { return (this.v << 1) - this.s; };
		     var a = new UnaryA(10, 3);
		     var b = new UnaryB(10, 3);
		     var xs = [a, b];
		     var sum = 0;
		     for (var i = 0; i < 40; i++) sum += xs[i & 1].exec();
		     return sum;
		 }
		 var closureOk = true;
		 for (var k = 0; k < 12; k++) {
		     if (runClosureCtors() !== 20 * (13 + 17)) closureOk = false;
		 }
		 // 2. Object.create with distinct prototypes sharing identical own-property additions
		 var pA = { calc: function() { return this.x + 10; } };
		 var pB = { calc: function() { return this.x + 200; } };
		 var oA = Object.create(pA); oA.x = 5;
		 var oB = Object.create(pB); oB.x = 5;
		 var pair = [oA, oB];
		 function invokeCalc(o) { return o.calc(); }
		 var createSum = 0;
		 for (var i = 0; i < 200; i++) createSum += invokeCalc(pair[i & 1]);
		 closureOk && createSum === 100 * (15 + 205);
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testBuiltinMathAndGlobalOverrideProtection() {
		// BuiltinProtector shares static singletons across contexts; save and restore mutated members.
		JSContext setupCx = new JSContext();
		Object origSin = setupCx.eval("Math.sin");
		Object origMax = setupCx.eval("Math.max");
		Object origAbs = setupCx.eval("Math.abs");
		Object origTan = setupCx.eval("Math.tan");
		Object origIsArray = setupCx.eval("Array.isArray");
		try {
			// 1. Override Math.sin / Math.max AFTER warming up compiled functions (including double-specialized path)
			JSContext cx1 = new JSContext();
			String script1 = """
			 function fSin(x) { return Math.sin(x); }
			 function fMax(a, b) { return Math.max(a, b); }
			 function fDoubleSpec(x) { return Math.sin(x) + 1.0; }
			 var before = [fSin(0), fMax(2, 5), fDoubleSpec(0)];
			 for (var i = 0; i < 200; i++) { fSin(0); fMax(2, 5); fDoubleSpec(0); }
			 Math.sin = function(x) { return x + 100; };
			 Math.max = function(a, b) { return a + b; };
			 var after1 = [fSin(3), fMax(2, 5), fDoubleSpec(3)];
			 function fAfter(x) { return Math.sin(x); }
			 var after2 = fAfter(7);
			 before[0] === 0 && before[1] === 5 && before[2] === 1
			  && after1[0] === 103 && after1[1] === 7 && after1[2] === 104 && after2 === 107;
			 """;
			Assertions.assertEquals(true, cx1.eval(script1));

			// 2. Object.defineProperty & delete on Math
			JSContext cx2 = new JSContext();
			String script2 = """
			 function callAbs(x) { return Math.abs(x); }
			 var a0 = callAbs(-5);
			 Object.defineProperty(Math, "abs", { value: function(x) { return -999; }, writable: true, configurable: true });
			 var a1 = callAbs(-5);
			 var threw = false;
			 try {
			   delete Math.tan;
			   Math.tan(0);
			 } catch (e) {
			   threw = true;
			 }
			 a0 === 5 && a1 === -999 && threw;
			 """;
			Assertions.assertEquals(true, cx2.eval(script2));

			// 3. Reassign global Math and Array.isArray after warmup
			JSContext cx3 = new JSContext();
			String script3 = """
			 function sq(x) { return Math.sqrt(x); }
			 function isA(x) { return Array.isArray(x); }
			 var preSq = sq(9);
			 var preIsA = isA([1, 2]);
			 Math = { sqrt: function(x) { return x * 10; } };
			 Array.isArray = function(x) { return "OVERRIDDEN"; };
			 preSq === 3 && preIsA === true && sq(4) === 40 && isA([1, 2]) === "OVERRIDDEN";
			 """;
			Assertions.assertEquals(true, cx3.eval(script3));
		} finally {
			JSContext restoreCx = new JSContext();
			JSObject math = (JSObject) restoreCx.eval("Math");
			math.put("sin", origSin);
			math.put("max", origMax);
			math.put("abs", origAbs);
			math.put("tan", origTan);
			JSObject arrCtor = (JSObject) restoreCx.eval("Array");
			arrCtor.put("isArray", origIsArray);
		}
	}

	@Test
	public void testNewGenericPolyCtorsAndSetPrototypeOf() {
		JSContext cx = new JSContext();
		String script = """
		 var ctors = [];
		 for (var i = 0; i < 10; i++) {
		   (function(tag) {
		     function C(x, y) { this.x = x; this.y = y; }
		     C.prototype.tag = function() { return tag * 100 + this.x + this.y; };
		     ctors.push(C);
		   })(i);
		 }
		 function make(Ctor, a, b) { return new Ctor(a, b); }
		 var sum = 0;
		 for (var i = 0; i < 100; i++) {
		   var idx = i % 10;
		   var obj = make(ctors[idx], 1, 2);
		   sum += obj.tag();
		 }
		 // expected: 10 cycles * sum_{tag=0..9}(tag*100 + 3) = 10 * (4500 + 30) = 45300

		 // Object.setPrototypeOf after instance creation and warmup (mono + mega)
		 function P1() { this.v = 10; }
		 P1.prototype.getV = function() { return this.v + 1; };
		 var newProto = { getV: function() { return this.v + 200; } };
		 var inst1 = new P1();
		 var inst2 = new P1();
		 function callGetV(o) { return o.getV(); }
		 var pre = 0;
		 for (var k = 0; k < 50; k++) pre += callGetV(inst1);
		 Object.setPrototypeOf(inst1, newProto);
		 var postChanged = callGetV(inst1);
		 var postUnchanged = callGetV(inst2);

		 sum === 45300 && pre === 550 && postChanged === 210 && postUnchanged === 11;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testPrototypeDeleteDefinePropertyAndAccessorConversion() {
		JSContext cx = new JSContext();
		String script = """
		 var base = { m: function() { return this.v + 1000; } };
		 var sub = Object.create(base);
		 sub.m = function() { return this.v + 1; };
		 var other1 = { v: 10, m: function() { return 1; } };
		 var other2 = { v: 10, m: function() { return 2; } };
		 var other3 = { v: 10, m: function() { return 3; } };
		 var other4 = { v: 10, m: function() { return 4; } };
		 var o = Object.create(sub);
		 o.v = 5;
		 function callM(x) { return x.m(); }
		 // Warm through mono/flatPoly into mega
		 for (var i = 0; i < 60; i++) {
		   callM(o); callM(other1); callM(other2); callM(other3); callM(other4);
		 }
		 var v1 = callM(o); // 6
		 delete sub.m;
		 var v2 = callM(o); // 1005 (falls back to base)
		 Object.defineProperty(sub, "m", {
		   value: function() { return this.v + 70; },
		   configurable: true,
		   writable: true
		 });
		 var v3 = callM(o); // 75
		 Object.defineProperty(sub, "m", {
		   get: function() { return function() { return this.v + 80; }; },
		   configurable: true
		 });
		 var v4 = callM(o); // 85
		 v1 === 6 && v2 === 1005 && v3 === 75 && v4 === 85;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testProxyInPrototypeChainAndRevocable() {
		JSContext cx = new JSContext();
		String script = """
		 var target = {
		   m: function(delta) { return this.x + delta; },
		   toString: function() { return "proxy:" + this.x; }
		 };
		 var traps = 0;
		 var proxy = new Proxy(target, {
		   get: function(t, k, r) {
		     traps++;
		     return t[k];
		   }
		 });
		 var child = Object.create(proxy);
		 child.x = 10;
		 var d1 = { x: 1, m: function(d) { return d + 100; } };
		 var d2 = { x: 2, m: function(d) { return d + 200; } };
		 var d3 = { x: 3, m: function(d) { return d + 300; } };
		 var d4 = { x: 4, m: function(d) { return d + 400; } };
		 function invokeM(o, d) { return o.m(d); }
		 function invokeToStr(o) { return o.toString(); }
		 var mSum = 0;
		 var tsOk = true;
		 for (var i = 0; i < 120; i++) {
		   invokeM(d1, 1); invokeM(d2, 1); invokeM(d3, 1); invokeM(d4, 1);
		   mSum += invokeM(child, 5);
		   if (invokeToStr(child) !== "proxy:10") tsOk = false;
		 }
		 var rev = Proxy.revocable({ m: function() { return 42; } }, {});
		 var revChild = Object.create(rev.proxy);
		 var beforeRev = revChild.m();
		 rev.revoke();
		 var threw = false;
		 try {
		   revChild.m();
		 } catch (e) {
		   threw = true;
		 }
		 mSum === 120 * 15 && traps >= 240 && tsOk && beforeRev === 42 && threw;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testMegaInvokeCacheOver32ShapesCollision() {
		JSContext cx = new JSContext();
		String script = """
		 var objs = [];
		 for (var i = 0; i < 48; i++) {
		   (function(id) {
		     function F(v) { this["p" + id] = v; }
		     F.prototype.calc = function(d) { return this["p" + id] + id * 10 + d; };
		     objs.push(new F(id));
		   })(i);
		 }
		 function runSite(o, d) { return o.calc(d); }
		 var total = 0;
		 for (var r = 0; r < 200; r++) {
		   for (var i = 0; i < 48; i++) {
		     total += runSite(objs[i], 1);
		   }
		 }
		 // per round: sum_{i=0..47}(11*i + 1) = 11 * 1128 + 48 = 12456
		 total === 200 * 12456;
		 """;
		Assertions.assertEquals(true, cx.eval(script));
	}

	@Test
	public void testConcurrentMultiThreadMegaInvoke() throws Exception {
		JSContext cx = new JSContext();
		cx.eval("""
		 var mtObjs = [];
		 var mtExpected = [];
		 for (var i = 0; i < 12; i++) {
		   (function(id) {
		     function K(v) { this["k" + id] = v; }
		     K.prototype.compute = function(x) { return id * 100 + this["k" + id] + x; };
		     mtObjs.push(new K(id * 2));
		     mtExpected.push(id * 100 + id * 2);
		   })(i);
		 }
		 function sharedMegaCall(o, x) { return o.compute(x); }
		 // Warm into mega before parallel execution and keep racing on cache misses/fills
		 for (var i = 0; i < 6; i++) sharedMegaCall(mtObjs[i], 1);
		 """);
		Object[] objs = (Object[]) ((hope.magic.js.runtime.JSArray) cx.eval("mtObjs;")).toArray();
		JSFunction fn = (JSFunction) cx.eval("sharedMegaCall;");

		int threadCount = 4;
		int opsPerThread = 10_000;
		java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(threadCount);
		java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threadCount);
		java.util.concurrent.atomic.AtomicBoolean failed = new java.util.concurrent.atomic.AtomicBoolean(false);
		for (int t = 0; t < threadCount; t++) {
			final int tid = t;
			pool.submit(() -> {
				try {
					start.await();
					for (int i = 0; i < opsPerThread; i++) {
						int idx = (i + tid * 3) % objs.length;
						int x = (i & 7);
						Number res = (Number) fn.call2(cx, null, objs[idx], (double) x);
						double expected = idx * 102.0 + x;
						if (res == null || Double.compare(res.doubleValue(), expected) != 0) {
							failed.set(true);
							break;
						}
					}
				} catch (Throwable ex) {
					ex.printStackTrace();
					failed.set(true);
				} finally {
					done.countDown();
				}
			});
		}
		start.countDown();
		Assertions.assertTrue(done.await(30, java.util.concurrent.TimeUnit.SECONDS));
		pool.shutdown();
		Assertions.assertFalse(failed.get(), "Concurrent mega invocation produced wrong result or threw");
	}

	@Test
	public void testNestedFanoutLimiterDowngradesDeepNestingOrderIndependently() {
		// Verify both parent-first and child-first link orders produce exact results with default nested fanout limit (6).
		String jsTemplate = """
		 // Shallow 4-way dispatch (Richards pattern: 4 leaf callees => fanout 4 <= 6)
		 function Leaf0(x) { this.x = x; } Leaf0.prototype.step = function(d) { return this.x + d; };
		 function Leaf1(x) { this.x = x; } Leaf1.prototype.step = function(d) { return this.x * 2 + d; };
		 function Leaf2(x) { this.x = x; } Leaf2.prototype.step = function(d) { return this.x + 10 + d; };
		 function Leaf3(x) { this.x = x; } Leaf3.prototype.step = function(d) { return this.x - d; };
		 function runShallow(arr, reps) {
		   var acc = 0;
		   for (var r = 0; r < reps; r++) {
		     for (var i = 0; i < arr.length; i++) acc += arr[i].step(1);
		   }
		   return acc;
		 }
		 var shallow = [new Leaf0(1), new Leaf1(2), new Leaf2(3), new Leaf3(4)];
		 // Nested 4x4 dispatch (DeltaBlue pattern: outer -> inner -> leaf => fanout > 6)
		 function InnerA(v) { this.v = v; }
		 InnerA.prototype.exec = function(k) { return this.v.step(k) + 1; };
		 function InnerB(v) { this.v = v; }
		 InnerB.prototype.exec = function(k) { return this.v.step(k) + 2; };
		 function InnerC(v) { this.v = v; }
		 InnerC.prototype.exec = function(k) { return this.v.step(k) + 3; };
		 function InnerD(v) { this.v = v; }
		 InnerD.prototype.exec = function(k) { return this.v.step(k) + 4; };
		 function runOuter(holders, arr, reps) {
		   var acc = 0;
		   for (var r = 0; r < reps; r++) {
		     for (var i = 0; i < holders.length; i++) {
		       holders[i].v = arr[(r + i) & 3];
		       acc += holders[i].exec(1);
		     }
		   }
		   return acc;
		 }
		 var holders = [new InnerA(shallow[0]), new InnerB(shallow[1]), new InnerC(shallow[2]), new InnerD(shallow[3])];
		 """;

		// Order 1: shallow warmed first, then outer
		JSContext cx1 = new JSContext();
		Object r1 = cx1.eval(jsTemplate + """
		 var a1 = runShallow(shallow, 10);
		 var b1 = runOuter(holders, shallow, 20);
		 a1 + "," + b1;
		 """);

		// Order 2: outer receives 2 inner types first, then inner fans out cleanly, triggering ancestor relink check
		JSContext cx2 = new JSContext();
		Object r2 = cx2.eval(jsTemplate + """
		 holders[0].exec(1); holders[1].exec(1);
		 var a2 = runShallow(shallow, 10);
		 var b2 = runOuter(holders, shallow, 20);
		 a2 + "," + b2;
		 """);

		Assertions.assertEquals(r1, r2);
		// shallow per rep = (1+1) + (4+1) + (13+1) + (4-1) = 24 => 240
		// outer per rep = sum_leaves(step(1)) + (1+2+3+4) = 24 + 10 = 34 => 680
		Assertions.assertEquals("240,680", r1);
	}

	@Test
	public void testBoundedIntLoopSquareAndDynamicIremBytecodeAndSemantics() {
		String primeScript = """
		 var sum = 0;
		 for (var i = 2; i < 1000; i++) {
		   var isPrime = 1;
		   for (var j = 2; j * j <= i; j++) {
		     if (i % j === 0) {
		       isPrime = 0;
		     }
		   }
		   if (isPrime === 1) {
		     sum += i;
		   }
		 }
		 sum;
		 """;

		byte[] bytes = hope.magic.js.compiler.JSCompiler.compileToBytes(primeScript, "prime_bytecode_check.js");
		org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(bytes).accept(cn, 0);
		boolean sawIrem = false, sawImul = false, sawDrem = false, sawDmul = false;
		int checkedMethods = 0;
		for (org.objectweb.asm.tree.MethodNode mn : cn.methods) {
			if (!"runImpl".equals(mn.name) && !"runDoubleImpl".equals(mn.name)) continue;
			checkedMethods++;
			for (org.objectweb.asm.tree.AbstractInsnNode insn : mn.instructions) {
				int op = insn.getOpcode();
				if (op == org.objectweb.asm.Opcodes.IREM) sawIrem = true;
				if (op == org.objectweb.asm.Opcodes.IMUL) sawImul = true;
				if (op == org.objectweb.asm.Opcodes.DREM) sawDrem = true;
				if (op == org.objectweb.asm.Opcodes.DMUL) sawDmul = true;
			}
		}
		Assertions.assertTrue(checkedMethods > 0, "Expected runImpl/runDoubleImpl methods");
		Assertions.assertTrue(sawIrem, "Expected IREM for dynamic i % j === 0");
		Assertions.assertTrue(sawImul, "Expected IMUL for bounded j * j <= i");
		Assertions.assertFalse(sawDrem, "Unexpected DREM in prime loop");
		Assertions.assertFalse(sawDmul, "Unexpected DMUL in prime loop");

		JSContext cx = new JSContext();
		Assertions.assertEquals(76127.0, ((Number) cx.eval(primeScript)).doubleValue());

		// Edge semantics for dynamic int % int ==/===/!=/!== 0 (including divisor 0 -> NaN, negative values, MIN_VALUE % -1)
		String edgeCases = """
		 function checkEdges(a, b) {
		   var x = a | 0;
		   var y = b | 0;
		   var r1 = (x % y === 0);
		   var r2 = (0 === (x % y));
		   var r3 = (x % y == 0);
		   var r4 = (x % y !== 0);
		   var r5 = (x % y != 0);
		   return [r1, r2, r3, r4, r5].join(",");
		 }
		 [
		   checkEdges(12, 4),
		   checkEdges(12, 5),
		   checkEdges(5, 0),
		   checkEdges(0, 0),
		   checkEdges(-12, 4),
		   checkEdges(-12, -5),
		   checkEdges(-2147483648, -1)
		 ].join("|");
		 """;
		Assertions.assertEquals(
		 "true,true,true,false,false|"
		 + "false,false,false,true,true|"
		 + "false,false,false,true,true|"
		 + "false,false,false,true,true|"
		 + "true,true,true,false,false|"
		 + "false,false,false,true,true|"
		 + "true,true,true,false,false",
		 cx.eval(edgeCases)
		);
	}

	@Test
	public void testBoundedIntLoopOverflowAndClosureGuardEdgeCases() {
		// 1. j <= intVar must NOT use int32 IINC (otherwise lim = 2147483647 wraps to Integer.MIN_VALUE)
		String lteIntParamSrc = """
		 var lim = (Date.now() & 0) | 0x7fffffff;
		 var last = -1;
		 for (var j = 0; j <= lim; j++) {
		   last = j;
		   break;
		 }
		 last;
		 """;
		byte[] lteBytes = hope.magic.js.compiler.JSCompiler.compileToBytes(lteIntParamSrc, "lte_int_guard.js");
		org.objectweb.asm.tree.ClassNode lteCn = new org.objectweb.asm.tree.ClassNode();
		new org.objectweb.asm.ClassReader(lteBytes).accept(lteCn, 0);
		boolean sawIincOnLte = false;
		int lteChecked = 0;
		for (org.objectweb.asm.tree.MethodNode mn : lteCn.methods) {
			if (!"runImpl".equals(mn.name) && !"runDoubleImpl".equals(mn.name)) continue;
			lteChecked++;
			for (org.objectweb.asm.tree.AbstractInsnNode insn : mn.instructions) {
				if (insn.getOpcode() == org.objectweb.asm.Opcodes.IINC) sawIincOnLte = true;
			}
		}
		Assertions.assertTrue(lteChecked > 0, "Expected runImpl/runDoubleImpl methods");
		Assertions.assertFalse(sawIincOnLte, "j <= arbitraryIntVar must not infer j as int32 IINC");

		JSContext cx = new JSContext();
		// 2. fakeArr.length = 5e9 (> 2^31-1): j * j <= fakeArr.length crosses j = 46341; must NOT overflow IMUL
		Assertions.assertEquals(70711.0, ((Number) cx.eval("""
		 function squareLengthBound() {
		   var fakeArr = { length: 5000000000 };
		   var j;
		   for (j = 2; j * j <= fakeArr.length; j++) {}
		   return j;
		 }
		 squareLengthBound();
		 """)).doubleValue());

		// 3. Re-declared var i = 5e9 after a bounded loop must disqualify i from bounding j as int32 square
		Assertions.assertEquals(70711.0, ((Number) cx.eval("""
		 function redeclaredUpperBound() {
		   for (var i = 0; i < 5; i++) {}
		   var i = 5000000000;
		   for (var j = 2; j * j <= i; j++) {}
		   return j;
		 }
		 redeclaredUpperBound();
		 """)).doubleValue());

		// 4. Closure mutating loop bound i to fractional/large double must prevent unsound int32 specialization of i or j
		Assertions.assertEquals(4.0, ((Number) cx.eval("""
		 function closureMutatedBound() {
		   var total = 0;
		   var done = false;
		   for (var i = 0; i < 3; i++) {
		     var mutate = function() { i = 1.5; };
		     if (!done) {
		       done = true;
		       mutate();
		     }
		     for (var j = 0; j < i; j++) {
		       total += j;
		     }
		   }
		   return total;
		 }
		 closureMutatedBound();
		 """)).doubleValue());
	}
}



