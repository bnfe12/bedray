package io.github.andrexarlay.vulkancompat.autotest;

import io.github.andrexarlay.vulkanbridge.autotest.AutotestContext;
import io.github.andrexarlay.vulkanbridge.autotest.AutotestScenario;
import io.github.andrexarlay.vulkancompat.rt.sodium.SectionGeometryRegistry;
import io.github.andrexarlay.vulkancompat.rtx.debug.DebugInfo;
import io.github.andrexarlay.vulkancompat.rtx.debug.PerfMonitor;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostKind;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHosts;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisForwardExecutor;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisRenderBridge;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisSodiumTerrain;
import net.minecraft.world.phys.Vec3;

import java.util.Locale;

/**
 * {@code iris}: live evidence for the iris shader host. Logs the host selection, the post runtime status and every
 * shader-host line of the F3 diagnostics, then takes one screenshot per time of day (morning, noon, sunset, night) with
 * the selected pack. Run with {@code -Dvkrtx.shader_host=iris -Dbedray.iris.post=true -Dvkrtx.shaderhost.pack=<pack>};
 * the screenshots show what the pack actually produced, and the log says why when the host stayed native.
 * Times are overridable with {@code -Dvkbridge.autotest.irisTimes=1000,6000,12500,18000}.
 */
public final class IrisScenario implements AutotestScenario {
    private static final String[] DEFAULT_TIMES = {"1000", "6000", "12500", "18000"};
    private static final String[] LABELS = {"morning", "noon", "sunset", "night"};
    private static final String[] TERRAIN_PHASES = {"full", "sodium", "full_repeat"};

    private record Pose(Vec3 position, float yaw, float pitch) {
        static Pose capture(AutotestContext ctx) {
            var camera = ctx.minecraft().getCameraEntity();
            return new Pose(camera.position(), camera.getYRot(), camera.getXRot());
        }

        boolean matches(Pose other) {
            return position.distanceToSqr(other.position) < 1e-6 && yaw == other.yaw && pitch == other.pitch;
        }
    }

    @Override
    public String name() {
        return "iris";
    }

    @Override
    public void run(AutotestContext ctx) {
        if (Boolean.getBoolean("vkbridge.autotest.irisTerrainCompare")) {
            var host = ShaderHosts.iris();
            var settings = host == null ? null : host.activeSettings();
            if (ShaderHosts.active() != ShaderHostKind.IRIS || settings == null || !settings.usesTerrainCulling()) {
                ctx.fail("Iris terrain comparison needs an active pack that allows camera culling", null);
                return;
            }
            // Settle streaming before changing the draw selection in the same world.
            ctx.waitFrames(180, () -> compareTerrain(ctx, 0, Pose.capture(ctx)));
            return;
        }
        String inspect = System.getProperty("vkbridge.autotest.irisInspect");
        if (inspect != null && !inspect.isBlank()) {
            inspect(ctx, inspect.split(","), 0);
            return;
        }
        String configured = System.getProperty("vkbridge.autotest.irisTimes");
        String[] times = configured == null || configured.isBlank() ? DEFAULT_TIMES : configured.split(",");
        logState(ctx, "start");
        step(ctx, times, 0);
    }

    private void compareTerrain(AutotestContext ctx, int phase, Pose reference) {
        if (phase == TERRAIN_PHASES.length) {
            IrisSodiumTerrain.suspendForAutotest(false);
            ctx.finish();
            return;
        }
        String label = TERRAIN_PHASES[phase];
        boolean selected = label.equals("sodium");
        IrisSodiumTerrain.suspendForAutotest(!selected);
        ctx.waitFrames(120, () -> {
            Pose current = Pose.capture(ctx);
            int visible = IrisSodiumTerrain.visibleSectionCountForAutotest();
            if (!reference.matches(current) || ShaderHosts.active() != ShaderHostKind.IRIS || selected && visible == 0) {
                IrisSodiumTerrain.suspendForAutotest(false);
                ctx.fail("Iris terrain comparison lost its camera pose or active terrain source at " + label, null);
                return;
            }
            ctx.log("scenario", name(), "terrain_selection", label, "pose", current.toString(),
                "captured_sections", String.valueOf(SectionGeometryRegistry.INSTANCE.sectionCount()),
                "visible_sections", String.valueOf(visible));
            logState(ctx, label);
            String shot = String.format(Locale.ROOT, "%02d_terrain_%s.png", phase + 1, label);
            ctx.shot(shot, () -> compareTerrain(ctx, phase + 1, reference));
        });
    }

    private void inspect(AutotestContext ctx, String[] requests, int index) {
        if (index >= requests.length) {
            IrisForwardExecutor.inspectForAutotest(null);
            ctx.finish();
            return;
        }
        String request = requests[index].strip();
        if (!request.matches("[a-zA-Z0-9_]+:(?:[0-9]|1[0-5])")) {
            IrisForwardExecutor.inspectForAutotest(null);
            ctx.fail("invalid Iris attachment inspection: " + request, null);
            return;
        }
        String[] parts = request.split(":");
        var host = ShaderHosts.iris();
        var graph = host == null ? null : host.activeFullGraph();
        if (graph == null || graph.passes().stream().noneMatch(pass -> pass.name().equals(parts[0]))) {
            IrisForwardExecutor.inspectForAutotest(null);
            ctx.fail("Iris inspection pass is unavailable: " + parts[0], null);
            return;
        }
        IrisForwardExecutor.inspectForAutotest(new IrisForwardExecutor.Inspection(parts[0], Integer.parseInt(parts[1])));
        ctx.waitFrames(15, () -> {
            logState(ctx, request);
            String shot = String.format(java.util.Locale.ROOT, "%02d_%s_colortex%s.png", index + 1, parts[0], parts[1]);
            ctx.shot(shot, () -> inspect(ctx, requests, index + 1));
        });
    }

    private void step(AutotestContext ctx, String[] times, int index) {
        if (index >= times.length) {
            logState(ctx, "end");
            ctx.finish();
            return;
        }
        String time = times[index].trim();
        String label = index < LABELS.length ? LABELS[index] : "t" + time;
        var server = ctx.minecraft().getSingleplayerServer();
        if (server == null) {
            ctx.fail("iris: no singleplayer server", null);
            return;
        }
        server.execute(() -> {
            try {
                server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "time set " + time);
            } catch (Throwable t) {
                ctx.fail("iris: time command failed: " + t, t);
            }
        });
        // Several frames so post history, exposure and denoiser accumulation settle on the new lighting.
        ctx.waitFrames(90, () -> {
            logState(ctx, label);
            String shot = String.format(java.util.Locale.ROOT, "%02d_%s.png", index + 1, label);
            ctx.shot(shot, () -> step(ctx, times, index + 1));
        });
    }

    private void logState(AutotestContext ctx, String phase) {
        var selection = ShaderHosts.selection();
        if (selection == null) {
            ctx.log("scenario", name(), "phase", phase, "selection", "none");
        } else {
            ctx.log("scenario", name(), "phase", phase,
                "requested", String.valueOf(selection.requested()),
                "active", String.valueOf(selection.active()),
                "requested_state", String.valueOf(selection.requestedStatus()));
        }
        ctx.log("scenario", name(), "phase", phase, "post_runtime", IrisRenderBridge.runtimeStatus());
        if (PerfMonitor.publishedVersion() > 0) {
            ctx.log("scenario", name(), "phase", phase, "frame_ms", String.format(Locale.ROOT, "%.3f", PerfMonitor.frameIntervalMs()),
                "world_cpu_ms", segmentMs(PerfMonitor.Segment.WORLD, false), "world_gpu_ms", segmentMs(PerfMonitor.Segment.WORLD, true),
                "post_cpu_ms", segmentMs(PerfMonitor.Segment.POST, false), "post_gpu_ms", segmentMs(PerfMonitor.Segment.POST, true),
                "upscale_cpu_ms", segmentMs(PerfMonitor.Segment.UPSCALE, false), "upscale_gpu_ms", segmentMs(PerfMonitor.Segment.UPSCALE, true));
        }
        for (String line : DebugInfo.lines()) {
            String plain = DebugText.plain(line);
            if (plain.startsWith("[SHADER-HOST]") || plain.startsWith("[IRIS") || plain.startsWith("[RT-PIPELINE]")
                || plain.startsWith("[CUSTOM-RT")) {
                ctx.log("scenario", name(), "phase", phase, "f3", plain);
            }
        }
    }

    private static String segmentMs(PerfMonitor.Segment segment, boolean gpu) {
        boolean valid = gpu ? PerfMonitor.gpuValid(segment) : PerfMonitor.cpuValid(segment);
        if (!valid) return "unavailable";
        double ms = gpu ? PerfMonitor.gpuMs(segment) : PerfMonitor.cpuMs(segment);
        return String.format(Locale.ROOT, "%.3f", ms);
    }
}
