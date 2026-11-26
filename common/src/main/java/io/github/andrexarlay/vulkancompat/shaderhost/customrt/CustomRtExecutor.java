package io.github.andrexarlay.vulkancompat.shaderhost.customrt;

import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import io.github.andrexarlay.vulkancompat.rt.world.RtMemory;
import io.github.andrexarlay.vulkancompat.rtx.frame.WorldFrame;
import io.github.andrexarlay.vulkancompat.rtx.upscaler.VkBarriers;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.SpirvReflection;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.VulkanGlslPackCompiler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferImageCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkWriteDescriptorSetAccelerationStructureKHR;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Vulkan resources of {@link CustomRtStage}: one compute pipeline, a device-local frame UBO written by
 * {@code vkCmdUpdateBuffer} (ordered with the frame, no CPU/GPU race), a sampled copy of the world color, an RGBA16F
 * output image and one descriptor set. Images stay in GENERAL like every engine texture.
 * <p>
 * Extended contract: when the shader declares a push-constant block, the layout carries one compute range of
 * {@code maxPushConstantsSize} bytes and every dispatch pushes that range (zero-filled, front-loaded from the pack's
 * {@code rt.push} file), so any push block that fits the device is covered. Extra set-0 bindings get one buffer or
 * sampled image each; their bytes live in one host-visible staging buffer and reach the GPU only when the content
 * changed on disk, so a shader writing a storage buffer keeps its writes between edits.
 * <p>
 * Descriptors are rewritten only in {@link #prepare}, outside an open command buffer, after queued host work was
 * submitted and the device went idle: the previous frame may still be reading the set.
 */
final class CustomRtExecutor implements AutoCloseable {
    static final int FRAME_UBO_BYTES = 320;
    private static final int OUTPUT_FORMAT = VK_FORMAT_R16G16B16A16_SFLOAT;

    private final VkDevice device;
    private final RtMemory memory;
    private final int[] localSize;
    private final CustomRtResources resources;
    private final boolean pushConstants;
    private final RtMemory.Buf[] userBuffers;
    private final RtMemory.Img[] userTextures;
    private final int[] bufferStagingOffset, bufferBytes;
    private final int[] textureStagingOffset;
    private final boolean[] bufferDirty;
    private RtMemory.Buf staging;
    private ByteBuffer stagingView;
    private boolean texturesUploaded;
    private ByteBuffer pushData;
    private int maxPush;

    private long sampler, setLayout, pipelineLayout, pipeline, pool, set;
    private RtMemory.Buf frameUbo;
    private RtMemory.Img input, output;
    private boolean imagesInitialized;
    // descriptor key
    private int width, height, colorFormat;
    private long boundTlas, boundDepthView = -1;
    private boolean depthBound;
    private long lastNanos;
    private float timeCounter, frameTime = 1f / 60f;
    private int frameCounter;
    /** World time of day for the shader's sun (0 = noon, 0.25 = sunset, 0.75 = sunrise), set by the stage per frame. */
    float timeOfDay;
    // Optional pieces the compiled shader may not use: the scene TLAS (binding 0) and the host world volume (binding 15).
    private final boolean usesTlas, usesWorld;
    private RtMemory.Buf worldBuffer;
    private final int worldBytes;
    /**
     * GPU timings of the passes (Mosaic Studio's profile in F3): a ring of timestamp pools, each read back (without
     * waiting) right before it is reused a few frames later. Labels name the passes in dispatch order.
     */
    private static final int TIMING_RING = 3;
    private final long[] timingPools = new long[TIMING_RING];
    private final boolean[] timingUsed = new boolean[TIMING_RING];
    private int timingFrame;
    private float timestampPeriod;
    List<String> passLabels = List.of();
    /** Smoothed GPU ms per pass in dispatch order (raster depth excluded), or null before the first readback. */
    volatile double[] passMs;

    int worldBytes() { return worldBytes; }
    private long worldVersion = -1;
    /**
     * Multi-pass Mosaic graphs: the Buffer passes that run before the final shader, in plan order. Every pass has its own
     * pipeline and descriptor set on the shared (union) set layout; binding 3 of a pass is its own rgba16f image, which
     * later passes sample at the pass's binding (20+). Binding 19 is the previous final image, binding 16 weather and sky.
     */
    record ChainPass(VulkanGlslPackCompiler.Compiled compiled, int scale, int binding, boolean after) {
        ChainPass(VulkanGlslPackCompiler.Compiled compiled, int scale, int binding) { this(compiled, scale, binding, false); }
    }
    private final List<ChainPass> chain;
    private final long[] chainPipelines, chainSets;
    private final RtMemory.Img[] chainImages;
    private final boolean usesInfo, usesHistory, usesPrev, usesHeight;
    private RtMemory.Buf heightBuffer;
    private long heightVersion = -1;
    /** The height field for far shadows (binding 18), set by the stage before {@link #record} when the shader reads it. */
    io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.Field heightField;
    static final int PREV_FRAME_BINDING = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicPasses.PREV_FRAME_BINDING;
    static final int PREV_FRAME_BYTES = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicPasses.PREV_FRAME_BYTES;
    private RtMemory.Buf prevUbo;
    /** Last frame's projection, model-view and camera position (BedrayPrevFrame); empty before the first frame. */
    private ByteBuffer prevBlock;
    private long linearSampler;
    private RtMemory.Buf infoUbo;
    private RtMemory.Img history;
    static final int WORLD_INFO_BINDING = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicPasses.WORLD_INFO_BINDING;
    static final int HISTORY_BINDING = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicPasses.HISTORY_BINDING;
    static final int WORLD_INFO_BYTES = 64;
    /** BedrayWorldInfo for binding 16 (std140: weather rain/thunder/temperature, sky colour, fog colour, extra), set per frame. */
    /**
     * Raster frames: the game's depth buffer turned into the RT contract's ray distance (binding 4, 1e6 = sky) by a small
     * host pass, so position, normal, world and material nodes work without ray tracing. Hardware depth d maps to GL
     * window depth {@code d * depthScale + depthBias} (WorldFrame.Camera), unprojected with the frame's GL inverse
     * projection like mosaicViewDir does.
     */
    static final String RASTER_DEPTH_GLSL = """
        #version 460
        layout(local_size_x = 8, local_size_y = 8, local_size_z = 1) in;
        layout(set = 0, binding = 0) uniform sampler2D hardwareDepth;
        layout(std140, set = 0, binding = 1) uniform BedrayFrame {
            mat4 projection; mat4 projectionInverse; mat4 modelView; mat4 modelViewInverse;
            vec4 cameraPosition; vec4 viewSize; vec4 timing; vec4 depthInfo;
        } frame;
        layout(set = 0, binding = 2, r32f) uniform writeonly image2D rayDistance;
        layout(push_constant) uniform Map { vec4 m; } depthMap; // depthScale, depthBias
        void main() {
            ivec2 p = ivec2(gl_GlobalInvocationID.xy);
            ivec2 s = imageSize(rayDistance);
            if (p.x >= s.x || p.y >= s.y) return;
            // 1 - GL window depth, formed without cancellation: for a reverse-Z map (scale -1, bias 1) it is the stored
            // value itself, whose precision far away is what reverse Z is for (1 - window would band into stripes)
            float u = (1.0 - depthMap.m.y) - texelFetch(hardwareDepth, p, 0).r * depthMap.m.x;
            if (u <= 1.0e-7) { imageStore(rayDistance, p, vec4(1.0e6)); return; }
            float n = frame.depthInfo.x, f = frame.depthInfo.y;
            float z = n * f / (n + u * (f - n));             // linear view depth of a GL [near, far] projection
            vec2 ndc = (vec2(p) + 0.5) / vec2(s) * 2.0 - 1.0;
            vec4 far4 = frame.projectionInverse * vec4(ndc, 1.0, 1.0);
            vec3 ray = far4.xyz / far4.w;
            imageStore(rayDistance, p, vec4(z * length(ray / -ray.z)));
        }
        """;
    private final boolean usesDepth;
    private long rasterSetLayout, rasterPipelineLayout, rasterPipeline, rasterPool, rasterSet, rasterSourceView;
    private RtMemory.Img rasterDistance;
    private boolean rasterInitialized, rasterActive;
    /** WorldFrame.Camera depth mapping of this frame (set by the stage). */
    float depthScale = 1f, depthBias = 0f;
    final float[] worldInfo = {0f, 0f, 0.8f, 0f, 0.47f, 0.65f, 1f, 1f, 0.75f, 0.85f, 1f, 1f, 0f, 0f, 0f, 0f};
    /** Studio link capture: readback is reused only after the host submission fence signals. */
    private boolean captureRequested;
    private RtMemory.Img capBefore, capAfter;
    private RtMemory.Buf capRead;
    private GpuFence capFence;
    private int capW, capH;
    private boolean capInitialized;

    CustomRtExecutor(VkDevice device, VulkanGlslPackCompiler.Compiled compiled, CustomRtResources resources) {
        this(device, compiled, resources, List.of(), false);
    }

    /**
     * @param chain      Buffer passes of a multi-pass graph, run in this order before {@code compiled} (the final image)
     * @param mosaicHost true for a Mosaic graph: bindings 16 (weather and sky) and 19 (previous frame) are produced by the
     *                   host instead of pack files
     */
    CustomRtExecutor(VkDevice device, VulkanGlslPackCompiler.Compiled compiled, CustomRtResources resources,
                     List<ChainPass> chain, boolean mosaicHost) {
        this(device, compiled, resources, chain, mosaicHost, new int[] {io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.DEFAULT_SX,
            io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.DEFAULT_SY, io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.DEFAULT_SZ});
    }

    /** {@code worldSize}: blocks of the world volume (graph settings worldRadius / worldHeight), sizes binding 15. */
    CustomRtExecutor(VkDevice device, VulkanGlslPackCompiler.Compiled compiled, CustomRtResources resources,
                     List<ChainPass> chain, boolean mosaicHost, int[] worldSize) {
        this.worldBytes = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.bytes(worldSize[0], worldSize[1], worldSize[2]);
        this.device = device;
        this.chain = List.copyOf(chain);
        this.chainPipelines = new long[this.chain.size()];
        this.chainSets = new long[this.chain.size()];
        this.chainImages = new RtMemory.Img[this.chain.size()];
        this.memory = new RtMemory(device);
        this.localSize = compiled.module().localSize();
        this.resources = resources;
        this.pushConstants = compiled.module().pushConstants() || this.chain.stream().anyMatch(p -> p.compiled().module().pushConstants());
        int bufferCount = resources == null ? 0 : resources.bufferSpecs().size();
        int textureCount = resources == null ? 0 : resources.textureSpecs().size();
        this.userBuffers = new RtMemory.Buf[bufferCount];
        this.userTextures = new RtMemory.Img[textureCount];
        this.bufferStagingOffset = new int[bufferCount];
        this.bufferBytes = new int[bufferCount];
        this.bufferDirty = new boolean[bufferCount];
        this.textureStagingOffset = new int[textureCount];
        this.usesTlas = usesAny(compiled, this.chain, CustomRtStage.B_SCENE);
        this.usesWorld = usesAny(compiled, this.chain, io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.BINDING);
        this.usesDepth = usesAny(compiled, this.chain, CustomRtStage.B_DEPTH);
        this.usesInfo = mosaicHost && usesAny(compiled, this.chain, WORLD_INFO_BINDING);
        this.usesHistory = mosaicHost && usesAny(compiled, this.chain, HISTORY_BINDING);
        this.usesPrev = mosaicHost && usesAny(compiled, this.chain, PREV_FRAME_BINDING);
        this.usesHeight = mosaicHost && usesAny(compiled, this.chain, io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.BINDING);
        try {
            create(compiled, bufferCount, textureCount);
        } catch (RuntimeException | LinkageError e) {
            close();
            throw e;
        }
    }

    private static boolean uses(VulkanGlslPackCompiler.Compiled compiled, int binding) {
        return compiled.module().bindings().stream().anyMatch(b -> b.set() == 0 && b.binding() == binding);
    }

    private static boolean usesAny(VulkanGlslPackCompiler.Compiled compiled, List<ChainPass> chain, int binding) {
        if (uses(compiled, binding)) return true;
        for (ChainPass p : chain) if (uses(p.compiled(), binding)) return true;
        return false;
    }

    /** True when the shader reads weather and sky (binding 16): the stage then fills {@link #worldInfo} each frame. */
    boolean usesInfo() { return usesInfo; }

    boolean usesHeight() { return usesHeight; }

    /** True when the shader traces the scene TLAS (only then the stage needs the hardware RT renderer). */
    boolean usesTlas() { return usesTlas; }

    private void create(VulkanGlslPackCompiler.Compiled compiled, int bufferCount, int textureCount) {
        List<CustomRtResources.BufferSpec> bufferSpecs = resources == null ? List.of() : resources.bufferSpecs();
        List<CustomRtResources.TextureSpec> textureSpecs = resources == null ? List.of() : resources.textureSpecs();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var props = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), props);
            maxPush = props.limits().maxPushConstantsSize() & ~3;
            timestampPeriod = props.limits().timestampPeriod();

            var handle = stack.mallocLong(1);
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_NEAREST)
                .minFilter(VK_FILTER_NEAREST).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0), null, handle), "sampler");
            sampler = handle.get(0);
            // Buffer passes and the previous frame are read with bilinear filtering (blur and bloom chains sample between
            // texels; a 1/2 .. 1/8 buffer is upscaled smoothly), as in Mosaic Studio's GPU preview.
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).sType$Default().magFilter(VK_FILTER_LINEAR)
                .minFilter(VK_FILTER_LINEAR).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0), null, handle), "linear sampler");
            linearSampler = handle.get(0);

            // A shader that never traces gets no acceleration-structure binding at all, so it also runs on devices and
            // renderers without ray tracing (raster, voxel compute).
            int hostExtras = (usesInfo ? 1 : 0) + (usesPrev ? 1 : 0) + (usesHeight ? 1 : 0) + (usesHistory ? 1 : 0) + chain.size();
            var bindings = VkDescriptorSetLayoutBinding.calloc((usesTlas ? 5 : 4) + (usesWorld ? 1 : 0) + bufferCount + textureCount + hostExtras, stack);
            int slot = 0;
            if (usesTlas) bindings.get(slot++).binding(CustomRtStage.B_SCENE)
                .descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(slot++).binding(CustomRtStage.B_FRAME).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(slot++).binding(CustomRtStage.B_COLOR).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(slot++).binding(CustomRtStage.B_OUTPUT).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            bindings.get(slot++).binding(CustomRtStage.B_DEPTH).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            if (usesWorld) bindings.get(slot++).binding(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            for (CustomRtResources.BufferSpec spec : bufferSpecs) {
                bindings.get(slot++).binding(spec.binding()).descriptorType(bufferType(spec.kind()))
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            for (CustomRtResources.TextureSpec spec : textureSpecs) {
                bindings.get(slot++).binding(spec.binding()).descriptorType(textureType(spec.kind()))
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            }
            if (usesInfo) bindings.get(slot++).binding(WORLD_INFO_BINDING).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            if (usesHeight) bindings.get(slot++).binding(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.BINDING).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            if (usesPrev) bindings.get(slot++).binding(PREV_FRAME_BINDING).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            if (usesHistory) bindings.get(slot++).binding(HISTORY_BINDING).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            for (ChainPass p : chain) bindings.get(slot++).binding(p.binding()).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(bindings), null, handle), "set layout");
            setLayout = handle.get(0);
            var layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(setLayout));
            if (pushConstants) {
                var range = VkPushConstantRange.calloc(1, stack);
                range.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(maxPush);
                layoutInfo.pPushConstantRanges(range);
            }
            check(vkCreatePipelineLayout(device, layoutInfo, null, handle), "pipeline layout");
            pipelineLayout = handle.get(0);

            pipeline = createPipeline(compiled, "compute pipeline");
            for (int i = 0; i < chain.size(); i++) chainPipelines[i] = createPipeline(chain.get(i).compiled(), "pass pipeline " + i);

            int uniformBuffers = 1 + (usesInfo ? 1 : 0) + (usesPrev ? 1 : 0);
            int storageBuffers = (usesWorld ? 1 : 0) + (usesHeight ? 1 : 0);
            int combinedImages = 2 + (usesHistory ? 1 : 0) + chain.size();
            int sampledImages = 0;
            for (CustomRtResources.BufferSpec spec : bufferSpecs)
                if (spec.kind() == SpirvReflection.DescriptorKind.UNIFORM_BUFFER) uniformBuffers++;
                else storageBuffers++; // storage buffers need pool room too (missing before: strict drivers refused the set)
            for (CustomRtResources.TextureSpec spec : textureSpecs)
                if (spec.kind() == SpirvReflection.DescriptorKind.SAMPLED_IMAGE) sampledImages++;
                else combinedImages++;
            // one set per pass (the final shader plus every Buffer pass), all on the same layout
            int sets = 1 + chain.size();
            int types = 3 + (usesTlas ? 1 : 0) + (sampledImages > 0 ? 1 : 0) + (storageBuffers > 0 ? 1 : 0);
            var sizes = VkDescriptorPoolSize.calloc(types, stack);
            int t = 0;
            if (usesTlas) sizes.get(t++).type(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(sets);
            sizes.get(t++).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(uniformBuffers * sets);
            sizes.get(t++).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(combinedImages * sets);
            sizes.get(t++).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(sets); // binding 3 (missing before, like storage buffers)
            if (sampledImages > 0) sizes.get(t++).type(VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE).descriptorCount(sampledImages * sets);
            if (storageBuffers > 0) sizes.get(t++).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(storageBuffers * sets);
            check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(sets).pPoolSizes(sizes),
                null, handle), "descriptor pool");
            pool = handle.get(0);
            check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool)
                .pSetLayouts(stack.longs(setLayout)), handle), "descriptor set");
            set = handle.get(0);
            for (int i = 0; i < chain.size(); i++) {
                check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(pool)
                    .pSetLayouts(stack.longs(setLayout)), handle), "pass descriptor set " + i);
                chainSets[i] = handle.get(0);
            }
            if (usesHeight) heightBuffer = memory.createBuffer("customrt_height", io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.BYTES,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
            if (usesPrev) prevUbo = memory.createBuffer("customrt_prev_frame", PREV_FRAME_BYTES,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
            if (usesInfo) infoUbo = memory.createBuffer("customrt_world_info", WORLD_INFO_BYTES,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
            frameUbo = memory.createBuffer("customrt_frame", FRAME_UBO_BYTES,
                VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
            if (usesWorld) worldBuffer = memory.createBuffer("customrt_world", worldBytes,
                VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT, false);
        }
        createUserResources();
    }

    private long createPipeline(VulkanGlslPackCompiler.Compiled compiled, String what) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(compiled.spirv()), null, handle),
                "shader module");
            long module = handle.get(0);
            try {
                var info = VkComputePipelineCreateInfo.calloc(1, stack);
                info.get(0).sType$Default().layout(pipelineLayout);
                info.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
                check(vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, handle), what);
                return handle.get(0);
            } finally {
                vkDestroyShaderModule(device, module, null);
            }
        }
    }

    /** Maps a reflected extra-binding kind to its descriptor type; the validator refuses anything else. */
    private static int bufferType(SpirvReflection.DescriptorKind kind) {
        return kind == SpirvReflection.DescriptorKind.STORAGE_BUFFER
            ? VK_DESCRIPTOR_TYPE_STORAGE_BUFFER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    }

    private static int textureType(SpirvReflection.DescriptorKind kind) {
        return kind == SpirvReflection.DescriptorKind.SAMPLED_IMAGE
            ? VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    }

    /** Allocates user hardware against real device limits and fills the staging buffer with the initial bytes. */
    private void createUserResources() {
        if (resources == null) return;
        long stagingBytes = 0;
        int bufferSlot = 0;
        for (CustomRtResources.BufferSpec spec : resources.bufferSpecs()) {
            int usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT
                | (spec.kind() == SpirvReflection.DescriptorKind.STORAGE_BUFFER ? VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
            long aligned = (spec.size() + 3) & ~3L;
            userBuffers[bufferSlot] = memory.createBuffer("customrt_user_buffer" + spec.binding(), aligned, usage, false);
            bufferStagingOffset[bufferSlot] = (int) stagingBytes;
            bufferBytes[bufferSlot] = (int) spec.size();
            bufferDirty[bufferSlot] = true;
            stagingBytes += aligned;
            bufferSlot++;
        }
        for (CustomRtResources.TextureSpec spec : resources.textureSpecs()) {
            userTextures[resources.textureSpecs().indexOf(spec)] = memory.createImage("customrt_user_texture" + spec.binding(),
                spec.width(), spec.height(), VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
            int index = resources.textureSpecs().indexOf(spec);
            textureStagingOffset[index] = (int) stagingBytes;
            stagingBytes += spec.width() * spec.height() * 4L;
        }
        staging = memory.createBuffer("customrt_staging", Math.max(1, stagingBytes), VK_BUFFER_USAGE_TRANSFER_SRC_BIT, true);
        copyInitialContent();
    }

    private void copyInitialContent() {
        for (int i = 0; i < userBuffers.length; i++) {
            copyIntoStaging(bufferStagingOffset[i], resources.bufferContent(i));
            bufferDirty[i] = true;
        }
        for (int i = 0; i < userTextures.length; i++) {
            copyIntoStaging(textureStagingOffset[i], resources.textureRgba(i));
        }
        pushRefresh();
    }

    private void copyIntoStaging(int offset, byte[] data) {
        ByteBuffer target = stagingView();
        target.position(offset);
        target.put(data);
    }

    private ByteBuffer stagingView() {
        if (stagingView == null) {
            stagingView = org.lwjgl.system.MemoryUtil.memByteBuffer(staging.mapped, (int) staging.size).order(ByteOrder.nativeOrder());
        }
        return stagingView;
    }

    /**
     * Copies fresh user buffer bytes (and re-derives the push data) after {@link CustomRtResources#refresh} saw a
     * change. Runs with no command buffer open: the caller submitted queued work and this waits for the device, so an
     * in-flight copy of an earlier frame never races the CPU write.
     */
    void stageUser(CustomRtResources res) {
        int wait = vkDeviceWaitIdle(device);
        if (wait != VK_SUCCESS) throw new IllegalStateException("custom RT wait failed: VkResult " + wait);
        for (int i = 0; i < userBuffers.length; i++) {
            byte[] data = res.bufferContent(i);
            if (data.length > bufferBytes[i])
                throw new IllegalStateException("custom RT user buffer " + i + " grew to " + data.length
                    + " B but was created for " + bufferBytes[i] + " B; restart to pick up the larger file");
            copyIntoStaging(bufferStagingOffset[i], data);
            bufferBytes[i] = data.length;
            bufferDirty[i] = true;
        }
        // Textures are static: only their bootstrap content is uploaded once.
        pushRefresh();
    }

    private void pushRefresh() {
        if (!pushConstants) return;
        int capacity = Math.max(4, maxPush);
        if (pushData == null) pushData = org.lwjgl.system.MemoryUtil.memCalloc(capacity).order(ByteOrder.nativeOrder());
        byte[] content = resources.push(maxPush);
        if (content != null) {
            pushData.position(0);
            pushData.put(content, 0, Math.min(content.length, capacity));
        }
    }

    /** Forces the next {@link #prepare} to rewrite every descriptor. */
    void invalidate() {
        boundTlas = 0L;
        boundDepthView = -1;
        rasterSourceView = -1;
    }

    /**
     * (Re)creates the extent-dependent images and rewrites the descriptor set when anything it references changed. Called
     * with no command buffer open; waits for the device before touching a set that an earlier frame may still use.
     */
    void prepare(VulkanDevice host, WorldFrame frame, long tlas, RtMemory.Img depth) {
        var color = frame.color();
        boolean extentChanged = input == null || color.width() != width || color.height() != height || color.format() != colorFormat;
        // a raster frame's depth buffer becomes the ray distance guide when the shader reads depth and RT gave none
        WorldFrame.Depth raster = depth == null && usesDepth ? frame.depth() : null;
        long rasterView = raster != null ? raster.image().view() : 0L;
        boolean rasterChanged = rasterView != rasterSourceView || (raster != null && (rasterDistance == null || extentChanged));
        long depthView = depth != null ? depth.view : raster != null ? -2L : 0L;
        if (!extentChanged && !rasterChanged && tlas == boundTlas && depthView == boundDepthView) {
            rasterActive = raster != null;
            return;
        }
        host.createCommandEncoder().submit(); // queued references first, then wait: the set/images may be in flight
        int wait = vkDeviceWaitIdle(device);
        if (wait != VK_SUCCESS) throw new IllegalStateException("custom RT wait failed: VkResult " + wait);
        if (extentChanged) {
            checkFormats(color.format());
            if (input != null) memory.destroy(input);
            if (output != null) memory.destroy(output);
            input = null;
            output = null;
            input = memory.createImage("customrt_color", color.width(), color.height(), color.format(),
                VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
            destroyCapture();
            output = memory.createImage("customrt_output", color.width(), color.height(), OUTPUT_FORMAT,
                VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT);
            for (int i = 0; i < chain.size(); i++) {
                if (chainImages[i] != null) memory.destroy(chainImages[i]);
                int s = Math.max(1, chain.get(i).scale());
                chainImages[i] = memory.createImage("customrt_pass" + chain.get(i).binding(), Math.max(1, color.width() / s),
                    Math.max(1, color.height() / s), OUTPUT_FORMAT, VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT
                        | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
            }
            if (usesHistory) {
                if (history != null) memory.destroy(history);
                history = memory.createImage("customrt_history", color.width(), color.height(), OUTPUT_FORMAT,
                    VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT);
            }
            imagesInitialized = false;
            width = color.width();
            height = color.height();
            colorFormat = color.format();
        }
        long guide = depth != null ? depth.view : 0L;
        if (raster != null) {
            prepareRasterDepth(raster, color.width(), color.height());
            guide = rasterDistance.view;
        }
        rasterActive = raster != null;
        rasterSourceView = rasterView;
        depthBound = guide != 0L;
        boundDepthGuide = guide;
        writeDescriptors();
        boundTlas = tlas;
        boundDepthView = depthView;
    }

    private long boundDepthGuide;

    /** Creates the raster depth pass once, (re)creates its r32f target at the frame size and points its set at the source. */
    private void prepareRasterDepth(WorldFrame.Depth raster, int w, int h) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            if (rasterPipeline == 0) {
                var lb = VkDescriptorSetLayoutBinding.calloc(3, stack);
                lb.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                lb.get(1).binding(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                lb.get(2).binding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
                check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(lb), null, handle), "raster depth layout");
                rasterSetLayout = handle.get(0);
                var range = VkPushConstantRange.calloc(1, stack);
                range.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).offset(0).size(16);
                check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(rasterSetLayout)).pPushConstantRanges(range), null, handle), "raster depth pipeline layout");
                rasterPipelineLayout = handle.get(0);
                ByteBuffer code;
                try {
                    code = io.github.andrexarlay.vulkancompat.shaderhost.glsl.SpirvCompiler.compile(RASTER_DEPTH_GLSL,
                        org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader, "mosaic-raster-depth.comp");
                } catch (io.github.andrexarlay.vulkancompat.shaderhost.glsl.SpirvCompiler.SpirvCompileException e) {
                    throw new IllegalStateException("raster depth pass does not compile: " + e.getMessage(), e);
                }
                check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, handle), "raster depth module");
                long module = handle.get(0);
                try {
                    var info = VkComputePipelineCreateInfo.calloc(1, stack);
                    info.get(0).sType$Default().layout(rasterPipelineLayout);
                    info.get(0).stage().sType$Default().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main"));
                    check(vkCreateComputePipelines(device, VK_NULL_HANDLE, info, null, handle), "raster depth pipeline");
                    rasterPipeline = handle.get(0);
                } finally {
                    vkDestroyShaderModule(device, module, null);
                }
                var sizes = VkDescriptorPoolSize.calloc(3, stack);
                sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
                sizes.get(1).type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1);
                sizes.get(2).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1);
                check(vkCreateDescriptorPool(device, VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1).pPoolSizes(sizes), null, handle),
                    "raster depth pool");
                rasterPool = handle.get(0);
                check(vkAllocateDescriptorSets(device, VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(rasterPool)
                    .pSetLayouts(stack.longs(rasterSetLayout)), handle), "raster depth set");
                rasterSet = handle.get(0);
            }
            if (rasterDistance == null || rasterDistance.width != w || rasterDistance.height != h) {
                if (rasterDistance != null) memory.destroy(rasterDistance);
                rasterDistance = memory.createImage("customrt_raster_distance", w, h, VK_FORMAT_R32_SFLOAT,
                    VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT);
                rasterInitialized = false;
            }
            var images = VkDescriptorImageInfo.calloc(2, stack);
            images.get(0).sampler(sampler).imageView(raster.image().view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            images.get(1).imageView(rasterDistance.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            var ubo = VkDescriptorBufferInfo.calloc(1, stack);
            ubo.get(0).buffer(frameUbo.handle).offset(0).range(FRAME_UBO_BYTES);
            var writes = VkWriteDescriptorSet.calloc(3, stack);
            writes.get(0).sType$Default().dstSet(rasterSet).dstBinding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1).pImageInfo(images.slice(0, 1));
            writes.get(1).sType$Default().dstSet(rasterSet).dstBinding(1).descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                .descriptorCount(1).pBufferInfo(ubo);
            writes.get(2).sType$Default().dstSet(rasterSet).dstBinding(2).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
                .descriptorCount(1).pImageInfo(images.slice(1, 1));
            vkUpdateDescriptorSets(device, writes, null);
        }
    }

    private void recordRasterDepth(VkCommandBuffer cmd, MemoryStack stack) {
        if (!rasterActive) return;
        if (!rasterInitialized) {
            VkBarriers.transition(cmd, rasterDistance.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
            rasterInitialized = true;
        }
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, rasterPipeline);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, rasterPipelineLayout, 0, stack.longs(rasterSet), null);
        ByteBuffer map = stack.calloc(16).order(ByteOrder.nativeOrder());
        map.putFloat(0, depthScale).putFloat(4, depthBias);
        vkCmdPushConstants(cmd, rasterPipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, map);
        vkCmdDispatch(cmd, (rasterDistance.width + 7) / 8, (rasterDistance.height + 7) / 8, 1);
        VkBarriers.fullMemoryBarrier(cmd);
    }

    private void checkFormats(int colorFormat) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var props = VkFormatProperties.calloc(stack);
            vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(), colorFormat, props);
            int colorNeeds = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT;
            if ((props.optimalTilingFeatures() & colorNeeds) != colorNeeds)
                throw new IllegalStateException("world color format " + colorFormat + " cannot be sampled and blitted into");
            vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(), OUTPUT_FORMAT, props);
            int outNeeds = VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT | VK_FORMAT_FEATURE_BLIT_SRC_BIT;
            if ((props.optimalTilingFeatures() & outNeeds) != outNeeds)
                throw new IllegalStateException("RGBA16F output cannot be a storage image and blit source on this device");
        }
    }

    private void writeDescriptors() {
        writeSet(set, output.view);
        for (int i = 0; i < chain.size(); i++) writeSet(chainSets[i], chainImages[i].view);
    }

    /**
     * Every descriptor of one pass's set: the fixed contract with {@code outputView} at binding 3, the pack's user
     * resources, and the host's world volume, weather and sky, previous frame and Buffer pass images.
     */
    private void writeSet(long dst, long outputView) {
        List<CustomRtResources.BufferSpec> bufferSpecs = resources == null ? List.of() : resources.bufferSpecs();
        List<CustomRtResources.TextureSpec> textureSpecs = resources == null ? List.of() : resources.textureSpecs();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var bufferInfos = VkDescriptorBufferInfo.calloc(5 + bufferSpecs.size(), stack);
            bufferInfos.get(0).buffer(frameUbo.handle).offset(0).range(FRAME_UBO_BYTES);
            for (int i = 0; i < bufferSpecs.size(); i++) {
                bufferInfos.get(1 + i).buffer(userBuffers[i].handle).offset(0).range(bufferBytes[i]);
            }
            int worldInfoSlot = 1 + bufferSpecs.size(), infoSlot = worldInfoSlot + 1;
            if (usesWorld) bufferInfos.get(worldInfoSlot).buffer(worldBuffer.handle).offset(0)
                .range(worldBytes);
            if (usesInfo) bufferInfos.get(infoSlot).buffer(infoUbo.handle).offset(0).range(WORLD_INFO_BYTES);
            int prevSlot = infoSlot + 1;
            if (usesPrev) bufferInfos.get(prevSlot).buffer(prevUbo.handle).offset(0).range(PREV_FRAME_BYTES);
            int heightSlot = prevSlot + 1;
            if (usesHeight) bufferInfos.get(heightSlot).buffer(heightBuffer.handle).offset(0).range(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.BYTES);

            var imageInfos = VkDescriptorImageInfo.calloc(4 + textureSpecs.size() + chain.size(), stack);
            imageInfos.get(0).sampler(sampler).imageView(input.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            imageInfos.get(1).imageView(outputView).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            // Without a depth guide the slot holds the color copy; BedrayFrame.depthInfo.z = 0 tells the shader not to read it.
            imageInfos.get(2).sampler(sampler).imageView(depthBound ? boundDepthGuide : input.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            if (usesHistory) imageInfos.get(3).sampler(linearSampler).imageView(history.view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            for (int i = 0; i < textureSpecs.size(); i++) {
                imageInfos.get(4 + i).sampler(sampler).imageView(userTextures[i].view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            }
            int passSlot = 4 + textureSpecs.size();
            for (int i = 0; i < chain.size(); i++) {
                imageInfos.get(passSlot + i).sampler(linearSampler).imageView(chainImages[i].view).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            }

            int count = 5 + bufferSpecs.size() + textureSpecs.size() + (usesWorld ? 1 : 0) + (usesInfo ? 1 : 0) + (usesPrev ? 1 : 0) + (usesHeight ? 1 : 0)
                + (usesHistory ? 1 : 0) + chain.size();
            var writes = VkWriteDescriptorSet.calloc(count, stack);
            var as = VkWriteDescriptorSetAccelerationStructureKHR.calloc(stack).sType$Default()
                .pAccelerationStructures(stack.longs(boundTlas));
            writes.get(0).sType$Default().pNext(as.address()).dstSet(dst).dstBinding(CustomRtStage.B_SCENE)
                .descriptorType(KHRAccelerationStructure.VK_DESCRIPTOR_TYPE_ACCELERATION_STRUCTURE_KHR).descriptorCount(1);
            writes.get(1).sType$Default().dstSet(dst).dstBinding(CustomRtStage.B_FRAME)
                .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).pBufferInfo(bufferInfos.slice(0, 1));
            writes.get(2).sType$Default().dstSet(dst).dstBinding(CustomRtStage.B_COLOR)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(imageInfos.slice(0, 1));
            writes.get(3).sType$Default().dstSet(dst).dstBinding(CustomRtStage.B_OUTPUT)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(1).pImageInfo(imageInfos.slice(1, 1));
            writes.get(4).sType$Default().dstSet(dst).dstBinding(CustomRtStage.B_DEPTH)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(imageInfos.slice(2, 1));
            int w = 5;
            for (int i = 0; i < bufferSpecs.size(); i++) {
                writes.get(w++).sType$Default().dstSet(dst).dstBinding(bufferSpecs.get(i).binding())
                    .descriptorType(bufferType(bufferSpecs.get(i).kind())).descriptorCount(1).pBufferInfo(bufferInfos.slice(1 + i, 1));
            }
            for (int i = 0; i < textureSpecs.size(); i++) {
                writes.get(w++).sType$Default().dstSet(dst).dstBinding(textureSpecs.get(i).binding())
                    .descriptorType(textureType(textureSpecs.get(i).kind())).descriptorCount(1).pImageInfo(imageInfos.slice(4 + i, 1));
            }
            if (usesWorld) writes.get(w++).sType$Default().dstSet(dst)
                .dstBinding(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(bufferInfos.slice(worldInfoSlot, 1));
            if (usesInfo) writes.get(w++).sType$Default().dstSet(dst).dstBinding(WORLD_INFO_BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).pBufferInfo(bufferInfos.slice(infoSlot, 1));
            if (usesHeight) writes.get(w++).sType$Default().dstSet(dst).dstBinding(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1).pBufferInfo(bufferInfos.slice(heightSlot, 1));
            if (usesPrev) writes.get(w++).sType$Default().dstSet(dst).dstBinding(PREV_FRAME_BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).descriptorCount(1).pBufferInfo(bufferInfos.slice(prevSlot, 1));
            if (usesHistory) writes.get(w++).sType$Default().dstSet(dst).dstBinding(HISTORY_BINDING)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(imageInfos.slice(3, 1));
            for (int i = 0; i < chain.size(); i++) {
                writes.get(w++).sType$Default().dstSet(dst).dstBinding(chain.get(i).binding())
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1).pImageInfo(imageInfos.slice(passSlot + i, 1));
            }
            vkUpdateDescriptorSets(device, withoutTlas(writes, usesTlas), null);
        }
    }

    /** Drops the acceleration-structure write when the shader has no TLAS binding (writes index 0 is that write). */
    private static VkWriteDescriptorSet.Buffer withoutTlas(VkWriteDescriptorSet.Buffer writes, boolean keep) {
        return keep ? writes : writes.slice(1, writes.remaining() - 1);
    }

    /** Records UBO update, user uploads, color copy, dispatch and the blit back into the world color. */
    void record(VkCommandBuffer cmd, WorldFrame frame) { record(cmd, frame, null); }

    /** Header every frame (the camera moves), cells only when the volume changed, in 64 KiB update chunks. */
    private void recordWorldUpload(VkCommandBuffer cmd, WorldFrame.Camera camera,
                                   io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.Volume volume) {
        if (!usesWorld) return;
        int header = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.HEADER_BYTES;
        if (volume != null && volume.bytes() != worldBytes) volume = null; // resized in settings: the next executor takes it
        int cellsBytes = worldBytes - header;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer h = stack.calloc(header);
            if (volume != null) volume.writeHeader(h, camera.x(), camera.y(), camera.z());
            vkCmdUpdateBuffer(cmd, worldBuffer.handle, 0, h); // zeros (invalid) when no volume yet
        }
        if (volume != null && volume.version() != worldVersion) {
            ByteBuffer cells = org.lwjgl.system.MemoryUtil.memAlloc(cellsBytes);
            try {
                volume.writeCells(cells, 0);
                for (int off = 0; off < cellsBytes; off += 65536) {
                    int len = Math.min(65536, cellsBytes - off);
                    cells.limit(off + len).position(off);
                    vkCmdUpdateBuffer(cmd, worldBuffer.handle, header + off, cells.slice());
                    cells.clear();
                }
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(cells);
            }
            worldVersion = volume.version();
        }
        VkBarriers.fullMemoryBarrier(cmd);
    }

    /** Header every frame (camera-relative origin), columns when the field changed, in 64 KiB update chunks. */
    private void recordHeightUpload(VkCommandBuffer cmd, WorldFrame.Camera camera) {
        if (!usesHeight) return;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            ByteBuffer h = stack.calloc(io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.HEADER_BYTES);
            if (heightField != null) heightField.writeHeader(h, camera.x(), camera.y(), camera.z());
            vkCmdUpdateBuffer(cmd, heightBuffer.handle, 0, h); // zeros (invalid) before the first field
        }
        if (heightField != null && heightField.version() != heightVersion) {
            int bytes = io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.COLUMNS * 2;
            ByteBuffer cols = org.lwjgl.system.MemoryUtil.memAlloc(bytes);
            try {
                heightField.writeColumns(cols, 0);
                for (int off = 0; off < bytes; off += 65536) {
                    int len = Math.min(65536, bytes - off);
                    cols.limit(off + len).position(off);
                    vkCmdUpdateBuffer(cmd, heightBuffer.handle, io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicHeight.HEADER_BYTES + off, cols.slice());
                    cols.clear();
                }
            } finally {
                org.lwjgl.system.MemoryUtil.memFree(cols);
            }
            heightVersion = heightField.version();
        }
        VkBarriers.fullMemoryBarrier(cmd);
    }

    void record(VkCommandBuffer cmd, WorldFrame frame,
                io.github.andrexarlay.vulkancompat.shaderhost.mosaic.MosaicWorld.Volume volume) {
        updateTiming();
        var color = frame.color();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (!imagesInitialized) {
                VkBarriers.transition(cmd, input.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                VkBarriers.transition(cmd, output.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                for (RtMemory.Img img : chainImages) {
                    VkBarriers.transition(cmd, img.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                    // buffers are kept between frames (history copies, Buffer last frame): start from black, not garbage
                    var r0 = org.lwjgl.vulkan.VkImageSubresourceRange.calloc(1, stack);
                    r0.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdClearColorImage(cmd, img.image, VK_IMAGE_LAYOUT_GENERAL, org.lwjgl.vulkan.VkClearColorValue.calloc(stack), r0);
                }
                if (chainImages.length > 0) VkBarriers.fullMemoryBarrier(cmd);
                if (history != null) {
                    // the first frame's "previous frame" is black, as in the studio's preview
                    VkBarriers.transition(cmd, history.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                    var range = org.lwjgl.vulkan.VkImageSubresourceRange.calloc(1, stack);
                    range.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
                    vkCmdClearColorImage(cmd, history.image, VK_IMAGE_LAYOUT_GENERAL, org.lwjgl.vulkan.VkClearColorValue.calloc(stack), range);
                    VkBarriers.fullMemoryBarrier(cmd);
                }
                imagesInitialized = true;
            }
            ByteBuffer ubo = stack.calloc(FRAME_UBO_BYTES).order(ByteOrder.nativeOrder());
            fillFrame(ubo, frame.camera(), color.width(), color.height());
            vkCmdUpdateBuffer(cmd, frameUbo.handle, 0, ubo);
            if (usesPrev) {
                // last frame's camera (this frame's on the first one: no motion), then remember this frame's for the next
                if (prevBlock == null) {
                    prevBlock = org.lwjgl.system.MemoryUtil.memCalloc(PREV_FRAME_BYTES).order(ByteOrder.nativeOrder());
                    copyCamera(ubo, prevBlock);
                }
                vkCmdUpdateBuffer(cmd, prevUbo.handle, 0, prevBlock);
                copyCamera(ubo, prevBlock);
            }

            recordUserUploads(cmd);
            recordWorldUpload(cmd, frame.camera(), volume);
            recordHeightUpload(cmd, frame.camera());
            if (usesInfo) {
                ByteBuffer info = stack.calloc(WORLD_INFO_BYTES).order(ByteOrder.nativeOrder());
                for (int i = 0; i < 16; i++) info.putFloat(i * 4, worldInfo[i]);
                vkCmdUpdateBuffer(cmd, infoUbo.handle, 0, info);
            }

            var copy = VkImageCopy.calloc(1, stack);
            copy.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).extent().set(color.width(), color.height(), 1);
            vkCmdCopyImage(cmd, color.image(), VK_IMAGE_LAYOUT_GENERAL, input.image, VK_IMAGE_LAYOUT_GENERAL, copy);
            VkBarriers.fullMemoryBarrier(cmd);

            recordRasterDepth(cmd, stack);
            long pool = timingBegin(cmd, stack);
            int stamp = 1;
            // Buffer passes in plan order (each reads only passes before it), then the final image
            for (int i = 0; i < chain.size(); i++) {
                if (chain.get(i).after()) continue;
                int[] ls = chain.get(i).compiled().module().localSize();
                dispatch(cmd, stack, chainPipelines[i], chainSets[i], ls, chainImages[i].width, chainImages[i].height);
                VkBarriers.fullMemoryBarrier(cmd);
                if (pool != 0) vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, stamp++);
            }
            dispatch(cmd, stack, pipeline, set, localSize, color.width(), color.height());
            VkBarriers.fullMemoryBarrier(cmd);
            if (pool != 0) vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, stamp++);
            // history copies for the next frame (Accumulate, Buffer last frame): after everything that reads them
            for (int i = 0; i < chain.size(); i++) {
                if (!chain.get(i).after()) continue;
                int[] ls = chain.get(i).compiled().module().localSize();
                dispatch(cmd, stack, chainPipelines[i], chainSets[i], ls, chainImages[i].width, chainImages[i].height);
                VkBarriers.fullMemoryBarrier(cmd);
                if (pool != 0) vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, stamp++);
            }
            if (history != null) {
                // the final image is the next frame's "previous frame" (binding 19)
                var keep = VkImageCopy.calloc(1, stack);
                keep.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                keep.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                keep.get(0).extent().set(color.width(), color.height(), 1);
                vkCmdCopyImage(cmd, output.image, VK_IMAGE_LAYOUT_GENERAL, history.image, VK_IMAGE_LAYOUT_GENERAL, keep);
            }

            var blit = VkImageBlit.calloc(1, stack);
            blit.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.get(0).srcOffsets(1).set(color.width(), color.height(), 1);
            blit.get(0).dstOffsets(1).set(color.width(), color.height(), 1);
            vkCmdBlitImage(cmd, output.image, VK_IMAGE_LAYOUT_GENERAL, color.image(), VK_IMAGE_LAYOUT_GENERAL, blit, VK_FILTER_NEAREST);
            if (captureRequested) recordCapture(cmd, stack);
        }
    }

    /**
     * Picks this frame's timestamp pool: reads the timings it held from a few frames ago (when ready; never waits),
     * resets it and writes the start stamp. 0 when timestamps are unavailable.
     */
    private long timingBegin(VkCommandBuffer cmd, MemoryStack stack) {
        if (!(timestampPeriod > 0f)) return 0L;
        int slot = timingFrame++ % TIMING_RING, count = chain.size() + 2;
        if (timingPools[slot] == 0L) {
            var lp = stack.mallocLong(1);
            if (vkCreateQueryPool(device, org.lwjgl.vulkan.VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(count), null, lp) != VK_SUCCESS) {
                timestampPeriod = 0f;
                return 0L;
            }
            timingPools[slot] = lp.get(0);
        } else if (timingUsed[slot]) {
            var ts = stack.mallocLong(count);
            if (vkGetQueryPoolResults(device, timingPools[slot], 0, count, ts, 8, VK_QUERY_RESULT_64_BIT) == VK_SUCCESS) {
                double[] prev = passMs, now = new double[count - 1];
                for (int q = 1; q < count; q++) {
                    double ms = Math.max(0, ts.get(q) - ts.get(q - 1)) * timestampPeriod / 1.0e6;
                    now[q - 1] = prev == null || prev.length != now.length ? ms : prev[q - 1] * 0.9 + ms * 0.1;
                }
                passMs = now;
            }
        }
        vkCmdResetQueryPool(cmd, timingPools[slot], 0, count);
        vkCmdWriteTimestamp(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, timingPools[slot], 0);
        timingUsed[slot] = true;
        return timingPools[slot];
    }

    /** The profile for F3: total GPU ms and the most expensive passes. */
    String timingLine() {
        double[] ms = passMs;
        if (ms == null) return null;
        double total = 0;
        Integer[] order = new Integer[ms.length];
        for (int i = 0; i < ms.length; i++) {
            total += ms[i];
            order[i] = i;
        }
        java.util.Arrays.sort(order, (x, y) -> Double.compare(ms[y], ms[x]));
        StringBuilder sb = new StringBuilder(String.format(java.util.Locale.ROOT, "[CUSTOM-RT] gpu=%.2fms", total));
        for (int k = 0; k < Math.min(5, order.length); k++) {
            int i = order[k];
            String label = i < passLabels.size() ? passLabels.get(i) : "pass" + i;
            sb.append(String.format(java.util.Locale.ROOT, " %s=%.2f", label, ms[i]));
        }
        return sb.toString();
    }

    private void dispatch(VkCommandBuffer cmd, MemoryStack stack, long pipe, long descriptors, int[] ls, int w, int h) {
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipe);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, stack.longs(descriptors), null);
        if (pushData != null) vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, pushData);
        vkCmdDispatch(cmd, (w + ls[0] - 1) / ls[0], (h + ls[1] - 1) / ls[1], 1);
    }

    /** Polls completed readback and prepares the next capture outside command recording. */
    void prepareCapture(boolean requested) {
        captureRequested = false;
        if (!requested) return;
        if (capFence != null) {
            if (!capFence.awaitCompletion(0L)) return;
            capFence.close();
            capFence = null;
            StudioLink.deliver(capW, capH, org.lwjgl.system.MemoryUtil.memByteBuffer(capRead.mapped, (int) capRead.size));
        }
        if (capBefore != null && capW != Math.min(StudioLink.MAX_WIDTH, width)) destroyCapture(); // the studio changed the size
        if (capBefore == null) {
            capW = Math.min(StudioLink.MAX_WIDTH, width);
            capH = Math.max(1, Math.round(capW * (height / (float) width)));
            try {
                capBefore = memory.createTransferImage("customrt_cap_before", capW, capH, VK_FORMAT_R8G8B8A8_UNORM);
                capAfter = memory.createTransferImage("customrt_cap_after", capW, capH, VK_FORMAT_R8G8B8A8_UNORM);
                capRead = memory.createBuffer("customrt_cap_read", (long) capW * capH * 8, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);
            } catch (RuntimeException | LinkageError e) {
                destroyCapture();
                throw e;
            }
        }
        captureRequested = true;
    }

    /** Associates the queued command buffer with the submission that owns the readback. */
    void markCaptureQueued(VulkanCommandEncoder encoder) {
        if (captureRequested) capFence = encoder.createFence();
    }

    /** Shrinks before and after into RGBA8 with top-down rows and copies both into the host-visible buffer. */
    private void recordCapture(VkCommandBuffer cmd, MemoryStack stack) {
        if (!capInitialized) {
            VkBarriers.transition(cmd, capBefore.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
            VkBarriers.transition(cmd, capAfter.image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
            capInitialized = true;
        }
        VkBarriers.fullMemoryBarrier(cmd);
        for (int i = 0; i < 2; i++) {
            var b = VkImageBlit.calloc(1, stack);
            b.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            b.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            b.get(0).srcOffsets(1).set(width, height, 1);
            // the world target is bottom-up (GL origin): flip into top-down rows for the PNG
            b.get(0).dstOffsets(0).set(0, capH, 0);
            b.get(0).dstOffsets(1).set(capW, 0, 1);
            vkCmdBlitImage(cmd, (i == 0 ? input : output).image, VK_IMAGE_LAYOUT_GENERAL, (i == 0 ? capBefore : capAfter).image,
                VK_IMAGE_LAYOUT_GENERAL, b, VK_FILTER_NEAREST); // NEAREST: every blittable format supports it
        }
        VkBarriers.fullMemoryBarrier(cmd);
        for (int i = 0; i < 2; i++) {
            var region = VkBufferImageCopy.calloc(1, stack);
            region.get(0).bufferOffset((long) i * capW * capH * 4);
            region.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.get(0).imageExtent().set(capW, capH, 1);
            vkCmdCopyImageToBuffer(cmd, (i == 0 ? capBefore : capAfter).image, VK_IMAGE_LAYOUT_GENERAL, capRead.handle, region);
        }
        var barrier = VkBufferMemoryBarrier.calloc(1, stack);
        barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .buffer(capRead.handle).offset(0).size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, barrier, null);
    }

    private void destroyCapture() {
        if (capFence != null) capFence.close();
        capFence = null;
        if (capBefore != null) memory.destroy(capBefore);
        if (capAfter != null) memory.destroy(capAfter);
        if (capRead != null) memory.destroy(capRead);
        capBefore = capAfter = null;
        capRead = null;
        capInitialized = false;
    }

    /** Staging-to-buffer copies for changed user buffers, then the one-time texture upload from the same staging. */
    private void recordUserUploads(VkCommandBuffer cmd) {
        boolean copied = false;
        for (int i = 0; i < userBuffers.length; i++) {
            if (!bufferDirty[i]) continue;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                var copy = VkBufferCopy.calloc(1, stack);
                copy.srcOffset(bufferStagingOffset[i]).dstOffset(0).size(bufferBytes[i]);
                vkCmdCopyBuffer(cmd, staging.handle, userBuffers[i].handle, copy);
            }
            bufferDirty[i] = false;
            copied = true;
        }
        if (copied) VkBarriers.fullMemoryBarrier(cmd);
        for (int i = 0; i < userTextures.length; i++) {
            if (texturesUploaded) break;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBarriers.transition(cmd, userTextures[i].image, VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_GENERAL);
                var copy = VkBufferImageCopy.calloc(1, stack);
                copy.get(0).bufferOffset(textureStagingOffset[i]);
                copy.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
                copy.get(0).imageExtent().set(userTextures[i].width, userTextures[i].height, 1);
                vkCmdCopyBufferToImage(cmd, staging.handle, userTextures[i].image, VK_IMAGE_LAYOUT_GENERAL, copy);
            }
        }
        if (!texturesUploaded && userTextures.length > 0) {
            VkBarriers.fullMemoryBarrier(cmd);
            texturesUploaded = true;
        }
    }

    /** BedrayFrame projection (0), model-view (128) and camera position (256) into BedrayPrevFrame's 0 / 64 / 128. */
    private static void copyCamera(ByteBuffer frameBlock, ByteBuffer prev) {
        for (int i = 0; i < 64; i += 4) {
            prev.putFloat(i, frameBlock.getFloat(i));
            prev.putFloat(64 + i, frameBlock.getFloat(128 + i));
        }
        for (int i = 0; i < 16; i += 4) prev.putFloat(128 + i, frameBlock.getFloat(256 + i));
    }

    /** std140 BedrayFrame block; offsets documented in docs/CUSTOM_RT_SHADERS.md. */
    private void fillFrame(ByteBuffer b, WorldFrame.Camera camera, int w, int h) {
        camera.projection().get(0, b);
        camera.inverseProjection().get(64, b);
        camera.modelView().get(128, b);
        camera.inverseModelView().get(192, b);
        b.putFloat(256, (float) camera.x()).putFloat(260, (float) camera.y()).putFloat(264, (float) camera.z()).putFloat(268, 0f);
        b.putFloat(272, w).putFloat(276, h).putFloat(280, 1f / w).putFloat(284, 1f / h);
        b.putFloat(288, timeCounter).putFloat(292, frameTime).putFloat(296, frameCounter).putFloat(300, timeOfDay);
        b.putFloat(304, camera.near()).putFloat(308, camera.far()).putFloat(312, depthBound ? 1f : 0f).putFloat(316, 0f);
    }

    private void updateTiming() {
        long now = System.nanoTime();
        if (lastNanos != 0) frameTime = Math.max(1e-4f, Math.min(1f, (now - lastNanos) / 1e9f));
        lastNanos = now;
        timeCounter = (timeCounter + frameTime) % 3600f;
        frameCounter = (frameCounter + 1) % 720720;
    }

    @Override
    public void close() {
        for (int i = 0; i < TIMING_RING; i++) {
            if (timingPools[i] != 0L) vkDestroyQueryPool(device, timingPools[i], null);
            timingPools[i] = 0L;
        }
        for (int i = 0; i < userBuffers.length; i++) {
            if (userBuffers[i] != null) {
                memory.destroy(userBuffers[i]);
                userBuffers[i] = null;
            }
        }
        for (int i = 0; i < userTextures.length; i++) {
            if (userTextures[i] != null) {
                memory.destroy(userTextures[i]);
                userTextures[i] = null;
            }
        }
        if (staging != null) memory.destroy(staging);
        staging = null;
        stagingView = null;
        if (pushData != null) {
            org.lwjgl.system.MemoryUtil.memFree(pushData);
            pushData = null;
        }
        if (input != null) memory.destroy(input);
        if (output != null) memory.destroy(output);
        if (frameUbo != null) memory.destroy(frameUbo);
        if (worldBuffer != null) memory.destroy(worldBuffer);
        worldBuffer = null;
        for (int i = 0; i < chainImages.length; i++) {
            if (chainImages[i] != null) memory.destroy(chainImages[i]);
            chainImages[i] = null;
            if (chainPipelines[i] != 0) vkDestroyPipeline(device, chainPipelines[i], null);
            chainPipelines[i] = 0;
        }
        if (history != null) memory.destroy(history);
        if (infoUbo != null) memory.destroy(infoUbo);
        if (heightBuffer != null) memory.destroy(heightBuffer);
        heightBuffer = null;
        if (prevUbo != null) memory.destroy(prevUbo);
        prevUbo = null;
        if (prevBlock != null) org.lwjgl.system.MemoryUtil.memFree(prevBlock);
        prevBlock = null;
        history = null;
        infoUbo = null;
        if (rasterDistance != null) memory.destroy(rasterDistance);
        rasterDistance = null;
        if (rasterPool != 0) vkDestroyDescriptorPool(device, rasterPool, null);
        if (rasterPipeline != 0) vkDestroyPipeline(device, rasterPipeline, null);
        if (rasterPipelineLayout != 0) vkDestroyPipelineLayout(device, rasterPipelineLayout, null);
        if (rasterSetLayout != 0) vkDestroyDescriptorSetLayout(device, rasterSetLayout, null);
        rasterPool = rasterPipeline = rasterPipelineLayout = rasterSetLayout = rasterSet = 0;
        if (linearSampler != 0) vkDestroySampler(device, linearSampler, null);
        linearSampler = 0;
        destroyCapture();
        input = output = null;
        frameUbo = null;
        if (pool != 0) vkDestroyDescriptorPool(device, pool, null);
        if (pipeline != 0) vkDestroyPipeline(device, pipeline, null);
        if (pipelineLayout != 0) vkDestroyPipelineLayout(device, pipelineLayout, null);
        if (setLayout != 0) vkDestroyDescriptorSetLayout(device, setLayout, null);
        if (sampler != 0) vkDestroySampler(device, sampler, null);
        pool = pipeline = pipelineLayout = setLayout = sampler = set = 0;
        memory.close();
    }

    private static void check(int result, String what) {
        if (result != VK_SUCCESS) throw new IllegalStateException("custom RT " + what + " failed: VkResult " + result);
    }
}
