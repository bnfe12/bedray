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
            if (s != null) return MosaicSlang.compile(gen, s);
        }
        if (isSlang) return new MosaicShaderCheck.Result(false, 0, 0,
            List.of(new MosaicShaderCheck.Error(0, "slangc not found (Settings > Compiler)", null, null, 0)), "");
        return MosaicShaderCheck.compile(gen);
    }

    static MosaicShaderCheck.Result compile(MosaicGraph g, MosaicCodegen.Options o) { return compile(generate(g, o)); }

    /** Every pass of a multi-pass graph at once (slangc runs as separate processes, so they compile in parallel). */
    static List<MosaicShaderCheck.Result> compileAll(List<MosaicGraph> passes, MosaicCodegen.Options o) {
        return passes.parallelStream().map(p -> compile(p, o)).toList();
    }
}
