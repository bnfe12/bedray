package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import static io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisGbGlslTranslator.DRAW_CONTEXT_BYTES;

import io.github.andrexarlay.vulkancompat.rt.world.RtFailure;
import io.github.andrexarlay.vulkancompat.rt.world.RtMemory;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.VkBarriers;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.FrameContext;
import io.github.andrexarlay.vulkancompat.rtx.frame.WorldFrame;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisExpressionUniforms;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniformBlock;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniforms;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisCustomTextures;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ProgramName;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkClearDepthStencilValue;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageSubresourceRange;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineInputAssemblyStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfo;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineVertexInputStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkVertexInputAttributeDescription;
import org.lwjgl.vulkan.VkVertexInputBindingDescription;
import org.lwjgl.vulkan.VkViewport;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Raster-core frame executor: records shadow -> gbuffers -> deferred/composite/final for one frame into the engine's
 * transient command buffer. Geometry comes from the capture-fed {@link IrisGeometrySource} meshes in {@link FrameInputs};
 * targets are the pack's colortex/depthtex/shadowtex set ({@link IrisTargets}); uniforms go through one std140 UBO per pass
 * at {@link IrisUniforms#UBO_BINDING} with canonical offsets. All images stay in GENERAL layout (host convention).
 * <p>
 * World depth snapshots preserve opaque depth and pre-hand depth. Missing geometry is logged.
 * The single shadow pass shares depth between shadowtex0 and shadowtex1.
 */
public final class IrisForwardExecutor implements AutoCloseable {
    /** Only set by the Iris autotest while capturing an intermediate target. */
    public record Inspection(String pass, int target) {}

    private static volatile Inspection inspection;

    public static void inspectForAutotest(Inspection request) {
        inspection = request;
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("Bedray/IrisForwardExecutor");

    public static final int FRAME_SLOTS = 3;
    private static final int D32 = VK10.VK_FORMAT_D32_SFLOAT;
    private static final int BASIC_SKY_STAGE = IrisStandardMacros.RENDER_STAGES.indexOf("SKY");
    private static final String STARS_PIPELINE = "gbuffers_skybasic/stars";
    private static final float[] SKY_STAGE = {BASIC_SKY_STAGE};
    private static final float[] NO_RENDER_STAGE = {0f};
    private static final int DRAW_STAGES = VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT;
    private static final int OPAQUE_DEPTH_BINDING = 17;
    private static final int PRE_HAND_DEPTH_BINDING = 18;
    private static final int STRIDE_BYTES = IrisGeometrySource.STRIDE_FLOATS * 4;

    /** Matches the translator's emitted shadow-compare sampler declaration to recover its binding per pass. */
    private static final Pattern SHADOW_SAMPLER_DECL =
        Pattern.compile("binding\\s*=\\s*(\\d+)\\)\\s*uniform\\s+sampler2DShadow");

    /**
     * @param meshes            geometry source key -> mesh ("terrain", "water", "entities", "hand", "sky", or a program name)
     * @param uniforms          extra UBO values (cameraPosition, sunPosition, worldTime, ...) supplied by the frame hook
     * @param engineColorImage  engine world color image (final copy destination when no final pass)
     * @param engineColorView   engine world color view (final pass render target)
     * @param engineDepthView   engine depth view (unused by raster-core passes; kept for integration symmetry)
     * @param atlasView         block atlas sampled view ("texture" sampler), 0 = white fallback
     * @param lightmapView      lightmap sampled view, 0 = white fallback
     * @param celestialView     sky textures atlas used by the game's sun and moon
     */
    public record FrameInputs(
        Map<String, IrisGeometrySource.Mesh> meshes,
        float[] modelView,
        float[] projection,
        float[] shadowModelView,
        float[] shadowProjection,
        Map<String, float[]> uniforms,
        long engineColorImage,
        long engineColorView,
        long engineDepthView,
        long atlasView,
        long lightmapView,
        long celestialView,
        int width,
        int height,
        float frameTimeCounter,
        int frameCounter,
        float near,
        float far,
        float frameTime
    ) {}

    /** One planned pass: targets read/written, UBO size and sampler bindings (pure, testable without a device). */
    public record Step(String pass, ProgramName.Family family, boolean fullscreen, List<String> reads, List<String> writes,
                       int uboBytes, Set<Integer> samplerBindings) {}

    private record GpuMesh(RtMemory.Buf vertices, RtMemory.Buf indices, IrisGeometrySource.Mesh source) {}

    private final VkDevice device;
    private final RtMemory memory;
    private final IrisPackSettings settings;
    private IrisTargets targets;
    private IrisWorldUniforms.Smoothing worldSmoothing;

    private long linearSampler;
    private long mipSampler;
    private long nearestSampler;
    private long compareSampler;
    private long repeatNearestSampler;
    private long repeatLinearSampler;
    private IrisExpressionUniforms expressions;
    private final Map<String, Set<Integer>> shadowSamplerBindings = new LinkedHashMap<>();
    private long descriptorSetLayout;
    private long pipelineLayout;
    private long descriptorPool;
    private long[][] descriptorSets;
    private int[][] passSamplerBindings;
    private long[][][] boundSamplerViews;
    private boolean[][] uniformDescriptorWritten;
    private RtMemory.Buf[][] uboBufs;

    private IrisImage[][] colortex;
    private RtMemory.Img[] depth;
    private IrisDepthConverter reverseDepth;
    private RtMemory.Img[] shadowDepth;
    private RtMemory.Img[] shadowColor;
    private RtMemory.Img white;
    private boolean imagesInitialized;
    private boolean readsOpaqueDepth;
    private boolean readsPreHandDepth;
    private int currentFrameSlot = -1;
    private boolean loggedTerrainSelection;
    private final List<Map<String, GpuMesh>> meshBufRing = new ArrayList<>();

    private final Map<String, Long> pipelines = new LinkedHashMap<>();
    private IrisPassGraph.FullResult graph;
    private final Set<String> loggedSkips = new LinkedHashSet<>();
    private final Map<Integer, String> customNames = new LinkedHashMap<>();
    private final Map<Integer, RtMemory.Img> customImages = new LinkedHashMap<>();
    private IrisCustomTextures.Pixels generatedNoise;

    private final Consumer<Runnable> destroyAfterSubmit;
    private final int engineColorFormat;

    public IrisForwardExecutor(VkDevice device, RtMemory memory, IrisPackSettings settings, int engineColorFormat,
                               Consumer<Runnable> destroyAfterSubmit) {
        this.device = Objects.requireNonNull(device, "device");
        this.memory = Objects.requireNonNull(memory, "memory");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.destroyAfterSubmit = Objects.requireNonNull(destroyAfterSubmit, "destroyAfterSubmit");
        this.engineColorFormat = engineColorFormat;
        this.targets = IrisTargets.create(settings);
        this.expressions = new IrisExpressionUniforms(settings);
        for (int i = 0; i < FRAME_SLOTS; i++) {
            meshBufRing.add(new LinkedHashMap<>());
        }
        initVulkan();
    }

    private IrisForwardExecutor() {
        this.device = null;
        this.memory = null;
        this.settings = null;
        this.destroyAfterSubmit = null;
        this.engineColorFormat = VK10.VK_FORMAT_UNDEFINED;
        for (int i = 0; i < FRAME_SLOTS; i++) {
            meshBufRing.add(new LinkedHashMap<>());
        }
    }

    public static IrisForwardExecutor createForTesting() {
        return new IrisForwardExecutor();
    }

    public static int bindingFor(String sampler) {
        return IrisUniforms.GB_SAMPLERS.getOrDefault(sampler, -1);
    }

    private void initVulkan() {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            VkSamplerCreateInfo si = VkSamplerCreateInfo.calloc(stack).sType$Default()
                .magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .maxLod(0.0f);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_linear_sampler");
            linearSampler = p.get(0);
            si.mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_LINEAR).maxLod(VK10.VK_LOD_CLAMP_NONE);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_mip_sampler");
            mipSampler = p.get(0);
            si.magFilter(VK10.VK_FILTER_NEAREST).minFilter(VK10.VK_FILTER_NEAREST)
                .mipmapMode(VK10.VK_SAMPLER_MIPMAP_MODE_NEAREST).maxLod(0.0f);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_nearest_sampler");
            nearestSampler = p.get(0);
            si.compareEnable(true).compareOp(VK10.VK_COMPARE_OP_LESS_OR_EQUAL);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_compare_sampler");
            compareSampler = p.get(0);
            si.compareEnable(false)
                .addressModeU(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                .addressModeV(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT)
                .addressModeW(VK10.VK_SAMPLER_ADDRESS_MODE_REPEAT);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_repeat_nearest_sampler");
            repeatNearestSampler = p.get(0);
            si.magFilter(VK10.VK_FILTER_LINEAR).minFilter(VK10.VK_FILTER_LINEAR);
            RtFailure.check(VK10.vkCreateSampler(device, si, null, p), "iris_fwd_repeat_linear_sampler");
            repeatLinearSampler = p.get(0);
        } catch (Throwable t) {
            cleanup();
            throw t;
        }
    }

    /** Installs a compiled full graph; builds pipelines and descriptor/UBO resources when a device is present. */
    public synchronized void setGraph(IrisPassGraph.FullResult result) {
        Objects.requireNonNull(result, "result");
        if (!result.success()) {
            throw new IllegalArgumentException("graph not successful: " + result.status().detail());
        }
        int passCount = result.passes().size();
        if (passCount == 0) throw new IllegalArgumentException("shader pack graph has no passes");
        this.graph = result;
        readsOpaqueDepth = result.passes().stream().anyMatch(pass -> pass.allSamplerBindings().contains(OPAQUE_DEPTH_BINDING));
        readsPreHandDepth = result.passes().stream().anyMatch(pass -> pass.allSamplerBindings().contains(PRE_HAND_DEPTH_BINDING));
        this.targets = settings != null ? IrisTargets.create(settings, result.passes()) : null;
        worldSmoothing = targets == null ? null : new IrisWorldUniforms.Smoothing(targets.worldConstants());
        this.customNames.clear();
        generatedNoise = null;
        if (settings != null) {
            Set<Integer> usedBindings = new LinkedHashSet<>();
            for (var pass : result.passes()) usedBindings.addAll(pass.allSamplerBindings());
            IrisUniforms.customTextureBindings(settings.customTextureDirectives().keySet())
                .forEach((name, binding) -> {
                    if (usedBindings.contains(binding)) customNames.put(binding, name);
                });
            if (targets.generatedNoiseResolution() > 0) customNames.put(IrisUniforms.GB_NOISE_BINDING, "noise");
        }
        this.shadowSamplerBindings.clear();
        for (IrisPassGraph.FullPass pass : result.passes()) {
            this.shadowSamplerBindings.put(pass.name(), shadowBindings(pass));
        }
        if (expressions != null) {
            try {
                expressions.evaluate(Map.of(), 0.016);
            } catch (IrisUniformBlock.Expr.Unsupported u) {
                throw new IllegalArgumentException("unsupported pack expression: " + u.getMessage(), u);
            }
        }
        Set<Integer> samplerBindings = new TreeSet<>();
        passSamplerBindings = new int[passCount][];
        for (int i = 0; i < passCount; i++) {
            int[] bindings = result.passes().get(i).allSamplerBindings().stream().mapToInt(Integer::intValue).sorted().toArray();
            passSamplerBindings[i] = bindings;
            for (int binding : bindings) {
                samplerBindings.add(binding);
            }
        }
        if (device == null) {
            return;
        }
        VK10.vkDeviceWaitIdle(device);
        destroyPassResources();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            LongBuffer p = stack.mallocLong(1);
            int samplerCount = samplerBindings.size();
            VkDescriptorSetLayoutBinding.Buffer bindings = VkDescriptorSetLayoutBinding.calloc(samplerCount + 1, stack);
            int samplerIndex = 0;
            for (int binding : samplerBindings) {
                bindings.get(samplerIndex++).binding(binding)
                    .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1)
                    .stageFlags(VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            }
            bindings.get(samplerCount).binding(IrisUniforms.UBO_BINDING)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1)
                .stageFlags(VK10.VK_SHADER_STAGE_VERTEX_BIT | VK10.VK_SHADER_STAGE_FRAGMENT_BIT);
            VkDescriptorSetLayoutCreateInfo li = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings);
            RtFailure.check(VK10.vkCreateDescriptorSetLayout(device, li, null, p), "iris_fwd_set_layout");
            descriptorSetLayout = p.get(0);

            var meshTranslation = VkPushConstantRange.calloc(1, stack);
            meshTranslation.get(0).stageFlags(DRAW_STAGES).offset(0).size(DRAW_CONTEXT_BYTES);
            VkPipelineLayoutCreateInfo pli = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                .pSetLayouts(stack.longs(descriptorSetLayout)).pPushConstantRanges(meshTranslation);
            RtFailure.check(VK10.vkCreatePipelineLayout(device, pli, null, p), "iris_fwd_pipe_layout");
            pipelineLayout = p.get(0);

            int totalSets = Math.multiplyExact(FRAME_SLOTS, passCount);
            VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(samplerCount == 0 ? 1 : 2, stack);
            sizes.get(0).type(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(totalSets);
            if (samplerCount != 0) {
                sizes.get(1).type(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(Math.multiplyExact(totalSets, samplerCount));
            }
            VkDescriptorPoolCreateInfo pi = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default()
                .maxSets(totalSets).pPoolSizes(sizes);
            RtFailure.check(VK10.vkCreateDescriptorPool(device, pi, null, p), "iris_fwd_pool");
            descriptorPool = p.get(0);

            descriptorSets = new long[FRAME_SLOTS][passCount];
            boundSamplerViews = new long[FRAME_SLOTS][passCount][];
            uniformDescriptorWritten = new boolean[FRAME_SLOTS][passCount];
            uboBufs = new RtMemory.Buf[FRAME_SLOTS][passCount];
            LongBuffer layouts = stack.mallocLong(passCount);
            for (int i = 0; i < passCount; i++) {
                layouts.put(i, descriptorSetLayout);
            }
            LongBuffer pSets = stack.mallocLong(passCount);
            for (int slot = 0; slot < FRAME_SLOTS; slot++) {
                VkDescriptorSetAllocateInfo ai = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default()
                    .descriptorPool(descriptorPool).pSetLayouts(layouts);
                RtFailure.check(VK10.vkAllocateDescriptorSets(device, ai, pSets), "iris_fwd_sets");
                for (int i = 0; i < passCount; i++) {
                    descriptorSets[slot][i] = pSets.get(i);
                    boundSamplerViews[slot][i] = new long[passSamplerBindings[i].length];
                    uboBufs[slot][i] = memory.createBuffer("iris_fwd_ubo_" + slot + "_" + i,
                        Math.max(16, result.passes().get(i).uboBytes()), VK10.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT, true);
                }
            }
            for (IrisPassGraph.FullPass pass : result.passes()) {
                try (MemoryStack pipelineStack = MemoryStack.stackPush()) {
                    pipelines.put(pass.name(), createPipeline(pipelineStack, pass, false));
                }
                if (pass.name().equals("gbuffers_skybasic") && settings.rendersStars()) {
                    try (MemoryStack pipelineStack = MemoryStack.stackPush()) {
                        pipelines.put(STARS_PIPELINE, createPipeline(pipelineStack, pass, true));
                    }
                }
            }
        } catch (Throwable t) {
            cleanup();
            throw t;
        }
        LOGGER.info("[VKB-IRIS] forward executor: {} pipelines, {} samplers, UBO {} bytes",
            result.passes().size(), samplerBindings.size(), IrisUniforms.UBO_LAYOUT.bytes());
    }

    private void destroyPassResources() {
        for (long pipe : pipelines.values()) {
            VK10.vkDestroyPipeline(device, pipe, null);
        }
        pipelines.clear();
        if (descriptorPool != 0L) {
            VK10.vkDestroyDescriptorPool(device, descriptorPool, null);
            descriptorPool = 0L;
        }
        if (pipelineLayout != 0L) {
            VK10.vkDestroyPipelineLayout(device, pipelineLayout, null);
            pipelineLayout = 0L;
        }
        if (descriptorSetLayout != 0L) {
            VK10.vkDestroyDescriptorSetLayout(device, descriptorSetLayout, null);
            descriptorSetLayout = 0L;
        }
        if (uboBufs != null) {
            for (RtMemory.Buf[] slot : uboBufs) {
                for (RtMemory.Buf buf : slot) {
                    if (buf != null) {
                        memory.destroy(buf);
                    }
                }
            }
            uboBufs = null;
        }
        descriptorSets = null;
        boundSamplerViews = null;
        uniformDescriptorWritten = null;
    }

    private long createPipeline(MemoryStack stack, IrisPassGraph.FullPass pass, boolean stars) {
        LongBuffer p = stack.mallocLong(1);
        ByteBuffer vSpv = pass.vertexSpirv().duplicate();
        vSpv.rewind();
        ByteBuffer fSpv = pass.fragmentSpirv().duplicate();
        fSpv.rewind();
        VkShaderModuleCreateInfo vm = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(vSpv);
        RtFailure.check(VK10.vkCreateShaderModule(device, vm, null, p), "iris_fwd_vmod:" + pass.name());
        long vMod = p.get(0);
        long fMod = VK10.VK_NULL_HANDLE;
        try {
            VkShaderModuleCreateInfo fm = VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(fSpv);
            RtFailure.check(VK10.vkCreateShaderModule(device, fm, null, p), "iris_fwd_fmod:" + pass.name());
            fMod = p.get(0);
            VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(2, stack);
            stages.get(0).sType$Default().stage(VK10.VK_SHADER_STAGE_VERTEX_BIT).module(vMod).pName(stack.UTF8("main"));
            stages.get(1).sType$Default().stage(VK10.VK_SHADER_STAGE_FRAGMENT_BIT).module(fMod).pName(stack.UTF8("main"));

            VkPipelineVertexInputStateCreateInfo vertexInput = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            if (!pass.fullscreen()) {
                VkVertexInputBindingDescription.Buffer binding = VkVertexInputBindingDescription.calloc(1, stack);
                binding.get(0).binding(0).stride(STRIDE_BYTES).inputRate(VK10.VK_VERTEX_INPUT_RATE_VERTEX);
                int[][] attrs = {{0, 0, VK10.VK_FORMAT_R32G32B32_SFLOAT}, {1, 12, VK10.VK_FORMAT_R32G32B32A32_SFLOAT},
                    {2, 28, VK10.VK_FORMAT_R32G32_SFLOAT}, {3, 36, VK10.VK_FORMAT_R32G32_SFLOAT},
                    {4, 44, VK10.VK_FORMAT_R32G32B32_SFLOAT}, {5, 56, VK10.VK_FORMAT_R32G32B32_SFLOAT},
                    {6, 68, VK10.VK_FORMAT_R32G32B32A32_SFLOAT}, {7, 84, VK10.VK_FORMAT_R32G32B32A32_SFLOAT},
                    {8, 100, VK10.VK_FORMAT_R32G32B32A32_SFLOAT}};
                VkVertexInputAttributeDescription.Buffer attrBuf = VkVertexInputAttributeDescription.calloc(attrs.length, stack);
                for (int i = 0; i < attrs.length; i++) {
                    attrBuf.get(i).location(attrs[i][0]).binding(0).format(attrs[i][2]).offset(attrs[i][1]);
                }
                vertexInput.pVertexBindingDescriptions(binding).pVertexAttributeDescriptions(attrBuf);
            }

            VkPipelineInputAssemblyStateCreateInfo ia = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                .topology(VK10.VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST).primitiveRestartEnable(false);
            VkPipelineViewportStateCreateInfo vp = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default()
                .viewportCount(1).scissorCount(1);
            VkPipelineDynamicStateCreateInfo dyn = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                .pDynamicStates(stack.ints(VK10.VK_DYNAMIC_STATE_VIEWPORT, VK10.VK_DYNAMIC_STATE_SCISSOR));
            VkPipelineRasterizationStateCreateInfo raster = IrisPostExecutor.createRasterizationState(stack);
            VkPipelineMultisampleStateCreateInfo ms = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default()
                .rasterizationSamples(VK10.VK_SAMPLE_COUNT_1_BIT).sampleShadingEnable(false);

            boolean geometry = !pass.fullscreen();
            boolean skyOverlay = stars || pass.name().equals("gbuffers_skytextured");
            boolean worldDepth = geometry && !skyOverlay && !pass.name().equals("gbuffers_skybasic");
            VkPipelineDepthStencilStateCreateInfo ds = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default()
                .depthTestEnable(worldDepth).depthWriteEnable(worldDepth)
                .depthCompareOp(VK10.VK_COMPARE_OP_LESS_OR_EQUAL).stencilTestEnable(false);

            List<Integer> dbs = pass.drawBuffers();
            VkPipelineColorBlendAttachmentState.Buffer blend = VkPipelineColorBlendAttachmentState.calloc(dbs.size(), stack);
            boolean water = pass.name().equals("gbuffers_water");
            for (int i = 0; i < dbs.size(); i++) {
                blend.get(i).blendEnable(water || skyOverlay)
                    .srcColorBlendFactor(VK10.VK_BLEND_FACTOR_SRC_ALPHA)
                    .dstColorBlendFactor(skyOverlay ? VK10.VK_BLEND_FACTOR_ONE : VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                    .colorBlendOp(VK10.VK_BLEND_OP_ADD)
                    .srcAlphaBlendFactor(VK10.VK_BLEND_FACTOR_ONE)
                    .dstAlphaBlendFactor(skyOverlay ? VK10.VK_BLEND_FACTOR_ZERO : VK10.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                    .alphaBlendOp(VK10.VK_BLEND_OP_ADD)
                    .colorWriteMask(VK10.VK_COLOR_COMPONENT_R_BIT | VK10.VK_COLOR_COMPONENT_G_BIT
                        | VK10.VK_COLOR_COMPONENT_B_BIT | VK10.VK_COLOR_COMPONENT_A_BIT);
            }
            VkPipelineColorBlendStateCreateInfo cb = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default()
                .logicOpEnable(false).pAttachments(blend);

            int[] formats = new int[dbs.size()];
            var skyFormatProperties = skyOverlay ? VkFormatProperties.calloc(stack) : null;
            for (int i = 0; i < dbs.size(); i++) {
                int index = dbs.get(i);
                formats[i] = switch (pass.family()) {
                    case FINAL -> engineColorFormat;
                    case SHADOW -> targets.shadowColors().get(index).vkFormat();
                    default -> targets.colors().get(index).vkFormat();
                };
                if (formats[i] < 0) {
                    throw new RtFailure("iris_fwd_format:" + pass.name(), "colortex" + dbs.get(i) + " format unknown");
                }
                if (skyOverlay) {
                    VK10.vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(), formats[i], skyFormatProperties);
                    blend.get(i).blendEnable((skyFormatProperties.optimalTilingFeatures()
                        & VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT) != 0);
                }
            }
            VkPipelineRenderingCreateInfo rendering = VkPipelineRenderingCreateInfo.calloc(stack).sType$Default()
                .pColorAttachmentFormats(stack.ints(formats));
            if (geometry) {
                rendering.depthAttachmentFormat(D32);
            }

            VkGraphicsPipelineCreateInfo.Buffer info = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            info.get(0).sType$Default()
                .pNext(rendering.address())
                .pStages(stages)
                .pVertexInputState(vertexInput)
                .pInputAssemblyState(ia)
                .pViewportState(vp)
                .pRasterizationState(raster)
                .pMultisampleState(ms)
                .pDepthStencilState(ds)
                .pColorBlendState(cb)
                .pDynamicState(dyn)
                .layout(pipelineLayout)
                .renderPass(VK10.VK_NULL_HANDLE)
                .subpass(0);
            RtFailure.check(VK10.vkCreateGraphicsPipelines(device, VK10.VK_NULL_HANDLE, info, null, p),
                "iris_fwd_pipeline:" + pass.name());
            return p.get(0);
        } finally {
            VK10.vkDestroyShaderModule(device, vMod, null);
            if (fMod != VK10.VK_NULL_HANDLE) VK10.vkDestroyShaderModule(device, fMod, null);
        }
    }

    /** Pure execution plan (no device needed): pass order, targets, UBO size, bindings. */
    public List<Step> plan() {
        List<Step> steps = new ArrayList<>();
        if (graph == null) {
            return steps;
        }
        for (IrisPassGraph.FullPass pass : graph.passes()) {
            List<String> reads = new ArrayList<>();
            List<String> writes = new ArrayList<>();
            int uboBytes = pass.uboBytes();
            if (pass.family() == ProgramName.Family.SHADOW) {
                writes.add("shadowcolor0");
                writes.add("shadowdepth0");
            } else if (!pass.fullscreen()) {
                for (int db : pass.drawBuffers()) {
                    writes.add("colortex" + db);
                }
                writes.add("depth0");
            } else {
                for (int b : pass.allSamplerBindings()) {
                    if (b == 0) {
                        reads.add("colortex0");
                    } else if (b >= 2 && b <= 16) {
                        reads.add("colortex" + (b - 1));
                    }
                }
                for (int db : pass.drawBuffers()) {
                    writes.add(pass.family() == ProgramName.Family.FINAL ? "engineColor" : "colortex" + db);
                }
            }
            steps.add(new Step(pass.name(), pass.family(), pass.fullscreen(), reads, writes, uboBytes, pass.allSamplerBindings()));
        }
        return Collections.unmodifiableList(steps);
    }

    private synchronized void ensureImages(int width, int height) {
        if (memory == null || targets == null) {
            return;
        }
        if (!targets.needsRecreate(width, height) && colortex != null) {
            return;
        }
        int shadowSize = targets.shadowMapResolution();
        int noiseSize = targets.generatedNoiseResolution();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            VK10.vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), properties);
            var limits = properties.limits();
            int imageLimit = Math.min(limits.maxImageDimension2D(), Math.min(limits.maxFramebufferWidth(), limits.maxFramebufferHeight()));
            int maximum = Math.min(imageLimit, Math.min(limits.maxViewportDimensions(0), limits.maxViewportDimensions(1)));
            if (shadowSize > maximum) {
                throw new IllegalArgumentException("shadowMapResolution " + shadowSize + " exceeds device limit " + maximum);
            }
            if (noiseSize > limits.maxImageDimension2D()) {
                throw new IllegalArgumentException("noiseTextureResolution " + noiseSize + " exceeds device limit "
                    + limits.maxImageDimension2D());
            }
        }
        if (noiseSize > 0 && generatedNoise == null) generatedNoise = IrisCustomTextures.generateNoise(noiseSize);
        VK10.vkDeviceWaitIdle(device);
        destroyImages();
        targets.setSize(width, height);
        int usage = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT;
        colortex = new IrisImage[targets.colorCount()][2];
        for (int i = 0; i < targets.colorCount(); i++) {
            int fmt = targets.colors().get(i).vkFormat();
            if (fmt < 0) {
                throw new RtFailure("iris_fwd_colortex_format", "colortex" + i + " format " + targets.colors().get(i).format());
            }
            int levels = targets.needsMips(i) ? IrisImage.fullChain(width, height) : 1;
            if (levels > 1) {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    var properties = VkFormatProperties.calloc(stack);
                    VK10.vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(), fmt, properties);
                    int required = VK10.VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK10.VK_FORMAT_FEATURE_BLIT_DST_BIT
                        | VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
                    if ((properties.optimalTilingFeatures() & required) != required) {
                        throw new RtFailure("iris_fwd_mip_format", "colortex" + i + " cannot generate linear mipmaps");
                    }
                }
            }
            colortex[i][0] = IrisImage.create(device, "iris_colortex" + i + "_a", width, height, fmt, levels, usage);
            colortex[i][1] = IrisImage.create(device, "iris_colortex" + i + "_b", width, height, fmt, levels, usage);
        }
        int depthUsage = VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK10.VK_IMAGE_USAGE_SAMPLED_BIT
            | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        depth = new RtMemory.Img[targets.depths().size()];
        for (int i = 0; i < depth.length; i++) {
            int usageFlags = i == 0 ? depthUsage | VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT : depthUsage;
            depth[i] = memory.createImage("iris_depthtex" + i, width, height, D32, usageFlags, VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
        }
        shadowDepth = new RtMemory.Img[targets.shadowDepths().size()];
        for (int i = 0; i < shadowDepth.length; i++) {
            shadowDepth[i] = memory.createImage("iris_shadowtex" + i, shadowSize, shadowSize, D32, depthUsage,
                VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
        }
        shadowColor = new RtMemory.Img[targets.shadowColors().size()];
        for (int i = 0; i < shadowColor.length; i++) {
            shadowColor[i] = memory.createImage("iris_shadowcolor" + i, shadowSize, shadowSize,
                targets.shadowColors().get(i).vkFormat(), usage);
        }
        white = memory.createImage("iris_white", 1, 1, VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT);
        customImages.clear();
        for (Map.Entry<Integer, String> e : customNames.entrySet()) {
            IrisCustomTextures.Pixels px = customPixels(e.getKey());
            if (px == null) {
                continue;
            }
            customImages.put(e.getKey(), memory.createImage("iris_custom_" + e.getValue(), px.width(), px.height(),
                VK10.VK_FORMAT_R8G8B8A8_UNORM, VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT));
            if (e.getKey() == IrisUniforms.GB_NOISE_BINDING) {
                LOGGER.info("[VKB-IRIS] {} noisetex {}x{} blur={} clamp={}",
                    px == generatedNoise ? "generated" : "pack", px.width(), px.height(), px.blur(), px.clamp());
            } else if (e.getValue().contains(".") && loggedSkips.add("texture:" + e.getValue())) {
                LOGGER.info("[VKB-IRIS] pack texture {} {}x{} blur={} clamp={}", e.getValue(),
                    px.width(), px.height(), px.blur(), px.clamp());
            }
        }
        imagesInitialized = false;
        LOGGER.info("[VKB-IRIS] targets allocated: {} colortex pairs, {}x{}, shadowMapResolution={}",
            targets.colorCount(), width, height, shadowSize);
    }

    private void destroyImages() {
        if (boundSamplerViews != null) {
            for (long[][] slot : boundSamplerViews) {
                for (long[] views : slot) {
                    if (views != null) Arrays.fill(views, 0);
                }
            }
        }
        if (reverseDepth != null) {
            reverseDepth.close();
            reverseDepth = null;
        }
        if (colortex != null) {
            for (IrisImage[] pair : colortex) {
                for (IrisImage img : pair) {
                    if (img != null) {
                        img.destroy(device);
                    }
                }
            }
            colortex = null;
        }
        if (depth != null) {
            for (RtMemory.Img img : depth) {
                if (img != null) {
                    memory.destroy(img);
                }
            }
            depth = null;
        }
        if (shadowDepth != null) {
            for (RtMemory.Img img : shadowDepth) {
                if (img != null) {
                    memory.destroy(img);
                }
            }
            shadowDepth = null;
        }
        if (shadowColor != null) {
            for (RtMemory.Img img : shadowColor) {
                if (img != null) {
                    memory.destroy(img);
                }
            }
            shadowColor = null;
        }
        if (white != null) {
            memory.destroy(white);
            white = null;
        }
        for (RtMemory.Img img : customImages.values()) {
            if (img != null) {
                memory.destroy(img);
            }
        }
        customImages.clear();
        imagesInitialized = false;
    }

    /**
     * Records one full raster-core frame. Returns false (no recording) when there is no device/command buffer/graph.
     */
    public synchronized boolean record(VkCommandBuffer cmd, FrameInputs in) {
        if (device == null || memory == null || cmd == null || graph == null || graph.passes().isEmpty()) {
            return false;
        }
        Objects.requireNonNull(in, "inputs");
        if (in.width() <= 0 || in.height() <= 0) {
            throw new IllegalArgumentException("invalid dimensions " + in.width() + "x" + in.height());
        }
        if (in.engineColorView() == 0L) {
            throw new IllegalArgumentException("engineColorView is null");
        }
        // Refuse to emit any GPU work when the pack's gbuffers have nothing to draw. The fullscreen composite/final chain
        // would then sample never-written colortex and the final pass would still overwrite the engine colour image that
        // vanilla rendered this frame — an incomplete frame submitted from a separate transient command buffer alongside
        // vanilla's own draw of that image, which lost the Vulkan device. Leaving the engine target untouched instead.
        if (!frameIsCoherent(graph.passes(), in.meshes().keySet())) {
            LOGGER.info("[VKB-IRIS] no gbuffers geometry this frame: leaving the engine target untouched");
            return false;
        }
        ensureImages(in.width(), in.height());
        currentFrameSlot = (currentFrameSlot + 1) % FRAME_SLOTS;
        int slot = currentFrameSlot;
        Map<String, GpuMesh> gpuMeshes = uploadMeshes(in.meshes(), slot);
        Map<String, float[]> baseUniforms = baseUniforms(in);
        Map<String, float[]> extra = new LinkedHashMap<>(in.uniforms());
        if (expressions != null) {
            Map<String, double[]> ctx = new LinkedHashMap<>();
            for (Map.Entry<String, float[]> e : baseUniforms.entrySet()) {
                ctx.put(e.getKey(), toDouble(e.getValue()));
            }
            for (Map.Entry<String, float[]> e : in.uniforms().entrySet()) {
                ctx.put(e.getKey(), toDouble(e.getValue()));
            }
            extra.putAll(expressions.evaluate(ctx, in.frameTime()));
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!imagesInitialized) {
                transitionAll(cmd);
                uploadWhite(cmd, stack);
                uploadCustomTextures(cmd, stack);
            }
            clearFrameTargets(cmd, stack, in, !imagesInitialized);
            imagesInitialized = true;
        }

        List<IrisPassGraph.FullPass> passes = graph.passes();
        Inspection inspect = inspection;
        boolean pendingOpaqueDepth = readsOpaqueDepth;
        boolean pendingPreHandDepth = readsPreHandDepth;
        for (int i = 0; i < passes.size(); i++) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                IrisPassGraph.FullPass pass = passes.get(i);
                boolean afterOpaque = pass.afterOpaqueGeometry();
                if (pendingPreHandDepth && (afterOpaque || pass.name().equals("gbuffers_hand"))) {
                    copyWorldDepth(cmd, stack, depth[2]);
                    pendingPreHandDepth = false;
                }
                if (pendingOpaqueDepth && afterOpaque) {
                    copyWorldDepth(cmd, stack, depth[1]);
                    pendingOpaqueDepth = false;
                }
                boolean geometryPass = !pass.fullscreen() && pass.family() != ProgramName.Family.SHADOW;
                GpuMesh geometry = geometryPass ? gpuMeshes.get(meshKey(pass.name())) : null;
                GpuMesh stars = pass.name().equals("gbuffers_skybasic") ? gpuMeshes.get("skyStars") : null;
                if (geometryPass && geometry == null && stars == null) {
                    if (loggedSkips.add(pass.name())) {
                        LOGGER.info("[VKB-IRIS] skip {}: no geometry source this frame", pass.name());
                    }
                    if (inspect == null || !pass.name().equals(inspect.pass())) continue;
                    if (inspect.target() >= 0 && inspect.target() < colortex.length) inspectTarget(cmd, stack, in, inspect.target());
                    break;
                }
                baseUniforms.put("renderStage", pass.name().equals("gbuffers_skybasic") ? SKY_STAGE : NO_RENDER_STAGE);
                fillUbo(slot, i, pass, baseUniforms, extra);
                Set<Integer> mipmapped = targets.mipmapped(pass.name());
                for (int target : mipmapped) {
                    if (target < colortex.length) IrisPostExecutor.generateMips(cmd, colortex[target][targets.readIndex(target)]);
                }
                // Each pass owns its descriptor set. Snapshot target banks after the previous pass flipped them.
                updateDescriptors(stack, slot, i, pass, in, mipmapped);
                Long pipe = pipelines.get(pass.name());
                if (pipe == null) {
                    throw new IllegalStateException("no pipeline for " + pass.name());
                }
                if (pass.family() == ProgramName.Family.SHADOW) {
                    recordShadow(cmd, stack, pass, pipe, slot, i, gpuMeshes);
                } else if (!pass.fullscreen()) {
                    if (geometry != null) recordGeometry(cmd, stack, pass, pipe, slot, i, geometry);
                    if (stars != null) {
                        if (geometry != null) VkBarriers.fullMemoryBarrier(cmd);
                        recordGeometry(cmd, stack, pass, pipelines.get(STARS_PIPELINE), slot, i, stars);
                        if (loggedSkips.add("draw:gbuffers_skybasic/stars")) {
                            LOGGER.info("[VKB-IRIS] recorded gbuffers_skybasic stars from the game mesh");
                        }
                    }
                } else {
                    recordFullscreen(cmd, stack, pass, pipe, slot, i, in);
                }
                VkBarriers.fullMemoryBarrier(cmd);
                if (inspect != null && pass.name().equals(inspect.pass())
                        && inspect.target() >= 0 && inspect.target() < colortex.length) {
                    if (pass.family() != ProgramName.Family.FINAL) {
                        inspectTarget(cmd, stack, in, inspect.target());
                    }
                    break;
                }
            }
        }
        return true;
    }

    private void copyWorldDepth(VkCommandBuffer cmd, MemoryStack stack, RtMemory.Img destination) {
        var region = VkImageCopy.calloc(1, stack);
        region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
        region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT).layerCount(1);
        region.extent().set(targets.width(), targets.height(), 1);
        VkBarriers.fullMemoryBarrier(cmd);
        VK10.vkCmdCopyImage(cmd, depth[0].image, VK10.VK_IMAGE_LAYOUT_GENERAL,
            destination.image, VK10.VK_IMAGE_LAYOUT_GENERAL, region);
        VkBarriers.fullMemoryBarrier(cmd);
    }

    FrameContext.ImageRef recordReverseDepth(VkCommandBuffer cmd, WorldFrame.Camera camera) {
        if (inspection != null) return null;
        if (reverseDepth == null) {
            reverseDepth = new IrisDepthConverter(device, targets.width(), targets.height(), depth[0].view);
        }
        reverseDepth.recordReverseDepth(cmd, camera);
        return reverseDepth.reverseDepthImage();
    }

    private void inspectTarget(VkCommandBuffer cmd, MemoryStack stack, FrameInputs in, int target) {
        var region = VkImageBlit.calloc(1, stack);
        region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        region.srcOffsets().get(1).set(in.width(), in.height(), 1);
        region.dstOffsets().get(1).set(in.width(), in.height(), 1);
        long image = colortex[target][targets.readIndex(target)].image;
        VK10.vkCmdBlitImage(cmd, image, VK10.VK_IMAGE_LAYOUT_GENERAL, in.engineColorImage(), VK10.VK_IMAGE_LAYOUT_GENERAL,
            region, VK10.VK_FILTER_NEAREST);
    }

    private Map<String, GpuMesh> uploadMeshes(Map<String, IrisGeometrySource.Mesh> meshes, int slot) {
        Map<String, GpuMesh> out = new LinkedHashMap<>();
        Map<String, GpuMesh> previous = meshBufRing.get(slot);
        for (Map.Entry<String, IrisGeometrySource.Mesh> e : meshes.entrySet()) {
            IrisGeometrySource.Mesh mesh = e.getValue();
            if (mesh == null || mesh.vertices().length == 0 || mesh.indices().length == 0) {
                continue;
            }
            GpuMesh cached = previous.get(e.getKey());
            GpuMesh gpu;
            if (cached != null && mesh.vertices() == cached.source().vertices() && mesh.indices() == cached.source().indices()) {
                gpu = new GpuMesh(cached.vertices(), cached.indices(), mesh);
            } else {
                gpu = uploadMesh(e.getKey(), mesh, cached);
            }
            previous.put(e.getKey(), gpu);
            out.put(e.getKey(), gpu);
        }
        previous.entrySet().removeIf(e -> {
            if (out.containsKey(e.getKey())) return false;
            memory.destroy(e.getValue().vertices());
            memory.destroy(e.getValue().indices());
            return true;
        });
        return out;
    }

    private GpuMesh uploadMesh(String name, IrisGeometrySource.Mesh mesh, GpuMesh previous) {
        int vertexBytes = Math.multiplyExact(mesh.vertices().length, Float.BYTES);
        int indexBytes = Math.multiplyExact(mesh.indices().length, Integer.BYTES);
        var oldVertices = previous == null ? null : previous.vertices();
        var oldIndices = previous == null ? null : previous.indices();
        var vb = oldVertices;
        var ib = oldIndices;
        try {
            if (vb == null || vb.size < vertexBytes) {
                vb = memory.createBuffer("iris_mesh_v_" + name, vertexBytes, VK10.VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
            }
            if (ib == null || ib.size < indexBytes) {
                ib = memory.createBuffer("iris_mesh_i_" + name, indexBytes, VK10.VK_BUFFER_USAGE_INDEX_BUFFER_BIT, true);
            }
            MemoryUtil.memByteBuffer(vb.mapped, vertexBytes).asFloatBuffer().put(mesh.vertices());
            MemoryUtil.memByteBuffer(ib.mapped, indexBytes).asIntBuffer().put(mesh.indices());
        } catch (RuntimeException | Error failure) {
            if (vb != oldVertices) memory.destroy(vb);
            if (ib != oldIndices) memory.destroy(ib);
            throw failure;
        }
        if (vb != oldVertices && oldVertices != null) memory.destroy(oldVertices);
        if (ib != oldIndices && oldIndices != null) memory.destroy(oldIndices);
        return new GpuMesh(vb, ib, mesh);
    }

    private Map<String, float[]> baseUniforms(FrameInputs in) {
        Map<String, float[]> u = new LinkedHashMap<>();
        float w = in.width();
        float h = in.height();
        u.put("viewWidth", new float[] {w});
        u.put("viewHeight", new float[] {h});
        u.put("aspectRatio", new float[] {h > 0 ? w / h : 1f});
        u.put("near", new float[] {in.near()});
        u.put("far", new float[] {in.far()});
        u.put("frameTimeCounter", new float[] {in.frameTimeCounter()});
        u.put("frameCounter", new float[] {in.frameCounter()});
        u.put("frameTime", new float[] {in.frameTime()});
        u.put("modelViewMatrix", in.modelView());
        u.put("projectionMatrix", in.projection());
        u.put("modelViewMatrixInverse", invert(in.modelView()));
        u.put("projectionMatrixInverse", invert(in.projection()));
        u.put("textureMatrix", identity());
        u.put("shadowModelView", in.shadowModelView());
        u.put("shadowProjection", in.shadowProjection());
        u.put("shadowModelViewInverse", invert(in.shadowModelView()));
        u.put("shadowProjectionInverse", invert(in.shadowProjection()));
        u.put("shadowDistance", new float[] {in.far()});
        u.put("shadowMapResolution", new float[] {targets.shadowMapResolution()});
        u.put("bedrockLevel", new float[] {-64});
        u.put("atlasSize", new float[] {1024, 1024});
        u.put("previousModelViewMatrix", in.modelView());
        u.put("previousProjectionMatrix", in.projection());
        u.put("renderStage", NO_RENDER_STAGE);
        u.put("blockEntityId", new float[] {-1});
        u.put("entityId", new float[] {-1});
        u.put("endFlashPosition", new float[] {0, 0, 0});
        u.put("relativeEyePosition", new float[] {0, 0, 0});
        float[] cam = in.uniforms().get("cameraPosition");
        if (cam != null && cam.length >= 3) {
            u.put("cameraPositionFract", new float[] {fract(cam[0]), fract(cam[1]), fract(cam[2])});
        }
        return u;
    }

    private static float fract(float x) {
        return x - (float) Math.floor(x);
    }

    private static double[] toDouble(float[] v) {
        double[] d = new double[v.length];
        for (int i = 0; i < v.length; i++) {
            d[i] = v[i];
        }
        return d;
    }

    private static Set<Integer> shadowBindings(IrisPassGraph.FullPass pass) {
        Set<Integer> out = new TreeSet<>();
        for (String src : new String[] {pass.vertexTranslation().source(), pass.fragmentTranslation().source()}) {
            Matcher m = SHADOW_SAMPLER_DECL.matcher(src);
            while (m.find()) {
                out.add(Integer.parseInt(m.group(1)));
            }
        }
        return out;
    }

    private static float[] identity() {
        return new float[] {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    }

    private static float[] invert(float[] m) {
        if (m == null || m.length != 16) {
            return identity();
        }
        float[] out = new float[16];
        new Matrix4f().set(m).invert().get(out);
        return out;
    }

    private void fillUbo(int slot, int passIdx, IrisPassGraph.FullPass pass, Map<String, float[]> base, Map<String, float[]> extra) {
        RtMemory.Buf buf = uboBufs[slot][passIdx];
        int bytes = (int) buf.size;
        ByteBuffer dst = MemoryUtil.memByteBuffer(buf.mapped, bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int b = 0; b < bytes; b++) {
            dst.put(b, (byte) 0);
        }
        Map<String, Integer> offsets = pass.uboOffsets();
        for (Map.Entry<String, String> e : pass.allUboUsed().entrySet()) {
            Integer off = offsets.get(e.getKey());
            if (off == null) {
                continue;
            }
            float[] v = extra.containsKey(e.getKey()) ? extra.get(e.getKey()) : base.get(e.getKey());
            if (v != null) {
                IrisUniformBlock.writeMember(dst, off, e.getValue(), v);
            }
        }
    }

    private static int colorTargetForBinding(int binding) {
        return binding == 0 ? 0 : binding >= 2 && binding <= 16 ? binding - 1 : -1;
    }

    private long viewForBinding(int binding, FrameInputs in, boolean mipmapped) {
        int target = colorTargetForBinding(binding);
        if (target >= 0) {
            IrisImage image = colortex[target][targets.readIndex(target)];
            return mipmapped ? image.fullView : image.baseView;
        }
        return switch (binding) {
            case 1 -> depth[0].view;
            case OPAQUE_DEPTH_BINDING -> depth[1].view;
            case PRE_HAND_DEPTH_BINDING -> depth[2].view;
            case 19, 20 -> shadowDepth[0].view;
            case 21 -> shadowColor[0].view;
            case 22 -> shadowColor[1].view;
            case 23 -> in.lightmapView() != 0L ? in.lightmapView() : white.view;
            case 26 -> in.atlasView() != 0L ? in.atlasView() : white.view;
            default -> {
                RtMemory.Img custom = customImages.get(binding);
                if (custom != null) {
                    yield custom.view;
                }
                String name = customNames.get(binding);
                if (name != null && loggedSkips.add("custom:" + name)) {
                    LOGGER.warn("[VKB-IRIS] custom texture '{}' not loaded, binding white fallback", name);
                }
                yield white.view;
            }
        };
    }

    private void updateDescriptors(MemoryStack stack, int slot, int passIdx, IrisPassGraph.FullPass pass, FrameInputs in,
                                   Set<Integer> mipmapped) {
        long dSet = descriptorSets[slot][passIdx];
        int[] bindings = passSamplerBindings[passIdx];
        long[] previousViews = boundSamplerViews[slot][passIdx];
        Set<Integer> shadow = shadowSamplerBindings.getOrDefault(pass.name(), Set.of());
        VkDescriptorImageInfo.Buffer imgs = null;
        VkWriteDescriptorSet.Buffer writes = null;
        int writeCount = 0;
        for (int i = 0; i < bindings.length; i++) {
            int b = bindings[i];
            boolean mips = mipmapped.contains(colorTargetForBinding(b));
            long view = b == 26 && pass.name().equals("gbuffers_skytextured") && in.celestialView() != 0
                ? in.celestialView() : viewForBinding(b, in, mips);
            // Engine-owned atlas and lightmap views can be replaced independently of this executor.
            if (b != 23 && b != 26 && view == previousViews[i]) continue;
            if (writes == null) {
                imgs = VkDescriptorImageInfo.calloc(bindings.length, stack);
                writes = VkWriteDescriptorSet.calloc(bindings.length + 1, stack);
            }
            boolean depth = b == 1 || b == OPAQUE_DEPTH_BINDING || b == PRE_HAND_DEPTH_BINDING || b == 19 || b == 20;
            long sampler = shadow.contains(b) ? compareSampler : depth ? nearestSampler : mips ? mipSampler : linearSampler;
            if (customImages.containsKey(b)) {
                var pixels = customPixels(b);
                if (pixels.clamp()) {
                    sampler = pixels.blur() ? linearSampler : nearestSampler;
                } else {
                    sampler = pixels.blur() ? repeatLinearSampler : repeatNearestSampler;
                }
            }
            imgs.get(writeCount).sampler(sampler).imageView(view)
                .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL);
            writes.get(writeCount).sType$Default().dstSet(dSet).dstBinding(b)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1)
                .pImageInfo(imgs.slice(writeCount, 1));
            writeCount++;
            previousViews[i] = view;
        }
        if (!uniformDescriptorWritten[slot][passIdx]) {
            if (writes == null) writes = VkWriteDescriptorSet.calloc(1, stack);
            VkDescriptorBufferInfo.Buffer uboInfo = VkDescriptorBufferInfo.calloc(1, stack);
            uboInfo.get(0).buffer(uboBufs[slot][passIdx].handle).offset(0).range(Math.max(16, pass.uboBytes()));
            writes.get(writeCount).sType$Default().dstSet(dSet).dstBinding(IrisUniforms.UBO_BINDING)
                .descriptorType(VK10.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).pBufferInfo(uboInfo);
            writeCount++;
            uniformDescriptorWritten[slot][passIdx] = true;
        }
        if (writes != null) VK10.vkUpdateDescriptorSets(device, writes.limit(writeCount), null);
    }

    private void transitionAll(VkCommandBuffer cmd) {
        for (IrisImage[] pair : colortex) {
            for (IrisImage img : pair) img.initialize(cmd);
        }
        for (RtMemory.Img img : depth) {
            VkBarriers.transition(cmd, img.image, VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL);
        }
        for (RtMemory.Img img : shadowDepth) {
            VkBarriers.transition(cmd, img.image, VK10.VK_IMAGE_ASPECT_DEPTH_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL);
        }
        for (RtMemory.Img img : shadowColor) {
            VkBarriers.transition(cmd, img.image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_GENERAL);
        }
    }

    private void clearFrameTargets(VkCommandBuffer cmd, MemoryStack stack, FrameInputs in, boolean initial) {
        var range = VkImageSubresourceRange.calloc(1, stack);
        range.get(0).aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        var color = VkClearColorValue.calloc(stack);
        for (int target = 0; target < colortex.length; target++) {
            var directive = targets.directives(target);
            if (initial || directive.clear()) {
                float[] value = directive.clearColor();
                float[] fog = in.uniforms().get("fogColor");
                if (target == 0 && !directive.explicitClearColor() && fog != null) {
                    value = new float[] {fog[0], fog[1], fog[2], 1f};
                }
                color.float32(0, value[0]).float32(1, value[1]).float32(2, value[2]).float32(3, value[3]);
                for (IrisImage image : colortex[target]) {
                    range.get(0).levelCount(initial ? image.levels : 1);
                    VK10.vkCmdClearColorImage(cmd, image.image, VK10.VK_IMAGE_LAYOUT_GENERAL, color, range);
                }
            }
        }
        range.get(0).levelCount(1);
        color.float32(0, 1f).float32(1, 1f).float32(2, 1f).float32(3, 1f);
        for (RtMemory.Img image : shadowColor) {
            VK10.vkCmdClearColorImage(cmd, image.image, VK10.VK_IMAGE_LAYOUT_GENERAL, color, range);
        }
        range.get(0).aspectMask(VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
        var depthClear = VkClearDepthStencilValue.calloc(stack).depth(1f).stencil(0);
        int depthClearCount = initial ? depth.length : 1;
        for (int i = 0; i < depthClearCount; i++) {
            VK10.vkCmdClearDepthStencilImage(cmd, depth[i].image, VK10.VK_IMAGE_LAYOUT_GENERAL, depthClear, range);
        }
        for (RtMemory.Img image : shadowDepth) {
            VK10.vkCmdClearDepthStencilImage(cmd, image.image, VK10.VK_IMAGE_LAYOUT_GENERAL, depthClear, range);
        }
        var barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.get(0).sType$Default().srcAccessMask(VK10.VK_ACCESS_TRANSFER_WRITE_BIT)
            .dstAccessMask(VK10.VK_ACCESS_SHADER_READ_BIT | VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                | VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                | VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
        VK10.vkCmdPipelineBarrier(cmd, VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK10.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
                | VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
                | VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT, 0, barrier, null, null);
    }

    private void uploadWhite(VkCommandBuffer cmd, MemoryStack stack) {
        uploadPixels(cmd, stack, white, new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, 1, 1);
    }

    private void uploadCustomTextures(VkCommandBuffer cmd, MemoryStack stack) {
        for (Map.Entry<Integer, RtMemory.Img> e : customImages.entrySet()) {
            IrisCustomTextures.Pixels px = customPixels(e.getKey());
            if (px != null) {
                uploadPixels(cmd, stack, e.getValue(), px.rgba(), px.width(), px.height());
            }
        }
    }

    private IrisCustomTextures.Pixels customPixels(int binding) {
        if (binding == IrisUniforms.GB_NOISE_BINDING && generatedNoise != null) return generatedNoise;
        return settings.customTexturePixels(customNames.get(binding));
    }

    private void uploadPixels(VkCommandBuffer cmd, MemoryStack stack, RtMemory.Img img, byte[] rgba, int w, int h) {
        RtMemory.Buf staging = memory.createBuffer("iris_tex_staging", rgba.length, VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
        destroyAfterSubmit.accept(() -> memory.destroy(staging));
        MemoryUtil.memByteBuffer(staging.mapped, rgba.length).put(rgba);
        VkBarriers.transition(cmd, img.image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
            VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        VkBufferImageCopy.Buffer region = VkBufferImageCopy.calloc(1, stack);
        region.get(0).imageSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
        region.get(0).imageExtent().set(w, h, 1);
        VK10.vkCmdCopyBufferToImage(cmd, staging.handle, img.image, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        VkBarriers.transition(cmd, img.image, VK10.VK_IMAGE_ASPECT_COLOR_BIT,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL);
        VkBarriers.fullMemoryBarrier(cmd);
    }

    private void setViewport(MemoryStack stack, VkCommandBuffer cmd, int w, int h) {
        VkViewport.Buffer vp = VkViewport.calloc(1, stack);
        vp.get(0).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1);
        VK10.vkCmdSetViewport(cmd, 0, vp);
        VkRect2D.Buffer sc = VkRect2D.calloc(1, stack);
        sc.get(0).offset().set(0, 0);
        sc.get(0).extent().set(w, h);
        VK10.vkCmdSetScissor(cmd, 0, sc);
    }

    private void bindPass(VkCommandBuffer cmd, MemoryStack stack, IrisPassGraph.FullPass pass, long pipe, int slot, int passIdx) {
        VK10.vkCmdBindPipeline(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipe);
        VK10.vkCmdBindDescriptorSets(cmd, VK10.VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0,
            stack.longs(descriptorSets[slot][passIdx]), null);
    }

    private void drawMesh(VkCommandBuffer cmd, MemoryStack stack, GpuMesh mesh, boolean cameraVisibility, int stage) {
        var source = mesh.source();
        ByteBuffer context = stack.malloc(DRAW_CONTEXT_BYTES);
        context.putFloat(0, source.x()).putFloat(4, source.y()).putFloat(8, source.z());
        context.putInt(16, stage);
        VK10.vkCmdBindVertexBuffers(cmd, 0, stack.longs(mesh.vertices().handle), stack.longs(0L));
        VK10.vkCmdBindIndexBuffer(cmd, mesh.indices().handle, 0, VK10.VK_INDEX_TYPE_UINT32);
        if (!source.stageDraws().isEmpty()) {
            for (var draw : source.stageDraws()) {
                context.putInt(16, draw.stage());
                drawRange(cmd, context, draw.indices().first(), draw.indices().count(), 0);
            }
            return;
        }
        if (cameraVisibility && !source.visibleRanges().isEmpty()) {
            context.putInt(12, 0);
            VK10.vkCmdPushConstants(cmd, pipelineLayout, DRAW_STAGES, 0, context);
            int selected = 0;
            for (var range : source.visibleRanges()) {
                VK10.vkCmdDrawIndexed(cmd, range.count(), 1, range.first(), 0, 0);
                selected += range.count();
            }
            if (!loggedTerrainSelection) {
                LOGGER.info("[VKB-IRIS] terrain_visibility=sodium camera_indices={} total_indices={} draws={}",
                    selected, source.indices().length, source.visibleRanges().size());
                loggedTerrainSelection = true;
            }
            return;
        }
        int first = 0;
        for (var item : source.itemDraws()) {
            if (item.first() > first) drawRange(cmd, context, first, item.first() - first, 0);
            drawRange(cmd, context, item.first(), item.count(), item.itemId());
            first = item.first() + item.count();
        }
        if (first < source.indices().length) drawRange(cmd, context, first, source.indices().length - first, 0);
    }

    private void drawRange(VkCommandBuffer cmd, ByteBuffer context, int first, int count, int itemId) {
        context.putInt(12, itemId);
        VK10.vkCmdPushConstants(cmd, pipelineLayout, DRAW_STAGES, 0, context);
        VK10.vkCmdDrawIndexed(cmd, count, 1, first, 0, 0);
    }

    private void recordShadow(VkCommandBuffer cmd, MemoryStack stack, IrisPassGraph.FullPass pass, long pipe,
                              int slot, int passIdx, Map<String, GpuMesh> meshes) {
        int shadowSize = targets.shadowMapResolution();
        setViewport(stack, cmd, shadowSize, shadowSize);
        bindPass(cmd, stack, pass, pipe, slot, passIdx);
        List<Integer> buffers = pass.drawBuffers();
        VkRenderingAttachmentInfo.Buffer color = VkRenderingAttachmentInfo.calloc(buffers.size(), stack);
        for (int i = 0; i < buffers.size(); i++) {
            color.get(i).sType$Default().imageView(shadowColor[buffers.get(i)].view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
        }
        VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
            .imageView(shadowDepth[0].view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
        VkRenderingInfo ri = VkRenderingInfo.calloc(stack).sType$Default()
            .renderArea(ra -> ra.extent().set(shadowSize, shadowSize)).layerCount(1)
            .pColorAttachments(color).pDepthAttachment(depthAtt);
        beginRendering(cmd, ri);
        GpuMesh terrain = meshes.get("terrain");
        if (terrain != null) drawMesh(cmd, stack, terrain, false, 0);
        GpuMesh entities = meshes.getOrDefault("shadowEntities", meshes.get("entities"));
        if (entities != null) drawMesh(cmd, stack, entities, false, 0);
        endRendering(cmd);
    }

    private void recordGeometry(VkCommandBuffer cmd, MemoryStack stack, IrisPassGraph.FullPass pass, long pipe,
                                int slot, int passIdx, GpuMesh mesh) {
        setViewport(stack, cmd, targets.width(), targets.height());
        bindPass(cmd, stack, pass, pipe, slot, passIdx);
        List<Integer> dbs = pass.drawBuffers();
        VkRenderingAttachmentInfo.Buffer colors = VkRenderingAttachmentInfo.calloc(dbs.size(), stack);
        for (int i = 0; i < dbs.size(); i++) {
            int db = dbs.get(i);
            colors.get(i).sType$Default()
                .imageView(colortex[db][targets.readIndex(db)].baseView)
                .imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
        }
        VkRenderingAttachmentInfo depthAtt = VkRenderingAttachmentInfo.calloc(stack).sType$Default()
            .imageView(depth[0].view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
            .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_LOAD)
            .storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
        VkRenderingInfo ri = VkRenderingInfo.calloc(stack).sType$Default()
            .renderArea(ra -> ra.extent().set(targets.width(), targets.height())).layerCount(1)
            .pColorAttachments(colors).pDepthAttachment(depthAtt);
        beginRendering(cmd, ri);
        drawMesh(cmd, stack, mesh, true, pass.name().equals("gbuffers_skybasic") ? BASIC_SKY_STAGE : 0);
        endRendering(cmd);
        if (pass.name().equals("gbuffers_terrain") && !pass.fragmentPath().endsWith("/gbuffers_terrain.fsh")
            && loggedSkips.add("draw:gbuffers_terrain_fallback")) {
            LOGGER.info("[VKB-IRIS] recorded gbuffers_terrain using fallback {}", pass.fragmentPath());
        }
        if (pass.name().equals("gbuffers_skytextured") && loggedSkips.add("draw:gbuffers_skytextured")) {
            LOGGER.info("[VKB-IRIS] recorded gbuffers_skytextured with {} celestial draws from the game atlas",
                mesh.source().stageDraws().size());
        }
    }

    private void recordFullscreen(VkCommandBuffer cmd, MemoryStack stack, IrisPassGraph.FullPass pass, long pipe,
                                  int slot, int passIdx, FrameInputs in) {
        setViewport(stack, cmd, in.width(), in.height());
        bindPass(cmd, stack, pass, pipe, slot, passIdx);
        List<Integer> dbs = pass.drawBuffers();
        boolean isFinal = pass.family() == ProgramName.Family.FINAL;
        VkRenderingAttachmentInfo.Buffer colors = VkRenderingAttachmentInfo.calloc(dbs.size(), stack);
        for (int i = 0; i < dbs.size(); i++) {
            int db = dbs.get(i);
            long view = isFinal ? in.engineColorView() : colortex[db][targets.writeIndex(db)].baseView;
            colors.get(i).sType$Default().imageView(view).imageLayout(VK10.VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK10.VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK10.VK_ATTACHMENT_STORE_OP_STORE);
        }
        VkRenderingInfo ri = VkRenderingInfo.calloc(stack).sType$Default()
            .renderArea(ra -> ra.extent().set(in.width(), in.height())).layerCount(1)
            .pColorAttachments(colors);
        beginRendering(cmd, ri);
        VK10.vkCmdDraw(cmd, 3, 1, 0, 0);
        endRendering(cmd);
        if (!isFinal) {
            for (int db : dbs) {
                targets.swap(db);
            }
        }
    }

    /** Maps a gbuffers program to its geometry source key. */
    static String meshKey(String program) {
        if (program.startsWith("gbuffers_terrain")) {
            return "terrain";
        }
        if (program.equals("gbuffers_water")) {
            return "water";
        }
        if (program.startsWith("gbuffers_entities") || program.equals("gbuffers_spidereyes")) {
            return "entities";
        }
        if (program.startsWith("gbuffers_hand")) {
            return "hand";
        }
        if (program.equals("gbuffers_skybasic")) {
            return "sky";
        }
        return program;
    }

    /**
     * True when this frame's pass chain can be recorded without producing an incoherent image. A pack that declares
     * gbuffers geometry passes is only coherent if at least one of them has a geometry source to draw (so its colortex
     * output exists for the composite/final reads and the engine-colour overwrite is a real replacement). A pack with no
     * gbuffers passes at all (pure composite/final over the engine colour) is not gated here. {@code availableMeshKeys}
     * are the source keys that actually carry geometry this frame (see {@link IrisFrameGeometry#build}).
     */
    static boolean frameIsCoherent(List<IrisPassGraph.FullPass> passes, Set<String> availableMeshKeys) {
        boolean hasGbuffers = false;
        for (IrisPassGraph.FullPass pass : passes) {
            if (pass.family() != ProgramName.Family.SHADOW && !pass.fullscreen()) {
                hasGbuffers = true;
                if (availableMeshKeys.contains(meshKey(pass.name()))) {
                    return true;
                }
            }
        }
        return !hasGbuffers;
    }

    private void beginRendering(VkCommandBuffer cmd, VkRenderingInfo info) {
        if (cmd.getCapabilities().vkCmdBeginRendering != 0L) {
            VK13.vkCmdBeginRendering(cmd, info);
        } else if (cmd.getCapabilities().vkCmdBeginRenderingKHR != 0L) {
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cmd, info);
        } else {
            throw new RtFailure("dynamic_rendering", "neither VK13 nor VK_KHR_dynamic_rendering available");
        }
    }

    private void endRendering(VkCommandBuffer cmd) {
        if (cmd.getCapabilities().vkCmdEndRendering != 0L) {
            VK13.vkCmdEndRendering(cmd);
        } else if (cmd.getCapabilities().vkCmdEndRenderingKHR != 0L) {
            KHRDynamicRendering.vkCmdEndRenderingKHR(cmd);
        } else {
            throw new RtFailure("dynamic_rendering", "neither VK13 nor VK_KHR_dynamic_rendering available");
        }
    }

    public IrisTargets targets() {
        return targets;
    }

    public IrisPassGraph.FullResult graph() {
        return graph;
    }

    int engineColorFormat() {
        return engineColorFormat;
    }

    float sunPathRotation() {
        return targets.worldConstants().sunPathRotation();
    }

    Map<String, float[]> worldValues(IrisWorldUniforms.Sample sample, Matrix4f modelView, float frameTime) {
        return IrisWorldUniforms.rasterValues(sample, modelView, targets.worldConstants(), worldSmoothing, frameTime);
    }

    @Override
    public synchronized void close() {
        cleanup();
    }

    public synchronized void cleanup() {
        if (device != null) {
            VK10.vkDeviceWaitIdle(device);
            destroyPassResources();
            destroyImages();
            for (Map<String, GpuMesh> slot : meshBufRing) {
                for (GpuMesh mesh : slot.values()) {
                    memory.destroy(mesh.vertices());
                    memory.destroy(mesh.indices());
                }
                slot.clear();
            }
            if (linearSampler != 0L) {
                VK10.vkDestroySampler(device, linearSampler, null);
                linearSampler = 0L;
            }
            if (mipSampler != 0L) {
                VK10.vkDestroySampler(device, mipSampler, null);
                mipSampler = 0L;
            }
            if (nearestSampler != 0L) {
                VK10.vkDestroySampler(device, nearestSampler, null);
                nearestSampler = 0L;
            }
            if (compareSampler != 0L) {
                VK10.vkDestroySampler(device, compareSampler, null);
                compareSampler = 0L;
            }
            if (repeatNearestSampler != 0L) {
                VK10.vkDestroySampler(device, repeatNearestSampler, null);
                repeatNearestSampler = 0L;
            }
            if (repeatLinearSampler != 0L) {
                VK10.vkDestroySampler(device, repeatLinearSampler, null);
                repeatLinearSampler = 0L;
            }
        }
        generatedNoise = null;
        graph = null;
    }
}
