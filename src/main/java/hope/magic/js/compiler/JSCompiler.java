package hope.magic.js.compiler;

import hope.magic.js.ast.*;
import hope.magic.js.ast.Node.*;
import hope.magic.js.module.ModuleTransformer;
import hope.magic.js.parser.*;
import hope.magic.js.runtime.*;
import hope.magic.js.runtime.SymbolTable;
import hope.magic.runtime.Magic;
import org.objectweb.asm.*;
import org.objectweb.asm.util.TraceClassVisitor;

import java.io.*;
import java.lang.invoke.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.*;

public class JSCompiler {
	private static final AtomicInteger SCRIPT_ID   = new AtomicInteger(0);
	// 语义化控制常量
	public static final  long          MASK_UINT32 = JSOps.UINT32_MASK; // 0xFFFFFFFFL (用于无符号位移 >>> 0 等)

	public static final String
	 IN_JSLinker    = Type.getInternalName(JSLinker.class),
	 IN_JSContext   = Type.getInternalName(JSContext.class),
	 IN_JSOps       = Type.getInternalName(JSOps.class),
	 IN_JSScript    = Type.getInternalName(JSScript.class),
	 IN_JSUndefined = Type.getInternalName(JSUndefined.class),
	 IN_JSObject         = Type.getInternalName(JSObject.class),
	 IN_JSCallableObject = Type.getInternalName(JSCallableObject.class),
	 IN_JSArray          = Type.getInternalName(JSArray.class),
	 IN_JSIndexOps       = Type.getInternalName(JSIndexOps.class),
	 IN_JSShape          = Type.getInternalName(JSShape.class),
	 IN_ScriptConstState = "hope/magic/js/runtime/JSContext$ScriptConstState";

	private static final MethodType
	 BSM_TYPE_PROP          = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, String.class),
	 BSM_TYPE_PROP_BOOL     = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, String.class, int.class),
	 BSM_TYPE_TWO_PROPS     = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, String.class, String.class),
	 BSM_TYPE_TWO_PROPS_INT = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, String.class, String.class, int.class),
	 BSM_TYPE_PROP_INT_INT  = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class, String.class, int.class, int.class),
	 BSM_TYPE_BASE          = MethodType.methodType(CallSite.class, MethodHandles.Lookup.class, String.class, MethodType.class);

	private static final Handle
	 BSM_GET_PROP        = createBSM("bootstrapGetProp"),
	 BSM_GET_PROP_INT    = createBSM("bootstrapGetPropInt"),
	 BSM_GET_PROP_DOUBLE = createBSM("bootstrapGetPropDouble"),
	 BSM_GET_PROP_LONG   = createBSM("bootstrapGetPropLong"),
	// --
	BSM_SET_PROP         = createBSM("bootstrapSetProp"),
	 BSM_SET_PROP_DOUBLE = createBSM("bootstrapSetPropDouble"),
	 BSM_INVOKE          = createBSM("bootstrapInvoke"),
	 BSM_INVOKE_DOUBLE   = createBSM("bootstrapInvokeDouble"),
	 BSM_NEW             = createBSM("bootstrapNew", BSM_TYPE_BASE),
	 BSM_BINARY_OP       = createBSM("bootstrapBinaryOp"),
	 BSM_SET_INDEX       = createBSM("bootstrapSetIndex", BSM_TYPE_BASE),
	 BSM_PROP_EQ         = createBSM("bootstrapPropEq", BSM_TYPE_PROP_BOOL),
	 BSM_PROP_EQ_DOUBLE  = createBSM("bootstrapPropEqDouble", BSM_TYPE_PROP_BOOL),
	 BSM_COPY_PROP       = createBSM("bootstrapCopyProp", BSM_TYPE_TWO_PROPS),
	 BSM_CMP_PROPS       = createBSM("bootstrapCmpProps", BSM_TYPE_TWO_PROPS_INT),
	 BSM_CMP_PROP_VALUE  = createBSM("bootstrapCmpPropValue", BSM_TYPE_PROP_INT_INT),
	 BSM_EQ_PROPS        = createBSM("bootstrapEqProps", BSM_TYPE_TWO_PROPS_INT),
	 BSM_GET_INDEX_PROP      = createBSM("bootstrapGetIndexProp"),
	 BSM_SET_INDEX_FROM_PROP = createBSM("bootstrapSetIndexFromProp"),
	 BSM_GET_SCOPE_OR_GLOBAL = createBSM("bootstrapGetScopeOrGlobal", BSM_TYPE_PROP_BOOL),
	 BSM_MATH_CALL           = createBSM("bootstrapMathCall", BSM_TYPE_BASE),
	 BSM_MATH_CALL_DOUBLE    = createBSM("bootstrapMathCallDouble", BSM_TYPE_BASE);

	public static volatile boolean                    ENABLE_LOOP_INVARIANT_HOISTING    = true;
	public static volatile boolean                    ENABLE_INTEGER_MOD_SPECIALIZATION = false;
	public static volatile boolean                    ENABLE_CONST_FAST_VARIANTS        = !Boolean.getBoolean("magic.js.disable.const.fast");
	public static volatile boolean                    ENABLE_NUMERIC_SPECIALIZATION     = !Boolean.getBoolean("magic.js.disable.numeric.spec");
	/** P12: 全常量 double 数组字面量模板（写时复制）的站点 id 生成器。 */
	private static final java.util.concurrent.atomic.AtomicInteger LITERAL_TEMPLATE_SITE_ID = new java.util.concurrent.atomic.AtomicInteger(1);
	public static volatile boolean                    SLOPPY_GLOBAL_THIS                = Boolean.getBoolean("magic.js.sloppy.global.this");
	public static volatile BiConsumer<String, byte[]> CLASS_DUMP_HOOK                   = null;

	public static String disassemble(byte[] classBytes) {
		var         cr  = new ClassReader(classBytes);
		var         sw  = new StringWriter();
		PrintWriter pw  = new PrintWriter(sw);
		var         tcv = new TraceClassVisitor(pw);
		cr.accept(tcv, 0);
		return sw.toString();
	}

	public static final ThreadLocal<String>           CURRENT_SOURCE_FILE     = new ThreadLocal<>();
	public static final ConcurrentHashMap<String, String> FUNCTION_NAMES      = new ConcurrentHashMap<>();

	public static JSScript compile(String code) throws Exception {
		return compile(code, "eval.js");
	}

	public static JSScript compile(String code, String sourceFile) throws Exception {
		JSLexer      lexer   = new JSLexer(code);
		JSParser     parser  = new JSParser(lexer.tokenize());
		Node.Program program = parser.parse();
		return compile(program, sourceFile);
	}

	public static class ScriptClassLoader extends ClassLoader {
		private final Map<String, Class<?>> definedClasses = new ConcurrentHashMap<>();

		public ScriptClassLoader(ClassLoader parent) {
			super(parent);
		}
		public Class<?> defineScriptClass(String name, byte[] bytes) {
			try {
				Class<?> clazz = Magic.defineClass(this, bytes);
				if (name != null) {
					definedClasses.put(name.replace('/', '.'), clazz);
				}
				return clazz;
			} catch (VerifyError | ClassFormatError err) {
				throw new JSBytecodeVerificationException(name, err);
			}
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			Class<?> c = definedClasses.get(name);
			if (c != null) return c;
			return super.findClass(name);
		}
	}

	private record ScriptConstCompileCtx(String scriptClassName, ConstantFolder.ScriptGlobalConstInfo info, Set<String> usedConstNames) {}

	private static final ThreadLocal<ClassLoader>           CURRENT_LOADER          = new ThreadLocal<>();
	private static final ThreadLocal<Map<Node, String>>     CURRENT_FUNC_CACHE      = new ThreadLocal<>();
	private static final ThreadLocal<Set<String>>           CURRENT_NUMERIC_METHODS = new ThreadLocal<>();
	private static final ThreadLocal<Set<String>>           CURRENT_OUTER_NAMES     = new ThreadLocal<>();
	private static final ThreadLocal<Set<String>>           CURRENT_CONST_VARS      = new ThreadLocal<>();
	private static final ThreadLocal<Set<String>>           CURRENT_IMMUTABLE_FN_NAMES = new ThreadLocal<>();
	private static final ThreadLocal<Boolean>               CURRENT_STRICT_MODE     = new ThreadLocal<>();
	private static final ThreadLocal<ScriptConstCompileCtx> CURRENT_SCRIPT_CONSTS   = new ThreadLocal<>();

	public static byte[] compileToBytes(String code) {
		return compileToBytes(code, "eval.js");
	}

	public static byte[] compileToBytes(String code, String sourceFile) {
		ClassLoader parent = Thread.currentThread().getContextClassLoader();
		if (parent == null) parent = JSCompiler.class.getClassLoader();
		ScriptClassLoader scriptLoader = new ScriptClassLoader(parent);

		ClassLoader prevLoader = CURRENT_LOADER.get();
		String prevFile = CURRENT_SOURCE_FILE.get();
		CURRENT_LOADER.set(scriptLoader);
		CURRENT_SOURCE_FILE.set(sourceFile != null && !sourceFile.isEmpty() ? sourceFile : "eval.js");
		try {
			JSLexer      lexer         = new JSLexer(code);
			JSParser     parser        = new JSParser(lexer.tokenize());
			Node.Program program       = parser.parse();
			Node.Program modProg       = ModuleTransformer.transform(program);
			Node.Program foldedProgram = ConstantFolder.fold(modProg);
			String       className     = "hope/magic/gen/MagicJSScript_" + SCRIPT_ID.incrementAndGet();
			return generateScriptBytecode(className, foldedProgram);
		} finally {
			if (prevLoader != null) {
				CURRENT_LOADER.set(prevLoader);
			} else {
				CURRENT_LOADER.remove();
			}
			if (prevFile != null) {
				CURRENT_SOURCE_FILE.set(prevFile);
			} else {
				CURRENT_SOURCE_FILE.remove();
			}
		}
	}

	public static JSScript compileDirectEval(Node.Program program, String sourceFile,
	                                         boolean callerStrict,
	                                         Set<String> callerImmutableFnNames,
	                                         Set<String> callerConstVars) throws Exception {
		Boolean     prevStrict = CURRENT_STRICT_MODE.get();
		Set<String> prevImm    = CURRENT_IMMUTABLE_FN_NAMES.get();
		Set<String> prevConst  = CURRENT_CONST_VARS.get();
		CURRENT_STRICT_MODE.set(callerStrict);
		CURRENT_IMMUTABLE_FN_NAMES.set(callerImmutableFnNames != null ? new HashSet<>(callerImmutableFnNames) : Collections.emptySet());
		CURRENT_CONST_VARS.set(callerConstVars != null ? new HashSet<>(callerConstVars) : Collections.emptySet());
		try {
			return compile(program, sourceFile);
		} finally {
			if (prevStrict != null) CURRENT_STRICT_MODE.set(prevStrict); else CURRENT_STRICT_MODE.remove();
			if (prevImm != null) CURRENT_IMMUTABLE_FN_NAMES.set(prevImm); else CURRENT_IMMUTABLE_FN_NAMES.remove();
			if (prevConst != null) CURRENT_CONST_VARS.set(prevConst); else CURRENT_CONST_VARS.remove();
		}
	}

	private static boolean hasUseStrictDirective(List<Node> statements) {
		if (statements == null) return false;
		for (Node stmt : statements) {
			if (stmt instanceof Node.ExprStmt es && es.expr instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
				if ("use strict".equals(s)) return true;
			} else {
				break;
			}
		}
		return false;
	}

	public static JSScript compile(Node.Program program) throws Exception {
		return compile(program, "eval.js");
	}

	public static JSScript compile(Node.Program program, String sourceFile) throws Exception {
		ClassLoader parent = Thread.currentThread().getContextClassLoader();
		if (parent == null) parent = JSCompiler.class.getClassLoader();
		ScriptClassLoader scriptLoader = new ScriptClassLoader(parent);

		ClassLoader prevLoader = CURRENT_LOADER.get();
		String prevFile = CURRENT_SOURCE_FILE.get();
		CURRENT_LOADER.set(scriptLoader);
		CURRENT_SOURCE_FILE.set(sourceFile != null && !sourceFile.isEmpty() ? sourceFile : "eval.js");
		try {
			Node.Program modProg       = ModuleTransformer.transform(program);
			Node.Program foldedProgram = ConstantFolder.fold(modProg);
			String       className     = "hope/magic/gen/MagicJSScript_" + SCRIPT_ID.incrementAndGet();
			byte[]       classBytes    = generateScriptBytecode(className, foldedProgram);
			Class<?>     loadedClass   = scriptLoader.defineScriptClass(className, classBytes);
			return (JSScript) Magic.unsafe.allocateInstance(loadedClass); // 不需要<init>()V
		} finally {
			if (prevLoader != null) {
				CURRENT_LOADER.set(prevLoader);
			} else {
				CURRENT_LOADER.remove();
			}
			if (prevFile != null) {
				CURRENT_SOURCE_FILE.set(prevFile);
			} else {
				CURRENT_SOURCE_FILE.remove();
			}
		}
	}

	public static JSFunction compileModule(String code, String filename) throws Exception {
		ClassLoader parent = Thread.currentThread().getContextClassLoader();
		if (parent == null) parent = JSCompiler.class.getClassLoader();
		ScriptClassLoader scriptLoader = new ScriptClassLoader(parent);

		ClassLoader prevLoader = CURRENT_LOADER.get();
		String prevFile = CURRENT_SOURCE_FILE.get();
		CURRENT_LOADER.set(scriptLoader);
		CURRENT_SOURCE_FILE.set(filename != null && !filename.isEmpty() ? filename : "module.js");
		try {
			JSLexer        lexer         = new JSLexer(code);
			JSParser       parser        = new JSParser(lexer.tokenize());
			Node.Program   program       = parser.parse();
			Node.Program   modProg       = ModuleTransformer.transform(program);
			Node.Program   foldedProgram = lowerBlockScopes(ConstantFolder.fold(modProg));
			Node.BlockStmt body          = new Node.BlockStmt(foldedProgram.body, foldedProgram.line, foldedProgram.column);
			List<String>   params        = List.of("exports", "require", "module", "__filename", "__dirname");
			String         funcClass     = generateFunctionClass(null, params, body, false);
			Class<?>       clazz         = scriptLoader.loadClass(funcClass.replace('/', '.'));
			return (JSFunction) clazz.getDeclaredConstructor().newInstance();
		} finally {
			if (prevLoader != null) {
				CURRENT_LOADER.set(prevLoader);
			} else {
				CURRENT_LOADER.remove();
			}
			if (prevFile != null) {
				CURRENT_SOURCE_FILE.set(prevFile);
			} else {
				CURRENT_SOURCE_FILE.remove();
			}
		}
	}

	private static class FastClassWriter extends ClassWriter {
		public FastClassWriter(int flags) {
			super(flags);
		}

		@Override
		protected String getCommonSuperClass(String type1, String type2) {
			if (type1.equals(type2)) return type1;
			// JS 运行时代币绝大多数直接汇聚于 java/lang/Object
			return "java/lang/Object";
		}
	}

	private static byte[] generateScriptBytecode(String className, Node.Program program) {
		program = lowerBlockScopes(program);
		boolean isCacheOwner = (CURRENT_FUNC_CACHE.get() == null);
		if (isCacheOwner) {
			CURRENT_FUNC_CACHE.set(new IdentityHashMap<>());
		}
		boolean isNumericOwner = (CURRENT_NUMERIC_METHODS.get() == null);
		if (isNumericOwner) {
			CURRENT_NUMERIC_METHODS.set(ENABLE_NUMERIC_SPECIALIZATION ? analyzeNumericMethods(program) : Collections.emptySet());
		}
		Boolean     prevStrictMode = CURRENT_STRICT_MODE.get();
		boolean     nextStrictMode = Boolean.TRUE.equals(prevStrictMode) || hasUseStrictDirective(program.body);
		CURRENT_STRICT_MODE.set(nextStrictMode);
		Set<String> prevConstVars = CURRENT_CONST_VARS.get();
		Set<String> scriptConstVars = new HashSet<>();
		if (prevConstVars != null) scriptConstVars.addAll(prevConstVars);
		scriptConstVars.addAll(collectDirectConstVars(program));
		CURRENT_CONST_VARS.set(scriptConstVars);
		Set<String> prevImmutableFnNames = CURRENT_IMMUTABLE_FN_NAMES.get();
		Set<String> scriptImmutableFnNames = new HashSet<>();
		if (prevImmutableFnNames != null) scriptImmutableFnNames.addAll(prevImmutableFnNames);
		CURRENT_IMMUTABLE_FN_NAMES.set(scriptImmutableFnNames);
		ScriptConstCompileCtx prevScriptConsts = CURRENT_SCRIPT_CONSTS.get();
		ConstantFolder.ScriptGlobalConstInfo globalConstInfo = ConstantFolder.analyzeScriptGlobalConstants(program);
		ScriptConstCompileCtx activeScriptConsts = (ENABLE_CONST_FAST_VARIANTS && !globalConstInfo.values().isEmpty())
		 ? new ScriptConstCompileCtx(className, globalConstInfo, new LinkedHashSet<>())
		 : null;
		if (activeScriptConsts != null) {
			CURRENT_SCRIPT_CONSTS.set(activeScriptConsts);
		} else {
			CURRENT_SCRIPT_CONSTS.remove();
		}
		try {
			ClassWriter cw = new FastClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
			String sourceFile = CURRENT_SOURCE_FILE.get();
			if (sourceFile == null || sourceFile.isEmpty()) sourceFile = "eval.js";
			cw.visitSource(sourceFile, null);
			cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, className, null, IN_JSScript, null);
			if (activeScriptConsts != null) {
				cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "__CONST_STATE__", "L" + IN_ScriptConstState + ";", null, null).visitEnd();
			}

			// 默认构造函数 <init>()
			// MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
			// mv.visitCode();
			// mv.visitVarInsn(Opcodes.ALOAD, 0);
			// mv.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_JSScript, "<init>", "()V", false);
			// mv.visitInsn(Opcodes.RETURN);
			// mv.visitMaxs(1, 1);
			// mv.visitEnd();

			// 顶层函数提升收集
			List<Node.FunctionDecl> topFuncDecls = new ArrayList<>();
			collectFunctionDecls(program, topFuncDecls);

			// 顶层class收集
			// List<Node.ClassDecl> topClassDecls = new ArrayList<>();
			// collectClassDecls(program, topClassDecls);

			boolean needConstructInitGlobals = !topFuncDecls.isEmpty();

			if (needConstructInitGlobals) {

				// public void __initGlobals__(JSContext cx)
				MethodVisitor initGmv = cw.visitMethod(
				 Opcodes.ACC_PRIVATE,
				 "__initGlobals__",
				 "(L" + IN_JSContext + ";)V",
				 null, null
				);
				initGmv.visitCode();
				for (Node.FunctionDecl fd : topFuncDecls) {
					String funcClass = generateFunctionClass(fd.name, fd.params, fd.body, fd.isAsync);
					int    slot      = JSContext.getGlobalSlot(fd.name);
					initGmv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					pushInt(initGmv, slot);
					instantiateFunction(initGmv, funcClass);
					initGmv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
				}
			/* for (Node.ClassDecl cd : topClassDecls) {
				String classClass = generateClassClass(cd.name, cd.superClass, cd.body);
				int    slot      = JSContext.getGlobalSlot(cd.name);
				initGmv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				pushInt(initGmv, slot);
				instantiateClass(initGmv, classClass);
				initGmv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
			} */
				initGmv.visitInsn(Opcodes.RETURN);
				initGmv.visitMaxs(0, 0);
				initGmv.visitEnd();
			}

			// public Object runImpl(JSContext cx)
			generateRunMethod(cw, className, program, "runImpl", "(L" + IN_JSContext + ";)Ljava/lang/Object;", VarType.OBJECT, needConstructInitGlobals);
			// public double runDoubleImpl(JSContext cx)
			if (ENABLE_NUMERIC_SPECIALIZATION) {
				generateRunMethod(cw, className, program, "runDoubleImpl", "(L" + IN_JSContext + ";)D", VarType.DOUBLE, needConstructInitGlobals);
			}

			if (activeScriptConsts != null) {
				MethodVisitor clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
				clinit.visitCode();
				clinit.visitTypeInsn(Opcodes.NEW, IN_ScriptConstState);
				clinit.visitInsn(Opcodes.DUP);
				pushInt(clinit, activeScriptConsts.usedConstNames().size());
				clinit.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT);
				int idx = 0;
				for (String cname : activeScriptConsts.usedConstNames()) {
					clinit.visitInsn(Opcodes.DUP);
					pushInt(clinit, idx++);
					pushInt(clinit, JSContext.getGlobalSlot(cname));
					clinit.visitInsn(Opcodes.IASTORE);
				}
				clinit.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_ScriptConstState, "<init>", "([I)V", false);
				clinit.visitFieldInsn(Opcodes.PUTSTATIC, className, "__CONST_STATE__", "L" + IN_ScriptConstState + ";");
				clinit.visitInsn(Opcodes.RETURN);
				clinit.visitMaxs(0, 0);
				clinit.visitEnd();
			}
			// public int runInt(JSContext cx)
			// generateRunMethod(cw, className, program, "runInt", "(L" + IN_JSContext + ";)I", VarType.INT, needConstructInitGlobals);
			// public long runLong(JSContext cx)
			// generateRunMethod(cw, className, program, "runLong", "(L" + IN_JSContext + ";)J", VarType.LONG, needConstructInitGlobals);

			cw.visitEnd();
			byte[] classBytes = cw.toByteArray();
			if (CLASS_DUMP_HOOK != null) {
				CLASS_DUMP_HOOK.accept(className, classBytes);
			}
			return classBytes;
		} finally {
			if (isCacheOwner) {
				CURRENT_FUNC_CACHE.remove();
			}
			if (isNumericOwner) {
				CURRENT_NUMERIC_METHODS.remove();
			}
			if (prevStrictMode != null) {
				CURRENT_STRICT_MODE.set(prevStrictMode);
			} else {
				CURRENT_STRICT_MODE.remove();
			}
			if (prevImmutableFnNames != null) {
				CURRENT_IMMUTABLE_FN_NAMES.set(prevImmutableFnNames);
			} else {
				CURRENT_IMMUTABLE_FN_NAMES.remove();
			}
			if (prevConstVars != null) {
				CURRENT_CONST_VARS.set(prevConstVars);
			} else {
				CURRENT_CONST_VARS.remove();
			}
			if (prevScriptConsts != null) {
				CURRENT_SCRIPT_CONSTS.set(prevScriptConsts);
			} else {
				CURRENT_SCRIPT_CONSTS.remove();
			}
		}
	}

	private static void generateRunMethod(ClassWriter cw, String className, Node.Program program,
	                                      String methodName, String desc, VarType returnType,
	                                      boolean needConstructInitGlobals) {
		MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, methodName, desc, null, new String[]{"java/lang/Throwable"});
		mv.visitCode();

		Label deoptTryStart     = new Label();
		Label deoptTryEnd       = new Label();
		Label deoptCatchHandler = new Label();
		if (returnType == VarType.DOUBLE) {
			mv.visitTryCatchBlock(deoptTryStart, deoptTryEnd, deoptCatchHandler, "hope/magic/js/runtime/DeoptimizeException");
		}

		CompileContext ctx = createCompileContext(mv, className, program, null, returnType == VarType.DOUBLE);

		if (needConstructInitGlobals) {
			// this.__initGlobals__(cx)
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, className, "__initGlobals__", "(L" + IN_JSContext + ";)V", false);
		}
		ScriptConstCompileCtx scc = CURRENT_SCRIPT_CONSTS.get();
		if (scc != null) {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitFieldInsn(Opcodes.GETSTATIC, className, "__CONST_STATE__", "L" + IN_ScriptConstState + ";");
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "onScriptBegin", "(L" + IN_ScriptConstState + ";)V", false);
		}

		if (returnType == VarType.DOUBLE) {
			mv.visitLabel(deoptTryStart);
		}

		hoistVariables(program, ctx);

		// 遍历顶层语句
		boolean hasReturned = false;
		for (int i = 0; i < program.body.size(); i++) {
			Node    stmt   = program.body.get(i);
			boolean isLast = (i == program.body.size() - 1);
			if (isLast && (stmt instanceof Node.ExprStmt exprStmt)) {
				mv.visitVarInsn(Opcodes.ALOAD, 1);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "drainMicrotasks", "()V", false);

				boolean canFlushFirst = ctx.uncapturedTopLevelVars.isEmpty() || isSideEffectFreeForFlush(exprStmt.expr);
				if (canFlushFirst) {
					flushUncapturedTopLevelVars(mv, ctx);
					switch (returnType) {
						case DOUBLE -> {
							compileNodeAsDouble(exprStmt.expr, ctx);
							mv.visitInsn(Opcodes.DRETURN);
						}
						case INT -> {
							compileNodeAsInt(exprStmt.expr, ctx);
							mv.visitInsn(Opcodes.IRETURN);
						}
						case LONG -> {
							compileNodeAsLong(exprStmt.expr, ctx);
							mv.visitInsn(Opcodes.LRETURN);
						}
						default -> {
							compileNode(exprStmt.expr, ctx, true);
							mv.visitInsn(Opcodes.ARETURN);
						}
					}
				} else {
					switch (returnType) {
						case DOUBLE -> {
							compileNodeAsDouble(exprStmt.expr, ctx);
							int retSlot = ctx.nextLocalSlot;
							ctx.nextLocalSlot += 2;
							mv.visitVarInsn(Opcodes.DSTORE, retSlot);
							flushUncapturedTopLevelVars(mv, ctx);
							mv.visitVarInsn(Opcodes.DLOAD, retSlot);
							mv.visitInsn(Opcodes.DRETURN);
						}
						case INT -> {
							compileNodeAsInt(exprStmt.expr, ctx);
							int retSlot = ctx.nextLocalSlot++;
							mv.visitVarInsn(Opcodes.ISTORE, retSlot);
							flushUncapturedTopLevelVars(mv, ctx);
							mv.visitVarInsn(Opcodes.ILOAD, retSlot);
							mv.visitInsn(Opcodes.IRETURN);
						}
						case LONG -> {
							compileNodeAsLong(exprStmt.expr, ctx);
							int retSlot = ctx.nextLocalSlot;
							ctx.nextLocalSlot += 2;
							mv.visitVarInsn(Opcodes.LSTORE, retSlot);
							flushUncapturedTopLevelVars(mv, ctx);
							mv.visitVarInsn(Opcodes.LLOAD, retSlot);
							mv.visitInsn(Opcodes.LRETURN);
						}
						default -> {
							compileNode(exprStmt.expr, ctx, true);
							int retSlot = ctx.nextLocalSlot++;
							mv.visitVarInsn(Opcodes.ASTORE, retSlot);
							flushUncapturedTopLevelVars(mv, ctx);
							mv.visitVarInsn(Opcodes.ALOAD, retSlot);
							mv.visitInsn(Opcodes.ARETURN);
						}
					}
				}
				hasReturned = true;
			} else {
				compileNode(stmt, ctx, false);
				if (scc != null && i == scc.info().lastInitStmtIndex()) {
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					mv.visitFieldInsn(Opcodes.GETSTATIC, className, "__CONST_STATE__", "L" + IN_ScriptConstState + ";");
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "armScriptConstants", "(L" + IN_ScriptConstState + ";)V", false);
				}
			}
		}

		if (!hasReturned) {
			mv.visitVarInsn(Opcodes.ALOAD, 1);
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "drainMicrotasks", "()V", false);
			flushUncapturedTopLevelVars(mv, ctx);
			switch (returnType) {
				case DOUBLE -> {
					mv.visitInsn(Opcodes.DCONST_0); // 0.0
					mv.visitInsn(Opcodes.DRETURN);
				}
				case INT -> {
					mv.visitInsn(Opcodes.ICONST_0);
					mv.visitInsn(Opcodes.IRETURN);
				}
				case LONG -> {
					mv.visitInsn(Opcodes.LCONST_0);
					mv.visitInsn(Opcodes.LRETURN);
				}
				default -> {
					visitUndefined(mv);
					mv.visitInsn(Opcodes.ARETURN);
				}
			}
		}

		if (returnType == VarType.DOUBLE) {
			mv.visitLabel(deoptTryEnd);
			mv.visitLabel(deoptCatchHandler);
			mv.visitInsn(Opcodes.POP); // 弹出捕获的 DeoptimizeException
			// 立即放弃当前特化代码，平滑切换到通用 run(cx)
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, className, "run", "(L" + IN_JSContext + ";)Ljava/lang/Object;", false);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
			mv.visitInsn(Opcodes.DRETURN);
		}

		mv.visitMaxs(0, 0);
		mv.visitEnd();
	}

	enum VarType {
		OBJECT,
		DOUBLE,
		LONG,
		INT;

		boolean isPrimitive() { return this != OBJECT; }
	}

	record LocalVar(int slot, VarType type) {
		boolean isInt() { return type == VarType.INT; }
		boolean isLong() { return type == VarType.LONG; }
		boolean isDouble() { return type == VarType.DOUBLE; }
		boolean isPrimitive() { return type != VarType.OBJECT; }
	}

	private record TryCatchLabels(Label tryStart, Label tryEnd, Label catchHandler, Label catchStart, Label catchEnd,
	                              Label finallyHandler, Label afterTryCatch) { }

	private record JumpTarget(Label label, int finallyDepth) { }

	private static final class TryFinallyFrame {
		final Node             finallyBlock;
		final int              modeSlot;
		final Label            finallyEntry = new Label();
		boolean                hasReturn    = false;
		final List<JumpTarget> jumpTargets  = new ArrayList<>();

		TryFinallyFrame(Node finallyBlock, int modeSlot) {
			this.finallyBlock = finallyBlock;
			this.modeSlot = modeSlot;
		}

		int registerJumpTarget(JumpTarget target) {
			int idx = jumpTargets.indexOf(target);
			if (idx < 0) {
				idx = jumpTargets.size();
				jumpTargets.add(target);
			}
			return 3 + idx;
		}
	}

	private static class CompileContext {
		final MethodVisitor                     mv;
		final String                            className;
		final Node                              rootNode;
		final Map<String, LocalVar>             locals                 = new LinkedHashMap<>();
		final Map<String, VarType>              preInferredTypes       = new LinkedHashMap<>();
		final Map<Node.TryStmt, TryCatchLabels> tryCatchMap            = new IdentityHashMap<>();
		final Deque<TryFinallyFrame>            activeFinallyBlocks    = new ArrayDeque<>();
		final Set<String>                       capturedVars           = new HashSet<>();
		final Set<String>                       uncapturedTopLevelVars = new LinkedHashSet<>();
		final Set<String>                       hoistedFuncAndClassNames = new HashSet<>();
		final Set<String>                       topFuncNames           = new HashSet<>();
		final Set<String>                       paramNames             = new HashSet<>();
		final Set<String>                       hoistedScopeVars       = new HashSet<>();
		final Set<String>                       constVars              = new HashSet<>();
		final Set<String>                       immutableFnNames       = new HashSet<>();
		boolean strictMode                = false;
		int     nextLocalSlot       = 2; // Slot 0 is 'this', Slot 1 is 'cx' (JSContext)
		int     nextSiteId          = 0;
		int     tempVarCounter            = 0;
		boolean isFunction                = false;
		String  functionName              = null;
		String  selfRefName               = null;
		/** 当前正在编译的 JVM 方法是否为原生 double 特化方法 (runDouble / callXDouble) */
		boolean isDoubleSpecializedMethod = false;
		boolean isAsync                   = false;
		boolean inLexicalBlock            = false;
		int     scopeSlot                 = -1;
		int     returnSlot                = -1;
		int     lastLineNumber            = -1;
		final Set<String>           numericArrayVars         = new HashSet<>();
		final Set<String>           numericArrayNewArrayVars = new HashSet<>();
		final Map<String, LocalVar> numericArrayGuardVars    = new HashMap<>();
		final Set<String>           activeNumericArrayGuards = new HashSet<>();
		boolean                     protoNumericGuardActive  = false;

		final Deque<JumpTarget> breakTargets    = new ArrayDeque<>();
		final Deque<JumpTarget> continueTargets = new ArrayDeque<>();

		CompileContext(MethodVisitor mv, String className, Node rootNode) {
			this.mv = mv;
			this.className = className;
			this.rootNode = rootNode;
		}

		int ensureReturnSlot(boolean isDouble) {
			if (returnSlot < 0) {
				returnSlot = nextLocalSlot;
				nextLocalSlot += isDouble ? 2 : 1;
			}
			return returnSlot;
		}

		int allocTempSlot() {
			return nextLocalSlot++;
		}

		int markTempSlots() {
			return nextLocalSlot;
		}

		void resetTempSlots(int mark) {
			this.nextLocalSlot = mark;
		}

		LocalVar declareLocal(String name, VarType type) {
			LocalVar existing = locals.get(name);
			if (existing != null) {
				return existing;
			}
			int slot = nextLocalSlot;
			nextLocalSlot += (type == VarType.LONG || type == VarType.DOUBLE ? 2 : 1);
			LocalVar var = new LocalVar(slot, type);
			locals.put(name, var);
			return var;
		}

		LocalVar getLocal(String name) {
			return locals.get(name);
		}
	}

	private static CompileContext createCompileContext(MethodVisitor mv, String className, Node.Program program,
	                                                   String functionName, boolean isDoubleSpecializedMethod) {
		CompileContext ctx = new CompileContext(mv, className, program);
		ctx.isDoubleSpecializedMethod = isDoubleSpecializedMethod;
		ctx.strictMode = Boolean.TRUE.equals(CURRENT_STRICT_MODE.get());
		Set<String> threadConstVars = CURRENT_CONST_VARS.get();
		if (threadConstVars != null) {
			ctx.constVars.addAll(threadConstVars);
		}
		Set<String> threadImmutableFnNames = CURRENT_IMMUTABLE_FN_NAMES.get();
		if (threadImmutableFnNames != null) {
			ctx.immutableFnNames.addAll(threadImmutableFnNames);
		}
		if (functionName != null) {
			ctx.isFunction = true;
			ctx.functionName = functionName;
		} else {
			collectCapturedVars(program, ctx.capturedVars);
		}
		registerTryCatchBlocks(program, mv, ctx.tryCatchMap);
		preScanVariables(program, ctx);
		return ctx;
	}

	private static boolean isMathShadowed(CompileContext ctx) {
		Set<String> outerNames = CURRENT_OUTER_NAMES.get();
		if (outerNames != null && outerNames.contains("Math")) {
			return true;
		}
		if (ctx != null) {
			return ctx.getLocal("Math") != null
			       || ctx.capturedVars.contains("Math")
			       || ctx.preInferredTypes.containsKey("Math")
			       || ctx.paramNames.contains("Math")
			       || ctx.hoistedFuncAndClassNames.contains("Math");
		}
		return false;
	}

	private static boolean isMathCall(Node node, CompileContext ctx) {
		if (!JSContext.isCurrentMathProtectorValid()) {
			return false;
		}
		if (isMathShadowed(ctx)) {
			return false;
		}
		if (node instanceof Node.CallExpr call) {
			for (Node a : call.arguments) if (a instanceof Node.SpreadExpr) return false;
			if (call.callee instanceof Node.MemberAccessExpr member
			    && member.target instanceof Node.IdentifierExpr targetIdent
			    && targetIdent.name.equals("Math")) {
				int    argc = call.arguments.size();
				String prop = member.property;
				// Note: do not statically fold Math.random() to java.lang.Math.random() because scripts (e.g. Octane Base.ResetRNG) replace Math.random at runtime.
				if (argc == 1) {
					return switch (prop) {
						case "abs", "sqrt", "floor", "ceil", "sin", "cos", "tan", "log", "log10", "log2", "exp", "round", "sign",
						     "trunc", "asin", "acos", "atan", "cbrt" -> true;
						default -> false;
					};
				}
				if (argc == 2) {
					return switch (prop) {
						case "min", "max", "pow", "atan2", "hypot" -> true;
						default -> false;
					};
				}
			}
		}
		return false;
	}

	private static VarType inferVarType(Node node, CompileContext ctx) {
		if (node == null) return VarType.OBJECT;
		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, ctx)) return VarType.DOUBLE;
			if (isKnownNumericCall(call)) return VarType.DOUBLE;
		}
		if (node instanceof Node.LiteralExpr lit) {
			Object val = lit.value;
			if (val instanceof Integer || val instanceof Short || val instanceof Byte) {
				return VarType.INT;
			}
			if (val instanceof Long lVal) {
				if (lVal >= Integer.MIN_VALUE && lVal <= Integer.MAX_VALUE) {
					return VarType.INT;
				}
				if (Math.abs(lVal) <= 9007199254740992L) {
					return VarType.LONG;
				}
				return VarType.DOUBLE;
			}
			if (val instanceof Number num) {
				double d = num.doubleValue();
				boolean isNegZero = (d == 0.0 && Double.doubleToRawLongBits(d) == Double.doubleToRawLongBits(-0.0));
				if (!isNegZero && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE && d == Math.floor(d) && !Double.isInfinite(d)) {
					return VarType.INT;
				}
				if (!isNegZero && Math.abs(d) <= 9007199254740992.0 && d == Math.floor(d) && !Double.isInfinite(d)) {
					return VarType.LONG;
				}
				return VarType.DOUBLE;
			}
			if (val instanceof Boolean) {
				return VarType.OBJECT;
			}
		}
		if (node instanceof Node.IdentifierExpr ident) {
			if (ctx != null) {
				LocalVar var = ctx.getLocal(ident.name);
				if (var != null) return var.type;
				VarType pre = ctx.preInferredTypes.get(ident.name);
				if (pre != null) return pre;
			}
		}
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op    = bin.op;
			VarType   left  = inferVarType(bin.left, ctx);
			VarType   right = inferVarType(bin.right, ctx);
			if (op == TokenType.LT || op == TokenType.LTE || op == TokenType.GT || op == TokenType.GTE
			    || op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ
			    || op == TokenType.INSTANCEOF || op == TokenType.IN
			    || op == TokenType.AND || op == TokenType.OR) {
				return VarType.OBJECT;
			}
			// JS 规范：位运算产出 32 位整型 (>>> 除外可能超过 31 位正数)
			if (op == TokenType.BIT_OR || op == TokenType.BIT_AND || op == TokenType.BIT_XOR
			    || op == TokenType.SHL || op == TokenType.SHR) {
				return VarType.INT;
			}
			if (op == TokenType.USHR) {
				return VarType.DOUBLE;
			}

			// JS 规范：* / - % 是纯数值运算，统一推断为 DOUBLE
			if (op == TokenType.STAR || op == TokenType.SLASH || op == TokenType.MINUS || op == TokenType.PERCENT) {
				return VarType.DOUBLE;
			}
			// 如果 + 且两侧非字符串：特化模式下单侧为数值即可推测为 DOUBLE；通用模式下两侧均须为数值
			if (op == TokenType.PLUS && !isStringExpr(bin.left) && !isStringExpr(bin.right)) {
				boolean leftIsNum  = left.isPrimitive() || isNumeric(left) || isNumericExpr(bin.left);
				boolean rightIsNum = right.isPrimitive() || isNumeric(right) || isNumericExpr(bin.right);
				if (ctx != null && ctx.isDoubleSpecializedMethod) {
					if (leftIsNum || rightIsNum) {
						return VarType.DOUBLE;
					}
				} else {
					if (leftIsNum && rightIsNum) {
						return VarType.DOUBLE;
					}
				}
			}
		}
		if (node instanceof Node.UnaryExpr un) {
			TokenType op = un.op;
			if (op == TokenType.PLUS_PLUS || op == TokenType.MINUS_MINUS) {
				VarType inner = inferVarType(un.expr, ctx);
				return inner.isPrimitive() ? inner : VarType.DOUBLE;
			}
			if (op == TokenType.MINUS) {
				return VarType.DOUBLE;
			}
			if (op == TokenType.PLUS) {
				VarType inner = inferVarType(un.expr, ctx);
				return inner.isPrimitive() ? inner : VarType.DOUBLE;
			}
			if (op == TokenType.NOT) {
				return VarType.OBJECT;
			}
			if (op == TokenType.BIT_NOT) {
				return VarType.INT;
			}
		}
		if (node instanceof Node.TernaryExpr ternary) {
			VarType thenType = inferVarType(ternary.thenExpr, ctx);
			VarType elseType = inferVarType(ternary.elseExpr, ctx);
			if (thenType == elseType) return thenType;
			if (thenType.isPrimitive() && elseType.isPrimitive()) return VarType.DOUBLE;
			return VarType.OBJECT;
		}
		return VarType.OBJECT;
	}

	private static boolean isStringExpr(Node node) {
		if (node == null) return false;
		if (node instanceof Node.LiteralExpr lit && lit.value instanceof String) return true;
		if (node instanceof Node.BinaryExpr bin && bin.op == TokenType.PLUS) {
			return isStringExpr(bin.left) || isStringExpr(bin.right);
		}
		return false;
	}

	private static boolean isIdentUsedAsObject(String name, Node node) {
		if (node == null) return false;
		// 作为成员访问的主体：d.speak()
		if (node instanceof Node.MemberAccessExpr mem) {
			if (mem.target instanceof Node.IdentifierExpr target && target.name.equals(name)) {
				return true;
			}
			return isIdentUsedAsObject(name, mem.target);
		}
		// 作为索引访问的主体：d[0]
		if (node instanceof Node.IndexAccessExpr idx) {
			if (idx.target instanceof Node.IdentifierExpr target && target.name.equals(name)) {
				return true;
			}
			return isIdentUsedAsObject(name, idx.target) || isIdentUsedAsObject(name, idx.index);
		}
		// 作为函数被直接调用：d()
		if (node instanceof Node.CallExpr call) {
			if (call.callee instanceof Node.IdentifierExpr callee && callee.name.equals(name)) {
				return true;
			}
		}
		// 作为构造器：new d()
		if (node instanceof Node.NewExpr newExpr) {
			if (newExpr.constructor instanceof Node.IdentifierExpr ctor && ctor.name.equals(name)) {
				return true;
			}
		}

		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && isIdentUsedAsObject(name, child)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	private static boolean isNumeric(VarType t) {
		return t == VarType.INT || t == VarType.LONG || t == VarType.DOUBLE;
	}

	private static boolean isNumericBinaryOp(TokenType op) {
		return op == TokenType.STAR || op == TokenType.SLASH || op == TokenType.MINUS || op == TokenType.PERCENT
		       || op == TokenType.BIT_AND || op == TokenType.BIT_OR || op == TokenType.BIT_XOR
		       || op == TokenType.SHL || op == TokenType.SHR || op == TokenType.USHR;
	}

	private static boolean isNumericUnaryOp(TokenType op) {
		return op == TokenType.PLUS || op == TokenType.MINUS || op == TokenType.PLUS_PLUS || op == TokenType.MINUS_MINUS || op == TokenType.BIT_NOT;
	}

	private static boolean isNumericExpr(Node node) {
		if (node == null) return false;
		if (isMathCall(node, null)) return true;
		if (isKnownNumericCall(node)) return true;
		if (node instanceof Node.LiteralExpr lit && lit.value instanceof Number) return true;
		if (node instanceof Node.BinaryExpr bin) {
			if (bin.op == TokenType.PLUS && !isStringExpr(bin.left) && !isStringExpr(bin.right)) {
				return isNumericExpr(bin.left) && isNumericExpr(bin.right);
			}
			return isNumericBinaryOp(bin.op);
		}
		if (node instanceof Node.UnaryExpr un) {
			return isNumericUnaryOp(un.op);
		}
		return false;
	}

	/** 判断 IEEE-754 double 是否精确表示有符号 32 位整数（排除 -0.0、NaN、Infinity、小数与越界整数）。 */
	public static boolean isExactInt32(double d) {
		return Double.doubleToRawLongBits(d) == 0L || (d != 0.0 && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE && d == (double) (int) d);
	}

	/**
	 * 严格判断表达式求值结果在 ECMAScript 语义下必定为精确的 32 位有符号整数（排除 -0.0 与未初始化变量）。
	 * 用于编译期可证明的 int32 优化（如数组下标与循环索引）。
	 */
	@SuppressWarnings("unused")
	private static boolean isGuaranteedInt32Expr(Node node, CompileContext ctx) {
		if (node == null) return false;
		if (node instanceof Node.LiteralExpr lit) {
			Object val = lit.value;
			if (val instanceof Integer || val instanceof Short || val instanceof Byte) return true;
			if (val instanceof Long lVal) return lVal >= Integer.MIN_VALUE && lVal <= Integer.MAX_VALUE;
			if (val instanceof Number num) {
				return isExactInt32(num.doubleValue());
			}
			return false;
		}
		if (node instanceof Node.IdentifierExpr ident) {
			if (ctx != null) {
				LocalVar var = ctx.getLocal(ident.name);
				return var != null && var.type == VarType.INT;
			}
			return false;
		}
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op = bin.op;
			return op == TokenType.BIT_OR || op == TokenType.BIT_AND || op == TokenType.BIT_XOR
			       || op == TokenType.SHL || op == TokenType.SHR;
		}
		if (node instanceof Node.UnaryExpr un) {
			return un.op == TokenType.BIT_NOT;
		}
		if (node instanceof Node.TernaryExpr ternary) {
			return isGuaranteedInt32Expr(ternary.thenExpr, ctx) && isGuaranteedInt32Expr(ternary.elseExpr, ctx);
		}
		return false;
	}

	private static boolean isPureMemberTarget(Node node) {
		if (node instanceof Node.IdentifierExpr) {
			return true;
		}
		if (node instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
			return isPureMemberTarget(m.target);
		}
		return false;
	}

	private static VarType mergeTypes(VarType t1, VarType t2) {
		if (t1 == null) return t2;
		if (t2 == null) return t1;
		if (t1 == t2) return t1;
		if (isNumeric(t1) && isNumeric(t2)) {
			if (t1 == VarType.DOUBLE || t2 == VarType.DOUBLE) return VarType.DOUBLE;
			if (t1 == VarType.LONG || t2 == VarType.LONG) return VarType.LONG;
			return VarType.INT;
		}
		return VarType.OBJECT;
	}

	private static boolean isVarUsedAsNumeric(String name, Node node) {
		if (node == null) return false;
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op      = bin.op;
			boolean   isLeft  = bin.left instanceof Node.IdentifierExpr id && id.name.equals(name);
			boolean   isRight = bin.right instanceof Node.IdentifierExpr id && id.name.equals(name);
			if (isLeft || isRight) {
				if (isNumericBinaryOp(op) || op == TokenType.LT || op == TokenType.LTE || op == TokenType.GT || op == TokenType.GTE) {
					return true;
				}
				if (op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) {
					Node other = isLeft ? bin.right : bin.left;
					if (isLiteralNumber(other)) return true;
				}
			}
			return isVarUsedAsNumeric(name, bin.left) || isVarUsedAsNumeric(name, bin.right);
		}
		if (node instanceof Node.UnaryExpr un) {
			if (un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				if (isNumericUnaryOp(un.op)) return true;
			}
			return isVarUsedAsNumeric(name, un.expr);
		}
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) if (isVarUsedAsNumeric(name, s)) return true;
		} else if (node instanceof Node.BlockStmt b) {
			for (Node s : b.statements) if (isVarUsedAsNumeric(name, s)) return true;
		} else if (node instanceof Node.IfStmt ifStmt) {
			if (isVarUsedAsNumeric(name, ifStmt.condition)) return true;
			if (isVarUsedAsNumeric(name, ifStmt.thenBranch)) return true;
			if (/* ifStmt.elseBranch != null &&  */isVarUsedAsNumeric(name, ifStmt.elseBranch)) return true;
		} else if (node instanceof Node.WhileStmt w) {
			if (isVarUsedAsNumeric(name, w.condition)) return true;
			if (isVarUsedAsNumeric(name, w.body)) return true;
		} else if (node instanceof Node.DoWhileStmt dw) {
			if (isVarUsedAsNumeric(name, dw.condition)) return true;
			if (isVarUsedAsNumeric(name, dw.body)) return true;
		} else if (node instanceof Node.ForStmt f) {
			if (isVarUsedAsNumeric(name, f.init)) return true;
			if (isVarUsedAsNumeric(name, f.condition)) return true;
			if (isVarUsedAsNumeric(name, f.update)) return true;
			if (isVarUsedAsNumeric(name, f.body)) return true;
		} else if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr target && target.name.equals(name)) {
				if (assign.op != TokenType.ASSIGN && assign.op != TokenType.PLUS_ASSIGN) {
					return true;
				}
			}
			return isVarUsedAsNumeric(name, assign.value);
		} else if (node instanceof Node.ExprStmt exprStmt) {
			return isVarUsedAsNumeric(name, exprStmt.expr);
		} else if (node instanceof Node.ReturnStmt ret) {
			return isVarUsedAsNumeric(name, ret.value);
		}
		return false;
	}

	/**
	 * 判定局部变量 {@code decl} 是否满足：未捕获/非参数、有 init、全作用域仅此一处声明且无重赋值、
	 * 在同一 {@link Node.BlockStmt} 或 {@link Node.Program} 内声明严格早于所有读取点。
	 */
	private static boolean isDeclaredBeforeAllUsesInSingleBlock(Node.VarDecl decl, Node root, CompileContext ctx) {
		if (decl == null || decl.init == null || root == null) return false;
		String name = decl.name;
		if (ctx != null && (ctx.capturedVars.contains(name) || ctx.hoistedFuncAndClassNames.contains(name) || ctx.paramNames.contains(name))) {
			return false;
		}
		if (countDeclBindingsInScope(root, name) != 1 || hasWriteOutsideDeclInScope(root, name)) {
			return false;
		}
		if (countIdentReadsInScope(decl.init, name, null) > 0) {
			return false;
		}
		List<Node> ownerStmts = findEnclosingStatementList(root, decl);
		if (ownerStmts == null) return false;
		int declIdx = -1;
		for (int i = 0; i < ownerStmts.size(); i++) {
			if (ownerStmts.get(i) == decl) {
				declIdx = i;
				break;
			}
		}
		if (declIdx < 0) return false;
		int totalReads = countIdentReadsInScope(root, name, decl);
		if (totalReads <= 0) return false;
		int afterReads = 0;
		for (int i = declIdx + 1; i < ownerStmts.size(); i++) {
			afterReads += countIdentReadsInScope(ownerStmts.get(i), name, decl);
		}
		return afterReads == totalReads;
	}

	private static boolean hasForInOrForOfName(Node node, String name) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return false;
		}
		if (node instanceof Node.ForOfStmt fo && name.equals(fo.varName)) return true;
		if (node instanceof Node.ForInStmt fi && name.equals(fi.varName)) return true;
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && hasForInOrForOfName(child, name)) found[0] = true;
		});
		return found[0];
	}

	private static boolean isSingleBlockDominatedBeforeAllUses(Node.VarDecl decl, Node root, CompileContext ctx) {
		if (decl == null || decl.init == null || root == null) return false;
		String name = decl.name;
		if (ctx != null && (ctx.capturedVars.contains(name) || ctx.hoistedFuncAndClassNames.contains(name) || ctx.paramNames.contains(name))) {
			return false;
		}
		if (countDeclBindingsInScope(root, name) != 1 || hasForInOrForOfName(root, name)) {
			return false;
		}
		if (countIdentReadsInScope(decl.init, name, null) > 0) {
			return false;
		}
		List<Node> ownerStmts = findEnclosingStatementList(root, decl);
		if (ownerStmts == null) return false;
		int declIdx = -1;
		for (int i = 0; i < ownerStmts.size(); i++) {
			if (ownerStmts.get(i) == decl) {
				declIdx = i;
				break;
			}
		}
		if (declIdx < 0) return false;
		int totalRefs = countIdentReadsInScope(root, name, decl);
		if (totalRefs <= 0) return false;
		int afterRefs = 0;
		for (int i = declIdx + 1; i < ownerStmts.size(); i++) {
			afterRefs += countIdentReadsInScope(ownerStmts.get(i), name, decl);
		}
		return afterRefs == totalRefs;
	}

	private static int countDeclBindingsInScope(Node node, String name) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return 0;
		}
		int count = 0;
		if (node instanceof Node.VarDecl vd && vd.name.equals(name)) count = 1;
		else if (node instanceof Node.ForOfStmt fo && fo.isDeclaration && fo.varName.equals(name)) count = 1;
		else if (node instanceof Node.ForInStmt fi && fi.isDeclaration && fi.varName.equals(name)) count = 1;
		else if (node instanceof Node.TryStmt ts && name.equals(ts.catchParam)) count = 1;
		int[] sum = new int[]{ count };
		forEachChildNode(node, child -> sum[0] += countDeclBindingsInScope(child, name));
		return sum[0];
	}

	private static boolean hasWriteOutsideDeclInScope(Node node, String name) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return false;
		}
		if (node instanceof Node.AssignExpr assign && assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) {
			return true;
		}
		if (node instanceof Node.UnaryExpr un && (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)
		    && un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
			return true;
		}
		if (node instanceof Node.ForOfStmt fo && fo.varName.equals(name)) return true;
		if (node instanceof Node.ForInStmt fi && fi.varName.equals(name)) return true;
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && hasWriteOutsideDeclInScope(child, name)) found[0] = true;
		});
		return found[0];
	}

	private static int countIdentReadsInScope(Node node, String name, Node skipVarDecl) {
		if (node == null || node == skipVarDecl || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return 0;
		}
		if (node instanceof Node.IdentifierExpr id) {
			return id.name.equals(name) ? 1 : 0;
		}
		int[] sum = new int[1];
		forEachChildNode(node, child -> sum[0] += countIdentReadsInScope(child, name, skipVarDecl));
		return sum[0];
	}

	@SuppressWarnings("unchecked")
	private static List<Node> findEnclosingStatementList(Node node, Node targetStmt) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return null;
		}
		List<Node> stmts = null;
		if (node instanceof Node.Program prog) stmts = prog.body;
		else if (node instanceof Node.BlockStmt block) stmts = block.statements;
		if (stmts != null) {
			for (Node s : stmts) {
				if (s == targetStmt) return stmts;
			}
		}
		List<Node>[] found = new List[1];
		forEachChildStmt(node, child -> {
			if (found[0] == null) found[0] = findEnclosingStatementList(child, targetStmt);
		});
		return found[0];
	}

	/**
	 * 严格校验变量 {@code name} 的全部读取位置是否都只参与数值/下标语境且不以 Object 形式逃逸。
	 */
	private static boolean areAllReadsStrictlyNumeric(String name, Node root) {
		boolean[] state = new boolean[]{ true, false }; // [0]=allSafe, [1]=sawNumericUse
		checkReadsStrictlyNumeric(name, root, null, state);
		return state[0] && state[1];
	}

	private static void checkReadsStrictlyNumeric(String name, Node node, Node parent, boolean[] state) {
		if (!state[0] || node == null) return;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return;
		}
		if (node instanceof Node.VarDecl vd && vd.name.equals(name)) {
			return;
		}
		if (node instanceof Node.IdentifierExpr id && id.name.equals(name)) {
			if (parent instanceof Node.BinaryExpr bin) {
				Node other = (bin.left == node) ? bin.right : bin.left;
				if (isNumericBinaryOp(bin.op)) {
					state[1] = true;
					return;
				}
				if ((bin.op == TokenType.LT || bin.op == TokenType.LTE || bin.op == TokenType.GT || bin.op == TokenType.GTE)
				    && !isStringExpr(other)) {
					state[1] = true;
					return;
				}
				if (bin.op == TokenType.PLUS && (isLiteralNumber(other) || isNumericExpr(other))) {
					state[1] = true;
					return;
				}
			} else if (parent instanceof Node.UnaryExpr un && isNumericUnaryOp(un.op)) {
				state[1] = true;
				return;
			} else if (parent instanceof Node.IndexAccessExpr idx && idx.index == node && idx.target != node) {
				state[1] = true;
				return;
			}
			state[0] = false;
			return;
		}
		forEachChildNode(node, child -> checkReadsStrictlyNumeric(name, child, node, state));
	}

	private static final Set<String> BUILTIN_OR_DANGEROUS_METHODS = Set.of(
		"toString", "valueOf", "toLocaleString", "hasOwnProperty", "isPrototypeOf",
		"propertyIsEnumerable", "constructor", "call", "apply", "bind"
	);

	private static void recordNumericCandidate(Map<String, Boolean> methodNumericMap, Node.FunctionDecl fd) {
		if (fd.name == null || fd.body == null) return;
		if (fd.isAsync || fd.kind != Node.PropertyKind.NORMAL
		    || (fd.params != null && fd.params.size() > 4)
		    || usesArguments(fd.body)
		    || BUILTIN_OR_DANGEROUS_METHODS.contains(fd.name)) {
			methodNumericMap.put(fd.name, false);
			return;
		}
		boolean isNum = isNumericFunction(fd.body, fd.params != null ? fd.params : List.of(), fd.name);
		methodNumericMap.compute(fd.name, (k, v) -> (v == null) ? isNum : (v && isNum));
	}

	private static Set<String> analyzeNumericMethods(Node root) {
		if (root == null) return Collections.emptySet();
		List<Node.ClassDecl> classDecls = new ArrayList<>();
		collectClassDecls(root, classDecls);

		List<Node.FunctionDecl> funcDecls = new ArrayList<>();
		collectFunctionDecls(root, funcDecls);

		if (classDecls.isEmpty() && funcDecls.isEmpty()) {
			return Collections.emptySet();
		}

		Map<String, Boolean> methodNumericMap = new HashMap<>();

		for (Node.ClassDecl cd : classDecls) {
			if (cd.methods != null) {
				for (Node.FunctionDecl fd : cd.methods) {
					recordNumericCandidate(methodNumericMap, fd);
				}
			}
			if (cd.staticMethods != null) {
				for (Node.FunctionDecl fd : cd.staticMethods) {
					recordNumericCandidate(methodNumericMap, fd);
				}
			}
		}

		for (Node.FunctionDecl fd : funcDecls) {
			recordNumericCandidate(methodNumericMap, fd);
		}

		Set<String> provenNumeric = new HashSet<>();
		for (Map.Entry<String, Boolean> entry : methodNumericMap.entrySet()) {
			if (entry.getValue() != null && entry.getValue()) {
				provenNumeric.add(entry.getKey());
			}
		}
		return provenNumeric;
	}

	private static boolean isKnownNumericCall(Node node) {
		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, null)) return true;
			Set<String> set = CURRENT_NUMERIC_METHODS.get();
			if (set == null || set.isEmpty()) return false;
			if (call.callee instanceof Node.MemberAccessExpr mem) {
				return set.contains(mem.property);
			} else if (call.callee instanceof Node.IdentifierExpr id) {
				return set.contains(id.name);
			}
		}
		return false;
	}

	private static void collectDirectTopInits(Node stmt, Set<String> seenReads, Set<String> guaranteedInits) {
		if (stmt instanceof Node.VarDecl decl) {
			if (decl.init != null) {
				Set<String> initRefs = new HashSet<>();
				collectReferencedIdentifiers(decl.init, initRefs);
				seenReads.addAll(initRefs);
				if (!seenReads.contains(decl.name)) {
					guaranteedInits.add(decl.name);
				}
			}
		} else if (stmt instanceof Node.BlockStmt block) {
			for (Node s : block.statements) {
				collectDirectTopInits(s, seenReads, guaranteedInits);
			}
		} else if (stmt instanceof Node.ForStmt forStmt) {
			if (forStmt.init != null) {
				collectDirectTopInits(forStmt.init, seenReads, guaranteedInits);
			}
			if (forStmt.condition != null) collectReferencedIdentifiers(forStmt.condition, seenReads);
			if (forStmt.update != null) collectReferencedIdentifiers(forStmt.update, seenReads);
			collectReferencedIdentifiers(forStmt.body, seenReads);
		} else {
			collectReferencedIdentifiers(stmt, seenReads);
		}
	}

	private static void preScanVariables(Node root, CompileContext ctx) {
		if (root == null || ctx == null) return;
		List<Node.FunctionDecl> funcDecls = new ArrayList<>();
		collectFunctionDecls(root, funcDecls);
		for (Node.FunctionDecl fd : funcDecls) {
			if (fd.name != null) {
				ctx.hoistedFuncAndClassNames.add(fd.name);
				if (!ctx.isFunction) ctx.topFuncNames.add(fd.name);
			}
		}
		List<Node.ClassDecl> classDecls = new ArrayList<>();
		collectClassDecls(root, classDecls);
		for (Node.ClassDecl cd : classDecls) {
			if (cd.name != null) {
				ctx.hoistedFuncAndClassNames.add(cd.name);
			}
		}

		Set<String> guaranteedInits = new HashSet<>();
		if (root instanceof Node.Program prog) {
			Set<String> seenReads = new HashSet<>();
			for (Node stmt : prog.body) {
				collectDirectTopInits(stmt, seenReads, guaranteedInits);
			}
		}

		List<Node.VarDecl> varDecls = new ArrayList<>();
		collectVarDecls(root, varDecls);

		for (Node.VarDecl decl : varDecls) {
			boolean blockLocalDominated = (decl.init instanceof Node.MemberAccessExpr || decl.init instanceof Node.IndexAccessExpr)
			                              && isDeclaredBeforeAllUsesInSingleBlock(decl, root, ctx);
			boolean blockDominatedVar = blockLocalDominated || isSingleBlockDominatedBeforeAllUses(decl, root, ctx);
			VarType init;
			if (ctx.hoistedFuncAndClassNames.contains(decl.name) || decl.init == null
			    || (!guaranteedInits.contains(decl.name) && !isLoopOnlyNumericVar(decl.name, root, ctx) && !blockDominatedVar)) {
				init = VarType.OBJECT;
			} else {
				init = inferVarType(decl.init, ctx);
				if ((decl.init instanceof Node.MemberAccessExpr || decl.init instanceof Node.IndexAccessExpr)
				    && ((ctx.isDoubleSpecializedMethod && isVarUsedAsNumeric(decl.name, root))
				        || (blockLocalDominated && areAllReadsStrictlyNumeric(decl.name, root)))) {
					init = VarType.DOUBLE;
				}
			}
			VarType existing = ctx.preInferredTypes.get(decl.name);
			ctx.preInferredTypes.put(decl.name, mergeTypes(existing, init != null ? init : VarType.OBJECT));
		}

		for (int round = 0; round < 8; round++) {
			boolean changed = false;
			for (Node.VarDecl decl : varDecls) {
				VarType current  = ctx.preInferredTypes.get(decl.name);
				VarType assigned = findAssignedType(decl.name, root, ctx);
				VarType merged   = mergeTypes(current, assigned);
				if (merged != null && merged != current) {
					ctx.preInferredTypes.put(decl.name, merged);
					changed = true;
				}
			}
			if (!changed) break;
		}
	}

	private record ScopeInfo(List<String> params, Node body) { }

	private static Set<String> findCapturedVarsInFunction(List<String> params, Node.BlockStmt body, String selfExprName) {
		Set<String> declared = new HashSet<>();
		if (params != null) declared.addAll(params);
		if (selfExprName != null) declared.add(selfExprName);
		List<Node.VarDecl> varDecls = new ArrayList<>();
		collectVarDecls(body, varDecls);
		for (Node.VarDecl d : varDecls) declared.add(d.name);
		List<Node.FunctionDecl> funcDecls = new ArrayList<>();
		collectFunctionDecls(new Node.Program(body.statements, body.line, body.column), funcDecls);
		for (Node.FunctionDecl fd : funcDecls) declared.add(fd.name);
		List<Node.ClassDecl> classDecls = new ArrayList<>();
		collectClassDecls(new Node.Program(body.statements, body.line, body.column), classDecls);
		for (Node.ClassDecl cd : classDecls) if (cd.name != null) declared.add(cd.name);

		Set<String>     captured     = new HashSet<>();
		boolean[]       hasEval      = new boolean[1];
		List<ScopeInfo> nestedScopes = new ArrayList<>();
		findNestedScopesAndEval(body, nestedScopes, hasEval);

		if (hasEval[0]) {
			captured.addAll(declared);
			return captured;
		}

		for (ScopeInfo scope : nestedScopes) {
			collectScopeCapturedIdentifiers(scope.body, scope.params, captured);
		}
		captured.retainAll(declared);
		return captured;
	}

	private static void collectCapturedVars(Node root, Set<String> capturedVars) {
		if (root == null) return;
		boolean[]       hasEval      = new boolean[1];
		List<ScopeInfo> nestedScopes = new ArrayList<>();
		findNestedScopesAndEval(root, nestedScopes, hasEval);

		if (hasEval[0]) {
			List<Node.VarDecl> allDecls = new ArrayList<>();
			collectVarDecls(root, allDecls);
			for (Node.VarDecl d : allDecls) {
				capturedVars.add(d.name);
			}
			List<Node.ClassDecl> allClassDecls = new ArrayList<>();
			collectClassDecls(root, allClassDecls);
			for (Node.ClassDecl cd : allClassDecls) {
				if (cd.name != null) capturedVars.add(cd.name);
			}
			return;
		}

		for (ScopeInfo scope : nestedScopes) {
			collectScopeCapturedIdentifiers(scope.body, scope.params, capturedVars);
		}
	}

	private static boolean containsEvalCall(Node node) {
		if (node == null) return false;
		if (node instanceof Node.CallExpr call) {
			if (call.callee instanceof Node.IdentifierExpr ident && "eval".equals(ident.name)) {
				return true;
			}
		}
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && containsEvalCall(child)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	private static void findNestedScopesAndEval(Node node, List<ScopeInfo> nestedScopes, boolean[] hasEval) {
		if (node == null) return;
		if (node instanceof Node.FunctionDecl decl) {
			nestedScopes.add(new ScopeInfo(decl.params, decl.body));
			if (!hasEval[0] && containsEvalCall(decl.body)) hasEval[0] = true;
			return;
		}
		if (node instanceof Node.FunctionExpr expr) {
			nestedScopes.add(new ScopeInfo(expr.params, expr.body));
			if (!hasEval[0] && containsEvalCall(expr.body)) hasEval[0] = true;
			return;
		}
		if (node instanceof Node.ClassDecl cls) {
			if (cls.constructor != null) {
				nestedScopes.add(new ScopeInfo(cls.constructor.params, cls.constructor.body));
				if (!hasEval[0] && containsEvalCall(cls.constructor.body)) hasEval[0] = true;
			}
			for (Node.FunctionDecl m : cls.methods) {
				nestedScopes.add(new ScopeInfo(m.params, m.body));
				if (!hasEval[0] && containsEvalCall(m.body)) hasEval[0] = true;
			}
			for (Node.FunctionDecl m : cls.staticMethods) {
				nestedScopes.add(new ScopeInfo(m.params, m.body));
				if (!hasEval[0] && containsEvalCall(m.body)) hasEval[0] = true;
			}
			return;
		}
		if (node instanceof Node.CallExpr call) {
			if (call.callee instanceof Node.IdentifierExpr ident && "eval".equals(ident.name)) {
				hasEval[0] = true;
			}
		}
		forEachChildNode(node, child -> findNestedScopesAndEval(child, nestedScopes, hasEval));
	}

	private static void collectScopeCapturedIdentifiers(Node scope, List<String> params, Set<String> out) {
		Set<String> innerLocals = new HashSet<>();
		if (params != null) innerLocals.addAll(params);
		List<Node.VarDecl> localDecls = new ArrayList<>();
		collectVarDecls(scope, localDecls);
		for (Node.VarDecl d : localDecls) innerLocals.add(d.name);
		List<Node.FunctionDecl> funcDecls = new ArrayList<>();
		collectFunctionDecls(scope, funcDecls);
		for (Node.FunctionDecl fd : funcDecls) innerLocals.add(fd.name);
		List<Node.ClassDecl> classDecls = new ArrayList<>();
		collectClassDecls(scope, classDecls);
		for (Node.ClassDecl cd : classDecls) if (cd.name != null) innerLocals.add(cd.name);

		Set<String> allIdents = new HashSet<>();
		collectReferencedIdentifiers(scope, allIdents);
		for (String id : allIdents) {
			if (!innerLocals.contains(id)) {
				out.add(id);
			}
		}
	}

	private static void collectReferencedIdentifiers(Node node, Set<String> out) {
		if (node == null) return;
		if (node instanceof Node.IdentifierExpr ident) {
			out.add(ident.name);
			return;
		}
		if (node instanceof Node.MemberAccessExpr member) {
			collectReferencedIdentifiers(member.target, out);
			return;
		}
		if (node instanceof Node.ForInStmt forIn && !forIn.isDeclaration) {
			out.add(forIn.varName);
		} else if (node instanceof Node.ForOfStmt forOf && !forOf.isDeclaration) {
			out.add(forOf.varName);
		}
		forEachChildNode(node, child -> collectReferencedIdentifiers(child, out));
	}

	private static void forEachChildNode(Node node, Consumer<Node> action) {
		if (node == null) return;
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) action.accept(s);
		} else if (node instanceof Node.BlockStmt block) {
			for (Node s : block.statements) action.accept(s);
		} else if (node instanceof Node.ExprStmt exprStmt) {
			action.accept(exprStmt.expr);
		} else if (node instanceof Node.IfStmt ifStmt) {
			action.accept(ifStmt.condition);
			action.accept(ifStmt.thenBranch);
			if (ifStmt.elseBranch != null) action.accept(ifStmt.elseBranch);
		} else if (node instanceof Node.WhileStmt whileStmt) {
			action.accept(whileStmt.condition);
			action.accept(whileStmt.body);
		} else if (node instanceof Node.DoWhileStmt doWhile) {
			action.accept(doWhile.body);
			action.accept(doWhile.condition);
		} else if (node instanceof Node.ForStmt forStmt) {
			if (forStmt.init != null) action.accept(forStmt.init);
			if (forStmt.condition != null) action.accept(forStmt.condition);
			if (forStmt.update != null) action.accept(forStmt.update);
			action.accept(forStmt.body);
		} else if (node instanceof Node.ForOfStmt forOf) {
			action.accept(forOf.iterable);
			action.accept(forOf.body);
		} else if (node instanceof Node.ForInStmt forIn) {
			action.accept(forIn.object);
			action.accept(forIn.body);
		} else if (node instanceof Node.TryStmt tryStmt) {
			action.accept(tryStmt.tryBlock);
			if (tryStmt.catchBlock != null) action.accept(tryStmt.catchBlock);
			if (tryStmt.finallyBlock != null) action.accept(tryStmt.finallyBlock);
		} else if (node instanceof Node.SwitchStmt switchStmt) {
			action.accept(switchStmt.discriminant);
			for (Node.CaseClause c : switchStmt.cases) {
				if (c.test != null) action.accept(c.test);
				for (Node s : c.consequent) action.accept(s);
			}
		} else if (node instanceof Node.ReturnStmt ret) {
			if (ret.value != null) action.accept(ret.value);
		} else if (node instanceof Node.ThrowStmt thr) {
			action.accept(thr.expr);
		} else if (node instanceof Node.VarDecl decl) {
			if (decl.init != null) action.accept(decl.init);
		} else if (node instanceof Node.AssignExpr assign) {
			action.accept(assign.target);
			action.accept(assign.value);
		} else if (node instanceof Node.BinaryExpr bin) {
			action.accept(bin.left);
			action.accept(bin.right);
		} else if (node instanceof Node.UnaryExpr un) {
			action.accept(un.expr);
		} else if (node instanceof Node.TypeOfExpr typeOf) {
			action.accept(typeOf.expr);
		} else if (node instanceof Node.VoidExpr voidExpr) {
			action.accept(voidExpr.expr);
		} else if (node instanceof Node.MemberAccessExpr member) {
			action.accept(member.target);
		} else if (node instanceof Node.IndexAccessExpr idx) {
			action.accept(idx.target);
			action.accept(idx.index);
		} else if (node instanceof Node.CallExpr call) {
			action.accept(call.callee);
			for (Node arg : call.arguments) action.accept(arg);
		} else if (node instanceof Node.NewExpr newExpr) {
			action.accept(newExpr.constructor);
			for (Node arg : newExpr.arguments) action.accept(arg);
		} else if (node instanceof Node.TernaryExpr ternary) {
			action.accept(ternary.condition);
			action.accept(ternary.thenExpr);
			action.accept(ternary.elseExpr);
		} else if (node instanceof Node.ArrayLiteralExpr arr) {
			for (Node el : arr.elements) if (el != null) action.accept(el);
		} else if (node instanceof Node.SpreadExpr se) {
			action.accept(se.expr);
		} else if (node instanceof Node.ObjectLiteralExpr obj) {
			for (Node.ObjectLiteralExpr.Entry e : obj.entries) {
				if (e.isComputed()) action.accept(e.keyExpr());
				action.accept(e.value());
			}
		} else if (node instanceof Node.AwaitExpr awaitExpr) {
			action.accept(awaitExpr.expr);
		} else if (node instanceof Node.FunctionDecl fn) {
			action.accept(fn.body);
		} else if (node instanceof Node.FunctionExpr fn) {
			action.accept(fn.body);
		} else if (node instanceof Node.ClassDecl cls) {
			if (cls.superClass != null) action.accept(cls.superClass);
			if (cls.constructor != null) action.accept(cls.constructor.body);
			for (Node.FunctionDecl m : cls.methods) action.accept(m.body);
			for (Node.FunctionDecl m : cls.staticMethods) action.accept(m.body);
		} else if (node instanceof Node.DynamicImportExpr dyn) {
			action.accept(dyn.specifier);
		} else if (node instanceof Node.ExportDecl exp) {
			if (exp.declaration != null) action.accept(exp.declaration);
		}
	}

	private static boolean isSideEffectFreeForFlush(Node node) {
		if (node == null) return true;
		if (node instanceof Node.LiteralExpr || node instanceof Node.IdentifierExpr) {
			return true;
		}
		if (node instanceof Node.UnaryExpr un) {
			return un.op != TokenType.PLUS_PLUS && un.op != TokenType.MINUS_MINUS && un.op != TokenType.DELETE
			       && isSideEffectFreeForFlush(un.expr);
		}
		if (node instanceof Node.BinaryExpr bin) {
			return isSideEffectFreeForFlush(bin.left) && isSideEffectFreeForFlush(bin.right);
		}
		if (node instanceof Node.TernaryExpr ter) {
			return isSideEffectFreeForFlush(ter.condition)
			       && isSideEffectFreeForFlush(ter.thenExpr)
			       && isSideEffectFreeForFlush(ter.elseExpr);
		}
		return false;
	}

	private static void flushUncapturedTopLevelVars(MethodVisitor mv, CompileContext ctx) {
		if (ctx.isFunction || ctx.uncapturedTopLevelVars.isEmpty()) return;
		for (String varName : ctx.uncapturedTopLevelVars) {
			LocalVar var = ctx.getLocal(varName);
			if (var != null) {
				int slot = JSContext.getGlobalSlot(varName);
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				pushInt(mv, slot);
				if (var.isInt()) {
					mv.visitVarInsn(Opcodes.ILOAD, var.slot);
					boxInt(mv);
				} else if (var.isLong()) {
					mv.visitVarInsn(Opcodes.LLOAD, var.slot);
					boxLong(mv);
				} else if (var.isDouble()) {
					mv.visitVarInsn(Opcodes.DLOAD, var.slot);
					boxDouble(mv);
				} else {
					mv.visitVarInsn(Opcodes.ALOAD, var.slot);
				}
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
			}
		}
	}

	private static void forEachChildStmt(Node node, Consumer<Node> action) {
		if (node == null) return;
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) action.accept(s);
		} else if (node instanceof Node.BlockStmt block) {
			for (Node s : block.statements) action.accept(s);
		} else if (node instanceof Node.IfStmt ifStmt) {
			action.accept(ifStmt.thenBranch);
			if (ifStmt.elseBranch != null) action.accept(ifStmt.elseBranch);
		} else if (node instanceof Node.WhileStmt whileStmt) {
			action.accept(whileStmt.body);
		} else if (node instanceof Node.ForStmt forStmt) {
			if (forStmt.init != null) action.accept(forStmt.init);
			action.accept(forStmt.body);
		} else if (node instanceof Node.ForOfStmt forOf) {
			action.accept(forOf.body);
		} else if (node instanceof Node.ForInStmt forIn) {
			action.accept(forIn.body);
		} else if (node instanceof Node.DoWhileStmt doWhile) {
			action.accept(doWhile.body);
		} else if (node instanceof Node.TryStmt tryStmt) {
			action.accept(tryStmt.tryBlock);
			if (tryStmt.catchBlock != null) action.accept(tryStmt.catchBlock);
			if (tryStmt.finallyBlock != null) action.accept(tryStmt.finallyBlock);
		} else if (node instanceof Node.SwitchStmt switchStmt) {
			for (Node.CaseClause c : switchStmt.cases) {
				for (Node s : c.consequent) action.accept(s);
			}
		}
	}

	private static void collectVarDecls(Node node, List<Node.VarDecl> out) {
		if (node == null) return;
		if (node instanceof Node.VarDecl decl) {
			out.add(decl);
			if (decl.init != null) collectVarDecls(decl.init, out);
		} else if (node instanceof Node.ForOfStmt forOf) {
			if (forOf.isDeclaration) {
				out.add(new Node.VarDecl(forOf.varName, new Node.LiteralExpr(null, forOf.line, forOf.column), forOf.line, forOf.column));
			}
			collectVarDecls(forOf.body, out);
		} else if (node instanceof Node.ForInStmt forIn) {
			if (forIn.isDeclaration) {
				out.add(new Node.VarDecl(forIn.varName, new Node.LiteralExpr("", forIn.line, forIn.column), forIn.line, forIn.column));
			}
			collectVarDecls(forIn.body, out);
		} else if (node instanceof Node.TryStmt tryStmt) {
			collectVarDecls(tryStmt.tryBlock, out);
			if (tryStmt.catchParam != null) {
				out.add(new Node.VarDecl(tryStmt.catchParam, new Node.LiteralExpr(null, tryStmt.line, tryStmt.column), tryStmt.line, tryStmt.column));
			}
			if (tryStmt.catchBlock != null) collectVarDecls(tryStmt.catchBlock, out);
			if (tryStmt.finallyBlock != null) collectVarDecls(tryStmt.finallyBlock, out);
		} else {
			forEachChildStmt(node, s -> collectVarDecls(s, out));
		}
	}

	private static void collectFunctionDecls(Node node, List<Node.FunctionDecl> out) {
		if (node == null) return;
		if (node instanceof Node.FunctionDecl decl) {
			out.add(decl);
		} else {
			forEachChildStmt(node, s -> collectFunctionDecls(s, out));
		}
	}

	private static void collectClassDecls(Node node, List<Node.ClassDecl> out) {
		if (node == null) return;
		if (node instanceof Node.ClassDecl decl) {
			out.add(decl);
		} else {
			forEachChildStmt(node, s -> collectClassDecls(s, out));
		}
	}

	private static void registerTryCatchBlocks(Node node, MethodVisitor mv,
	                                           Map<Node.TryStmt, TryCatchLabels> tryCatchMap) {
		if (node == null) return;
		if (node instanceof Node.TryStmt tryStmt) {
			Label tryStart       = new Label();
			Label tryEnd         = new Label();
			Label catchHandler   = new Label();
			Label catchStart     = new Label();
			Label catchEnd       = new Label();
			Label finallyHandler = new Label();
			Label afterTryCatch  = new Label();
			tryCatchMap.put(tryStmt, new TryCatchLabels(tryStart, tryEnd, catchHandler, catchStart, catchEnd, finallyHandler, afterTryCatch));
			registerTryCatchBlocks(tryStmt.tryBlock, mv, tryCatchMap);
			if (tryStmt.catchBlock != null) registerTryCatchBlocks(tryStmt.catchBlock, mv, tryCatchMap);
			if (tryStmt.finallyBlock != null) registerTryCatchBlocks(tryStmt.finallyBlock, mv, tryCatchMap);

			if (tryStmt.catchBlock != null) {
				mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Throwable");
				if (tryStmt.finallyBlock != null) {
					mv.visitTryCatchBlock(catchStart, catchEnd, finallyHandler, "java/lang/Throwable");
				}
			} else if (tryStmt.finallyBlock != null) {
				mv.visitTryCatchBlock(tryStart, tryEnd, finallyHandler, "java/lang/Throwable");
			}
		} else {
			forEachChildStmt(node, s -> registerTryCatchBlocks(s, mv, tryCatchMap));
		}
	}

	private static VarType preInferVarType(Node.VarDecl varDecl, CompileContext ctx) {
		if (ctx != null && ctx.preInferredTypes.containsKey(varDecl.name)) {
			return ctx.preInferredTypes.get(varDecl.name);
		}
		VarType initType = varDecl.init != null ? inferVarType(varDecl.init, ctx) : null;
		if (ctx != null && ctx.rootNode != null) {
			VarType assigned = findAssignedType(varDecl.name, ctx.rootNode, ctx);
			VarType merged   = mergeTypes(initType, assigned);
			if (merged != null) return merged;
		}
		if (initType != null) return initType;
		return VarType.OBJECT;
	}

	private static VarType findAssignedType(String name, Node node, CompileContext ctx) {
		if (node == null) return null;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) {
			return null;
		}
		if (node instanceof Node.ClassDecl cls) {
			return cls.superClass != null ? findAssignedType(name, cls.superClass, ctx) : null;
		}
		if (node instanceof Node.ForOfStmt forOf) {
			VarType bodyType = findAssignedType(name, forOf.body, ctx);
			VarType iterType = findAssignedType(name, forOf.iterable, ctx);
			if (forOf.varName.equals(name)) return VarType.OBJECT;
			return mergeTypes(iterType, bodyType);
		}
		if (node instanceof Node.ForInStmt forIn) {
			VarType bodyType = findAssignedType(name, forIn.body, ctx);
			VarType objType  = findAssignedType(name, forIn.object, ctx);
			if (forIn.varName.equals(name)) return VarType.OBJECT;
			return mergeTypes(objType, bodyType);
		}
		if (node instanceof Node.AssignExpr assign) {
			VarType selfType = null;
			if (assign.target instanceof Node.IdentifierExpr ident && ident.name.equals(name)) {
				TokenType topOp = (assign.value instanceof Node.BinaryExpr bin) ? bin.op : null;
				if (topOp == TokenType.BIT_OR || topOp == TokenType.BIT_AND || topOp == TokenType.BIT_XOR
				    || topOp == TokenType.SHL || topOp == TokenType.SHR) {
					selfType = VarType.INT;
				} else if (assign.op == TokenType.SLASH_ASSIGN || assign.op == TokenType.USHR_ASSIGN) {
					selfType = VarType.DOUBLE;
				} else if (assign.op == TokenType.BIT_AND_ASSIGN || assign.op == TokenType.BIT_OR_ASSIGN
				           || assign.op == TokenType.BIT_XOR_ASSIGN || assign.op == TokenType.SHL_ASSIGN
				           || assign.op == TokenType.SHR_ASSIGN) {
					selfType = VarType.INT;
				} else if (assign.op == TokenType.PLUS_ASSIGN) {
					VarType valType = inferVarType(assign.value, ctx);
					VarType current = (ctx != null) ? ctx.preInferredTypes.get(name) : null;
					if (ctx != null && ctx.isDoubleSpecializedMethod && !isStringExpr(assign.value)
					    && (isNumeric(valType) || isNumericExpr(assign.value)
					        || assign.value instanceof Node.MemberAccessExpr || assign.value instanceof Node.IndexAccessExpr)) {
						selfType = VarType.DOUBLE;
					} else if (isNumeric(current) && (isNumeric(valType) || isNumericExpr(assign.value))) {
						selfType = VarType.DOUBLE;
					} else {
						selfType = VarType.OBJECT;
					}
				} else if (assign.op == TokenType.MINUS_ASSIGN || assign.op == TokenType.STAR_ASSIGN || assign.op == TokenType.PERCENT_ASSIGN) {
					VarType current = (ctx != null) ? ctx.preInferredTypes.get(name) : null;
					if (current != null && isNumeric(current)) {
						selfType = VarType.DOUBLE;
					} else {
						VarType valType = inferVarType(assign.value, ctx);
						if (isNumeric(valType)) {
							selfType = valType == VarType.DOUBLE ? VarType.DOUBLE : (valType == VarType.LONG ? VarType.LONG : VarType.INT);
						} else if (assign.value instanceof Node.MemberAccessExpr || assign.value instanceof Node.IndexAccessExpr || isNumericExpr(assign.value)) {
							selfType = VarType.DOUBLE;
						} else {
							selfType = valType;
						}
					}
				} else {
					VarType valType = inferVarType(assign.value, ctx);
					if (valType == VarType.OBJECT && (assign.value instanceof Node.MemberAccessExpr || isNumericExpr(assign.value))) {
						if (ctx != null && ctx.isDoubleSpecializedMethod) {
							VarType pre = ctx.preInferredTypes.get(name);
							if (pre != null && isNumeric(pre)) valType = VarType.DOUBLE;
						}
					}
					selfType = valType;
				}
			}
			VarType targetSub = findAssignedType(name, assign.target, ctx);
			VarType valSub    = findAssignedType(name, assign.value, ctx);
			return mergeTypes(selfType, mergeTypes(targetSub, valSub));
		}
		if (node instanceof Node.UnaryExpr un) {
			VarType selfType = null;
			if ((un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)
			    && un.expr instanceof Node.IdentifierExpr ident
			    && ident.name.equals(name)) {
				selfType = isBoundedIntLoopVar(name, ctx) ? VarType.INT : VarType.DOUBLE;
			}
			return mergeTypes(selfType, findAssignedType(name, un.expr, ctx));
		}
		final VarType[] res = new VarType[1];
		forEachChildNode(node, child -> res[0] = mergeTypes(res[0], findAssignedType(name, child, ctx)));
		return res[0];
	}

	private static boolean isBoundedIntLoopVar(String name, CompileContext ctx) {
		return isBoundedIntLoopVar(name, ctx, true, false);
	}

	private static boolean isSafeIntSquareLoopVar(String name, CompileContext ctx) {
		return isBoundedIntLoopVar(name, ctx, true, true);
	}

	private static boolean isBoundedIntLoopVar(String name, CompileContext ctx, boolean allowBoundVar, boolean requireSquareSafe) {
		if (ctx == null || ctx.rootNode == null || ctx.capturedVars.contains(name)) return false;
		if (!ctx.preInferredTypes.containsKey(name) && ctx.getLocal(name) == null) return false;
		Set<Node.ForStmt> boundedLoops = new HashSet<>();
		collectBoundedForLoops(name, ctx.rootNode, allowBoundVar ? ctx : null, requireSquareSafe, boundedLoops);
		if (boundedLoops.isEmpty()) return false;
		return !hasWriteOutsideBoundedLoopHeaders(name, ctx.rootNode, boundedLoops);
	}

	private static void collectBoundedForLoops(String name, Node node, CompileContext ctx, boolean requireSquareSafe,
	                                           Set<Node.ForStmt> out) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) return;
		if (node instanceof Node.ForStmt forStmt && isLoopVarMatching(name, forStmt, ctx, requireSquareSafe)) {
			out.add(forStmt);
		}
		forEachChildNode(node, child -> collectBoundedForLoops(name, child, ctx, requireSquareSafe, out));
	}

	private static boolean hasWriteOutsideBoundedLoopHeaders(String name, Node node, Set<Node.ForStmt> boundedLoops) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) return false;
		if (node instanceof Node.ClassDecl cls) {
			return cls.superClass != null && hasWriteOutsideBoundedLoopHeaders(name, cls.superClass, boundedLoops);
		}
		if (node instanceof Node.ForStmt forStmt && boundedLoops.contains(forStmt)) {
			// Header init and update are the bounded loop control; condition and body must already have no writes
			return hasWriteOutsideBoundedLoopHeaders(name, forStmt.condition, boundedLoops)
			       || hasWriteOutsideBoundedLoopHeaders(name, forStmt.body, boundedLoops);
		}
		if (node instanceof Node.VarDecl vd && vd.name.equals(name) && vd.init != null) {
			return true;
		}
		if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) return true;
		}
		if (node instanceof Node.UnaryExpr un) {
			if ((un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)
			    && un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				return true;
			}
		}
		if (node instanceof Node.ForOfStmt forOf && forOf.varName.equals(name)) return true;
		if (node instanceof Node.ForInStmt forIn && forIn.varName.equals(name)) return true;
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && hasWriteOutsideBoundedLoopHeaders(name, child, boundedLoops)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	private static boolean isLoopVarMatching(String name, Node.ForStmt f, CompileContext ctx, boolean requireSquareSafe) {
		double maxInit = requireSquareSafe ? 31_622 : 1_000_000_000;
		boolean initMatch = false;
		if (f.init instanceof Node.VarDecl vd && vd.name.equals(name)) {
			if (vd.init instanceof Node.LiteralExpr lit && lit.value instanceof Number num) {
				double v = num.doubleValue();
				if (v >= 0 && v <= maxInit && v == Math.floor(v)) initMatch = true;
			}
		} else if (f.init instanceof Node.AssignExpr assign && assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) {
			if (assign.value instanceof Node.LiteralExpr lit && lit.value instanceof Number num) {
				double v = num.doubleValue();
				if (v >= 0 && v <= maxInit && v == Math.floor(v)) initMatch = true;
			}
		}
		if (!initMatch) return false;

		if (f.condition instanceof Node.BinaryExpr bin && (bin.op == TokenType.LT || bin.op == TokenType.LTE)) {
			boolean isLinearLhs = bin.left instanceof Node.IdentifierExpr id && id.name.equals(name);
			boolean isSquareLhs = !isLinearLhs && bin.left instanceof Node.BinaryExpr mul && mul.op == TokenType.STAR
			                      && mul.left instanceof Node.IdentifierExpr ml && ml.name.equals(name)
			                      && mul.right instanceof Node.IdentifierExpr mr && mr.name.equals(name);
			if (isLinearLhs || isSquareLhs) {
				boolean boundOk = false;
				if (bin.right instanceof Node.LiteralExpr lit && lit.value instanceof Number num) {
					double v = num.doubleValue();
					double maxLit = (requireSquareSafe && isLinearLhs) ? 31_622 : 1_000_000_000;
					if (v >= 0 && v <= maxLit) boundOk = true;
				} else if (!requireSquareSafe && bin.right instanceof Node.MemberAccessExpr mem && "length".equals(mem.property)) {
					boundOk = true;
				} else if (ctx != null && bin.right instanceof Node.IdentifierExpr bid && !bid.name.equals(name)
				           && !ctx.capturedVars.contains(bid.name)) {
					if (isBoundedIntLoopVar(bid.name, ctx, false, false)) {
						// Literal-bounded loop var stays <= 1e9 unless its own upper bound is .length (which can exceed 1e9)
						boundOk = !requireSquareSafe || isBoundedBySmallIntLiteral(bid.name, ctx);
					} else if (!requireSquareSafe && (bin.op == TokenType.LT || isSquareLhs)) {
						LocalVar bv = ctx.getLocal(bid.name);
						VarType  bt = (bv != null) ? bv.type : ctx.preInferredTypes.get(bid.name);
						if (bt == VarType.INT && (bv != null || ctx.preInferredTypes.containsKey(bid.name))) {
							boundOk = true;
						}
					}
				}
				if (boundOk) {
					if (f.update instanceof Node.UnaryExpr un && (un.op == TokenType.PLUS_PLUS)
					    && un.expr instanceof Node.IdentifierExpr uid && uid.name.equals(name)) {
						return !hasAssignmentTo(name, f.condition) && !hasAssignmentTo(name, f.body);
					}
				}
			}
		}
		return false;
	}

	/** Checks that all bounded loops for {@code name} use explicit <= 1e9 numeric literal bounds (not .length). */
	private static boolean isBoundedBySmallIntLiteral(String name, CompileContext ctx) {
		if (ctx == null || ctx.rootNode == null || ctx.capturedVars.contains(name)) return false;
		if (!ctx.preInferredTypes.containsKey(name) && ctx.getLocal(name) == null) return false;
		Set<Node.ForStmt> strictLoops = new HashSet<>();
		collectBoundedForLoops(name, ctx.rootNode, null, false, strictLoops);
		if (strictLoops.isEmpty() || hasWriteOutsideBoundedLoopHeaders(name, ctx.rootNode, strictLoops)) return false;
		for (Node.ForStmt f : strictLoops) {
			if (!(f.condition instanceof Node.BinaryExpr bin) || !(bin.right instanceof Node.LiteralExpr lit)
			    || !(lit.value instanceof Number num) || num.doubleValue() > 1_000_000_000) {
				return false;
			}
		}
		return true;
	}

	private static boolean isSafeIntSquareExpr(Node node, CompileContext ctx) {
		if (node instanceof Node.BinaryExpr mul && mul.op == TokenType.STAR
		    && mul.left instanceof Node.IdentifierExpr ml && mul.right instanceof Node.IdentifierExpr mr
		    && ml.name.equals(mr.name)) {
			return inferVarType(ml, ctx) == VarType.INT && isSafeIntSquareLoopVar(ml.name, ctx);
		}
		return false;
	}

	private static void compileIntOrSafeSquare(Node node, CompileContext ctx) {
		if (isSafeIntSquareExpr(node, ctx)) {
			Node.BinaryExpr mul = (Node.BinaryExpr) node;
			compileNodeAsInt(mul.left, ctx);
			ctx.mv.visitInsn(Opcodes.DUP);
			ctx.mv.visitInsn(Opcodes.IMUL);
		} else {
			compileNodeAsInt(node, ctx);
		}
	}

	private static boolean hasAssignmentTo(String name, Node node) {
		if (node == null) return false;
		if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) return true;
		}
		if (node instanceof Node.UnaryExpr un) {
			if ((un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)
			    && un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				return true;
			}
		}
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && hasAssignmentTo(name, child)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	/**
	 * 若变量 name（非 var/let 捕获）只作为 {@code for (var name = init; ...)} 的循环变量出现（可以出现
	 * <b>多个互不嵌套的同级循环</b>，例如 DeltaBlue {@code Planner.removePropagateFrom} 里两段共用
	 * {@code var i} 的循环），且每个 init 都是数值表达式、自身不引用 name，则其首次读取必定发生在初始化
	 * 之后，可直接按 init 推断原始类型。
	 *
	 * <p>P36：旧实现只允许"整函数仅一个 for 循环声明该变量"，第二个同级循环一出现就整条失效，导致循环变量
	 * 退化为 Object，循环自增变成 {@code JSOps.toDouble → dadd → Double.valueOf}（DeltaBlue 实测单个函数
	 * 4 处装箱、分配 +6.1%）。多循环共用同名变量在 JVM 局部变量槽上是同一个槽，只要各处都是数值语义即可
	 * 安全特化；嵌套声明（内层循环再次 `var` 同名变量）与循环外使用仍然保守回退。
	 */
	private static boolean isLoopOnlyNumericVar(String name, Node root, CompileContext ctx) {
		if (root == null || name == null) return false;
		if (ctx != null && ctx.capturedVars.contains(name)) return false;
		int[]     loops = new int[1];
		boolean[] valid = new boolean[]{true};
		scanLoopOnlyNumericVar(name, root, null, loops, valid, ctx);
		return valid[0] && loops[0] >= 1;
	}

	private static void scanLoopOnlyNumericVar(String name, Node node, Node.ForStmt currentLoop,
	                                           int[] loops, boolean[] valid, CompileContext ctx) {
		if (!valid[0] || node == null) return;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return;
		}
		if (node instanceof Node.ForStmt f && f.init instanceof Node.VarDecl vd && vd.name.equals(name) && vd.init != null) {
			if (currentLoop != null || containsIdentOrDecl(vd.init, name)) {
				valid[0] = false;
				return;
			}
			VarType initType = inferVarType(vd.init, ctx);
			if (initType != VarType.INT && initType != VarType.DOUBLE && initType != VarType.LONG
			    && !isNumericExpr(vd.init)) {
				valid[0] = false;
				return;
			}
			loops[0]++;
			scanLoopOnlyNumericVar(name, f.condition, f, loops, valid, ctx);
			scanLoopOnlyNumericVar(name, f.update, f, loops, valid, ctx);
			scanLoopOnlyNumericVar(name, f.body, f, loops, valid, ctx);
			return;
		}
		if (currentLoop == null) {
			if ((node instanceof Node.IdentifierExpr id && id.name.equals(name))
			    || (node instanceof Node.VarDecl vd && vd.name.equals(name))
			    || (node instanceof Node.ForOfStmt fo && fo.varName.equals(name))
			    || (node instanceof Node.ForInStmt fi && fi.varName.equals(name))) {
				valid[0] = false;
				return;
			}
			if (node instanceof Node.AssignExpr assign && assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				valid[0] = false;
				return;
			}
			if (node instanceof Node.UnaryExpr un && (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)
			    && un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				valid[0] = false;
				return;
			}
		} else if (node instanceof Node.VarDecl vd && vd.name.equals(name)) {
			// 循环体内重复声明同名变量时保守回退
			valid[0] = false;
			return;
		}
		forEachChildNode(node, child -> scanLoopOnlyNumericVar(name, child, currentLoop, loops, valid, ctx));
	}

	private static boolean containsIdentOrDecl(Node node, String name) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) return false;
		if (node instanceof Node.IdentifierExpr id && id.name.equals(name)) return true;
		if (node instanceof Node.VarDecl vd && vd.name.equals(name)) return true;
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && containsIdentOrDecl(child, name)) found[0] = true;
		});
		return found[0];
	}

	private static boolean isZeroLiteral(Node node) {
		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				return num.doubleValue() == 0.0;
			}
		}
		return false;
	}

	private static boolean isLiteralNull(Node node) {
		return node instanceof Node.LiteralExpr lit && lit.value == null;
	}

	private static boolean isLiteralUndefined(Node node) {
		return node instanceof Node.LiteralExpr lit && lit.value == JSUndefined.INSTANCE;
	}

	private static boolean isLiteralBoolean(Node node) {
		return node instanceof Node.LiteralExpr lit && lit.value instanceof Boolean;
	}

	private static boolean isLiteralNumber(Node node) {
		return node instanceof Node.LiteralExpr lit && lit.value instanceof Number;
	}

	private static boolean isLiteralString(Node node) {
		return node instanceof Node.LiteralExpr lit && lit.value instanceof String;
	}

	private static void pushDouble(MethodVisitor mv, double dVal) {
		if (dVal == 0.0 && Double.doubleToRawLongBits(dVal) == Double.doubleToRawLongBits(+0.0)) { // -0.0不行
			mv.visitInsn(Opcodes.DCONST_0);
		} else if (dVal == 1.0) {
			mv.visitInsn(Opcodes.DCONST_1);
		} else {
			mv.visitLdcInsn(dVal);
		}
	}

	private static void pushInt(MethodVisitor mv, int iVal) {
		if (iVal == -1) {
			mv.visitInsn(Opcodes.ICONST_M1);
		} else if (iVal >= 0 && iVal <= 5) {
			mv.visitInsn(Opcodes.ICONST_0 + iVal);
		} else if (iVal >= Byte.MIN_VALUE && iVal <= Byte.MAX_VALUE) {
			mv.visitIntInsn(Opcodes.BIPUSH, iVal);
		} else if (iVal >= Short.MIN_VALUE && iVal <= Short.MAX_VALUE) {
			mv.visitIntInsn(Opcodes.SIPUSH, iVal);
		} else {
			mv.visitLdcInsn(iVal);
		}
	}

	private static void pushLong(MethodVisitor mv, long lVal) {
		if (lVal == 0L) {
			mv.visitInsn(Opcodes.LCONST_0);
		} else if (lVal == 1L) {
			mv.visitInsn(Opcodes.LCONST_1);
		} else {
			mv.visitLdcInsn(lVal);
		}
	}

	private static void pushBoolean(MethodVisitor mv, boolean b) {
		mv.visitFieldInsn(Opcodes.GETSTATIC, "java/lang/Boolean", b ? "TRUE" : "FALSE", "Ljava/lang/Boolean;");
	}

	private static void boxDouble(MethodVisitor mv) {
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
	}

	private static void boxBoolean(MethodVisitor mv) {
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
	}

	private static void boxInt(MethodVisitor mv) {
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
	}

	private static void boxLong(MethodVisitor mv) {
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false);
	}

	private static void loadGlobal(MethodVisitor mv, String name) {
		int slot = JSContext.getGlobalSlot(name);
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		pushInt(mv, slot);
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "getSlot", "(I)Ljava/lang/Object;", false);
	}

	private static void loadCurrentScope(CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (ctx.scopeSlot >= 0) {
			mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
		} else if (ctx.isFunction) {
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitFieldInsn(Opcodes.GETFIELD, ctx.className, "scope", "L" + IN_JSObject + ";");
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}
	}

	private static void emitCreateChildScope(int parentScopeSlot, int destScopeSlot, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (parentScopeSlot >= 0) {
			mv.visitVarInsn(Opcodes.ALOAD, parentScopeSlot);
		} else if (ctx.isFunction) {
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitFieldInsn(Opcodes.GETFIELD, ctx.className, "scope", "L" + IN_JSObject + ";");
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createScope", "(L" + IN_JSObject + ";)L" + IN_JSObject + ";", false);
		mv.visitVarInsn(Opcodes.ASTORE, destScopeSlot);
	}

	private static void loadIdentifier(CompileContext ctx, String name) {
		MethodVisitor mv = ctx.mv;
		if (ctx.isFunction || ctx.scopeSlot >= 0) {
			loadCurrentScope(ctx);
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitInvokeDynamicInsn(
			 "getScopeOrGlobal",
			 "(L" + IN_JSObject + ";L" + IN_JSContext + ";)Ljava/lang/Object;",
			 BSM_GET_SCOPE_OR_GLOBAL,
			 name,
			 JSContext.getGlobalSlot(name)
			);
		} else {
			loadGlobal(mv, name);
		}
	}

	private static void instantiateFunction(CompileContext ctx, String funcClass) {
		MethodVisitor mv = ctx.mv;
		mv.visitTypeInsn(Opcodes.NEW, funcClass);
		mv.visitInsn(Opcodes.DUP);
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		loadCurrentScope(ctx);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, funcClass, "<init>", "(L" + IN_JSContext + ";L" + IN_JSObject + ";)V", false);
	}

	private static void instantiateFunction(MethodVisitor mv, String funcClass) {
		mv.visitTypeInsn(Opcodes.NEW, funcClass);
		mv.visitInsn(Opcodes.DUP);
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		mv.visitInsn(Opcodes.ACONST_NULL);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, funcClass, "<init>", "(L" + IN_JSContext + ";L" + IN_JSObject + ";)V", false);
	}

	private static void emitLineNumber(Node node, CompileContext ctx) {
		if (node != null && node.line > 0 && node.line != ctx.lastLineNumber) {
			Label label = new Label();
			ctx.mv.visitLabel(label);
			ctx.mv.visitLineNumber(node.line, label);
			ctx.lastLineNumber = node.line;
		}
	}

	private static void compileNode(Node node, CompileContext ctx, boolean needResult) {
		emitLineNumber(node, ctx);
		MethodVisitor mv = ctx.mv;

		if (node instanceof VarDecl varDecl) {
			compileVarDecl(varDecl, ctx, needResult);
		} else if (node instanceof ExprStmt exprStmt) {
			compileNode(exprStmt.expr, ctx, false);
		} else if (node instanceof BlockStmt blockStmt) {
			if (blockStmt.isLexicalScope && hasCapturedDirectLexicalDecls(blockStmt, ctx)) {
				int     prevScopeSlot     = ctx.scopeSlot;
				boolean prevInLexical     = ctx.inLexicalBlock;
				int     blockScopeSlot    = ctx.allocTempSlot();
				emitCreateChildScope(prevScopeSlot, blockScopeSlot, ctx);
				ctx.scopeSlot = blockScopeSlot;
				ctx.inLexicalBlock = true;
				try {
					for (Node s : blockStmt.statements) {
						compileNode(s, ctx, false);
					}
				} finally {
					ctx.scopeSlot = prevScopeSlot;
					ctx.inLexicalBlock = prevInLexical;
				}
			} else {
				for (Node s : blockStmt.statements) {
					compileNode(s, ctx, false);
				}
			}
		} else if (node instanceof IfStmt ifStmt) {
			compileIf(ifStmt, ctx);
		} else if (node instanceof WhileStmt whileStmt) {
			compileWhile(whileStmt, ctx);
		} else if (node instanceof ForStmt forStmt) {
			compileFor(forStmt, ctx);
		} else if (node instanceof ForOfStmt forOf) {
			compileIteratorLoop(forOf.iterable, "toIterator", forOf.varName, forOf.isDeclaration, forOf.declKind, forOf.body, ctx);
		} else if (node instanceof ForInStmt forIn) {
			compileIteratorLoop(forIn.object, "toKeyIterator", forIn.varName, forIn.isDeclaration, forIn.declKind, forIn.body, ctx);
		} else if (node instanceof DoWhileStmt doWhile) {
			compileDoWhile(doWhile, ctx);
		} else if (node instanceof ThrowStmt throwStmt) {
			compileNode(throwStmt.expr, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwValue", "(Ljava/lang/Object;)Ljava/lang/RuntimeException;", false);
			mv.visitInsn(Opcodes.ATHROW);
		} else if (node instanceof TryStmt tryStmt) {
			compileTry(tryStmt, ctx);
		} else if (node instanceof SwitchStmt switchStmt) {
			compileSwitch(switchStmt, ctx);
		} else if (node instanceof BreakStmt) {
			JumpTarget target = ctx.breakTargets.peek();
			if (target != null) emitJumpToTarget(target, ctx);
		} else if (node instanceof ContinueStmt) {
			JumpTarget target = ctx.continueTargets.peek();
			if (target != null) emitJumpToTarget(target, ctx);
		} else if (node instanceof ReturnStmt returnStmt) {
			compileReturn(returnStmt, ctx);
		} else if (node instanceof LiteralExpr lit) {
			if (needResult) compileLiteral(lit, mv);
		} else if (node instanceof IdentifierExpr ident) {
			if (needResult) compileIdentifier(ident, ctx);
		} else if (node instanceof AssignExpr assign) {
			compileAssign(assign, ctx, needResult);
		} else if (node instanceof MemberAccessExpr member) {
			compileMemberAccess(member, ctx, needResult);
		} else if (node instanceof IndexAccessExpr idxAccess) {
			compileIndexAccess(idxAccess, ctx, needResult);
		} else if (node instanceof TernaryExpr ternary) {
			compileTernary(ternary, ctx, needResult);
		} else if (node instanceof BinaryExpr bin) {
			compileBinary(bin, ctx, needResult);
		} else if (node instanceof UnaryExpr un) {
			compileUnary(un, ctx, needResult);
		} else if (node instanceof TypeOfExpr typeOf) {
			compileTypeOf(typeOf, ctx, needResult);
		} else if (node instanceof VoidExpr voidExpr) {
			compileNode(voidExpr.expr, ctx, false);
			if (needResult) visitUndefined(mv);
		} else if (node instanceof CallExpr call) {
			compileCall(call, ctx, needResult);
		} else if (node instanceof NewExpr newExpr) {
			compileNew(newExpr, ctx, needResult);
		} else if (node instanceof ObjectLiteralExpr objLit) {
			compileObjectLiteral(objLit, ctx, needResult);
		} else if (node instanceof ArrayLiteralExpr arrLit) {
			compileArrayLiteral(arrLit, ctx, needResult);
		} else if (node instanceof SpreadExpr se) {
			compileNode(se.expr, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "spread", "(Ljava/lang/Object;)L" + IN_JSOps + "$SpreadArg;", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
		} else if (node instanceof RegExpLiteral regLit) {
			compileRegExp(regLit, ctx, needResult);
		} else if (node instanceof FunctionExpr funcExpr) {
			compileFunctionExpr(funcExpr, ctx, needResult);
		} else if (node instanceof FunctionDecl funcDecl) {
			compileFunctionDecl(funcDecl, ctx, needResult);
		} else if (node instanceof ClassDecl classDecl) {
			compileClassDecl(classDecl, ctx, needResult);
		} else if (node instanceof SuperExpr superExpr) {
			if (needResult) {
				compileIdentifier(new IdentifierExpr("this", superExpr.line, superExpr.column), ctx);
			}
		} else if (node instanceof AwaitExpr awaitExpr) {
			compileAwaitExpr(awaitExpr, ctx, needResult);
		} else if (node instanceof DynamicImportExpr dynImport) {
			compileDynamicImport(dynImport, ctx, needResult);
		}
	}

	private static void compileDynamicImport(Node.DynamicImportExpr dynImport, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx (always in slot 1)
		compileNode(dynImport.specifier, ctx, true);
		LocalVar dirVar = ctx.getLocal("__dirname");
		if (dirVar != null) {
			mv.visitVarInsn(Opcodes.ALOAD, dirVar.slot);
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "importDynamic", "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;)Lhope/magic/js/runtime/JSPromise;", false);
		if (!needResult) {
			mv.visitInsn(Opcodes.POP);
		}
	}

	private static void compileAwaitExpr(Node.AwaitExpr awaitExpr, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		compileNode(awaitExpr.expr, ctx, true);
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx (always in slot 1)
		mv.visitInsn(Opcodes.SWAP);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, "hope/magic/js/runtime/JSPromise", "await", "(Lhope/magic/js/runtime/JSContext;Ljava/lang/Object;)Ljava/lang/Object;", false);
		if (!needResult) {
			mv.visitInsn(Opcodes.POP);
		}
	}

	private static void compileVarDecl(Node.VarDecl varDecl, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (ctx.capturedVars.contains(varDecl.name)) {
			boolean ownScopeBinding = ctx.scopeSlot >= 0 && (varDecl.kind != Node.VarDecl.VarKind.VAR || !ctx.inLexicalBlock);
			if (ownScopeBinding) {
				if (varDecl.init != null || varDecl.kind != Node.VarDecl.VarKind.VAR || ctx.inLexicalBlock) {
					mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					mv.visitLdcInsn(varDecl.name);
					if (varDecl.init != null) {
						compileNode(varDecl.init, ctx, true);
					} else {
						visitUndefined(mv);
					}
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
				}
			} else if (varDecl.init != null) {
				if (ctx.isFunction || ctx.scopeSlot >= 0) {
					int valSlot = ctx.allocTempSlot();
					compileNode(varDecl.init, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, valSlot);
					storeScopeOrGlobalVar(varDecl.name, valSlot, ctx);
				} else {
					int slot = JSContext.getGlobalSlot(varDecl.name);
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					pushInt(mv, slot);
					compileNode(varDecl.init, ctx, true);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
				}
			}
			if (needResult) visitUndefined(mv);
			return;
		}
		VarType  type = preInferVarType(varDecl, ctx);
		LocalVar var  = ctx.declareLocal(varDecl.name, type);
		if (!ctx.isFunction && !varDecl.name.startsWith("$blk_")) {
			ctx.uncapturedTopLevelVars.add(varDecl.name);
		}
		if (varDecl.init != null) {
			if (var.isInt()) {
				compileNodeAsInt(varDecl.init, ctx);
				mv.visitVarInsn(Opcodes.ISTORE, var.slot);
			} else if (var.isLong()) {
				compileNodeAsLong(varDecl.init, ctx);
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
			} else if (var.isDouble()) {
				compileNodeAsDouble(varDecl.init, ctx);
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
			} else {
				compileNode(varDecl.init, ctx, true);
				LocalVar guardVar = ctx.numericArrayGuardVars.get(varDecl.name);
				if (guardVar != null) {
					mv.visitInsn(Opcodes.DUP);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "isPureEmptyOrDoubleJSArray", "(Ljava/lang/Object;)Z", false);
					mv.visitVarInsn(Opcodes.ISTORE, guardVar.slot);
				}
				mv.visitVarInsn(Opcodes.ASTORE, var.slot);
			}
		} else if (varDecl.kind != Node.VarDecl.VarKind.VAR) {
			// Reset uninitialized `let` binding on each block/loop entry
			if (var.isInt()) {
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitVarInsn(Opcodes.ISTORE, var.slot);
			} else if (var.isLong()) {
				mv.visitInsn(Opcodes.LCONST_0);
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
			} else if (var.isDouble()) {
				mv.visitInsn(Opcodes.DCONST_0);
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
			} else {
				visitUndefined(mv);
				mv.visitVarInsn(Opcodes.ASTORE, var.slot);
			}
		}
		if (needResult) visitUndefined(mv);
	}

	private static void compileIf(Node.IfStmt ifStmt, CompileContext ctx) {
		MethodVisitor mv        = ctx.mv;
		Label         elseLabel = new Label();
		Label         endLabel  = new Label();

		compileConditionJumpTo(ifStmt.condition, ctx, elseLabel, false);

		compileNode(ifStmt.thenBranch, ctx, false);
		if (ifStmt.elseBranch != null) {
			mv.visitJumpInsn(Opcodes.GOTO, endLabel);
			mv.visitLabel(elseLabel);
			compileNode(ifStmt.elseBranch, ctx, false);
			mv.visitLabel(endLabel);
		} else {
			mv.visitLabel(elseLabel);
		}
	}

	private static Set<String> findHoistableLoopInvariants(Node body, Node cond, Node update, CompileContext ctx) {
		if (!ENABLE_LOOP_INVARIANT_HOISTING) {
			return Collections.emptySet();
		}
		Set<String> reads          = new LinkedHashSet<>();
		Set<String> writes         = new HashSet<>();
		boolean[]   hasSideEffects = new boolean[1];

		collectLoopIdentAccess(body, reads, writes, hasSideEffects, ctx);
		if (cond != null) collectLoopIdentAccess(cond, reads, writes, hasSideEffects, ctx);
		if (update != null) collectLoopIdentAccess(update, reads, writes, hasSideEffects, ctx);

		if (hasSideEffects[0]) {
			return Collections.emptySet();
		}

		Set<String> hoistable = new LinkedHashSet<>();
		for (String name : reads) {
			if (!writes.contains(name)
			    && !isSpecialGlobalOrBuiltin(name)
			    && ctx.getLocal(name) == null) {
				hoistable.add(name);
			}
		}
		return hoistable;
	}

	private static boolean isSafeNonObjectValue(Node node, CompileContext ctx) {
		if (node == null) return true;
		if (inferVarType(node, ctx) != VarType.OBJECT) return true;
		if (node instanceof Node.LiteralExpr lit) {
			Object v = lit.value;
			return v == null || v == JSUndefined.INSTANCE || v instanceof Number || v instanceof String || v instanceof Boolean;
		}
		if (node instanceof Node.TypeOfExpr || node instanceof Node.VoidExpr) return true;
		if (node instanceof Node.UnaryExpr un && un.op == TokenType.NOT) return true;
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op = bin.op;
			if (op == TokenType.LT || op == TokenType.LTE || op == TokenType.GT || op == TokenType.GTE
			    || op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) {
				return true;
			}
			if (op == TokenType.AND || op == TokenType.OR) {
				return isSafeNonObjectValue(bin.left, ctx) && isSafeNonObjectValue(bin.right, ctx);
			}
		}
		return false;
	}

	private static void collectLoopIdentAccess(Node node, Set<String> reads, Set<String> writes,
	                                           boolean[] hasSideEffects, CompileContext ctx) {
		if (node == null || hasSideEffects[0]) return;

		if (node instanceof Node.IdentifierExpr ident) {
			reads.add(ident.name);
			return;
		}
		if (node instanceof Node.MemberAccessExpr || node instanceof Node.IndexAccessExpr) {
			// Property / index access can invoke getters or key.toString()/valueOf() traps
			hasSideEffects[0] = true;
			return;
		}
		if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr targetIdent) {
				writes.add(targetIdent.name);
				if (assign.op != TokenType.ASSIGN
				    && (!isSafeNonObjectValue(assign.target, ctx) || !isSafeNonObjectValue(assign.value, ctx))) {
					// Compound assignment on objects can invoke valueOf()/toString()
					hasSideEffects[0] = true;
					return;
				}
			} else {
				hasSideEffects[0] = true;
				return;
			}
			collectLoopIdentAccess(assign.value, reads, writes, hasSideEffects, ctx);
			return;
		}
		if (node instanceof Node.UnaryExpr un) {
			if (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS) {
				if (un.expr instanceof Node.IdentifierExpr targetIdent && isSafeNonObjectValue(un.expr, ctx)) {
					writes.add(targetIdent.name);
					reads.add(targetIdent.name);
					return;
				}
				hasSideEffects[0] = true;
				return;
			}
			if ((un.op == TokenType.PLUS || un.op == TokenType.MINUS || un.op == TokenType.BIT_NOT)
			    && !isSafeNonObjectValue(un.expr, ctx)) {
				hasSideEffects[0] = true;
				return;
			}
			collectLoopIdentAccess(un.expr, reads, writes, hasSideEffects, ctx);
			return;
		}
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op = bin.op;
			if (op == TokenType.IN || op == TokenType.INSTANCEOF) {
				hasSideEffects[0] = true;
				return;
			}
			if (op != TokenType.EQ_EQ && op != TokenType.NOT_EQ_EQ && op != TokenType.AND && op != TokenType.OR) {
				if (!isSafeNonObjectValue(bin.left, ctx) || !isSafeNonObjectValue(bin.right, ctx)) {
					// Arithmetic / relational / loose-equality on objects can invoke valueOf()/toString()
					hasSideEffects[0] = true;
					return;
				}
			}
			collectLoopIdentAccess(bin.left, reads, writes, hasSideEffects, ctx);
			collectLoopIdentAccess(bin.right, reads, writes, hasSideEffects, ctx);
			return;
		}
		if (node instanceof Node.VarDecl decl) {
			writes.add(decl.name);
			if (decl.init != null) {
				collectLoopIdentAccess(decl.init, reads, writes, hasSideEffects, ctx);
			}
			return;
		}
		if (node instanceof Node.ForInStmt || node instanceof Node.ForOfStmt) {
			hasSideEffects[0] = true;
			return;
		}
		if (node instanceof Node.ObjectLiteralExpr obj) {
			for (Node.ObjectLiteralExpr.Entry e : obj.entries) {
				if (e.isComputed() || e.kind() != Node.PropertyKind.NORMAL) {
					hasSideEffects[0] = true;
					return;
				}
				collectLoopIdentAccess(e.value(), reads, writes, hasSideEffects, ctx);
			}
			return;
		}
		if (node instanceof Node.CallExpr call) {
			if (!isMathShadowed(ctx)
			    && call.callee instanceof Node.MemberAccessExpr mem
			    && mem.target instanceof Node.IdentifierExpr target
			    && "Math".equals(target.name)) {
				for (Node arg : call.arguments) {
					if (!isSafeNonObjectValue(arg, ctx)) {
						hasSideEffects[0] = true;
						return;
					}
					collectLoopIdentAccess(arg, reads, writes, hasSideEffects, ctx);
				}
				return;
			}
			hasSideEffects[0] = true;
			return;
		}
		if (node instanceof Node.NewExpr || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr
		    || node instanceof Node.ClassDecl || node instanceof Node.AwaitExpr || node instanceof Node.DynamicImportExpr) {
			hasSideEffects[0] = true;
			return;
		}

		forEachChildNode(node, child -> collectLoopIdentAccess(child, reads, writes, hasSideEffects, ctx));
	}

	private static boolean isSpecialGlobalOrBuiltin(String name) {
		return "this".equals(name) || "arguments".equals(name)
		       || "NaN".equals(name) || "undefined".equals(name) || "Infinity".equals(name)
		       || "Math".equals(name) || "globalThis".equals(name) || "window".equals(name) || "global".equals(name);
	}

	private static Map<String, LocalVar> hoistLoopInvariants(Set<String> hoistable, CompileContext ctx) {
		if (hoistable.isEmpty()) return Collections.emptyMap();
		Map<String, LocalVar> hoistedMap = new LinkedHashMap<>();
		for (String name : hoistable) {
			LocalVar var = ctx.declareLocal("$hoist_" + name + "_" + (++ctx.tempVarCounter), VarType.OBJECT);
			loadIdentifier(ctx, name);
			ctx.mv.visitVarInsn(Opcodes.ASTORE, var.slot);
			hoistedMap.put(name, var);
			ctx.locals.put(name, var);
		}
		return hoistedMap;
	}

	private static void cleanupHoistedLoopInvariants(Map<String, LocalVar> hoistedMap, CompileContext ctx) {
		for (String name : hoistedMap.keySet()) {
			ctx.locals.remove(name);
		}
	}

	private static void emitJumpToTarget(JumpTarget target, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (ctx.activeFinallyBlocks.size() > target.finallyDepth()) {
			TryFinallyFrame inner = ctx.activeFinallyBlocks.peek();
			int code = inner.registerJumpTarget(target);
			pushInt(mv, code);
			mv.visitVarInsn(Opcodes.ISTORE, inner.modeSlot);
			mv.visitJumpInsn(Opcodes.GOTO, inner.finallyEntry);
		} else {
			mv.visitJumpInsn(Opcodes.GOTO, target.label());
		}
	}

	private static void compileWhile(Node.WhileStmt whileStmt, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;

		Set<String>           hoistable  = findHoistableLoopInvariants(whileStmt.body, whileStmt.condition, null, ctx);
		Map<String, LocalVar> hoistedMap = hoistLoopInvariants(hoistable, ctx);

		Label loopCond = new Label();
		Label loopBody = new Label();
		Label loopEnd  = new Label();

		int finDepth = ctx.activeFinallyBlocks.size();
		ctx.breakTargets.push(new JumpTarget(loopEnd, finDepth));
		ctx.continueTargets.push(new JumpTarget(loopCond, finDepth));

		mv.visitJumpInsn(Opcodes.GOTO, loopCond);

		mv.visitLabel(loopBody);
		compileNode(whileStmt.body, ctx, false);

		mv.visitLabel(loopCond);
		compileConditionJumpTo(whileStmt.condition, ctx, loopBody, true);

		mv.visitLabel(loopEnd);
		ctx.breakTargets.pop();
		ctx.continueTargets.pop();

		cleanupHoistedLoopInvariants(hoistedMap, ctx);
	}

	/** P37：循环回边计数开关（-Dmagic.js.feedback.loops=true）。关闭时不发射任何字节码。 */
	static final boolean LOOP_FEEDBACK = Boolean.getBoolean("magic.js.feedback.loops");
	private static final String IN_FEEDBACK = "hope/magic/js/runtime/Feedback";

	/** P37：函数入口调用计数开关（-Dmagic.js.feedback.funcs=true）。关闭时不发射字节码。 */
	static final boolean FN_FEEDBACK = Boolean.getBoolean("magic.js.feedback.funcs");

	private static void emitFuncHit(MethodVisitor mv, String functionName, int line) {
		if (!FN_FEEDBACK) return;
		int id = hope.magic.js.runtime.Feedback.newFuncId(functionName, line);
		mv.visitLdcInsn(id);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_FEEDBACK, "fnHit", "(I)V", false);
	}

	/** 在循环回边发射 Feedback.loopHit(id)，返回该循环的 id（关闭时返回 -1）。 */
	private static int emitLoopHit(CompileContext ctx, Node loopNode) {
		if (!LOOP_FEEDBACK) return -1;
		int line = (loopNode != null) ? loopNode.line : 0;
		int id = hope.magic.js.runtime.Feedback.newLoopId(
			ctx.functionName != null ? ctx.functionName : (ctx.isFunction ? "<anon>" : "<top>"), line);
		ctx.mv.visitLdcInsn(id);
		ctx.mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_FEEDBACK, "loopHit", "(I)V", false);
		return id;
	}

	private static void compileFor(Node.ForStmt forStmt, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		List<String> headerCapturedVars = collectCapturedLexicalForHeaderVars(forStmt.init, ctx);
		boolean hasPerIterScope = !headerCapturedVars.isEmpty();

		int     prevScopeSlot     = ctx.scopeSlot;
		boolean prevInLexical     = ctx.inLexicalBlock;
		int     iterScopeSlot     = -1;

		if (hasPerIterScope) {
			iterScopeSlot = ctx.allocTempSlot();
			emitCreateChildScope(prevScopeSlot, iterScopeSlot, ctx);
			ctx.scopeSlot = iterScopeSlot;
			ctx.inLexicalBlock = true;
		}

		try {
			if (forStmt.init != null) {
				compileNode(forStmt.init, ctx, false);
			}

			Set<String>           hoistable  = findHoistableLoopInvariants(forStmt.body, forStmt.condition, forStmt.update, ctx);
			Map<String, LocalVar> hoistedMap = hoistLoopInvariants(hoistable, ctx);

			Label loopCond   = new Label();
			Label loopBody   = new Label();
			Label loopUpdate = new Label();
			Label loopEnd    = new Label();

			int finDepth = ctx.activeFinallyBlocks.size();
			ctx.breakTargets.push(new JumpTarget(loopEnd, finDepth));
			ctx.continueTargets.push(new JumpTarget(loopUpdate, finDepth));

			if (forStmt.condition != null) {
				mv.visitJumpInsn(Opcodes.GOTO, loopCond);
			}

			mv.visitLabel(loopBody);
			compileNode(forStmt.body, ctx, false);

			mv.visitLabel(loopUpdate);
			emitLoopHit(ctx, forStmt);
			if (hasPerIterScope) {
				int nextScopeSlot = ctx.allocTempSlot();
				emitCreateChildScope(prevScopeSlot, nextScopeSlot, ctx);
				for (String hv : headerCapturedVars) {
					mv.visitVarInsn(Opcodes.ALOAD, nextScopeSlot);
					mv.visitLdcInsn(hv);
					mv.visitVarInsn(Opcodes.ALOAD, iterScopeSlot);
					mv.visitLdcInsn(hv);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "get", "(Ljava/lang/String;)Ljava/lang/Object;", false);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
				}
				mv.visitVarInsn(Opcodes.ALOAD, nextScopeSlot);
				mv.visitVarInsn(Opcodes.ASTORE, iterScopeSlot);
			}
			if (forStmt.update != null) {
				compileNode(forStmt.update, ctx, false);
			}

			if (forStmt.condition != null) {
				mv.visitLabel(loopCond);
				compileConditionJumpTo(forStmt.condition, ctx, loopBody, true);
			} else {
				mv.visitJumpInsn(Opcodes.GOTO, loopBody);
			}

			mv.visitLabel(loopEnd);
			ctx.breakTargets.pop();
			ctx.continueTargets.pop();

			cleanupHoistedLoopInvariants(hoistedMap, ctx);
		} finally {
			ctx.scopeSlot = prevScopeSlot;
			ctx.inLexicalBlock = prevInLexical;
		}
	}

	private static void storeScopeOrGlobalVar(String varName, int valSlot, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		int slot = JSContext.getGlobalSlot(varName);
		if (ctx.isFunction || ctx.scopeSlot >= 0) {
			loadCurrentScope(ctx);
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitLdcInsn(varName);
			pushInt(mv, slot);
			mv.visitVarInsn(Opcodes.ALOAD, valSlot);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "setScopeOrGlobal", "(L" + IN_JSObject + ";L" + IN_JSContext + ";Ljava/lang/String;ILjava/lang/Object;)V", false);
		} else {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			pushInt(mv, slot);
			mv.visitVarInsn(Opcodes.ALOAD, valSlot);
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
		}
	}

	private static void compileIteratorLoop(Node iterable, String iterMethod, String varName, boolean isDeclaration,
	                                        Node.VarDecl.VarKind declKind, Node body, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		// 编译可迭代对象表达式压入栈顶并转为统一 Iterator<?>
		if ("toIterator".equals(iterMethod)) {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx (always in slot 1)
			compileNode(iterable, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toIterator", "(Lhope/magic/js/runtime/JSContext;Ljava/lang/Object;)Ljava/util/Iterator;", false);
		} else {
			compileNode(iterable, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, iterMethod, "(Ljava/lang/Object;)Ljava/util/Iterator;", false);
		}

		// 分配局部变量槽位存放 Iterator
		LocalVar iterVar = ctx.declareLocal("$iter_" + (++ctx.tempVarCounter), VarType.OBJECT);
		mv.visitVarInsn(Opcodes.ASTORE, iterVar.slot);

		boolean  isCaptured      = ctx.capturedVars.contains(varName);
		boolean  hasPerIterScope = isDeclaration && declKind != null && declKind != Node.VarDecl.VarKind.VAR && isCaptured;
		LocalVar loopVar         = ctx.getLocal(varName);
		if (loopVar == null && !isCaptured && isDeclaration) {
			loopVar = ctx.declareLocal(varName, VarType.OBJECT);
		}

		int     prevScopeSlot = ctx.scopeSlot;
		boolean prevInLexical = ctx.inLexicalBlock;
		int     iterScopeSlot = -1;
		if (hasPerIterScope) {
			iterScopeSlot = ctx.allocTempSlot();
			mv.visitInsn(Opcodes.ACONST_NULL);
			mv.visitVarInsn(Opcodes.ASTORE, iterScopeSlot);
		}

		Label startLabel    = new Label();
		Label continueLabel = new Label();
		Label breakLabel    = new Label();

		int finDepth = ctx.activeFinallyBlocks.size();
		ctx.breakTargets.push(new JumpTarget(breakLabel, finDepth));
		ctx.continueTargets.push(new JumpTarget(continueLabel, finDepth));

		mv.visitLabel(startLabel);

		// 判断 iter.hasNext()
		mv.visitVarInsn(Opcodes.ALOAD, iterVar.slot);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "hasNext", "()Z", true);
		mv.visitJumpInsn(Opcodes.IFEQ, breakLabel);

		// 提取元素 var = iter.next()
		mv.visitVarInsn(Opcodes.ALOAD, iterVar.slot);
		mv.visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Iterator", "next", "()Ljava/lang/Object;", true);
		if (!isDeclaration && ctx.constVars.contains(varName)) {
			mv.visitLdcInsn(varName);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
			mv.visitInsn(Opcodes.POP);
		} else if (hasPerIterScope) {
			int tmpVal = ctx.allocTempSlot();
			mv.visitVarInsn(Opcodes.ASTORE, tmpVal);
			emitCreateChildScope(prevScopeSlot, iterScopeSlot, ctx);
			mv.visitVarInsn(Opcodes.ALOAD, iterScopeSlot);
			mv.visitLdcInsn(varName);
			mv.visitVarInsn(Opcodes.ALOAD, tmpVal);
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
		} else if (loopVar != null && !isCaptured) {
			if (loopVar.isInt()) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(Ljava/lang/Object;)I", false);
				mv.visitVarInsn(Opcodes.ISTORE, loopVar.slot);
			} else if (loopVar.isDouble()) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
				mv.visitVarInsn(Opcodes.DSTORE, loopVar.slot);
			} else if (loopVar.isLong()) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toLong", "(Ljava/lang/Object;)J", false);
				mv.visitVarInsn(Opcodes.LSTORE, loopVar.slot);
			} else {
				mv.visitVarInsn(Opcodes.ASTORE, loopVar.slot);
			}
		} else {
			int tmpVal = ctx.allocTempSlot();
			mv.visitVarInsn(Opcodes.ASTORE, tmpVal);
			storeScopeOrGlobalVar(varName, tmpVal, ctx);
		}

		// 编译循环体
		if (hasPerIterScope) {
			ctx.scopeSlot = iterScopeSlot;
			ctx.inLexicalBlock = true;
		}
		try {
			compileNode(body, ctx, false);
		} finally {
			if (hasPerIterScope) {
				ctx.scopeSlot = prevScopeSlot;
				ctx.inLexicalBlock = prevInLexical;
			}
		}

		mv.visitLabel(continueLabel);
		mv.visitJumpInsn(Opcodes.GOTO, startLabel);

		mv.visitLabel(breakLabel);

		ctx.breakTargets.pop();
		ctx.continueTargets.pop();
	}

	private static void compileDoWhile(Node.DoWhileStmt doWhile, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;

		Set<String>           hoistable  = findHoistableLoopInvariants(doWhile.body, doWhile.condition, null, ctx);
		Map<String, LocalVar> hoistedMap = hoistLoopInvariants(hoistable, ctx);

		Label startLabel    = new Label();
		Label continueLabel = new Label();
		Label endLabel      = new Label();

		int finDepth = ctx.activeFinallyBlocks.size();
		ctx.breakTargets.push(new JumpTarget(endLabel, finDepth));
		ctx.continueTargets.push(new JumpTarget(continueLabel, finDepth));

		mv.visitLabel(startLabel);
		compileNode(doWhile.body, ctx, false);

		mv.visitLabel(continueLabel);
		compileConditionJumpTo(doWhile.condition, ctx, startLabel, true);

		mv.visitLabel(endLabel);

		ctx.breakTargets.pop();
		ctx.continueTargets.pop();

		cleanupHoistedLoopInvariants(hoistedMap, ctx);
	}

	private static void compileTry(Node.TryStmt tryStmt, CompileContext ctx) {
		MethodVisitor  mv             = ctx.mv;
		TryCatchLabels labels         = ctx.tryCatchMap.get(tryStmt);
		Label          tryStart       = labels != null ? labels.tryStart() : new Label();
		Label          tryEnd         = labels != null ? labels.tryEnd() : new Label();
		Label          catchHandler   = labels != null ? labels.catchHandler() : new Label();
		Label          catchStart     = labels != null ? labels.catchStart() : new Label();
		Label          catchEnd       = labels != null ? labels.catchEnd() : new Label();
		Label          finallyHandler = labels != null ? labels.finallyHandler() : new Label();
		Label          afterTryCatch  = labels != null ? labels.afterTryCatch() : new Label();

		boolean hasCatch   = tryStmt.catchBlock != null;
		boolean hasFinally = tryStmt.finallyBlock != null;

		TryFinallyFrame frame  = null;
		int             exSlot = -1;
		if (hasFinally) {
			int modeSlot = ctx.allocTempSlot();
			exSlot = ctx.allocTempSlot();
			mv.visitInsn(Opcodes.ACONST_NULL);
			mv.visitVarInsn(Opcodes.ASTORE, exSlot);
			frame = new TryFinallyFrame(tryStmt.finallyBlock, modeSlot);
			ctx.activeFinallyBlocks.push(frame);
		}

		mv.visitLabel(tryStart);
		compileNode(tryStmt.tryBlock, ctx, false);
		mv.visitLabel(tryEnd);

		if (hasFinally) {
			mv.visitInsn(Opcodes.ICONST_0);
			mv.visitVarInsn(Opcodes.ISTORE, frame.modeSlot);
			mv.visitJumpInsn(Opcodes.GOTO, frame.finallyEntry);
		} else {
			mv.visitJumpInsn(Opcodes.GOTO, afterTryCatch);
		}

		if (hasCatch) {
			mv.visitLabel(catchHandler);
			mv.visitLabel(catchStart);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "unwrapException", "(Ljava/lang/Throwable;)Ljava/lang/Object;", false);
			if (tryStmt.catchParam != null) {
				if (ctx.capturedVars.contains(tryStmt.catchParam)) {
					int tmpEx = ctx.allocTempSlot();
					mv.visitVarInsn(Opcodes.ASTORE, tmpEx);
					storeScopeOrGlobalVar(tryStmt.catchParam, tmpEx, ctx);
				} else {
					LocalVar catchVar = ctx.getLocal(tryStmt.catchParam);
					if (catchVar == null) {
						catchVar = ctx.declareLocal(tryStmt.catchParam, VarType.OBJECT);
					}
					mv.visitVarInsn(Opcodes.ASTORE, catchVar.slot);
				}
			} else {
				mv.visitInsn(Opcodes.POP);
			}

			compileNode(tryStmt.catchBlock, ctx, false);
			mv.visitLabel(catchEnd);

			if (hasFinally) {
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitVarInsn(Opcodes.ISTORE, frame.modeSlot);
				mv.visitJumpInsn(Opcodes.GOTO, frame.finallyEntry);
			} else {
				mv.visitJumpInsn(Opcodes.GOTO, afterTryCatch);
			}
		}

		if (hasFinally) {
			mv.visitLabel(finallyHandler);
			mv.visitVarInsn(Opcodes.ASTORE, exSlot);
			mv.visitInsn(Opcodes.ICONST_1);
			mv.visitVarInsn(Opcodes.ISTORE, frame.modeSlot);

			ctx.activeFinallyBlocks.pop();
			mv.visitLabel(frame.finallyEntry);
			compileNode(tryStmt.finallyBlock, ctx, false);

			if (!frame.hasReturn && frame.jumpTargets.isEmpty()) {
				mv.visitVarInsn(Opcodes.ILOAD, frame.modeSlot);
				mv.visitJumpInsn(Opcodes.IFEQ, afterTryCatch);
				mv.visitVarInsn(Opcodes.ALOAD, exSlot);
				mv.visitInsn(Opcodes.ATHROW);
			} else {
				// mode == 0: normal completion
				mv.visitVarInsn(Opcodes.ILOAD, frame.modeSlot);
				mv.visitJumpInsn(Opcodes.IFEQ, afterTryCatch);

				// mode == 1: rethrow exception
				Label checkReturnOrJump = new Label();
				mv.visitVarInsn(Opcodes.ILOAD, frame.modeSlot);
				mv.visitInsn(Opcodes.ICONST_1);
				mv.visitJumpInsn(Opcodes.IF_ICMPNE, checkReturnOrJump);
				mv.visitVarInsn(Opcodes.ALOAD, exSlot);
				mv.visitInsn(Opcodes.ATHROW);
				mv.visitLabel(checkReturnOrJump);

				// mode == 2: return
				if (frame.hasReturn) {
					Label nextAfterRet = new Label();
					mv.visitVarInsn(Opcodes.ILOAD, frame.modeSlot);
					mv.visitInsn(Opcodes.ICONST_2);
					mv.visitJumpInsn(Opcodes.IF_ICMPNE, nextAfterRet);
					if (!ctx.activeFinallyBlocks.isEmpty()) {
						TryFinallyFrame outer = ctx.activeFinallyBlocks.peek();
						outer.hasReturn = true;
						mv.visitInsn(Opcodes.ICONST_2);
						mv.visitVarInsn(Opcodes.ISTORE, outer.modeSlot);
						mv.visitJumpInsn(Opcodes.GOTO, outer.finallyEntry);
					} else if (ctx.isDoubleSpecializedMethod) {
						mv.visitVarInsn(Opcodes.DLOAD, ctx.returnSlot);
						mv.visitInsn(Opcodes.DRETURN);
					} else {
						mv.visitVarInsn(Opcodes.ALOAD, ctx.returnSlot);
						mv.visitInsn(Opcodes.ARETURN);
					}
					mv.visitLabel(nextAfterRet);
				}

				// mode == 3 + i: break / continue jump targets
				for (int i = 0; i < frame.jumpTargets.size(); i++) {
					JumpTarget jt = frame.jumpTargets.get(i);
					Label nextTarget = new Label();
					mv.visitVarInsn(Opcodes.ILOAD, frame.modeSlot);
					pushInt(mv, 3 + i);
					mv.visitJumpInsn(Opcodes.IF_ICMPNE, nextTarget);
					emitJumpToTarget(jt, ctx);
					mv.visitLabel(nextTarget);
				}
			}
		}

		mv.visitLabel(afterTryCatch);
	}

	private static void compileSwitch(Node.SwitchStmt switchStmt, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		compileNode(switchStmt.discriminant, ctx, true);
		int discSlot = ctx.allocTempSlot();
		mv.visitVarInsn(Opcodes.ASTORE, discSlot);

		Label switchEnd = new Label();
		ctx.breakTargets.push(new JumpTarget(switchEnd, ctx.activeFinallyBlocks.size()));

		int     numCases   = switchStmt.cases.size();
		Label[] caseLabels = new Label[numCases];
		for (int i = 0; i < numCases; i++) caseLabels[i] = new Label();

		int defaultIndex = -1;

		for (int i = 0; i < numCases; i++) {
			Node.CaseClause clause = switchStmt.cases.get(i);
			if (clause.test == null) {
				defaultIndex = i;
			} else {
				mv.visitVarInsn(Opcodes.ALOAD, discSlot);
				compileNode(clause.test, ctx, true);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isStrictEq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
				mv.visitJumpInsn(Opcodes.IFNE, caseLabels[i]);
			}
		}

		if (defaultIndex >= 0) {
			mv.visitJumpInsn(Opcodes.GOTO, caseLabels[defaultIndex]);
		} else {
			mv.visitJumpInsn(Opcodes.GOTO, switchEnd);
		}

		for (int i = 0; i < numCases; i++) {
			Node.CaseClause clause = switchStmt.cases.get(i);
			mv.visitLabel(caseLabels[i]);
			for (Node stmt : clause.consequent) {
				compileNode(stmt, ctx, false);
			}
		}

		mv.visitLabel(switchEnd);
		ctx.breakTargets.pop();
	}

	private static void compileReturn(Node.ReturnStmt returnStmt, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (ctx.activeFinallyBlocks.isEmpty()) {
			if (ctx.isDoubleSpecializedMethod) {
				if (returnStmt.value != null) {
					compileNodeAsDouble(returnStmt.value, ctx);
				} else {
					mv.visitInsn(Opcodes.DCONST_0); // 0.0
				}
				mv.visitInsn(Opcodes.DRETURN);
				return;
			}
			if (returnStmt.value != null) {
				compileNode(returnStmt.value, ctx, true);
			} else {
				visitUndefined(mv);
			}
			mv.visitInsn(Opcodes.ARETURN);
			return;
		}

		TryFinallyFrame inner = ctx.activeFinallyBlocks.peek();
		inner.hasReturn = true;
		int retSlot = ctx.ensureReturnSlot(ctx.isDoubleSpecializedMethod);
		if (ctx.isDoubleSpecializedMethod) {
			if (returnStmt.value != null) {
				compileNodeAsDouble(returnStmt.value, ctx);
			} else {
				mv.visitInsn(Opcodes.DCONST_0);
			}
			mv.visitVarInsn(Opcodes.DSTORE, retSlot);
		} else {
			if (returnStmt.value != null) {
				compileNode(returnStmt.value, ctx, true);
			} else {
				visitUndefined(mv);
			}
			mv.visitVarInsn(Opcodes.ASTORE, retSlot);
		}
		mv.visitInsn(Opcodes.ICONST_2);
		mv.visitVarInsn(Opcodes.ISTORE, inner.modeSlot);
		mv.visitJumpInsn(Opcodes.GOTO, inner.finallyEntry);
	}

	private static void compileLiteral(Node.LiteralExpr lit, MethodVisitor mv) {
		Object val = lit.value;
		if (val == null) {
			mv.visitInsn(Opcodes.ACONST_NULL);
		} else if (val == JSUndefined.INSTANCE) {
			visitUndefined(mv);
		} else if (val instanceof Number num) {
			pushDouble(mv, num.doubleValue());
			boxDouble(mv);
		} else if (val instanceof String str) {
			mv.visitLdcInsn(str);
		} else if (val instanceof Boolean b) {
			pushBoolean(mv, b);
		}
	}

	private static void compileIdentifier(Node.IdentifierExpr ident, CompileContext ctx) {
		MethodVisitor mv   = ctx.mv;
		String        name = ident.name;
		LocalVar      var  = ctx.getLocal(name);
		if (var != null) {
			if (var.isInt()) {
				mv.visitVarInsn(Opcodes.ILOAD, var.slot);
				mv.visitInsn(Opcodes.I2D);
				boxDouble(mv);
			} else if (var.isLong()) {
				mv.visitVarInsn(Opcodes.LLOAD, var.slot);
				mv.visitInsn(Opcodes.L2D);
				boxDouble(mv);
			} else if (var.isDouble()) {
				mv.visitVarInsn(Opcodes.DLOAD, var.slot);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.ALOAD, var.slot);
			}
		} else {
			loadIdentifier(ctx, name);
		}
	}

	private static void compileIdentifierAs(Node.IdentifierExpr ident, CompileContext ctx, VarType targetType) {
		MethodVisitor mv  = ctx.mv;
		LocalVar      var = ctx.getLocal(ident.name);
		if (var != null) {
			if (targetType == VarType.INT) {
				if (var.isInt()) { mv.visitVarInsn(Opcodes.ILOAD, var.slot); } else if (var.isLong()) {
					mv.visitVarInsn(Opcodes.LLOAD, var.slot);
					mv.visitInsn(Opcodes.L2I);
				} else if (var.isDouble()) {
					mv.visitVarInsn(Opcodes.DLOAD, var.slot);
					// 这里不使用JSOps.toInt(D)而使用原生字节码来提高性能
					// 1. If $x$ is `NaN`, `+0`, `-0`, `+∞`, or `-∞`, return `+0`.
					// 2. Let $int$ be the mathematical value that is the same sign as $x$ and whose magnitude is $\lfloor |x| \rfloor$.
					// 3. Let $int32bit$ be $int \pmod{2^{32}}$.
					// 4. If $int32bit \ge 2^{31}$, return $int32bit - 2^{32}$; otherwise return $int32bit$.
					mv.visitInsn(Opcodes.D2L);
					mv.visitInsn(Opcodes.L2I);
				} else {
					mv.visitVarInsn(Opcodes.ALOAD, var.slot);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(Ljava/lang/Object;)I", false);
				}
			} else if (targetType == VarType.LONG) {
				if (var.isLong()) {
					mv.visitVarInsn(Opcodes.LLOAD, var.slot);
				} else if (var.isInt()) {
					mv.visitVarInsn(Opcodes.ILOAD, var.slot);
					mv.visitInsn(Opcodes.I2L);
				} else if (var.isDouble()) {
					mv.visitVarInsn(Opcodes.DLOAD, var.slot);
					mv.visitInsn(Opcodes.D2L);
				} else {
					mv.visitVarInsn(Opcodes.ALOAD, var.slot);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toLong", "(Ljava/lang/Object;)J", false);
				}
			} else {
				if (var.isDouble()) {
					mv.visitVarInsn(Opcodes.DLOAD, var.slot);
				} else if (var.isInt()) {
					mv.visitVarInsn(Opcodes.ILOAD, var.slot);
					mv.visitInsn(Opcodes.I2D);
				} else if (var.isLong()) {
					mv.visitVarInsn(Opcodes.LLOAD, var.slot);
					mv.visitInsn(Opcodes.L2D);
				} else {
					mv.visitVarInsn(Opcodes.ALOAD, var.slot);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
				}
			}
		} else {
			loadIdentifier(ctx, ident.name);
			if (targetType == VarType.INT) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(Ljava/lang/Object;)I", false);
			} else if (targetType == VarType.LONG) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toLong", "(Ljava/lang/Object;)J", false);
			} else {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
			}
		}
	}

	private static void storeAndResult(MethodVisitor mv, LocalVar var, boolean needResult, CompileContext ctx,
	                                   String varName) {
		if (var.isInt()) {
			if (needResult) {
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ISTORE, var.slot);
				mv.visitInsn(Opcodes.I2D);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.ISTORE, var.slot);
			}
		} else if (var.isLong()) {
			if (needResult) {
				mv.visitInsn(Opcodes.DUP2);
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
				mv.visitInsn(Opcodes.L2D);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
			}
		} else if (var.isDouble()) {
			if (needResult) {
				mv.visitInsn(Opcodes.DUP2);
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
			}
		} else {
			if (needResult) mv.visitInsn(Opcodes.DUP);
			mv.visitVarInsn(Opcodes.ASTORE, var.slot);
		}
	}

	private static int getIntCompoundOpcode(TokenType op) {
		return switch (op) {
			case PLUS_ASSIGN -> Opcodes.IADD;
			case MINUS_ASSIGN -> Opcodes.ISUB;
			case STAR_ASSIGN -> Opcodes.IMUL;
			case PERCENT_ASSIGN -> Opcodes.IREM;
			case BIT_AND_ASSIGN -> Opcodes.IAND;
			case BIT_OR_ASSIGN -> Opcodes.IOR;
			case BIT_XOR_ASSIGN -> Opcodes.IXOR;
			case SHL_ASSIGN -> Opcodes.ISHL;
			case SHR_ASSIGN -> Opcodes.ISHR;
			case USHR_ASSIGN -> Opcodes.IUSHR;
			default -> 0;
		};
	}

	private static int getLongCompoundOpcode(TokenType op) {
		return switch (op) {
			case PLUS_ASSIGN -> Opcodes.LADD;
			case MINUS_ASSIGN -> Opcodes.LSUB;
			case STAR_ASSIGN -> Opcodes.LMUL;
			case SLASH_ASSIGN -> Opcodes.LDIV;
			case PERCENT_ASSIGN -> Opcodes.LREM;
			case BIT_AND_ASSIGN -> Opcodes.LAND;
			case BIT_OR_ASSIGN -> Opcodes.LOR;
			case BIT_XOR_ASSIGN -> Opcodes.LXOR;
			default -> 0;
		};
	}

	private static void compileDoubleCompound(MethodVisitor mv, LocalVar var, Node.AssignExpr assign,
	                                          CompileContext ctx) {
		mv.visitVarInsn(Opcodes.DLOAD, var.slot);
		int dOpcode = switch (assign.op) {
			case PLUS_ASSIGN -> Opcodes.DADD;
			case MINUS_ASSIGN -> Opcodes.DSUB;
			case STAR_ASSIGN -> Opcodes.DMUL;
			case SLASH_ASSIGN -> Opcodes.DDIV;
			case PERCENT_ASSIGN -> Opcodes.DREM;
			default -> 0;
		};
		if (dOpcode != 0) {
			compileNodeAsDouble(assign.value, ctx);
			mv.visitInsn(dOpcode);
			return;
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(D)I", false);
		compileNodeAsInt(assign.value, ctx);
		if (assign.op == TokenType.USHR_ASSIGN) {
			mv.visitInsn(Opcodes.IUSHR);
			mv.visitInsn(Opcodes.I2L);
			pushLong(mv, MASK_UINT32);
			mv.visitInsn(Opcodes.LAND);
			mv.visitInsn(Opcodes.L2D);
		} else {
			mv.visitInsn(getIntCompoundOpcode(assign.op));
			mv.visitInsn(Opcodes.I2D);
		}
	}

	private static void compileAssign(Node.AssignExpr assign, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;

		if (assign.target instanceof Node.IdentifierExpr ident) {
			String   name  = ident.name;
			if (ctx.constVars.contains(name)) {
				compileNode(assign.value, ctx, true);
				mv.visitLdcInsn(name);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
				if (!needResult) {
					mv.visitInsn(Opcodes.POP);
				}
				return;
			}
			if (name.equals(ctx.selfRefName) || ctx.immutableFnNames.contains(name)) {
				// Immutable named function expression self-binding:
				// - Always evaluate RHS (and binary op for compound assignment)
				// - Strict mode: throw TypeError; Non-strict mode: silently discard store (never emit ASTORE 0 or mutate closure scope)
				if (assign.op == TokenType.ASSIGN) {
					if (ctx.strictMode) {
						compileNode(assign.value, ctx, true);
						mv.visitLdcInsn(name);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
						if (!needResult) {
							mv.visitInsn(Opcodes.POP);
						}
					} else {
						compileNode(assign.value, ctx, needResult);
					}
				} else {
					String opStrImm = getBinaryOpStr(assign.op);
					compileIdentifier(ident, ctx);
					compileNode(assign.value, ctx, true);
					mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStrImm);
					if (ctx.strictMode) {
						mv.visitLdcInsn(name);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
					}
					if (!needResult) {
						mv.visitInsn(Opcodes.POP);
					}
				}
				return;
			}
			LocalVar var   = ctx.getLocal(name);
			String   opStr = getBinaryOpStr(assign.op);

			if (var != null) {
				boolean isIntCompound = assign.op == TokenType.PLUS_ASSIGN || assign.op == TokenType.MINUS_ASSIGN
				                        || assign.op == TokenType.STAR_ASSIGN || assign.op == TokenType.PERCENT_ASSIGN
				                        || assign.op == TokenType.BIT_AND_ASSIGN || assign.op == TokenType.BIT_OR_ASSIGN
				                        || assign.op == TokenType.BIT_XOR_ASSIGN || assign.op == TokenType.SHL_ASSIGN
				                        || assign.op == TokenType.SHR_ASSIGN || assign.op == TokenType.USHR_ASSIGN;
				boolean isCompound = isIntCompound || assign.op == TokenType.SLASH_ASSIGN;

				if (var.isInt()) {
					if (assign.op == TokenType.ASSIGN) {
						compileNodeAsInt(assign.value, ctx);
					} else if (assign.op == TokenType.PLUS_ASSIGN || assign.op == TokenType.MINUS_ASSIGN) {
						// 尝试优化为 iinc
						if (assign.value instanceof Node.LiteralExpr lit && lit.value instanceof Number num) {
							int delta = num.intValue();
							if (assign.op == TokenType.MINUS_ASSIGN) delta = -delta;
							if (delta >= Short.MIN_VALUE && delta <= Short.MAX_VALUE) {
								mv.visitIincInsn(var.slot, delta);
								if (needResult) {
									mv.visitVarInsn(Opcodes.ILOAD, var.slot);
									mv.visitInsn(Opcodes.I2D);
									boxDouble(mv);
								}
								return;
							}
						}
						mv.visitVarInsn(Opcodes.ILOAD, var.slot);
						compileNodeAsInt(assign.value, ctx);
						mv.visitInsn(getIntCompoundOpcode(assign.op));
					} else if (assign.op == TokenType.SLASH_ASSIGN) {
						mv.visitVarInsn(Opcodes.ILOAD, var.slot);
						mv.visitInsn(Opcodes.I2D);
						compileNodeAsDouble(assign.value, ctx);
						mv.visitInsn(Opcodes.DDIV);
						mv.visitInsn(Opcodes.D2I);
					} else if (isIntCompound) {
						mv.visitVarInsn(Opcodes.ILOAD, var.slot);
						compileNodeAsInt(assign.value, ctx);
						mv.visitInsn(getIntCompoundOpcode(assign.op));
					}
					storeAndResult(mv, var, needResult, ctx, name);
					return;
				}

				if (var.isLong()) {
					if (assign.op == TokenType.ASSIGN) {
						compileNodeAsLong(assign.value, ctx);
					} else if (assign.op == TokenType.SHL_ASSIGN || assign.op == TokenType.SHR_ASSIGN || assign.op == TokenType.USHR_ASSIGN) {
						mv.visitVarInsn(Opcodes.LLOAD, var.slot);
						mv.visitInsn(Opcodes.L2I);
						compileNodeAsInt(assign.value, ctx);
						int shiftOp = switch (assign.op) {
							case SHL_ASSIGN -> Opcodes.ISHL;
							case SHR_ASSIGN -> Opcodes.ISHR;
							case USHR_ASSIGN -> Opcodes.IUSHR;
							default -> 0;
						};
						mv.visitInsn(shiftOp);
						if (assign.op == TokenType.USHR_ASSIGN) {
							mv.visitInsn(Opcodes.I2L);
							pushLong(mv, MASK_UINT32);
							mv.visitInsn(Opcodes.LAND);
						} else {
							mv.visitInsn(Opcodes.I2L);
						}
					} else if (isCompound) {
						mv.visitVarInsn(Opcodes.LLOAD, var.slot);
						compileNodeAsLong(assign.value, ctx);
						mv.visitInsn(getLongCompoundOpcode(assign.op));
					}
					storeAndResult(mv, var, needResult, ctx, name);
					return;
				}

				if (var.isDouble()) {
					if (assign.op == TokenType.ASSIGN) {
						compileNodeAsDouble(assign.value, ctx);
					} else if (isCompound) {
						compileDoubleCompound(mv, var, assign, ctx);
					}
					storeAndResult(mv, var, needResult, ctx, name);
					return;
				}

				if (assign.op == TokenType.ASSIGN) {
					compileNode(assign.value, ctx, true);
				} else if (isCompound) {
					mv.visitVarInsn(Opcodes.ALOAD, var.slot);
					compileNode(assign.value, ctx, true);
					mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);
				}
				storeAndResult(mv, var, needResult, ctx, name);
			} else {
				int slot = JSContext.getGlobalSlot(name);
				if (ctx.isFunction || ctx.scopeSlot >= 0) {
					int resSlot = ctx.allocTempSlot();
					if (assign.op == TokenType.ASSIGN) {
						compileNode(assign.value, ctx, true);
					} else {
						loadIdentifier(ctx, name);
						compileNode(assign.value, ctx, true);
						mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);
					}
					mv.visitVarInsn(Opcodes.ASTORE, resSlot);
					loadCurrentScope(ctx);
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					mv.visitLdcInsn(name);
					pushInt(mv, slot);
					mv.visitVarInsn(Opcodes.ALOAD, resSlot);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "setScopeOrGlobal", "(L" + IN_JSObject + ";L" + IN_JSContext + ";Ljava/lang/String;ILjava/lang/Object;)V", false);
					if (needResult) {
						mv.visitVarInsn(Opcodes.ALOAD, resSlot);
					}
				} else {
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					pushInt(mv, slot);
					if (assign.op == TokenType.ASSIGN) {
						compileNode(assign.value, ctx, true);
					} else {
						loadGlobal(mv, name);
						compileNode(assign.value, ctx, true);
						mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);
					}
					if (needResult) {
						mv.visitInsn(Opcodes.DUP_X2);
					}
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
				}
			}
			return;
		}

		if (assign.target instanceof Node.MemberAccessExpr member) {
			if (assign.op == TokenType.ASSIGN) {
				compileSetProp(member.target, member.property, assign.value, ctx, needResult);
			} else {
				compileCompoundSetProp(member.target, member.property, assign.op, assign.value, ctx, needResult);
			}
			return;
		}

		if (assign.target instanceof Node.IndexAccessExpr idxAccess) {
			if (assign.op == TokenType.ASSIGN) {
				compileAssignIndex(idxAccess, assign.value, ctx, needResult);
			} else {
				compileCompoundAssignIndex(idxAccess, assign.op, assign.value, ctx, needResult);
			}
			return;
		}
	}

	private static void compileAssignIndex(Node.IndexAccessExpr idxAccess, Node value, CompileContext ctx,
	                                       boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileSetProp(idxAccess.target, s, value, ctx, needResult);
			return;
		}

		VarType idxType = inferVarType(idxAccess.index, ctx);
		if (!needResult && value instanceof Node.MemberAccessExpr srcMember && !(srcMember.target instanceof Node.SuperExpr)) {
			String srcProp = SymbolTable.symbol(srcMember.property);
			if (idxType == VarType.INT) {
				compileNode(idxAccess.target, ctx, true);
				compileNodeAsInt(idxAccess.index, ctx);
				compileNode(srcMember.target, ctx, true);
				mv.visitInvokeDynamicInsn("setIndexFromProp", "(Ljava/lang/Object;ILjava/lang/Object;)V", BSM_SET_INDEX_FROM_PROP, srcProp);
				return;
			}
			if (idxType == VarType.DOUBLE) {
				int mark = ctx.markTempSlots();
				try {
					int targetSlot = ctx.allocTempSlot();
					int dIdxSlot   = ctx.allocTempSlot();
					ctx.allocTempSlot();
					int srcSlot    = ctx.allocTempSlot();
					int iIdxSlot   = ctx.allocTempSlot();

					compileNode(idxAccess.target, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, targetSlot);
					compileNodeAsDouble(idxAccess.index, ctx);
					mv.visitVarInsn(Opcodes.DSTORE, dIdxSlot);
					compileNode(srcMember.target, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, srcSlot);

					Label nonIntPath = new Label();
					Label endLabel   = new Label();
					mv.visitVarInsn(Opcodes.DLOAD, dIdxSlot);
					mv.visitInsn(Opcodes.D2I);
					mv.visitInsn(Opcodes.DUP);
					mv.visitVarInsn(Opcodes.ISTORE, iIdxSlot);
					mv.visitJumpInsn(Opcodes.IFLT, nonIntPath);
					mv.visitVarInsn(Opcodes.ILOAD, iIdxSlot);
					mv.visitInsn(Opcodes.I2D);
					mv.visitVarInsn(Opcodes.DLOAD, dIdxSlot);
					mv.visitInsn(Opcodes.DCMPL);
					mv.visitJumpInsn(Opcodes.IFNE, nonIntPath);

					mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
					mv.visitVarInsn(Opcodes.ILOAD, iIdxSlot);
					mv.visitVarInsn(Opcodes.ALOAD, srcSlot);
					mv.visitInvokeDynamicInsn("setIndexFromProp", "(Ljava/lang/Object;ILjava/lang/Object;)V", BSM_SET_INDEX_FROM_PROP, srcProp);
					mv.visitJumpInsn(Opcodes.GOTO, endLabel);

					mv.visitLabel(nonIntPath);
					mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
					mv.visitVarInsn(Opcodes.DLOAD, dIdxSlot);
					boxDouble(mv);
					mv.visitVarInsn(Opcodes.ALOAD, srcSlot);
					mv.visitInvokeDynamicInsn("setIndexFromProp", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX_FROM_PROP, srcProp);
					mv.visitLabel(endLabel);
				} finally {
					ctx.resetTempSlots(mark);
				}
				return;
			}
			compileNode(idxAccess.target, ctx, true);
			compileNode(idxAccess.index, ctx, true);
			compileNode(srcMember.target, ctx, true);
			mv.visitInvokeDynamicInsn("setIndexFromProp", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX_FROM_PROP, srcProp);
			return;
		}

		if (idxType == VarType.DOUBLE) {
			VarType valType  = inferVarType(value, ctx);
			boolean isValNum = isNumeric(valType) || isNumericExpr(value);
			if (isValNum) {
				int mark = ctx.markTempSlots();
				try {
					compileNode(idxAccess.target, ctx, true);
					compileNodeAsDouble(idxAccess.index, ctx);
					compileNodeAsDouble(value, ctx);
					if (needResult) {
						int valSlot = ctx.allocTempSlot();
						ctx.allocTempSlot();
						mv.visitInsn(Opcodes.DUP2);
						mv.visitVarInsn(Opcodes.DSTORE, valSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, ctx.strictMode ? "setIndexDoubleKeyDoubleValStrict" : "setIndexDoubleKeyDoubleVal", "(Ljava/lang/Object;DD)V", false);
						mv.visitVarInsn(Opcodes.DLOAD, valSlot);
						boxDouble(mv);
					} else {
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, ctx.strictMode ? "setIndexDoubleKeyDoubleValStrict" : "setIndexDoubleKeyDoubleVal", "(Ljava/lang/Object;DD)V", false);
					}
				} finally {
					ctx.resetTempSlots(mark);
				}
				return;
			}
		}

		if (idxType == VarType.INT) {
			VarType valType  = inferVarType(value, ctx);
			boolean isValNum = isNumeric(valType) || isNumericExpr(value);
			if (isValNum) {
				if (!needResult) {
					compileNode(idxAccess.target, ctx, true);
					compileNodeAsInt(idxAccess.index, ctx);
					compileNodeAsDouble(value, ctx);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, ctx.strictMode ? "setIndexIntWithDoubleValueStrict" : "setIndexIntWithDoubleValue", "(Ljava/lang/Object;ID)V", false);
					return;
				}
				int mark = ctx.markTempSlots();
				try {
					compileNode(idxAccess.target, ctx, true);
					compileNodeAsInt(idxAccess.index, ctx);
					compileNodeAsDouble(value, ctx);
					int valSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					mv.visitInsn(Opcodes.DUP2);
					mv.visitVarInsn(Opcodes.DSTORE, valSlot);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, ctx.strictMode ? "setIndexIntWithDoubleValueStrict" : "setIndexIntWithDoubleValue", "(Ljava/lang/Object;ID)V", false);
					mv.visitVarInsn(Opcodes.DLOAD, valSlot);
					boxDouble(mv);
				} finally {
					ctx.resetTempSlots(mark);
				}
				return;
			}

			int mark = ctx.markTempSlots();
			try {
				int targetSlot = ctx.allocTempSlot();
				int idxSlot    = ctx.allocTempSlot();
				int valSlot    = ctx.allocTempSlot();

				compileNode(idxAccess.target, ctx, true);
				mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

				compileNodeAsInt(idxAccess.index, ctx);
				mv.visitVarInsn(Opcodes.ISTORE, idxSlot);

				compileNode(value, ctx, true);
				if (needResult) {
					mv.visitInsn(Opcodes.DUP);
				}
				mv.visitVarInsn(Opcodes.ASTORE, valSlot);

				Label slowPath = new Label();
				Label endLabel = new Label();

				// JSArray fast-path
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.INSTANCEOF, IN_JSArray);
				mv.visitJumpInsn(Opcodes.IFEQ, slowPath);

				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitVarInsn(Opcodes.ALOAD, valSlot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSArray, "setElement", "(ILjava/lang/Object;)V", false);
				mv.visitJumpInsn(Opcodes.GOTO, endLabel);

				// slowPath: fallback to JSLinker.setIndex(target, idx, val)
				mv.visitLabel(slowPath);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitVarInsn(Opcodes.ALOAD, valSlot);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.strictMode ? IN_JSIndexOps : IN_JSLinker, ctx.strictMode ? "setIndexIntStrict" : "setIndex", "(Ljava/lang/Object;ILjava/lang/Object;)V", false);

				mv.visitLabel(endLabel);
			} finally {
				ctx.resetTempSlots(mark);
			}
			return;
		}

		compileNode(idxAccess.target, ctx, true);
		compileNode(idxAccess.index, ctx, true);
		compileNode(value, ctx, true);
		if (needResult) {
			mv.visitInsn(Opcodes.DUP_X2);
		}
		mv.visitInvokeDynamicInsn(ctx.strictMode ? "setIndexStrict" : "setIndex", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX);
	}

	private static void compileSetProp(Node target, String prop, Node value, CompileContext ctx, boolean needResult) {
		MethodVisitor mv      = ctx.mv;
		VarType       valType = inferVarType(value, ctx);
		boolean       isNum   = ENABLE_NUMERIC_SPECIALIZATION && (isNumeric(valType) || isNumericExpr(value));
		if (isNum) {
			compileNode(target, ctx, true);
			compileNodeAsDouble(value, ctx);
			if (needResult) {
				mv.visitInsn(Opcodes.DUP2_X1);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, prop);
				boxDouble(mv);
			} else {
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, prop);
			}
			return;
		}

		if (!needResult && !(target instanceof Node.SuperExpr)) {
			Node rhs = value;
			if (rhs instanceof Node.IndexAccessExpr idxA && idxA.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
				rhs = new Node.MemberAccessExpr(idxA.target, s, idxA.line, idxA.column);
			}
			if (rhs instanceof Node.MemberAccessExpr srcMember && !(srcMember.target instanceof Node.SuperExpr)) {
				compileNode(target, ctx, true);
				compileNode(srcMember.target, ctx, true);
				mv.visitInvokeDynamicInsn("copyProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_COPY_PROP, SymbolTable.symbol(prop), SymbolTable.symbol(srcMember.property));
				return;
			}
			if (ENABLE_NUMERIC_SPECIALIZATION && rhs instanceof Node.IndexAccessExpr idxAccess) {
				VarType idxType = inferVarType(idxAccess.index, ctx);
				int     mark    = ctx.markTempSlots();
				try {
					int dstSlot = ctx.allocTempSlot();
					int arrSlot = ctx.allocTempSlot();
					compileNode(target, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, dstSlot);
					compileNode(idxAccess.target, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, arrSlot);

					Label slowPath = new Label();
					Label endLabel = new Label();
					if (idxType == VarType.INT) {
						int idxSlot = ctx.allocTempSlot();
						compileNodeAsInt(idxAccess.index, ctx);
						mv.visitVarInsn(Opcodes.ISTORE, idxSlot);

						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "isDenseDoubleIndex", "(Ljava/lang/Object;I)Z", false);
						mv.visitJumpInsn(Opcodes.IFEQ, slowPath);

						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
						mv.visitFieldInsn(Opcodes.GETFIELD, IN_JSArray, "doubleElements", "[D");
						mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
						mv.visitInsn(Opcodes.DALOAD);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, prop);
						mv.visitJumpInsn(Opcodes.GOTO, endLabel);

						mv.visitLabel(slowPath);
						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "getIndex", "(Ljava/lang/Object;I)Ljava/lang/Object;", false);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
					} else if (idxType == VarType.DOUBLE) {
						int idxDoubleSlot = ctx.allocTempSlot();
						ctx.allocTempSlot();
						int denseIdxSlot = ctx.allocTempSlot();
						compileNodeAsDouble(idxAccess.index, ctx);
						mv.visitVarInsn(Opcodes.DSTORE, idxDoubleSlot);

						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.DLOAD, idxDoubleSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "tryGetDenseDoubleIndex", "(Ljava/lang/Object;D)I", false);
						mv.visitInsn(Opcodes.DUP);
						mv.visitVarInsn(Opcodes.ISTORE, denseIdxSlot);
						mv.visitJumpInsn(Opcodes.IFLT, slowPath);

						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
						mv.visitFieldInsn(Opcodes.GETFIELD, IN_JSArray, "doubleElements", "[D");
						mv.visitVarInsn(Opcodes.ILOAD, denseIdxSlot);
						mv.visitInsn(Opcodes.DALOAD);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, prop);
						mv.visitJumpInsn(Opcodes.GOTO, endLabel);

						mv.visitLabel(slowPath);
						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.DLOAD, idxDoubleSlot);
						boxDouble(mv);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
					} else {
						int idxObjSlot   = ctx.allocTempSlot();
						int denseIdxSlot = ctx.allocTempSlot();
						compileNode(idxAccess.index, ctx, true);
						mv.visitVarInsn(Opcodes.ASTORE, idxObjSlot);

						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.ALOAD, idxObjSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "tryGetDenseDoubleIndex", "(Ljava/lang/Object;Ljava/lang/Object;)I", false);
						mv.visitInsn(Opcodes.DUP);
						mv.visitVarInsn(Opcodes.ISTORE, denseIdxSlot);
						mv.visitJumpInsn(Opcodes.IFLT, slowPath);

						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
						mv.visitFieldInsn(Opcodes.GETFIELD, IN_JSArray, "doubleElements", "[D");
						mv.visitVarInsn(Opcodes.ILOAD, denseIdxSlot);
						mv.visitInsn(Opcodes.DALOAD);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, prop);
						mv.visitJumpInsn(Opcodes.GOTO, endLabel);

						mv.visitLabel(slowPath);
						mv.visitVarInsn(Opcodes.ALOAD, dstSlot);
						mv.visitVarInsn(Opcodes.ALOAD, arrSlot);
						mv.visitVarInsn(Opcodes.ALOAD, idxObjSlot);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
						mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
					}
					mv.visitLabel(endLabel);
				} finally {
					ctx.resetTempSlots(mark);
				}
				return;
			}
		}

		compileNode(target, ctx, true);
		compileNode(value, ctx, true);
		if (needResult) {
			mv.visitInsn(Opcodes.DUP_X1);
		}
		mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
	}

	private static void compileCompoundSetProp(Node target, String prop, TokenType op, Node value,
	                                           CompileContext ctx, boolean needResult) {
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			if (!(target instanceof Node.SuperExpr)) {
				boolean isArithDouble = (op == TokenType.MINUS_ASSIGN || op == TokenType.STAR_ASSIGN
				                         || op == TokenType.SLASH_ASSIGN || op == TokenType.PERCENT_ASSIGN);
				boolean isBitwise = (op == TokenType.BIT_OR_ASSIGN || op == TokenType.BIT_AND_ASSIGN
				                     || op == TokenType.BIT_XOR_ASSIGN || op == TokenType.SHL_ASSIGN
				                     || op == TokenType.SHR_ASSIGN || op == TokenType.USHR_ASSIGN);
				if (ENABLE_NUMERIC_SPECIALIZATION && (isArithDouble || isBitwise)) {
					int targetSlot = ctx.allocTempSlot();
					compileNode(target, ctx, true);
					mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

					String propName = SymbolTable.symbol(prop);
					if (isArithDouble) {
						mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
						mv.visitInvokeDynamicInsn("getPropDouble", "(Ljava/lang/Object;)D", BSM_GET_PROP_DOUBLE, propName);
						compileNodeAsDouble(value, ctx);
						int opcode = switch (op) {
							case MINUS_ASSIGN -> Opcodes.DSUB;
							case STAR_ASSIGN -> Opcodes.DMUL;
							case SLASH_ASSIGN -> Opcodes.DDIV;
							case PERCENT_ASSIGN -> Opcodes.DREM;
							default -> Opcodes.DADD;
						};
						mv.visitInsn(opcode);
					} else {
						mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
						mv.visitInvokeDynamicInsn("getPropInt", "(Ljava/lang/Object;)I", BSM_GET_PROP_INT, propName);
						compileNodeAsInt(value, ctx);
						if (op == TokenType.SHL_ASSIGN || op == TokenType.SHR_ASSIGN || op == TokenType.USHR_ASSIGN) {
							pushInt(mv, 31);
							mv.visitInsn(Opcodes.IAND);
						}
						int opcode = switch (op) {
							case BIT_OR_ASSIGN -> Opcodes.IOR;
							case BIT_AND_ASSIGN -> Opcodes.IAND;
							case BIT_XOR_ASSIGN -> Opcodes.IXOR;
							case SHL_ASSIGN -> Opcodes.ISHL;
							case SHR_ASSIGN -> Opcodes.ISHR;
							case USHR_ASSIGN -> Opcodes.IUSHR;
							default -> throw new IllegalStateException("Unexpected op: " + op);
						};
						mv.visitInsn(opcode);
						if (op == TokenType.USHR_ASSIGN) {
							mv.visitInsn(Opcodes.I2L);
							pushLong(mv, MASK_UINT32);
							mv.visitInsn(Opcodes.LAND);
							mv.visitInsn(Opcodes.L2D);
						} else {
							mv.visitInsn(Opcodes.I2D);
						}
					}

					int writeDoubleSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					if (needResult) {
						mv.visitInsn(Opcodes.DUP2);
					}
					mv.visitVarInsn(Opcodes.DSTORE, writeDoubleSlot);
					mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
					mv.visitVarInsn(Opcodes.DLOAD, writeDoubleSlot);
					mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, propName);
					if (needResult) {
						boxDouble(mv);
					}
					return;
				}
			}

			int targetSlot = ctx.allocTempSlot();
			compileNode(target, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitInvokeDynamicInsn("getProp", "(Ljava/lang/Object;)Ljava/lang/Object;", BSM_GET_PROP, prop);

			compileNode(value, ctx, true);

			String opStr = getBinaryOpStr(op);
			mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);

			if (needResult) {
				int resSlot = ctx.allocTempSlot();
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ASTORE, resSlot);
				int writeSlot = ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
				mv.visitVarInsn(Opcodes.ALOAD, resSlot);
			} else {
				int writeSlot = ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, prop);
			}
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileCompoundAssignIndex(Node.IndexAccessExpr idxAccess, TokenType op, Node value,
	                                               CompileContext ctx, boolean needResult) {
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileCompoundSetProp(idxAccess.target, s, op, value, ctx, needResult);
			return;
		}
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			int targetSlot = ctx.allocTempSlot();
			int indexSlot  = ctx.allocTempSlot();
			compileNode(idxAccess.target, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, targetSlot);
			compileNode(idxAccess.index, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, indexSlot);

			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitVarInsn(Opcodes.ALOAD, indexSlot);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);

			compileNode(value, ctx, true);

			String opStr = getBinaryOpStr(op);
			mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);

			if (needResult) {
				int resSlot = ctx.allocTempSlot();
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ASTORE, resSlot);
				int writeSlot = ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ALOAD, indexSlot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setIndexStrict" : "setIndex", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX);
				mv.visitVarInsn(Opcodes.ALOAD, resSlot);
			} else {
				int writeSlot = ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ALOAD, indexSlot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setIndexStrict" : "setIndex", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX);
			}
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileTernary(Node.TernaryExpr ternary, CompileContext ctx, boolean needResult) {
		MethodVisitor mv        = ctx.mv;
		Label         elseLabel = new Label();
		Label         endLabel  = new Label();
		compileConditionJumpTo(ternary.condition, ctx, elseLabel, false);
		compileNode(ternary.thenExpr, ctx, needResult);
		mv.visitJumpInsn(Opcodes.GOTO, endLabel);
		mv.visitLabel(elseLabel);
		compileNode(ternary.elseExpr, ctx, needResult);
		mv.visitLabel(endLabel);
	}

	private static void compileBinary(Node.BinaryExpr bin, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (bin.op == TokenType.COMMA) {
			compileNode(bin.left, ctx, false);
			compileNode(bin.right, ctx, needResult);
			return;
		}
		if (bin.op == TokenType.AND || bin.op == TokenType.OR) {
			boolean isAnd    = (bin.op == TokenType.AND);
			Label   endLabel = new Label();
			compileNode(bin.left, ctx, true);
			if (needResult) {
				mv.visitInsn(Opcodes.DUP);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isTruthy", "(Ljava/lang/Object;)Z", false);
				mv.visitJumpInsn(isAnd ? Opcodes.IFEQ : Opcodes.IFNE, endLabel);
				mv.visitInsn(Opcodes.POP);
				compileNode(bin.right, ctx, true);
			} else {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isTruthy", "(Ljava/lang/Object;)Z", false);
				mv.visitJumpInsn(isAnd ? Opcodes.IFEQ : Opcodes.IFNE, endLabel);
				compileNode(bin.right, ctx, false);
			}
			mv.visitLabel(endLabel);
			return;
		}

		if (bin.op == TokenType.INSTANCEOF) {
			compileNode(bin.left, ctx, true);
			compileNode(bin.right, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "instanceOf", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
			if (needResult) {
				boxBoolean(mv);
			} else {
				mv.visitInsn(Opcodes.POP);
			}
			return;
		}
		if (bin.op == TokenType.IN) {
			compileNode(bin.left, ctx, true);
			compileNode(bin.right, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "in", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
			if (needResult) {
				boxBoolean(mv);
			} else {
				mv.visitInsn(Opcodes.POP);
			}
			return;
		}

		VarType leftType  = inferVarType(bin.left, ctx);
		VarType rightType = inferVarType(bin.right, ctx);

		boolean isNumericMath = (bin.op == TokenType.STAR || bin.op == TokenType.SLASH || bin.op == TokenType.PERCENT || bin.op == TokenType.MINUS);
		boolean isNumericPlus = (bin.op == TokenType.PLUS && !isStringExpr(bin.left) && !isStringExpr(bin.right)
		                         && ((isNumeric(leftType) && isNumeric(rightType)) || (isNumericExpr(bin.left) && isNumericExpr(bin.right))));
		boolean isBitwise = (bin.op == TokenType.BIT_OR || bin.op == TokenType.BIT_AND || bin.op == TokenType.BIT_XOR || bin.op == TokenType.SHL || bin.op == TokenType.SHR);
		boolean isCompare = (bin.op == TokenType.EQ || bin.op == TokenType.EQ_EQ || bin.op == TokenType.NOT_EQ || bin.op == TokenType.NOT_EQ_EQ
		                     || bin.op == TokenType.LT || bin.op == TokenType.LTE || bin.op == TokenType.GT || bin.op == TokenType.GTE);

		if (!needResult && (isNumericMath || isNumericPlus || isBitwise || bin.op == TokenType.USHR || isCompare)) {
			compileNode(bin.left, ctx, false);
			compileNode(bin.right, ctx, false);
			return;
		}

		if (isNumericMath || isNumericPlus) {
			compileNodeAsDouble(bin, ctx);
			boxDouble(mv);
			return;
		}

		if (isBitwise) {
			compileNodeAsInt(bin, ctx);
			mv.visitInsn(Opcodes.I2D);
			boxDouble(mv);
			return;
		}
		if (bin.op == TokenType.USHR) {
			compileNodeAsInt(bin, ctx);
			mv.visitInsn(Opcodes.I2L);
			pushLong(mv, MASK_UINT32);
			mv.visitInsn(Opcodes.LAND);
			mv.visitInsn(Opcodes.L2D);
			boxDouble(mv);
			return;
		}

		if (isCompare) {
			Label trueLabel = new Label();
			Label endLabel  = new Label();
			compileConditionJumpTo(bin, ctx, trueLabel, true);
			pushBoolean(mv, false);
			mv.visitJumpInsn(Opcodes.GOTO, endLabel);
			mv.visitLabel(trueLabel);
			pushBoolean(mv, true);
			mv.visitLabel(endLabel);
			return;
		}

		// 融合 "<字面量> + x + <字面量>" 三段字符串拼接：一次 StringConcatFactory 单次分配，
		// 省掉中间 String（典型：'String for key ' + tag + ' in leaf node'）
		if (bin.op == TokenType.PLUS && isLiteralString(bin.right)
		    && bin.left instanceof Node.BinaryExpr inner && inner.op == TokenType.PLUS
		    && isLiteralString(inner.left) && !isLiteralString(inner.right)) {
			mv.visitLdcInsn((String) ((Node.LiteralExpr) inner.left).value);
			compileNode(inner.right, ctx, true);
			mv.visitLdcInsn((String) ((Node.LiteralExpr) bin.right).value);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "concat3",
			 "(Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		compileNode(bin.left, ctx, true);
		compileNode(bin.right, ctx, true);

		String opStr = getBinaryOpStr(bin.op);
		if (opStr == null) throw new IllegalArgumentException("Unsupported binary op: " + bin.op);

		mv.visitInvokeDynamicInsn("op", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_BINARY_OP, opStr);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static void compileIncDec(Node.UnaryExpr un, LocalVar var, CompileContext ctx, boolean needResult) {
		MethodVisitor mv    = ctx.mv;
		boolean       isInc = (un.op == TokenType.PLUS_PLUS);
		if (var.isInt()) {
			int delta = isInc ? 1 : -1;
			if (!needResult) {
				mv.visitIincInsn(var.slot, delta);
				return;
			}
			if (un.isPrefix) {
				mv.visitIincInsn(var.slot, delta);
				mv.visitVarInsn(Opcodes.ILOAD, var.slot);
			} else {
				mv.visitVarInsn(Opcodes.ILOAD, var.slot);
				mv.visitIincInsn(var.slot, delta);
			}
			mv.visitInsn(Opcodes.I2D);
			boxDouble(mv);
			return;
		}

		if (var.isLong()) {
			if (!un.isPrefix && needResult) {
				mv.visitVarInsn(Opcodes.LLOAD, var.slot);
				mv.visitInsn(Opcodes.L2D);
				boxDouble(mv);
			}
			mv.visitVarInsn(Opcodes.LLOAD, var.slot);
			mv.visitInsn(Opcodes.LCONST_1);
			mv.visitInsn(isInc ? Opcodes.LADD : Opcodes.LSUB);
			if (un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP2);
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
				mv.visitInsn(Opcodes.L2D);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.LSTORE, var.slot);
			}
			return;
		}

		if (var.isDouble()) {
			if (!un.isPrefix && needResult) {
				mv.visitVarInsn(Opcodes.DLOAD, var.slot);
				boxDouble(mv);
			}
			mv.visitVarInsn(Opcodes.DLOAD, var.slot);
			mv.visitInsn(Opcodes.DCONST_1);
			mv.visitInsn(isInc ? Opcodes.DADD : Opcodes.DSUB);
			if (un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP2);
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
				boxDouble(mv);
			} else {
				mv.visitVarInsn(Opcodes.DSTORE, var.slot);
			}
			return;
		}

		mv.visitVarInsn(Opcodes.ALOAD, var.slot);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
		if (!un.isPrefix && needResult) {
			int oldValSlot = ctx.allocTempSlot();
			mv.visitInsn(Opcodes.DUP2);
			boxDouble(mv);
			mv.visitVarInsn(Opcodes.ASTORE, oldValSlot);
			mv.visitInsn(Opcodes.DCONST_1);
			mv.visitInsn(isInc ? Opcodes.DADD : Opcodes.DSUB);
			boxDouble(mv);
			mv.visitVarInsn(Opcodes.ASTORE, var.slot);
			mv.visitVarInsn(Opcodes.ALOAD, oldValSlot);
			return;
		}
		mv.visitInsn(Opcodes.DCONST_1);
		mv.visitInsn(isInc ? Opcodes.DADD : Opcodes.DSUB);
		boxDouble(mv);
		if (un.isPrefix && needResult) {
			mv.visitInsn(Opcodes.DUP);
			mv.visitVarInsn(Opcodes.ASTORE, var.slot);
		} else {
			mv.visitVarInsn(Opcodes.ASTORE, var.slot);
		}
	}

	private static void compileGlobalIncDec(Node.UnaryExpr un, String name, CompileContext ctx, boolean needResult) {
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			int oldValSlot = ctx.allocTempSlot();
			int newValSlot = ctx.allocTempSlot();
			int slot       = JSContext.getGlobalSlot(name);

			if (ctx.isFunction || ctx.scopeSlot >= 0) {
				loadIdentifier(ctx, name);
			} else {
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				pushInt(mv, slot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "getSlot", "(I)Ljava/lang/Object;", false);
			}
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);

			if (!un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP2);
				boxDouble(mv);
				mv.visitVarInsn(Opcodes.ASTORE, oldValSlot);
			}

			mv.visitInsn(Opcodes.DCONST_1);
			mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);
			boxDouble(mv);

			if (un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ASTORE, newValSlot);
			}

			int writeSlot = ctx.allocTempSlot();
			mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
			if (ctx.isFunction || ctx.scopeSlot >= 0) {
				loadCurrentScope(ctx);
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				mv.visitLdcInsn(name);
				pushInt(mv, slot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "setScopeOrGlobal", "(L" + IN_JSObject + ";L" + IN_JSContext + ";Ljava/lang/String;ILjava/lang/Object;)V", false);
			} else {
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				pushInt(mv, slot);
				mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
			}

			if (needResult) {
				mv.visitVarInsn(Opcodes.ALOAD, un.isPrefix ? newValSlot : oldValSlot);
			}
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileMemberIncDec(Node.UnaryExpr un, Node.MemberAccessExpr member, CompileContext ctx,
	                                        boolean needResult) {
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			if (ENABLE_NUMERIC_SPECIALIZATION && !(member.target instanceof Node.SuperExpr)) {
				int targetSlot = ctx.allocTempSlot();
				compileNode(member.target, ctx, true);
				mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

				String propName = SymbolTable.symbol(member.property);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitInvokeDynamicInsn("getPropDouble", "(Ljava/lang/Object;)D", BSM_GET_PROP_DOUBLE, propName);

				int resDoubleSlot = -1;
				if (!un.isPrefix && needResult) {
					resDoubleSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					mv.visitInsn(Opcodes.DUP2);
					mv.visitVarInsn(Opcodes.DSTORE, resDoubleSlot);
				}

				mv.visitInsn(Opcodes.DCONST_1);
				mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);

				if (un.isPrefix && needResult) {
					resDoubleSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					mv.visitInsn(Opcodes.DUP2);
					mv.visitVarInsn(Opcodes.DSTORE, resDoubleSlot);
				}

				int writeDoubleSlot = ctx.allocTempSlot();
				ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.DSTORE, writeDoubleSlot);

				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.DLOAD, writeDoubleSlot);
				mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropDoubleStrict" : "setPropDouble", "(Ljava/lang/Object;D)V", BSM_SET_PROP_DOUBLE, propName);

				if (needResult) {
					mv.visitVarInsn(Opcodes.DLOAD, resDoubleSlot);
					boxDouble(mv);
				}
				return;
			}

			int targetSlot = ctx.allocTempSlot();
			int oldValSlot = ctx.allocTempSlot();
			int newValSlot = ctx.allocTempSlot();

			compileNode(member.target, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitInvokeDynamicInsn("getProp", "(Ljava/lang/Object;)Ljava/lang/Object;", BSM_GET_PROP, member.property);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);

			if (!un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP2);
				boxDouble(mv);
				mv.visitVarInsn(Opcodes.ASTORE, oldValSlot);
			}

			mv.visitInsn(Opcodes.DCONST_1);
			mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);
			boxDouble(mv);

			if (un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ASTORE, newValSlot);
			}

			int writeSlot = ctx.allocTempSlot();
			mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
			mv.visitInvokeDynamicInsn(ctx.strictMode ? "setPropStrict" : "setProp", "(Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_PROP, member.property);

			if (needResult) {
				mv.visitVarInsn(Opcodes.ALOAD, un.isPrefix ? newValSlot : oldValSlot);
			}
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileIndexIncDec(Node.UnaryExpr un, Node.IndexAccessExpr idxAccess, CompileContext ctx,
	                                       boolean needResult) {
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileMemberIncDec(
			 un,
			 new Node.MemberAccessExpr(idxAccess.target, s, idxAccess.line, idxAccess.column),
			 ctx,
			 needResult
			);
			return;
		}
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			if (inferVarType(idxAccess.index, ctx) == VarType.INT) {
				int targetSlot = ctx.allocTempSlot();
				int idxSlot    = ctx.allocTempSlot();
				compileNode(idxAccess.target, ctx, true);
				mv.visitVarInsn(Opcodes.ASTORE, targetSlot);
				compileNodeAsInt(idxAccess.index, ctx);
				mv.visitVarInsn(Opcodes.ISTORE, idxSlot);

				Label slowPath = new Label();
				Label endLabel = new Label();

				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.INSTANCEOF, IN_JSArray);
				mv.visitJumpInsn(Opcodes.IFEQ, slowPath);

				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSArray, "getElementDouble", "(I)D", false);
				mv.visitJumpInsn(Opcodes.GOTO, endLabel);

				mv.visitLabel(slowPath);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "getIndex", "(Ljava/lang/Object;I)Ljava/lang/Object;", false);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);

				mv.visitLabel(endLabel);

				int resDoubleSlot = -1;
				if (!un.isPrefix && needResult) {
					resDoubleSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					mv.visitInsn(Opcodes.DUP2);
					mv.visitVarInsn(Opcodes.DSTORE, resDoubleSlot);
				}

				mv.visitInsn(Opcodes.DCONST_1);
				mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);

				if (un.isPrefix && needResult) {
					resDoubleSlot = ctx.allocTempSlot();
					ctx.allocTempSlot();
					mv.visitInsn(Opcodes.DUP2);
					mv.visitVarInsn(Opcodes.DSTORE, resDoubleSlot);
				}

				int writeDoubleSlot = ctx.allocTempSlot();
				ctx.allocTempSlot();
				mv.visitVarInsn(Opcodes.DSTORE, writeDoubleSlot);

				Label setSlow = new Label();
				Label setEnd  = new Label();
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.INSTANCEOF, IN_JSArray);
				mv.visitJumpInsn(Opcodes.IFEQ, setSlow);

				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitVarInsn(Opcodes.DLOAD, writeDoubleSlot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSArray, "setElementDouble", "(ID)V", false);
				mv.visitJumpInsn(Opcodes.GOTO, setEnd);

				mv.visitLabel(setSlow);
				mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
				mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
				mv.visitVarInsn(Opcodes.DLOAD, writeDoubleSlot);
				boxDouble(mv);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, ctx.strictMode ? IN_JSIndexOps : IN_JSLinker, ctx.strictMode ? "setIndexIntStrict" : "setIndex", "(Ljava/lang/Object;ILjava/lang/Object;)V", false);

				mv.visitLabel(setEnd);
				if (needResult) {
					mv.visitVarInsn(Opcodes.DLOAD, resDoubleSlot);
					boxDouble(mv);
				}
				return;
			}
			int targetSlot = ctx.allocTempSlot();
			int idxSlot    = ctx.allocTempSlot();
			int oldValSlot = ctx.allocTempSlot();
			int newValSlot = ctx.allocTempSlot();

			compileNode(idxAccess.target, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, targetSlot);
			compileNode(idxAccess.index, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, idxSlot);

			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitVarInsn(Opcodes.ALOAD, idxSlot);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);

			if (!un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP2);
				boxDouble(mv);
				mv.visitVarInsn(Opcodes.ASTORE, oldValSlot);
			}

			mv.visitInsn(Opcodes.DCONST_1);
			mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);
			boxDouble(mv);

			if (un.isPrefix && needResult) {
				mv.visitInsn(Opcodes.DUP);
				mv.visitVarInsn(Opcodes.ASTORE, newValSlot);
			}

			int writeSlot = ctx.allocTempSlot();
			mv.visitVarInsn(Opcodes.ASTORE, writeSlot);
			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitVarInsn(Opcodes.ALOAD, idxSlot);
			mv.visitVarInsn(Opcodes.ALOAD, writeSlot);
			mv.visitInvokeDynamicInsn(ctx.strictMode ? "setIndexStrict" : "setIndex", "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)V", BSM_SET_INDEX);

			if (needResult) {
				mv.visitVarInsn(Opcodes.ALOAD, un.isPrefix ? newValSlot : oldValSlot);
			}
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileUnary(Node.UnaryExpr un, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (un.op == TokenType.BIT_NOT) {
			if (!needResult) {
				compileNode(un.expr, ctx, false);
				return;
			}
			compileNodeAsInt(un, ctx);
			mv.visitInsn(Opcodes.I2D);
			boxDouble(mv);
		} else if (un.op == TokenType.NOT) {
			if (!needResult) {
				compileNode(un.expr, ctx, false);
				return;
			}
			compileNode(un.expr, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "not", "(Ljava/lang/Object;)Ljava/lang/Object;", false);
		} else if (un.op == TokenType.PLUS) {
			if (!needResult) {
				compileNode(un.expr, ctx, false);
				return;
			}
			compileNodeAsDouble(un.expr, ctx);
			boxDouble(mv);
		} else if (un.op == TokenType.MINUS) {
			if (!needResult) {
				compileNode(un.expr, ctx, false);
				return;
			}
			compileNodeAsDouble(un.expr, ctx);
			mv.visitInsn(Opcodes.DNEG);
			boxDouble(mv);
		} else if (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS) {
			if (un.expr instanceof Node.IdentifierExpr ident) {
				if (ctx.constVars.contains(ident.name)) {
					compileIdentifier(ident, ctx);
					mv.visitLdcInsn(ident.name);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
					if (!needResult) {
						mv.visitInsn(Opcodes.POP);
					}
					return;
				}
				if (ident.name.equals(ctx.selfRefName) || ctx.immutableFnNames.contains(ident.name)) {
					compileIdentifier(ident, ctx);
					if (ctx.strictMode) {
						mv.visitLdcInsn(ident.name);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "throwConstAssignment", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
						if (!needResult) {
							mv.visitInsn(Opcodes.POP);
						}
					} else {
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toNumber", "(Ljava/lang/Object;)D", false);
						if (un.isPrefix) {
							mv.visitInsn(Opcodes.DCONST_1);
							mv.visitInsn(un.op == TokenType.PLUS_PLUS ? Opcodes.DADD : Opcodes.DSUB);
						}
						if (needResult) {
							boxDouble(mv);
						} else {
							mv.visitInsn(Opcodes.POP2);
						}
					}
					return;
				}
				LocalVar var = ctx.getLocal(ident.name);
				if (var != null) {
					compileIncDec(un, var, ctx, needResult);
				} else {
					compileGlobalIncDec(un, ident.name, ctx, needResult);
				}
				return;
			}
			if (un.expr instanceof Node.MemberAccessExpr member) {
				compileMemberIncDec(un, member, ctx, needResult);
				return;
			}
			if (un.expr instanceof Node.IndexAccessExpr idxAccess) {
				compileIndexIncDec(un, idxAccess, ctx, needResult);
				return;
			}
		} else if (un.op == TokenType.DELETE) {
			if (un.expr instanceof Node.MemberAccessExpr member) {
				compileNode(member.target, ctx, true);
				mv.visitLdcInsn(member.property);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "delete", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
			} else if (un.expr instanceof Node.IndexAccessExpr idx) {
				compileNode(idx.target, ctx, true);
				compileNode(idx.index, ctx, true);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "delete", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
			} else {
				compileNode(un.expr, ctx, false);
				mv.visitInsn(Opcodes.ICONST_1);
			}
			if (needResult) {
				boxBoolean(mv);
			} else {
				mv.visitInsn(Opcodes.POP);
			}
		}
	}

	private static void compileTypeOf(Node.TypeOfExpr typeOf, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (typeOf.expr instanceof Node.IdentifierExpr ident) {
			LocalVar var = ctx.getLocal(ident.name);
			if (var != null) {
				compileNode(ident, ctx, true);
			} else {
				loadIdentifier(ctx, ident.name);
			}
		} else {
			compileNode(typeOf.expr, ctx, true);
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "typeOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static String compileArgsAndGetDesc(List<Node> args, CompileContext ctx) {
		StringBuilder desc = new StringBuilder("(Ljava/lang/Object;");
		for (Node arg : args) {
			if (ENABLE_NUMERIC_SPECIALIZATION && inferVarType(arg, ctx) == VarType.DOUBLE) {
				compileNodeAsDouble(arg, ctx);
				desc.append("D");
			} else {
				compileNode(arg, ctx, true);
				desc.append("Ljava/lang/Object;");
			}
		}
		desc.append(")Ljava/lang/Object;");
		return desc.toString();
	}

	private static String compileArgsAndGetDescDouble(List<Node> args, CompileContext ctx) {
		StringBuilder desc = new StringBuilder("(Ljava/lang/Object;");
		for (Node arg : args) {
			if (ENABLE_NUMERIC_SPECIALIZATION && inferVarType(arg, ctx) == VarType.DOUBLE) {
				compileNodeAsDouble(arg, ctx);
				desc.append("D");
			} else {
				compileNode(arg, ctx, true);
				desc.append("Ljava/lang/Object;");
			}
		}
		desc.append(")D");
		return desc.toString();
	}

	private static boolean hasSpreadArg(List<Node> nodes) {
		if (nodes == null) return false;
		for (Node n : nodes) if (n instanceof Node.SpreadExpr) return true;
		return false;
	}

	private static void compileFlattenedSpreadArgs(List<Node> args, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		pushInt(mv, args.size());
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		for (int i = 0; i < args.size(); i++) {
			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i);
			compileNode(args.get(i), ctx, true);
			mv.visitInsn(Opcodes.AASTORE);
		}
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "flattenSpreadArgs", "(L" + IN_JSContext + ";[Ljava/lang/Object;)[Ljava/lang/Object;", false);
	}

	private static void compileCall(Node.CallExpr call, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (isMathCall(call, ctx)) {
			Node.MemberAccessExpr member     = (Node.MemberAccessExpr) call.callee;
			String                mathMethod = member.property;
			int                   argc       = call.arguments.size();
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			compileNode(call.arguments.get(0), ctx, true);
			if (argc == 2) {
				compileNode(call.arguments.get(1), ctx, true);
			}
			String desc = (argc == 1)
			 ? "(L" + IN_JSContext + ";Ljava/lang/Object;)Ljava/lang/Object;"
			 : "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;";
			mv.visitInvokeDynamicInsn(mathMethod, desc, BSM_MATH_CALL);
			if (!needResult) {
				mv.visitInsn(Opcodes.POP);
			}
			return;
		}
		if (call.callee instanceof Node.IdentifierExpr evalIdent && "eval".equals(evalIdent.name)) {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			compileIdentifier(evalIdent, ctx); // evalFn
			if (hasSpreadArg(call.arguments)) {
				compileFlattenedSpreadArgs(call.arguments, ctx);
			} else {
				pushInt(mv, call.arguments.size());
				mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
				for (int i = 0; i < call.arguments.size(); i++) {
					mv.visitInsn(Opcodes.DUP);
					pushInt(mv, i);
					compileNode(call.arguments.get(i), ctx, true);
					mv.visitInsn(Opcodes.AASTORE);
				}
			}
			mv.visitInsn(ctx.strictMode ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
			mv.visitLdcInsn(ctx.immutableFnNames.isEmpty() ? "" : String.join(",", ctx.immutableFnNames));
			mv.visitLdcInsn(ctx.constVars.isEmpty() ? "" : String.join(",", ctx.constVars));
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "directEval",
			 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;ZLjava/lang/String;Ljava/lang/String;)Ljava/lang/Object;", false);
			if (!needResult) {
				mv.visitInsn(Opcodes.POP);
			}
			return;
		}
		if (hasSpreadArg(call.arguments)) {
			if (call.callee instanceof Node.SuperExpr) {
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				compileIdentifier(new Node.IdentifierExpr("this", call.line, call.column), ctx);
				compileFlattenedSpreadArgs(call.arguments, ctx);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "callSuperConstructor",
				 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
			} else if (call.callee instanceof Node.IndexAccessExpr idx) {
				compileNode(idx.target, ctx, true);
				compileNode(idx.index, ctx, true);
				compileFlattenedSpreadArgs(call.arguments, ctx);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "invokeIndex",
				 "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
			} else {
				boolean isMember = (call.callee instanceof Node.MemberAccessExpr);
				Node    target   = isMember ? ((Node.MemberAccessExpr) call.callee).target : call.callee;
				String  name     = isMember ? ((Node.MemberAccessExpr) call.callee).property : "$invoke$";
				if (target instanceof Node.SuperExpr) {
					compileIdentifier(new Node.IdentifierExpr("this", call.line, call.column), ctx);
					compileFlattenedSpreadArgs(call.arguments, ctx);
					mv.visitLdcInsn("__magic_super_" + name);
				} else {
					compileNode(target, ctx, true);
					compileFlattenedSpreadArgs(call.arguments, ctx);
					mv.visitLdcInsn(name);
				}
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "invokeGeneric",
				 "(Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;", false);
			}
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}
		if (call.callee instanceof Node.SuperExpr) {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			compileIdentifier(new Node.IdentifierExpr("this", call.line, call.column), ctx);
			pushInt(mv, call.arguments.size());
			mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
			for (int i = 0; i < call.arguments.size(); i++) {
				mv.visitInsn(Opcodes.DUP);
				pushInt(mv, i);
				compileNode(call.arguments.get(i), ctx, true);
				mv.visitInsn(Opcodes.AASTORE);
			}
			mv.visitMethodInsn(
			 Opcodes.INVOKESTATIC,
			 IN_JSLinker,
			 "callSuperConstructor",
			 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
			 false
			);
			if (!needResult) {
				mv.visitInsn(Opcodes.POP);
			}
			return;
		}

		if (call.callee instanceof Node.IdentifierExpr ident && ctx.isFunction && ctx.functionName != null && ctx.functionName.equals(ident.name)
		    && (ident.name.equals(ctx.selfRefName) || (ctx.getLocal(ident.name) == null && !ctx.capturedVars.contains(ident.name)))) {
			// 自递归单态直连调用 (Direct self-recursive monomorphic invocation on 'this')
			int arity = call.arguments.size();
			if (ctx.isDoubleSpecializedMethod && arity <= 3) {
				mv.visitVarInsn(Opcodes.ALOAD, 0); // this
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				mv.visitInsn(Opcodes.ACONST_NULL); // null
				for (int i = 0; i < arity; i++) {
					compileNodeAsDouble(call.arguments.get(i), ctx);
				}
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ctx.className, "call" + arity + "Double", getPrimDesc(arity), false);
				if (needResult) {
					boxDouble(mv);
				} else {
					mv.visitInsn(Opcodes.POP2);
				}
				return;
			}
			mv.visitVarInsn(Opcodes.ALOAD, 0); // this
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitInsn(Opcodes.ACONST_NULL); // thisObj
			if (arity <= 3) {
				for (int i = 0; i < arity; i++) {
					compileNode(call.arguments.get(i), ctx, true);
				}
				String desc = "(L" + IN_JSContext + ";Ljava/lang/Object;" + "Ljava/lang/Object;".repeat(arity) + ")Ljava/lang/Object;";
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ctx.className, "call" + arity, desc, false);
			} else {
				pushInt(mv, arity);
				mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
				for (int i = 0; i < arity; i++) {
					mv.visitInsn(Opcodes.DUP);
					pushInt(mv, i);
					compileNode(call.arguments.get(i), ctx, true);
					mv.visitInsn(Opcodes.AASTORE);
				}
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ctx.className, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
			}
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		if (call.callee instanceof Node.IndexAccessExpr idx) {
			compileNode(idx.target, ctx, true);
			compileNode(idx.index, ctx, true);
			pushInt(mv, call.arguments.size());
			mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
			for (int i = 0; i < call.arguments.size(); i++) {
				mv.visitInsn(Opcodes.DUP);
				pushInt(mv, i);
				compileNode(call.arguments.get(i), ctx, true);
				mv.visitInsn(Opcodes.AASTORE);
			}
			mv.visitMethodInsn(
			 Opcodes.INVOKESTATIC,
			 IN_JSLinker,
			 "invokeIndex",
			 "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
			 false
			);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		boolean isMember = (call.callee instanceof Node.MemberAccessExpr);
		Node    target   = isMember ? ((Node.MemberAccessExpr) call.callee).target : call.callee;
		String  name     = isMember ? ((Node.MemberAccessExpr) call.callee).property : "$invoke$";

		if (target instanceof Node.SuperExpr) {
			compileIdentifier(new Node.IdentifierExpr("this", call.line, call.column), ctx);
			String desc = compileArgsAndGetDesc(call.arguments, ctx);
			mv.visitInvokeDynamicInsn("invoke", desc, BSM_INVOKE, "__magic_super_" + name);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		compileNode(target, ctx, true);
		String desc = compileArgsAndGetDesc(call.arguments, ctx);
		mv.visitInvokeDynamicInsn("invoke", desc, BSM_INVOKE, name);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static void compileNew(Node.NewExpr newExpr, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		compileNode(newExpr.constructor, ctx, true);
		if (hasSpreadArg(newExpr.arguments)) {
			compileFlattenedSpreadArgs(newExpr.arguments, ctx);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "newGeneric",
			 "(Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}
		String desc = compileArgsAndGetDesc(newExpr.arguments, ctx);
		mv.visitInvokeDynamicInsn("new", desc, BSM_NEW);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static void compileObjectLiteral(Node.ObjectLiteralExpr objLit, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;

		boolean hasAccessors  = false;
		boolean hasComputed   = false;
		boolean hasDuplicates = false;
		Set<String> seenKeys  = null;
		for (var entry : objLit.entries) {
			if (entry.kind() != Node.PropertyKind.NORMAL) {
				hasAccessors = true;
			}
			if (entry.isComputed()) {
				hasComputed = true;
			} else if (entry.key() != null) {
				if (seenKeys == null) seenKeys = new HashSet<>();
				if (!seenKeys.add(entry.key())) {
					hasDuplicates = true;
				}
			}
		}

		if (hasAccessors || hasComputed || hasDuplicates) {
			mv.visitTypeInsn(Opcodes.NEW, IN_JSObject);
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_JSObject, "<init>", "()V", false);
			for (var entry : objLit.entries) {
				mv.visitInsn(Opcodes.DUP);
				if (entry.isComputed()) {
					if (entry.kind() == Node.PropertyKind.GETTER) {
						compileNode(entry.keyExpr(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toPropertyKey",
						 "(Ljava/lang/Object;)Ljava/lang/String;", false);
						compileNode(entry.value(), ctx, true);
						mv.visitTypeInsn(Opcodes.CHECKCAST, "hope/magic/js/runtime/JSFunction");
						mv.visitInsn(Opcodes.ACONST_NULL);
						mv.visitInsn(Opcodes.ICONST_1); // enumerable = true
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineAccessor",
						 "(Ljava/lang/String;Lhope/magic/js/runtime/JSFunction;Lhope/magic/js/runtime/JSFunction;Z)V", false);
					} else if (entry.kind() == Node.PropertyKind.SETTER) {
						compileNode(entry.keyExpr(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toPropertyKey",
						 "(Ljava/lang/Object;)Ljava/lang/String;", false);
						mv.visitInsn(Opcodes.ACONST_NULL);
						compileNode(entry.value(), ctx, true);
						mv.visitTypeInsn(Opcodes.CHECKCAST, "hope/magic/js/runtime/JSFunction");
						mv.visitInsn(Opcodes.ICONST_1); // enumerable = true
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineAccessor",
						 "(Ljava/lang/String;Lhope/magic/js/runtime/JSFunction;Lhope/magic/js/runtime/JSFunction;Z)V", false);
					} else {
						compileNode(entry.keyExpr(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toPropertyKey",
						 "(Ljava/lang/Object;)Ljava/lang/String;", false);
						compileNode(entry.value(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineOwnDataProperty",
						 "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					}
				} else {
					if (entry.kind() == Node.PropertyKind.GETTER) {
						mv.visitLdcInsn(entry.key());
						compileNode(entry.value(), ctx, true);
						mv.visitTypeInsn(Opcodes.CHECKCAST, "hope/magic/js/runtime/JSFunction");
						mv.visitInsn(Opcodes.ACONST_NULL);
						mv.visitInsn(Opcodes.ICONST_1); // enumerable = true
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineAccessor",
						 "(Ljava/lang/String;Lhope/magic/js/runtime/JSFunction;Lhope/magic/js/runtime/JSFunction;Z)V", false);
					} else if (entry.kind() == Node.PropertyKind.SETTER) {
						mv.visitLdcInsn(entry.key());
						mv.visitInsn(Opcodes.ACONST_NULL);
						compileNode(entry.value(), ctx, true);
						mv.visitTypeInsn(Opcodes.CHECKCAST, "hope/magic/js/runtime/JSFunction");
						mv.visitInsn(Opcodes.ICONST_1); // enumerable = true
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineAccessor",
						 "(Ljava/lang/String;Lhope/magic/js/runtime/JSFunction;Lhope/magic/js/runtime/JSFunction;Z)V", false);
					} else if (entry.kind() == Node.PropertyKind.PROTO_SETTER) {
						compileNode(entry.value(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "setLiteralPrototype",
						 "(Ljava/lang/Object;)V", false);
					} else {
						mv.visitLdcInsn(entry.key());
						compileNode(entry.value(), ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "defineOwnDataProperty",
						 "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					}
				}
			}
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		// 预先在编译期推断完整 Shape，避免对象字面量构造过程中反复触发 3~5 次动态迁移与 putDoubleSlow
		JSShape   finalShape    = JSShape.ROOT;
		boolean[] isDoubleField = new boolean[objLit.entries.size()];
		long      doubleMask    = 0L;
		for (int i = 0; i < objLit.entries.size(); i++) {
			var     entry   = objLit.entries.get(i);
			int     propId  = SymbolTable.id(entry.key());
			VarType valType = inferVarType(entry.value(), ctx);
			boolean isNum = (valType == VarType.DOUBLE || valType == VarType.INT || valType == VarType.LONG
			                 || (entry.value() instanceof Node.LiteralExpr lit && lit.value instanceof Number));
			isDoubleField[i] = isNum;
			if (isNum && i < 64) {
				doubleMask |= (1L << i);
			}
			byte fieldType = isNum ? JSShape.TYPE_DOUBLE : JSShape.TYPE_OBJECT;
			finalShape = finalShape.addProperty(propId, fieldType);
		}

		int shapeId = JSShape.registerPrecomputedShape(finalShape);

		// 实例化 JSObject 并直传预构建 Shape、precomputed doubleMask 与词法 realm 的 Object.prototype
		// （后者由当前 cx 直接给出，避免每次字面量都走 ThreadLocal CURRENT.get()）
		mv.visitTypeInsn(Opcodes.NEW, IN_JSObject);
		mv.visitInsn(Opcodes.DUP);
		mv.visitFieldInsn(Opcodes.GETSTATIC, IN_JSShape, "PRECOMPUTED_SHAPES", "[L" + IN_JSShape + ";");
		pushInt(mv, shapeId);
		mv.visitInsn(Opcodes.AALOAD);
		pushLong(mv, doubleMask);
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "hope/magic/js/runtime/JSContext", "getObjectPrototype",
		 "()Lhope/magic/js/runtime/JSObject;", false);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_JSObject, "<init>", "(L" + IN_JSShape + ";JLhope/magic/js/runtime/JSObject;)V", false);

		// 槽位直接注入 (offset 已在编译期固定为 0, 1, 2...)
		for (int i = 0; i < objLit.entries.size(); i++) {
			var entry = objLit.entries.get(i);
			mv.visitInsn(Opcodes.DUP);
			// double 槽只有前 IN_OBJECT_PRIM_COUNT(4) 个是真正的 in-object 字段（prim 银行），
			// offset ≥ 4 的 double 槽走 overflow 数组（保持语义、省 32B/对象）
			if (i < 8 && !(isDoubleField[i] && i >= JSObject.IN_OBJECT_PRIM_COUNT)) {
				// 针对 In-Object Top 8 槽位直接发射 PUTFIELD，0 方法调用开销，C2 JIT 内联
				if (isDoubleField[i]) {
					compileNodeAsDouble(entry.value(), ctx);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false);
					mv.visitFieldInsn(Opcodes.PUTFIELD, IN_JSObject, "prim" + i, "J");
				} else {
					compileNode(entry.value(), ctx, true);
					mv.visitFieldInsn(Opcodes.PUTFIELD, IN_JSObject, "obj" + i, "Ljava/lang/Object;");
				}
			} else {
				// 溢出槽位回退
				pushInt(mv, i);
				if (isDoubleField[i]) {
					compileNodeAsDouble(entry.value(), ctx);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "setDoubleSlot", "(ID)V", false);
				} else {
					compileNode(entry.value(), ctx, true);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "setSlot", "(ILjava/lang/Object;)V", false);
				}
			}
		}
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static void compileArrayLiteral(Node.ArrayLiteralExpr arrLit, CompileContext ctx, boolean needResult) {
		MethodVisitor mv   = ctx.mv;
		int           size = arrLit.elements.size();
		if (size == 0) {
			mv.visitTypeInsn(Opcodes.NEW, IN_JSArray);
			mv.visitInsn(Opcodes.DUP);
			mv.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_JSArray, "<init>", "()V", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		// 空位（elision）在 AST 中以 null 占位；编译期直接物化为 JSArray.HOLE 哨兵，
		// 与显式 undefined 元素严格区分（[undefined] 有 0 号属性，[,] 没有）。
		boolean hasHole = false;
		for (Node elem : arrLit.elements) {
			if (elem == null) { hasHole = true; break; }
		}

		if (hasSpreadArg(arrLit.elements)) {
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			pushInt(mv, size);
			mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
			for (int i = 0; i < size; i++) {
				mv.visitInsn(Opcodes.DUP);
				pushInt(mv, i);
				compileArrayElementOrHole(arrLit.elements.get(i), ctx);
				mv.visitInsn(Opcodes.AASTORE);
			}
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "buildSpreadArray", "(L" + IN_JSContext + ";[Ljava/lang/Object;)L" + IN_JSArray + ";", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		boolean allNumeric = !hasHole;
		if (allNumeric) {
			for (Node elem : arrLit.elements) {
				VarType vt = inferVarType(elem, ctx);
				if (!isNumeric(vt) && !isNumericExpr(elem)) {
					allNumeric = false;
					break;
				}
			}
		}

		// P12: 全常量 double 字面量（[0,1,2,...]）按站点缓存一份不可变模板，所有执行共享同一 double[]
		// （首次写入时克隆 = COW），省掉每轮的元素填充与数组分配。
		boolean allConstNumeric = allNumeric && size > 0;
		if (allConstNumeric) {
			for (Node elem : arrLit.elements) {
				if (!(elem instanceof Node.LiteralExpr lit) || !(lit.value instanceof Number)) {
					allConstNumeric = false;
					break;
				}
			}
		}

		if (allConstNumeric) {
			int siteId = LITERAL_TEMPLATE_SITE_ID.getAndIncrement();
			int mark   = ctx.markTempSlots();
			try {
				int tmplSlot = ctx.allocTempSlot();
				pushInt(mv, siteId);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "sharedDoubleTemplateOrNull",
				 "(I)[D", false);
				mv.visitVarInsn(Opcodes.ASTORE, tmplSlot);
				mv.visitVarInsn(Opcodes.ALOAD, tmplSlot);
				Label haveTemplate = new Label();
				mv.visitJumpInsn(Opcodes.IFNONNULL, haveTemplate);
				pushInt(mv, size);
				mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_DOUBLE);
				for (int i = 0; i < size; i++) {
					mv.visitInsn(Opcodes.DUP);
					pushInt(mv, i);
					compileNodeAsDouble(arrLit.elements.get(i), ctx);
					mv.visitInsn(Opcodes.DASTORE);
				}
				mv.visitVarInsn(Opcodes.ASTORE, tmplSlot);
				pushInt(mv, siteId);
				mv.visitVarInsn(Opcodes.ALOAD, tmplSlot);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "registerSharedDoubleTemplate",
				 "(I[D)[D", false);
				mv.visitInsn(Opcodes.POP);
				mv.visitLabel(haveTemplate);
				mv.visitVarInsn(Opcodes.ALOAD, tmplSlot);
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "getArrayPrototypeInstance",
				 "()Lhope/magic/js/runtime/JSArray;", false);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "fromSharedDoubleElements",
				 "([DLhope/magic/js/runtime/JSObject;)L" + IN_JSArray + ";", false);
			} finally {
				ctx.resetTempSlots(mark);
			}
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		if (allNumeric) {
			pushInt(mv, size);
			mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_DOUBLE);
			for (int i = 0; i < size; i++) {
				mv.visitInsn(Opcodes.DUP);
				pushInt(mv, i);
				compileNodeAsDouble(arrLit.elements.get(i), ctx);
				mv.visitInsn(Opcodes.DASTORE);
			}
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "getArrayPrototypeInstance",
			 "()Lhope/magic/js/runtime/JSArray;", false);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "fromDoubleElements",
			 "([DLhope/magic/js/runtime/JSObject;)L" + IN_JSArray + ";", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		pushInt(mv, size);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		for (int i = 0; i < size; i++) {
			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i);
			compileArrayElementOrHole(arrLit.elements.get(i), ctx);
			mv.visitInsn(Opcodes.AASTORE);
		}
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "getArrayPrototypeInstance",
		 "()Lhope/magic/js/runtime/JSArray;", false);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSArray, "fromElements",
		 "([Ljava/lang/Object;Lhope/magic/js/runtime/JSObject;)L" + IN_JSArray + ";", false);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	/** 数组字面量元素：null 表示 elision 空位，压入 HOLE 哨兵；其余正常编译。 */
	private static void compileArrayElementOrHole(Node elem, CompileContext ctx) {
		if (elem == null) {
			ctx.mv.visitFieldInsn(Opcodes.GETSTATIC, IN_JSArray, "HOLE", "Ljava/lang/Object;");
		} else {
			compileNode(elem, ctx, true);
		}
	}

	private static void compileRegExp(Node.RegExpLiteral regLit, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		mv.visitTypeInsn(Opcodes.NEW, Type.getInternalName(JSRegExp.class));
		mv.visitInsn(Opcodes.DUP);
		mv.visitLdcInsn(regLit.pattern);
		mv.visitLdcInsn(regLit.flags);
		mv.visitMethodInsn(Opcodes.INVOKESPECIAL, Type.getInternalName(JSRegExp.class), "<init>", "(Ljava/lang/String;Ljava/lang/String;)V", false);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	private static void compileFunctionExpr(Node.FunctionExpr funcExpr, CompileContext ctx, boolean needResult) {
		String funcClass = generateFunctionClass(funcExpr.name, funcExpr.params, funcExpr.body, funcExpr.isAsync, true);
		if (needResult) {
			instantiateFunction(ctx, funcClass);
		}
	}

	private static void compileFunctionDecl(Node.FunctionDecl funcDecl, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (!ctx.isFunction) {
			// 顶层函数已在 __initGlobals__ 中统一实例化并注册到全局槽位，执行阶段无需重复生成类或赋值
			if (needResult) {
				visitUndefined(mv);
			}
			return;
		}
		if (ctx.capturedVars.contains(funcDecl.name) && ctx.scopeSlot >= 0) {
			if (needResult) {
				visitUndefined(mv);
			}
			return;
		}
		LocalVar var = ctx.getLocal(funcDecl.name);
		if (var == null) {
			String funcClass = generateFunctionClass(funcDecl.name, funcDecl.params, funcDecl.body, funcDecl.isAsync);
			int    slot      = JSContext.getGlobalSlot(funcDecl.name);
			mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
			pushInt(mv, slot);
			instantiateFunction(ctx, funcClass);
			mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);
		}
		if (needResult) {
			visitUndefined(mv);
		}
	}

	private static void compileClassDecl(Node.ClassDecl classDecl, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;

		// push cx
		mv.visitVarInsn(Opcodes.ALOAD, 1); // cx

		// evaluate superClass (or null)
		if (classDecl.superClass != null) {
			compileNode(classDecl.superClass, ctx, true);
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}

		// className (String or null)
		if (classDecl.name != null) {
			mv.visitLdcInsn(classDecl.name);
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}

		// methods array: [name0, fn0, kind0, name1, fn1, kind1, ...]
		int methodCount = classDecl.methods.size();
		pushInt(mv, methodCount * 3);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		for (int i = 0; i < methodCount; i++) {
			Node.FunctionDecl m = classDecl.methods.get(i);
			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3);
			mv.visitLdcInsn(m.name);
			mv.visitInsn(Opcodes.AASTORE);

			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3 + 1);
			String mClass = generateFunctionClass(m.name, m.params, m.body, m.isAsync);
			instantiateFunction(ctx, mClass);
			mv.visitInsn(Opcodes.AASTORE);

			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3 + 2);
			pushInt(mv, m.kind.ordinal());
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
			mv.visitInsn(Opcodes.AASTORE);
		}

		// staticMethods array: [name0, fn0, kind0, ...]
		int staticCount = classDecl.staticMethods.size();
		pushInt(mv, staticCount * 3);
		mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		for (int i = 0; i < staticCount; i++) {
			Node.FunctionDecl sm = classDecl.staticMethods.get(i);
			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3);
			mv.visitLdcInsn(sm.name);
			mv.visitInsn(Opcodes.AASTORE);

			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3 + 1);
			String smClass = generateFunctionClass(sm.name, sm.params, sm.body, sm.isAsync);
			instantiateFunction(ctx, smClass);
			mv.visitInsn(Opcodes.AASTORE);

			mv.visitInsn(Opcodes.DUP);
			pushInt(mv, i * 3 + 2);
			pushInt(mv, sm.kind.ordinal());
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
			mv.visitInsn(Opcodes.AASTORE);
		}

		// constructor JSFunction (or null)
		if (classDecl.constructor != null) {
			String ctorClass = generateFunctionClass("constructor", classDecl.constructor.params, classDecl.constructor.body, false);
			instantiateFunction(ctx, ctorClass);
		} else {
			mv.visitInsn(Opcodes.ACONST_NULL);
		}

		// Call JavaClassExtender.defineClass
		mv.visitMethodInsn(
		 Opcodes.INVOKESTATIC,
		 "hope/magic/js/runtime/JavaClassExtender",
		 "defineClass",
		 "(Lhope/magic/js/runtime/JSContext;Ljava/lang/Object;Ljava/lang/String;[Ljava/lang/Object;[Ljava/lang/Object;Lhope/magic/js/runtime/JSFunction;)Lhope/magic/js/runtime/JSFunction;",
		 false
		);

		// Bind class name into scope
		if (classDecl.name != null) {
			if (!ctx.isFunction) {
				LocalVar temp = ctx.getLocal(classDecl.name);
				if (temp == null) temp = ctx.declareLocal(classDecl.name, VarType.OBJECT);
				mv.visitVarInsn(Opcodes.ASTORE, temp.slot);

				int slot = JSContext.getGlobalSlot(classDecl.name);
				mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				pushInt(mv, slot);
				mv.visitVarInsn(Opcodes.ALOAD, temp.slot);
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSContext, "setSlot", "(ILjava/lang/Object;)V", false);

				if (needResult) {
					mv.visitVarInsn(Opcodes.ALOAD, temp.slot);
				}
			} else {
				if (ctx.capturedVars.contains(classDecl.name) && ctx.scopeSlot >= 0) {
					LocalVar temp = ctx.declareLocal("__temp_class_" + classDecl.name, VarType.OBJECT);
					mv.visitVarInsn(Opcodes.ASTORE, temp.slot);

					mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					mv.visitLdcInsn(classDecl.name);
					mv.visitVarInsn(Opcodes.ALOAD, temp.slot);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);

					if (needResult) {
						mv.visitVarInsn(Opcodes.ALOAD, temp.slot);
					}
				} else {
					LocalVar var = ctx.getLocal(classDecl.name);
					if (var == null) var = ctx.declareLocal(classDecl.name, VarType.OBJECT);
					if (needResult) {
						mv.visitInsn(Opcodes.DUP);
					}
					mv.visitVarInsn(Opcodes.ASTORE, var.slot);
				}
			}
		} else {
			if (!needResult) {
				mv.visitInsn(Opcodes.POP);
			}
		}
	}

	/** @see JSFunction#call0Double(JSContext, Object) */
	private static String getPrimDesc(int arity) {
		return switch (arity) {
			case 0 -> "(L" + IN_JSContext + ";Ljava/lang/Object;)D";
			case 1 -> "(L" + IN_JSContext + ";Ljava/lang/Object;D)D";
			case 2 -> "(L" + IN_JSContext + ";Ljava/lang/Object;DD)D";
			case 3 -> "(L" + IN_JSContext + ";Ljava/lang/Object;DDD)D";
			case 4 -> "(L" + IN_JSContext + ";Ljava/lang/Object;DDDD)D";
			default -> throw new IllegalArgumentException("Unsupported arity: " + arity);
		};
	}

	private static boolean isParamStrictlyNumeric(String name, Node node) {
		if (node == null) return false;
		if (node instanceof Node.BinaryExpr bin) {
			TokenType op      = bin.op;
			boolean   isLeft  = bin.left instanceof Node.IdentifierExpr id && id.name.equals(name);
			boolean   isRight = bin.right instanceof Node.IdentifierExpr id && id.name.equals(name);
			if (isLeft || isRight) {
				if (isNumericBinaryOp(op)) {
					return true;
				}
			}
			return isParamStrictlyNumeric(name, bin.left) || isParamStrictlyNumeric(name, bin.right);
		}
		if (node instanceof Node.UnaryExpr un) {
			if (un.expr instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				if (isNumericUnaryOp(un.op)) return true;
			}
			return isParamStrictlyNumeric(name, un.expr);
		}
		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, null)) {
				for (Node arg : call.arguments) {
					if (arg instanceof Node.IdentifierExpr id && id.name.equals(name)) {
						return true;
					}
				}
			}
		}
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) if (isParamStrictlyNumeric(name, s)) return true;
		} else if (node instanceof Node.BlockStmt b) {
			for (Node s : b.statements) if (isParamStrictlyNumeric(name, s)) return true;
		} else if (node instanceof Node.IfStmt ifStmt) {
			if (isParamStrictlyNumeric(name, ifStmt.condition)) return true;
			if (isParamStrictlyNumeric(name, ifStmt.thenBranch)) return true;
			if (isParamStrictlyNumeric(name, ifStmt.elseBranch)) return true;
		} else if (node instanceof Node.WhileStmt w) {
			if (isParamStrictlyNumeric(name, w.condition)) return true;
			if (isParamStrictlyNumeric(name, w.body)) return true;
		} else if (node instanceof Node.DoWhileStmt dw) {
			if (isParamStrictlyNumeric(name, dw.condition)) return true;
			if (isParamStrictlyNumeric(name, dw.body)) return true;
		} else if (node instanceof Node.ForStmt f) {
			if (isParamStrictlyNumeric(name, f.init)) return true;
			if (isParamStrictlyNumeric(name, f.condition)) return true;
			if (isParamStrictlyNumeric(name, f.update)) return true;
			if (isParamStrictlyNumeric(name, f.body)) return true;
		} else if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr target && target.name.equals(name)) {
				if (assign.op != TokenType.ASSIGN && assign.op != TokenType.PLUS_ASSIGN) {
					return true;
				}
			}
			return isParamStrictlyNumeric(name, assign.value);
		} else if (node instanceof Node.ExprStmt exprStmt) {
			return isParamStrictlyNumeric(name, exprStmt.expr);
		} else if (node instanceof Node.ReturnStmt ret) {
			return isParamStrictlyNumeric(name, ret.value);
		} else if (node instanceof Node.VarDecl varDecl) {
			return isParamStrictlyNumeric(varDecl.name, varDecl.init);
		}
		return false;
	}

	private static boolean isIdentUsedInAmbiguousPlus(String name, Node node) {
		if (node == null || node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) return false;
		if (node instanceof Node.BinaryExpr bin && bin.op == TokenType.PLUS) {
			if ((bin.left instanceof Node.IdentifierExpr id && id.name.equals(name))
			    || (bin.right instanceof Node.IdentifierExpr id2 && id2.name.equals(name))) {
				return true;
			}
		}
		if (node instanceof Node.AssignExpr assign && assign.op == TokenType.PLUS_ASSIGN) {
			if (assign.target instanceof Node.IdentifierExpr id && id.name.equals(name)) {
				return true;
			}
		}
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && isIdentUsedInAmbiguousPlus(name, child)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	private static boolean isNumericFunction(Node.BlockStmt body, List<String> params, String functionName) {
		if (!ENABLE_NUMERIC_SPECIALIZATION || body == null || body.statements.isEmpty()) return false;

		for (String param : params) {
			if ("Math".equals(param) || !isParamStrictlyNumeric(param, body)
			    || isIdentUsedAsObject(param, body) || isIdentUsedInAmbiguousPlus(param, body)) {
				return false;
			}
		}

		List<Node.ReturnStmt> returns = new ArrayList<>();
		collectReturnStmts(body, returns);
		if (returns.isEmpty()) return false;
		Set<String>        numericNames = new HashSet<>(params);
		List<Node.VarDecl> varDecls     = new ArrayList<>();
		collectVarDecls(body, varDecls);
		for (Node.VarDecl vd : varDecls) {
			if ("Math".equals(vd.name)) return false;
			if (isVarStrictlyNumeric(vd.name, vd.init, body)) {
				numericNames.add(vd.name);
			}
		}
		for (Node.ReturnStmt ret : returns) {
			if (ret.value == null) return false;
			if (!isNumericReturnExpr(ret.value, numericNames, functionName)) {
				return false;
			}
		}
		return true;
	}

	private static boolean isVarStrictlyNumeric(String name, Node init, Node body) {
		if (init == null || !isNumericExpr(init)) return false;
		if (isIdentUsedAsObject(name, body)) return false;
		return !isAssignedNonNumeric(name, body);
	}

	private static boolean isAssignedNonNumeric(String name, Node node) {
		if (node == null) return false;
		if (node instanceof Node.AssignExpr assign) {
			if (assign.target instanceof Node.IdentifierExpr target && target.name.equals(name)) {
				if (assign.op == TokenType.ASSIGN) {
					if (assign.value instanceof Node.BinaryExpr bin) {
						if (bin.op == TokenType.PLUS) {
							if (isStringExpr(bin.left) || isStringExpr(bin.right)) return true;
						}
					} else if (!isNumericExpr(assign.value)) {
						return true;
					}
				} else if (assign.op == TokenType.PLUS_ASSIGN) {
					if (isStringExpr(assign.value)) return true;
				}
			}
		}
		boolean[] found = new boolean[1];
		forEachChildNode(node, child -> {
			if (!found[0] && isAssignedNonNumeric(name, child)) {
				found[0] = true;
			}
		});
		return found[0];
	}

	private static boolean isNumericReturnExpr(Node node, Set<String> params, String functionName) {
		if (node == null) return false;
		if (isMathCall(node, null)) return true;
		if (node instanceof Node.LiteralExpr lit) {
			return lit.value instanceof Number;
		}
		if (node instanceof Node.IdentifierExpr ident) {
			return params.contains(ident.name);
		}
		if (node instanceof Node.MemberAccessExpr mem) {
			return JSContext.isCurrentMathProtectorValid() && mem.target instanceof Node.IdentifierExpr t && t.name.equals("Math");
		}
		if (node instanceof Node.BinaryExpr bin) {
			if (isNumericBinaryOp(bin.op)) {
				return isNumericReturnExpr(bin.left, params, functionName)
				       && isNumericReturnExpr(bin.right, params, functionName);
			}
			if (bin.op == TokenType.PLUS) {
				return isNumericReturnExpr(bin.left, params, functionName)
				       && isNumericReturnExpr(bin.right, params, functionName)
				       && hasProvenNumericExpr(bin.left, params, functionName)
				       && hasProvenNumericExpr(bin.right, params, functionName);
			}
			return false;
		}
		if (node instanceof Node.UnaryExpr un) {
			return isNumericUnaryOp(un.op) && isNumericReturnExpr(un.expr, params, functionName);
		}
		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, null)) {
				return true;
			}
			if (isKnownNumericCall(call)) {
				return true;
			}
			if (call.callee instanceof Node.IdentifierExpr ident && ident.name.equals(functionName)) {
				return true;
			}
			return JSContext.isCurrentMathProtectorValid() && call.callee instanceof Node.MemberAccessExpr mem && mem.target instanceof Node.IdentifierExpr t && t.name.equals("Math");
		}
		if (node instanceof Node.TernaryExpr ternary) {
			return isNumericReturnExpr(ternary.thenExpr, params, functionName)
			       && isNumericReturnExpr(ternary.elseExpr, params, functionName);
		}
		return false;
	}

	private static boolean hasProvenNumericExpr(Node node, Set<String> params, String functionName) {
		if (node == null) return false;
		if (node instanceof Node.LiteralExpr lit && lit.value instanceof Number) return true;
		if (node instanceof Node.IdentifierExpr ident && params != null && params.contains(ident.name)) return true;
		if (node instanceof Node.BinaryExpr bin) {
			if (bin.op == TokenType.PLUS) {
				return hasProvenNumericExpr(bin.left, params, functionName) && hasProvenNumericExpr(bin.right, params, functionName);
			}
			return isNumericBinaryOp(bin.op);
		}
		if (node instanceof Node.UnaryExpr un) {
			return isNumericUnaryOp(un.op);
		}
		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, null)) return true;
			if (isKnownNumericCall(call)) return true;
			if (functionName != null && call.callee instanceof Node.IdentifierExpr ident && ident.name.equals(functionName)) {
				return true;
			}
			return JSContext.isCurrentMathProtectorValid() && call.callee instanceof Node.MemberAccessExpr mem && mem.target instanceof Node.IdentifierExpr t && t.name.equals("Math");
		}
		return false;
	}

	private static void collectReturnStmts(Node node, List<Node.ReturnStmt> out) {
		if (node == null) return;
		if (node instanceof Node.ReturnStmt ret) {
			out.add(ret);
		} else {
			forEachChildStmt(node, s -> collectReturnStmts(s, out));
		}
	}

	private static boolean usesArguments(Node node) {
		if (node == null) return false;
		if (node instanceof Node.IdentifierExpr ident) {
			return "arguments".equals(ident.name);
		}
		if (node instanceof Node.FunctionExpr || node instanceof Node.FunctionDecl) {
			return false;
		}
		if (node instanceof Node.BlockStmt block) {
			for (Node s : block.statements) {
				if (usesArguments(s)) return true;
			}
			return false;
		}
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) {
				if (usesArguments(s)) return true;
			}
			return false;
		}
		if (node instanceof Node.ExprStmt exprStmt) return usesArguments(exprStmt.expr);
		if (node instanceof Node.ReturnStmt ret) return usesArguments(ret.value);
		if (node instanceof Node.ThrowStmt thr) return usesArguments(thr.expr);
		if (node instanceof Node.IfStmt ifStmt) {
			return usesArguments(ifStmt.condition) || usesArguments(ifStmt.thenBranch) || usesArguments(ifStmt.elseBranch);
		}
		if (node instanceof Node.WhileStmt whileStmt) {
			return usesArguments(whileStmt.condition) || usesArguments(whileStmt.body);
		}
		if (node instanceof Node.DoWhileStmt doWhile) {
			return usesArguments(doWhile.body) || usesArguments(doWhile.condition);
		}
		if (node instanceof Node.ForStmt forStmt) {
			return usesArguments(forStmt.init) || usesArguments(forStmt.condition) || usesArguments(forStmt.update) || usesArguments(forStmt.body);
		}
		if (node instanceof Node.ForOfStmt forOf) {
			return usesArguments(forOf.iterable) || usesArguments(forOf.body);
		}
		if (node instanceof Node.ForInStmt forIn) {
			return usesArguments(forIn.object) || usesArguments(forIn.body);
		}
		if (node instanceof Node.TryStmt tryStmt) {
			return usesArguments(tryStmt.tryBlock) || usesArguments(tryStmt.catchBlock) || usesArguments(tryStmt.finallyBlock);
		}
		if (node instanceof Node.SwitchStmt sw) {
			if (usesArguments(sw.discriminant)) return true;
			for (var c : sw.cases) {
				if (usesArguments(c.test)) return true;
				for (Node s : c.consequent) if (usesArguments(s)) return true;
			}
			return false;
		}
		if (node instanceof Node.BinaryExpr bin) return usesArguments(bin.left) || usesArguments(bin.right);
		if (node instanceof Node.UnaryExpr un) return usesArguments(un.expr);
		if (node instanceof Node.TypeOfExpr typeOf) return usesArguments(typeOf.expr);
		if (node instanceof Node.VoidExpr voidExpr) return usesArguments(voidExpr.expr);
		if (node instanceof Node.AwaitExpr awaitExpr) return usesArguments(awaitExpr.expr);
		if (node instanceof Node.DynamicImportExpr dyn) return usesArguments(dyn.specifier);
		if (node instanceof Node.ClassDecl cls) return usesArguments(cls.superClass);
		if (node instanceof Node.AssignExpr assign) return usesArguments(assign.target) || usesArguments(assign.value);
		if (node instanceof Node.MemberAccessExpr mem) return usesArguments(mem.target);
		if (node instanceof Node.IndexAccessExpr idx) return usesArguments(idx.target) || usesArguments(idx.index);
		if (node instanceof Node.CallExpr call) {
			if (usesArguments(call.callee)) return true;
			for (Node arg : call.arguments) if (usesArguments(arg)) return true;
			return false;
		}
		if (node instanceof Node.NewExpr newExpr) {
			if (usesArguments(newExpr.constructor)) return true;
			for (Node arg : newExpr.arguments) if (usesArguments(arg)) return true;
			return false;
		}
		if (node instanceof Node.TernaryExpr ter) {
			return usesArguments(ter.condition) || usesArguments(ter.thenExpr) || usesArguments(ter.elseExpr);
		}
		if (node instanceof Node.SpreadExpr se) return usesArguments(se.expr);
		if (node instanceof Node.ArrayLiteralExpr arr) {
			for (Node elem : arr.elements) if (usesArguments(elem)) return true;
			return false;
		}
		if (node instanceof Node.ObjectLiteralExpr obj) {
			for (var entry : obj.entries) {
				if (entry.isComputed() && usesArguments(entry.keyExpr())) return true;
				if (usesArguments(entry.value())) return true;
			}
			return false;
		}
		if (node instanceof Node.VarDecl vd) return usesArguments(vd.init);
		return false;
	}

	public static String generateFunctionClass(List<String> params, Node.BlockStmt body) {
		return generateFunctionClass(null, params, body, false);
	}

	public static String generateFunctionClass(String functionName, List<String> params, Node.BlockStmt body) {
		return generateFunctionClass(functionName, params, body, false);
	}

	public static String generateFunctionClass(String functionName, List<String> params, Node.BlockStmt body,
	                                           boolean isAsync) {
		return generateFunctionClass(functionName, params, body, isAsync, false);
	}

	public static String generateFunctionClass(String functionName, List<String> params, Node.BlockStmt body,
	                                           boolean isAsync, boolean isFunctionExpr) {
		Map<Node, String> cache = CURRENT_FUNC_CACHE.get();
		if (cache != null && body != null) {
			String cached = cache.get(body);
			if (cached != null) {
				return cached;
			}
		}

		boolean isCacheOwner = (cache == null);
		if (isCacheOwner) {
			cache = new IdentityHashMap<>();
			CURRENT_FUNC_CACHE.set(cache);
		}
		boolean isNumericOwner = (CURRENT_NUMERIC_METHODS.get() == null);
		if (isNumericOwner && body != null) {
			CURRENT_NUMERIC_METHODS.set(analyzeNumericMethods(body));
		}
		Set<String> prevOuterNames       = CURRENT_OUTER_NAMES.get();
		Set<String> prevConstVars        = CURRENT_CONST_VARS.get();
		Set<String> prevImmutableFnNames = CURRENT_IMMUTABLE_FN_NAMES.get();
		Boolean     prevStrictMode       = CURRENT_STRICT_MODE.get();
		try {
			Set<String> localDeclared = new HashSet<>();
			if (params != null) localDeclared.addAll(params);
			if (body != null) {
				List<Node.VarDecl> vds = new ArrayList<>();
				collectVarDecls(body, vds);
				for (Node.VarDecl d : vds) localDeclared.add(d.name);
				List<Node.FunctionDecl> fds = new ArrayList<>();
				collectFunctionDecls(new Node.Program(body.statements, body.line, body.column), fds);
				for (Node.FunctionDecl fd : fds) if (fd.name != null) localDeclared.add(fd.name);
				List<Node.ClassDecl> cds = new ArrayList<>();
				collectClassDecls(new Node.Program(body.statements, body.line, body.column), cds);
				for (Node.ClassDecl cd : cds) if (cd.name != null) localDeclared.add(cd.name);
			}
			String selfExprName = (isFunctionExpr && functionName != null && !functionName.isEmpty() && !localDeclared.contains(functionName))
			 ? functionName : null;

			Set<String> nextOuterNames = new HashSet<>();
			if (prevOuterNames != null) nextOuterNames.addAll(prevOuterNames);
			nextOuterNames.addAll(localDeclared);
			CURRENT_OUTER_NAMES.set(nextOuterNames);

			Set<String> nextConstVars = new HashSet<>();
			if (prevConstVars != null) nextConstVars.addAll(prevConstVars);
			nextConstVars.removeAll(localDeclared);
			if (body != null) {
				nextConstVars.addAll(collectDirectConstVars(body));
			}
			CURRENT_CONST_VARS.set(nextConstVars);

			boolean nextStrictMode = Boolean.TRUE.equals(prevStrictMode) || (body != null && hasUseStrictDirective(body.statements));
			CURRENT_STRICT_MODE.set(nextStrictMode);

			Set<String> nextImmutableFnNames = new HashSet<>();
			if (prevImmutableFnNames != null) nextImmutableFnNames.addAll(prevImmutableFnNames);
			nextImmutableFnNames.removeAll(localDeclared);
			if (selfExprName != null) {
				nextImmutableFnNames.add(selfExprName);
			}
			CURRENT_IMMUTABLE_FN_NAMES.set(nextImmutableFnNames);
			String funcClassName = "hope/magic/gen/MagicJSFunction_" + SCRIPT_ID.incrementAndGet();
			if (body != null) {
				cache.put(body, funcClassName);
			}
			String dotClassName = funcClassName.replace('/', '.');
			if (functionName != null && !functionName.isEmpty()) {
				FUNCTION_NAMES.put(dotClassName, functionName);
			}
			String sourceFile = CURRENT_SOURCE_FILE.get();
			if (sourceFile == null || sourceFile.isEmpty()) sourceFile = "eval.js";
			if (ChainedCallSite.TRACK_CALLER_META) {
				ChainedCallSite.recordCensusFunction(dotClassName, functionName, sourceFile, body != null ? body.line : -1);
			}
			ClassWriter cw = new FastClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
			cw.visitSource(sourceFile, null);
			cw.visit(Opcodes.V1_8, Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL, funcClassName, null, IN_JSCallableObject, isAsync
			 ? new String[]{"hope/magic/js/runtime/JSLinker$AsyncJSFunction"}
			 : null);

			// public JSContext cx;
			cw.visitField(Opcodes.ACC_PUBLIC, "cx", "L" + IN_JSContext + ";", null, null).visitEnd();
			// public JSObject scope;
			cw.visitField(Opcodes.ACC_PUBLIC, "scope", "L" + IN_JSObject + ";", null, null).visitEnd();

			// <init>(JSContext cx, JSObject scope)
			MethodVisitor initCxScopeMv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + IN_JSContext + ";L" + IN_JSObject + ";)V", null, null);
			initCxScopeMv.visitCode();
			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 0);
			initCxScopeMv.visitMethodInsn(Opcodes.INVOKESPECIAL, IN_JSCallableObject, "<init>", "()V", false);
			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 0);
			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 1);
			initCxScopeMv.visitFieldInsn(Opcodes.PUTFIELD, funcClassName, "cx", "L" + IN_JSContext + ";");
			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 0);
			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 2);
			initCxScopeMv.visitFieldInsn(Opcodes.PUTFIELD, funcClassName, "scope", "L" + IN_JSObject + ";");

			initCxScopeMv.visitVarInsn(Opcodes.ALOAD, 0);
			if (functionName != null) {
				initCxScopeMv.visitLdcInsn(functionName);
			} else {
				initCxScopeMv.visitInsn(Opcodes.ACONST_NULL);
			}
			pushInt(initCxScopeMv, params.size());
			initCxScopeMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "initUserFunction", "(L" + IN_JSObject + ";Ljava/lang/String;I)V", false);

			initCxScopeMv.visitInsn(Opcodes.RETURN);
			initCxScopeMv.visitMaxs(3, 3);
			initCxScopeMv.visitEnd();

			// <init>(JSContext cx)
			MethodVisitor initCxMv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "(L" + IN_JSContext + ";)V", null, null);
			initCxMv.visitCode();
			initCxMv.visitVarInsn(Opcodes.ALOAD, 0);
			initCxMv.visitVarInsn(Opcodes.ALOAD, 1);
			initCxMv.visitInsn(Opcodes.ACONST_NULL);
			initCxMv.visitMethodInsn(Opcodes.INVOKESPECIAL, funcClassName, "<init>", "(L" + IN_JSContext + ";L" + IN_JSObject + ";)V", false);
			initCxMv.visitInsn(Opcodes.RETURN);
			initCxMv.visitMaxs(3, 2);
			initCxMv.visitEnd();

			// <init>()
			MethodVisitor initMv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
			initMv.visitCode();
			initMv.visitVarInsn(Opcodes.ALOAD, 0);
			initMv.visitInsn(Opcodes.ACONST_NULL);
			initMv.visitInsn(Opcodes.ACONST_NULL);
			initMv.visitMethodInsn(Opcodes.INVOKESPECIAL, funcClassName, "<init>", "(L" + IN_JSContext + ";L" + IN_JSObject + ";)V", false);
			initMv.visitInsn(Opcodes.RETURN);
			initMv.visitMaxs(3, 1);
			initMv.visitEnd();

			boolean     hasArguments     = usesArguments(body) && !params.contains("arguments");
			int         paramCount       = params.size();
			Set<String> thisFuncCaptured = findCapturedVarsInFunction(params, body, selfExprName);

			if (isAsync) {
				// call(cx, thisObj, args) -> JSLinker.runAsync(this, cx, thisObj, args)
				MethodVisitor callMv = cw.visitMethod(
				 Opcodes.ACC_PUBLIC,
				 "call",
				 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
				 null,
				 new String[]{"java/lang/Throwable"}
				);
				callMv.visitCode();
				callMv.visitVarInsn(Opcodes.ALOAD, 0); // this
				callMv.visitVarInsn(Opcodes.ALOAD, 1); // cx
				callMv.visitVarInsn(Opcodes.ALOAD, 2); // thisObj
				callMv.visitVarInsn(Opcodes.ALOAD, 3); // args
				callMv.visitMethodInsn(
				 Opcodes.INVOKESTATIC,
				 IN_JSLinker,
				 "runAsync",
				 "(Lhope/magic/js/runtime/JSLinker$AsyncJSFunction;L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Lhope/magic/js/runtime/JSPromise;",
				 false
				);
				callMv.visitInsn(Opcodes.ARETURN);
				callMv.visitMaxs(0, 0);
				callMv.visitEnd();

				// call0..call3 桥接转发
				generateCallBridges(cw, funcClassName);

				// callAsync(cx, thisObj, args) 编译实际异步函数体
				MethodVisitor asyncMv = cw.visitMethod(
				 Opcodes.ACC_PUBLIC,
				 "callAsync",
				 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
				 null,
				 new String[]{"java/lang/Throwable"}
				);
				asyncMv.visitCode();

				ensureContext(asyncMv, funcClassName);
				if (SLOPPY_GLOBAL_THIS) {
					emitResolveSloppyThis(asyncMv);
				}

				Node.Program   fakeProg = new Node.Program(body.statements, body.line, body.column);
				CompileContext ctx      = createCompileContext(asyncMv, funcClassName, fakeProg, functionName, false);
				ctx.isFunction = true;
				ctx.isAsync = true;
				ctx.paramNames.addAll(params);
				ctx.locals.put("this", new LocalVar(2, VarType.OBJECT));

				ctx.capturedVars.clear();
				ctx.capturedVars.addAll(thisFuncCaptured);
				ctx.nextLocalSlot = 4; // slot 0=this, 1=cx, 2=thisObj, 3=args
				if (!thisFuncCaptured.isEmpty()) {
					ctx.scopeSlot = ctx.allocTempSlot();
					asyncMv.visitVarInsn(Opcodes.ALOAD, 0); // this
					asyncMv.visitFieldInsn(Opcodes.GETFIELD, funcClassName, "scope", "L" + IN_JSObject + ";");
					asyncMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createScope", "(L" + IN_JSObject + ";)L" + IN_JSObject + ";", false);
					asyncMv.visitVarInsn(Opcodes.ASTORE, ctx.scopeSlot);
				}
				if (selfExprName != null) {
					ctx.selfRefName = selfExprName;
					if (thisFuncCaptured.contains(selfExprName)) {
						asyncMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
						asyncMv.visitLdcInsn(selfExprName);
						asyncMv.visitVarInsn(Opcodes.ALOAD, 0);
						asyncMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
						ctx.hoistedScopeVars.add(selfExprName);
					} else {
						ctx.locals.put(selfExprName, new LocalVar(0, VarType.OBJECT));
					}
				}
				for (int i = 0; i < params.size(); i++) {
					String p = params.get(i);
					if (thisFuncCaptured.contains(p)) {
						asyncMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
						asyncMv.visitLdcInsn(p);
						loadArgSafe(asyncMv, 3, i);
						asyncMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
						ctx.hoistedScopeVars.add(p);
					} else {
						LocalVar var = ctx.declareLocal(p, VarType.OBJECT);
						loadArgSafe(asyncMv, 3, i);
						asyncMv.visitVarInsn(Opcodes.ASTORE, var.slot);
					}
				}
				if (hasArguments) {
					LocalVar argVar = ctx.declareLocal("arguments", VarType.OBJECT);
					asyncMv.visitVarInsn(Opcodes.ALOAD, 0); // this
					asyncMv.visitVarInsn(Opcodes.ALOAD, 3); // args
					asyncMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createArguments", "(Lhope/magic/js/runtime/JSFunction;[Ljava/lang/Object;)Lhope/magic/js/runtime/JSContext$JSArguments;", false);
					asyncMv.visitVarInsn(Opcodes.ASTORE, argVar.slot);
				}

				// 局部变量预先分配与提升
				hoistVariables(fakeProg, ctx);
				// 嵌套函数局部作用域与提升 (Nested Function Hoisting)
				hoistNestedFunctions(fakeProg, ctx);

				// Compile statements
				for (int i = 0; i < body.statements.size(); i++) {
					Node stmt = body.statements.get(i);
					compileNode(stmt, ctx, false);
				}

				visitUndefined(asyncMv);
				asyncMv.visitInsn(Opcodes.ARETURN);
				asyncMv.visitMaxs(0, 0);
				asyncMv.visitEnd();
			} else {
				boolean useCallMethod    = hasArguments || paramCount > 4;
				String  targetMethodName = !useCallMethod ? "call" + paramCount : "call";
				String targetMethodDesc = !useCallMethod
				 ? "(L" + IN_JSContext + ";Ljava/lang/Object;" + "Ljava/lang/Object;".repeat(paramCount) + ")Ljava/lang/Object;"
				 : "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;";

				boolean isNumFunc = !hasArguments && thisFuncCaptured.isEmpty() && (prevOuterNames == null || !prevOuterNames.contains("Math"))
				                    && isNumericFunction(body, params, functionName) && paramCount <= 4;

				ScriptConstCompileCtx scc      = ENABLE_CONST_FAST_VARIANTS ? CURRENT_SCRIPT_CONSTS.get() : null;
				Node.BlockStmt        fastBody = null;
				if (scc != null && body != null) {
					Set<String> shadowed = new HashSet<>();
					if (prevOuterNames != null) shadowed.addAll(prevOuterNames);
					if (params != null) shadowed.addAll(params);
					if (selfExprName != null) shadowed.add(selfExprName);
					if (thisFuncCaptured != null) shadowed.addAll(thisFuncCaptured);
					fastBody = ConstantFolder.substituteGlobalConstsInFunc(body, shadowed, scc.info().values(), scc.usedConstNames());
				}

				if (fastBody != null) {
					MethodVisitor csMv = cw.visitMethod(Opcodes.ACC_PUBLIC, "getScriptConstState", "()L" + IN_ScriptConstState + ";", null, null);
					csMv.visitCode();
					csMv.visitFieldInsn(Opcodes.GETSTATIC, scc.scriptClassName(), "__CONST_STATE__", "L" + IN_ScriptConstState + ";");
					csMv.visitInsn(Opcodes.ARETURN);
					csMv.visitMaxs(0, 0);
					csMv.visitEnd();
				}

				if (isNumFunc) {
					String primMethodName = "call" + paramCount + "Double";
					String primMethodDesc = getPrimDesc(paramCount);
					compileNumericFunctionMethod(cw, primMethodName, primMethodDesc, funcClassName, body, params, paramCount, selfExprName, functionName);
					emitDoubleToObjectBridge(cw, funcClassName, targetMethodName, targetMethodDesc, primMethodName, primMethodDesc, paramCount);
					if (fastBody != null) {
						String fastPrimName = primMethodName + "Fast";
						compileNumericFunctionMethod(cw, fastPrimName, primMethodDesc, funcClassName, fastBody, params, paramCount, selfExprName, functionName);
						emitDoubleToObjectBridge(cw, funcClassName, targetMethodName + "Fast", targetMethodDesc, fastPrimName, primMethodDesc, paramCount);
					}
				} else {
					compileNormalFunctionMethod(cw, targetMethodName, targetMethodDesc, funcClassName, body, params, paramCount, thisFuncCaptured, hasArguments, useCallMethod, selfExprName, functionName);
					if (fastBody != null) {
						compileNormalFunctionMethod(cw, targetMethodName + "Fast", targetMethodDesc, funcClassName, fastBody, params, paramCount, thisFuncCaptured, hasArguments, useCallMethod, selfExprName, functionName);
					}
				}

				if (hasArguments) {
					generateCallBridges(cw, funcClassName);
				} else if (paramCount <= 4) {
					// 当 paramCount <= 4 时，补充通用的 call(cx, thisObj, args[]) 桥接转发器
					MethodVisitor bridgeMv = cw.visitMethod(
					 Opcodes.ACC_PUBLIC,
					 "call",
					 "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;",
					 null,
					 new String[]{"java/lang/Throwable"}
					);
					bridgeMv.visitCode();
					bridgeMv.visitVarInsn(Opcodes.ALOAD, 0); // this
					bridgeMv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					bridgeMv.visitVarInsn(Opcodes.ALOAD, 2); // thisObj
					for (int i = 0; i < paramCount; i++) {
						loadArgSafe(bridgeMv, 3, i);
					}
					bridgeMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, targetMethodName, targetMethodDesc, false);
					bridgeMv.visitInsn(Opcodes.ARETURN);
					bridgeMv.visitMaxs(0, 0);
					bridgeMv.visitEnd();
				}
			}

			cw.visitEnd();
			byte[] bytes = cw.toByteArray();
			if (CLASS_DUMP_HOOK != null) {
				CLASS_DUMP_HOOK.accept(funcClassName, bytes);
			}
			ClassLoader loader = CURRENT_LOADER.get();
			if (loader instanceof ScriptClassLoader scl) {
				scl.defineScriptClass(funcClassName, bytes);
			} else {
				if (loader == null) loader = Thread.currentThread().getContextClassLoader();
				if (loader == null) loader = JSCompiler.class.getClassLoader();
				Magic.defineClass(loader, bytes);
			}
			return funcClassName;
		} finally {
			if (prevOuterNames != null) {
				CURRENT_OUTER_NAMES.set(prevOuterNames);
			} else {
				CURRENT_OUTER_NAMES.remove();
			}
			if (isCacheOwner) {
				CURRENT_FUNC_CACHE.remove();
			}
			if (isNumericOwner) {
				CURRENT_NUMERIC_METHODS.remove();
			}
			if (prevConstVars != null) {
				CURRENT_CONST_VARS.set(prevConstVars);
			} else {
				CURRENT_CONST_VARS.remove();
			}
			if (prevImmutableFnNames != null) {
				CURRENT_IMMUTABLE_FN_NAMES.set(prevImmutableFnNames);
			} else {
				CURRENT_IMMUTABLE_FN_NAMES.remove();
			}
			if (prevStrictMode != null) {
				CURRENT_STRICT_MODE.set(prevStrictMode);
			} else {
				CURRENT_STRICT_MODE.remove();
			}
		}
	}

	private static void generateCallBridges(ClassWriter cw, String funcClassName) {
		// call0(cx, thisObj)
		MethodVisitor c0Mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call0", "(L" + IN_JSContext + ";Ljava/lang/Object;)Ljava/lang/Object;", null, new String[]{"java/lang/Throwable"});
		c0Mv.visitCode();
		c0Mv.visitVarInsn(Opcodes.ALOAD, 0);
		c0Mv.visitVarInsn(Opcodes.ALOAD, 1);
		c0Mv.visitVarInsn(Opcodes.ALOAD, 2);
		c0Mv.visitFieldInsn(Opcodes.GETSTATIC, "hope/magic/js/runtime/JSFunction", "EMPTY_ARGS", "[Ljava/lang/Object;");
		c0Mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		c0Mv.visitInsn(Opcodes.ARETURN);
		c0Mv.visitMaxs(0, 0);
		c0Mv.visitEnd();

		// call1(cx, thisObj, a0)
		MethodVisitor c1Mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call1", "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, new String[]{"java/lang/Throwable"});
		c1Mv.visitCode();
		c1Mv.visitVarInsn(Opcodes.ALOAD, 0);
		c1Mv.visitVarInsn(Opcodes.ALOAD, 1);
		c1Mv.visitVarInsn(Opcodes.ALOAD, 2);
		c1Mv.visitInsn(Opcodes.ICONST_1);
		c1Mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		c1Mv.visitInsn(Opcodes.DUP);
		c1Mv.visitInsn(Opcodes.ICONST_0);
		c1Mv.visitVarInsn(Opcodes.ALOAD, 3);
		c1Mv.visitInsn(Opcodes.AASTORE);
		c1Mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		c1Mv.visitInsn(Opcodes.ARETURN);
		c1Mv.visitMaxs(0, 0);
		c1Mv.visitEnd();

		// call2(cx, thisObj, a0, a1)
		MethodVisitor c2Mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call2", "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, new String[]{"java/lang/Throwable"});
		c2Mv.visitCode();
		c2Mv.visitVarInsn(Opcodes.ALOAD, 0);
		c2Mv.visitVarInsn(Opcodes.ALOAD, 1);
		c2Mv.visitVarInsn(Opcodes.ALOAD, 2);
		c2Mv.visitInsn(Opcodes.ICONST_2);
		c2Mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		c2Mv.visitInsn(Opcodes.DUP);
		c2Mv.visitInsn(Opcodes.ICONST_0);
		c2Mv.visitVarInsn(Opcodes.ALOAD, 3);
		c2Mv.visitInsn(Opcodes.AASTORE);
		c2Mv.visitInsn(Opcodes.DUP);
		c2Mv.visitInsn(Opcodes.ICONST_1);
		c2Mv.visitVarInsn(Opcodes.ALOAD, 4);
		c2Mv.visitInsn(Opcodes.AASTORE);
		c2Mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		c2Mv.visitInsn(Opcodes.ARETURN);
		c2Mv.visitMaxs(0, 0);
		c2Mv.visitEnd();

		// call3(cx, thisObj, a0, a1, a2)
		MethodVisitor c3Mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call3", "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, new String[]{"java/lang/Throwable"});
		c3Mv.visitCode();
		c3Mv.visitVarInsn(Opcodes.ALOAD, 0);
		c3Mv.visitVarInsn(Opcodes.ALOAD, 1);
		c3Mv.visitVarInsn(Opcodes.ALOAD, 2);
		pushInt(c3Mv, 3);
		c3Mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		c3Mv.visitInsn(Opcodes.DUP);
		c3Mv.visitInsn(Opcodes.ICONST_0);
		c3Mv.visitVarInsn(Opcodes.ALOAD, 3);
		c3Mv.visitInsn(Opcodes.AASTORE);
		c3Mv.visitInsn(Opcodes.DUP);
		c3Mv.visitInsn(Opcodes.ICONST_1);
		c3Mv.visitVarInsn(Opcodes.ALOAD, 4);
		c3Mv.visitInsn(Opcodes.AASTORE);
		c3Mv.visitInsn(Opcodes.DUP);
		c3Mv.visitInsn(Opcodes.ICONST_2);
		c3Mv.visitVarInsn(Opcodes.ALOAD, 5);
		c3Mv.visitInsn(Opcodes.AASTORE);
		c3Mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		c3Mv.visitInsn(Opcodes.ARETURN);
		c3Mv.visitMaxs(0, 0);
		c3Mv.visitEnd();

		// call4(cx, thisObj, a0, a1, a2, a3)
		MethodVisitor c4Mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "call4", "(L" + IN_JSContext + ";Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", null, new String[]{"java/lang/Throwable"});
		c4Mv.visitCode();
		c4Mv.visitVarInsn(Opcodes.ALOAD, 0);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 1);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 2);
		pushInt(c4Mv, 4);
		c4Mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
		c4Mv.visitInsn(Opcodes.DUP);
		c4Mv.visitInsn(Opcodes.ICONST_0);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 3);
		c4Mv.visitInsn(Opcodes.AASTORE);
		c4Mv.visitInsn(Opcodes.DUP);
		c4Mv.visitInsn(Opcodes.ICONST_1);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 4);
		c4Mv.visitInsn(Opcodes.AASTORE);
		c4Mv.visitInsn(Opcodes.DUP);
		c4Mv.visitInsn(Opcodes.ICONST_2);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 5);
		c4Mv.visitInsn(Opcodes.AASTORE);
		c4Mv.visitInsn(Opcodes.DUP);
		pushInt(c4Mv, 3);
		c4Mv.visitVarInsn(Opcodes.ALOAD, 6);
		c4Mv.visitInsn(Opcodes.AASTORE);
		c4Mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, "call", "(L" + IN_JSContext + ";Ljava/lang/Object;[Ljava/lang/Object;)Ljava/lang/Object;", false);
		c4Mv.visitInsn(Opcodes.ARETURN);
		c4Mv.visitMaxs(0, 0);
		c4Mv.visitEnd();
	}

	private static void emitDoubleToObjectBridge(ClassWriter cw, String funcClassName, String methodName, String methodDesc,
	                                             String primMethodName, String primMethodDesc, int paramCount) {
		MethodVisitor callMv = cw.visitMethod(
		 Opcodes.ACC_PUBLIC,
		 methodName,
		 methodDesc,
		 null,
		 new String[]{"java/lang/Throwable"}
		);
		callMv.visitCode();
		callMv.visitVarInsn(Opcodes.ALOAD, 0); // this
		callMv.visitVarInsn(Opcodes.ALOAD, 1); // cx
		callMv.visitVarInsn(Opcodes.ALOAD, 2); // thisObj
		for (int i = 0; i < paramCount; i++) {
			callMv.visitVarInsn(Opcodes.ALOAD, 3 + i);
			callMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
		}
		callMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, funcClassName, primMethodName, primMethodDesc, false);
		boxDouble(callMv);
		callMv.visitInsn(Opcodes.ARETURN);
		callMv.visitMaxs(0, 0);
		callMv.visitEnd();
	}

	private static void compileNumericFunctionMethod(ClassWriter cw, String methodName, String methodDesc,
	                                                 String funcClassName, Node.BlockStmt body, List<String> params, int paramCount,
	                                                 String selfExprName, String functionName) {
		MethodVisitor primMv = cw.visitMethod(
		 Opcodes.ACC_PUBLIC,
		 methodName,
		 methodDesc,
		 null,
		 new String[]{"java/lang/Throwable"}
		);
		primMv.visitCode();
		emitFuncHit(primMv, functionName, body != null ? body.line : 0);

		ensureContext(primMv, funcClassName);
		if (SLOPPY_GLOBAL_THIS) {
			emitResolveSloppyThis(primMv);
		}

		Node.Program   fakeProgPrim = new Node.Program(body.statements, body.line, body.column);
		CompileContext primCtx      = createCompileContext(primMv, funcClassName, fakeProgPrim, functionName, true);
		primCtx.isFunction = true;
		primCtx.paramNames.addAll(params);
		primCtx.locals.put("this", new LocalVar(2, VarType.OBJECT));
		if (selfExprName != null) {
			primCtx.selfRefName = selfExprName;
			primCtx.locals.put(selfExprName, new LocalVar(0, VarType.OBJECT));
		}

		primCtx.nextLocalSlot = 3; // this(0), cx(1), thisObj(2)
		for (int i = 0; i < paramCount; i++) {
			primCtx.declareLocal(params.get(i), VarType.DOUBLE);
		}

		hoistVariables(fakeProgPrim, primCtx);
		hoistNestedFunctions(fakeProgPrim, primCtx);

		for (int i = 0; i < body.statements.size(); i++) {
			compileNode(body.statements.get(i), primCtx, false);
		}

		primMv.visitInsn(Opcodes.DCONST_0); // 0.0
		primMv.visitInsn(Opcodes.DRETURN);
		primMv.visitMaxs(0, 0);
		primMv.visitEnd();
	}

	private static void compileNormalFunctionMethod(ClassWriter cw, String methodName, String methodDesc,
	                                                String funcClassName, Node.BlockStmt body, List<String> params, int paramCount,
	                                                Set<String> thisFuncCaptured, boolean hasArguments, boolean useCallMethod,
	                                                String selfExprName, String functionName) {
		MethodVisitor callMv = cw.visitMethod(
		 Opcodes.ACC_PUBLIC,
		 methodName,
		 methodDesc,
		 null,
		 new String[]{"java/lang/Throwable"}
		);
		callMv.visitCode();
		emitFuncHit(callMv, functionName, body != null ? body.line : 0);

		ensureContext(callMv, funcClassName);
		if (SLOPPY_GLOBAL_THIS) {
			emitResolveSloppyThis(callMv);
		}

		Node.Program   fakeProg = new Node.Program(body.statements, body.line, body.column);
		CompileContext ctx      = createCompileContext(callMv, funcClassName, fakeProg, functionName, false);
		ctx.isFunction = true;
		ctx.paramNames.addAll(params);
		ctx.locals.put("this", new LocalVar(2, VarType.OBJECT));

		ctx.capturedVars.clear();
		ctx.capturedVars.addAll(thisFuncCaptured);

		if (!useCallMethod) {
			ctx.nextLocalSlot = 4 + paramCount;
			if (!thisFuncCaptured.isEmpty()) {
				ctx.scopeSlot = ctx.allocTempSlot();
				callMv.visitVarInsn(Opcodes.ALOAD, 0); // this
				callMv.visitFieldInsn(Opcodes.GETFIELD, funcClassName, "scope", "L" + IN_JSObject + ";");
				callMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createScope", "(L" + IN_JSObject + ";)L" + IN_JSObject + ";", false);
				callMv.visitVarInsn(Opcodes.ASTORE, ctx.scopeSlot);
			}
			if (selfExprName != null) {
				ctx.selfRefName = selfExprName;
				if (thisFuncCaptured.contains(selfExprName)) {
					callMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					callMv.visitLdcInsn(selfExprName);
					callMv.visitVarInsn(Opcodes.ALOAD, 0);
					callMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(selfExprName);
				} else {
					ctx.locals.put(selfExprName, new LocalVar(0, VarType.OBJECT));
				}
			}
			for (int i = 0; i < paramCount; i++) {
				String p = params.get(i);
				if (thisFuncCaptured.contains(p)) {
					callMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					callMv.visitLdcInsn(p);
					callMv.visitVarInsn(Opcodes.ALOAD, 3 + i);
					callMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(p);
				} else {
					ctx.locals.put(p, new LocalVar(3 + i, VarType.OBJECT));
				}
			}
		} else {
			ctx.nextLocalSlot = 4; // slot 0=this, 1=cx, 2=thisObj, 3=args
			if (!thisFuncCaptured.isEmpty()) {
				ctx.scopeSlot = ctx.allocTempSlot();
				callMv.visitVarInsn(Opcodes.ALOAD, 0); // this
				callMv.visitFieldInsn(Opcodes.GETFIELD, funcClassName, "scope", "L" + IN_JSObject + ";");
				callMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createScope", "(L" + IN_JSObject + ";)L" + IN_JSObject + ";", false);
				callMv.visitVarInsn(Opcodes.ASTORE, ctx.scopeSlot);
			}
			if (selfExprName != null) {
				ctx.selfRefName = selfExprName;
				if (thisFuncCaptured.contains(selfExprName)) {
					callMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					callMv.visitLdcInsn(selfExprName);
					callMv.visitVarInsn(Opcodes.ALOAD, 0);
					callMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(selfExprName);
				} else {
					ctx.locals.put(selfExprName, new LocalVar(0, VarType.OBJECT));
				}
			}
			for (int i = 0; i < params.size(); i++) {
				String p = params.get(i);
				if (thisFuncCaptured.contains(p)) {
					callMv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					callMv.visitLdcInsn(p);
					loadArgSafe(callMv, 3, i);
					callMv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(p);
				} else {
					LocalVar var = ctx.declareLocal(p, VarType.OBJECT);
					loadArgSafe(callMv, 3, i);
					callMv.visitVarInsn(Opcodes.ASTORE, var.slot);
				}
			}
			if (hasArguments) {
				LocalVar argVar = ctx.declareLocal("arguments", VarType.OBJECT);
				callMv.visitVarInsn(Opcodes.ALOAD, 0); // this
				callMv.visitVarInsn(Opcodes.ALOAD, 3); // args
				callMv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "createArguments", "(Lhope/magic/js/runtime/JSFunction;[Ljava/lang/Object;)Lhope/magic/js/runtime/JSContext$JSArguments;", false);
				callMv.visitVarInsn(Opcodes.ASTORE, argVar.slot);
			}
		}

		// 局部变量预先分配与提升
		hoistVariables(fakeProg, ctx);
		// 嵌套函数局部作用域与提升 (Nested Function Hoisting)
		hoistNestedFunctions(fakeProg, ctx);

		// Compile statements
		for (int i = 0; i < body.statements.size(); i++) {
			Node stmt = body.statements.get(i);
			compileNode(stmt, ctx, false);
		}

		visitUndefined(callMv);
		callMv.visitInsn(Opcodes.ARETURN);
		callMv.visitMaxs(0, 0);
		callMv.visitEnd();
	}

	private static void ensureContext(MethodVisitor mv, String funcClassName) {
		Label cxReady = new Label();
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitJumpInsn(Opcodes.IFNONNULL, cxReady);
		mv.visitVarInsn(Opcodes.ALOAD, 0);
		mv.visitFieldInsn(Opcodes.GETFIELD, funcClassName, "cx", "L" + IN_JSContext + ";");
		mv.visitVarInsn(Opcodes.ASTORE, 1);
		mv.visitLabel(cxReady);
	}

	private static void loadArgSafe(MethodVisitor mv, int argSlot, int index) {
		Label lUndef = new Label();
		Label lEnd   = new Label();
		mv.visitVarInsn(Opcodes.ALOAD, argSlot);
		mv.visitJumpInsn(Opcodes.IFNULL, lUndef);
		mv.visitVarInsn(Opcodes.ALOAD, argSlot);
		mv.visitInsn(Opcodes.ARRAYLENGTH);
		pushInt(mv, index);
		mv.visitJumpInsn(Opcodes.IF_ICMPLE, lUndef);
		mv.visitVarInsn(Opcodes.ALOAD, argSlot);
		pushInt(mv, index);
		mv.visitInsn(Opcodes.AALOAD);
		mv.visitJumpInsn(Opcodes.GOTO, lEnd);
		mv.visitLabel(lUndef);
		visitUndefined(mv);
		mv.visitLabel(lEnd);
	}

	private static void initReturnSlotIfNeeded(CompileContext ctx) {
		boolean hasFinally = false;
		for (Node.TryStmt t : ctx.tryCatchMap.keySet()) {
			if (t.finallyBlock != null) {
				hasFinally = true;
				break;
			}
		}
		if (hasFinally) {
			int slot = ctx.ensureReturnSlot(ctx.isDoubleSpecializedMethod);
			if (ctx.isDoubleSpecializedMethod) {
				ctx.mv.visitInsn(Opcodes.DCONST_0);
				ctx.mv.visitVarInsn(Opcodes.DSTORE, slot);
			} else {
				visitUndefined(ctx.mv);
				ctx.mv.visitVarInsn(Opcodes.ASTORE, slot);
			}
		}
	}

	private static void hoistVariables(Node root, CompileContext ctx) {
		if (root == null || ctx == null) return;
		initReturnSlotIfNeeded(ctx);
		List<Node.VarDecl> varDecls = new ArrayList<>();
		collectVarDecls(root, varDecls);
		MethodVisitor mv = ctx.mv;
		for (Node.VarDecl decl : varDecls) {
			if (ctx.capturedVars.contains(decl.name)) {
				if (ctx.isFunction && ctx.scopeSlot >= 0
				    && !ctx.paramNames.contains(decl.name)
				    && !ctx.hoistedScopeVars.contains(decl.name)) {
					mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					mv.visitLdcInsn(decl.name);
					visitUndefined(mv);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(decl.name);
				}
				continue;
			}
			if (ctx.getLocal(decl.name) == null) {
				VarType  type = preInferVarType(decl, ctx);
				LocalVar var  = ctx.declareLocal(decl.name, type);
				if (var.isInt()) {
					mv.visitInsn(Opcodes.ICONST_0);
					mv.visitVarInsn(Opcodes.ISTORE, var.slot);
				} else if (var.isLong()) {
					mv.visitInsn(Opcodes.LCONST_0);
					mv.visitVarInsn(Opcodes.LSTORE, var.slot);
				} else if (var.isDouble()) {
					mv.visitInsn(Opcodes.DCONST_0);
					mv.visitVarInsn(Opcodes.DSTORE, var.slot);
				} else {
					if (!ctx.isFunction && ctx.topFuncNames.contains(decl.name)) {
						loadGlobal(mv, decl.name);
					} else {
						visitUndefined(mv);
					}
					mv.visitVarInsn(Opcodes.ASTORE, var.slot);
				}
				if (!ctx.isFunction && !decl.name.startsWith("$blk_")) {
					ctx.uncapturedTopLevelVars.add(decl.name);
				}
			}
		}

		if (ctx.isFunction && root instanceof Node.Program prog) {
			analyzeNumericArrayVars(prog, ctx);
			for (String arrName : ctx.numericArrayNewArrayVars) {
				LocalVar guardVar = ctx.declareLocal("$arr_" + arrName, VarType.INT);
				ctx.numericArrayGuardVars.put(arrName, guardVar);
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitVarInsn(Opcodes.ISTORE, guardVar.slot);
			}
		}

		List<Node.ClassDecl> classDecls = new ArrayList<>();
		collectClassDecls(root, classDecls);
		for (Node.ClassDecl cd : classDecls) {
			if (cd.name == null) continue;
			if (ctx.capturedVars.contains(cd.name)) {
				if (ctx.isFunction && ctx.scopeSlot >= 0 && !ctx.hoistedScopeVars.contains(cd.name)) {
					mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
					mv.visitLdcInsn(cd.name);
					visitUndefined(mv);
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
					ctx.hoistedScopeVars.add(cd.name);
				}
				continue;
			}
			if (ctx.getLocal(cd.name) == null) {
				LocalVar var = ctx.declareLocal(cd.name, VarType.OBJECT);
				visitUndefined(mv);
				mv.visitVarInsn(Opcodes.ASTORE, var.slot);
			}
		}
	}

	private static void analyzeNumericArrayVars(Node.Program prog, CompileContext ctx) {
		List<Node.VarDecl> allDecls = new ArrayList<>();
		collectVarDecls(prog, allDecls);
		Map<String, Integer> declCounts = new HashMap<>();
		for (Node.VarDecl d : allDecls) {
			declCounts.merge(d.name, 1, Integer::sum);
		}
		Set<String> outerNames    = CURRENT_OUTER_NAMES.get();
		boolean     arrayShadowed = ctx.paramNames.contains("Array")
		                            || ctx.hoistedFuncAndClassNames.contains("Array")
		                            || declCounts.containsKey("Array")
		                            || (outerNames != null && outerNames.contains("Array"));

		Set<String> seenBefore = new HashSet<>();
		for (Node stmt : prog.body) {
			if (stmt instanceof Node.VarDecl decl && decl.init != null && declCounts.getOrDefault(decl.name, 0) == 1) {
				if (!ctx.capturedVars.contains(decl.name)
				    && !ctx.paramNames.contains(decl.name)
				    && !ctx.hoistedFuncAndClassNames.contains(decl.name)
				    && !seenBefore.contains(decl.name)
				    && !identOccursInNode(decl.name, decl.init)) {
					boolean isArrayLit = false;
					boolean isNewArray = false;
					if (decl.init instanceof Node.ArrayLiteralExpr arrLit) {
						boolean allNum = true;
						for (Node elem : arrLit.elements) {
							if (elem == null || (!isNumeric(inferVarType(elem, ctx)) && !isNumericExpr(elem))) {
								allNum = false;
								break;
							}
						}
						isArrayLit = allNum;
					} else if (!arrayShadowed && decl.init instanceof Node.NewExpr ne
					           && ne.constructor instanceof Node.IdentifierExpr cid && "Array".equals(cid.name)) {
						int argc = (ne.arguments == null) ? 0 : ne.arguments.size();
						if (argc == 0) {
							isNewArray = true;
						} else if (argc == 1) {
							Node arg0 = ne.arguments.get(0);
							if (isNumeric(inferVarType(arg0, ctx)) || isNumericExpr(arg0)) {
								isNewArray = true;
							}
						}
					}
					if ((isArrayLit || isNewArray) && areAllUsesNumericArraySafe(decl.name, decl, prog, null, null, ctx)) {
						ctx.numericArrayVars.add(decl.name);
						if (isNewArray) {
							ctx.numericArrayNewArrayVars.add(decl.name);
						}
					}
				}
			}
			collectReferencedIdentifiers(stmt, seenBefore);
		}
	}

	private static boolean identOccursInNode(String name, Node node) {
		if (node == null) return false;
		Set<String> refs = new HashSet<>();
		collectReferencedIdentifiers(node, refs);
		return refs.contains(name);
	}

	private static boolean areAllUsesNumericArraySafe(String name, Node.VarDecl decl, Node node, Node parent,
	                                                  Node grandparent, CompileContext ctx) {
		if (node == null || node == decl) return true;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return true;
		}
		if (node instanceof Node.ForInStmt fi && name.equals(fi.varName)) return false;
		if (node instanceof Node.ForOfStmt fo && name.equals(fo.varName)) return false;
		if (node instanceof Node.IdentifierExpr id && id.name.equals(name)) {
			if (parent instanceof Node.MemberAccessExpr mem && mem.target == id && "length".equals(mem.property)) {
				if (grandparent instanceof Node.AssignExpr assign && assign.target == mem) return false;
				return !(grandparent instanceof Node.UnaryExpr un
				         && (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS || un.op == TokenType.DELETE));
			}
			if (parent instanceof Node.IndexAccessExpr ia && ia.target == id && ia.index != id) {
				VarType idxType = inferVarType(ia.index, ctx);
				if (!isNumeric(idxType) && !isNumericExpr(ia.index)) return false;
				if (grandparent instanceof Node.CallExpr call && call.callee == ia) return false;
				if (grandparent instanceof Node.UnaryExpr un
				    && (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS || un.op == TokenType.DELETE)
				    && un.expr == ia) return false;
				if (grandparent instanceof Node.AssignExpr assign && assign.target == ia) {
					VarType vt = inferVarType(assign.value, ctx);
					return isNumeric(vt) || isNumericExpr(assign.value);
				}
				return true;
			}
			return false;
		}
		boolean[] ok = new boolean[]{ true };
		forEachChildNode(node, child -> {
			if (ok[0] && !areAllUsesNumericArraySafe(name, decl, child, node, parent, ctx)) {
				ok[0] = false;
			}
		});
		return ok[0];
	}

	private static void hoistNestedFunctions(Node.Program prog, CompileContext ctx) {
		List<Node.FunctionDecl> nestedFuncs = new ArrayList<>();
		collectFunctionDecls(prog, nestedFuncs);
		for (Node.FunctionDecl fd : nestedFuncs) {
			if (!ctx.capturedVars.contains(fd.name) && ctx.getLocal(fd.name) == null) {
				ctx.declareLocal(fd.name, VarType.OBJECT);
			}
		}
		for (Node.FunctionDecl fd : nestedFuncs) {
			String childFuncClass = generateFunctionClass(fd.name, fd.params, fd.body, fd.isAsync);
			if (ctx.isFunction && ctx.capturedVars.contains(fd.name) && ctx.scopeSlot >= 0) {
				ctx.mv.visitVarInsn(Opcodes.ALOAD, ctx.scopeSlot);
				ctx.mv.visitLdcInsn(fd.name);
				instantiateFunction(ctx, childFuncClass);
				ctx.mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSObject, "put", "(Ljava/lang/String;Ljava/lang/Object;)V", false);
			} else {
				LocalVar var = ctx.getLocal(fd.name);
				if (var != null) {
					instantiateFunction(ctx, childFuncClass);
					ctx.mv.visitVarInsn(Opcodes.ASTORE, var.slot);
				}
			}
		}
	}

	private static void compileNodeAsInt(Node node, CompileContext ctx) {
		emitLineNumber(node, ctx);
		MethodVisitor mv = ctx.mv;

		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				pushInt(mv, JSOps.toInt(num.doubleValue()));
				return;
			}
			if (lit.value instanceof Boolean b) {
				mv.visitInsn(b ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
				return;
			}
			if (lit.value == null) {
				mv.visitInsn(Opcodes.ICONST_0);
				return;
			}
		}

		if (node instanceof Node.IdentifierExpr ident) {
			compileIdentifierAs(ident, ctx, VarType.INT);
			return;
		}

		if (node instanceof Node.BinaryExpr bin) {
			// ── Tree Reassociation for PLUS ──────────────────────────────────────
			if (bin.op == TokenType.PLUS
			    && inferVarType(bin.left, ctx) == VarType.INT
			    && inferVarType(bin.right, ctx) == VarType.INT) {
				List<Node> operands = new ArrayList<>();
				collectIntPlusChain(bin, operands, ctx);
				if (operands.size() >= 4) {
					emitBalancedIntAdd(operands, 0, operands.size(), ctx);
					return;
				}
				compileNodeAsInt(bin.left, ctx);
				compileNodeAsInt(bin.right, ctx);
				mv.visitInsn(Opcodes.IADD);
				return;
			}
			if (bin.op == TokenType.MINUS
			    && inferVarType(bin.left, ctx) == VarType.INT
			    && inferVarType(bin.right, ctx) == VarType.INT) {
				compileNodeAsInt(bin.left, ctx);
				compileNodeAsInt(bin.right, ctx);
				mv.visitInsn(Opcodes.ISUB);
				return;
			}
			// ─────────────────────────────────────────────────────────────────────
			int opcode = switch (bin.op) {
				case BIT_OR -> Opcodes.IOR;
				case BIT_AND -> Opcodes.IAND;
				case BIT_XOR -> Opcodes.IXOR;
				case SHL -> Opcodes.ISHL;
				case SHR -> Opcodes.ISHR;
				case USHR -> Opcodes.IUSHR;
				default -> 0;
			};
			if (opcode != 0) {
				compileNodeAsInt(bin.left, ctx);
				compileNodeAsInt(bin.right, ctx);
				mv.visitInsn(opcode);
				return;
			}
		}

		if (node instanceof Node.UnaryExpr un) {
			if (un.op == TokenType.PLUS && inferVarType(un.expr, ctx) == VarType.INT) {
				compileNodeAsInt(un.expr, ctx);
				return;
			}
			if (un.op == TokenType.BIT_NOT) {
				compileNodeAsInt(un.expr, ctx);
				mv.visitInsn(Opcodes.ICONST_M1);
				mv.visitInsn(Opcodes.IXOR);
				return;
			}
			if (un.op == TokenType.MINUS && inferVarType(un.expr, ctx) == VarType.INT) {
				compileNodeAsInt(un.expr, ctx);
				mv.visitInsn(Opcodes.INEG);
				return;
			}
			if (un.op == TokenType.NOT) {
				Label setOne = new Label();
				Label end    = new Label();
				compileConditionJumpTo(un.expr, ctx, setOne, false);
				mv.visitInsn(Opcodes.ICONST_0);
				mv.visitJumpInsn(Opcodes.GOTO, end);
				mv.visitLabel(setOne);
				mv.visitInsn(Opcodes.ICONST_1);
				mv.visitLabel(end);
				return;
			}
		}

		if (node instanceof Node.MemberAccessExpr member) {
			compileMemberAccessAsInt(member, ctx);
			return;
		}

		if (node instanceof Node.IndexAccessExpr idxAccess) {
			compileIndexAccessAsInt(idxAccess, ctx);
			return;
		}

		// 通用降级
		compileNodeAsDouble(node, ctx);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(D)I", false);
	}

	private static void compileNodeAsLong(Node node, CompileContext ctx) {
		emitLineNumber(node, ctx);
		MethodVisitor mv = ctx.mv;

		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				pushLong(mv, num.longValue());
				return;
			}
			if (lit.value instanceof Boolean b) {
				mv.visitInsn(b ? Opcodes.LCONST_1 : Opcodes.LCONST_0);
				return;
			}
			if (lit.value == null) {
				mv.visitInsn(Opcodes.LCONST_0);
				return;
			}
		}

		if (node instanceof Node.IdentifierExpr ident) {
			compileIdentifierAs(ident, ctx, VarType.LONG);
			return;
		}

		if (node instanceof Node.MemberAccessExpr member) {
			compileMemberAccessAsLong(member, ctx);
			return;
		}

		if (node instanceof Node.IndexAccessExpr idxAccess) {
			compileIndexAccessAsLong(idxAccess, ctx);
			return;
		}

		if (node instanceof Node.BinaryExpr bin) {
			// ── Tree Reassociation for PLUS ──────────────────────────────────────
			if (bin.op == TokenType.PLUS
			    && inferVarType(bin.left, ctx) == VarType.LONG
			    && inferVarType(bin.right, ctx) == VarType.LONG) {
				List<Node> operands = new ArrayList<>();
				collectLongPlusChain(bin, operands, ctx);
				if (operands.size() >= 4) {
					emitBalancedLongAdd(operands, 0, operands.size(), ctx);
					return;
				}
				compileNodeAsLong(bin.left, ctx);
				compileNodeAsLong(bin.right, ctx);
				mv.visitInsn(Opcodes.LADD);
				return;
			}
			if (bin.op == TokenType.MINUS
			    && inferVarType(bin.left, ctx) == VarType.LONG
			    && inferVarType(bin.right, ctx) == VarType.LONG) {
				compileNodeAsLong(bin.left, ctx);
				compileNodeAsLong(bin.right, ctx);
				mv.visitInsn(Opcodes.LSUB);
				return;
			}
		}

		if (node instanceof Node.UnaryExpr un) {
			if (un.op == TokenType.PLUS && inferVarType(un.expr, ctx) == VarType.LONG) {
				compileNodeAsLong(un.expr, ctx);
				return;
			}
			if (un.op == TokenType.MINUS && inferVarType(un.expr, ctx) == VarType.LONG) {
				compileNodeAsLong(un.expr, ctx);
				mv.visitInsn(Opcodes.LNEG);
				return;
			}
		}

		// 通用降级
		compileNodeAsDouble(node, ctx);
		mv.visitInsn(Opcodes.D2L);
	}

	private static void emitResolveSloppyThis(MethodVisitor mv) {
		mv.visitVarInsn(Opcodes.ALOAD, 1);
		mv.visitVarInsn(Opcodes.ALOAD, 2);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSContext, "resolveSloppyThis",
		 "(L" + IN_JSContext + ";Ljava/lang/Object;)Ljava/lang/Object;", false);
		mv.visitVarInsn(Opcodes.ASTORE, 2);
	}

	private static void compileNodeAsDouble(Node node, CompileContext ctx) {
		emitLineNumber(node, ctx);
		MethodVisitor mv = ctx.mv;

		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				pushDouble(mv, num.doubleValue());
				return;
			}
			if (lit.value == null || lit.value == Boolean.FALSE) {
				mv.visitInsn(Opcodes.DCONST_0);
				return;
			}
			if (lit.value == Boolean.TRUE) {
				mv.visitInsn(Opcodes.DCONST_1);
				return;
			}
			if (lit.value == JSUndefined.INSTANCE) {
				mv.visitLdcInsn(Double.NaN);
				return;
			}
		}

		if (node instanceof Node.IdentifierExpr ident) {
			compileIdentifierAs(ident, ctx, VarType.DOUBLE);
			return;
		}

		if (node instanceof Node.MemberAccessExpr member) {
			compileMemberAccessAsDouble(member, ctx);
			return;
		}

		if (node instanceof Node.BinaryExpr bin) {
			// Preserve exact IEEE-754 left-to-right addition semantics (do not reassociate floats).
			if (bin.op == TokenType.PLUS) {
				if (isNumericPlusNode(bin, ctx)) {
					emitNumericPlusChain(bin, ctx);
					return;
				}
				if (!ctx.protoNumericGuardActive && !ctx.numericArrayVars.isEmpty()) {
					Set<String> guardsNeeded = new LinkedHashSet<>();
					if (checkNumericArrayPlusExpr(bin, ctx, guardsNeeded)) {
						Label slowPath = new Label();
						Label endLabel = new Label();
						mv.visitFieldInsn(Opcodes.GETSTATIC, IN_JSObject, "PROTO_NUMERIC_KEY_DIRTY", "Z");
						mv.visitJumpInsn(Opcodes.IFNE, slowPath);
						for (String arrName : guardsNeeded) {
							LocalVar gVar = ctx.numericArrayGuardVars.get(arrName);
							if (gVar != null) {
								mv.visitVarInsn(Opcodes.ILOAD, gVar.slot);
								mv.visitJumpInsn(Opcodes.IFEQ, slowPath);
							}
						}
						boolean     prevProto = ctx.protoNumericGuardActive;
						Set<String> prevGuards = new HashSet<>(ctx.activeNumericArrayGuards);
						ctx.protoNumericGuardActive = true;
						ctx.activeNumericArrayGuards.addAll(guardsNeeded);
						try {
							emitNumericPlusChain(bin, ctx);
						} finally {
							ctx.protoNumericGuardActive = prevProto;
							ctx.activeNumericArrayGuards.clear();
							ctx.activeNumericArrayGuards.addAll(prevGuards);
						}
						mv.visitJumpInsn(Opcodes.GOTO, endLabel);

						mv.visitLabel(slowPath);
						compileNode(node, ctx, true);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
						mv.visitLabel(endLabel);
						return;
					}
				}
			}
			if (bin.op == TokenType.PERCENT && ENABLE_INTEGER_MOD_SPECIALIZATION) {
				if (inferVarType(bin.left, ctx) == VarType.INT && inferVarType(bin.right, ctx) == VarType.INT) {
					if (bin.right instanceof Node.LiteralExpr rLit && rLit.value instanceof Number rNum
					    && rNum.doubleValue() != 0.0 && rNum.doubleValue() == rNum.intValue()) {
						compileNodeAsInt(bin.left, ctx);
						pushInt(mv, rNum.intValue());
						mv.visitInsn(Opcodes.IREM);
						mv.visitInsn(Opcodes.I2D);
						return;
					}
				}
			}
			int opcode = switch (bin.op) {
				case STAR -> Opcodes.DMUL;
				case SLASH -> Opcodes.DDIV;
				case PERCENT -> Opcodes.DREM;
				case MINUS -> Opcodes.DSUB;
				default -> 0;
			};
			if (opcode != 0) {
				compileNodeAsDouble(bin.left, ctx);
				compileNodeAsDouble(bin.right, ctx);
				mv.visitInsn(opcode);
				return;
			}
			if (bin.op == TokenType.BIT_OR || bin.op == TokenType.BIT_AND || bin.op == TokenType.BIT_XOR
			    || bin.op == TokenType.SHL || bin.op == TokenType.SHR) {
				compileNodeAsInt(bin, ctx);
				mv.visitInsn(Opcodes.I2D);
				return;
			}
			if (bin.op == TokenType.USHR) {
				compileNodeAsInt(bin, ctx);
				mv.visitInsn(Opcodes.I2L);
				pushLong(mv, MASK_UINT32);
				mv.visitInsn(Opcodes.LAND);
				mv.visitInsn(Opcodes.L2D);
				return;
			}
		}

		if (node instanceof Node.UnaryExpr un) {
			if (un.op == TokenType.PLUS) {
				compileNodeAsDouble(un.expr, ctx);
				return;
			}
			if (un.op == TokenType.BIT_NOT) {
				compileNodeAsInt(un, ctx);
				mv.visitInsn(Opcodes.I2D);
				return;
			}
			if (un.op == TokenType.MINUS) {
				compileNodeAsDouble(un.expr, ctx);
				mv.visitInsn(Opcodes.DNEG);
				return;
			}
		}

		if (node instanceof Node.TernaryExpr ternary) {
			Label elseLabel = new Label();
			Label endLabel  = new Label();
			compileConditionJumpTo(ternary.condition, ctx, elseLabel, false);
			compileNodeAsDouble(ternary.thenExpr, ctx);
			mv.visitJumpInsn(Opcodes.GOTO, endLabel);
			mv.visitLabel(elseLabel);
			compileNodeAsDouble(ternary.elseExpr, ctx);
			mv.visitLabel(endLabel);
			return;
		}

		if (node instanceof Node.CallExpr call) {
			if (isMathCall(call, ctx)) {
				Node.MemberAccessExpr member     = (Node.MemberAccessExpr) call.callee;
				String                mathMethod = member.property;
				int                   argc       = call.arguments.size();
				if (argc == 0 && "random".equals(mathMethod)) {
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Math", "random", "()D", false);
					return;
				}
				if (argc == 1 || argc == 2) {
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					compileNodeAsDouble(call.arguments.get(0), ctx);
					if (argc == 2) {
						compileNodeAsDouble(call.arguments.get(1), ctx);
					}
					String desc = (argc == 1)
					 ? "(L" + IN_JSContext + ";D)D"
					 : "(L" + IN_JSContext + ";DD)D";
					mv.visitInvokeDynamicInsn(mathMethod, desc, BSM_MATH_CALL_DOUBLE);
					return;
				}
			}

			// 针对 a.b(...) 的成员方法调用：在 compileNodeAsDouble 下调用者确切需要 double，直接发射 invokeDouble
			if (ENABLE_NUMERIC_SPECIALIZATION && call.callee instanceof Node.MemberAccessExpr member && !(member.target instanceof Node.SuperExpr)) {
				compileNode(member.target, ctx, true); // target
				String desc = compileArgsAndGetDescDouble(call.arguments, ctx);
				// 发射返回 double 的特化 invokedynamic (结合 SwitchPoint 守护)
				mv.visitInvokeDynamicInsn("invokeDouble", desc, BSM_INVOKE_DOUBLE, member.property);
				return;
			}

			int arity = call.arguments.size();
			if (arity <= 3) {
				// 自递归单态调用 (仅在当前函数已被编译为 double 特化方法时有效)
				if (call.callee instanceof Node.IdentifierExpr ident && ctx.isFunction && ctx.isDoubleSpecializedMethod
				    && ctx.functionName != null && ctx.functionName.equals(ident.name)
				    && (ident.name.equals(ctx.selfRefName) || (ctx.getLocal(ident.name) == null && !ctx.capturedVars.contains(ident.name)))) {
					mv.visitVarInsn(Opcodes.ALOAD, 0); // this
					mv.visitVarInsn(Opcodes.ALOAD, 1); // cx
					mv.visitInsn(Opcodes.ACONST_NULL); // null
					for (int i = 0; i < arity; i++) {
						compileNodeAsDouble(call.arguments.get(i), ctx);
					}
					mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, ctx.className, "call" + arity + "Double", getPrimDesc(arity), false);
					return;
				}
			}
		}

		if (node instanceof Node.IndexAccessExpr idxAccess) {
			compileIndexAccessAsDouble(idxAccess, ctx);
			return;
		}

		// 通用降级：先计算出 Object，再转换为 double
		compileNode(node, ctx, true);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
	}

	private static TokenType invertCompareOp(TokenType op) {
		return switch (op) {
			case LT -> TokenType.GT;
			case LTE -> TokenType.GTE;
			case GT -> TokenType.LT;
			case GTE -> TokenType.LTE;
			default -> op;
		};
	}

	private static int getZeroCompareOpcode(TokenType op, boolean jumpOnTrue) {
		return switch (op) {
			case EQ, EQ_EQ -> jumpOnTrue ? Opcodes.IFEQ : Opcodes.IFNE;
			case NOT_EQ, NOT_EQ_EQ -> jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ;
			case LT -> jumpOnTrue ? Opcodes.IFLT : Opcodes.IFGE;
			case LTE -> jumpOnTrue ? Opcodes.IFLE : Opcodes.IFGT;
			case GT -> jumpOnTrue ? Opcodes.IFGT : Opcodes.IFLE;
			case GTE -> jumpOnTrue ? Opcodes.IFGE : Opcodes.IFLT;
			default -> throw new IllegalArgumentException("Unsupported compare op: " + op);
		};
	}

	private static int getIntCompareOpcode(TokenType op, boolean jumpOnTrue) {
		return switch (op) {
			case EQ, EQ_EQ -> jumpOnTrue ? Opcodes.IF_ICMPEQ : Opcodes.IF_ICMPNE;
			case NOT_EQ, NOT_EQ_EQ -> jumpOnTrue ? Opcodes.IF_ICMPNE : Opcodes.IF_ICMPEQ;
			case LT -> jumpOnTrue ? Opcodes.IF_ICMPLT : Opcodes.IF_ICMPGE;
			case LTE -> jumpOnTrue ? Opcodes.IF_ICMPLE : Opcodes.IF_ICMPGT;
			case GT -> jumpOnTrue ? Opcodes.IF_ICMPGT : Opcodes.IF_ICMPLE;
			case GTE -> jumpOnTrue ? Opcodes.IF_ICMPGE : Opcodes.IF_ICMPLT;
			default -> throw new IllegalArgumentException("Unsupported icmp op: " + op);
		};
	}

	private static boolean isEqualityOp(TokenType op) {
		return op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ;
	}

	private static void jumpOnEqualityResult(MethodVisitor mv, TokenType op, boolean jumpOnTrue, Label targetLabel) {
		boolean isEq            = (op == TokenType.EQ || op == TokenType.EQ_EQ);
		boolean shouldJumpOnOne = (isEq == jumpOnTrue);
		mv.visitJumpInsn(shouldJumpOnOne ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
	}

	private static void compileConditionJumpTo(Node condition, CompileContext ctx, Label targetLabel,
	                                           boolean jumpOnTrue) {
		MethodVisitor mv = ctx.mv;

		if (condition instanceof Node.UnaryExpr un && un.op == TokenType.NOT) {
			compileConditionJumpTo(un.expr, ctx, targetLabel, !jumpOnTrue);
			return;
		}

		if (condition instanceof Node.BinaryExpr bin) {
			TokenType op = bin.op;

			if (op == TokenType.INSTANCEOF) {
				compileNode(bin.left, ctx, true);
				compileNode(bin.right, ctx, true);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "instanceOf", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
				mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
				return;
			}
			if (op == TokenType.IN) {
				compileNode(bin.left, ctx, true);
				compileNode(bin.right, ctx, true);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "in", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
				mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
				return;
			}

			if (op == TokenType.LT || op == TokenType.LTE || op == TokenType.GT || op == TokenType.GTE
			    || op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) {

				// 特化 0: 整数取模判等特化 (例如: (i % 2 === 0), (i % 2 !== 0))
				if (isEqualityOp(op) && (isZeroLiteral(bin.right) || isZeroLiteral(bin.left))) {
					Node targetNode = isZeroLiteral(bin.right) ? bin.left : bin.right;
					if (targetNode instanceof Node.BinaryExpr modBin && modBin.op == TokenType.PERCENT) {
						VarType mLeftType = inferVarType(modBin.left, ctx);
						if (mLeftType == VarType.INT && isLiteralNumber(modBin.right)) {
							double dVal = ((Number) ((Node.LiteralExpr) modBin.right).value).doubleValue();
							boolean isNegZero = (dVal == 0.0 && Double.doubleToRawLongBits(dVal) == Double.doubleToRawLongBits(-0.0));
							if (!isNegZero && dVal > 0 && dVal <= Integer.MAX_VALUE && dVal == Math.floor(dVal)) {
								int divisor = (int) dVal;
								compileNodeAsInt(modBin.left, ctx);
								if ((divisor & (divisor - 1)) == 0) {
									pushInt(mv, divisor - 1);
									mv.visitInsn(Opcodes.IAND);
								} else {
									pushInt(mv, divisor);
									mv.visitInsn(Opcodes.IREM);
								}
								mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
								return;
							}
						} else if (mLeftType == VarType.INT && inferVarType(modBin.right, ctx) == VarType.INT) {
							// 动态 INT 变量取模判零 (如 i % j === 0 / i % j !== 0)：避免 DREM/fmod，并保留除数为 0 时 NaN 语义守卫
							compileNodeAsInt(modBin.left, ctx);
							compileNodeAsInt(modBin.right, ctx);
							mv.visitInsn(Opcodes.DUP);
							Label divZero = new Label();
							Label done    = new Label();
							mv.visitJumpInsn(Opcodes.IFEQ, divZero);
							mv.visitInsn(Opcodes.IREM);
							mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
							mv.visitJumpInsn(Opcodes.GOTO, done);
							mv.visitLabel(divZero);
							mv.visitInsn(Opcodes.POP2);
							boolean isEq = (op == TokenType.EQ || op == TokenType.EQ_EQ);
							if (isEq != jumpOnTrue) {
								mv.visitJumpInsn(Opcodes.GOTO, targetLabel);
							}
							mv.visitLabel(done);
							return;
						}
					}
				}

				VarType leftType  = inferVarType(bin.left, ctx);
				VarType rightType = inferVarType(bin.right, ctx);

				// 特化 1: INT / 安全整型平方比较与 0 比较单操作数跳转
				boolean leftIntOrSq  = leftType == VarType.INT || isSafeIntSquareExpr(bin.left, ctx);
				boolean rightIntOrSq = rightType == VarType.INT || isSafeIntSquareExpr(bin.right, ctx);
				if (leftIntOrSq && rightIntOrSq) {
					if (leftType == VarType.INT && isZeroLiteral(bin.right)) {
						compileNodeAsInt(bin.left, ctx);
						mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
						return;
					}
					if (rightType == VarType.INT && isZeroLiteral(bin.left)) {
						compileNodeAsInt(bin.right, ctx);
						mv.visitJumpInsn(getZeroCompareOpcode(invertCompareOp(op), jumpOnTrue), targetLabel);
						return;
					}

					// 两个非 0 的 int（或安全整型平方表达式 j * j）比较 (IF_ICMPxx)
					compileIntOrSafeSquare(bin.left, ctx);
					compileIntOrSafeSquare(bin.right, ctx);
					mv.visitJumpInsn(getIntCompareOpcode(op, jumpOnTrue), targetLabel);
					return;
				}

				// 特化 2: LONG 比较
				if (leftType == VarType.LONG && rightType == VarType.LONG) {
					compileNodeAsLong(bin.left, ctx);
					compileNodeAsLong(bin.right, ctx);
					mv.visitInsn(Opcodes.LCMP);
					mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
					return;
				}

				// 特化 2.5: 混合数值类型严格/宽松等值比较 (EQ, EQ_EQ, NOT_EQ, NOT_EQ_EQ)
				if (op == TokenType.EQ || op == TokenType.EQ_EQ || op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) {
					if ((isNumeric(leftType) && isNumeric(rightType))
					    || (isNumericExpr(bin.left) && isNumericExpr(bin.right))) {
						compileNodeAsDouble(bin.left, ctx);
						compileNodeAsDouble(bin.right, ctx);
						mv.visitInsn(Opcodes.DCMPL);
						mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
						return;
					}
				}

				// 特化 3: DOUBLE / 数值 / 通用关系比较 (LT, LTE, GT, GTE)
				if (op == TokenType.LT || op == TokenType.LTE || op == TokenType.GT || op == TokenType.GTE) {
					boolean hasNumeric = (isNumeric(leftType) || isNumeric(rightType))
					                     || (isNumericExpr(bin.left) || isNumericExpr(bin.right));
					if (hasNumeric) {
						compileNodeAsDouble(bin.left, ctx);
						compileNodeAsDouble(bin.right, ctx);
						// IEEE 754 规范: 与 NaN 比较恒为 false
						// < 和 <= 使用 DCMPG (遇到 NaN 产出 1, IFLT/IFLE 判定失败)
						// > 和 >= 必须使用 DCMPL (遇到 NaN 产出 -1, IFGT/IFGE 判定失败)
						mv.visitInsn((op == TokenType.LT || op == TokenType.LTE) ? Opcodes.DCMPG : Opcodes.DCMPL);
						mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
						return;
					}
					int relOpCode = switch (op) {
						case LT -> 0;
						case LTE -> 1;
						case GT -> 2;
						case GTE -> 3;
						default -> throw new IllegalStateException();
					};
					if (bin.left instanceof Node.MemberAccessExpr leftMem && !(leftMem.target instanceof Node.SuperExpr)
					    && bin.right instanceof Node.MemberAccessExpr rightMem && !(rightMem.target instanceof Node.SuperExpr)
					    && isPureMemberTarget(rightMem.target)) {
						compileNode(leftMem.target, ctx, true);
						compileNode(rightMem.target, ctx, true);
						mv.visitInvokeDynamicInsn(
						 "cmpProps",
						 "(Ljava/lang/Object;Ljava/lang/Object;)Z",
						 BSM_CMP_PROPS,
						 SymbolTable.symbol(leftMem.property),
						 SymbolTable.symbol(rightMem.property),
						 relOpCode
						);
						mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
						return;
					}
					// 特化 3.1: obj.prop <op> value（单侧成员访问）→ 免装箱 double 槽 IC
					if (bin.left instanceof Node.MemberAccessExpr leftOnlyMem && !(leftOnlyMem.target instanceof Node.SuperExpr)
					    && isPureMemberTarget(leftOnlyMem.target) && isSideEffectFreeForFlush(bin.right)) {
						compileNode(leftOnlyMem.target, ctx, true);
						compileNode(bin.right, ctx, true);
						mv.visitInvokeDynamicInsn(
						 "cmpPropValue",
						 "(Ljava/lang/Object;Ljava/lang/Object;)Z",
						 BSM_CMP_PROP_VALUE,
						 SymbolTable.symbol(leftOnlyMem.property),
						 relOpCode,
						 1
						);
						mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
						return;
					}
					if (bin.right instanceof Node.MemberAccessExpr rightOnlyMem && !(rightOnlyMem.target instanceof Node.SuperExpr)
					    && isPureMemberTarget(rightOnlyMem.target)) {
						compileNode(bin.left, ctx, true);
						compileNode(rightOnlyMem.target, ctx, true);
						mv.visitInvokeDynamicInsn(
						 "cmpPropValue",
						 "(Ljava/lang/Object;Ljava/lang/Object;)Z",
						 BSM_CMP_PROP_VALUE,
						 SymbolTable.symbol(rightOnlyMem.property),
						 relOpCode,
						 0
						);
						mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
						return;
					}
					compileNode(bin.left, ctx, true);
					compileNode(bin.right, ctx, true);
					String opMethod = switch (op) {
						case LT -> "isLt";
						case LTE -> "isLte";
						case GT -> "isGt";
						case GTE -> "isGte";
						default -> throw new IllegalStateException();
					};
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, opMethod, "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
					mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
					return;
				}

				// 特化 4: x === null / x !== null / x == null / x != null
				if (isLiteralNull(bin.left) || isLiteralNull(bin.right)) {
					Node target = isLiteralNull(bin.left) ? bin.right : bin.left;
					if (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ) {
						compileNode(target, ctx, true);
						boolean jumpOnNull = (op == TokenType.EQ_EQ) == jumpOnTrue;
						mv.visitJumpInsn(jumpOnNull ? Opcodes.IFNULL : Opcodes.IFNONNULL, targetLabel);
						return;
					}
					compileNode(target, ctx, true);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isEqNull", "(Ljava/lang/Object;)Z", false);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 5: x === undefined / x !== undefined / x == undefined / x != undefined
				if (isLiteralUndefined(bin.left) || isLiteralUndefined(bin.right)) {
					Node target = isLiteralUndefined(bin.left) ? bin.right : bin.left;
					compileNode(target, ctx, true);
					if (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ) {
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isStrictEqUndefined", "(Ljava/lang/Object;)Z", false);
					} else {
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isEqNull", "(Ljava/lang/Object;)Z", false);
					}
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 6: x === true / x === false / x == true / x == false
				if (isLiteralBoolean(bin.left) || isLiteralBoolean(bin.right)) {
					boolean bVal = (Boolean) (isLiteralBoolean(bin.left)
					 ? ((Node.LiteralExpr) bin.left).value
					 : ((Node.LiteralExpr) bin.right).value);
					Node target = isLiteralBoolean(bin.left) ? bin.right : bin.left;

					if (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ) {
						compileNode(target, ctx, true);
						pushInt(mv, bVal ? 1 : 0);
						mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isStrictEqBool", "(Ljava/lang/Object;Z)Z", false);
						jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
						return;
					}

					VarType targetType = inferVarType(target, ctx);
					if (targetType == VarType.INT) {
						compileNodeAsInt(target, ctx);
						pushInt(mv, bVal ? 1 : 0);
						mv.visitJumpInsn(getIntCompareOpcode(op, jumpOnTrue), targetLabel);
						return;
					}
					compileNode(target, ctx, true);
					pushInt(mv, bVal ? 1 : 0);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isEqBool", "(Ljava/lang/Object;Z)Z", false);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 7: x === <number literal> / x == <number literal>
				if (isLiteralNumber(bin.left) || isLiteralNumber(bin.right)) {
					Number numVal = (Number) (isLiteralNumber(bin.left)
					 ? ((Node.LiteralExpr) bin.left).value
					 : ((Node.LiteralExpr) bin.right).value);
					Node target = isLiteralNumber(bin.left) ? bin.right : bin.left;

					VarType targetType      = inferVarType(target, ctx);
					boolean isTargetNumeric = isNumeric(targetType) || isNumericExpr(target);
					if (isTargetNumeric) {
						if (targetType == VarType.INT && numVal.doubleValue() == numVal.intValue()) {
							compileNodeAsInt(target, ctx);
							pushInt(mv, numVal.intValue());
							mv.visitJumpInsn(getIntCompareOpcode(op, jumpOnTrue), targetLabel);
							return;
						}
						compileNodeAsDouble(target, ctx);
						pushDouble(mv, numVal.doubleValue());
						mv.visitInsn(Opcodes.DCMPL);
						mv.visitJumpInsn(getZeroCompareOpcode(op, jumpOnTrue), targetLabel);
						return;
					}

					if (ENABLE_NUMERIC_SPECIALIZATION && target instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
						compileNode(m.target, ctx, true);
						pushDouble(mv, numVal.doubleValue());
						int strictFlag = (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ) ? 1 : 0;
						mv.visitInvokeDynamicInsn("eqPropDouble", "(Ljava/lang/Object;D)Z", BSM_PROP_EQ_DOUBLE, SymbolTable.symbol(m.property), strictFlag);
						jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
						return;
					}

					compileNode(target, ctx, true);
					pushDouble(mv, numVal.doubleValue());
					boolean strict = (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, strict ? "isStrictEqDouble" : "isEqDouble", "(Ljava/lang/Object;D)Z", false);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 8: x === <string literal> / x == <string literal>
				if (isLiteralString(bin.left) || isLiteralString(bin.right)) {
					String strVal = (String) (isLiteralString(bin.left)
					 ? ((Node.LiteralExpr) bin.left).value
					 : ((Node.LiteralExpr) bin.right).value);
					Node target = isLiteralString(bin.left) ? bin.right : bin.left;

					compileNode(target, ctx, true);
					mv.visitLdcInsn(strVal);
					boolean strict = (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ);
					mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, strict ? "isStrictEqString" : "isEqString", "(Ljava/lang/Object;Ljava/lang/String;)Z", false);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 8.5: 一侧为属性访问、另一侧为已知数值表达式时的无装箱比较
				boolean strict        = (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ);
				boolean leftIsNum     = isNumeric(leftType) || isNumericExpr(bin.left);
				boolean rightIsNum    = isNumeric(rightType) || isNumericExpr(bin.right);
				if (ENABLE_NUMERIC_SPECIALIZATION && rightIsNum && bin.left instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
					compileNode(m.target, ctx, true);
					compileNodeAsDouble(bin.right, ctx);
					mv.visitInvokeDynamicInsn("eqPropDouble", "(Ljava/lang/Object;D)Z", BSM_PROP_EQ_DOUBLE, SymbolTable.symbol(m.property), strict ? 1 : 0);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}
				if (ENABLE_NUMERIC_SPECIALIZATION && leftIsNum && bin.right instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
					int mark = ctx.markTempSlots();
					try {
						int lhsSlot = ctx.allocTempSlot();
						ctx.allocTempSlot();
						compileNodeAsDouble(bin.left, ctx);
						mv.visitVarInsn(Opcodes.DSTORE, lhsSlot);
						compileNode(m.target, ctx, true);
						mv.visitVarInsn(Opcodes.DLOAD, lhsSlot);
						mv.visitInvokeDynamicInsn("eqPropDouble", "(Ljava/lang/Object;D)Z", BSM_PROP_EQ_DOUBLE, SymbolTable.symbol(m.property), strict ? 1 : 0);
						jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					} finally {
						ctx.resetTempSlots(mark);
					}
					return;
				}

				// 特化 8.6: 两侧均为属性访问的融合相等比较。两侧槽位都是 double 时直接按 double 比较，
				// 完全避免两侧的 Double 装箱（典型：this.direction == Direction.FORWARD）。
				if (ENABLE_NUMERIC_SPECIALIZATION
				    && bin.left instanceof Node.MemberAccessExpr eqL && bin.right instanceof Node.MemberAccessExpr eqR
				    && !(eqL.target instanceof Node.SuperExpr) && !(eqR.target instanceof Node.SuperExpr)) {
					compileNode(eqL.target, ctx, true);
					compileNode(eqR.target, ctx, true);
					mv.visitInvokeDynamicInsn("eqProps", "(Ljava/lang/Object;Ljava/lang/Object;)Z", BSM_EQ_PROPS,
					 SymbolTable.symbol(eqL.property), SymbolTable.symbol(eqR.property), strict ? 1 : 0);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}

				// 特化 9: 属性与任意对象比较的无装箱 IC + 通用 strictEq / eq 快速跳转
				if (bin.left instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
					compileNode(m.target, ctx, true);
					compileNode(bin.right, ctx, true);
					mv.visitInvokeDynamicInsn("eqProp", "(Ljava/lang/Object;Ljava/lang/Object;)Z", BSM_PROP_EQ, SymbolTable.symbol(m.property), strict ? 1 : 0);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}
				if (bin.right instanceof Node.MemberAccessExpr m && !(m.target instanceof Node.SuperExpr)) {
					compileNode(bin.left, ctx, true);
					compileNode(m.target, ctx, true);
					mv.visitInsn(Opcodes.SWAP);
					mv.visitInvokeDynamicInsn("eqProp", "(Ljava/lang/Object;Ljava/lang/Object;)Z", BSM_PROP_EQ, SymbolTable.symbol(m.property), strict ? 1 : 0);
					jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
					return;
				}
				compileNode(bin.left, ctx, true);
				compileNode(bin.right, ctx, true);
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, strict ? "isStrictEq" : "isEq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
				jumpOnEqualityResult(mv, op, jumpOnTrue, targetLabel);
				return;
			}
		}

		compileNode(condition, ctx, true);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "isTruthy", "(Ljava/lang/Object;)Z", false);
		mv.visitJumpInsn(jumpOnTrue ? Opcodes.IFNE : Opcodes.IFEQ, targetLabel);
	}

	private static void compileMemberAccess(Node.MemberAccessExpr member, CompileContext ctx, boolean needResult) {
		MethodVisitor mv       = ctx.mv;
		String        propName = SymbolTable.symbol(member.property);

		if (member.target instanceof Node.SuperExpr) {
			compileIdentifier(new Node.IdentifierExpr("this", member.line, member.column), ctx);
			propName = "__magic_super_" + propName;
		} else {
			compileNode(member.target, ctx, true);
		}
		mv.visitInvokeDynamicInsn("getProp", "(Ljava/lang/Object;)Ljava/lang/Object;", BSM_GET_PROP, propName);
		if (!needResult) {
			mv.visitInsn(Opcodes.POP);
		}
	}

	private static void compileMemberAccessAsDouble(Node.MemberAccessExpr member, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (!ENABLE_NUMERIC_SPECIALIZATION || member.target instanceof Node.SuperExpr) {
			compileMemberAccess(member, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
			return;
		}
		String propName = SymbolTable.symbol(member.property);
		compileNode(member.target, ctx, true);
		mv.visitInvokeDynamicInsn("getPropDouble", "(Ljava/lang/Object;)D", BSM_GET_PROP_DOUBLE, propName);
	}

	private static void compileMemberAccessAsInt(Node.MemberAccessExpr member, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (member.target instanceof Node.SuperExpr) {
			compileMemberAccess(member, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(Ljava/lang/Object;)I", false);
			return;
		}
		String propName = SymbolTable.symbol(member.property);
		compileNode(member.target, ctx, true);
		mv.visitInvokeDynamicInsn("getPropInt", "(Ljava/lang/Object;)I", BSM_GET_PROP_INT, propName);
	}

	private static void compileMemberAccessAsLong(Node.MemberAccessExpr member, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (member.target instanceof Node.SuperExpr) {
			compileMemberAccess(member, ctx, true);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toLong", "(Ljava/lang/Object;)J", false);
			return;
		}
		String propName = SymbolTable.symbol(member.property);
		compileNode(member.target, ctx, true);
		mv.visitInvokeDynamicInsn("getPropLong", "(Ljava/lang/Object;)J", BSM_GET_PROP_LONG, propName);
	}

	private static void compileIntIndexedAccess(Node target, Node index, CompileContext ctx, boolean asDouble,
	                                            boolean needResult) {
		MethodVisitor mv   = ctx.mv;
		int           mark = ctx.markTempSlots();
		try {
			int targetSlot = ctx.allocTempSlot();
			int idxSlot    = ctx.allocTempSlot();

			compileNode(target, ctx, true);
			mv.visitVarInsn(Opcodes.ASTORE, targetSlot);

			compileNodeAsInt(index, ctx);
			mv.visitVarInsn(Opcodes.ISTORE, idxSlot);

			Label slowPath = new Label();
			Label endLabel = new Label();

			// target instanceof JSArray -> jsArr.getElement(idx) / jsArr.getElementDouble(idx) (无装箱直读原生 double)
			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitTypeInsn(Opcodes.INSTANCEOF, IN_JSArray);
			mv.visitJumpInsn(Opcodes.IFEQ, slowPath);

			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitTypeInsn(Opcodes.CHECKCAST, IN_JSArray);
			mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
			if (asDouble) {
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSArray, "getElementDouble", "(I)D", false);
			} else {
				mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, IN_JSArray, "getElement", "(I)Ljava/lang/Object;", false);
				if (!needResult) mv.visitInsn(Opcodes.POP);
			}
			mv.visitJumpInsn(Opcodes.GOTO, endLabel);

			// slowPath: fallback to JSLinker.getIndex(target, idx) [-> toDouble]
			mv.visitLabel(slowPath);
			mv.visitVarInsn(Opcodes.ALOAD, targetSlot);
			mv.visitVarInsn(Opcodes.ILOAD, idxSlot);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSLinker, "getIndex", "(Ljava/lang/Object;I)Ljava/lang/Object;", false);
			if (asDouble) {
				mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
			} else if (!needResult) {
				mv.visitInsn(Opcodes.POP);
			}

			mv.visitLabel(endLabel);
		} finally {
			ctx.resetTempSlots(mark);
		}
	}

	private static void compileIndexAccessAsDouble(Node.IndexAccessExpr idxAccess, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileMemberAccessAsDouble(new Node.MemberAccessExpr(idxAccess.target, s, idxAccess.line, idxAccess.column), ctx);
			return;
		}

		VarType idxType = inferVarType(idxAccess.index, ctx);
		if (idxType == VarType.INT) {
			compileNode(idxAccess.target, ctx, true);
			compileNodeAsInt(idxAccess.index, ctx);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndexWithIntKeyAsDouble", "(Ljava/lang/Object;I)D", false);
			return;
		}
		if (idxType == VarType.DOUBLE) {
			compileNode(idxAccess.target, ctx, true);
			compileNodeAsDouble(idxAccess.index, ctx);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndexWithDoubleKeyAsDouble", "(Ljava/lang/Object;D)D", false);
			return;
		}

		compileNode(idxAccess.target, ctx, true);
		compileNode(idxAccess.index, ctx, true);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toDouble", "(Ljava/lang/Object;)D", false);
	}

	private static void compileIndexAccessAsInt(Node.IndexAccessExpr idxAccess, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileMemberAccessAsInt(new Node.MemberAccessExpr(idxAccess.target, s, idxAccess.line, idxAccess.column), ctx);
			return;
		}
		compileIndexAccessAsDouble(idxAccess, ctx);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSOps, "toInt", "(D)I", false);
	}

	private static void compileIndexAccessAsLong(Node.IndexAccessExpr idxAccess, CompileContext ctx) {
		MethodVisitor mv = ctx.mv;
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileMemberAccessAsLong(new Node.MemberAccessExpr(idxAccess.target, s, idxAccess.line, idxAccess.column), ctx);
			return;
		}
		compileIndexAccessAsDouble(idxAccess, ctx);
		mv.visitInsn(Opcodes.D2L);
	}

	private static void compileIndexAccess(Node.IndexAccessExpr idxAccess, CompileContext ctx, boolean needResult) {
		MethodVisitor mv = ctx.mv;
		if (idxAccess.index instanceof Node.LiteralExpr lit && lit.value instanceof String s) {
			compileMemberAccess(new Node.MemberAccessExpr(idxAccess.target, s, idxAccess.line, idxAccess.column), ctx, needResult);
			return;
		}

		VarType idxType = inferVarType(idxAccess.index, ctx);
		if (idxType == VarType.INT) {
			compileIntIndexedAccess(idxAccess.target, idxAccess.index, ctx, false, needResult);
			return;
		}
		if (idxType == VarType.DOUBLE) {
			compileNode(idxAccess.target, ctx, true);
			compileNodeAsDouble(idxAccess.index, ctx);
			mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndexWithDoubleKey", "(Ljava/lang/Object;D)Ljava/lang/Object;", false);
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}
		if (idxAccess.index instanceof Node.MemberAccessExpr srcMember && !(srcMember.target instanceof Node.SuperExpr)) {
			compileNode(idxAccess.target, ctx, true);
			compileNode(srcMember.target, ctx, true);
			mv.visitInvokeDynamicInsn("getIndexProp", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", BSM_GET_INDEX_PROP, SymbolTable.symbol(srcMember.property));
			if (!needResult) mv.visitInsn(Opcodes.POP);
			return;
		}

		compileNode(idxAccess.target, ctx, true);
		compileNode(idxAccess.index, ctx, true);
		mv.visitMethodInsn(Opcodes.INVOKESTATIC, IN_JSIndexOps, "getIndex", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", false);
		if (!needResult) mv.visitInsn(Opcodes.POP);
	}

	//region 辅助方法
	private static String getBinaryOpStr(TokenType op) {
		return switch (op) {
			case PLUS, PLUS_ASSIGN -> "+";
			case MINUS, MINUS_ASSIGN -> "-";
			case STAR, STAR_ASSIGN -> "*";
			case SLASH, SLASH_ASSIGN -> "/";
			case PERCENT, PERCENT_ASSIGN -> "%";
			case BIT_AND, BIT_AND_ASSIGN -> "&";
			case BIT_OR, BIT_OR_ASSIGN -> "|";
			case BIT_XOR, BIT_XOR_ASSIGN -> "^";
			case SHL, SHL_ASSIGN -> "<<";
			case SHR, SHR_ASSIGN -> ">>";
			case USHR, USHR_ASSIGN -> ">>>";
			default -> null;
		};
	}

	private static Handle createBSM(String name) {
		return new Handle(Opcodes.H_INVOKESTATIC, IN_JSLinker, name, BSM_TYPE_PROP.toMethodDescriptorString(), false);
	}

	private static Handle createBSM(String name, MethodType methodType) {
		return new Handle(Opcodes.H_INVOKESTATIC, IN_JSLinker, name, methodType.toMethodDescriptorString(), false);
	}

	private static void visitUndefined(MethodVisitor mv) {
		mv.visitFieldInsn(Opcodes.GETSTATIC, IN_JSUndefined, "INSTANCE", "L" + IN_JSUndefined + ";");
	}
	//endregion

	//region Tree Reassociation / Rebalancing — Numeric Addition Chain Helpers

	/**
	 * 展平一棵左结合加法链，把所有叶操作数按从左到右的顺序收入 {@code out}。
	 *
	 * <p>只要遇到 {@code PLUS} 节点就向下递归，其他节点（{@link Node.IdentifierExpr}、
	 * {@link Node.MemberAccessExpr}、{@link Node.LiteralExpr} 等）均视为叶子收入列表。
	 * 调用方已处于 typed-compile 上下文（{@code compileNodeAsDouble/Int/Long}），
	 * 因此无需额外的数值类型守卫。
	 */
	private static boolean isGuardedNumericArrayRead(Node node, CompileContext ctx) {
		if (ctx == null || !(node instanceof Node.IndexAccessExpr ia) || !(ia.target instanceof Node.IdentifierExpr id)) {
			return false;
		}
		if (!ctx.numericArrayVars.contains(id.name)) return false;
		return !ctx.numericArrayNewArrayVars.contains(id.name) || ctx.activeNumericArrayGuards.contains(id.name);
	}

	private static boolean isNumericPlusNode(Node.BinaryExpr bin, CompileContext ctx) {
		if (bin.op != TokenType.PLUS) return false;
		if (isStringExpr(bin.left) || isStringExpr(bin.right)) return false;
		VarType leftType   = inferVarType(bin.left, ctx);
		VarType rightType  = inferVarType(bin.right, ctx);
		boolean leftIsNum  = isNumeric(leftType) || isNumericExpr(bin.left) || (ctx != null && ctx.protoNumericGuardActive && isGuardedNumericArrayRead(bin.left, ctx));
		boolean rightIsNum = isNumeric(rightType) || isNumericExpr(bin.right) || (ctx != null && ctx.protoNumericGuardActive && isGuardedNumericArrayRead(bin.right, ctx));
		if (ctx != null && ctx.isDoubleSpecializedMethod) {
			return leftIsNum || rightIsNum;
		}
		return leftIsNum && rightIsNum;
	}

	private static void emitNumericPlusChain(Node.BinaryExpr bin, CompileContext ctx) {
		MethodVisitor mv         = ctx.mv;
		Deque<Node>   rightStack = new ArrayDeque<>();
		Node          cur        = bin;
		while (cur instanceof Node.BinaryExpr b && b.op == TokenType.PLUS && isNumericPlusNode(b, ctx)) {
			rightStack.push(b.right);
			cur = b.left;
		}
		compileNodeAsDouble(cur, ctx);
		while (!rightStack.isEmpty()) {
			compileNodeAsDouble(rightStack.pop(), ctx);
			mv.visitInsn(Opcodes.DADD);
		}
	}

	private static boolean checkNumericArrayPlusExpr(Node.BinaryExpr bin, CompileContext ctx, Set<String> guardsNeeded) {
		if (bin.op != TokenType.PLUS) return false;
		if (isStringExpr(bin.left) || isStringExpr(bin.right)) return false;
		boolean leftOk  = checkNumericOperandWithArrayGuards(bin.left, ctx, guardsNeeded);
		boolean rightOk = checkNumericOperandWithArrayGuards(bin.right, ctx, guardsNeeded);
		if (ctx.isDoubleSpecializedMethod) {
			return leftOk || rightOk;
		}
		return leftOk && rightOk;
	}

	private static boolean checkNumericOperandWithArrayGuards(Node op, CompileContext ctx, Set<String> guardsNeeded) {
		if (op instanceof Node.IndexAccessExpr ia && ia.target instanceof Node.IdentifierExpr id
		    && ctx.numericArrayVars.contains(id.name)) {
			if (ctx.numericArrayNewArrayVars.contains(id.name)) {
				guardsNeeded.add(id.name);
			}
			return true;
		}
		if (op instanceof Node.BinaryExpr sub && sub.op == TokenType.PLUS) {
			if (isNumericPlusNode(sub, ctx)) {
				collectInnerNumericArrayPlusGuards(sub, ctx, guardsNeeded);
				return true;
			}
			return checkNumericArrayPlusExpr(sub, ctx, guardsNeeded);
		}
		if (isNumeric(inferVarType(op, ctx)) || isNumericExpr(op)) {
			collectInnerNumericArrayPlusGuards(op, ctx, guardsNeeded);
			return true;
		}
		return false;
	}

	private static void collectInnerNumericArrayPlusGuards(Node node, CompileContext ctx, Set<String> guardsNeeded) {
		if (node instanceof Node.BinaryExpr bin) {
			if (bin.op == TokenType.PLUS) {
				Set<String> tmp = new LinkedHashSet<>();
				if (checkNumericArrayPlusExpr(bin, ctx, tmp)) {
					guardsNeeded.addAll(tmp);
					return;
				}
			}
			collectInnerNumericArrayPlusGuards(bin.left, ctx, guardsNeeded);
			collectInnerNumericArrayPlusGuards(bin.right, ctx, guardsNeeded);
		} else if (node instanceof Node.UnaryExpr un) {
			collectInnerNumericArrayPlusGuards(un.expr, ctx, guardsNeeded);
		} else if (node instanceof Node.TernaryExpr t) {
			collectInnerNumericArrayPlusGuards(t.thenExpr, ctx, guardsNeeded);
			collectInnerNumericArrayPlusGuards(t.elseExpr, ctx, guardsNeeded);
		}
	}

	private static void collectIntPlusChain(Node node, List<Node> out, CompileContext ctx) {
		if (node instanceof Node.BinaryExpr bin && bin.op == TokenType.PLUS
		    && inferVarType(bin.left, ctx) == VarType.INT
		    && inferVarType(bin.right, ctx) == VarType.INT) {
			collectIntPlusChain(bin.left, out, ctx);
			collectIntPlusChain(bin.right, out, ctx);
		} else {
			out.add(node);
		}
	}

	private static void collectLongPlusChain(Node node, List<Node> out, CompileContext ctx) {
		if (node instanceof Node.BinaryExpr bin && bin.op == TokenType.PLUS
		    && inferVarType(bin.left, ctx) == VarType.LONG
		    && inferVarType(bin.right, ctx) == VarType.LONG) {
			collectLongPlusChain(bin.left, out, ctx);
			collectLongPlusChain(bin.right, out, ctx);
		} else {
			out.add(node);
		}
	}

	/** 将 {@code ops[lo..hi)} 以平衡二叉树方式递归 emit 为 {@code int} 加法字节码。 */
	private static void emitBalancedIntAdd(List<Node> ops, int lo, int hi, CompileContext ctx) {
		int len = hi - lo;
		if (len == 1) {
			compileNodeAsInt(ops.get(lo), ctx);
			return;
		}
		int mid = lo + len / 2;
		emitBalancedIntAdd(ops, lo, mid, ctx);
		emitBalancedIntAdd(ops, mid, hi, ctx);
		ctx.mv.visitInsn(Opcodes.IADD);
	}

	/** 将 {@code ops[lo..hi)} 以平衡二叉树方式递归 emit 为 {@code long} 加法字节码。 */
	private static void emitBalancedLongAdd(List<Node> ops, int lo, int hi, CompileContext ctx) {
		int len = hi - lo;
		if (len == 1) {
			compileNodeAsLong(ops.get(lo), ctx);
			return;
		}
		int mid = lo + len / 2;
		emitBalancedLongAdd(ops, lo, mid, ctx);
		emitBalancedLongAdd(ops, mid, hi, ctx);
		ctx.mv.visitInsn(Opcodes.LADD);
	}
	//endregion

	//region Block Scope & Const Analysis Helpers

	private static boolean hasCapturedDirectLexicalDecls(Node.BlockStmt blockStmt, CompileContext ctx) {
		if (blockStmt == null || ctx.capturedVars.isEmpty()) return false;
		for (Node stmt : blockStmt.statements) {
			if (containsDirectCapturedLexicalVar(stmt, ctx)) {
				return true;
			}
		}
		return false;
	}

	private static boolean containsDirectCapturedLexicalVar(Node node, CompileContext ctx) {
		if (node instanceof Node.VarDecl decl) {
			return decl.kind != Node.VarDecl.VarKind.VAR && ctx.capturedVars.contains(decl.name);
		}
		if (node instanceof Node.BlockStmt inner && !inner.isLexicalScope) {
			for (Node s : inner.statements) {
				if (containsDirectCapturedLexicalVar(s, ctx)) return true;
			}
		}
		return false;
	}

	private static List<String> collectCapturedLexicalForHeaderVars(Node init, CompileContext ctx) {
		if (init == null || ctx.capturedVars.isEmpty()) return Collections.emptyList();
		List<String> result = new ArrayList<>();
		collectCapturedLexicalForHeaderVarsRec(init, ctx, result);
		return result;
	}

	private static void collectCapturedLexicalForHeaderVarsRec(Node node, CompileContext ctx, List<String> out) {
		if (node instanceof Node.VarDecl decl) {
			if (decl.kind != Node.VarDecl.VarKind.VAR && ctx.capturedVars.contains(decl.name)) {
				out.add(decl.name);
			}
		} else if (node instanceof Node.BlockStmt b && !b.isLexicalScope) {
			for (Node s : b.statements) {
				collectCapturedLexicalForHeaderVarsRec(s, ctx, out);
			}
		}
	}

	private static Set<String> collectDirectConstVars(Node root) {
		Set<String> out = new HashSet<>();
		collectDirectConstVarsRec(root, out);
		return out;
	}

	private static void collectDirectConstVarsRec(Node node, Set<String> out) {
		if (node == null) return;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return;
		}
		if (node instanceof Node.VarDecl decl) {
			if (decl.kind == Node.VarDecl.VarKind.CONST) {
				out.add(decl.name);
			}
			return;
		}
		if (node instanceof Node.ForOfStmt forOf) {
			if (forOf.isDeclaration && forOf.declKind == Node.VarDecl.VarKind.CONST) {
				out.add(forOf.varName);
			}
			collectDirectConstVarsRec(forOf.body, out);
			return;
		}
		if (node instanceof Node.ForInStmt forIn) {
			if (forIn.isDeclaration && forIn.declKind == Node.VarDecl.VarKind.CONST) {
				out.add(forIn.varName);
			}
			collectDirectConstVarsRec(forIn.body, out);
			return;
		}
		forEachChildStmt(node, child -> collectDirectConstVarsRec(child, out));
	}

	private static final class LexicalScope {
		final LexicalScope parent;
		final boolean isTopLevelBody;
		final Map<String, String> renames = new HashMap<>();

		LexicalScope(LexicalScope parent, boolean isTopLevelBody) {
			this.parent = parent;
			this.isTopLevelBody = isTopLevelBody;
		}

		String resolve(String name) {
			for (LexicalScope s = this; s != null; s = s.parent) {
				String mapped = s.renames.get(name);
				if (mapped != null) return mapped;
			}
			return name;
		}
	}

	private static Node.Program lowerBlockScopes(Node.Program program) {
		if (program == null) return null;
		int[] idGen = new int[1];
		LexicalScope rootScope = new LexicalScope(null, true);
		registerFunctionScopeBindings(program.body, null, null, rootScope);
		List<Node> newBody = rewriteStmtList(program.body, rootScope, idGen);
		return new Node.Program(newBody, program.line, program.column);
	}

	private static void registerFunctionScopeBindings(List<Node> stmts, List<String> params, String selfName,
	                                                  LexicalScope fnScope) {
		if (selfName != null && !selfName.isEmpty()) {
			fnScope.renames.put(selfName, selfName);
		}
		if (params != null) {
			for (String p : params) {
				fnScope.renames.put(p, p);
			}
		}
		if (stmts == null) return;
		// Register direct top-level let/const, plus all hoisted var/function/class decls in this function/program
		for (Node s : stmts) {
			registerTopLevelLexicalDecls(s, fnScope);
			registerHoistedDeclsRec(s, fnScope);
		}
	}

	private static void registerTopLevelLexicalDecls(Node node, LexicalScope fnScope) {
		if (node instanceof Node.VarDecl decl && decl.kind != Node.VarDecl.VarKind.VAR) {
			fnScope.renames.put(decl.name, decl.name);
		} else if (node instanceof Node.BlockStmt b && !b.isLexicalScope) {
			for (Node s : b.statements) {
				registerTopLevelLexicalDecls(s, fnScope);
			}
		}
	}

	private static void registerHoistedDeclsRec(Node node, LexicalScope fnScope) {
		if (node == null) return;
		if (node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			if (node instanceof Node.ClassDecl cd && cd.name != null) {
				fnScope.renames.putIfAbsent(cd.name, cd.name);
			}
			return;
		}
		if (node instanceof Node.FunctionDecl fd) {
			if (fd.name != null) {
				fnScope.renames.putIfAbsent(fd.name, fd.name);
			}
			return;
		}
		if (node instanceof Node.VarDecl decl) {
			if (decl.kind == Node.VarDecl.VarKind.VAR) {
				fnScope.renames.putIfAbsent(decl.name, decl.name);
			}
			return;
		}
		if (node instanceof Node.ForOfStmt forOf) {
			if (forOf.isDeclaration && forOf.declKind == Node.VarDecl.VarKind.VAR) {
				fnScope.renames.putIfAbsent(forOf.varName, forOf.varName);
			}
			registerHoistedDeclsRec(forOf.body, fnScope);
			return;
		}
		if (node instanceof Node.ForInStmt forIn) {
			if (forIn.isDeclaration && forIn.declKind == Node.VarDecl.VarKind.VAR) {
				fnScope.renames.putIfAbsent(forIn.varName, forIn.varName);
			}
			registerHoistedDeclsRec(forIn.body, fnScope);
			return;
		}
		forEachChildStmt(node, child -> registerHoistedDeclsRec(child, fnScope));
	}

	private static void registerBlockLexicalDecls(Node node, LexicalScope blockScope, int[] idGen) {
		if (node instanceof Node.VarDecl decl && decl.kind != Node.VarDecl.VarKind.VAR) {
			blockScope.renames.computeIfAbsent(decl.name, k -> "$blk_" + k + "_" + (++idGen[0]));
		} else if (node instanceof Node.BlockStmt b && !b.isLexicalScope) {
			for (Node s : b.statements) {
				registerBlockLexicalDecls(s, blockScope, idGen);
			}
		}
	}

	private static List<Node> rewriteStmtList(List<Node> stmts, LexicalScope scope, int[] idGen) {
		List<Node> out = new ArrayList<>(stmts.size());
		for (Node s : stmts) {
			out.add(rewriteNode(s, scope, idGen));
		}
		return out;
	}

	private static Node.BlockStmt rewriteFunctionBody(Node.BlockStmt body, List<String> params, String selfName,
	                                                  LexicalScope parentScope, int[] idGen) {
		if (body == null) return null;
		LexicalScope fnScope = new LexicalScope(parentScope, true);
		registerFunctionScopeBindings(body.statements, params, selfName, fnScope);
		List<Node> newStmts = rewriteStmtList(body.statements, fnScope, idGen);
		return new Node.BlockStmt(newStmts, body.isLexicalScope, body.line, body.column);
	}

	private static Node rewriteNode(Node node, LexicalScope scope, int[] idGen) {
		if (node == null) return null;

		if (node instanceof Node.IdentifierExpr ident) {
			String resolved = scope.resolve(ident.name);
			return resolved.equals(ident.name) ? ident : new Node.IdentifierExpr(resolved, ident.line, ident.column);
		}
		if (node instanceof Node.LiteralExpr || node instanceof Node.RegExpLiteral
		    || node instanceof Node.SuperExpr || node instanceof Node.BreakStmt
		    || node instanceof Node.ContinueStmt || node instanceof Node.ImportDecl) {
			return node;
		}
		if (node instanceof Node.VarDecl decl) {
			String targetName = (decl.kind == Node.VarDecl.VarKind.VAR)
			 ? decl.name
			 : scope.resolve(decl.name);
			Node newInit = decl.init != null ? rewriteNode(decl.init, scope, idGen) : null;
			return new Node.VarDecl(decl.kind, targetName, newInit, decl.line, decl.column);
		}
		if (node instanceof Node.BlockStmt block) {
			LexicalScope targetScope = scope;
			if (block.isLexicalScope) {
				targetScope = new LexicalScope(scope, false);
				for (Node s : block.statements) {
					registerBlockLexicalDecls(s, targetScope, idGen);
				}
			}
			List<Node> newStmts = rewriteStmtList(block.statements, targetScope, idGen);
			return new Node.BlockStmt(newStmts, block.isLexicalScope, block.line, block.column);
		}
		if (node instanceof Node.ForStmt forStmt) {
			LexicalScope loopScope = scope;
			if (hasLexicalVarDecl(forStmt.init)) {
				loopScope = new LexicalScope(scope, false);
				registerBlockLexicalDecls(forStmt.init, loopScope, idGen);
			}
			Node newInit   = forStmt.init != null ? rewriteNode(forStmt.init, loopScope, idGen) : null;
			Node newCond   = forStmt.condition != null ? rewriteNode(forStmt.condition, loopScope, idGen) : null;
			Node newUpdate = forStmt.update != null ? rewriteNode(forStmt.update, loopScope, idGen) : null;
			Node newBody   = rewriteNode(forStmt.body, loopScope, idGen);
			return new Node.ForStmt(newInit, newCond, newUpdate, newBody, forStmt.line, forStmt.column);
		}
		if (node instanceof Node.ForOfStmt forOf) {
			Node newIter = rewriteNode(forOf.iterable, scope, idGen);
			if (forOf.isDeclaration && forOf.declKind != null && forOf.declKind != Node.VarDecl.VarKind.VAR) {
				LexicalScope loopScope = new LexicalScope(scope, false);
				String renamed = "$blk_" + forOf.varName + "_" + (++idGen[0]);
				loopScope.renames.put(forOf.varName, renamed);
				Node newBody = rewriteNode(forOf.body, loopScope, idGen);
				return new Node.ForOfStmt(renamed, true, forOf.declKind, newIter, newBody, forOf.line, forOf.column);
			}
			Node newBody = rewriteNode(forOf.body, scope, idGen);
			return new Node.ForOfStmt(forOf.varName, forOf.isDeclaration, forOf.declKind, newIter, newBody, forOf.line, forOf.column);
		}
		if (node instanceof Node.ForInStmt forIn) {
			Node newObj = rewriteNode(forIn.object, scope, idGen);
			if (forIn.isDeclaration && forIn.declKind != null && forIn.declKind != Node.VarDecl.VarKind.VAR) {
				LexicalScope loopScope = new LexicalScope(scope, false);
				String renamed = "$blk_" + forIn.varName + "_" + (++idGen[0]);
				loopScope.renames.put(forIn.varName, renamed);
				Node newBody = rewriteNode(forIn.body, loopScope, idGen);
				return new Node.ForInStmt(renamed, true, forIn.declKind, newObj, newBody, forIn.line, forIn.column);
			}
			Node newBody = rewriteNode(forIn.body, scope, idGen);
			return new Node.ForInStmt(forIn.varName, forIn.isDeclaration, forIn.declKind, newObj, newBody, forIn.line, forIn.column);
		}
		if (node instanceof Node.SwitchStmt sw) {
			Node newDisc = rewriteNode(sw.discriminant, scope, idGen);
			LexicalScope switchScope = new LexicalScope(scope, false);
			for (Node.CaseClause c : sw.cases) {
				for (Node s : c.consequent) {
					registerBlockLexicalDecls(s, switchScope, idGen);
				}
			}
			List<Node.CaseClause> newCases = new ArrayList<>(sw.cases.size());
			for (Node.CaseClause c : sw.cases) {
				Node newTest = c.test != null ? rewriteNode(c.test, switchScope, idGen) : null;
				List<Node> newCons = rewriteStmtList(c.consequent, switchScope, idGen);
				newCases.add(new Node.CaseClause(newTest, newCons, c.line, c.column));
			}
			return new Node.SwitchStmt(newDisc, newCases, sw.line, sw.column);
		}
		if (node instanceof Node.TryStmt tr) {
			Node.BlockStmt newTry = (Node.BlockStmt) rewriteNode(tr.tryBlock, scope, idGen);
			Node.BlockStmt newCatch = null;
			if (tr.catchBlock != null) {
				LexicalScope catchScope = new LexicalScope(scope, false);
				if (tr.catchParam != null) {
					catchScope.renames.put(tr.catchParam, tr.catchParam);
				}
				for (Node s : tr.catchBlock.statements) {
					registerBlockLexicalDecls(s, catchScope, idGen);
				}
				List<Node> catchStmts = rewriteStmtList(tr.catchBlock.statements, catchScope, idGen);
				newCatch = new Node.BlockStmt(catchStmts, tr.catchBlock.isLexicalScope, tr.catchBlock.line, tr.catchBlock.column);
			}
			Node.BlockStmt newFinally = tr.finallyBlock != null ? (Node.BlockStmt) rewriteNode(tr.finallyBlock, scope, idGen) : null;
			return new Node.TryStmt(newTry, tr.catchParam, newCatch, newFinally, tr.line, tr.column);
		}
		if (node instanceof Node.FunctionDecl fd) {
			Node.BlockStmt newBody = rewriteFunctionBody(fd.body, fd.params, null, scope, idGen);
			return new Node.FunctionDecl(fd.name, fd.params, newBody, fd.kind, fd.isAsync, fd.line, fd.column);
		}
		if (node instanceof Node.FunctionExpr fe) {
			Node.BlockStmt newBody = rewriteFunctionBody(fe.body, fe.params, fe.name, scope, idGen);
			return new Node.FunctionExpr(fe.name, fe.params, newBody, fe.isAsync, fe.line, fe.column);
		}
		if (node instanceof Node.ClassDecl cd) {
			Node newSuper = cd.superClass != null ? rewriteNode(cd.superClass, scope, idGen) : null;
			Node.FunctionDecl newCtor = cd.constructor != null ? (Node.FunctionDecl) rewriteNode(cd.constructor, scope, idGen) : null;
			List<Node.FunctionDecl> newMethods = new ArrayList<>(cd.methods.size());
			for (Node.FunctionDecl m : cd.methods) newMethods.add((Node.FunctionDecl) rewriteNode(m, scope, idGen));
			List<Node.FunctionDecl> newStaticMethods = new ArrayList<>(cd.staticMethods.size());
			for (Node.FunctionDecl m : cd.staticMethods) newStaticMethods.add((Node.FunctionDecl) rewriteNode(m, scope, idGen));
			return new Node.ClassDecl(cd.name, newSuper, newCtor, newMethods, newStaticMethods, cd.line, cd.column);
		}
		if (node instanceof Node.ExprStmt es) {
			return new Node.ExprStmt(rewriteNode(es.expr, scope, idGen), es.line, es.column);
		}
		if (node instanceof Node.IfStmt ifs) {
			return new Node.IfStmt(
			 rewriteNode(ifs.condition, scope, idGen),
			 rewriteNode(ifs.thenBranch, scope, idGen),
			 ifs.elseBranch != null ? rewriteNode(ifs.elseBranch, scope, idGen) : null,
			 ifs.line, ifs.column
			);
		}
		if (node instanceof Node.WhileStmt ws) {
			return new Node.WhileStmt(rewriteNode(ws.condition, scope, idGen), rewriteNode(ws.body, scope, idGen), ws.line, ws.column);
		}
		if (node instanceof Node.DoWhileStmt dws) {
			return new Node.DoWhileStmt(rewriteNode(dws.body, scope, idGen), rewriteNode(dws.condition, scope, idGen), dws.line, dws.column);
		}
		if (node instanceof Node.ReturnStmt rs) {
			return new Node.ReturnStmt(rs.value != null ? rewriteNode(rs.value, scope, idGen) : null, rs.line, rs.column);
		}
		if (node instanceof Node.ThrowStmt ts) {
			return new Node.ThrowStmt(rewriteNode(ts.expr, scope, idGen), ts.line, ts.column);
		}
		if (node instanceof Node.AssignExpr as) {
			return new Node.AssignExpr(rewriteNode(as.target, scope, idGen), as.op, rewriteNode(as.value, scope, idGen), as.line, as.column);
		}
		if (node instanceof Node.BinaryExpr bin) {
			return new Node.BinaryExpr(rewriteNode(bin.left, scope, idGen), bin.op, rewriteNode(bin.right, scope, idGen), bin.line, bin.column);
		}
		if (node instanceof Node.UnaryExpr un) {
			return new Node.UnaryExpr(un.op, rewriteNode(un.expr, scope, idGen), un.isPrefix, un.line, un.column);
		}
		if (node instanceof Node.TypeOfExpr ty) {
			return new Node.TypeOfExpr(rewriteNode(ty.expr, scope, idGen), ty.line, ty.column);
		}
		if (node instanceof Node.VoidExpr ve) {
			return new Node.VoidExpr(rewriteNode(ve.expr, scope, idGen), ve.line, ve.column);
		}
		if (node instanceof Node.MemberAccessExpr ma) {
			return new Node.MemberAccessExpr(rewriteNode(ma.target, scope, idGen), ma.property, ma.line, ma.column);
		}
		if (node instanceof Node.IndexAccessExpr ia) {
			return new Node.IndexAccessExpr(rewriteNode(ia.target, scope, idGen), rewriteNode(ia.index, scope, idGen), ia.line, ia.column);
		}
		if (node instanceof Node.CallExpr ce) {
			List<Node> newArgs = new ArrayList<>(ce.arguments.size());
			for (Node a : ce.arguments) newArgs.add(rewriteNode(a, scope, idGen));
			return new Node.CallExpr(rewriteNode(ce.callee, scope, idGen), newArgs, ce.line, ce.column);
		}
		if (node instanceof Node.NewExpr ne) {
			List<Node> newArgs = new ArrayList<>(ne.arguments.size());
			for (Node a : ne.arguments) newArgs.add(rewriteNode(a, scope, idGen));
			return new Node.NewExpr(rewriteNode(ne.constructor, scope, idGen), newArgs, ne.line, ne.column);
		}
		if (node instanceof Node.TernaryExpr te) {
			return new Node.TernaryExpr(rewriteNode(te.condition, scope, idGen), rewriteNode(te.thenExpr, scope, idGen), rewriteNode(te.elseExpr, scope, idGen), te.line, te.column);
		}
		if (node instanceof Node.SpreadExpr se) {
			return new Node.SpreadExpr(rewriteNode(se.expr, scope, idGen), se.line, se.column);
		}
		if (node instanceof Node.ArrayLiteralExpr al) {
			List<Node> newElems = new ArrayList<>(al.elements.size());
			for (Node e : al.elements) newElems.add(rewriteNode(e, scope, idGen));
			return new Node.ArrayLiteralExpr(newElems, al.line, al.column);
		}
		if (node instanceof Node.ObjectLiteralExpr ol) {
			List<Node.ObjectLiteralExpr.Entry> newEntries = new ArrayList<>(ol.entries.size());
			for (Node.ObjectLiteralExpr.Entry e : ol.entries) {
				Node newKeyExpr = e.keyExpr() != null ? rewriteNode(e.keyExpr(), scope, idGen) : null;
				Node newVal = rewriteNode(e.value(), scope, idGen);
				newEntries.add(new Node.ObjectLiteralExpr.Entry(e.key(), newKeyExpr, newVal, e.kind()));
			}
			return new Node.ObjectLiteralExpr(newEntries, ol.line, ol.column, ol.dupProtoLine, ol.dupProtoCol);
		}
		if (node instanceof Node.AwaitExpr ae) {
			return new Node.AwaitExpr(rewriteNode(ae.expr, scope, idGen), ae.line, ae.column);
		}
		if (node instanceof Node.DynamicImportExpr di) {
			return new Node.DynamicImportExpr(rewriteNode(di.specifier, scope, idGen), di.line, di.column);
		}
		return node;
	}

	private static boolean hasLexicalVarDecl(Node node) {
		if (node instanceof Node.VarDecl decl) {
			return decl.kind != Node.VarDecl.VarKind.VAR;
		}
		if (node instanceof Node.BlockStmt b && !b.isLexicalScope) {
			for (Node s : b.statements) {
				if (hasLexicalVarDecl(s)) return true;
			}
		}
		return false;
	}
	//endregion
}
