package io.github.andrexarlay.vulkancompat.shaderhost.pack;

import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Decodes a pack's custom texture images (shaders.properties {@code texture.*}) into RGBA8
 * pixels the forward executor uploads to sampled views. Paths resolve relative to the pack's shaders root. A declared file
 * that is missing or undecodable is omitted (the executor binds its white fallback), never faked.
 */
public final class IrisCustomTextures {

    private static final Logger LOGGER = LoggerFactory.getLogger("Bedray/IrisCustomTextures");

    /** Decoded RGBA8 pixels, row-major top-to-bottom, 4 bytes per pixel. */
    public record Pixels(byte[] rgba, int width, int height, boolean blur, boolean clamp) {}

    private record Sampling(boolean blur, boolean clamp) {
        private static final Sampling DEFAULT = new Sampling(false, false);
    }

    private IrisCustomTextures() {}

    public static Map<String, Pixels> load(PackSource src, String shadersRoot, IrisPackSettings settings) {
        Map<String, Pixels> out = new LinkedHashMap<>();
        Set<String> entries = Set.copyOf(src.entries());
        for (var directive : settings.customTextureDirectives().entrySet()) {
            String name = directive.getKey();
            String spec = directive.getValue();
            if (spec == null || spec.isBlank()) {
                continue;
            }
            String path = spec.trim().split("\\s+")[0];
            String entry = shadersRoot + path;
            if (!entries.contains(entry)) {
                LOGGER.warn("[VKB-IRIS] custom texture '{}' file '{}' not in pack; white fallback", name, entry);
                continue;
            }
            try {
                String metadata = entry + ".mcmeta";
                Sampling sampling = entries.contains(metadata) ? readSampling(src, metadata) : Sampling.DEFAULT;
                Pixels px = decode(src.read(entry), sampling);
                if (px == null) {
                    LOGGER.warn("[VKB-IRIS] custom texture '{}' file '{}' not a decodable image; white fallback", name, entry);
                    continue;
                }
                out.put(name, px);
            } catch (IOException | RuntimeException e) {
                LOGGER.warn("[VKB-IRIS] custom texture '{}' read failed ({}); white fallback", name, e.toString());
            }
        }
        return out;
    }

    private static Sampling readSampling(PackSource src, String entry) {
        try {
            var root = JsonParser.parseString(new String(src.read(entry), StandardCharsets.UTF_8)).getAsJsonObject();
            var texture = root.getAsJsonObject("texture");
            if (texture == null) return Sampling.DEFAULT;
            return new Sampling(texture.has("blur") && texture.get("blur").getAsBoolean(),
                texture.has("clamp") && texture.get("clamp").getAsBoolean());
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("[VKB-IRIS] texture metadata '{}' could not be read ({}); default filtering and wrap", entry, e.toString());
            return Sampling.DEFAULT;
        }
    }

    private static Pixels decode(byte[] data, Sampling sampling) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(data));
        if (img == null) {
            return null;
        }
        int w = img.getWidth();
        int h = img.getHeight();
        byte[] rgba = new byte[w * h * 4];
        int i = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int argb = img.getRGB(x, y);
                rgba[i++] = (byte) (argb >> 16);
                rgba[i++] = (byte) (argb >> 8);
                rgba[i++] = (byte) argb;
                rgba[i++] = (byte) (argb >> 24);
            }
        }
        return new Pixels(rgba, w, h, sampling.blur(), sampling.clamp());
    }
}
