package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackReport;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackSource;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ScanLimits;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ShaderpackScanner;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Timeout;

/**
 * Compatibility survey over real shaderpacks on this machine: for every pack and every program folder it uses, runs the
 * host's own validation and build and prints the outcome, so the next host features are chosen by what actually blocks
 * real packs. Runs only with {@code -Dbedray.iris.survey=<pack path>;<pack path>...} (zip files or pack folders); the
 * packs are third-party and never part of the repository.
 */
class IrisRealPackSurveyTest {
    @Test
    @Timeout(value = 20, unit = TimeUnit.MINUTES)
    void surveyRealPacks() throws Exception {
        String list = System.getProperty("bedray.iris.survey");
        Assumptions.assumeTrue(list != null && !list.isBlank(), "set -Dbedray.iris.survey to run the pack survey");
        for (String entry : list.split(";")) {
            Path pack = Path.of(entry.trim());
            if (!Files.exists(pack)) {
                System.out.println("[IRIS-SURVEY] pack=" + pack.getFileName() + " missing");
                continue;
            }
            try (PackSource src = PackSource.open(pack, ScanLimits.defaults())) {
                PackReport report = ShaderpackScanner.scan(src);
                IrisPackOptions.Request request = IrisPackOptions.readRequest(pack);
                IrisPackSettings settings = IrisPackSettings.parse(src, report, request);
                List<String> folders = IrisPassGraph.usedFolders(report);
                if (folders.isEmpty()) System.out.println("[IRIS-SURVEY] pack=" + report.name() + " no program folders");
                for (String folder : folders) {
                    String scope = "[IRIS-SURVEY] pack=" + report.name() + " folder=" + (folder.isEmpty() ? "<root>" : folder);
                    IrisPassGraph.FullResult raster = IrisPassGraph.buildRasterFolder(src, report, settings, folder);
                    System.out.println(scope + " host=raster state=" + raster.status().state() + " detail=" + raster.status().detail());
                    IrisPassGraph.ParseResult result = IrisPassGraph.build(src, report, request, folder);
                    System.out.println(scope + " host=post state=" + result.status().state() + " detail=" + result.status().detail());
                }
            } catch (Exception error) {
                System.out.println("[IRIS-SURVEY] pack=" + pack.getFileName() + " error=" + error);
            }
        }
    }
}
