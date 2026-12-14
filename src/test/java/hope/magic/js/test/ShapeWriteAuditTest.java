package hope.magic.js.test;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P40-A 静态回归：JSObject.shape / shapeId 只允许在 {@link hope.magic.js.runtime.JSObject}
 * 的构造器与 {@code setShape} 中写入（字节码 PUTFIELD 级检查）。
 *
 * <p>shapeId 是 shape.id 的冗余缓存，任何绕过 {@code JSObject.setShape} 的直接写入都会让缓存陈旧，
 * 进而使 shapeId 守卫错误命中（读取错误槽位/类型）。该测试扫描编译产物，发现新的写入方立即失败，
 * 防止后续改动悄悄破坏一致性。</p>
 */
public class ShapeWriteAuditTest {
	private static final String JS_OBJECT = "hope/magic/js/runtime/JSObject";
	private static final String SHAPE    = "shape";
	private static final String SHAPE_ID = "shapeId";

	@Test
	public void onlyJsObjectConstructorsAndSetShapeWriteShapeFields() throws IOException {
		Path classes = Paths.get("build/classes/java/main");
		assertTrue(Files.isDirectory(classes), "missing compiled classes: " + classes.toAbsolutePath());

		List<String> violations = new ArrayList<>();
		try (Stream<Path> walk = Files.walk(classes)) {
			for (Path p : (Iterable<Path>) walk.filter(x -> x.toString().endsWith(".class"))::iterator) {
				scan(p, violations);
			}
		}
		assertTrue(violations.isEmpty(),
		           "JSObject.shape/shapeId must only be written by JSObject.<init> and JSObject.setShape,"
		           + " but found:\n  " + String.join("\n  ", violations));
	}

	private void scan(Path file, List<String> violations) throws IOException {
		byte[] bytes = Files.readAllBytes(file);
		ClassReader reader = new ClassReader(bytes);
		reader.accept(new ClassVisitor(Opcodes.ASM9) {
			private String owner;

			@Override
			public void visit(int version, int access, String name, String signature, String superName,
			                  String[] interfaces) {
				this.owner = name;
			}

			@Override
			public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
				// 允许声明自己同名字段（如 ChainedCallSite$MegaEntry.shape），它不属于 JSObject
				return null;
			}

			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
			                                 String[] exceptions) {
				return new MethodVisitor(Opcodes.ASM9) {
					@Override
					public void visitFieldInsn(int opcode, String fieldOwner, String fieldName, String fieldDesc) {
						if (opcode != Opcodes.PUTFIELD) return;
						if (!JS_OBJECT.equals(fieldOwner)) return;
						if (!SHAPE.equals(fieldName) && !SHAPE_ID.equals(fieldName)) return;
						boolean allowed = JS_OBJECT.equals(owner)
						                  && (name.startsWith("<init>") || "setShape".equals(name));
						if (!allowed) {
							violations.add(owner.replace('/', '.') + "." + name + " writes " + fieldOwner + "."
							               + fieldName + " (file " + file.getFileName() + ")");
						}
					}
				};
			}
		}, 0);
	}
}
