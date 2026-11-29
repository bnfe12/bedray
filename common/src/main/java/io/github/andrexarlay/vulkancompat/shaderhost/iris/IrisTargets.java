package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisConstDirectives;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniforms;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ProgramName;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Description + state of a pack's render targets (colortex/depthtex/shadowtex/shadowcolor): formats, ping-pong indices and
 * size. Pure layout/state; the GPU images are created by the forward executor from these descriptions. Unknown format maps
 * to -1 so the caller can report it by name instead of silently picking a wrong one.
 */
public final class IrisTargets {

    public record ColorDesc(int index, String format, int vkFormat) {}
    public record DepthDesc(int index, int vkFormat) {}

    private static final int D32 = 126; // VK_FORMAT_D32_SFLOAT

    private final List<ColorDesc> colors;
    private final List<DepthDesc> depths;
    private final List<DepthDesc> shadowDepths;
    private final List<ColorDesc> shadowColors;
    private final IrisRenderTargets.Resolution directives;
    private final IrisWorldUniforms.Constants worldConstants;
    private final int shadowMapResolution;
    private final int generatedNoiseResolution;
    private final int[] ping;
    private int width;
    private int height;

    private IrisTargets(List<ColorDesc> colors, List<DepthDesc> depths, List<DepthDesc> shadowDepths, List<ColorDesc> shadowColors,
                        IrisRenderTargets.Resolution directives, IrisWorldUniforms.Constants worldConstants, int shadowMapResolution,
                        int generatedNoiseResolution) {
        this.colors = List.copyOf(colors);
        this.depths = List.copyOf(depths);
        this.shadowDepths = List.copyOf(shadowDepths);
        this.shadowColors = List.copyOf(shadowColors);
        this.directives = directives;
        this.worldConstants = worldConstants;
        this.shadowMapResolution = shadowMapResolution;
        this.generatedNoiseResolution = generatedNoiseResolution;
        this.ping = new int[colors.size()];
    }

    public static IrisTargets create(IrisPackSettings settings) {
        return create(settings, List.of());
    }

    public static IrisTargets create(IrisPackSettings settings, List<IrisPassGraph.FullPass> passes) {
        int count = 8;
        for (int i = 0; i < 16; i++) {
            if (!"RGBA8".equals(settings.colortexFormat(i)) || settings.customTexture("colortex" + i) != null) {
                count = Math.max(count, i + 1);
            }
        }
        List<IrisRenderTargets.ProgramDirectives> programs = new ArrayList<>();
        for (var pass : passes) {
            if (pass.family() != ProgramName.Family.SHADOW && pass.family() != ProgramName.Family.FINAL) {
                for (int target : pass.drawBuffers()) count = Math.max(count, target + 1);
            }
            for (int binding : pass.allSamplerBindings()) {
                if (binding >= 2 && binding <= 16) count = Math.max(count, binding);
            }
            var constants = new ArrayList<>(IrisConstDirectives.parse(pass.vertexSource()));
            constants.addAll(IrisConstDirectives.parse(pass.fragmentSource()));
            programs.add(new IrisRenderTargets.ProgramDirectives(pass.name(), constants, false, null));
        }
        var directives = IrisRenderTargets.resolve(programs);
        List<ColorDesc> colors = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            var directive = directives.target(i);
            String fmt = directive.explicitFormat() ? directive.format().glName() : settings.colortexFormat(i);
            colors.add(new ColorDesc(i, fmt, vkFormat(fmt)));
        }
        List<DepthDesc> depths = List.of(new DepthDesc(0, D32), new DepthDesc(1, D32), new DepthDesc(2, D32));
        List<DepthDesc> shadowDepths = List.of(new DepthDesc(0, D32), new DepthDesc(1, D32));
        List<ColorDesc> shadowColors = List.of(new ColorDesc(0, "RGBA8", vkFormat("RGBA8")), new ColorDesc(1, "RGBA8", vkFormat("RGBA8")));
        boolean needsNoise = settings.customTexturePixels("noise") == null
            && passes.stream().anyMatch(pass -> pass.allSamplerBindings().contains(IrisUniforms.GB_NOISE_BINDING));
        int noiseResolution = needsNoise ? resolveResolution(programs, "noiseTextureResolution", 256) : 0;
        return new IrisTargets(colors, depths, shadowDepths, shadowColors, directives,
            IrisWorldUniforms.Constants.resolve(programs), resolveShadowMapResolution(programs), noiseResolution);
    }

    static int resolveShadowMapResolution(List<IrisRenderTargets.ProgramDirectives> programs) {
        return resolveResolution(programs, "shadowMapResolution", 1024);
    }

    private static int resolveResolution(List<IrisRenderTargets.ProgramDirectives> programs, String name, int defaultResolution) {
        Integer resolution = null;
        for (var program : programs) {
            for (var directive : program.directives()) {
                if (!directive.name().equals(name)) continue;
                Float value = IrisConstDirectives.number(directive.value());
                if (directive.type() != IrisConstDirectives.Type.INT || value == null
                        || value <= 0 || value >= (double) Integer.MAX_VALUE || value != value.intValue()) {
                    throw new IllegalArgumentException(program.program() + ": " + name + " needs a positive integer");
                }
                int size = value.intValue();
                if (resolution != null && resolution != size) {
                    throw new IllegalArgumentException(program.program() + ": " + name + " " + size
                        + " conflicts with " + resolution);
                }
                resolution = size;
            }
        }
        return resolution == null ? defaultResolution : resolution;
    }

    public int shadowMapResolution() {
        return shadowMapResolution;
    }

    public int generatedNoiseResolution() {
        return generatedNoiseResolution;
    }

    public static int vkFormat(String format) {
        var mapped = IrisRenderTargets.format(format);
        return mapped == null ? -1 : mapped.vkFormat();
    }

    public List<ColorDesc> colors() {
        return colors;
    }

    public List<DepthDesc> depths() {
        return depths;
    }

    public List<DepthDesc> shadowDepths() {
        return shadowDepths;
    }

    public List<ColorDesc> shadowColors() {
        return shadowColors;
    }

    public int colorCount() {
        return colors.size();
    }

    public IrisRenderTargets.Target directives(int target) {
        return directives.target(target);
    }

    public Set<Integer> mipmapped(String pass) {
        return directives.mipmapped(pass);
    }

    public boolean needsMips(int target) {
        return directives.mipmapped().values().stream().anyMatch(set -> set.contains(target));
    }

    IrisWorldUniforms.Constants worldConstants() {
        return worldConstants;
    }

    public void setSize(int w, int h) {
        this.width = w;
        this.height = h;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public boolean needsRecreate(int w, int h) {
        return w != width || h != height;
    }

    public int readIndex(int i) {
        return ping[i];
    }

    public int writeIndex(int i) {
        return 1 - ping[i];
    }

    public void swap(int i) {
        ping[i] = 1 - ping[i];
    }
}
