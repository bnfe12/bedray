package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostKind;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostState;
import io.github.andrexarlay.vulkancompat.shaderhost.ShaderHostStatus;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.GlslPreprocessor;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IncludeExpander;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisGbGlslTranslator;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisSourcePreprocessor;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisGlslTranslator;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniformBlock;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.IrisUniforms;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.SlangCompiler;
import io.github.andrexarlay.vulkancompat.shaderhost.glsl.SpirvCompiler;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackReport;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackScanException;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.PackSource;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ProgramName;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ScanLimits;
import io.github.andrexarlay.vulkancompat.shaderhost.pack.ShaderpackScanner;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Stage I3-lite (Step A scope): pass graph parser and validator for Iris fullscreen raster passes.
 * <p>
 * Discovers and orders all {@code composite*.fsh/vsh} and {@code final.fsh/vsh} passes from the shaders root folder.
 * If the pack requires features outside Step A (such as gbuffers, shadow passes, deferred passes, compute shaders,
 * geometry/tessellation shaders, dimension folders, SSBO, custom images/textures, or ray tracing), validation produces
 * an honest {@link ShaderHostState#UNSUPPORTED_PACK_FEATURES} status with details.
 * <p>
 * For supported packs, this class preprocesses live {@code #include}s/branches, translates GLSL to Vulkan GLSL 450 via {@link IrisGlslTranslator},
 * and compiles shaders to SPIR-V bytecode via {@link SpirvCompiler}.
 */
public final class IrisPassGraph {

    /** Dimension id Iris resolves before a world exists; the host builds every used folder and switches per dimension. */
    public static final String OVERWORLD = "minecraft:overworld";
    private static final Set<ProgramName.Family> FULLSCREEN_FAMILIES = Set.of(
        ProgramName.Family.PREPARE, ProgramName.Family.DEFERRED, ProgramName.Family.COMPOSITE, ProgramName.Family.FINAL);
    /** Fullscreen pass names in execution order: prepare*, then deferred*, then composite*; final comes last. */
    private static final Pattern FULLSCREEN_PATTERN = Pattern.compile("^(prepare|deferred|composite)(\\d*)(_[a-z])?$");
    private static final List<String> FULLSCREEN_ORDER = List.of("prepare", "deferred", "composite");
    private static final Pattern FINAL_PATTERN = Pattern.compile("^final(_[a-z])?$");
    private static final Pattern VEC2_TEXCOORD = Pattern.compile("\\b(?:varying|in)\\s+vec2\\s+texcoord\\b");

    /**
     * Represents a single fullscreen raster pass in the graph.
     */
    public record Pass(
        String name,
        ProgramName.Family family,
        int orderIndex,
        String vertexPath,
        String fragmentPath,
        String vertexSource,
        String fragmentSource,
        IrisGlslTranslator.Result vertexTranslation,
        IrisGlslTranslator.Result fragmentTranslation,
        ByteBuffer vertexSpirv,
        ByteBuffer fragmentSpirv
    ) {
        public boolean isFinal() {
            return family == ProgramName.Family.FINAL;
        }

        public List<Integer> drawBuffers() {
            return fragmentTranslation.drawBuffers();
        }

        public Set<String> allPushUsed() {
            Set<String> set = new TreeSet<>(vertexTranslation.pushUsed());
            set.addAll(fragmentTranslation.pushUsed());
            return Collections.unmodifiableSet(set);
        }

        public Set<Integer> allSamplerBindings() {
            Set<Integer> set = new TreeSet<>(vertexTranslation.samplerBindings());
            set.addAll(fragmentTranslation.samplerBindings());
            return Collections.unmodifiableSet(set);
        }

        public Set<String> allFrameUsed() {
            Set<String> set = new TreeSet<>(vertexTranslation.frameUsed());
            set.addAll(fragmentTranslation.frameUsed());
            return Collections.unmodifiableSet(set);
        }

        public Set<String> allWorldUsed() {
            Set<String> set = new TreeSet<>(vertexTranslation.worldUsed());
            set.addAll(fragmentTranslation.worldUsed());
            return Collections.unmodifiableSet(set);
        }

        /** Const/comment directives as Iris reads them: from the fragment source; a sampled gdepth from either stage. */
        public IrisRenderTargets.ProgramDirectives programDirectives() {
            return new IrisRenderTargets.ProgramDirectives(name, fragmentTranslation.directives(),
                fragmentTranslation.samplesGdepth() || vertexTranslation.samplesGdepth(), fragmentTranslation.gaux4Format());
        }
    }

    /**
     * Result of building or validating an {@link IrisPassGraph}.
     */
    public record ParseResult(
        boolean success,
        ShaderHostStatus status,
        IrisPassGraph graph
    ) {}

    private final String packName;
    private final String shadersRoot;
    private final String folder;
    private final List<Pass> passes;
    private final IrisPackOptions.Summary options;
    private final IrisRenderTargets.Resolution targets;
    private final IrisWorldUniforms.Constants worldConstants;

    public IrisPassGraph(String packName, String shadersRoot, List<Pass> passes) {
        this(packName, shadersRoot, "", passes, IrisPackOptions.Summary.defaults());
    }

    public IrisPassGraph(String packName, String shadersRoot, List<Pass> passes, IrisPackOptions.Summary options) {
        this(packName, shadersRoot, "", passes, options);
    }

    public IrisPassGraph(String packName, String shadersRoot, String folder, List<Pass> passes, IrisPackOptions.Summary options) {
        this.packName = Objects.requireNonNull(packName, "packName");
        this.shadersRoot = Objects.requireNonNull(shadersRoot, "shadersRoot");
        this.folder = Objects.requireNonNull(folder, "folder");
        this.passes = List.copyOf(passes);
        this.options = Objects.requireNonNull(options, "options");
        var directives = this.passes.stream()
            .filter(pass -> pass.fragmentTranslation() != null && pass.vertexTranslation() != null)
            .map(Pass::programDirectives).toList();
        this.targets = IrisRenderTargets.resolve(directives);
        this.worldConstants = IrisWorldUniforms.Constants.resolve(directives);
    }

    /** sunPathRotation and the wetness/dryness/eye-brightness half-lives the world block uses. */
    public IrisWorldUniforms.Constants worldConstants() { return worldConstants; }

    /** World uniform names any pass reads. */
    public Set<String> worldUsed() {
        Set<String> set = new TreeSet<>();
        passes.forEach(pass -> set.addAll(pass.allWorldUsed()));
        return Collections.unmodifiableSet(set);
    }

    public IrisPackOptions.Summary options() { return options; }

    /** colortex formats, clear/persistence and per-program mipmaps resolved from the passes' directives. */
    public IrisRenderTargets.Resolution targets() { return targets; }

    public String packName() {
        return packName;
    }

    public String shadersRoot() {
        return shadersRoot;
    }

    /** Program folder this graph was built from ({@code ""} = root, else e.g. {@code world0}). */
    public String folder() {
        return folder;
    }

    public List<Pass> passes() {
        return passes;
    }

    public int passCount() {
        return passes.size();
    }

    public List<Pass> compositePasses() {
        return passes.stream().filter(p -> p.family() == ProgramName.Family.COMPOSITE).toList();
    }

    public Pass finalPass() {
        return passes.stream().filter(Pass::isFinal).findFirst().orElse(null);
    }

    /**
     * Validates that the pack's declared structure and programs are supported within the Step A scope.
     * Returns {@link ShaderHostState#READY} if supported, or {@link ShaderHostState#UNSUPPORTED_PACK_FEATURES}
     * with an explanatory message if unsupported features are present.
     */
    public static ShaderHostStatus validate(PackReport report) {
        return validate(report, folderFor(report, OVERWORLD));
    }

    /**
     * Program folder Iris uses for a dimension. With {@code dimension.properties}: the folder whose id list contains the
     * dimension, else the folder listing {@code *}, else the root. Without it: the classic {@code world0} (overworld),
     * {@code world-1} (nether) and {@code world1} (end) folders when present, else the root. A mapped folder that holds no
     * programs resolves to the root. Returns {@code ""} for the root.
     */
    public static String folderFor(PackReport report, String dimensionId) {
        Map<String, List<String>> ids = report.dimensionIds();
        if (!ids.isEmpty()) {
            String wildcard = null;
            for (Map.Entry<String, List<String>> entry : ids.entrySet()) {
                if (entry.getValue().contains(dimensionId)) return programFolder(report, entry.getKey());
                if (wildcard == null && entry.getValue().contains("*")) wildcard = entry.getKey();
            }
            return wildcard == null ? "" : programFolder(report, wildcard);
        }
        String classic = switch (dimensionId) {
            case OVERWORLD -> "world0";
            case "minecraft:the_nether" -> "world-1";
            case "minecraft:the_end" -> "world1";
            case null, default -> null;
        };
        return classic == null ? "" : programFolder(report, classic);
    }

    /** Folders the pack actually uses for some dimension, root last; each needs its own compiled graph. */
    public static List<String> usedFolders(PackReport report) {
        Set<String> folders = new java.util.LinkedHashSet<>();
        if (!report.dimensionIds().isEmpty()) {
            for (String folder : report.dimensionIds().keySet()) folders.add(programFolder(report, folder));
            if (report.dimensionIds().values().stream().noneMatch(list -> list.contains("*"))) folders.add("");
        } else {
            for (String dimension : List.of(OVERWORLD, "minecraft:the_nether", "minecraft:the_end")) folders.add(folderFor(report, dimension));
            folders.add("");
        }
        // Only folders with programs are buildable; the root may be empty when every dimension has its own folder.
        folders.removeIf(folder -> programsIn(report, folder).isEmpty());
        return List.copyOf(folders);
    }

    private static String programFolder(PackReport report, String folder) {
        return programsIn(report, folder).isEmpty() ? "" : folder;
    }

    /** Programs of one folder. Iris reads a dimension's programs from its folder alone; the root is not merged in. */
    static SortedMap<String, Set<ProgramName.Stage>> programsIn(PackReport report, String folder) {
        SortedMap<String, Set<ProgramName.Stage>> programs = report.dimensions().get(folder);
        return programs == null ? Collections.emptySortedMap() : programs;
    }

    /**
     * Validates one folder's programs against what this host executes: the fullscreen {@code prepare*}, {@code deferred*},
     * {@code composite*} and {@code final} passes. Distant Horizons ({@code dh_*}) and Colorwheel ({@code clrwl_*}) programs
     * are inactive without those mods and are ignored.
     * Geometry ({@code gbuffers_*}, {@code shadow}) and compute programs are refused by name until the host runs them.
     */
    public static ShaderHostStatus validate(PackReport report, String folder) {
        Objects.requireNonNull(report, "report");
        List<String> unsupported = new ArrayList<>();

        if (!report.propertiesConditional() && !report.requiredFeatures().isEmpty()) unsupported.add("required Iris features " + report.requiredFeatures());

        // 2. Ray tracing: not supported in raster step A.
        if (report.rtModel() != PackReport.RtModel.NONE) {
            unsupported.add("ray tracing (" + report.rtModel() + ")");
        }
        if (!report.propertiesConditional() && !report.rtDispatch().isEmpty()) {
            unsupported.add("vulkanite rt passes " + report.rtDispatch().keySet());
        }

        // 3. Storage buffers and custom images/textures.
        if (!report.propertiesConditional() && (!report.bufferObjects().isEmpty() || report.requiredFeatures().contains("SSBO"))) {
            unsupported.add("SSBO buffer objects " + report.bufferObjects());
        }
        if (!report.propertiesConditional() && (!report.customImages().isEmpty() || report.requiredFeatures().contains("CUSTOM_IMAGES"))) {
            unsupported.add("custom images " + report.customImages());
        }
        if (!report.propertiesConditional() && !report.customTextures().isEmpty()) {
            unsupported.add("custom textures " + report.customTextures());
        }

        // 4. Programs of the dimension's folder: fullscreen passes run, Distant Horizons programs are inactive.
        SortedMap<String, Set<ProgramName.Stage>> folderPrograms = programsIn(report, folder);
        if (folderPrograms.isEmpty()) {
            unsupported.add("no programs found in shaders " + (folder.isEmpty() ? "root" : folder + "/"));
        } else {
            List<String> forbiddenPrograms = new ArrayList<>();
            List<String> forbiddenStages = new ArrayList<>();
            List<String> missingFragment = new ArrayList<>();
            for (Map.Entry<String, Set<ProgramName.Stage>> entry : folderPrograms.entrySet()) {
                String prog = entry.getKey();
                Set<ProgramName.Stage> stages = entry.getValue();
                ProgramName pn = null;
                for (ProgramName.Stage st : stages) {
                    pn = ProgramName.classify(prog + "." + st.ext);
                    if (pn != null) break;
                }
                // Iris loads dh_* only with Distant Horizons and clrwl_* only with Colorwheel installed; without those
                // mods the programs are inactive, so they neither run nor block the pack.
                if (pn != null && (pn.family() == ProgramName.Family.DISTANT_HORIZONS
                    || pn.family() == ProgramName.Family.COLORWHEEL)) continue;
                if (pn == null || !FULLSCREEN_FAMILIES.contains(pn.family())) {
                    forbiddenPrograms.add(prog + " (" + (pn == null ? "unknown" : pn.family()) + ")");
                    continue;
                }
                for (ProgramName.Stage st : stages) {
                    if (st != ProgramName.Stage.VERTEX && st != ProgramName.Stage.FRAGMENT) {
                        forbiddenStages.add(prog + "." + st.ext);
                    }
                }
                if (!stages.contains(ProgramName.Stage.FRAGMENT)) {
                    missingFragment.add(prog);
                }
            }
            if (!forbiddenPrograms.isEmpty()) {
                unsupported.add("unsupported programs: " + forbiddenPrograms
                    + " (the host runs prepare*, deferred*, composite* and final; the geometry stage for gbuffers_*/shadow"
                    + " and compute programs are not implemented yet)");
            }
            if (!forbiddenStages.isEmpty()) {
                unsupported.add("unsupported shader stages: " + forbiddenStages);
            }
            if (!missingFragment.isEmpty()) {
                unsupported.add("programs missing fragment shader (.fsh): " + missingFragment);
            }
        }

        if (!unsupported.isEmpty()) {
            return ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack " + report.name() + " has unsupported features: " + String.join("; ", unsupported));
        }

        return ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.READY, "pack structure is supported for step A");
    }

    /**
     * Builds and compiles the {@link IrisPassGraph} from a {@link PackSource} and pre-scanned {@link PackReport}.
     */
    public static ParseResult build(PackSource src, PackReport report) throws IOException {
        return build(src, report, IrisPackOptions.Request.defaults());
    }

    public static ParseResult build(PackSource src, PackReport report, IrisPackOptions.Request request) throws IOException {
        return build(src, report, request, folderFor(report, OVERWORLD));
    }

    /** Builds the graph of one program folder ({@code ""} = root); see {@link #folderFor} and {@link #usedFolders}. */
    public static ParseResult build(PackSource src, PackReport report, IrisPackOptions.Request request, String folder) throws IOException {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(folder, "folder");

        // 1. Initial structural validation
        ShaderHostStatus validation = validate(report, folder);
        if (validation.state() != ShaderHostState.READY) {
            return new ParseResult(false, validation, null);
        }

        SortedMap<String, Set<ProgramName.Stage>> rootPrograms = programsIn(report, folder);
        if (rootPrograms.isEmpty()) {
            return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack " + report.name() + " has no programs"), null);
        }
        String programRoot = report.shadersRoot() + (folder.isEmpty() ? "" : folder + "/");

        IrisPackOptions configuration;
        try { configuration = IrisPackOptions.resolve(src, report, request); }
        catch (PackScanException e) { return new ParseResult(false,
            ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES, "pack options: " + e.getMessage()), null); }
        catch (SpirvCompiler.SpirvCompileException e) { return new ParseResult(false,
            ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED, "pack properties: " + e.errorLog()), null); }
        {
            var properties = configuration.properties();
            List<String> unsupportedKeys = properties.keys().stream().filter(key ->
                !key.equals("screen") && !key.startsWith("screen.") && !key.equals("sliders")
                && !key.startsWith("profile.") && !key.equals("iris.features.optional")
                && !(key.equals("iris.features.required") && properties.all(key).stream().allMatch(String::isBlank))
                && !(key.startsWith("program.") && key.endsWith(".enabled"))).toList();
            if (!unsupportedKeys.isEmpty()) return new ParseResult(false,
                ShaderHostStatus.of(ShaderHostKind.IRIS,ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    "unimplemented shader properties: " + unsupportedKeys),null);
        }

        // 2. Discover and sort the fullscreen passes (prepare*, deferred*, composite*) and final
        List<String> compositeNames = new ArrayList<>();
        List<String> finalNames = new ArrayList<>();

        for (String prog : rootPrograms.keySet()) {
            Matcher mc = FULLSCREEN_PATTERN.matcher(prog);
            if (mc.matches()) {
                compositeNames.add(prog);
                continue;
            }
            Matcher mf = FINAL_PATTERN.matcher(prog);
            if (mf.matches()) {
                finalNames.add(prog);
            }
        }

        compositeNames.sort((a, b) -> {
            Matcher ma = FULLSCREEN_PATTERN.matcher(a);
            Matcher mb = FULLSCREEN_PATTERN.matcher(b);
            ma.matches();
            mb.matches();
            int cmp = Integer.compare(FULLSCREEN_ORDER.indexOf(ma.group(1)), FULLSCREEN_ORDER.indexOf(mb.group(1)));
            if (cmp != 0) return cmp;
            int numA = ma.group(2).isEmpty() ? 0 : Integer.parseInt(ma.group(2));
            int numB = mb.group(2).isEmpty() ? 0 : Integer.parseInt(mb.group(2));
            cmp = Integer.compare(numA, numB);
            if (cmp != 0) return cmp;
            String subA = ma.group(3) == null ? "" : ma.group(3);
            String subB = mb.group(3) == null ? "" : mb.group(3);
            cmp = subA.compareTo(subB);
            return cmp != 0 ? cmp : a.compareTo(b);
        });

        finalNames.sort((a, b) -> {
            Matcher ma = FINAL_PATTERN.matcher(a);
            Matcher mb = FINAL_PATTERN.matcher(b);
            ma.matches();
            mb.matches();
            String subA = ma.group(1) == null ? "" : ma.group(1);
            String subB = mb.group(1) == null ? "" : mb.group(1);
            int cmp = subA.compareTo(subB);
            return cmp != 0 ? cmp : a.compareTo(b);
        });

        List<String> orderedPasses = new ArrayList<>(compositeNames);
        orderedPasses.addAll(finalNames);
        orderedPasses.removeIf(configuration.summary().disabledPrograms()::contains);

        if (orderedPasses.isEmpty()) {
            return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.DISABLED_FOR_SESSION,
                "pack " + report.name() + " has no enabled prepare, deferred, composite or final passes"), null);
        }

        if (orderedPasses.size() > IrisPostExecutor.MAX_PASS_SETS || orderedPasses.stream().filter(p -> p.startsWith("final")).count() > 1)
            return new ParseResult(false,ShaderHostStatus.of(ShaderHostKind.IRIS,ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "post host supports at most 32 passes and one final pass"),null);

        Map<String, String> environment = IrisPackOptions.environment();
        List<String> macroNotes = new ArrayList<>();
        {
            String sources = packShaderText(src, report);
            for (var missing : IrisStandardMacros.current().unavailable().entrySet()) {
                if (Pattern.compile("\\b" + missing.getKey() + "\\b").matcher(sources).find())
                    return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                        "engine macro " + missing.getKey() + " is referenced but unavailable: " + missing.getValue()), null);
            }
            for (String family : IrisStandardMacros.NOT_DEFINED_FAMILIES) {
                if (Pattern.compile("\\b" + family).matcher(sources).find())
                    macroNotes.add(family + (family.endsWith("_") ? "*" : "") + " is not defined on this host");
            }
        }
        // 3. Translate and compile each pass in sequence
        List<Pass> passes = new ArrayList<>();
        int passOrder = 0;

        for (String passName : orderedPasses) {
            ProgramName.Family family = ProgramName.classify(passName + ".fsh").family();
            String fshPath = programRoot + passName + ".fsh";

            if (!src.entries().contains(fshPath)) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    "pass " + passName + " is missing required fragment shader " + fshPath), null);
            }

            // Resolve macros/conditions before inspecting declarations or draw-buffer directives.
            String expandedFsh;
            try {
                expandedFsh = IrisSourcePreprocessor.preprocess(report.shadersRoot(), fshPath,
                    configuration::readSource, IrisGlslTranslator.Stage.FRAGMENT, environment);
            } catch (PackScanException e) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    "failed preprocessing " + fshPath + ": " + e.getMessage()), null);
            } catch (SpirvCompiler.SpirvCompileException e) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED,
                    "failed preprocessing " + fshPath + ": " + e.errorLog()), null);
            }

            // Expand or synthesize vertex shader
            String vshPath = programRoot + passName + ".vsh";
            String expandedVsh;
            if (src.entries().contains(vshPath)) {
                try {
                    expandedVsh = IrisSourcePreprocessor.preprocess(report.shadersRoot(), vshPath,
                        configuration::readSource, IrisGlslTranslator.Stage.VERTEX, environment);
                } catch (PackScanException e) {
                    return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                        "failed preprocessing " + vshPath + ": " + e.getMessage()), null);
                } catch (SpirvCompiler.SpirvCompileException e) {
                    return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED,
                        "failed preprocessing " + vshPath + ": " + e.errorLog()), null);
                }
            } else {
                expandedVsh = defaultFullscreenVertexShader(expandedFsh);
                vshPath = vshPath + " [default]";
            }

            // Translate vertex shader to Vulkan GLSL 450
            Map<String, Integer> varyingLocations = new LinkedHashMap<>();
            IrisGlslTranslator.Result vResult = IrisGlslTranslator.translate(expandedVsh, IrisGlslTranslator.Stage.VERTEX,
                varyingLocations, passName + ".vsh");
            if (!vResult.unsupported().isEmpty()) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    passName + ".vsh unsupported features: " + vResult.unsupported()), null);
            }

            // Translate fragment shader to Vulkan GLSL 450 (using vertex varyings)
            IrisGlslTranslator.Result fResult = IrisGlslTranslator.translate(expandedFsh, IrisGlslTranslator.Stage.FRAGMENT,
                vResult.varyings(), passName + ".fsh");
            if (!fResult.unsupported().isEmpty()) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    passName + ".fsh unsupported features: " + fResult.unsupported()), null);
            }

            Set<String> interfaceErrors = IrisGlslTranslator.validateInterface(vResult, fResult);
            if (!interfaceErrors.isEmpty()) return new ParseResult(false,
                ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    passName + " incompatible stages: " + interfaceErrors), null);

            // Compile vertex to SPIR-V
            ByteBuffer vSpv;
            try {
                vSpv = SpirvCompiler.compile(vResult.source(), IrisGlslTranslator.Stage.VERTEX, passName + ".vsh");
            } catch (SpirvCompiler.SpirvCompileException e) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED,
                    passName + ".vsh compile error: " + e.errorLog()), null);
            }

            // Compile fragment to SPIR-V
            ByteBuffer fSpv;
            try {
                fSpv = SpirvCompiler.compile(fResult.source(), IrisGlslTranslator.Stage.FRAGMENT, passName + ".fsh");
            } catch (SpirvCompiler.SpirvCompileException e) {
                return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED,
                    passName + ".fsh compile error: " + e.errorLog()), null);
            }

            passes.add(new Pass(passName, family, passOrder++, vshPath, fshPath, expandedVsh, expandedFsh,
                vResult, fResult, vSpv, fSpv));
        }

        IrisPassGraph graph = new IrisPassGraph(report.name(), report.shadersRoot(), folder, passes, configuration.summary());
        if (!graph.targets().problems().isEmpty())
            return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "render target directives: " + String.join("; ", graph.targets().problems())), null);
        if (!graph.worldConstants().problems().isEmpty())
            return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack constants: " + String.join("; ", graph.worldConstants().problems())), null);
        try { IrisResourcePlan.build(graph); }
        catch (IllegalArgumentException error) {
            return new ParseResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS,
                ShaderHostState.UNSUPPORTED_PACK_FEATURES, error.getMessage()), null);
        }
        return new ParseResult(true, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.READY,
            "all " + passes.size() + " passes (" + orderedPasses + ") translated and compiled to SPIR-V"
                + (macroNotes.isEmpty() ? "" : "; " + String.join("; ", macroNotes))), graph);
    }

    /** Raw text of the pack's shader sources (bounded by the pack limits), for macro-reference checks. */
    private static String packShaderText(PackSource src, PackReport report) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (String entry : src.entries()) {
            if (entry.startsWith(report.shadersRoot()) && entry.matches(".*\\.(?:vsh|fsh|csh|gsh|glsl|inc)$")) {
                sb.append(new String(src.read(entry), java.nio.charset.StandardCharsets.UTF_8)).append('\n');
                if (sb.length() > IrisSourcePreprocessor.MAX_SOURCE_CHARS) break;
            }
        }
        return sb.toString();
    }

    /**
     * Convenience method to scan and build directly from a {@link PackSource}.
     */
    public static ParseResult build(PackSource src) throws IOException {
        PackReport report = ShaderpackScanner.scan(src);
        return build(src, report);
    }

    /**
     * Convenience method to open, scan, and build from a filesystem {@link Path}.
     */
    public static ParseResult build(Path packPath, ScanLimits limits) throws IOException {
        try (PackSource src = PackSource.open(packPath, limits)) {
            return build(src, ShaderpackScanner.scan(src), IrisPackOptions.readRequest(packPath));
        }
    }

    /**
     * Synthesizes the default fullscreen vertex shader according to the OptiFine/Iris specification,
     * ensuring varying texcoord matches the dimension used by the fragment shader.
     */
    public static String defaultFullscreenVertexShader(String fragmentSource) {
        String cleanFsh = IrisGlslTranslator.stripCommentsPreservingLines(fragmentSource);
        boolean isVec2 = VEC2_TEXCOORD.matcher(cleanFsh).find();
        if (isVec2) {
            return String.join("\n",
                "#version 120",
                "varying vec2 texcoord;",
                "void main() {",
                "    gl_Position = ftransform();",
                "    texcoord = gl_MultiTexCoord0.xy;",
                "}",
                "");
        }
        return String.join("\n",
            "#version 120",
            "varying vec4 texcoord;",
            "void main() {",
            "    gl_Position = ftransform();",
            "    texcoord = gl_MultiTexCoord0;",
            "}",
            "");
    }

    // ---- Raster-core full graph (shadow -> gbuffers -> deferred -> composite -> final) ----

    /** Iris gbuffers draw order; unknown gbuffers_* names sort after these, alphabetically. */
    private static final List<String> GBUFFER_ORDER = List.of(
        "gbuffers_basic", "gbuffers_textured", "gbuffers_textured_lit", "gbuffers_skybasic", "gbuffers_skytextured",
        "gbuffers_clouds", "gbuffers_terrain", "gbuffers_terrain_solid", "gbuffers_terrain_cutout", "gbuffers_terrain_cutout_mipped",
        "gbuffers_damagedblock", "gbuffers_block", "gbuffers_beaconbeam", "gbuffers_item", "gbuffers_water",
        "gbuffers_armor_glint", "gbuffers_entities", "gbuffers_entities_glowing", "gbuffers_spidereyes", "gbuffers_hand",
        "gbuffers_hand_water", "gbuffers_weather", "gbuffers_lightning");

    private static final Pattern DEFERRED_PATTERN = Pattern.compile("^deferred(\\d*)(_[a-z])?$");

    /** One raster-core pass: geometry (gbuffers/shadow) or fullscreen (deferred/composite/final), translated and compiled. */
    public record FullPass(
        String name,
        ProgramName.Family family,
        int orderIndex,
        String vertexPath,
        String fragmentPath,
        String vertexSource,
        String fragmentSource,
        IrisGbGlslTranslator.Result vertexTranslation,
        IrisGbGlslTranslator.Result fragmentTranslation,
        ByteBuffer vertexSpirv,
        ByteBuffer fragmentSpirv
    ) {
        public boolean fullscreen() {
            return isRasterFullscreen(family);
        }

        boolean afterOpaqueGeometry() {
            return rasterRank(name, family) >= rasterRank("deferred", ProgramName.Family.DEFERRED);
        }

        public List<Integer> drawBuffers() {
            return fragmentTranslation.drawBuffers();
        }

        /** Union of both stages' UBO members (declaration order: vertex first). Types must agree between stages. */
        public Map<String, String> allUboUsed() {
            Map<String, String> union = new LinkedHashMap<>(vertexTranslation.uboUsed());
            union.putAll(fragmentTranslation.uboUsed());
            return Collections.unmodifiableMap(union);
        }

        public Set<Integer> allSamplerBindings() {
            Set<Integer> set = new TreeSet<>(vertexTranslation.samplerBindings());
            set.addAll(fragmentTranslation.samplerBindings());
            return Collections.unmodifiableSet(set);
        }

        /** Absolute byte offset of every UBO member this pass uses (canonical region + pack expression tail). */
        public Map<String, Integer> uboOffsets() {
            Map<String, Integer> union = new LinkedHashMap<>(vertexTranslation.uboOffsets());
            union.putAll(fragmentTranslation.uboOffsets());
            return Collections.unmodifiableMap(union);
        }

        /** Total UBO size this pass needs (max of both stages, rounded to 16). */
        public int uboBytes() {
            return Math.max(vertexTranslation.uboBytes(), fragmentTranslation.uboBytes());
        }
    }

    /**
     * @param passes  ordered shadow -> gbuffers -> deferred -> composite -> final
     * @param skipped programs not run, with reason (disabled by pack options, or optional family not enabled)
     */
    public record FullResult(boolean success, ShaderHostStatus status, List<FullPass> passes, List<String> skipped) {}

    public static FullResult build(PackSource src, PackReport report, IrisPackSettings settings) throws IOException {
        return build(src, report, settings, OVERWORLD);
    }

    /**
     * Builds the raster-core graph for the program folder selected by Iris's dimension rules.
     */
    public static FullResult build(PackSource src, PackReport report, IrisPackSettings settings, String worldDimension) throws IOException {
        return buildRasterFolder(src, report, settings, folderFor(report, worldDimension));
    }

    /** Builds one complete program set, identified by its folder in the pack. */
    public static FullResult buildRasterFolder(PackSource src, PackReport report, IrisPackSettings settings, String folder) throws IOException {
        Objects.requireNonNull(src, "src");
        Objects.requireNonNull(report, "report");
        Objects.requireNonNull(settings, "settings");

        List<String> unsupported = new ArrayList<>();
        if (report.rtModel() != PackReport.RtModel.NONE) {
            unsupported.add("ray tracing (" + report.rtModel() + ")");
        }
        if (!report.rtDispatch().isEmpty()) {
            unsupported.add("vulkanite rt passes " + report.rtDispatch().keySet());
        }
        Set<String> buffers = settings.declaredResources("bufferObject.");
        if (!buffers.isEmpty()) {
            unsupported.add("SSBO buffer objects " + buffers);
        }
        Set<String> images = settings.declaredResources("image.");
        if (!images.isEmpty()) {
            unsupported.add("custom images " + images);
        }
        Set<String> required = settings.requiredFeatures();
        if (!required.isEmpty()) {
            unsupported.add("required Iris features " + required);
        }
        if (!unsupported.isEmpty()) {
            return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack " + report.name() + " has unsupported features: " + String.join("; ", unsupported)), List.of(), List.of());
        }

        SortedMap<String, Set<ProgramName.Stage>> programs = programsIn(report, folder);

        List<String> skipped = new ArrayList<>();
        List<String> ordered = new ArrayList<>();
        Map<String, ProgramName.Family> families = new LinkedHashMap<>();
        for (var program : programs.entrySet()) {
            String prog = program.getKey();
            Set<ProgramName.Stage> stages = program.getValue();
            ProgramName pn = null;
            for (ProgramName.Stage st : stages) {
                pn = ProgramName.classify(prog + "." + st.ext);
                if (pn != null) break;
            }
            if (pn == null) {
                skipped.add(prog + " (unknown program)");
                continue;
            }
            boolean enabled = settings.isProgramEnabled(prog)
                && settings.isProgramEnabled(folder, prog) && settings.isProgramEnabled("", prog);
            if (!enabled) {
                skipped.add(prog + " (disabled by pack options)");
                continue;
            }
            ProgramName.Family family = pn.family();
            if (family == ProgramName.Family.DISTANT_HORIZONS || family == ProgramName.Family.COLORWHEEL) {
                skipped.add(prog + " (optional " + family + " integration not provided)");
                continue;
            }
            if (family != ProgramName.Family.SHADOW && family != ProgramName.Family.GBUFFERS && !isRasterFullscreen(family)) {
                unsupported.add(prog + " (" + family + " is outside the raster core)");
                continue;
            }
            for (ProgramName.Stage st : stages) {
                if (st != ProgramName.Stage.VERTEX && st != ProgramName.Stage.FRAGMENT) {
                    unsupported.add(prog + "." + st.ext + " (" + st + " stage is outside the raster core)");
                }
            }
            if (!stages.contains(ProgramName.Stage.FRAGMENT)) {
                unsupported.add(prog + " missing fragment shader (.fsh)");
                continue;
            }
            families.put(prog, family);
            ordered.add(prog);
        }
        if (!unsupported.isEmpty()) {
            return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack " + report.name() + " has unsupported features: " + String.join("; ", unsupported)), List.of(), skipped);
        }

        final String terrainProgram = "gbuffers_terrain";
        String terrainSource = terrainProgram;
        boolean terrainEnabled = settings.isProgramEnabled(terrainProgram) && settings.isProgramEnabled(folder, terrainProgram)
            && settings.isProgramEnabled("", terrainProgram);
        if (terrainEnabled && !programs.containsKey(terrainProgram)
            && ordered.stream().noneMatch(name -> name.startsWith(terrainProgram + "_"))) {
            for (String fallback : List.of("gbuffers_textured_lit", "gbuffers_textured", "gbuffers_basic")) {
                if (families.containsKey(fallback)) {
                    terrainSource = fallback;
                    ordered.add(terrainProgram);
                    families.put(terrainProgram, ProgramName.Family.GBUFFERS);
                    break;
                }
            }
        }

        ordered.sort((a, b) -> {
            int fa = rasterRank(a, families.get(a));
            int fb = rasterRank(b, families.get(b));
            if (fa != fb) return Integer.compare(fa, fb);
            // Opaque and translucent gbuffers each retain their own phase order.
            if (families.get(a) == ProgramName.Family.GBUFFERS) {
                int ia = GBUFFER_ORDER.indexOf(a);
                int ib = GBUFFER_ORDER.indexOf(b);
                if (ia < 0) ia = GBUFFER_ORDER.size();
                if (ib < 0) ib = GBUFFER_ORDER.size();
                if (ia != ib) return Integer.compare(ia, ib);
                return a.compareTo(b);
            }
            return Integer.compare(passNumber(a), passNumber(b)) != 0
                ? Integer.compare(passNumber(a), passNumber(b)) : a.compareTo(b);
        });

        Map<String, Integer> textureBindings = IrisUniforms.customTextureBindings(settings.customTextureDirectives().keySet());
        IrisUniformBlock.Layout exprLayout = IrisUniformBlock.layout(settings.expressionUniforms());
        Map<String, String> defines = IrisStandardMacros.rasterMacros();
        Map<String, String> options = settings.options();

        IncludeExpander expander = new IncludeExpander(report.shadersRoot(), entry -> new String(src.read(entry), StandardCharsets.UTF_8));
        List<FullPass> passes = new ArrayList<>();
        int orderIndex = 0;
        for (String prog : ordered) {
            ProgramName.Family family = families.get(prog);
            String shaderName = prog.equals(terrainProgram) ? terrainSource : prog;
            String base = report.shadersRoot() + (folder.isEmpty() ? "" : folder + "/") + shaderName;
            String fshPath = base + ".fsh";
            String vshPath = base + ".vsh";
            String expandedFsh;
            String expandedVsh;
            try {
                expandedFsh = GlslPreprocessor.process(GlslPreprocessor.applyOptions(expander.expand(fshPath), options), defines);
                if (src.entries().contains(vshPath)) {
                    expandedVsh = GlslPreprocessor.process(GlslPreprocessor.applyOptions(expander.expand(vshPath), options), defines);
                } else {
                    boolean fullscreen = isRasterFullscreen(family);
                    expandedVsh = GlslPreprocessor.process(fullscreen ? defaultFullscreenVertexShader(expandedFsh) : defaultGeometryVertexShader(), defines);
                    vshPath = vshPath + " [default]";
                }
            } catch (PackScanException e) {
                return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    "failed expanding " + prog + ": " + e.getMessage()), List.of(), skipped);
            }

            boolean fullscreen = isRasterFullscreen(family);
            boolean shadow = family == ProgramName.Family.SHADOW;
            Map<String, Integer> customSamplers = textureBindingsForPass(settings, textureBindings, family);
            Map<String, Integer> varyingLocations = new LinkedHashMap<>();
            IrisGbGlslTranslator.Result vResult = IrisGbGlslTranslator.translate(expandedVsh, IrisGlslTranslator.Stage.VERTEX,
                varyingLocations, prog + ".vsh", fullscreen, shadow, customSamplers, exprLayout);
            if (!vResult.unsupported().isEmpty()) {
                return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    prog + ".vsh unsupported features: " + vResult.unsupported()), List.of(), skipped);
            }
            String alphaTest = settings.rasterAlphaTest(folder, shaderName);
            if (alphaTest == null && !shaderName.equals(prog)) alphaTest = settings.rasterAlphaTest(folder, prog);
            IrisGbGlslTranslator.Result fResult = IrisGbGlslTranslator.translate(expandedFsh, IrisGlslTranslator.Stage.FRAGMENT,
                vResult.varyings(), prog + ".fsh", fullscreen, shadow, customSamplers, exprLayout,
                alphaTest);
            if (!fResult.unsupported().isEmpty()) {
                return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    prog + ".fsh unsupported features: " + fResult.unsupported()), List.of(), skipped);
            }
            if ((family == ProgramName.Family.FINAL && fResult.drawBuffers().size() != 1)
                || (shadow && fResult.drawBuffers().stream().anyMatch(target -> target >= 2))) {
                return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                    prog + " has unsupported draw buffers: " + fResult.drawBuffers()), List.of(), skipped);
            }
            for (Map.Entry<String, String> e : fResult.uboUsed().entrySet()) {
                String vt = vResult.uboUsed().get(e.getKey());
                if (vt != null && !vt.equals(e.getValue())) {
                    return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                        prog + " uniform " + e.getKey() + " declared " + vt + " in vertex but " + e.getValue() + " in fragment"),
                        List.of(), skipped);
                }
            }

            ByteBuffer vSpv;
            ByteBuffer fSpv;
            try {
                vSpv = compileRaster(vResult.source(), "vertex", prog + ".vsh");
                fSpv = compileRaster(fResult.source(), "fragment", prog + ".fsh");
            } catch (SpirvCompiler.SpirvCompileException e) {
                return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.COMPILE_FAILED,
                    prog + " compile error: " + e.errorLog()), List.of(), skipped);
            }
            passes.add(new FullPass(prog, family, orderIndex++, vshPath, fshPath, expandedVsh, expandedFsh, vResult, fResult, vSpv, fSpv));
        }

        if (passes.isEmpty()) {
            return new FullResult(false, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.UNSUPPORTED_PACK_FEATURES,
                "pack " + report.name() + " has no enabled raster-core programs"), List.of(), skipped);
        }
        return new FullResult(true, ShaderHostStatus.of(ShaderHostKind.IRIS, ShaderHostState.READY,
            "all " + passes.size() + " raster-core passes (" + ordered + ") translated and compiled to SPIR-V"), passes, skipped);
    }

    private static Map<String, Integer> textureBindingsForPass(IrisPackSettings settings, Map<String, Integer> bindings,
                                                               ProgramName.Family family) {
        String stage = switch (family) {
            case GBUFFERS, SHADOW -> "gbuffers";
            case FINAL -> "composite";
            default -> family.name().toLowerCase(java.util.Locale.ROOT);
        };
        Map<String, Integer> active = new LinkedHashMap<>();
        for (var entry : bindings.entrySet()) {
            String key = entry.getKey();
            if (key.indexOf('.') == -1) active.put(key, entry.getValue());
        }
        String prefix = stage + ".";
        for (var entry : bindings.entrySet()) {
            String key = entry.getKey();
            if (key.startsWith(prefix)) {
                String sampler = key.substring(prefix.length());
                if (settings.customTexturePixels(key) != null || !IrisUniforms.GB_SAMPLERS.containsKey(sampler)) {
                    active.put(sampler, entry.getValue());
                }
            }
        }
        return active;
    }

    private static boolean isRasterFullscreen(ProgramName.Family family) {
        return switch (family) {
            case BEGIN, PREPARE, DEFERRED, COMPOSITE, FINAL -> true;
            default -> false;
        };
    }

    private static int rasterRank(String program, ProgramName.Family family) {
        return switch (family) {
            case BEGIN -> 0;
            case SHADOW -> 1;
            case PREPARE -> 2;
            case GBUFFERS -> program.equals("gbuffers_water") || program.endsWith("_translucent") ? 5 : 3;
            case DEFERRED -> 4;
            case COMPOSITE -> 6;
            case FINAL -> 7;
            default -> throw new IllegalArgumentException("Unsupported raster program family: " + family);
        };
    }

    private static int passNumber(String name) {
        Matcher m = Pattern.compile("^(?:deferred|composite)(\\d+)").matcher(name);
        return m.find() ? Integer.parseInt(m.group(1)) : 0;
    }

    /** slangc GLSL frontend when available (owner directive: prefer Slang), shaderc fallback. */
    private static ByteBuffer compileRaster(String source, String stage, String name) throws SpirvCompiler.SpirvCompileException {
        IrisGlslTranslator.Stage glslStage = "fragment".equals(stage) ? IrisGlslTranslator.Stage.FRAGMENT : IrisGlslTranslator.Stage.VERTEX;
        if (SlangCompiler.available()) {
            try {
                return SlangCompiler.compileGlsl450(source, stage, "main", name);
            } catch (SlangCompiler.SlangCompileException e) {
                // slangc's GLSL frontend rejects some valid Vulkan GLSL (e.g. explicit UBO member offsets); shaderc is authoritative.
                return SpirvCompiler.compile(source, glslStage, name);
            }
        }
        return SpirvCompiler.compile(source, glslStage, name);
    }

    /** Default gbuffers/shadow vertex when the pack omits the .vsh: position/color/uv passthrough. */
    public static String defaultGeometryVertexShader() {
        return String.join("\n",
            "#version 120",
            "attribute vec3 vaPosition;",
            "attribute vec4 vaColor;",
            "attribute vec2 vaUV0;",
            "varying vec2 texcoord;",
            "varying vec4 color;",
            "void main() {",
            "    gl_Position = ftransform();",
            "    texcoord = vaUV0;",
            "    color = vaColor;",
            "}",
            "");
    }
}
