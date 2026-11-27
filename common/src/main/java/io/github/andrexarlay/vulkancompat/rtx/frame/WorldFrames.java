package io.github.andrexarlay.vulkancompat.rtx.frame;

/** Host render-thread timeline. Retains only CPU camera history, never previous borrowed GPU handles. */
public final class WorldFrames {
    private static Object world;
    private static long epoch = 1, frame;
    private static Metadata last;
    private static WorldFrame.Camera previous;
    private static WorldFrame current;

    private record Metadata(WorldFrame.Stamp stamp, WorldFrame.Renderer renderer, Object device,
                            int width, int height, int format, WorldFrame.Origin origin, WorldFrame.Camera camera) {}

    private WorldFrames() {}

    public static void beginFrame(Object identity) {
        if (world != identity) { epoch++; last = null; }
        world = identity;
        frame++;
        current = null;
        previous = null;
        if (identity == null) last = null;
    }

    public static WorldFrame.Stamp stamp() {
        if (world == null || frame == 0) throw new IllegalStateException("No current world frame");
        return new WorldFrame.Stamp(epoch, frame);
    }

    public static WorldFrame.Stamp stampOrNull() {
        return world == null || frame == 0 ? null : new WorldFrame.Stamp(epoch, frame);
    }

    public static boolean isCurrent(WorldFrame.Stamp stamp) {
        return world != null && stamp.worldEpoch() == epoch && stamp.frameNumber() == frame;
    }

    public static void publish(WorldFrame value) {
        if (!isCurrent(value.stamp())) throw new IllegalArgumentException("Stale world frame");
        if (current != null) throw new IllegalStateException("World frame was already published");
        var color = value.color();
        if (last != null && continuousCamera(last.stamp(), last.camera(), value.stamp(), value.camera())
            && last.renderer() == value.renderer() && last.device() == value.deviceIdentity()
            && last.width() == color.width() && last.height() == color.height() && last.format() == color.format()
            && last.origin() == color.origin()) {
            previous = last.camera();
        }
        current = value;
        last = new Metadata(value.stamp(), value.renderer(), value.deviceIdentity(), color.width(), color.height(),
            color.format(), color.origin(), value.camera());
    }

    /** A teleport or skipped frame starts new history. Continuous motion and FOV changes retain their matrices. */
    public static boolean continuousCamera(WorldFrame.Stamp previousStamp, WorldFrame.Camera previousCamera,
                                           WorldFrame.Stamp stamp, WorldFrame.Camera camera) {
        if (previousStamp == null || stamp == null || previousCamera == null || camera == null
            || previousStamp.worldEpoch() != stamp.worldEpoch()
            || previousStamp.frameNumber() != stamp.frameNumber() - 1) return false;
        double dx = previousCamera.x() - camera.x();
        double dy = previousCamera.y() - camera.y();
        double dz = previousCamera.z() - camera.z();
        return dx * dx + dy * dy + dz * dz <= 64.0 * 64.0;
    }

    public static WorldFrame.Camera previousCamera(WorldFrame value) {
        if (current != value || !isCurrent(value.stamp())) throw new IllegalArgumentException("Unpublished/stale frame");
        return previous;
    }

    public static void invalidateDevice(Object device) {
        if (last != null && last.device() == device) last = null;
        if (current != null && current.deviceIdentity() == device) { current = null; previous = null; }
    }
}
