package io.github.andrexarlay.vulkancompat.rtx.debug;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.api.device.GpuDevice;
import io.github.andrexarlay.vulkanbridge.api.VulkanBridge;
import io.github.andrexarlay.vulkancompat.mixin.debug.VulkanQueryPoolAccessor;
import io.github.andrexarlay.vulkancompat.rtx.raytracing.VulkanCapabilityChecker;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.LongBuffer;

/**
 * Per-frame GPU and CPU timing of the stages of a frame (F3 block and {@code [VKB-PERF]} log lines). Render thread only.
 *
 * <p>GPU: engine timestamp queries. {@code GpuDevice.createTimestampQueryPool(int)} and
 * {@code CommandEncoder.writeTimestamp(GpuQueryPool, int)} (javap -p libs/minecraft-26.3-client.jar; the Vulkan backend
 * records {@code vkCmdWriteTimestamp2KHR} into the engine's current frame command buffer after a host
 * {@code vkResetQueryPool} of that query, decompiled {@code VulkanCommandEncoder.writeTimestamp}). Because the stamps go into
 * the engine command stream, they are ordered with the engine's own work and with the transient command buffers we splice in
 * with {@code VulkanCommandEncoder.execute} (RT, upscaler): {@code execute} ends the current engine buffer and appends ours to
 * the same {@code vkQueueSubmit2} (decompiled {@code VulkanCommandEncoder.execute}). One submit per frame
 * ({@code Minecraft.renderFrame}: gameRenderer.render -> blitFromTexture -> submit -> present).
 *
 * <p>Each of the {@link #RING} frame slots owns a query pool. The slot about to be reused belongs to the frame
 * {@link #RING} frames back, which is complete (the engine waits for submit n-2 in {@code VulkanCommandEncoder.submit}).
 * Its raw {@code VkQueryPool} is read with {@code vkGetQueryPoolResults} without waiting into a
 * preallocated buffer (handle through {@link VulkanQueryPoolAccessor}, {@code protected long vkQueryPool()} of
 * {@code VulkanQueryPool}, javap). Averages are published every {@link #WINDOW_NS} ns.
 */
public final class PerfMonitor {
    private static final Logger LOGGER = LoggerFactory.getLogger("VKB-PERF");

    /** Stamp points of a frame, in submission order. */
    public enum Mark {
        /** Head of Minecraft.renderFrame: the first command of the frame's command buffer (diagnostic, no segment uses it). */
        CMD_START,
        /** Head of GameRenderer.render(). */
        FRAME_BEGIN,
        /** Right before GameRenderer.renderLevel() (after the main target clear and the lightmap). */
        WORLD_BEGIN,
        /** Head of render3dHud: world raster (sky, terrain, entities, particles, weather, clouds) is recorded. */
        RASTER_END,
        /** After our RT pass (BLAS/TLAS update + ray dispatch), still at the head of render3dHud. */
        RT_END,
        /** After applyPostEffects: hand, entity outline, post chain. */
        POST_END,
        /** After our upscale (bilinear blit, or velocity + XeSS/DLSS + copy). */
        UPSCALE_END,
        /** Return of GameRenderer.render(): GUI recorded (our hook runs before other mods' render-end hooks, priority 500). */
        GUI_END,
        /** After GameRenderer.render() in Minecraft.renderFrame: render-end hooks of other mods (Bedray Core GL layer). */
        RENDER_END,
        /** Before the frame submit: swapchain blit recorded. */
        FRAME_END
    }

    /** Measured intervals. GPU and CPU use the same marks. */
    public enum Segment {
        PRE(Mark.FRAME_BEGIN, Mark.WORLD_BEGIN),
        WORLD(Mark.WORLD_BEGIN, Mark.RASTER_END),
        RT(Mark.RASTER_END, Mark.RT_END),
        POST(Mark.RT_END, Mark.POST_END),
        UPSCALE(Mark.POST_END, Mark.UPSCALE_END),
        /** From UPSCALE_END, or from FRAME_BEGIN when no world was rendered. */
        GUI(Mark.UPSCALE_END, Mark.GUI_END),
        HOOKS(Mark.GUI_END, Mark.RENDER_END),
        BLIT(Mark.RENDER_END, Mark.FRAME_END),
        TOTAL(Mark.FRAME_BEGIN, Mark.FRAME_END);

        final Mark from;
        final Mark to;

        Segment(Mark from, Mark to) {
            this.from = from;
            this.to = to;
        }
    }

    public static final int RING = 4;
    public static final long WINDOW_NS = 500_000_000L;
    private static final int MARKS = Mark.values().length;
    private static final int SEGS = Segment.values().length;
    private static final Mark[] MARK_VALUES = Mark.values();
    private static final Segment[] SEG_VALUES = Segment.values();

    // ---- GPU state ----
    private static final GpuQueryPool[] pools = new GpuQueryPool[RING];
    private static final long[] vkPools = new long[RING];
    private static VkDevice vkDevice;
    private static float timestampPeriodNs;
    private static LongBuffer results;
    private static final boolean[] written = new boolean[RING * MARKS];
    private static long frameIndex;
    private static int slot;
    private static final long[] slotFrames = new long[RING];
    private static boolean gpuUnavailableLogged;
    private static String gpuUnavailableReason;

    // ---- CPU state of the current frame ----
    private static final long[] cpuNs = new long[MARKS];
    private static final boolean[] cpuWritten = new boolean[MARKS];
    private static final double[] cpuSamples = new double[SEGS];
    private static long lastFrameBeginNs;
    private static boolean frameOpen;

    // ---- window accumulators ----
    private static final double[] gpuSum = new double[SEGS];
    private static final int[] gpuCount = new int[SEGS];
    private static final double[] cpuSum = new double[SEGS];
    private static final int[] cpuCount = new int[SEGS];
    private static double intervalSumMs;
    private static int intervalCount;
    private static long windowStartNs;

    // ---- published averages (read by DebugInfo, render thread) ----
    private static final double[] gpuAvg = new double[SEGS];
    private static final double[] cpuAvg = new double[SEGS];
    private static final boolean[] gpuValid = new boolean[SEGS];
    private static final boolean[] cpuValid = new boolean[SEGS];
    private static double frameIntervalAvgMs;
    private static double fpsAvg;
    private static long publishedVersion;

    private PerfMonitor() {}

    /** Head of GameRenderer.render(): harvests the slot about to be reused, then stamps FRAME_BEGIN. */
    public static void frameBegin() {
        long now = System.nanoTime();
        if (lastFrameBeginNs != 0L) {
            intervalSumMs += (now - lastFrameBeginNs) / 1.0e6;
            intervalCount++;
        }
        lastFrameBeginNs = now;
        if (windowStartNs == 0L) {
            windowStartNs = now;
        }
        java.util.Arrays.fill(cpuWritten, false);
        frameOpen = true;
        slot = (int) (frameIndex % RING);
        GameplayCapture.tick(now);
        FrameBenchmark.begin(frameIndex, now);
        if (ensurePool() && harvestedFrame != frameIndex) {
            harvest(slot);
        }
        slotFrames[slot] = frameIndex;
        mark(Mark.FRAME_BEGIN);
    }

    /** Records the CPU time of {@code m} and, on Vulkan, a GPU timestamp in the engine command stream. */
    public static void mark(Mark m) {
        if (!frameOpen) {
            return;
        }
        int i = m.ordinal();
        cpuNs[i] = System.nanoTime();
        cpuWritten[i] = true;
        if (vkDevice != null) {
            int q = slot * MARKS + i;
            CommandEncoder enc = RenderSystem.getDevice().createCommandEncoder();
            enc.writeTimestamp(pools[slot], i);
            written[q] = true;
        }
    }

    /**
     * Head of Minecraft.renderFrame, before anything of the frame is recorded: stamps CMD_START as the first command of the new
     * command buffer. The slot of this frame is harvested here (its old results are read before the query is reused), so the
     * stamp does not overwrite the frame {@link #RING} frames back. Splits the GPU gap between two frames into the idle time
     * before the command buffer starts (acquire semaphore, submit latency) and the engine work recorded before the world.
     */
    public static void cmdStart() {
        if (frameOpen || !ensurePool()) {
            return;
        }
        int s = (int) (frameIndex % RING);
        harvest(s);
        harvestedFrame = frameIndex;
        int mark = Mark.CMD_START.ordinal();
        RenderSystem.getDevice().createCommandEncoder().writeTimestamp(pools[s], mark);
        written[s * MARKS + mark] = true;
    }

    private static long harvestedFrame = -1L;

    // Time the render thread spends inside CommandEncoder.submit(): the queue submit plus the engine's wait for the submit two frames
    // back (VulkanCommandEncoder.submit), i.e. how long the CPU is parked on the GPU. interval - submit wait = main-thread busy time.
    private static long submitStartNs;
    private static double submitSumMs;
    private static int submitCount;

    // Blocking calls of Minecraft.renderFrame timed on the render thread (sum over the window, ms): swapchain acquire and present.
    private static long acquireStartNs, presentStartNs;
    private static double acquireSumMs, presentSumMs;
    private static int acquireCount, presentCount;

    public static void acquireBegin() {
        acquireStartNs = System.nanoTime();
    }

    public static void acquireEnd() {
        if (acquireStartNs != 0L) {
            acquireSumMs += (System.nanoTime() - acquireStartNs) / 1.0e6;
            acquireCount++;
            acquireStartNs = 0L;
        }
    }

    public static void presentBegin() {
        presentStartNs = System.nanoTime();
    }

    public static void presentEnd() {
        if (presentStartNs != 0L) {
            presentSumMs += (System.nanoTime() - presentStartNs) / 1.0e6;
            presentCount++;
            presentStartNs = 0L;
        }
    }

    /** Right after {@code CommandEncoder.submit()} returned in Minecraft.renderFrame. */
    public static void afterSubmit() {
        if (submitStartNs != 0L) {
            submitSumMs += (System.nanoTime() - submitStartNs) / 1.0e6;
            submitCount++;
            submitStartNs = 0L;
        }
    }

    /** Before the frame submit: stamps FRAME_END, accumulates CPU segments, publishes the window when it elapsed. */
    public static void frameEnd() {
        if (!frameOpen) {
            return;
        }
        mark(Mark.FRAME_END);
        frameOpen = false;
        submitStartNs = System.nanoTime();
        accumulate(cpuNs, cpuWritten, 1.0e-6, cpuSum, cpuCount);
        if (FrameBenchmark.active()) {
            FrameBenchmark.end(frameIndex, cpuWritten[Mark.WORLD_BEGIN.ordinal()], samples(cpuNs, cpuWritten, 1.0e-6, cpuSamples));
        }
        frameIndex++;
        long now = System.nanoTime();
        if (now - windowStartNs >= WINDOW_NS) {
            publish(now);
        }
    }

    /** Queues destruction while the owning device's command encoder is still alive. */
    public static void onDeviceClose(VkDevice device) {
        if (vkDevice == null || vkDevice != device) return;
        releasePools();
        vkDevice = null;
        MemoryUtil.memFree(results);
        results = null;
        java.util.Arrays.fill(written, false);
        java.util.Arrays.fill(slotFrames, -1L);
        harvestedFrame = -1L;
        frameOpen = false;
        LOGGER.info("[VKB-PERF] gpu_timestamps=released");
    }

    private static boolean ensurePool() {
        if (vkDevice != null) {
            return true;
        }
        if (gpuUnavailableReason != null) {
            return false;
        }
        if (!VulkanBridge.isVulkan()) {
            return failGpu("backend is not Vulkan");
        }
        GpuDevice device = RenderSystem.getDevice();
        com.mojang.renderpearl.backend.vulkan.VulkanDevice vk = VulkanCapabilityChecker.getVulkanDevice();
        if (device == null || vk == null) {
            return false; // device not created yet: try again next frame
        }
        timestampPeriodNs = device.getDeviceInfo().timestampPeriod();
        if (!(timestampPeriodNs > 0.0f)) {
            return failGpu("device reports timestampPeriod=" + timestampPeriodNs);
        }
        try {
            for (int i = 0; i < RING; i++) {
                GpuQueryPool created = device.createTimestampQueryPool(MARKS);
                pools[i] = created;
                if (!(created instanceof VulkanQueryPoolAccessor acc)) {
                    return failGpu("timestamp pool is " + created.getClass().getName() + ", not VulkanQueryPool (accessor mixin missing)");
                }
                vkPools[i] = acc.vkb$vkQueryPool();
            }
            results = MemoryUtil.memAllocLong(MARKS * 2);
            vkDevice = vk.vkDevice();
        } finally {
            if (vkDevice == null) releasePools();
        }
        LOGGER.info("[VKB-PERF] gpu_timestamps=on queries={} ring={} timestamp_period_ns={}", RING * MARKS, RING, timestampPeriodNs);
        return true;
    }

    private static void releasePools() {
        for (int i = 0; i < RING; i++) {
            if (pools[i] != null) pools[i].close();
            pools[i] = null;
            vkPools[i] = VK10.VK_NULL_HANDLE;
        }
    }

    private static boolean failGpu(String reason) {
        gpuUnavailableReason = reason;
        if (!gpuUnavailableLogged) {
            gpuUnavailableLogged = true;
            LOGGER.warn("[VKB-PERF] gpu_timestamps=off reason={}", reason);
        }
        return false;
    }

    /** Reads the stamps of {@code s} (written {@link #RING} frames ago) without waiting and adds its GPU segments. */
    private static void harvest(int s) {
        int base = s * MARKS;
        boolean any = false;
        for (int i = 0; i < MARKS; i++) {
            any |= written[base + i];
        }
        if (!any) {
            return;
        }
        results.clear();
        // VK_QUERY_RESULT_64_BIT | VK_QUERY_RESULT_WITH_AVAILABILITY_BIT, no WAIT: VK_NOT_READY just means "not all available".
        int r = VK10.vkGetQueryPoolResults(vkDevice, vkPools[s], 0, MARKS, results, 16L,
            VK10.VK_QUERY_RESULT_64_BIT | VK10.VK_QUERY_RESULT_WITH_AVAILABILITY_BIT);
        if (r != VK10.VK_SUCCESS && r != VK10.VK_NOT_READY) {
            String checkpoints = io.github.andrexarlay.vulkancompat.rt.world.RtComputeCheckpoints.readback(
                VulkanCapabilityChecker.getVulkanDevice());
            LOGGER.error("[VKB-PERF] vkGetQueryPoolResults failed: {} (GPU device loss; reached checkpoints below)\n{}",
                r, checkpoints);
            throw new IllegalStateException("vkGetQueryPoolResults failed: " + r
                + (checkpoints.isEmpty() ? "" : "\n" + checkpoints));
        }
        for (int i = 0; i < MARKS; i++) {
            int q = base + i;
            boolean available = written[q] && results.get(i * 2 + 1) != 0L;
            gpuTicks[i] = available ? results.get(i * 2) : 0L;
            gpuHave[i] = available;
            written[q] = false;
        }
        accumulate(gpuTicks, gpuHave, timestampPeriodNs * 1.0e-6, gpuSum, gpuCount);
        trackGpuGap();
        if (FrameBenchmark.active()) FrameBenchmark.gpu(slotFrames[s], samples(gpuTicks, gpuHave, timestampPeriodNs * 1.0e-6, gpuSamples));
    }

    // GPU-side gap between the previous frame's FRAME_END and this frame's FRAME_BEGIN, split by CMD_START (the first command of this
    // frame's command buffer) into: idle before the buffer starts (acquire semaphore, submit latency, present) and engine work recorded
    // before GameRenderer.render. Frames are harvested in order, so the previous end tick is the last harvested one.
    private static long prevEndTick;
    private static double idleSumMs, preSumMs, gapMaxMs;
    private static int gapCount;
    private static int gapWindows;

    private static void trackGpuGap() {
        int c = Mark.CMD_START.ordinal(), b = Mark.FRAME_BEGIN.ordinal(), e = Mark.FRAME_END.ordinal();
        if (gpuHave[b] && gpuHave[e]) {
            if (prevEndTick != 0L && gpuHave[c] && gpuTicks[c] >= prevEndTick && gpuTicks[b] >= gpuTicks[c]) {
                double toMs = timestampPeriodNs * 1.0e-6;
                idleSumMs += (gpuTicks[c] - prevEndTick) * toMs;
                preSumMs += (gpuTicks[b] - gpuTicks[c]) * toMs;
                gapMaxMs = Math.max(gapMaxMs, (gpuTicks[b] - prevEndTick) * toMs);
                gapCount++;
            }
            prevEndTick = gpuTicks[e];
        }
    }

    private static void logGpuGap() {
        // Every 10th window (about 5 s) and only with samples: how much GPU time lies between frames, and where.
        if (gapCount > 0 && ++gapWindows % 10 == 0) {
            double interval = intervalCount > 0 ? intervalSumMs / intervalCount : 0.0;
            double submitWait = submitCount > 0 ? submitSumMs / submitCount : 0.0;
            LOGGER.info("[VKB-PERF] gpu_gap_ms idle_before_cmdbuf={} engine_pre_render={} max_total={} frames={} "
                    + "submit_wait_ms={} main_thread_busy_ms={} acquire_ms={} present_ms={}",
                String.format(java.util.Locale.ROOT, "%.3f", idleSumMs / gapCount),
                String.format(java.util.Locale.ROOT, "%.3f", preSumMs / gapCount),
                String.format(java.util.Locale.ROOT, "%.3f", gapMaxMs), gapCount,
                String.format(java.util.Locale.ROOT, "%.3f", submitWait),
                String.format(java.util.Locale.ROOT, "%.3f", interval - submitWait),
                String.format(java.util.Locale.ROOT, "%.3f", acquireCount > 0 ? acquireSumMs / acquireCount : 0.0),
                String.format(java.util.Locale.ROOT, "%.3f", presentCount > 0 ? presentSumMs / presentCount : 0.0));
        }
        submitSumMs = 0.0;
        submitCount = 0;
        acquireSumMs = 0.0;
        acquireCount = 0;
        presentSumMs = 0.0;
        presentCount = 0;
        idleSumMs = 0.0;
        preSumMs = 0.0;
        gapMaxMs = 0.0;
        gapCount = 0;
    }

    private static final long[] gpuTicks = new long[MARKS];
    private static final boolean[] gpuHave = new boolean[MARKS];
    private static final double[] gpuSamples = new double[SEGS];

    private static double[] samples(long[] ticks, boolean[] have, double toMs, double[] values) {
        java.util.Arrays.fill(values, Double.NaN);
        for (Segment segment : SEG_VALUES) {
            Mark from = segment.from;
            if (segment == Segment.GUI && !have[Mark.UPSCALE_END.ordinal()] && !have[Mark.WORLD_BEGIN.ordinal()])
                from = Mark.FRAME_BEGIN;
            int a = from.ordinal(), b = segment.to.ordinal();
            if (have[a] && have[b] && ticks[b] >= ticks[a]) values[segment.ordinal()] = (ticks[b] - ticks[a]) * toMs;
        }
        return values;
    }

    /** Adds every segment whose two marks are present; GUI starts at FRAME_BEGIN when no world was rendered. */
    private static void accumulate(long[] t, boolean[] have, double toMs, double[] sum, int[] count) {
        for (Segment seg : SEG_VALUES) {
            Mark from = seg.from;
            if (seg == Segment.GUI && !have[Mark.UPSCALE_END.ordinal()]) {
                from = Mark.FRAME_BEGIN;
                if (have[Mark.WORLD_BEGIN.ordinal()]) {
                    continue; // a world frame without UPSCALE_END: incomplete, skip
                }
            }
            int a = from.ordinal();
            int b = seg.to.ordinal();
            if (!have[a] || !have[b]) {
                continue;
            }
            long d = t[b] - t[a];
            if (d < 0) {
                continue;
            }
            sum[seg.ordinal()] += d * toMs;
            count[seg.ordinal()]++;
        }
    }

    private static void publish(long now) {
        for (int i = 0; i < SEGS; i++) {
            gpuValid[i] = gpuCount[i] > 0;
            gpuAvg[i] = gpuValid[i] ? gpuSum[i] / gpuCount[i] : 0.0;
            cpuValid[i] = cpuCount[i] > 0;
            cpuAvg[i] = cpuValid[i] ? cpuSum[i] / cpuCount[i] : 0.0;
            gpuSum[i] = 0.0;
            gpuCount[i] = 0;
            cpuSum[i] = 0.0;
            cpuCount[i] = 0;
        }
        logGpuGap();
        frameIntervalAvgMs = intervalCount > 0 ? intervalSumMs / intervalCount : 0.0;
        fpsAvg = frameIntervalAvgMs > 0.0 ? 1000.0 / frameIntervalAvgMs : 0.0;
        intervalSumMs = 0.0;
        intervalCount = 0;
        windowStartNs = now;
        publishedVersion++;
        DebugInfo.onPerfPublished();
    }

    // ---- read side (render thread) ----

    public static long publishedVersion() {
        return publishedVersion;
    }

    public static boolean gpuValid(Segment s) {
        return gpuValid[s.ordinal()];
    }

    public static double gpuMs(Segment s) {
        return gpuAvg[s.ordinal()];
    }

    public static boolean cpuValid(Segment s) {
        return cpuValid[s.ordinal()];
    }

    public static double cpuMs(Segment s) {
        return cpuAvg[s.ordinal()];
    }

    /** Wall time between two frame heads (the real frame time). */
    public static double frameIntervalMs() {
        return frameIntervalAvgMs;
    }

    public static double fps() {
        return fpsAvg;
    }

    /** Null while GPU timestamps work (or are not set up yet); otherwise why they are off. */
    public static String gpuUnavailableReason() {
        return gpuUnavailableReason;
    }

    /**
     * GPU-bound when the GPU is busy for most of the frame interval (the CPU then waits in submit/present), CPU-bound when
     * the GPU idles a large part of the interval. {@code null} when there is not enough data.
     */
    public static String boundVerdict() {
        if (!gpuValid[Segment.TOTAL.ordinal()] || frameIntervalAvgMs <= 0.0) {
            return null;
        }
        double busy = gpuAvg[Segment.TOTAL.ordinal()] / frameIntervalAvgMs;
        if (busy >= 0.90) {
            return "GPU";
        }
        if (busy <= 0.75) {
            return "CPU";
        }
        return "mixed";
    }

    public static double gpuBusyPercent() {
        if (!gpuValid[Segment.TOTAL.ordinal()] || frameIntervalAvgMs <= 0.0) {
            return -1.0;
        }
        return 100.0 * gpuAvg[Segment.TOTAL.ordinal()] / frameIntervalAvgMs;
    }
}
