package dev.jev.wechatmood.hook;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

public final class MomentsSnsReflectionFixtures {
    private MomentsSnsReflectionFixtures() {}

    public static Object nested(Object snsInfo) {
        return new ObfuscatedItem(new OpaqueHolder(snsInfo));
    }

    public static Object viaGetter(Object snsInfo) {
        return new GetterItem(snsInfo);
    }

    public static Object contentOnlySnsInfo(byte[] content) {
        return contentSnsInfo(content, true, null);
    }

    public static Object contentFieldOnlySnsInfo(byte[] content) {
        return contentSnsInfo(content, false, null);
    }

    public static Object snsInfoWithDescription(String description, byte[] content) {
        return contentSnsInfo(content, true, description);
    }

    // The resolver checks the exact class name. An isolated class lets these fixtures omit
    // getContentDesc/getContent without changing the existing shared SnsInfo test class.
    private static Object contentSnsInfo(byte[] content, boolean contentGetter, String description) {
        String type = "com/tencent/mm/plugin/sns/storage/SnsInfo";
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, type, null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL, "content", "[B", null, null).visitEnd();
        MethodVisitor constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "([B)V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitVarInsn(Opcodes.ALOAD, 1);
        constructor.visitFieldInsn(Opcodes.PUTFIELD, type, "content", "[B");
        constructor.visitInsn(Opcodes.RETURN);
        constructor.visitMaxs(0, 0);
        constructor.visitEnd();
        stringGetter(writer, "getSnsId", "sns_table_-123");
        stringGetter(writer, "getUserName", "wxid_a");
        if (description != null) stringGetter(writer, "getContentDesc", description);
        if (contentGetter) {
            MethodVisitor getter = writer.visitMethod(Opcodes.ACC_PUBLIC, "getContent", "()[B", null, null);
            getter.visitCode();
            getter.visitVarInsn(Opcodes.ALOAD, 0);
            getter.visitFieldInsn(Opcodes.GETFIELD, type, "content", "[B");
            getter.visitInsn(Opcodes.ARETURN);
            getter.visitMaxs(0, 0);
            getter.visitEnd();
        }
        writer.visitEnd();
        Class<?> fixture = new SnsInfoLoader().define(writer.toByteArray());
        try {
            return fixture.getConstructor(byte[].class).newInstance((Object) content);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private static void stringGetter(ClassWriter writer, String name, String value) {
        MethodVisitor getter = writer.visitMethod(Opcodes.ACC_PUBLIC, name, "()Ljava/lang/String;", null, null);
        getter.visitCode();
        getter.visitLdcInsn(value);
        getter.visitInsn(Opcodes.ARETURN);
        getter.visitMaxs(0, 0);
        getter.visitEnd();
    }

    private static final class SnsInfoLoader extends ClassLoader {
        private SnsInfoLoader() { super(MomentsSnsReflectionFixtures.class.getClassLoader()); }

        private Class<?> define(byte[] bytes) {
            return defineClass("com.tencent.mm.plugin.sns.storage.SnsInfo", bytes, 0, bytes.length);
        }
    }

    public static final class ObfuscatedItem {
        private final OpaqueHolder q;
        private ObfuscatedItem(OpaqueHolder q) { this.q = q; }
    }

    public static final class OpaqueHolder {
        private final Object value;
        private OpaqueHolder(Object value) { this.value = value; }
    }

    public static final class GetterItem {
        private final Object info;
        private GetterItem(Object info) { this.info = info; }
        public Object getSnsInfo() { return info; }
    }
}
