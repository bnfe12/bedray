package io.github.andrexarlay.vulkancompat.shaderhost.mosaic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Slang side of Mosaic: turns GLSL node code into Slang (so every function and effect also has a Slang body), finds
 * slangc, and compiles the generated Slang shader to SPIR-V with errors mapped back to nodes and node-code lines, like
 * {@link MosaicShaderCheck} does for GLSL. The studio uses it to hand the game ready SPIR-V.
 */
public final class MosaicSlang {

    private MosaicSlang() {}

    // ---------------------------------------------------------------- GLSL -> Slang node code

    private static final String[][] WORDS = {
        {"vec2", "float2"}, {"vec3", "float3"}, {"vec4", "float4"}, {"ivec2", "int2"}, {"ivec3", "int3"}, {"ivec4", "int4"},
        {"uvec2", "uint2"}, {"uvec3", "uint3"}, {"uvec4", "uint4"}, {"bvec2", "bool2"}, {"bvec3", "bool3"}, {"bvec4", "bool4"},
        {"mat2", "float2x2"}, {"mat3", "float3x3"}, {"mat4", "float4x4"},
        {"mix", "lerp"}, {"fract", "frac"}, {"mod", "glslMod"}, {"inversesqrt", "rsqrt"}, {"dFdx", "ddx"}, {"dFdy", "ddy"}};

    /**
     * Translates the GLSL subset node code uses into Slang: type names, renamed intrinsics and two-argument {@code atan}.
     * Matrix products and GLSL vector relational functions are not translated: such code should carry its own Slang body.
     */
    public static String fromGlsl(String glsl) {
        String s = glsl;
        for (String[] w : WORDS) s = s.replaceAll("\\b" + w[0] + "\\b", w[1]);
        StringBuilder out = new StringBuilder();
        Matcher m = Pattern.compile("\\batan\\s*\\(").matcher(s);
        int last = 0;
        while (m.find()) {
            int open = m.end() - 1, depth = 0, commas = 0, i = open;
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(') depth++;
                else if (c == ')' && --depth == 0) break;
                else if (c == ',' && depth == 1) commas++;
            }
            out.append(s, last, m.start()).append(commas == 1 ? "atan2(" : "atan(");
            last = m.end();
        }
        out.append(s.substring(last));
        return out.toString();
    }

    // ---------------------------------------------------------------- slangc

    /** slangc from a configured path, -Dbedray.slangc / BEDRAY_SLANGC / PATH, or the usual SDK folders; null when absent. */
    public static Path locate(String configured) {
        if (configured != null && !configured.isBlank() && Files.isRegularFile(Path.of(configured))) return Path.of(configured);
        Path found = io.github.andrexarlay.vulkancompat.shaderhost.glsl.SlangCompiler.locate();
        if (found != null && Files.isRegularFile(found)) return found;
        List<Path> roots = new ArrayList<>();
        String env = System.getenv("SLANG_DIR");
        if (env != null) roots.add(Path.of(env));
        roots.add(Path.of(System.getProperty("user.home"), ".bedray", "slang"));
        try (var dirs = Files.list(Path.of("C:/Temp"))) {
            dirs.filter(d -> d.getFileName().toString().startsWith("bedray-slang")).forEach(roots::add);
        } catch (Exception ignored) {
            // no such folder
        }
        for (Path r : roots)
            for (String exe : new String[] {"bin/slangc.exe", "bin/slangc"})
                if (Files.isRegularFile(r.resolve(exe))) return r.resolve(exe);
        return null;
    }


    private static final String[][] BACK = {
        {"float2x2", "mat2"}, {"float3x3", "mat3"}, {"float4x4", "mat4"},
        {"float2", "vec2"}, {"float3", "vec3"}, {"float4", "vec4"}, {"int2", "ivec2"}, {"int3", "ivec3"}, {"int4", "ivec4"},
        {"uint2", "uvec2"}, {"uint3", "uvec3"}, {"uint4", "uvec4"}, {"bool2", "bvec2"}, {"bool3", "bvec3"}, {"bool4", "bvec4"},
        {"lerp", "mix"}, {"frac", "fract"}, {"glslMod", "mod"}, {"rsqrt", "inversesqrt"}, {"ddx", "dFdx"}, {"ddy", "dFdy"}, {"atan2", "atan"}};

    /**
     * Node code written in Slang as GLSL, for the legacy GLSL mode: type names and intrinsics back, saturate(x) as
     * clamp(x, 0.0, 1.0) and mul(a, b) as (a * b) (GLSL's column-major products, like the column-major Slang build).
     */
    public static String toGlsl(String slang) {
        String s = slang;
        s = rewrite(s, "saturate", a -> "clamp(" + a.get(0) + ", 0.0, 1.0)");
        s = rewrite(s, "mul", a -> "((" + a.get(0) + ") * (" + a.get(1) + "))");
        for (String[] w : BACK) s = s.replaceAll("\\b" + w[0] + "\\b", w[1]);
        return s;
    }

    /** Replaces every call name(args...) (nested parentheses respected) by what make returns for its arguments. */
    private static String rewrite(String s, String name, java.util.function.Function<List<String>, String> make) {
        Matcher m = Pattern.compile("\\b" + name + "\\s*\\(").matcher(s);
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (m.find(last)) {
            int open = m.end() - 1, depth = 0, i = open, argStart = open + 1;
            List<String> args = new ArrayList<>();
            for (; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '(' || c == '[') depth++;
                else if (c == ')' || c == ']') {
                    if (--depth == 0) break;
                } else if (c == ',' && depth == 1) {
                    args.add(s.substring(argStart, i).trim());
                    argStart = i + 1;
                }
            }
            if (i >= s.length()) break;
            args.add(s.substring(argStart, i).trim());
            out.append(s, last, m.start()).append(rewrite(make.apply(args), name, make));
            last = i + 1;
        }
        return out.append(s.substring(last)).toString();
    }

    private static final Pattern ERROR = Pattern.compile("(?m)^error\\[E\\d+\\]: (.*)\\R\\s*-->\\s*.*?:(\\d+):(\\d+)");

    /** Compiles generated Slang (see {@link MosaicCodegen#generate} with slang = true) to SPIR-V. */
    public static MosaicShaderCheck.Result compile(MosaicCodegen.Generated gen, Path slangc) {
        if (slangc == null) return new MosaicShaderCheck.Result(false, 0, 0,
            List.of(new MosaicShaderCheck.Error(0, "slangc not found (Settings > Compiler)", null, null, 0)), "");
        long start = System.nanoTime();
        Path dir = null;
        try {
            dir = Files.createTempDirectory("mosaic-slang");
            Path src = dir.resolve("mosaic.generated.slang"), out = dir.resolve("mosaic.spv");
            Files.writeString(src, gen.source(), StandardCharsets.UTF_8);
            ProcessBuilder pb = new ProcessBuilder(slangc.toString(), src.toString(), "-target", "spirv", "-profile", "cs_6_5",
                "-entry", "main", "-emit-spirv-directly", "-matrix-layout-column-major", "-O3", "-o", out.toString());
            pb.redirectErrorStream(true);
            Process p = pb.start();
            String log = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int exit = p.waitFor();
            long micros = (System.nanoTime() - start) / 1000;
            if (exit == 0 && Files.isRegularFile(out)) {
                byte[] spv = Files.readAllBytes(out);
                return new MosaicShaderCheck.Result(true, spv.length, micros, List.of(), log, spv);
            }
            return new MosaicShaderCheck.Result(false, 0, micros, map(log, gen), log);
        } catch (Exception e) {
            return new MosaicShaderCheck.Result(false, 0, 0, List.of(new MosaicShaderCheck.Error(0, "slangc failed: " + e, null, null, 0)), "");
        } finally {
            if (dir != null) try (var w = Files.walk(dir)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
            } catch (Exception ignored) {
                // temp folder
            }
        }
    }

    static List<MosaicShaderCheck.Error> map(String log, MosaicCodegen.Generated gen) {
        List<MosaicShaderCheck.Error> out = new ArrayList<>();
        Matcher m = ERROR.matcher(log);
        while (m.find()) {
            int line = Integer.parseInt(m.group(2));
            MosaicCodegen.Span s = gen.at(line);
            String msg = m.group(1).trim();
            // slangc puts the specific text under the caret ("undefined identifier 'x'."): prefer it to the short title
            int end = log.indexOf("--'", m.end());
            Matcher caret = Pattern.compile("(?m)^\\s*\\|\\s*\\^+\\s*(.+)$").matcher(log.substring(m.end(), end < 0 ? log.length() : end));
            if (caret.find() && !caret.group(1).isBlank()) msg = caret.group(1).trim().replaceAll("\\.$", "");
            if (s == null) out.add(new MosaicShaderCheck.Error(line, msg, null, null, 0));
            else out.add(new MosaicShaderCheck.Error(line, msg, s.node(), s.function(),
                s.function() != null && line >= s.bodyFirst() ? line - s.bodyFirst() + 1 : 0));
        }
        if (out.isEmpty()) out.add(new MosaicShaderCheck.Error(0, log.length() > 300 ? log.substring(0, 300) + "..." : log, null, null, 0));
        return out;
    }

    // ---------------------------------------------------------------- prebuilt SPIR-V next to mosaic.json

    /** Files the studio writes next to mosaic.json: the SPIR-V and a sidecar naming the graph it was built from. */
    public static final String PREBUILT = "mosaic.spv", PREBUILT_INFO = "mosaic.spv.json";

    /** The prebuilt SPIR-V of one pass of a multi-pass graph: the final image is mosaic.spv, Buffer x is mosaic.pass.x.spv. */
    public static String prebuiltName(String pass) {
        return pass == null ? PREBUILT : "mosaic.pass." + pass + ".spv";
    }

    /** Options the prebuilt SPIR-V is generated with (no debug view); the game hashes the same source to trust it. */
    public static final MosaicCodegen.Options PREBUILT_OPTIONS = new MosaicCodegen.Options(null, false, true);

    /** The hash a sidecar must carry for this graph, or null when the graph does not generate. */
    public static String expectedHash(MosaicGraph graph, MosaicCodegen.Options options) {
        return sourceHash(MosaicCodegen.generate(graph, options, true).source());
    }

    /** Reads the hash out of a sidecar; null when it is not a Mosaic Slang sidecar. */
    public static String sidecarHash(String sidecar) {
        try {
            com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(sidecar).getAsJsonObject();
            return o.has("slangSha256") ? o.get("slangSha256").getAsString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static String sidecar(String hash, Result how) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("slangSha256", hash);
        o.addProperty("compiler", how.compiler());
        o.addProperty("bytes", how.bytes());
        return o.toString();
    }

    public record Result(String compiler, int bytes) {}

    /** Hash that ties a prebuilt SPIR-V to the graph it came from (the generated Slang source). */
    public static String sourceHash(String source) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(source.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (Exception e) {
            return Integer.toHexString(source.hashCode());
        }
    }
}
