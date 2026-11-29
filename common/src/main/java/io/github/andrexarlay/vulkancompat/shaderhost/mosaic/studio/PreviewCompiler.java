package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicCodegen;
import io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicGraph;
import io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicShaderCheck;
import io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicSlang;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How Studio turns a graph into SPIR-V for its preview, thumbnails and the mosaic command: Slang through slangc, the
 * same source the game gets (Vulkan). GLSL through shaderc is the legacy mode only (Settings > Compiler > Preview
 * shaders), and the fallback when no slangc is installed.
 */
final class PreviewCompiler {

    private PreviewCompiler() {}

    private static volatile Path slangc;
    private static volatile String slangcFor;

    /** slangc as the settings name it (or found next to Bedray / in the usual places); null when there is none. */
    static Path slangc() {
        String want = StudioUi.settings == null ? "" : String.valueOf(StudioUi.settings.slangcPath);
        if (slangcFor == null || !slangcFor.equals(want)) {
            slangc = MosaicSlang.locate(want);
            slangcFor = want;
        }
        return slangc;
    }

    /** True when graphs compile as Slang: the default; false in the GLSL legacy mode or without slangc. */
    static boolean slang() {
        boolean legacy = StudioUi.settings != null && StudioUi.settings.previewShaders == StudioSettings.PreviewShaders.GLSL_LEGACY;
        return !legacy && slangc() != null;
    }

    /** "Slang" or "GLSL (legacy)", for the status bar and the CLI. */
    static String language() {
        if (slang()) return "Slang";
        return StudioUi.settings != null && StudioUi.settings.previewShaders == StudioSettings.PreviewShaders.GLSL_LEGACY
            ? "GLSL (legacy)" : "GLSL (legacy: slangc not found)";
    }

    /** The graph's shader source in the language the preview compiles. */
    static MosaicCodegen.Generated generate(MosaicGraph g, MosaicCodegen.Options o) { return MosaicCodegen.generate(g, o, slang()); }

    /** Compiles generated code; Slang or GLSL by what the source is (a setting changed in between does not mix them). */
    static MosaicShaderCheck.Result compile(MosaicCodegen.Generated gen) {
        boolean isSlang = gen.source().contains("[[vk::binding");
        if (isSlang) {
            Path s = slangc();
            if (s != null) return cachedSlang(gen, s);
        }
        if (isSlang) return new MosaicShaderCheck.Result(false, 0, 0,
            List.of(new MosaicShaderCheck.Error(0, "slangc not found (Settings > Compiler)", null, null, 0)), "");
        return MosaicShaderCheck.compile(gen);
    }

    static MosaicShaderCheck.Result compile(MosaicGraph g, MosaicCodegen.Options o) { return compile(generate(g, o)); }

    /** SPIR-V on disk by the hash of the source and the compiler: the second start (and undo, reopening) skips slangc. */
    static Path cacheDir() { return StudioSettings.file().resolveSibling("studio").resolve("spirv-cache"); }

    static MosaicShaderCheck.Result cachedSlang(MosaicCodegen.Generated gen, Path slangc) {
        Path file = null;
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(gen.source().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            md.update(("|" + slangc + "|" + java.nio.file.Files.getLastModifiedTime(slangc).toMillis() + "|O3").getBytes(java.nio.charset.StandardCharsets.UTF_8));
            file = cacheDir().resolve(java.util.HexFormat.of().formatHex(md.digest()).substring(0, 40) + ".spv");
            if (java.nio.file.Files.isRegularFile(file)) {
                byte[] spv = java.nio.file.Files.readAllBytes(file);
                return new MosaicShaderCheck.Result(true, spv.length, 0, List.of(), "cached", spv);
            }
        } catch (Exception ignored) {
            file = null; // no cache: compile
        }
        MosaicShaderCheck.Result r = MosaicSlang.compile(gen, slangc);
        if (r.ok() && file != null && r.spirv() != null) try {
            java.nio.file.Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling(file.getFileName() + "." + ProcessHandle.current().pid() + ".tmp");
            java.nio.file.Files.write(tmp, r.spirv());
            java.nio.file.Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            trim();
        } catch (Exception ignored) {
            // a cache that cannot be written only costs time
        }
        return r;
    }

    private static long trimmedAt;

    /** Keeps the cache under 2000 files: the oldest go first (at most once a minute). */
    private static void trim() {
        if (System.currentTimeMillis() - trimmedAt < 60_000) return;
        trimmedAt = System.currentTimeMillis();
        try (var files = java.nio.file.Files.list(cacheDir())) {
            List<Path> all = files.filter(p -> p.toString().endsWith(".spv")).sorted(java.util.Comparator.comparingLong(p -> p.toFile().lastModified())).toList();
            for (int i = 0; i < all.size() - 2000; i++) java.nio.file.Files.deleteIfExists(all.get(i));
        } catch (Exception ignored) {
            // the next trim tries again
        }
    }

    /** Every pass of a multi-pass graph at once (slangc runs as separate processes, so they compile in parallel). */
    static List<MosaicShaderCheck.Result> compileAll(List<MosaicGraph> passes, MosaicCodegen.Options o) {
        return passes.parallelStream().map(p -> compile(p, o)).toList();
    }
}
