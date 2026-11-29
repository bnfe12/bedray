package io.github.andrexarlay.vulkancompat.shaderhost.pack;

import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniforms;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisPassGraph;
import io.github.andrexarlay.vulkancompat.shaderhost.iris.IrisTargets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pack custom textures (texture.* / texture.composite.*) must be decoded from the pack's own image files into RGBA8 pixels
 * the executor can upload to a sampled view, instead of binding the 1x1 white fallback.
 */
class IrisCustomTexturesTest {

    private static final String NOISE_PASS = """
        #version 120
        uniform sampler2D noisetex;
        void main() { gl_FragColor = texture2D(noisetex, vec2(0.5)); }
        """;

    @TempDir
    Path tmp;

    /** A 2x2 ARGB PNG with known corner pixels, encoded losslessly so the decode round-trip is exact. */
    private static byte[] png2x2() throws IOException {
        BufferedImage img = new BufferedImage(2, 2, BufferedImage.TYPE_INT_ARGB);
        img.setRGB(0, 0, 0xFFFF0000); // red, opaque
        img.setRGB(1, 0, 0xFF00FF00); // green, opaque
        img.setRGB(0, 1, 0xFF0000FF); // blue, opaque
        img.setRGB(1, 1, 0x80FFFFFF); // white, half alpha
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(img, "png", bo), "a PNG writer must be available");
        return bo.toByteArray();
    }

    private Path pack() throws IOException {
        Path p = tmp.resolve("Tex.zip");
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(p))) {
            put(z, "shaders/shaders.properties",
                "texture.noise=tex/noise.png\ntexture.composite.absent=tex/missing.png\n");
            putBytes(z, "shaders/tex/noise.png", png2x2());
            put(z, "shaders/tex/noise.png.mcmeta", "{\"texture\":{\"blur\":true,\"clamp\":false}}");
            put(z, "shaders/final.fsh", NOISE_PASS);
        }
        return p;
    }

    @Test
    void decodesCustomTextureIntoRgba8() throws IOException {
        try (PackSource src = PackSource.open(pack(), ScanLimits.DEFAULT)) {
            PackReport report = ShaderpackScanner.scan(src);
            IrisPackSettings s = IrisPackSettings.parse(src, report);
            IrisCustomTextures.Pixels px = s.customTexturePixels("noise");
            assertNotNull(px, "noise.png declared by the pack must be decoded");
            assertEquals(2, px.width());
            assertEquals(2, px.height());
            assertTrue(px.blur());
            assertFalse(px.clamp());
            var bindings = IrisUniforms.customTextureBindings(s.customTextureDirectives().keySet());
            assertEquals(IrisUniforms.GB_SAMPLERS.get("noisetex"), bindings.get("noise"));
            assertEquals(IrisUniforms.GB_CUSTOM_BINDING_BASE, bindings.get("composite.absent"));
            var graph = IrisPassGraph.buildRasterFolder(src, report, s, "");
            assertTrue(graph.success(), () -> graph.status().detail());
            assertEquals(0, IrisTargets.create(s, graph.passes()).generatedNoiseResolution());
            byte[] rgba = px.rgba();
            assertEquals(16, rgba.length, "2x2 RGBA8 = 16 bytes");
            // (0,0) red opaque
            assertEquals((byte) 0xFF, rgba[0]);
            assertEquals((byte) 0x00, rgba[1]);
            assertEquals((byte) 0x00, rgba[2]);
            assertEquals((byte) 0xFF, rgba[3]);
            // (1,1) white half-alpha
            assertEquals((byte) 0xFF, rgba[12]);
            assertEquals((byte) 0xFF, rgba[13]);
            assertEquals((byte) 0xFF, rgba[14]);
            assertEquals((byte) 0x80, rgba[15]);
        }
    }

    @Test
    void generatedNoiseMatchesIrisPixelsAndSampling() {
        var pixels = IrisCustomTextures.generateNoise(2);
        assertEquals(2, pixels.width());
        assertEquals(2, pixels.height());
        assertArrayEquals(new byte[]{
            0x20, (byte) 0xB4, 0x60, (byte) 0xFF, (byte) 0x93, (byte) 0xCB, 0x7A, (byte) 0xFF,
            (byte) 0xD9, 0x51, 0x38, (byte) 0xFF, 0x39, 0x70, (byte) 0xBE, (byte) 0xFF
        }, pixels.rgba());
        assertTrue(pixels.blur());
        assertFalse(pixels.clamp());
    }

    @Test
    void usesPackNoiseResolutionOrDefault() throws IOException {
        for (int resolution : new int[]{64, 256}) {
            Path file = tmp.resolve("Noise" + resolution + ".zip");
            try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
                String directive = resolution == 64 ? "const int noiseTextureResolution = 64;" : "";
                put(zip, "shaders/final.fsh", NOISE_PASS.replace("uniform", directive + "\nuniform"));
            }
            try (PackSource src = PackSource.open(file, ScanLimits.DEFAULT)) {
                var report = ShaderpackScanner.scan(src);
                var settings = IrisPackSettings.parse(src, report);
                var graph = IrisPassGraph.buildRasterFolder(src, report, settings, "");
                assertTrue(graph.success(), () -> graph.status().detail());
                assertEquals(resolution, IrisTargets.create(settings, graph.passes()).generatedNoiseResolution());
            }
        }
    }

    @Test
    void absentTextureFileIsOmittedNotFaked() throws IOException {
        try (PackSource src = PackSource.open(pack(), ScanLimits.DEFAULT)) {
            PackReport report = ShaderpackScanner.scan(src);
            IrisPackSettings s = IrisPackSettings.parse(src, report);
            assertNull(s.customTexturePixels("composite.absent"), "a declared but missing file must not produce pixels");
        }
    }

    @Test
    void helperResolvesPathsRelativeToShadersRoot() throws IOException {
        try (PackSource src = PackSource.open(pack(), ScanLimits.DEFAULT)) {
            PackReport report = ShaderpackScanner.scan(src);
            IrisPackSettings s = IrisPackSettings.parse(src, report);
            Map<String, IrisCustomTextures.Pixels> all = IrisCustomTextures.load(src, report.shadersRoot(), s);
            assertTrue(all.containsKey("noise"));
            assertFalse(all.containsKey("composite.absent"));
        }
    }

    @Test
    void stagesCanOverrideTheSameBuiltinSamplerWithDifferentImages() throws IOException {
        Path file = tmp.resolve("Staged.zip");
        String fragment = "#version 120\nuniform sampler2D gaux2;\nvoid main(){gl_FragColor=texture2D(gaux2,vec2(0.5));}\n";
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            put(zip, "shaders/shaders.properties", """
                texture.gbuffers.gaux2=tex/geometry.png
                texture.deferred.gaux2=tex/deferred.png
                texture.composite.gaux2=tex/post.png
                """);
            for (String name : new String[] {"geometry", "deferred", "post"}) {
                putBytes(zip, "shaders/tex/" + name + ".png", png2x2());
            }
            for (String name : new String[] {"gbuffers_terrain", "deferred", "composite", "final"}) {
                put(zip, "shaders/" + name + ".fsh", fragment);
            }
        }
        try (PackSource src = PackSource.open(file, ScanLimits.DEFAULT)) {
            var report = ShaderpackScanner.scan(src);
            var settings = IrisPackSettings.parse(src, report);
            var graph = IrisPassGraph.buildRasterFolder(src, report, settings, "");
            assertTrue(graph.success(), () -> graph.status().detail());
            var bindings = IrisUniforms.customTextureBindings(settings.customTextureDirectives().keySet());
            var expected = Map.of("gbuffers_terrain", "gbuffers.gaux2", "deferred", "deferred.gaux2",
                "composite", "composite.gaux2", "final", "composite.gaux2");
            assertEquals(expected.size(), graph.passes().size());
            for (var pass : graph.passes()) {
                String key = expected.get(pass.name());
                assertNotNull(settings.customTexturePixels(key));
                assertEquals(java.util.Set.of(bindings.get(key)), pass.allSamplerBindings(), pass.name());
            }
        }
    }

    private static void put(ZipOutputStream z, String name, String text) throws IOException {
        putBytes(z, name, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void putBytes(ZipOutputStream z, String name, byte[] data) throws IOException {
        z.putNextEntry(new ZipEntry(name));
        z.write(data);
        z.closeEntry();
    }
}
