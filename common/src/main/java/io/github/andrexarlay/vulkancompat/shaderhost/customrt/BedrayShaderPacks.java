package io.github.andrexarlay.vulkancompat.shaderhost.customrt;

import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackSource;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ScanLimits;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ShaderpackDiscovery;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/** The native pack library and its own persisted selection. The empty name is Off. */
final class BedrayShaderPacks {
    private BedrayShaderPacks() {}

    static Path directory(Path gameDir) {
        return gameDir.resolve("shaderpacks");
    }

    private static Path config(Path gameDir) {
        return gameDir.resolve("config").resolve("bedray-shaders.properties");
    }

    static String read(Path gameDir) throws IOException {
        Path path = config(gameDir);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return "";
        Properties properties = new Properties();
        try (var stream = Files.newInputStream(path)) {
            properties.load(stream);
        }
        return properties.getProperty("shaderPack", "");
    }

    static void save(Path gameDir, String name) throws IOException {
        if (!name.isEmpty()) resolve(gameDir, name);
        Path path = config(gameDir);
        Files.createDirectories(path.getParent());
        Path temp = Files.createTempFile(path.getParent(), "bedray-shaders-", ".tmp");
        try {
            Properties properties = new Properties();
            properties.setProperty("shaderPack", name);
            try (var stream = Files.newOutputStream(temp)) {
                properties.store(stream, "Bedray shader pack");
            }
            try {
                Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static Path resolve(Path gameDir, String name) throws IOException {
        Path directory = directory(gameDir);
        if (Files.isSymbolicLink(directory)) throw new IOException("symbolic link refused: shaderpacks");
        return ShaderpackDiscovery.resolveChoice(directory, name);
    }

    static List<String> list(Path gameDir) throws IOException {
        List<String> packs = new ArrayList<>();
        for (var candidate : ShaderpackDiscovery.list(directory(gameDir))) {
            try (PackSource source = PackSource.open(candidate.path(), ScanLimits.defaults())) {
                if (CustomRtStage.packEntry(source) != null) packs.add(candidate.name());
            } catch (IOException ignored) {
                // One unreadable archive must not hide the rest of the library.
            }
        }
        return List.copyOf(packs);
    }
}
