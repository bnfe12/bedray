package io.github.andrexarlay.vulkancompat.shaderhost.mosaic.studio;

import org.lwjgl.system.Configuration;

/**
 * Mosaic Studio launcher: the node editor as its own desktop application, independent of Minecraft.
 * Run {@code java ...MosaicStudio [path/to/mosaic.json or pack folder]}. See {@link StudioApp}.
 */
public final class MosaicStudio {

    private MosaicStudio() {}

    public static void main(String[] args) throws Exception {
        configureVulkanStack();
        StudioApp.launch(args);
    }

    static void configureVulkanStack() {
        // Enumerating extensions on current GPUs can exceed LWJGL's 64 KiB default during VkInstance construction.
        Configuration.STACK_SIZE.set(Configuration.STACK_SIZE.get(512));
    }
}
