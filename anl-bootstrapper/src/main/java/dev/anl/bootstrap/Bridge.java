package dev.anl.bootstrap;

import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.util.Map;
import java.util.zip.*;
import java.util.concurrent.*;

/**
 * Static bridge between the agent (system/bootstrap classloader) and injected hooks
 * running inside Knot's classloader context.
 *
 * This class is added to the bootstrap classloader via
 * Instrumentation.appendToBootstrapClassLoaderSearch, making it visible from every
 * classloader — including KnotClassLoader and its children.
 *
 * Injected bytecode in Fabric classes calls the static methods here.
 */
public final class Bridge {

    // Decrypted jar bytes, populated by premain() before any Knot code runs.
    public static volatile byte[] decryptedJarBytes;

    // Parsed entry map (name -> bytes), created lazily when first hook fires.
    private static volatile Map<String, byte[]> entryMap;

    // The anlmem: base URL whose handler serves entries from the map.
    private static volatile URL anlMemBase;

    // The KnotClassLoader instance, captured at Hook A, used to add the URL AFTER mod discovery.
    private static volatile Object knotClassLoaderRef;

    // Set to true once Hook A has indexed the jar and captured the classloader.
    private static volatile boolean knotInitialized = false;

    // Set to true once we've added our URL to Knot's DynamicURLClassLoader.
    private static volatile boolean urlInjected = false;

    // Set to true once we've registered our Mixin config.
    private static volatile boolean mixinRegistered = false;

    // Set to true once we've registered our accessWidener.
    private static volatile boolean awRegistered = false;

    private Bridge() {}

    // ---- Hook A: called at the end of KnotClassLoader.<init> ----

    public static void onKnotInit(Object knotClassLoader) {
        if (knotInitialized) return;
        knotInitialized = true;
        try {
            knotClassLoaderRef = knotClassLoader;   // captured for the deferred URL injection
            byte[] jarBytes = decryptedJarBytes;
            if (jarBytes == null) {
                System.err.println("[ANL] ERROR: decryptedJarBytes not set when KnotClassLoader initialized");
                return;
            }
            Map<String, byte[]> entries = indexJar(jarBytes);
            entryMap = entries;
            anlMemBase = buildAnlMemUrl(entries);

            // IMPORTANT: do NOT add the anlmem URL to the classloader here. Fabric's mod discovery
            // runs immediately after this (FabricLoaderImpl.load) and enumerates
            // getResources("fabric.mod.json"); with our URL present, the decoy's fabric.mod.json
            // surfaces as an "anlmem:" URL that Fabric can't convert to a file path, which breaks
            // classpath mod discovery (observed in dev: only the 2 builtin mods load, everything
            // else silently dropped). We add the URL at the first POST-discovery hook instead
            // (loadClassTweakers / mixin bootstrap) -- see ensureInRamUrlAdded().
            System.out.println("[ANL] in-RAM mod indexed (" + entries.size()
                + " entries); URL injection deferred until after mod discovery");
        } catch (Throwable t) {
            System.err.println("[ANL] ERROR in onKnotInit: " + t);
            t.printStackTrace(System.err);
        }
    }

    /**
     * Add the in-RAM anlmem URL to Knot's classloader. Idempotent. MUST be called only AFTER
     * Fabric's mod discovery has run, so the decoy's fabric.mod.json never appears to the
     * ClasspathModCandidateFinder. Invoked from the first post-discovery hook (Hook C, then Hook B
     * as a backstop). After this returns, the decoy's classes and assets load from RAM.
     */
    private static synchronized void ensureInRamUrlAdded() {
        if (urlInjected) return;
        Object knotClassLoader = knotClassLoaderRef;
        URL base = anlMemBase;
        if (knotClassLoader == null || base == null) {
            System.err.println("[ANL] WARN: cannot add in-RAM URL yet (knot CL or URL not ready)");
            return;
        }
        try {
            // Fabric Loader 0.19.5: KnotClassLoader exposes a public addUrlFwd(URL) that forwards to
            // its private DynamicURLClassLoader (field "urlLoader"). Prefer it -- it avoids reflecting
            // into java.base's URLClassLoader.addURL. Fall back to field reflection + scan otherwise.
            boolean added = tryAddUrlFwd(knotClassLoader, base)
                         || tryAddUrl(knotClassLoader, base, "urlLoader")
                         || tryAddUrl(knotClassLoader, base, "loader")
                         || scanAndAddUrl(knotClassLoader, base);
            if (!added && knotClassLoader instanceof URLClassLoader ucl) {
                addUrlDirect(ucl, base);
                added = true;
            }
            urlInjected = added;
            if (added) {
                System.out.println("[ANL] in-RAM mod URL added to KnotClassLoader (post-discovery): " + base);
            } else {
                System.err.println("[ANL] WARN: could not add in-RAM URL to KnotClassLoader");
            }
        } catch (Throwable t) {
            System.err.println("[ANL] ERROR adding in-RAM URL: " + t);
            t.printStackTrace(System.err);
        }
    }

    // ---- Hook B: called at the start of FabricMixinBootstrap.init() ----

    public static void onMixinBootstrapInit() {
        if (mixinRegistered) return;
        mixinRegistered = true;
        try {
            // Backstop (in case loadClassTweakers didn't run): make sure the in-RAM URL is live
            // before we register the mixin config, so the decoy's mixin classes resolve from RAM
            // when Mixin applies them. Idempotent with the Hook C call.
            ensureInRamUrlAdded();

            // SpongeMixin's Mixins class is loaded in Knot's context.
            // We load it via the current thread's context classloader (Knot).
            ClassLoader knot = Thread.currentThread().getContextClassLoader();
            if (knot == null) knot = ClassLoader.getSystemClassLoader();
            Class<?> mixins = Class.forName("org.spongepowered.asm.mixin.Mixins", true, knot);
            Method addCfg = mixins.getMethod("addConfiguration", String.class);
            addCfg.invoke(null, "decoy.mixins.json");
            System.out.println("[ANL] Mixins.addConfiguration('decoy.mixins.json') called — mixin registered early");
        } catch (Throwable t) {
            System.err.println("[ANL] ERROR in onMixinBootstrapInit (mixin registration): " + t);
            t.printStackTrace(System.err);
        }
    }

    // ---- Hook C: called at the start of FabricLoaderImpl.loadClassTweakers() ----
    // loaderImpl is the FabricLoaderImpl instance (passed as `this` by the injected hook).

    public static void onLoadClassTweakers(Object loaderImpl) {
        if (awRegistered) return;
        awRegistered = true;
        try {
            // Mod discovery has finished by the time loadClassTweakers runs, so it is now safe to
            // expose the in-RAM mod to Knot's classloader (the decoy's fabric.mod.json can no longer
            // disrupt the ClasspathModCandidateFinder). This is the earliest post-discovery hook.
            ensureInRamUrlAdded();

            Map<String, byte[]> entries = entryMap;
            if (entries == null) {
                System.err.println("[ANL] WARN: entry map not built when loadClassTweakers fired");
                return;
            }
            byte[] awBytes = entries.get("decoy.accesswidener");
            if (awBytes == null) {
                System.err.println("[ANL] WARN: decoy.accesswidener not found in in-RAM entries");
                return;
            }

            // Fabric Loader 0.19.5 replaced the old net.fabricmc.accesswidener API with the shaded
            // classtweaker lib. FabricLoaderImpl.getClassTweaker() returns a ClassTweaker (which is
            // itself a ClassTweakerVisitor); ClassTweakerReader.create(visitor).read(byte[], name)
            // feeds our AW into it -- exactly what loadClassTweakers() does for discovered mods.
            // The AW bytes must already be in the intermediary namespace: they are, because the
            // packed jar is the Loom-built jar (Loom remaps named -> intermediary at build).
            ClassLoader cl = loaderImpl.getClass().getClassLoader();
            if (cl == null) cl = Thread.currentThread().getContextClassLoader();
            if (cl == null) cl = ClassLoader.getSystemClassLoader();

            boolean merged = mergeClassTweaker(loaderImpl, awBytes, cl);
            if (merged) {
                System.out.println("[ANL] accessWidener 'decoy.accesswidener' read into Fabric's ClassTweaker");
            } else {
                System.err.println("[ANL] WARN: could not merge accessWidener — AW probe may fail");
            }
        } catch (Throwable t) {
            System.err.println("[ANL] ERROR in onLoadClassTweakers (AW registration): " + t);
            t.printStackTrace(System.err);
        }
    }

    // ---- internal helpers ----

    static Map<String, byte[]> indexJar(byte[] jarBytes) throws IOException {
        Map<String, byte[]> map = new ConcurrentHashMap<>();
        try (var zin = new ZipInputStream(new ByteArrayInputStream(jarBytes))) {
            for (ZipEntry e; (e = zin.getNextEntry()) != null; )
                if (!e.isDirectory()) map.put(e.getName(), zin.readAllBytes());
        }
        return map;
    }

    static URL buildAnlMemUrl(Map<String, byte[]> entries) throws IOException {
        URLStreamHandler handler = new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL u) throws IOException {
                String path = u.getPath().startsWith("/") ? u.getPath().substring(1) : u.getPath();
                byte[] b = entries.get(path);
                if (b == null) throw new FileNotFoundException("anlmem: " + path);
                return new URLConnection(u) {
                    @Override public void connect() {}
                    @Override public InputStream getInputStream() { return new ByteArrayInputStream(b); }
                    @Override public int getContentLength() { return b.length; }
                };
            }
        };
        return new URL("anlmem", "", -1, "/", handler);
    }

    private static boolean tryAddUrlFwd(Object knotClassLoader, URL url) {
        try {
            Method m = knotClassLoader.getClass().getMethod("addUrlFwd", URL.class);
            m.invoke(knotClassLoader, url);
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean tryAddUrl(Object obj, URL url, String fieldName) {
        try {
            Field f = findField(obj.getClass(), fieldName);
            if (f == null) return false;
            f.setAccessible(true);
            Object target = f.get(obj);
            if (target instanceof URLClassLoader ucl) { addUrlDirect(ucl, url); return true; }
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean scanAndAddUrl(Object obj, URL url) {
        // Walk the entire field hierarchy looking for a URLClassLoader field
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v instanceof URLClassLoader ucl) { addUrlDirect(ucl, url); return true; }
                } catch (Throwable ignored) {}
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private static void addUrlDirect(URLClassLoader ucl, URL url) throws Exception {
        Method addUrl = URLClassLoader.class.getDeclaredMethod("addURL", URL.class);
        addUrl.setAccessible(true);
        addUrl.invoke(ucl, url);
    }

    private static Field findField(Class<?> c, String name) {
        while (c != null) {
            try { return c.getDeclaredField(name); } catch (NoSuchFieldException ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static boolean mergeClassTweaker(Object loaderImpl, byte[] awBytes, ClassLoader cl) {
        try {
            // FabricLoaderImpl.getClassTweaker() -> ClassTweaker (is-a ClassTweakerVisitor)
            Object ct = loaderImpl.getClass().getMethod("getClassTweaker").invoke(loaderImpl);
            if (ct == null) {
                System.err.println("[ANL] classtweaker AW merge: getClassTweaker() returned null");
                return false;
            }
            Class<?> readerClass = Class.forName(
                "net.fabricmc.loader.impl.lib.classtweaker.api.ClassTweakerReader", true, cl);
            Class<?> visitorClass = Class.forName(
                "net.fabricmc.loader.impl.lib.classtweaker.api.visitor.ClassTweakerVisitor", true, cl);
            // ClassTweakerReader.create(ClassTweakerVisitor) -> reader; reader.read(byte[], String)
            Object reader = readerClass.getMethod("create", visitorClass).invoke(null, ct);
            readerClass.getMethod("read", byte[].class, String.class).invoke(reader, awBytes, "decoy");
            return true;
        } catch (Throwable t) {
            // Unwrap the reflective wrapper so the terminal shows the real cause
            // (e.g. a namespace mismatch from the classtweaker reader), not a bare
            // InvocationTargetException with no message.
            Throwable cause = t;
            while ((cause instanceof java.lang.reflect.InvocationTargetException
                    || cause instanceof java.lang.reflect.UndeclaredThrowableException
                    || cause instanceof java.util.concurrent.ExecutionException)
                   && cause.getCause() != null) {
                cause = cause.getCause();
            }
            System.err.println("[ANL] classtweaker AW merge failed: "
                + cause.getClass().getName()
                + (cause.getMessage() != null ? ": " + cause.getMessage() : ""));
            cause.printStackTrace();
            return false;
        }
    }
}
