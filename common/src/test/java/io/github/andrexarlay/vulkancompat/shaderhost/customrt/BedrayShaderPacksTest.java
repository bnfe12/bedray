package io.github.andrexarlay.vulkancompat.shaderhost.customrt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class BedrayShaderPacksTest {
    @TempDir Path gameDir;

    @Test
    void selectionBelongsToBedrayAndCanBeTurnedOff() throws IOException {
        Path iris = Files.createDirectories(gameDir.resolve("config")).resolve("iris.properties");
        String irisSettings = "enableShaders=true\nshaderPack=Iris.zip\n";
        Files.writeString(iris, irisSettings);
        assertEquals("", BedrayShaderPacks.read(gameDir));

        BedrayShaderPacks.save(gameDir, "Тёплый свет.zip");
        assertEquals("Тёплый свет.zip", BedrayShaderPacks.read(gameDir));
        assertThrows(IOException.class, () -> BedrayShaderPacks.save(gameDir, "../other.zip"));
        assertEquals("Тёплый свет.zip", BedrayShaderPacks.read(gameDir));

        BedrayShaderPacks.save(gameDir, "");
        assertEquals("", BedrayShaderPacks.read(gameDir));
        assertEquals(irisSettings, Files.readString(iris));
    }

    @Test
    void discoversNativeFoldersAndWrappedZipsOnly() throws IOException {
        Path packs = BedrayShaderPacks.directory(gameDir);
        Files.writeString(Files.createDirectories(packs.resolve("Color/shaders/bedray")).resolve("mosaic.json"), "{}");
        zip(packs.resolve("Compute.zip"), "nested/shaders/bedray/rt.comp");
        zip(packs.resolve("Iris.zip"), "shaders/composite.fsh");
        Files.writeString(packs.resolve("Broken.zip"), "not a zip");
        assertEquals(List.of("Color", "Compute.zip"), BedrayShaderPacks.list(gameDir));
    }

    private static void zip(Path path, String entry) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.putNextEntry(new ZipEntry(entry));
            zip.closeEntry();
        }
    }
}
