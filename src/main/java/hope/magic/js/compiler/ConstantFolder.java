package hope.magic.js.compiler;

import hope.magic.js.ast.*;
import hope.magic.js.ast.Node.BlockStmt;
import hope.magic.js.runtime.JSOps;
import hope.magic.js.runtime.JSUndefined;

import java.util.*;

public class ConstantFolder {

	public static Node.Program fold(Node.Program program) {
		if (program == null) return null;
		List<Node> newBody = new ArrayList<>();
		for (Node stmt : program.body) {
			flattenNode(foldNode(stmt), newBody);
		}
		return new Node.Program(newBody, program.line, program.column);
	}

	private static void flattenNode(Node node, List<Node> list) {
		if (node == null) return;
		if (node instanceof Node.BlockStmt block && !block.isLexicalScope) {
			for (Node s : block.statements) {
				flattenNode(s, list);
			}
		} else {
			list.add(node);
		}
	}

	private static Node unwrapBlock(Node node) {
		if (node instanceof Node.BlockStmt block) {
			if (block.statements.size() == 1) {
				Node single = block.statements.get(0);
				if (!block.isLexicalScope || !hasDirectLexicalDecl(single)) {
					return unwrapBlock(single);
				}
			}
		}
		return node;
	}

	private static boolean hasDirectLexicalDecl(Node node) {
		if (node instanceof Node.VarDecl vd) {
			return vd.kind != Node.VarDecl.VarKind.VAR;
		}
		if (node instanceof Node.BlockStmt b && !b.isLexicalScope) {
			for (Node s : b.statements) {
				if (hasDirectLexicalDecl(s)) return true;
			}
		}
		return false;
	}

	public static Node foldNode(Node node) {
		if (node == null) return null;

		if (node instanceof Node.ExprStmt exprStmt) {
			Node foldedExpr = foldNode(exprStmt.expr);
			return new Node.ExprStmt(foldedExpr, exprStmt.line, exprStmt.column);
		}

		if (node instanceof Node.VarDecl varDecl) {
			Node foldedInit = varDecl.init != null ? foldNode(varDecl.init) : null;
			return new Node.VarDecl(varDecl.kind, varDecl.name, foldedInit, varDecl.line, varDecl.column);
		}

		if (node instanceof Node.BlockStmt blockStmt) {
			List<Node> newStmts = new ArrayList<>();
			for (Node s : blockStmt.statements) {
				Node folded = foldNode(s);
				if (folded != null) {
					if (folded instanceof Node.BlockStmt b && b.statements.isEmpty()) {
						continue;
					}
					newStmts.add(folded);
				}
			}
			return new Node.BlockStmt(newStmts, blockStmt.isLexicalScope, blockStmt.line, blockStmt.column);
		}

		if (node instanceof Node.IfStmt ifStmt) {
			Node foldedCond = foldNode(ifStmt.condition);
			Node foldedThen = foldNode(ifStmt.thenBranch);
			Node foldedElse = ifStmt.elseBranch != null ? foldNode(ifStmt.elseBranch) : null;

			if (foldedCond instanceof Node.LiteralExpr lit) {
				boolean truthy = JSOps.isTruthy(lit.value);
				if (truthy) {
					Node retained = unwrapBlock(foldedThen);
					if (foldedElse != null) {
						List<Node> deadVars = extractVarDecls(foldedElse);
						if (!deadVars.isEmpty()) {
							List<Node> stmts = new ArrayList<>();
							stmts.add(retained);
							stmts.addAll(deadVars);
							return new Node.BlockStmt(stmts, false, ifStmt.line, ifStmt.column);
						}
					}
					return retained;
				} else {
					Node retained = unwrapBlock(foldedElse != null ? foldedElse : new Node.BlockStmt(Collections.emptyList(), false, ifStmt.line, ifStmt.column));
					List<Node> deadVars = extractVarDecls(foldedThen);
					if (!deadVars.isEmpty()) {
						List<Node> stmts = new ArrayList<>();
						stmts.addAll(deadVars);
						stmts.add(retained);
						return new Node.BlockStmt(stmts, false, ifStmt.line, ifStmt.column);
					}
					return retained;
				}
			}
			return new Node.IfStmt(foldedCond, foldedThen, foldedElse, ifStmt.line, ifStmt.column);
		}

		if (node instanceof Node.WhileStmt whileStmt) {
			Node foldedCond = foldNode(whileStmt.condition);
			if (foldedCond instanceof Node.LiteralExpr lit && !JSOps.isTruthy(lit.value)) {
				List<Node> deadVars = extractVarDecls(whileStmt.body);
				return new Node.BlockStmt(deadVars, false, whileStmt.line, whileStmt.column);
			}
			Node foldedBody = foldNode(whileStmt.body);
			return new Node.WhileStmt(foldedCond, foldedBody, whileStmt.line, whileStmt.column);
		}

		if (node instanceof Node.ForStmt forStmt) {
			Node foldedInit   = forStmt.init != null ? foldNode(forStmt.init) : null;
			Node foldedCond   = forStmt.condition != null ? foldNode(forStmt.condition) : null;
			Node foldedUpdate = forStmt.update != null ? foldNode(forStmt.update) : null;
			Node foldedBody   = foldNode(forStmt.body);

			if (foldedCond instanceof Node.LiteralExpr lit && !JSOps.isTruthy(lit.value)) {
				List<Node> deadVars = extractVarDecls(foldedBody);
				if (deadVars.isEmpty()) {
					if (foldedInit instanceof Node.VarDecl || foldedInit instanceof Node.ExprStmt) {
						return foldedInit;
					}
					return foldedInit != null ? new Node.ExprStmt(foldedInit, forStmt.line, forStmt.column)
					 : new Node.BlockStmt(Collections.emptyList(), false, forStmt.line, forStmt.column);
				} else {
					List<Node> stmts = new ArrayList<>();
					if (foldedInit != null) stmts.add(foldedInit);
					stmts.addAll(deadVars);
					return new Node.BlockStmt(stmts, false, forStmt.line, forStmt.column);
				}
			}
			return new Node.ForStmt(foldedInit, foldedCond, foldedUpdate, foldedBody, forStmt.line, forStmt.column);
		}

		if (node instanceof Node.ForOfStmt forOf) {
			Node foldedIterable = foldNode(forOf.iterable);
			Node foldedBody     = foldNode(forOf.body);
			return new Node.ForOfStmt(forOf.varName, forOf.isDeclaration, forOf.declKind, foldedIterable, foldedBody, forOf.line, forOf.column);
		}

		if (node instanceof Node.ForInStmt forIn) {
			Node foldedObject = foldNode(forIn.object);
			Node foldedBody   = foldNode(forIn.body);
			return new Node.ForInStmt(forIn.varName, forIn.isDeclaration, forIn.declKind, foldedObject, foldedBody, forIn.line, forIn.column);
		}

		if (node instanceof Node.DoWhileStmt doWhile) {
			Node foldedBody = foldNode(doWhile.body);
			Node foldedCond = foldNode(doWhile.condition);
			return new Node.DoWhileStmt(foldedBody, foldedCond, doWhile.line, doWhile.column);
		}

		if (node instanceof Node.ThrowStmt throwStmt) {
			return new Node.ThrowStmt(foldNode(throwStmt.expr), throwStmt.line, throwStmt.column);
		}

		if (node instanceof Node.TryStmt tryStmt) {
			Node.BlockStmt tryB   = (Node.BlockStmt) foldNode(tryStmt.tryBlock);
			Node.BlockStmt catchB = tryStmt.catchBlock != null ? (Node.BlockStmt) foldNode(tryStmt.catchBlock) : null;
			Node.BlockStmt finB   = tryStmt.finallyBlock != null ? (Node.BlockStmt) foldNode(tryStmt.finallyBlock) : null;
			return new Node.TryStmt(tryB, tryStmt.catchParam, catchB, finB, tryStmt.line, tryStmt.column);
		}

		if (node instanceof Node.SwitchStmt switchStmt) {
			Node                  foldedDisc = foldNode(switchStmt.discriminant);
			List<Node.CaseClause> newCases   = new ArrayList<>();
			for (Node.CaseClause c : switchStmt.cases) {
				Node       newTest  = c.test != null ? foldNode(c.test) : null;
				List<Node> newStmts = new ArrayList<>();
				for (Node s : c.consequent) {
					Node fs = foldNode(s);
					if (fs != null) newStmts.add(fs);
				}
				newCases.add(new Node.CaseClause(newTest, newStmts, c.line, c.column));
			}
			return new Node.SwitchStmt(foldedDisc, newCases, switchStmt.line, switchStmt.column);
		}

		if (node instanceof Node.TypeOfExpr typeOf) {
			Node foldedInner = foldNode(typeOf.expr);
			if (foldedInner instanceof Node.LiteralExpr lit) {
				return new Node.LiteralExpr(JSOps.typeOf(lit.value), typeOf.line, typeOf.column);
			}
			return new Node.TypeOfExpr(foldedInner, typeOf.line, typeOf.column);
		}

		if (node instanceof Node.VoidExpr voidExpr) {
			return new Node.VoidExpr(foldNode(voidExpr.expr), voidExpr.line, voidExpr.column);
		}

		if (node instanceof Node.AssignExpr assign) {
			Node foldedTarget = foldNode(assign.target);
			Node foldedVal    = foldNode(assign.value);
			return new Node.AssignExpr(foldedTarget, assign.op, foldedVal, assign.line, assign.column);
		}

		if (node instanceof Node.UnaryExpr un) {
			Node inner = foldNode(un.expr);
			if (inner instanceof Node.LiteralExpr lit) {
				Object val = lit.value;
				if (un.op == TokenType.MINUS) {
					if (val instanceof Number num) {
						// 统一转成 double 取负后通过 createNumberLiteral 打包，完美兼顾 -0.0 与溢出提升
						return createNumberLiteral(-num.doubleValue(), un.line, un.column);
					}
				} else if (un.op == TokenType.PLUS) {
					return createNumberLiteral(JSOps.toDouble(val), un.line, un.column);
				} else if (un.op == TokenType.NOT) {
					boolean b = !JSOps.isTruthy(val);
					return new Node.LiteralExpr(b, un.line, un.column);
				} else if (un.op == TokenType.BIT_NOT) {
					return new Node.LiteralExpr(~JSOps.toInt(val), un.line, un.column);
				}
			}
			return new Node.UnaryExpr(un.op, inner, un.isPrefix, un.line, un.column);
		}

		if (node instanceof Node.BinaryExpr bin) {
			Node left  = foldNode(bin.left);
			Node right = foldNode(bin.right);

			// 左右均为常量：直接计算并返回 LiteralExpr
			if (left instanceof Node.LiteralExpr lLit && right instanceof Node.LiteralExpr rLit) {
				Node folded = foldBinaryLiterals(lLit.value, bin.op, rLit.value, bin.line, bin.column);
				if (folded != null) return folded;
			}

			// 代数恒等式与逻辑短路简化 (Algebraic & Logical Short-circuit Simplification)
			if (bin.op == TokenType.AND) {
				if (left instanceof Node.LiteralExpr lLit) {
					if (!JSOps.isTruthy(lLit.value)) return left;
					return right;
				}
			} else if (bin.op == TokenType.OR) {
				if (left instanceof Node.LiteralExpr lLit) {
					if (JSOps.isTruthy(lLit.value)) return left;
					return right;
				}
			} else if (bin.op == TokenType.PLUS) {
				if (isLiteralZero(right) && isGuaranteedNumeric(left)) return left;
				if (isLiteralZero(left) && isGuaranteedNumeric(right)) return right;
			} else if (bin.op == TokenType.MINUS) {
				if (isLiteralZero(right) && isGuaranteedNumeric(left)) return left;
			} else if (bin.op == TokenType.STAR) {
				if (isLiteralOne(right) && isGuaranteedNumeric(left)) return left;
				if (isLiteralOne(left) && isGuaranteedNumeric(right)) return right;
			} else if (bin.op == TokenType.SLASH) {
				if (isLiteralOne(right) && isGuaranteedNumeric(left)) return left;
			}

			return new Node.BinaryExpr(left, bin.op, right, bin.line, bin.column);
		}

		if (node instanceof Node.TernaryExpr ternary) {
			Node foldedCond = foldNode(ternary.condition);
			Node foldedThen = foldNode(ternary.thenExpr);
			Node foldedElse = foldNode(ternary.elseExpr);
			if (foldedCond instanceof Node.LiteralExpr lit) {
				if (JSOps.isTruthy(lit.value)) {
					return foldedThen;
				} else {
					return foldedElse;
				}
			}
			return new Node.TernaryExpr(foldedCond, foldedThen, foldedElse, ternary.line, ternary.column);
		}

		if (node instanceof Node.ReturnStmt ret) {
			Node val = ret.value != null ? foldNode(ret.value) : null;
			return new Node.ReturnStmt(val, ret.line, ret.column);
		}

		if (node instanceof Node.CallExpr call) {
			Node       callee = foldNode(call.callee);
			List<Node> args   = new ArrayList<>();
			for (Node a : call.arguments) {
				args.add(foldNode(a));
			}
			return new Node.CallExpr(callee, args, call.line, call.column);
		}

		if (node instanceof Node.NewExpr newExpr) {
			Node       ctor = foldNode(newExpr.constructor);
			List<Node> args = new ArrayList<>();
			for (Node a : newExpr.arguments) {
				args.add(foldNode(a));
			}
			return new Node.NewExpr(ctor, args, newExpr.line, newExpr.column);
		}

		if (node instanceof Node.MemberAccessExpr member) {
			Node target = foldNode(member.target);
			return new Node.MemberAccessExpr(target, member.property, member.line, member.column);
		}

		if (node instanceof Node.IndexAccessExpr idx) {
			Node target = foldNode(idx.target);
			Node index  = foldNode(idx.index);
			return new Node.IndexAccessExpr(target, index, idx.line, idx.column);
		}

		if (node instanceof Node.ObjectLiteralExpr objLit) {
			List<Node.ObjectLiteralExpr.Entry> newEntries = new ArrayList<>();
			// 记录可被安全原地替换的【纯字面量】在 newEntries 中的下标
			Map<Object, Integer> literalIndexMap = new HashMap<>();

			for (var e : objLit.entries) {
				if (e.isComputed()) {
					newEntries.add(new Node.ObjectLiteralExpr.Entry(foldNode(e.keyExpr()), foldNode(e.value()), e.kind()));
					continue;
				}
				var     foldedVal        = foldNode(e.value());
				boolean currentIsLiteral = (e.kind() == Node.PropertyKind.NORMAL) && (foldedVal instanceof Node.LiteralExpr);
				Integer prevLiteralIdx   = literalIndexMap.get(e.key());

				if (prevLiteralIdx != null && currentIsLiteral) {
					// 条件满足：旧值是纯字面量，且新值也是纯字面量
					// 原地替换！不仅删除了旧死代码，还完美保留了第一次声明时的 Key 遍历顺序
					newEntries.set(prevLiteralIdx, new Node.ObjectLiteralExpr.Entry(e.key(), foldedVal, e.kind()));
				} else {
					// 含有副作用（旧值含副作用需保留，或新值含副作用不能随意提前）
					// 追加到末尾，保留原样交给运行时
					newEntries.add(new Node.ObjectLiteralExpr.Entry(e.key(), foldedVal, e.kind()));

					if (currentIsLiteral) {
						// 如果当前是纯字面量，记录其位置，供后续可能出现的同名属性替换
						literalIndexMap.put(e.key(), newEntries.size() - 1);
					} else {
						// 如果当前属性有副作用，后续即便有同名属性也不能替换当前项
						literalIndexMap.remove(e.key());
					}
				}
			}

			return new Node.ObjectLiteralExpr(newEntries, objLit.line, objLit.column);
		}

		if (node instanceof Node.SpreadExpr se) {
			return new Node.SpreadExpr(foldNode(se.expr), se.line, se.column);
		}
		if (node instanceof Node.ArrayLiteralExpr arrLit) {
			List<Node> newElems = new ArrayList<>();
			for (var e : arrLit.elements) {
				newElems.add(foldNode(e));
			}
			return new Node.ArrayLiteralExpr(newElems, arrLit.line, arrLit.column);
		}

		if (node instanceof Node.FunctionDecl fn) {
			return new Node.FunctionDecl(fn.name, fn.params, (BlockStmt) foldNode(fn.body), fn.kind, fn.isAsync, fn.line, fn.column);
		}

		if (node instanceof Node.FunctionExpr fn) {
			return new Node.FunctionExpr(fn.name, fn.params, (BlockStmt) foldNode(fn.body), fn.isAsync, fn.line, fn.column);
		}

		if (node instanceof Node.AwaitExpr awaitExpr) {
			return new Node.AwaitExpr(foldNode(awaitExpr.expr), awaitExpr.line, awaitExpr.column);
		}

		if (node instanceof Node.DynamicImportExpr dyn) {
			return new Node.DynamicImportExpr(foldNode(dyn.specifier), dyn.line, dyn.column);
		}

		if (node instanceof Node.ExportDecl exp) {
			return new Node.ExportDecl(exp.isDefault, foldNode(exp.declaration), exp.namedSpecifiers, exp.fromModuleSpecifier, exp.isExportAll, exp.exportAllAs, exp.line, exp.column);
		}

		if (node instanceof Node.ImportDecl imp) {
			return imp;
		}

		return node;
	}

	private static Node foldBinaryLiterals(Object lVal, TokenType op, Object rVal, int line, int column) {
		// 1. 字符串拼接与比较
		if (lVal instanceof String lStr && rVal instanceof String rStr) {
			if (op == TokenType.PLUS) {
				return new Node.LiteralExpr(lStr + rStr, line, column);
			}
			int cmp = lStr.compareTo(rStr);
			return switch (op) {
				case LT -> new Node.LiteralExpr(cmp < 0, line, column);
				case LTE -> new Node.LiteralExpr(cmp <= 0, line, column);
				case GT -> new Node.LiteralExpr(cmp > 0, line, column);
				case GTE -> new Node.LiteralExpr(cmp >= 0, line, column);
				case EQ, EQ_EQ -> new Node.LiteralExpr(cmp == 0, line, column);
				case NOT_EQ, NOT_EQ_EQ -> new Node.LiteralExpr(cmp != 0, line, column);
				default -> null;
			};
		}
		if (op == TokenType.PLUS && (lVal instanceof String || rVal instanceof String)) {
			return new Node.LiteralExpr(JSOps.toStr(lVal) + JSOps.toStr(rVal), line, column);
		}

		// 2. 数值运算
		if (lVal instanceof Number lNum && rVal instanceof Number rNum) {
			boolean isIntOp = (lVal instanceof Integer || lVal instanceof Short || lVal instanceof Byte)
			                  && (rVal instanceof Integer || rVal instanceof Short || rVal instanceof Byte);

			if (isIntOp && op != TokenType.SLASH) {
				int l = lNum.intValue();
				int r = rNum.intValue();
				return switch (op) {
					case PLUS -> {
						long res = (long) l + (long) r;
						if (res >= Integer.MIN_VALUE && res <= Integer.MAX_VALUE) {
							yield new Node.LiteralExpr((int) res, line, column);
						}
						yield createNumberLiteral((double) res, line, column);
					}
					case MINUS -> {
						long res = (long) l - (long) r;
						if (res >= Integer.MIN_VALUE && res <= Integer.MAX_VALUE) {
							yield new Node.LiteralExpr((int) res, line, column);
						}
						yield createNumberLiteral((double) res, line, column);
					}
					case STAR -> {
						// 任何负数乘以 0（或 0 乘以负数），在 JS 中必须产出 -0.0
						if ((l == 0 && r < 0) || (r == 0 && l < 0)) {
							yield new Node.LiteralExpr(-0.0, line, column);
						}
						long res = (long) l * (long) r;
						if (res >= Integer.MIN_VALUE && res <= Integer.MAX_VALUE) {
							yield new Node.LiteralExpr((int) res, line, column);
						}
						yield createNumberLiteral((double) res, line, column);
					}
					case PERCENT -> r != 0 ? new Node.LiteralExpr(l % r, line, column) : null;
					case BIT_AND -> new Node.LiteralExpr(l & r, line, column);
					case BIT_OR -> new Node.LiteralExpr(l | r, line, column);
					case BIT_XOR -> new Node.LiteralExpr(l ^ r, line, column);
					case SHL -> new Node.LiteralExpr(l << r, line, column);
					case SHR -> new Node.LiteralExpr(l >> r, line, column);
					case USHR -> {
						int u = l >>> r;
						yield u >= 0 ? new Node.LiteralExpr(u, line, column) : createNumberLiteral((double) ((long) u & 0xFFFFFFFFL), line, column);
					}
					case LT -> new Node.LiteralExpr(l < r, line, column);
					case LTE -> new Node.LiteralExpr(l <= r, line, column);
					case GT -> new Node.LiteralExpr(l > r, line, column);
					case GTE -> new Node.LiteralExpr(l >= r, line, column);
					case EQ, EQ_EQ -> new Node.LiteralExpr(l == r, line, column);
					case NOT_EQ, NOT_EQ_EQ -> new Node.LiteralExpr(l != r, line, column);
					default -> null;
				};
			}

			double ld = lNum.doubleValue();
			double rd = rNum.doubleValue();
			return switch (op) {
				case PLUS -> createNumberLiteral(ld + rd, line, column);
				case MINUS -> createNumberLiteral(ld - rd, line, column);
				case STAR -> createNumberLiteral(ld * rd, line, column);
				case SLASH -> rd != 0.0 ? createNumberLiteral(ld / rd, line, column) : null;
				case PERCENT -> rd != 0.0 ? createNumberLiteral(ld % rd, line, column) : null;
				case BIT_AND -> new Node.LiteralExpr(JSOps.toInt(ld) & JSOps.toInt(rd), line, column);
				case BIT_OR -> new Node.LiteralExpr(JSOps.toInt(ld) | JSOps.toInt(rd), line, column);
				case BIT_XOR -> new Node.LiteralExpr(JSOps.toInt(ld) ^ JSOps.toInt(rd), line, column);
				case SHL -> new Node.LiteralExpr(JSOps.toInt(ld) << JSOps.toInt(rd), line, column);
				case SHR -> new Node.LiteralExpr(JSOps.toInt(ld) >> JSOps.toInt(rd), line, column);
				case USHR -> {
					int u = JSOps.toInt(ld) >>> JSOps.toInt(rd);
					yield u >= 0 ? new Node.LiteralExpr(u, line, column) : createNumberLiteral((double) ((long) u & 0xFFFFFFFFL), line, column);
				}
				case LT -> new Node.LiteralExpr(ld < rd, line, column);
				case LTE -> new Node.LiteralExpr(ld <= rd, line, column);
				case GT -> new Node.LiteralExpr(ld > rd, line, column);
				case GTE -> new Node.LiteralExpr(ld >= rd, line, column);
				case EQ, EQ_EQ -> new Node.LiteralExpr(ld == rd, line, column);
				case NOT_EQ, NOT_EQ_EQ -> new Node.LiteralExpr(ld != rd, line, column);
				default -> null;
			};
		}

		// 3. 逻辑运算符与布尔比较
		if (op == TokenType.AND) {
			return new Node.LiteralExpr(JSOps.isTruthy(lVal) ? rVal : lVal, line, column);
		}
		if (op == TokenType.OR) {
			return new Node.LiteralExpr(JSOps.isTruthy(lVal) ? lVal : rVal, line, column);
		}

		if (lVal instanceof Boolean lB && rVal instanceof Boolean rB) {
			if (op == TokenType.EQ || op == TokenType.EQ_EQ) {
				return new Node.LiteralExpr(lB.equals(rB), line, column);
			}
			if (op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) {
				return new Node.LiteralExpr(!lB.equals(rB), line, column);
			}
		}

		if (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ || op == TokenType.EQ || op == TokenType.NOT_EQ) {
			if (lVal == null || lVal instanceof JSUndefined || rVal == null || rVal instanceof JSUndefined) {
				Object  eqRes = (op == TokenType.EQ_EQ || op == TokenType.NOT_EQ_EQ) ? JSOps.strictEq(lVal, rVal) : JSOps.eq(lVal, rVal);
				boolean res   = (Boolean) eqRes;
				if (op == TokenType.NOT_EQ || op == TokenType.NOT_EQ_EQ) res = !res;
				return new Node.LiteralExpr(res, line, column);
			}
		}

		return null;
	}

	private static Node.LiteralExpr createNumberLiteral(double val, int line, int column) {
		// 保护 -0.0，防止 (int) 强转丢失符号位
		if (val == 0.0 && Double.doubleToRawLongBits(val) == 0x8000000000000000L) {
			return new Node.LiteralExpr(-0.0, line, column);
		}
		if (val >= Integer.MIN_VALUE && val <= Integer.MAX_VALUE && val == Math.floor(val) && !Double.isInfinite(val)) {
			return new Node.LiteralExpr((int) val, line, column);
		}
		// 仅在 double 属于合法 Long 范围内时才转为 long
		if (val >= -9.2233720368547758E18 && val <= 9.2233720368547758E18 && val == Math.floor(val) && !Double.isInfinite(val)) {
			return new Node.LiteralExpr((long) val, line, column);
		}
		return new Node.LiteralExpr(val, line, column);
	}

	private static boolean isLiteralZero(Node node) {
		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				return num.doubleValue() == 0.0;
			}
		}
		return false;
	}

	private static boolean isLiteralOne(Node node) {
		if (node instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number num) {
				return num.doubleValue() == 1.0;
			}
		}
		return false;
	}

	private static boolean isGuaranteedNumeric(Node node) {
		if (node instanceof Node.LiteralExpr lit && lit.value instanceof Number) return true;
		if (node instanceof Node.BinaryExpr bin) {
			if (bin.op == TokenType.MINUS || bin.op == TokenType.STAR || bin.op == TokenType.SLASH || bin.op == TokenType.PERCENT) {
				return true;
			}
			if (bin.op == TokenType.PLUS) {
				return isGuaranteedNumeric(bin.left) && isGuaranteedNumeric(bin.right);
			}
		}
		if (node instanceof Node.UnaryExpr un && (un.op == TokenType.PLUS || un.op == TokenType.MINUS || un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS)) {
			return true;
		}
		return false;
	}

	private static List<Node> extractVarDecls(Node node) {
		List<Node> out = new ArrayList<>();
		collectDeadVarDecls(node, out);
		return out;
	}

	private static void collectDeadVarDecls(Node node, List<Node> out) {
		if (node == null) return;
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr) {
			return;
		}
		if (node instanceof Node.VarDecl vd) {
			if (vd.kind == Node.VarDecl.VarKind.VAR) {
				out.add(new Node.VarDecl(vd.name, null, vd.line, vd.column));
			}
			return;
		}
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) collectDeadVarDecls(s, out);
		} else if (node instanceof Node.BlockStmt block) {
			for (Node s : block.statements) collectDeadVarDecls(s, out);
		} else if (node instanceof Node.IfStmt ifStmt) {
			collectDeadVarDecls(ifStmt.thenBranch, out);
			collectDeadVarDecls(ifStmt.elseBranch, out);
		} else if (node instanceof Node.WhileStmt whileStmt) {
			collectDeadVarDecls(whileStmt.body, out);
		} else if (node instanceof Node.DoWhileStmt doWhile) {
			collectDeadVarDecls(doWhile.body, out);
		} else if (node instanceof Node.ForStmt forStmt) {
			collectDeadVarDecls(forStmt.init, out);
			collectDeadVarDecls(forStmt.body, out);
		} else if (node instanceof Node.ForInStmt forIn) {
			collectDeadVarDecls(forIn.body, out);
		} else if (node instanceof Node.ForOfStmt forOf) {
			collectDeadVarDecls(forOf.body, out);
		} else if (node instanceof Node.TryStmt tryStmt) {
			collectDeadVarDecls(tryStmt.tryBlock, out);
			collectDeadVarDecls(tryStmt.catchBlock, out);
			collectDeadVarDecls(tryStmt.finallyBlock, out);
		} else if (node instanceof Node.SwitchStmt switchStmt) {
			for (Node.CaseClause c : switchStmt.cases) {
				for (Node s : c.consequent) collectDeadVarDecls(s, out);
			}
		}
	}

	public record ScriptGlobalConstInfo(Map<String, Object> values, int lastInitStmtIndex) {
		public static final ScriptGlobalConstInfo EMPTY = new ScriptGlobalConstInfo(Map.of(), -1);
	}

	public static ScriptGlobalConstInfo analyzeScriptGlobalConstants(Node.Program program) {
		if (program == null || program.body == null || program.body.isEmpty()) {
			return ScriptGlobalConstInfo.EMPTY;
		}
		Set<String>          mutated  = new HashSet<>();
		Map<String, Integer> topDecls = new HashMap<>();
		boolean[]            unsafe   = {false};
		scanProgramMutationsAndUnsafe(program, mutated, topDecls, unsafe, true);
		if (unsafe[0]) {
			return ScriptGlobalConstInfo.EMPTY;
		}

		Map<String, Object> env     = new LinkedHashMap<>();
		int                 lastIdx = -1;
		for (int i = 0; i < program.body.size(); i++) {
			Node stmt = program.body.get(i);
			if (stmt instanceof Node.FunctionDecl) {
				continue;
			}
			if (stmt instanceof Node.VarDecl vd) {
				if (vd.name == null || vd.init == null) {
					break;
				}
				Node.LiteralExpr evaluated = evalPureConst(vd.init, env);
				if (evaluated == null) {
					break;
				}
				String name = vd.name;
				if (!isReservedGlobalConstName(name)
				    && !mutated.contains(name)
				    && topDecls.getOrDefault(name, 0) == 1
				    && (evaluated.value instanceof Number || evaluated.value instanceof Boolean)) {
					env.put(name, evaluated.value);
					lastIdx = i;
				}
				continue;
			}
			break;
		}
		if (env.isEmpty() || lastIdx < 0) {
			return ScriptGlobalConstInfo.EMPTY;
		}
		return new ScriptGlobalConstInfo(Collections.unmodifiableMap(env), lastIdx);
	}

	private static boolean isReservedGlobalConstName(String name) {
		return "arguments".equals(name) || "this".equals(name) || "eval".equals(name)
		       || "undefined".equals(name) || "NaN".equals(name) || "Infinity".equals(name);
	}

	private static void scanProgramMutationsAndUnsafe(Node node, Set<String> mutated, Map<String, Integer> topDecls,
	                                                  boolean[] unsafe, boolean atTopLevel) {
		if (node == null || unsafe[0]) return;
		if (node instanceof Node.Program prog) {
			for (Node s : prog.body) scanProgramMutationsAndUnsafe(s, mutated, topDecls, unsafe, true);
			return;
		}
		if (node instanceof Node.BlockStmt block) {
			for (Node s : block.statements) scanProgramMutationsAndUnsafe(s, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.VarDecl vd) {
			if (vd.name != null && atTopLevel) {
				topDecls.merge(vd.name, 1, Integer::sum);
			}
			scanProgramMutationsAndUnsafe(vd.init, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.FunctionDecl fd) {
			if (fd.name != null && atTopLevel) {
				topDecls.merge(fd.name, 1, Integer::sum);
				mutated.add(fd.name);
			}
			scanProgramMutationsAndUnsafe(fd.body, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.ClassDecl cd) {
			if (cd.name != null && atTopLevel) {
				topDecls.merge(cd.name, 1, Integer::sum);
				mutated.add(cd.name);
			}
			scanProgramMutationsAndUnsafe(cd.superClass, mutated, topDecls, unsafe, false);
			if (cd.constructor != null) scanProgramMutationsAndUnsafe(cd.constructor.body, mutated, topDecls, unsafe, false);
			for (Node.FunctionDecl m : cd.methods) scanProgramMutationsAndUnsafe(m.body, mutated, topDecls, unsafe, false);
			for (Node.FunctionDecl m : cd.staticMethods) scanProgramMutationsAndUnsafe(m.body, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.FunctionExpr fe) {
			scanProgramMutationsAndUnsafe(fe.body, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.AssignExpr assign) {
			collectAssignTargetNames(assign.target, mutated);
			scanProgramMutationsAndUnsafe(assign.target, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(assign.value, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.UnaryExpr un) {
			if (un.op == TokenType.PLUS_PLUS || un.op == TokenType.MINUS_MINUS || un.op == TokenType.DELETE) {
				collectAssignTargetNames(un.expr, mutated);
			}
			scanProgramMutationsAndUnsafe(un.expr, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.CallExpr call) {
			if (call.callee instanceof Node.IdentifierExpr id && "eval".equals(id.name)) {
				unsafe[0] = true;
				return;
			}
			scanProgramMutationsAndUnsafe(call.callee, mutated, topDecls, unsafe, false);
			for (Node a : call.arguments) scanProgramMutationsAndUnsafe(a, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.DynamicImportExpr dyn) {
			scanProgramMutationsAndUnsafe(dyn.specifier, mutated, topDecls, unsafe, false);
			return;
		}
		if (node instanceof Node.ExprStmt es) {
			scanProgramMutationsAndUnsafe(es.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.IfStmt ifS) {
			scanProgramMutationsAndUnsafe(ifS.condition, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ifS.thenBranch, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ifS.elseBranch, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.WhileStmt ws) {
			scanProgramMutationsAndUnsafe(ws.condition, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ws.body, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.DoWhileStmt dws) {
			scanProgramMutationsAndUnsafe(dws.body, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(dws.condition, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ForStmt fs) {
			scanProgramMutationsAndUnsafe(fs.init, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(fs.condition, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(fs.update, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(fs.body, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ForInStmt fis) {
			if (fis.varName != null) mutated.add(fis.varName);
			scanProgramMutationsAndUnsafe(fis.object, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(fis.body, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ForOfStmt fos) {
			if (fos.varName != null) mutated.add(fos.varName);
			scanProgramMutationsAndUnsafe(fos.iterable, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(fos.body, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.TryStmt ts) {
			scanProgramMutationsAndUnsafe(ts.tryBlock, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ts.catchBlock, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ts.finallyBlock, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.SwitchStmt ss) {
			scanProgramMutationsAndUnsafe(ss.discriminant, mutated, topDecls, unsafe, false);
			for (Node.CaseClause c : ss.cases) {
				scanProgramMutationsAndUnsafe(c.test, mutated, topDecls, unsafe, false);
				for (Node s : c.consequent) scanProgramMutationsAndUnsafe(s, mutated, topDecls, unsafe, false);
			}
		} else if (node instanceof Node.ReturnStmt rs) {
			scanProgramMutationsAndUnsafe(rs.value, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ThrowStmt th) {
			scanProgramMutationsAndUnsafe(th.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.BinaryExpr bin) {
			scanProgramMutationsAndUnsafe(bin.left, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(bin.right, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.TernaryExpr t) {
			scanProgramMutationsAndUnsafe(t.condition, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(t.thenExpr, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(t.elseExpr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.TypeOfExpr to) {
			scanProgramMutationsAndUnsafe(to.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.VoidExpr ve) {
			scanProgramMutationsAndUnsafe(ve.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.AwaitExpr ae) {
			scanProgramMutationsAndUnsafe(ae.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.MemberAccessExpr ma) {
			scanProgramMutationsAndUnsafe(ma.target, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.IndexAccessExpr ia) {
			scanProgramMutationsAndUnsafe(ia.target, mutated, topDecls, unsafe, false);
			scanProgramMutationsAndUnsafe(ia.index, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.NewExpr ne) {
			scanProgramMutationsAndUnsafe(ne.constructor, mutated, topDecls, unsafe, false);
			for (Node a : ne.arguments) scanProgramMutationsAndUnsafe(a, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ObjectLiteralExpr ol) {
			for (var e : ol.entries) {
				if (e.isComputed()) scanProgramMutationsAndUnsafe(e.keyExpr(), mutated, topDecls, unsafe, false);
				scanProgramMutationsAndUnsafe(e.value(), mutated, topDecls, unsafe, false);
			}
		} else if (node instanceof Node.SpreadExpr se) {
			scanProgramMutationsAndUnsafe(se.expr, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ArrayLiteralExpr al) {
			for (Node e : al.elements) scanProgramMutationsAndUnsafe(e, mutated, topDecls, unsafe, false);
		} else if (node instanceof Node.ExportDecl ed) {
			scanProgramMutationsAndUnsafe(ed.declaration, mutated, topDecls, unsafe, atTopLevel);
		} else if (!(node instanceof Node.LiteralExpr || node instanceof Node.IdentifierExpr
		             || node instanceof Node.RegExpLiteral || node instanceof Node.BreakStmt
		             || node instanceof Node.ContinueStmt || node instanceof Node.SuperExpr
		             || node instanceof Node.ImportDecl)) {
			unsafe[0] = true;
		}
	}

	private static void collectAssignTargetNames(Node target, Set<String> mutated) {
		if (target == null) return;
		if (target instanceof Node.IdentifierExpr id) {
			mutated.add(id.name);
		} else if (target instanceof Node.ArrayLiteralExpr arr) {
			for (Node e : arr.elements) collectAssignTargetNames(e, mutated);
		} else if (target instanceof Node.ObjectLiteralExpr obj) {
			for (var e : obj.entries) collectAssignTargetNames(e.value(), mutated);
		}
	}

	private static Node.LiteralExpr evalPureConst(Node expr, Map<String, Object> env) {
		if (expr == null) return null;
		if (expr instanceof Node.LiteralExpr lit) {
			if (lit.value instanceof Number || lit.value instanceof Boolean) return lit;
			return null;
		}
		if (expr instanceof Node.IdentifierExpr id) {
			Object v = env.get(id.name);
			if (v != null) return new Node.LiteralExpr(v, id.line, id.column);
			return null;
		}
		if (expr instanceof Node.UnaryExpr un) {
			if (un.op != TokenType.MINUS && un.op != TokenType.PLUS && un.op != TokenType.NOT && un.op != TokenType.BIT_NOT) {
				return null;
			}
			Node.LiteralExpr inner = evalPureConst(un.expr, env);
			if (inner == null) return null;
			Node folded = foldNode(new Node.UnaryExpr(un.op, inner, un.isPrefix, un.line, un.column));
			return (folded instanceof Node.LiteralExpr lit && (lit.value instanceof Number || lit.value instanceof Boolean)) ? lit : null;
		}
		if (expr instanceof Node.BinaryExpr bin) {
			Node.LiteralExpr l = evalPureConst(bin.left, env);
			Node.LiteralExpr r = evalPureConst(bin.right, env);
			if (l == null || r == null) return null;
			Node folded = foldBinaryLiterals(l.value, bin.op, r.value, bin.line, bin.column);
			return (folded instanceof Node.LiteralExpr lit && (lit.value instanceof Number || lit.value instanceof Boolean)) ? lit : null;
		}
		if (expr instanceof Node.TernaryExpr t) {
			Node.LiteralExpr c = evalPureConst(t.condition, env);
			if (c == null) return null;
			return evalPureConst(JSOps.isTruthy(c.value) ? t.thenExpr : t.elseExpr, env);
		}
		return null;
	}

	public static Node.BlockStmt substituteGlobalConstsInFunc(Node.BlockStmt body, Set<String> shadowedInFunc,
	                                                          Map<String, Object> globalConsts, Set<String> usedConstsOut) {
		if (body == null || globalConsts == null || globalConsts.isEmpty()) return null;
		Set<String> allShadowed = new HashSet<>();
		if (shadowedInFunc != null) allShadowed.addAll(shadowedInFunc);
		collectDeclaredNamesInFunctionScope(body, allShadowed);

		boolean[] sawCall = {false};
		boolean[] changed = {false};
		Node      out     = substNode(body, allShadowed, globalConsts, sawCall, changed, usedConstsOut);
		if (!changed[0] || !(out instanceof Node.BlockStmt outBlock)) return null;
		Node folded = foldNode(outBlock);
		return (folded instanceof Node.BlockStmt fb) ? fb : outBlock;
	}

	private static void collectDeclaredNamesInFunctionScope(Node node, Set<String> out) {
		if (node == null) return;
		if (node instanceof Node.FunctionDecl fd) {
			if (fd.name != null) out.add(fd.name);
			return;
		}
		if (node instanceof Node.ClassDecl cd) {
			if (cd.name != null) out.add(cd.name);
			return;
		}
		if (node instanceof Node.FunctionExpr) {
			return;
		}
		if (node instanceof Node.VarDecl vd) {
			if (vd.name != null) out.add(vd.name);
			collectDeclaredNamesInFunctionScope(vd.init, out);
		} else if (node instanceof Node.BlockStmt bs) {
			for (Node s : bs.statements) collectDeclaredNamesInFunctionScope(s, out);
		} else if (node instanceof Node.IfStmt is) {
			collectDeclaredNamesInFunctionScope(is.thenBranch, out);
			collectDeclaredNamesInFunctionScope(is.elseBranch, out);
		} else if (node instanceof Node.WhileStmt ws) {
			collectDeclaredNamesInFunctionScope(ws.body, out);
		} else if (node instanceof Node.DoWhileStmt dws) {
			collectDeclaredNamesInFunctionScope(dws.body, out);
		} else if (node instanceof Node.ForStmt fs) {
			collectDeclaredNamesInFunctionScope(fs.init, out);
			collectDeclaredNamesInFunctionScope(fs.body, out);
		} else if (node instanceof Node.ForInStmt fis) {
			if (fis.varName != null) out.add(fis.varName);
			collectDeclaredNamesInFunctionScope(fis.body, out);
		} else if (node instanceof Node.ForOfStmt fos) {
			if (fos.varName != null) out.add(fos.varName);
			collectDeclaredNamesInFunctionScope(fos.body, out);
		} else if (node instanceof Node.TryStmt ts) {
			collectDeclaredNamesInFunctionScope(ts.tryBlock, out);
			if (ts.catchParam != null) out.add(ts.catchParam);
			collectDeclaredNamesInFunctionScope(ts.catchBlock, out);
			collectDeclaredNamesInFunctionScope(ts.finallyBlock, out);
		} else if (node instanceof Node.SwitchStmt ss) {
			for (Node.CaseClause c : ss.cases) {
				for (Node s : c.consequent) collectDeclaredNamesInFunctionScope(s, out);
			}
		}
	}

	private static boolean containsCallOrThrow(Node node) {
		if (node == null) return false;
		if (node instanceof Node.CallExpr || node instanceof Node.NewExpr || node instanceof Node.AwaitExpr
		    || node instanceof Node.DynamicImportExpr || node instanceof Node.ThrowStmt) {
			return true;
		}
		if (node instanceof Node.FunctionDecl || node instanceof Node.FunctionExpr || node instanceof Node.ClassDecl) {
			return false;
		}
		if (node instanceof Node.BlockStmt bs) {
			for (Node s : bs.statements) if (containsCallOrThrow(s)) return true;
			return false;
		}
		if (node instanceof Node.ExprStmt es) return containsCallOrThrow(es.expr);
		if (node instanceof Node.VarDecl vd) return containsCallOrThrow(vd.init);
		if (node instanceof Node.ReturnStmt rs) return containsCallOrThrow(rs.value);
		if (node instanceof Node.IfStmt is) return containsCallOrThrow(is.condition) || containsCallOrThrow(is.thenBranch) || containsCallOrThrow(is.elseBranch);
		if (node instanceof Node.WhileStmt ws) return containsCallOrThrow(ws.condition) || containsCallOrThrow(ws.body);
		if (node instanceof Node.DoWhileStmt dws) return containsCallOrThrow(dws.body) || containsCallOrThrow(dws.condition);
		if (node instanceof Node.ForStmt fs) return containsCallOrThrow(fs.init) || containsCallOrThrow(fs.condition) || containsCallOrThrow(fs.update) || containsCallOrThrow(fs.body);
		if (node instanceof Node.ForInStmt fis) return containsCallOrThrow(fis.object) || containsCallOrThrow(fis.body);
		if (node instanceof Node.ForOfStmt fos) return containsCallOrThrow(fos.iterable) || containsCallOrThrow(fos.body);
		if (node instanceof Node.TryStmt ts) return containsCallOrThrow(ts.tryBlock) || containsCallOrThrow(ts.catchBlock) || containsCallOrThrow(ts.finallyBlock);
		if (node instanceof Node.SwitchStmt ss) {
			if (containsCallOrThrow(ss.discriminant)) return true;
			for (Node.CaseClause c : ss.cases) {
				if (containsCallOrThrow(c.test)) return true;
				for (Node s : c.consequent) if (containsCallOrThrow(s)) return true;
			}
			return false;
		}
		if (node instanceof Node.AssignExpr a) return containsCallOrThrow(a.target) || containsCallOrThrow(a.value);
		if (node instanceof Node.BinaryExpr b) return containsCallOrThrow(b.left) || containsCallOrThrow(b.right);
		if (node instanceof Node.UnaryExpr u) return containsCallOrThrow(u.expr);
		if (node instanceof Node.TypeOfExpr t) return containsCallOrThrow(t.expr);
		if (node instanceof Node.VoidExpr v) return containsCallOrThrow(v.expr);
		if (node instanceof Node.TernaryExpr t) return containsCallOrThrow(t.condition) || containsCallOrThrow(t.thenExpr) || containsCallOrThrow(t.elseExpr);
		if (node instanceof Node.MemberAccessExpr m) return containsCallOrThrow(m.target);
		if (node instanceof Node.IndexAccessExpr ia) return containsCallOrThrow(ia.target) || containsCallOrThrow(ia.index);
		if (node instanceof Node.SpreadExpr se) return containsCallOrThrow(se.expr);
		if (node instanceof Node.ArrayLiteralExpr al) {
			for (Node e : al.elements) if (containsCallOrThrow(e)) return true;
			return false;
		}
		if (node instanceof Node.ObjectLiteralExpr ol) {
			for (var e : ol.entries) {
				if (e.isComputed() && containsCallOrThrow(e.keyExpr())) return true;
				if (containsCallOrThrow(e.value())) return true;
			}
			return false;
		}
		return false;
	}

	private static boolean alwaysTerminates(Node node) {
		if (node == null) return false;
		if (node instanceof Node.ReturnStmt || node instanceof Node.ThrowStmt
		    || node instanceof Node.BreakStmt || node instanceof Node.ContinueStmt) {
			return true;
		}
		if (node instanceof Node.BlockStmt bs) {
			for (Node s : bs.statements) {
				if (alwaysTerminates(s)) return true;
			}
			return false;
		}
		if (node instanceof Node.IfStmt is) {
			return is.elseBranch != null && alwaysTerminates(is.thenBranch) && alwaysTerminates(is.elseBranch);
		}
		return false;
	}

	private static Node substNode(Node node, Set<String> shadowed, Map<String, Object> consts,
	                              boolean[] sawCall, boolean[] changed, Set<String> usedOut) {
		if (node == null || sawCall[0]) return node;
		if (node instanceof Node.IdentifierExpr id) {
			if (!shadowed.contains(id.name)) {
				Object v = consts.get(id.name);
				if (v != null) {
					changed[0] = true;
					usedOut.add(id.name);
					return new Node.LiteralExpr(v, id.line, id.column);
				}
			}
			return id;
		}
		if (node instanceof Node.BlockStmt bs) {
			List<Node> out = new ArrayList<>(bs.statements.size());
			for (Node s : bs.statements) {
				out.add(substNode(s, shadowed, consts, sawCall, changed, usedOut));
			}
			return new Node.BlockStmt(out, bs.isLexicalScope, bs.line, bs.column);
		}
		if (node instanceof Node.ExprStmt es) {
			return new Node.ExprStmt(substNode(es.expr, shadowed, consts, sawCall, changed, usedOut), es.line, es.column);
		}
		if (node instanceof Node.VarDecl vd) {
			Node init = vd.init != null ? substNode(vd.init, shadowed, consts, sawCall, changed, usedOut) : null;
			return new Node.VarDecl(vd.kind, vd.name, init, vd.line, vd.column);
		}
		if (node instanceof Node.ReturnStmt rs) {
			Node val = rs.value != null ? substNode(rs.value, shadowed, consts, sawCall, changed, usedOut) : null;
			return new Node.ReturnStmt(val, rs.line, rs.column);
		}
		if (node instanceof Node.ThrowStmt th) {
			Node e = substNode(th.expr, shadowed, consts, sawCall, changed, usedOut);
			sawCall[0] = true;
			return new Node.ThrowStmt(e, th.line, th.column);
		}
		if (node instanceof Node.IfStmt is) {
			Node cond = substNode(is.condition, shadowed, consts, sawCall, changed, usedOut);
			boolean base = sawCall[0];
			Node thenB = substNode(is.thenBranch, shadowed, consts, sawCall, changed, usedOut);
			boolean thenSaw = sawCall[0] && !alwaysTerminates(is.thenBranch);
			sawCall[0] = base;
			Node elseB = is.elseBranch != null ? substNode(is.elseBranch, shadowed, consts, sawCall, changed, usedOut) : null;
			boolean elseSaw = (is.elseBranch != null) && sawCall[0] && !alwaysTerminates(is.elseBranch);
			sawCall[0] = base || thenSaw || elseSaw;
			return new Node.IfStmt(cond, thenB, elseB, is.line, is.column);
		}
		if (node instanceof Node.WhileStmt ws) {
			if (containsCallOrThrow(ws)) {
				sawCall[0] = true;
				return ws;
			}
			Node c = substNode(ws.condition, shadowed, consts, sawCall, changed, usedOut);
			Node b = substNode(ws.body, shadowed, consts, sawCall, changed, usedOut);
			return new Node.WhileStmt(c, b, ws.line, ws.column);
		}
		if (node instanceof Node.DoWhileStmt dws) {
			if (containsCallOrThrow(dws)) {
				sawCall[0] = true;
				return dws;
			}
			Node b = substNode(dws.body, shadowed, consts, sawCall, changed, usedOut);
			Node c = substNode(dws.condition, shadowed, consts, sawCall, changed, usedOut);
			return new Node.DoWhileStmt(b, c, dws.line, dws.column);
		}
		if (node instanceof Node.ForStmt fs) {
			Node init = fs.init != null ? substNode(fs.init, shadowed, consts, sawCall, changed, usedOut) : null;
			if (sawCall[0] || containsCallOrThrow(fs.condition) || containsCallOrThrow(fs.update) || containsCallOrThrow(fs.body)) {
				sawCall[0] = true;
				return new Node.ForStmt(init, fs.condition, fs.update, fs.body, fs.line, fs.column);
			}
			Node cond = fs.condition != null ? substNode(fs.condition, shadowed, consts, sawCall, changed, usedOut) : null;
			Node upd  = fs.update != null ? substNode(fs.update, shadowed, consts, sawCall, changed, usedOut) : null;
			Node body = substNode(fs.body, shadowed, consts, sawCall, changed, usedOut);
			return new Node.ForStmt(init, cond, upd, body, fs.line, fs.column);
		}
		if (node instanceof Node.ForInStmt || node instanceof Node.ForOfStmt || node instanceof Node.TryStmt || node instanceof Node.SwitchStmt) {
			sawCall[0] = true;
			return node;
		}
		if (node instanceof Node.AssignExpr a) {
			Node target = a.target;
			if (target instanceof Node.MemberAccessExpr ma) {
				target = new Node.MemberAccessExpr(substNode(ma.target, shadowed, consts, sawCall, changed, usedOut), ma.property, ma.line, ma.column);
			} else if (target instanceof Node.IndexAccessExpr ia) {
				Node t   = substNode(ia.target, shadowed, consts, sawCall, changed, usedOut);
				Node idx = substNode(ia.index, shadowed, consts, sawCall, changed, usedOut);
				target = new Node.IndexAccessExpr(t, idx, ia.line, ia.column);
			}
			Node val = substNode(a.value, shadowed, consts, sawCall, changed, usedOut);
			return new Node.AssignExpr(target, a.op, val, a.line, a.column);
		}
		if (node instanceof Node.BinaryExpr b) {
			Node l = substNode(b.left, shadowed, consts, sawCall, changed, usedOut);
			if (b.op == TokenType.AND || b.op == TokenType.OR) {
				boolean base = sawCall[0];
				Node    r    = substNode(b.right, shadowed, consts, sawCall, changed, usedOut);
				sawCall[0] = base || sawCall[0];
				return new Node.BinaryExpr(l, b.op, r, b.line, b.column);
			}
			Node r = substNode(b.right, shadowed, consts, sawCall, changed, usedOut);
			return new Node.BinaryExpr(l, b.op, r, b.line, b.column);
		}
		if (node instanceof Node.UnaryExpr u) {
			if (u.op == TokenType.PLUS_PLUS || u.op == TokenType.MINUS_MINUS || u.op == TokenType.DELETE) {
				return u;
			}
			return new Node.UnaryExpr(u.op, substNode(u.expr, shadowed, consts, sawCall, changed, usedOut), u.isPrefix, u.line, u.column);
		}
		if (node instanceof Node.TypeOfExpr t) {
			return new Node.TypeOfExpr(substNode(t.expr, shadowed, consts, sawCall, changed, usedOut), t.line, t.column);
		}
		if (node instanceof Node.VoidExpr v) {
			return new Node.VoidExpr(substNode(v.expr, shadowed, consts, sawCall, changed, usedOut), v.line, v.column);
		}
		if (node instanceof Node.TernaryExpr t) {
			Node cond = substNode(t.condition, shadowed, consts, sawCall, changed, usedOut);
			boolean base = sawCall[0];
			Node th = substNode(t.thenExpr, shadowed, consts, sawCall, changed, usedOut);
			boolean tSaw = sawCall[0];
			sawCall[0] = base;
			Node el = substNode(t.elseExpr, shadowed, consts, sawCall, changed, usedOut);
			sawCall[0] = base || tSaw || sawCall[0];
			return new Node.TernaryExpr(cond, th, el, t.line, t.column);
		}
		if (node instanceof Node.MemberAccessExpr m) {
			return new Node.MemberAccessExpr(substNode(m.target, shadowed, consts, sawCall, changed, usedOut), m.property, m.line, m.column);
		}
		if (node instanceof Node.IndexAccessExpr ia) {
			Node t   = substNode(ia.target, shadowed, consts, sawCall, changed, usedOut);
			Node idx = substNode(ia.index, shadowed, consts, sawCall, changed, usedOut);
			return new Node.IndexAccessExpr(t, idx, ia.line, ia.column);
		}
		if (node instanceof Node.CallExpr call) {
			Node       callee = substNode(call.callee, shadowed, consts, sawCall, changed, usedOut);
			List<Node> args   = new ArrayList<>(call.arguments.size());
			for (Node a : call.arguments) args.add(substNode(a, shadowed, consts, sawCall, changed, usedOut));
			sawCall[0] = true;
			return new Node.CallExpr(callee, args, call.line, call.column);
		}
		if (node instanceof Node.NewExpr ne) {
			Node       ctor = substNode(ne.constructor, shadowed, consts, sawCall, changed, usedOut);
			List<Node> args = new ArrayList<>(ne.arguments.size());
			for (Node a : ne.arguments) args.add(substNode(a, shadowed, consts, sawCall, changed, usedOut));
			sawCall[0] = true;
			return new Node.NewExpr(ctor, args, ne.line, ne.column);
		}
		if (node instanceof Node.SpreadExpr se) {
			return new Node.SpreadExpr(substNode(se.expr, shadowed, consts, sawCall, changed, usedOut), se.line, se.column);
		}
		if (node instanceof Node.ArrayLiteralExpr al) {
			List<Node> elems = new ArrayList<>(al.elements.size());
			for (Node e : al.elements) elems.add(substNode(e, shadowed, consts, sawCall, changed, usedOut));
			return new Node.ArrayLiteralExpr(elems, al.line, al.column);
		}
		if (node instanceof Node.ObjectLiteralExpr ol) {
			List<Node.ObjectLiteralExpr.Entry> entries = new ArrayList<>(ol.entries.size());
			for (var e : ol.entries) {
				Node k = e.isComputed() ? substNode(e.keyExpr(), shadowed, consts, sawCall, changed, usedOut) : null;
				Node v = substNode(e.value(), shadowed, consts, sawCall, changed, usedOut);
				entries.add(e.isComputed() ? new Node.ObjectLiteralExpr.Entry(k, v, e.kind()) : new Node.ObjectLiteralExpr.Entry(e.key(), v, e.kind()));
			}
			return new Node.ObjectLiteralExpr(entries, ol.line, ol.column);
		}
		if (node instanceof Node.AwaitExpr || node instanceof Node.DynamicImportExpr) {
			sawCall[0] = true;
		}
		return node;
	}
}
