package dev.anl.bootstrap;

import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;

import java.lang.instrument.*;
import java.security.ProtectionDomain;

/**
 * ClassFileTransformer that injects Bridge callbacks into three Fabric Loader classes.
 *
 * Hook A — net/fabricmc/loader/impl/launch/knot/KnotClassLoader.<init>
 *   At RETURN: Bridge.onKnotInit(this)
 *   Effect: adds our anlmem: URL to DynamicURLClassLoader so classes+assets load from RAM.
 *
 * Hook B — net/fabricmc/loader/impl/launch/FabricMixinBootstrap.init
 *   At RETURN: Bridge.onMixinBootstrapInit()  (must be after the body calls MixinBootstrap.init())
 *   Effect: calls Mixins.addConfiguration("decoy.mixins.json") once the Mixin env is ready.
 *   (Verified against fabric-loader 0.19.5: the class is in the .launch package, and
 *    init(EnvType, FabricLoaderImpl) is its public static entry.)
 *
 * Hook C — net/fabricmc/loader/impl/FabricLoaderImpl.loadClassTweakers
 *   At HEAD: Bridge.onLoadClassTweakers(this)
 *   Effect: reads decoy.accesswidener into Fabric's ClassTweaker early enough.
 *   (Verified against 0.19.5: loadClassTweakers()/getClassTweaker() live on FabricLoaderImpl,
 *    NOT KnotClassDelegate, and the AW system is now the shaded classtweaker lib.)
 *
 * All three hooks use Bridge (in bootstrap classloader) so they're visible from Knot.
 */
public final class KnotHook implements ClassFileTransformer {

    private static final String BRIDGE = "dev/anl/bootstrap/Bridge";

    @Override
    public byte[] transform(ClassLoader loader, String className,
                            Class<?> redef, ProtectionDomain pd, byte[] buf)
            throws IllegalClassFormatException {
        if (className == null) return null;
        return switch (className) {
            case "net/fabricmc/loader/impl/launch/knot/KnotClassLoader"
                -> transformKnotClassLoader(buf);
            case "net/fabricmc/loader/impl/launch/FabricMixinBootstrap"
                -> transformFabricMixinBootstrap(buf);
            case "net/fabricmc/loader/impl/FabricLoaderImpl"
                -> transformFabricLoaderImpl(buf);
            default -> null;
        };
    }

    // ---- Hook A: KnotClassLoader.<init> — inject at RETURN ----

    private byte[] transformKnotClassLoader(byte[] buf) {
        try {
            ClassReader cr = new ClassReader(buf);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int acc, String name, String desc,
                                                 String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(acc, name, desc, sig, ex);
                    if ("<init>".equals(name)) {
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override public void visitInsn(int opcode) {
                                if (opcode == Opcodes.RETURN) {
                                    // Bridge.onKnotInit(this)
                                    mv.visitVarInsn(Opcodes.ALOAD, 0);
                                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                        "onKnotInit", "(Ljava/lang/Object;)V", false);
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    return mv;
                }
            }, 0);
            System.out.println("[ANL] Hook A injected into KnotClassLoader.<init>");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[ANL] Hook A injection failed: " + t);
            return null;
        }
    }

    // ---- Hook B: FabricMixinBootstrap.init — inject at HEAD ----

    private byte[] transformFabricMixinBootstrap(byte[] buf) {
        try {
            ClassReader cr = new ClassReader(buf);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int acc, String name, String desc,
                                                 String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(acc, name, desc, sig, ex);
                    if ("init".equals(name)) {
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            // Inject at RETURN (TAIL), NOT at HEAD. FabricMixinBootstrap.init calls
                            // MixinBootstrap.init() and registers every mod's mixin config in its body;
                            // only after that is the Mixin environment ready for Mixins.addConfiguration.
                            // At HEAD it throws "you didn't call MixinBootstrap.init()".
                            @Override public void visitInsn(int opcode) {
                                if (opcode == Opcodes.RETURN) {
                                    // Bridge.onMixinBootstrapInit()
                                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                        "onMixinBootstrapInit", "()V", false);
                                }
                                super.visitInsn(opcode);
                            }
                        };
                    }
                    return mv;
                }
            }, 0);
            System.out.println("[ANL] Hook B injected into FabricMixinBootstrap.init");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[ANL] Hook B injection failed: " + t);
            return null;
        }
    }

    // ---- Hook C: FabricLoaderImpl.loadClassTweakers — inject at HEAD ----

    private byte[] transformFabricLoaderImpl(byte[] buf) {
        try {
            ClassReader cr = new ClassReader(buf);
            ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);
            cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
                @Override
                public MethodVisitor visitMethod(int acc, String name, String desc,
                                                 String sig, String[] ex) {
                    MethodVisitor mv = super.visitMethod(acc, name, desc, sig, ex);
                    if ("loadClassTweakers".equals(name)) {
                        return new MethodVisitor(Opcodes.ASM9, mv) {
                            @Override public void visitCode() {
                                super.visitCode();
                                // Bridge.onLoadClassTweakers(this)
                                mv.visitVarInsn(Opcodes.ALOAD, 0);
                                mv.visitMethodInsn(Opcodes.INVOKESTATIC, BRIDGE,
                                    "onLoadClassTweakers", "(Ljava/lang/Object;)V", false);
                            }
                        };
                    }
                    return mv;
                }
            }, 0);
            System.out.println("[ANL] Hook C injected into FabricLoaderImpl.loadClassTweakers");
            return cw.toByteArray();
        } catch (Throwable t) {
            System.err.println("[ANL] Hook C injection failed: " + t);
            return null;
        }
    }
}
