import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import java.io.*;
import java.util.jar.*;
import java.util.zip.ZipEntry;

/**
 * Shade/relocate the bundled ASM in the bootstrapper jar: org/objectweb/asm -> dev/anl/shadow/asm.
 *
 * WHY THIS EXISTS: the bootstrapper ships as a -javaagent, which lands on the SYSTEM classpath.
 * Fabric Loader bundles its own copy of ASM and, at startup, LoaderUtil.verifyClasspath() aborts
 * the launch if it finds "duplicate ASM classes on the classpath". Relocating our ASM into a
 * private package removes that collision while keeping our transformer (KnotHook) working, because
 * ClassRemapper rewrites its org/objectweb/asm references to the private package too.
 *
 * Drops module-info.class (the agent jar is a plain classpath jar, not a module) and preserves the
 * input jar's MANIFEST (the agent's Premain-Class/Agent-Class headers).
 *
 * Usage: java -cp "<asm.jar>;<asm-commons.jar>;<asm-tree.jar>;<dir-with-Relocate.class>" \
 *             Relocate <in-unshaded.jar> <out-shaded.jar>
 */
public class Relocate {
    static final String FROM = "org/objectweb/asm";
    static final String TO   = "dev/anl/shadow/asm";

    public static void main(String[] a) throws Exception {
        String inJar = a[0], outJar = a[1];
        Remapper rm = new Remapper() {
            @Override public String map(String name) {
                return name.startsWith(FROM) ? TO + name.substring(FROM.length()) : name;
            }
        };
        Manifest mf;
        try (JarFile jf = new JarFile(inJar)) { mf = jf.getManifest(); }

        int classes = 0, asmRelocated = 0, dropped = 0, resources = 0;
        try (JarFile jf = new JarFile(inJar);
             JarOutputStream jos = new JarOutputStream(new BufferedOutputStream(new FileOutputStream(outJar)), mf)) {
            var en = jf.entries();
            while (en.hasMoreElements()) {
                JarEntry e = en.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.equals("META-INF/MANIFEST.MF")) continue; // written by the JOS(mf) ctor
                if (name.endsWith("module-info.class")) { dropped++; continue; }
                byte[] data;
                try (InputStream is = jf.getInputStream(e)) { data = is.readAllBytes(); }
                if (name.endsWith(".class")) {
                    ClassReader cr = new ClassReader(data);
                    ClassWriter cw = new ClassWriter(0);
                    cr.accept(new ClassRemapper(cw, rm), 0);
                    data = cw.toByteArray();
                    String internal = name.substring(0, name.length() - ".class".length());
                    String mapped = rm.map(internal);
                    if (!mapped.equals(internal)) asmRelocated++;
                    name = mapped + ".class";
                    classes++;
                } else {
                    resources++;
                }
                jos.putNextEntry(new ZipEntry(name));
                jos.write(data);
                jos.closeEntry();
            }
        }
        System.out.printf("relocated jar: %s%n classes=%d (asm relocated=%d) resources=%d module-info dropped=%d%n",
                outJar, classes, asmRelocated, resources, dropped);
    }
}
