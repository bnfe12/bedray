package io.github.andrexarlay.vulkancompat.rtx.config;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuSampler;
import io.github.andrexarlay.vulkanbridge.platform.LogPaths;
import io.github.andrexarlay.vulkancompat.mixin.rtx.MixinSamplerCacheAccessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

/**
 * Keeps the texture sampler mip LOD bias in step with the active render scale.
 * <p>
 * Root cause fixed here: {@code SamplerCache.initialize()} creates every sampler once at startup (when no upscaler is active,
 * bias 0) and {@code MixinVulkanGpuSampler} only reads {@link TextureLodBias#getEffectiveLodBias()} at that moment, so the
 * negative bias never followed an upscaler / mode / scale change (DLSS Programming Guide 3.5: "the mip level should be
 * updated each time the render resolution changes", section 3.x dynamic resolution). When the effective bias changes by more
 * than {@link #EPS} this re-runs {@code initialize()} at the head of the frame (no render pass open). Old samplers stay
 * alive for holders that cached them and are closed with the renderer device.
 * Render thread only.
 */
public final class SamplerBiasSync {
    private static final Logger LOGGER = LoggerFactory.getLogger("Bedray/SamplerBiasSync");
    private static final float EPS = 0.02f;
    private static float applied = 0.0f;
    private static boolean appliedPointSharpness = false;
    private static final Set<GpuSampler> retired = Collections.newSetFromMap(new IdentityHashMap<>());

    private SamplerBiasSync() {}

    public static float appliedBias() {
        return applied;
    }

    public static void onFrameBegin() {
        if (RenderSystem.tryGetDevice() == null) {
            return;
        }
        float want = TextureLodBias.getEffectiveLodBias();
        boolean wantPoint = TextureLodBias.isPointSamplingSharpness();
        if (Math.abs(want - applied) <= EPS && wantPoint == appliedPointSharpness) {
            return;
        }
        try {
            var cache = RenderSystem.getSamplerCache();
            GpuSampler[] samplers = ((MixinSamplerCacheAccessor) cache).bedray$samplers();
            GpuSampler[] previous = samplers.clone();
            try {
                cache.initialize();
            } finally {
                for (int i = 0; i < samplers.length; i++) {
                    if (previous[i] != null && previous[i] != samplers[i]) retired.add(previous[i]);
                }
            }
            var mc = net.minecraft.client.Minecraft.getInstance();
            if (mc != null && mc.gameRenderer != null && mc.gameRenderer.gameRenderState() != null
                && mc.gameRenderer.gameRenderState().levelRenderState != null) {
                mc.gameRenderer.gameRenderState().levelRenderState.shouldResetChunkLayerSampler = true;
            }
            LOGGER.info("[VKB-AUTOTEST] lod_bias applied={} previous={} pointSharp={} scale={}",
                want, applied, wantPoint, TextureLodBias.getActiveRenderScale());
            applied = want;
            appliedPointSharpness = wantPoint;
        } catch (RuntimeException e) {
            // keep `applied` so the next frame retries; the failure is logged, not swallowed
            LOGGER.error("[VKB-AUTOTEST] lod_bias=FAILED want={} message={}", want, LogPaths.show(e));
        }
    }

    public static void onDeviceClose() {
        retired.removeIf(sampler -> {
            sampler.close();
            return true;
        });
        applied = 0f;
        appliedPointSharpness = false;
    }
}
