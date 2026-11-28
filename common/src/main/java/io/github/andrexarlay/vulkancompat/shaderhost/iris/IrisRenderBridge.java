package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.andrexarlay.vulkanbridge.platform.LogPaths;
import io.github.andrexarlay.vulkancompat.rtx.WorldTargetManager;
import io.github.andrexarlay.vulkancompat.rtx.framegen.FrameGenRuntime;
import io.github.andrexarlay.vulkancompat.rtx.framegen.FrameGenSettings;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.TemporalUpscaler;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.VkBarriers;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostKind;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostSelector;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHosts;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniforms;
import io.github.andrexarlay.vulkancompat.rtx.frame.WorldFrame;
import io.github.andrexarlay.vulkancompat.rtx.frame.WorldFrames;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.CameraJitterManager;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.FrameContext;
import io.github.andrexarlay.vulkancompat.rtx.frame.WorldFrameCapture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Set;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkQueueFamilyProperties;

import io.github.andrexarlay.vulkancompat.rt.entity.EntityGeometryFrame;
import io.github.andrexarlay.vulkancompat.rt.world.RtEntityGeometryManager;
import io.github.andrexarlay.vulkancompat.rt.world.RtMemory;
import io.github.andrexarlay.vulkancompat.rtx.raytracing.VulkanCapabilityChecker;
import io.github.andrexarlay.vulkancompat.shaderhost.IrisShaderHost;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostState;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Vector3f;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Game render bridge connecting Minecraft's frame loop to the Iris executors.
 * <p>
 * When the host has a full raster-core graph ({@link IrisShaderHost#activeFullGraph()}) the bridge drives
 * {@link IrisForwardExecutor} (shadow -> gbuffers -> deferred/composite/final) from capture-fed geometry; otherwise it
 * drives the composite-only {@link IrisPostExecutor} over the engine color image. It manages the singleton lifecycle of
 * whichever executor is active (initialization on first call with an active {@link VkDevice}, destruction and recreation
 * on shaderpack change, and {@link #teardown()}), the Iris uniform timing counters, and the per-frame {@link
 * IrisForwardExecutor.FrameInputs} (meshes, matrices, sky uniforms, engine views).
 */
public final class IrisRenderBridge {

    private static final Logger LOGGER = LoggerFactory.getLogger("Bedray/IrisRenderBridge");

    private static IrisPostExecutor executor;
    private static String activePackName;

    private static IrisForwardExecutor forwardExecutor;
    private static VulkanDevice forwardOwner;
    private static String forwardPackName;
    private static IrisPassGraph.FullResult forwardGraph;
    private record ForwardCamera(WorldFrame.Stamp stamp, WorldFrame.Camera camera, int width, int height) {}
    private static ForwardCamera forwardCamera;
    private record ForwardDepth(WorldFrame.Stamp stamp, long colorImage, FrameContext.ImageRef image) {}
    private static ForwardDepth forwardDepth;
    private static final IrisFrameGeometry frameGeometry = new IrisFrameGeometry();
    private static boolean lightmapFallbackLogged;

    // Frame timing tracking
    private static long lastFrameNano = 0L;
    private static float currentFrameTimeCounter = 0.0f;
    private static int currentFrameCounter = 0;
    private static float currentFrameTime = 0.01666667f;

    private IrisRenderBridge() {}

    /**
     * Shuts down and releases the active executor instances (post and forward).
     */
    public static synchronized void teardown() {
        teardownForward();
        if (owner != null) { retire(); return; }
        if (executor != null) {
            executor.close();
            executor = null;
        }
        activePackName = null;
    }

    private static void teardownForward() {
        frameGeometry.clear();
        forwardCamera = null;
        forwardDepth = null;
        if (forwardExecutor != null) {
            try {
                if (forwardOwner != null) forwardOwner.createCommandEncoder().submit();
                forwardExecutor.close();
            } catch (Throwable t) {
                LOGGER.warn("[IrisRenderBridge] Error closing IrisForwardExecutor during teardown\n{}", LogPaths.stack(t));
            }
            forwardExecutor = null;
        }
        forwardOwner = null;
        forwardPackName = null;
        forwardGraph = null;
    }

    /**
     * Checks whether an executor instance (post or forward) is currently initialized.
     */
    public static synchronized boolean isInitialized() {
        return executor != null || forwardExecutor != null;
    }

    /**
     * Returns the name of the currently active shaderpack managed by the executor, or null if none.
     */
    public static synchronized String activePackName() {
        return activePackName;
    }

    /**
     * Returns the active {@link IrisPostExecutor} singleton instance, or null if not yet initialized.
     */
    public static synchronized IrisPostExecutor getExecutor() {
        return executor;
    }

    /**
     * Testing hook to inject a mock or test {@link IrisPostExecutor} with a specific pack name.
     */
    public static synchronized void setExecutorForTesting(IrisPostExecutor testExec, String packName) {
        if (executor != null && executor != testExec) {
            try {
                executor.close();
            } catch (Throwable ignored) {}
        }
        executor = testExec;
        activePackName = packName;
    }

    /**
     * Testing hook to inject a mock or test {@link IrisPostExecutor}.
     */
    public static synchronized void setExecutorForTesting(IrisPostExecutor testExec) {
        setExecutorForTesting(testExec, testExec != null ? "test-pack" : null);
    }

    /**
     * Testing hook to inject a test {@link IrisForwardExecutor} with a specific pack name (no Vulkan device in L2).
     */
    public static synchronized void setForwardExecutorForTesting(IrisForwardExecutor testExec, String packName) {
        if (forwardExecutor != null && forwardExecutor != testExec) {
            try {
                forwardExecutor.close();
            } catch (Throwable ignored) {}
        }
        forwardExecutor = testExec;
        forwardPackName = packName;
        forwardGraph = null;
    }

    /**
     * Gets or creates the {@link IrisPostExecutor} singleton.
     * Recreates the executor if the shaderpack has changed.
     */
    public static synchronized IrisPostExecutor getOrCreateExecutor(VkCommandBuffer cmd, IrisPassGraph graph) {
        String packName = (graph != null) ? graph.packName() : null;

        // If shaderpack changed, recreate executor
        if (executor != null && activePackName != null && packName != null && !activePackName.equals(packName)) {
            LOGGER.info("[IrisRenderBridge] Shaderpack changed from '{}' to '{}', recreating IrisPostExecutor",
                activePackName, packName);
            teardown();
        }

        if (executor == null) {
            VkDevice device = null;
            var vd = VulkanCapabilityChecker.getVulkanDevice();
            if (vd != null) {
                device = vd.vkDevice();
            } else if (cmd != null) {
                try {
                    device = cmd.getDevice();
                } catch (Throwable ignored) {}
            }

            if (device != null) {
                RtMemory memory = new RtMemory(device);
                executor = new IrisPostExecutor(device, memory);
                LOGGER.info("[IrisRenderBridge] Initialized IrisPostExecutor on VkDevice for pack '{}'", packName);
            } else {
                LOGGER.warn("[IrisRenderBridge] Vulkan device unavailable; retaining the native image");
                return null;
            }
            activePackName = packName;
        }

        return executor;
    }

    private static VkDevice resolveDevice(VkCommandBuffer cmd) {
        var vd = VulkanCapabilityChecker.getVulkanDevice();
        if (vd != null) {
            return vd.vkDevice();
        }
        if (cmd != null) {
            try {
                return cmd.getDevice();
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /**
     * Renders the active pack's passes into the engine color image. Uses the full raster-core forward executor when the
     * host built one, else the composite-only post executor.
     *
     * @param cmd              active command buffer
     * @param host             active {@link IrisShaderHost}
     * @param engineColorImage handle of the engine color image (source to copy from)
     * @param engineColorView  view of the engine color image (final render target)
     * @param depthView        view of the engine depth image (depthtex0 sampler)
     * @param width            render width
     * @param height           render height
     * @param camera           camera render state
     * @param levelState       level render state (sky angles, rain); may be null on the post-only path
     * @param frameTimeCounter time in seconds (wraps at 3600)
     * @param frameCounter     monotonic frame count (wraps at 720720)
     * @param near             camera near plane
     * @param far              camera far plane
     * @param frameTime        delta time of the last frame in seconds
     * @return {@code true} if rendering commands were recorded; {@code false} if any guard condition failed
     */
    public static boolean render(
        VkCommandBuffer cmd,
        IrisShaderHost host,
        long engineColorImage,
        long engineColorView,
        long depthView,
        int width,
        int height,
        CameraRenderState camera,
        LevelRenderState levelState,
        float frameTimeCounter,
        int frameCounter,
        float near,
        float far,
        float frameTime
    ) {
        return renderWithOutcome(cmd, host, engineColorImage, engineColorView, depthView, width, height,
            camera, levelState, frameTimeCounter, frameCounter, near, far, frameTime) == RenderOutcome.RECORDED;
    }

    /**
     * Tri-state result of a render attempt. {@link #SKIPPED} means the forward path had no gbuffers geometry this frame
     * (capture warmup): the engine image is left untouched and the host must NOT be disabled for the session — retry next
     * frame. {@link #FAILED} is a real guard/executor failure (honest native fallback). {@link #RECORDED} means GPU work
     * was recorded into the command buffer.
     */
    public enum RenderOutcome { RECORDED, SKIPPED, FAILED }

    /**
     * Same contract as {@link #render} but distinguishes a graceful no-geometry skip from a real failure, so the frame
     * hook does not disable the iris host on a capture-warmup frame.
     */
    public static RenderOutcome renderWithOutcome(
        VkCommandBuffer cmd,
        IrisShaderHost host,
        long engineColorImage,
        long engineColorView,
        long depthView,
        int width,
        int height,
        CameraRenderState camera,
        LevelRenderState levelState,
        float frameTimeCounter,
        int frameCounter,
        float near,
        float far,
        float frameTime
    ) {
        return renderWithOutcome(cmd, host, engineColorImage, engineColorView, depthView, width, height,
            camera, levelState, frameTimeCounter, frameCounter, near, far, frameTime, VK10.VK_FORMAT_R8G8B8A8_UNORM);
    }

    static RenderOutcome renderWithOutcome(
        VkCommandBuffer cmd,
        IrisShaderHost host,
        long engineColorImage,
        long engineColorView,
        long depthView,
        int width,
        int height,
        CameraRenderState camera,
        LevelRenderState levelState,
        float frameTimeCounter,
        int frameCounter,
        float near,
        float far,
        float frameTime,
        int engineColorFormat
    ) {
        if (cmd == null) {
            return RenderOutcome.FAILED;
        }
        if (host == null) {
            return RenderOutcome.FAILED;
        }
        if (host.state() != ShaderHostState.READY) {
            return RenderOutcome.FAILED;
        }
        if (engineColorImage == 0L || engineColorView == 0L || depthView == 0L) {
            return RenderOutcome.FAILED;
        }
        if (width <= 0 || height <= 0) {
            return RenderOutcome.FAILED;
        }

        IrisPassGraph.FullResult full = host.activeFullGraph();
        if (full != null && !full.passes().isEmpty()) {
            return renderForward(cmd, host, full, engineColorImage, engineColorView, depthView, width, height,
                camera, levelState, frameTimeCounter, frameCounter, near, far, frameTime, engineColorFormat);
        }

        IrisPassGraph graph = host.activeGraph();
        if (graph == null || graph.passes().isEmpty()) {
            return RenderOutcome.FAILED;
        }
        // Legacy raw-handle callers have no provenance/conversion or frame history contract.
        if (graph.passes().stream().anyMatch(pass -> !pass.allFrameUsed().isEmpty()
            || pass.allSamplerBindings().contains(IrisUniforms.BINDING_DEPTHTEX0))) return RenderOutcome.FAILED;

        IrisPostExecutor exec = getOrCreateExecutor(cmd, graph);
        if (exec == null) {
            return RenderOutcome.FAILED;
        }

        try {
            exec.record(
                cmd,
                graph,
                engineColorImage,
                engineColorView,
                depthView,
                width,
                height,
                frameTimeCounter,
                frameCounter,
                near,
                far,
                frameTime
            );
            return RenderOutcome.RECORDED;
        } catch (Throwable t) {
            LOGGER.error("[IrisRenderBridge] Exception during IrisPostExecutor.record\n{}", LogPaths.stack(t));
            return RenderOutcome.FAILED;
        }
    }

    private static RenderOutcome renderForward(
        VkCommandBuffer cmd, IrisShaderHost host, IrisPassGraph.FullResult full,
        long engineColorImage, long engineColorView, long depthView, int width, int height,
        CameraRenderState camera, LevelRenderState levelState, float frameTimeCounter, int frameCounter,
        float near, float far, float frameTime, int engineColorFormat
    ) {
        try {
            if (camera == null || camera.pos == null) return RenderOutcome.SKIPPED;
            var projection = WorldTargetManager.currentLevelProjection();
            if (projection == null || !projection.isFinite()) projection = camera.projectionMatrix;
            if (projection == null || !projection.isFinite()) return RenderOutcome.SKIPPED;
            WorldFrame.Camera rasterCamera;
            try {
                rasterCamera = WorldFrameCapture.camera(camera, projection);
            } catch (IllegalArgumentException e) {
                runtimeStatus = LogPaths.show("Waiting for raster camera: " + e.getMessage());
                return RenderOutcome.SKIPPED;
            }
            EntityGeometryFrame entityFrame = RtEntityGeometryManager.getInstance().getCurrentFrame();
            Map<String, IrisGeometrySource.Mesh> meshes =
                frameGeometry.build(camera.pos.x, camera.pos.y, camera.pos.z, entityFrame, host.activeSettings().itemIds());
            if (!IrisForwardExecutor.frameIsCoherent(full.passes(), meshes.keySet())) {
                return RenderOutcome.SKIPPED;
            }
            var terrain = meshes.get("terrain");
            if (terrain != null) {
                var visibleRanges = frameGeometry.visibleTerrainRanges(IrisSodiumTerrain.visibleSections());
                if (!visibleRanges.isEmpty()) meshes.put("terrain", terrain.withVisibleRanges(visibleRanges));
            }
            if (levelState != null && host.activeSettings().rendersSky()) {
                var sky = IrisGeometrySource.buildBasicSky(levelState.skyRenderState);
                if (sky != null) meshes.put("sky", sky);
            }
            IrisForwardExecutor exec = getOrCreateForwardExecutor(cmd, host, full, engineColorFormat);
            if (exec == null) {
                return RenderOutcome.FAILED;
            }
            var celestial = IrisCelestialCapture.build(host.activeSettings(), exec.sunPathRotation());
            if (celestial != null) meshes.put("gbuffers_skytextured", celestial.mesh());
            var stars = IrisCelestialCapture.buildStars(host.activeSettings(), exec.sunPathRotation());
            if (stars != null) meshes.put("skyStars", stars);
            IrisWorldUniforms.Sample sample = IrisWorldCapture.capture(camera).sample();
            if (sample == null) return RenderOutcome.SKIPPED;
            WorldFrame.Stamp stamp = WorldFrames.stampOrNull();
            var history = forwardCamera;
            WorldFrame.Camera previousCamera = history != null && history.width() == width && history.height() == height
                && WorldFrames.continuousCamera(history.stamp(), history.camera(), stamp, rasterCamera)
                ? history.camera() : rasterCamera;
            boolean temporal = WorldTargetManager.needsShaderPackDepth();
            IrisForwardExecutor.FrameInputs in = buildForwardInputs(exec, sample, meshes, engineColorImage, engineColorView,
                depthView, celestial == null ? 0L : celestial.atlasView(), width, height, rasterCamera, previousCamera,
                temporal, frameTimeCounter, frameCounter, frameTime);
            if (!exec.record(cmd, in)) return RenderOutcome.FAILED;
            if (temporal && stamp != null) {
                FrameContext.ImageRef depth = exec.recordReverseDepth(cmd, rasterCamera);
                forwardDepth = new ForwardDepth(stamp, engineColorImage, depth);
            }
            forwardCamera = new ForwardCamera(stamp, rasterCamera, width, height);
            return RenderOutcome.RECORDED;
        } catch (Throwable t) {
            LOGGER.error("[IrisRenderBridge] Exception during IrisForwardExecutor.record\n{}", LogPaths.stack(t));
            return RenderOutcome.FAILED;
        }
    }

    /** Opt-in while the raster host and temporal provider are validated together. */
    public static boolean canSupplyDlssDepth() {
        if (!Boolean.getBoolean("bedray.iris.dlss")) return false;
        IrisShaderHost host = ShaderHosts.iris();
        IrisPackSettings settings = host == null ? null : host.activeSettings();
        // The provider supplies jitter and accumulation. The pack must expose its own TAA switch and have it off.
        return settings != null && packTaaDisabled(settings.options());
    }

    static boolean packTaaDisabled(Map<String, String> options) {
        String toggle = options.get("TAA");
        String mode = options.get("TAA_DEFINE");
        return (toggle != null || mode != null)
            && (toggle == null || "false".equalsIgnoreCase(toggle))
            && (mode == null || "0".equals(mode));
    }

    public static FrameContext.ImageRef reverseDepthForColor(long colorImage) {
        ForwardDepth guide = forwardDepth;
        return recordedTemporalColor(colorImage) ? guide.image() : null;
    }

    public static boolean recordedTemporalColor(long colorImage) {
        ForwardDepth guide = forwardDepth;
        return guide != null && guide.colorImage() == colorImage && WorldFrames.isCurrent(guide.stamp());
    }

    private static synchronized IrisForwardExecutor getOrCreateForwardExecutor(
        VkCommandBuffer cmd, IrisShaderHost host, IrisPassGraph.FullResult full, int engineColorFormat
    ) {
        String packName = host.lastReport() != null ? host.lastReport().name() : null;
        if (forwardExecutor != null && forwardPackName != null && packName != null && !forwardPackName.equals(packName)) {
            LOGGER.info("[IrisRenderBridge] Shaderpack changed from '{}' to '{}', recreating IrisForwardExecutor",
                forwardPackName, packName);
            teardownForward();
        }
        if (forwardOwner != null && forwardExecutor.engineColorFormat() != engineColorFormat) teardownForward();
        if (forwardExecutor == null) {
            VulkanDevice ownerDevice = VulkanCapabilityChecker.getVulkanDevice();
            IrisPackSettings settings = host.activeSettings();
            if (ownerDevice != null && settings != null && cmd.getDevice().address() == ownerDevice.vkDevice().address()) {
                VkDevice device = ownerDevice.vkDevice();
                var encoder = ownerDevice.createCommandEncoder();
                forwardExecutor = new IrisForwardExecutor(device, new RtMemory(device), settings, engineColorFormat,
                    action -> encoder.queueForDestroy(action::run));
                forwardOwner = ownerDevice;
                LOGGER.info("[IrisRenderBridge] Initialized IrisForwardExecutor on VkDevice for pack '{}'", packName);
            } else {
                forwardExecutor = IrisForwardExecutor.createForTesting();
                LOGGER.info("[IrisRenderBridge] Initialized test/fallback IrisForwardExecutor for pack '{}'", packName);
            }
            forwardPackName = packName;
            forwardGraph = null;
        }
        if (forwardGraph != full) {
            if (forwardGraph != null && forwardOwner != null) forwardOwner.createCommandEncoder().submit();
            forwardExecutor.setGraph(full);
            forwardGraph = full;
            forwardCamera = null;
        }
        return forwardExecutor;
    }

    private static IrisForwardExecutor.FrameInputs buildForwardInputs(
        IrisForwardExecutor executor, IrisWorldUniforms.Sample sample, Map<String, IrisGeometrySource.Mesh> meshes,
        long engineColorImage, long engineColorView, long depthView, long celestialView, int width, int height,
        WorldFrame.Camera irisCamera, WorldFrame.Camera previousCamera, boolean temporal,
        float frameTimeCounter, int frameCounter, float frameTime
    ) {
        var view = irisCamera.modelView();
        float[] modelView = view.get(new float[16]);
        var glProjection = irisCamera.projection();
        if (temporal) glProjection = CameraJitterManager.applyJitter(glProjection);
        float[] projection = glProjection.get(new float[16]);
        Map<String, float[]> uniforms = executor.worldValues(sample, view, frameTime);
        float[] light = uniforms.get("shadowLightPosition");
        Vector3f lightWorld = irisCamera.inverseModelView().transformPosition(new Vector3f(light[0], light[1], light[2]));
        IrisShadowMatrices.Result shadow = IrisShadowMatrices.build(
            new float[] {lightWorld.x(), lightWorld.y(), lightWorld.z()}, irisCamera.far());
        float camX = (float) irisCamera.x();
        float camY = (float) irisCamera.y();
        float camZ = (float) irisCamera.z();
        uniforms.put("cameraPosition", new float[] {camX, camY, camZ});
        uniforms.put("previousCameraPosition", new float[] {(float) previousCamera.x(), (float) previousCamera.y(), (float) previousCamera.z()});
        uniforms.put("previousModelViewMatrix", previousCamera.modelView().get(new float[16]));
        uniforms.put("previousProjectionMatrix", previousCamera.projection().get(new float[16]));

        Minecraft mc = Minecraft.getInstance();
        float partialTick = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        var entity = mc.getCameraEntity();
        if (entity != null) {
            var eye = entity.getEyePosition(partialTick);
            uniforms.put("eyePosition", new float[] {(float) eye.x, (float) eye.y, (float) eye.z});
            uniforms.put("relativeEyePosition", new float[] {
                (float) (irisCamera.x() - eye.x), (float) (irisCamera.y() - eye.y), (float) (irisCamera.z() - eye.z)
            });
        } else {
            uniforms.put("eyePosition", new float[] {camX, camY, camZ});
        }
        float cloudHeight = mc.gameRenderer.mainCamera().attributeProbe().getValue(
            net.minecraft.world.attribute.EnvironmentAttributes.CLOUD_HEIGHT, partialTick);
        uniforms.put("cloudHeight", new float[] {cloudHeight});
        uniforms.put("isElytraFlying", new float[] {mc.player != null && mc.player.isFallFlying() ? 1f : 0f});
        AbstractTexture atlas = mc.getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS);
        var atlasTextureView = atlas == null ? null : atlas.getTextureView();
        long atlasView = WorldTargetManager.extractVkImageView(atlasTextureView);
        if (atlasTextureView != null) {
            uniforms.put("atlasSize", new float[] {atlasTextureView.getWidth(0), atlasTextureView.getHeight(0)});
        }
        long lightmapView = WorldTargetManager.extractVkImageView(mc.gameRenderer.levelLightmap());
        if (lightmapView == 0L && !lightmapFallbackLogged) {
            LOGGER.info("[IrisRenderBridge] lightmap view unavailable; binding white fallback (pack lightmap sampling disabled)");
            lightmapFallbackLogged = true;
        }

        return new IrisForwardExecutor.FrameInputs(
            meshes, modelView, projection, shadow.modelView(), shadow.projection(), uniforms,
            engineColorImage, engineColorView, depthView, atlasView, lightmapView, celestialView, width, height,
            frameTimeCounter, frameCounter, irisCamera.near(), irisCamera.far(), frameTime
        );
    }

    private static VulkanDevice owner;
    private static IrisPassGraph ownedGraph;
    private static IrisDepthConverter depthConverter;
    private static int ownedWidth, ownedHeight, ownedFormat;
    private static long ownedColorImage, ownedColorView, ownedDepthImage, ownedDepthView;
    private static WorldFrame.DepthEncoding ownedDepthEncoding;
    /** Target whose views the owned graph borrows; null means unknown, so any target closing retires. */
    private static RenderTarget ownedTarget;
    private static Object worldIdentity;
    private static ShaderHostSelector.Selection frameSelection;
    private static boolean failed, cleanupBroken;
    private static String runtimeStatus = "No fullscreen Iris post graph selected";

    public static String runtimeStatus() { return runtimeStatus; }

    /** Host frame boundary. A world transition retires resources even if no empty frame was rendered. */
    public static void onFrameBegin(Object world) {
        io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostDebug.ensureRegistered();
        io.github.andrexarlay.vulkancompat.shaderhost.rtpipeline.RtPipelineRuntime.onFrame();
        var selection = ShaderHosts.selection();
        if (!failed && selection != null && selection.requested() == ShaderHostKind.IRIS
            && selection.active() != ShaderHostKind.IRIS)
            runtimeStatus = selection.requestedStatus().detail();
        boolean worldChanged = worldIdentity != world;
        boolean irisActive = selection != null && selection.active() == ShaderHostKind.IRIS;
        IrisShaderHost irisHost = irisActive ? ShaderHosts.iris() : null;
        if (worldChanged || world == null || irisHost == null || irisHost.activeGraph() == null) {
            retire();
        }
        if (worldChanged || frameSelection != selection) {
            worldIdentity = world;
            frameSelection = selection;
            // A dimension change always arrives as a new client level, so the resources above are already retired;
            // here the host switches to the program folder Iris uses for that dimension (world0, world-1, ...).
            if (irisHost != null && world instanceof net.minecraft.world.level.Level level) {
                irisHost.selectDimension(level.dimension().identifier().toString());
            }
        }
    }

    public static void onDeviceClose(VulkanDevice device) {
        if (forwardOwner == device) teardownForward();
        if (owner == device) retire();
        io.github.andrexarlay.vulkancompat.shaderhost.rtpipeline.RtPipelineRuntime.onDeviceClose(device);
        WorldFrames.invalidateDevice(device);
    }

    /**
     * Retire borrowed target descriptors before vanilla closes target views, not at the next frame.
     * Pooled and auxiliary targets close during normal play; they are not borrowed and must not retire the graph.
     */
    public static boolean onTargetClosing(RenderTarget target) {
        if (ownedTarget != null && ownedTarget != target) return true;
        var device = owner;
        boolean retired = retire();
        if (device != null) WorldFrames.invalidateDevice(device);
        return retired;
    }

    /** Compatibility wrapper. New producers must report their actual completed image, not their selected mode. */
    public static boolean renderFrame(RenderTarget target, CameraRenderState camera,
                                      boolean rasterDepthMatchesColor) {
        var renderer = io.github.andrexarlay.vulkancompat.rt.world.RtFrameRenderer.displayedThisFrame(target)
            ? WorldFrame.Renderer.HARDWARE_RT : rasterDepthMatchesColor ? WorldFrame.Renderer.RASTER : WorldFrame.Renderer.SYNTHETIC;
        return renderFrame(target, camera, renderer);
    }

    public static boolean renderFrame(RenderTarget target, CameraRenderState camera, WorldFrame.Renderer renderer) {
        if (failed || cleanupBroken || !Boolean.getBoolean("bedray.iris.post") || ShaderHosts.active() != ShaderHostKind.IRIS) return false;
        IrisShaderHost host = ShaderHosts.iris();
        IrisPassGraph graph = host == null ? null : host.activeGraph();
        if (graph == null) return false;
        var device = VulkanCapabilityChecker.getVulkanDevice();
        if (device == null) return false;
        try {
            // World state is read once per frame from the live game, only when some program reads a world uniform.
            pendingWorld = !graph.worldUsed().isEmpty() ? IrisWorldCapture.capture(camera) : null;
            return renderFrame(WorldFrameCapture.capture(device, target, camera, renderer), target);
        }
        catch (IllegalArgumentException | IllegalStateException error) {
            runtimeStatus = LogPaths.show("World frame unavailable: " + error.getMessage()); return false;
        }
        finally {
            pendingWorld = null;
        }
    }

    /** World state of the frame being rendered by {@link #renderFrame(RenderTarget, CameraRenderState, WorldFrame.Renderer)}. */
    private static IrisWorldCapture.Result pendingWorld;
    /** Wetness/eye-brightness smoothing; restarts whenever the post resources are retired. */
    private static IrisWorldUniforms.Smoothing smoothing;
    private static IrisWorldUniforms.Constants smoothingConstants;

    /** Fullscreen seam for current-frame borrowed color/guides on the existing host device and queue. */
    public static boolean renderFrame(WorldFrame frame) {
        return renderFrame(frame, null);
    }

    /** The optional target identity belongs to resources that are actually prepared, including failed recordings. */
    private static boolean renderFrame(WorldFrame frame, RenderTarget target) {
        if (failed || cleanupBroken || ShaderHosts.active() != ShaderHostKind.IRIS) return false;
        IrisShaderHost host = ShaderHosts.iris();
        IrisPassGraph graph = host == null ? null : host.activeGraph();
        if (graph == null || frame == null) return false;
        var device = VulkanCapabilityChecker.getVulkanDevice();
        if (device == null || frame.deviceIdentity() != device || !WorldFrames.isCurrent(frame.stamp())) {
            runtimeStatus = "Iris rejected stale frame or foreign device"; return false;
        }
        if (frame.color().origin() != WorldFrame.Origin.BOTTOM_LEFT) {
            runtimeStatus = "Iris needs native GL-oriented color and guides"; return false;
        }
        try { WorldFrames.publish(frame); }
        catch (IllegalArgumentException | IllegalStateException error) { runtimeStatus = LogPaths.show("Iris frame publication: " + error.getMessage()); return false; }
        var camera = frame.camera();
        var previousCamera = WorldFrames.previousCamera(frame);
        boolean readsDepth = graph.passes().stream().anyMatch(pass -> pass.allSamplerBindings().contains(
            IrisUniforms.BINDING_DEPTHTEX0));
        Set<String> worldUsed = graph.worldUsed();
        boolean readsCamera = readsDepth || graph.passes().stream().anyMatch(pass -> !pass.allFrameUsed().isEmpty()
            || pass.allPushUsed().contains("near") || pass.allPushUsed().contains("far"))
            || worldUsed.stream().anyMatch(IrisWorldUniforms.CAMERA_DEPENDENT::contains);
        IrisWorldCapture.Result world = pendingWorld;
        if (!worldUsed.isEmpty()) {
            if (world == null) { runtimeStatus = "Iris is waiting for this frame's world state"; return false; }
            Set<String> missing = new java.util.TreeSet<>(world.unavailable());
            missing.retainAll(worldUsed);
            if (!missing.isEmpty() || world.sample() == null) {
                runtimeStatus = "World uniforms unavailable this frame: " + (missing.isEmpty() ? worldUsed : missing); return false;
            }
        }
        if (readsCamera && camera == null) {
            runtimeStatus = "Iris is waiting for current-frame camera/projection"; return false;
        }
        if (previousCamera == null && graph.passes().stream().flatMap(pass -> pass.allFrameUsed().stream())
            .anyMatch(name -> name.startsWith("gbufferPrevious") || name.equals("previousCameraPosition"))) {
            runtimeStatus = "Iris is waiting for continuous previous-frame camera data"; return false;
        }
        if (readsDepth && frame.depth() == null) {
            retire(); runtimeStatus="No matching depth guide from " + frame.renderer();
            return false;
        }
        var encoding = readsDepth ? frame.depth().encoding() : null;
        if (readsDepth && !supportedDepth(frame.depth(), camera)) {
            runtimeStatus = "Unsupported depth format/projection for " + encoding; return false;
        }
        // Until temporal guides include pack-specific history/depth, do not combine incompatible pipelines.
        if (TemporalUpscaler.isActive()
            || FrameGenRuntime.isActive()
            || FrameGenSettings.mode()
                != FrameGenSettings.Mode.OFF) {
            retire(); runtimeStatus = "Disable temporal upscaling and frame generation for Iris post"; return false;
        }
        long colorImage=frame.color().image(), colorView=frame.color().view();
        // The executor fills unused depth bindings from its owned sampled color image.
        long depthImage=readsDepth ? frame.depth().image().image() : 0;
        long depthView=readsDepth ? frame.depth().image().view() : 0;
        int format=frame.color().format(), width=frame.color().width(), height=frame.color().height();
        boolean convertsDepth = readsDepth && encoding != WorldFrame.DepthEncoding.OPENGL_WINDOW_Z;
        if (owner != null && owner != device) {
            failed=true; runtimeStatus="Device changed without Iris cleanup; restart required";
            ShaderHosts.noteIrisFailure(runtimeStatus); return false;
        }
        if (owner != null && (ownedGraph != graph || ownedWidth != width || ownedHeight != height
            || ownedFormat != format || ownedTarget != target || ownedColorImage != colorImage
            || ownedColorView != colorView || ownedDepthImage != depthImage
            || ownedDepthView != depthView || ownedDepthEncoding != encoding)) {
            if (!retire()) return false;
        }
        try {
            if (executor == null) {
                // Only accepted frames may replace ownership. Establish it before preparing borrowed descriptors,
                // so allocation/recording failure cannot leave the previous target shielding the new resources.
                owner=device; ownedGraph=graph; ownedWidth=width; ownedHeight=height;
                ownedFormat=format; ownedTarget=target; ownedColorImage=colorImage; ownedColorView=colorView;
                ownedDepthImage=depthImage; ownedDepthView=depthView; ownedDepthEncoding=encoding;
                var capabilities=device.vkDevice().getCapabilities();
                if (capabilities.vkCmdBeginRendering==0 && capabilities.vkCmdBeginRenderingKHR==0)
                    throw new IllegalStateException("Dynamic rendering is unavailable");
                try (var stack=MemoryStack.stackPush()) {
                    if (convertsDepth) {
                        var count=stack.mallocInt(1);
                        VK10.vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,null);
                        var families=VkQueueFamilyProperties.calloc(count.get(0),stack);
                        VK10.vkGetPhysicalDeviceQueueFamilyProperties(device.vkDevice().getPhysicalDevice(),count,families);
                        int family=device.graphicsQueue().queueFamilyIndex();
                        if (family<0 || family>=families.capacity()
                            || (families.get(family).queueFlags() & VK10.VK_QUEUE_COMPUTE_BIT)==0)
                            throw new IllegalStateException("Host graphics queue cannot record depth conversion compute");
                    }
                    var properties=VkFormatProperties.calloc(stack);
                    VK10.vkGetPhysicalDeviceFormatProperties(device.vkDevice().getPhysicalDevice(),format,properties);
                    int required=VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                        | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
                    if ((properties.optimalTilingFeatures() & required)!=required) throw new IllegalStateException("Iris target format unsupported");
                    if (readsDepth) {
                        VK10.vkGetPhysicalDeviceFormatProperties(device.vkDevice().getPhysicalDevice(), frame.depth().image().format(), properties);
                        if ((properties.optimalTilingFeatures() & VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) == 0)
                            throw new IllegalStateException("Depth guide format cannot be sampled");
                    }
                }
                executor=new IrisPostExecutor(device.vkDevice(),new RtMemory(device.vkDevice()),format);
                activePackName=graph.packName();
                executor.prepare(graph,width,height);
                if(convertsDepth)depthConverter=new IrisDepthConverter(device.vkDevice(),width,height,depthView);
            }
        } catch (RuntimeException | LinkageError error) {
            failed=true;runtimeStatus=LogPaths.show("Iris preparation failed: "+error.getMessage());
            LOGGER.error("[IrisRenderBridge] {}\n{}",runtimeStatus,LogPaths.stack(error));
            ShaderHosts.noteIrisFailure(runtimeStatus);retire();return false;
        }
        updateTiming();
        try {
            var encoder = device.createCommandEncoder();
            var command = encoder.allocateAndBeginTransientCommandBuffer();
            VkBarriers.fullMemoryBarrier(command);
            float near = camera == null ? 0.05f : camera.near(), far = camera == null ? 256f : camera.far();
            if (depthConverter != null) depthConverter.record(command, camera, encoding);
            ByteBuffer worldBytes = null;
            try {
                if (!worldUsed.isEmpty()) {
                    if (smoothing == null || !graph.worldConstants().equals(smoothingConstants)) {
                        smoothingConstants = graph.worldConstants();
                        smoothing = new IrisWorldUniforms.Smoothing(smoothingConstants);
                    }
                    worldBytes = MemoryUtil.memAlloc(IrisUniforms.WORLD_BYTES);
                    // Without a camera no program reads a camera-dependent member (checked above).
                    IrisWorldUniforms.write(worldBytes, world.sample(),
                        camera != null ? camera.modelView() : new org.joml.Matrix4f(),
                        graph.worldConstants(), smoothing, frameTime());
                }
                executor.record(command, graph, colorImage, colorView, depthConverter != null ? depthConverter.view() : depthView,
                    width, height, frameTimeCounter(), frameCounter(), near, far, frameTime(), camera, previousCamera, worldBytes);
            } finally {
                if (worldBytes != null) MemoryUtil.memFree(worldBytes);
            }
            VkBarriers.fullMemoryBarrier(command);
            int result = VK10.vkEndCommandBuffer(command);
            if (result != VK10.VK_SUCCESS) {
                throw new IllegalStateException("Iris command finalization failed: " + result);
            }
            encoder.execute(command);
            runtimeStatus = "Iris post commands recorded: " + graph.packName() + " (unverified in-game)";
            return true;
        } catch (RuntimeException | LinkageError error) {
            failed = true;
            runtimeStatus = LogPaths.show("Iris post failed: " + error.getMessage());
            LOGGER.error("[IrisRenderBridge] {}\n{}", runtimeStatus, LogPaths.stack(error));
            ShaderHosts.noteIrisFailure(runtimeStatus);
            retire();
            return false;
        }
    }

    private static boolean supportedDepth(WorldFrame.Depth depth, WorldFrame.Camera camera) {
        int format = depth.image().format();
        boolean floating = format == VK10.VK_FORMAT_R32_SFLOAT;
        boolean deviceDepth = format == VK10.VK_FORMAT_D32_SFLOAT || format == VK10.VK_FORMAT_D16_UNORM
            || format == VK10.VK_FORMAT_X8_D24_UNORM_PACK32 || format == VK10.VK_FORMAT_D24_UNORM_S8_UINT
            || format == VK10.VK_FORMAT_D32_SFLOAT_S8_UINT;
        if (depth.encoding() == WorldFrame.DepthEncoding.REVERSE_DEVICE_Z || depth.encoding() == WorldFrame.DepthEncoding.OPENGL_WINDOW_Z)
            return floating || deviceDepth;
        if (!floating || camera == null) return false;
        var p = camera.projection(); var v = camera.modelView();
        float expected22 = -(camera.far()+camera.near())/(camera.far()-camera.near());
        float expected32 = -2*camera.far()*camera.near()/(camera.far()-camera.near());
        return Math.abs(p.m22()-expected22) < 1e-4f && Math.abs(p.m32()-expected32) < 1e-4f
            && Math.abs(p.m02()) < 1e-5f && Math.abs(p.m12()) < 1e-5f
            && Math.abs(p.m03()) < 1e-5f && Math.abs(p.m13()) < 1e-5f
            && Math.abs(p.m23()+1) < 1e-5f && Math.abs(p.m33()) < 1e-5f
            && Math.abs(v.m03()) < 1e-5f && Math.abs(v.m13()) < 1e-5f && Math.abs(v.m23()) < 1e-5f && Math.abs(v.m33()-1) < 1e-5f;
    }

    private static boolean retire() {
        if (cleanupBroken) return false;
        if (owner == null) return true;
        try {
            owner.createCommandEncoder().submit(); // submit queued references before any vkDeviceWaitIdle/destruction
            int waitResult = VK10.vkDeviceWaitIdle(owner.vkDevice());
            if (waitResult != VK10.VK_SUCCESS) throw new IllegalStateException("Iris retirement wait failed: " + waitResult);
            if(depthConverter!=null) {depthConverter.close();depthConverter=null;}
            if(executor!=null) {executor.close();executor=null;}
            activePackName=null; owner=null;ownedGraph=null;ownedTarget=null;
            ownedColorImage=ownedColorView=ownedDepthImage=ownedDepthView=0;ownedDepthEncoding=null;
            resetTiming();
            smoothing = null; smoothingConstants = null;
            return true;
        } catch (RuntimeException | LinkageError error) {
            cleanupBroken=true;failed=true;runtimeStatus="Iris cleanup failed; restart required";
            LOGGER.error("[IrisRenderBridge] {}\n{}",runtimeStatus,LogPaths.stack(error));return false;
        }
    }

    /**
     * Updates frame timing counters for Iris uniforms.
     */
    public static synchronized void updateTiming() {
        long now = System.nanoTime();
        if (lastFrameNano > 0L) {
            float dt = (float) ((now - lastFrameNano) / 1.0e9);
            if (dt < 0.0001f) dt = 0.0001f;
            if (dt > 1.0f) dt = 1.0f;
            currentFrameTime = dt;
        } else {
            currentFrameTime = 1.0f / 60.0f;
        }
        lastFrameNano = now;
        currentFrameTimeCounter = (currentFrameTimeCounter + currentFrameTime) % 3600.0f;
        currentFrameCounter = (currentFrameCounter + 1) % 720720;
    }

    public static synchronized float frameTimeCounter() {
        return currentFrameTimeCounter;
    }

    public static synchronized int frameCounter() {
        return currentFrameCounter;
    }

    public static synchronized float frameTime() {
        return currentFrameTime;
    }

    public static synchronized void resetTiming() {
        lastFrameNano = 0L;
        currentFrameTimeCounter = 0.0f;
        currentFrameCounter = 0;
        currentFrameTime = 0.01666667f;
    }
}
