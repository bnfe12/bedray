package io.github.andrexarlay.vulkancompat.shaderhost.glsl;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IrisGbGlslTranslatorTest {

    @Test
    void legacyColorSamplersUseTheSameRasterTargetsAsColortex() {
        var aliases = List.of("gcolor", "gdepth", "gnormal", "composite", "gaux1", "gaux2", "gaux3", "gaux4");
        for (int i = 0; i < aliases.size(); i++) {
            String alias = aliases.get(i);
            var source = "#version 120\nuniform sampler2D " + alias + ";\n"
                + "void main(){gl_FragColor=texture2D(" + alias + ",vec2(0.5));}\n";
            var translated = IrisGbGlslTranslator.translate(source, IrisGlslTranslator.Stage.FRAGMENT,
                new LinkedHashMap<>(), "composite.fsh", true, Map.of());
            assertTrue(translated.unsupported().isEmpty(), () -> translated.unsupported().toString());
            assertEquals(java.util.Set.of(IrisUniforms.GB_SAMPLERS.get("colortex" + i)), translated.samplerBindings(), alias);
        }
    }

    @Test
    void texturedSkyCanChangeRenderStageBetweenDraws() throws SpirvCompiler.SpirvCompileException {
        var result = IrisGbGlslTranslator.translate("""
            #version 120
            uniform int renderStage;
            void main() { gl_FragColor = vec4(float(renderStage)); }
            """, IrisGlslTranslator.Stage.FRAGMENT, new LinkedHashMap<>(), "gbuffers_skytextured.fsh");
        assertTrue(result.unsupported().isEmpty(), result.unsupported().toString());
        assertFalse(result.uboUsed().containsKey("renderStage"));
        assertTrue(result.source().contains("layout(offset = 16) int renderStage"));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(result.source(),
            IrisGlslTranslator.Stage.FRAGMENT, "gbuffers_skytextured.fsh")));
    }

    @Test
    void vertexAttributesMapToLocationsAndMatricesToUbo() throws SpirvCompiler.SpirvCompileException {
        String vs = """
            #version 120
            attribute vec4 vaColor;
            attribute vec2 vaUV0;
            uniform mat4 modelViewMatrix;
            uniform mat4 projectionMatrix;
            varying vec2 texcoord;
            void main() {
                gl_Position = projectionMatrix * modelViewMatrix * vec4(vaPosition, 1.0);
                texcoord = vaUV0;
            }
            """;
        IrisGbGlslTranslator.Result r = IrisGbGlslTranslator.translate(vs, IrisGlslTranslator.Stage.VERTEX, new LinkedHashMap<>(), "gbuffers_terrain.vsh");
        assertTrue(r.unsupported().isEmpty(), String.join(",", r.unsupported()));
        assertTrue(r.source().contains("layout(location = 0) in vec3 vkb_meshPosition"));
        assertTrue(r.source().contains("#define vaPosition (vkb_meshPosition + vkb_meshTranslation)"));
        assertTrue(r.source().contains("layout(location = 1) in vec4 vaColor"));
        assertTrue(r.source().contains("layout(location = 2) in vec2 vaUV0"));
        assertTrue(r.source().contains("uniform VkbIrisUbo"));
        assertTrue(r.source().contains("mat4 modelViewMatrix"));
        assertTrue(r.source().contains("mat4 projectionMatrix"));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(r.source(),
            IrisGlslTranslator.Stage.VERTEX, "gbuffers_terrain.vsh")));
    }

    @Test
    void legacyMidTexCoordWidthAndTexelFetchCompile() throws SpirvCompiler.SpirvCompileException {
        String vertex = """
            #version 120
            attribute vec2 mc_midTexCoord;
            varying vec2 uv;
            void main() { uv = mc_midTexCoord; gl_Position = ftransform(); }
            """;
        String fragment = """
            #version 120
            uniform sampler2D colortex0;
            uniform vec3 eyePosition;
            varying vec2 uv;
            vec4 readColor(sampler2D sampler) { return texelFetch2D(sampler, ivec2(uv), 0); }
            void main() { gl_FragColor = readColor(colortex0) + vec4(eyePosition, 0.0); }
            """;
        var varyings = new LinkedHashMap<String, Integer>();
        var v = IrisGbGlslTranslator.translate(vertex, IrisGlslTranslator.Stage.VERTEX, varyings, "gbuffers_textured.vsh");
        var f = IrisGbGlslTranslator.translate(fragment, IrisGlslTranslator.Stage.FRAGMENT, varyings, "gbuffers_textured.fsh");
        assertTrue(v.unsupported().isEmpty(), v.unsupported().toString());
        assertTrue(f.unsupported().isEmpty(), f.unsupported().toString());
        assertTrue(v.source().contains("layout(location = 7) in vec2 mc_midTexCoord"));
        assertEquals("vec3", f.uboUsed().get("eyePosition"));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(v.source(), IrisGlslTranslator.Stage.VERTEX, "gbuffers_textured.vsh")));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(f.source(), IrisGlslTranslator.Stage.FRAGMENT, "gbuffers_textured.fsh")));
    }

    @Test
    void fragmentMultipleDrawBuffersAndSamplers() {
        String fs = """
            #version 120
            /* DRAWBUFFERS:01 */
            uniform sampler2D colortex0;
            uniform sampler2D depthtex0;
            varying vec2 texcoord;
            void main() {
                gl_FragData[0] = texture2D(colortex0, texcoord);
                gl_FragData[1] = vec4(texture2D(depthtex0, texcoord).r);
            }
            """;
        Map<String, Integer> varyings = new LinkedHashMap<>();
        varyings.put("texcoord", 0);
        IrisGbGlslTranslator.Result r = IrisGbGlslTranslator.translate(fs, IrisGlslTranslator.Stage.FRAGMENT, varyings, "gbuffers_terrain.fsh");
        assertTrue(r.unsupported().isEmpty(), String.join(",", r.unsupported()));
        assertEquals(List.of(0, 1), r.drawBuffers());
        assertTrue(r.source().contains("layout(location = 0) out vec4"));
        assertTrue(r.source().contains("layout(location = 1) out vec4"));
        assertTrue(r.source().contains("binding = " + IrisUniforms.BINDING_COLORTEX0));
    }

    @Test
    void initializedUniformUsesLiveBindingOrPackDefault() throws SpirvCompiler.SpirvCompileException {
        String fragment = """
            #version 130
            uniform bool packFog = false;
            uniform float cloudHeight = 192.0;
            void main() { gl_FragColor = vec4(packFog ? 1.0 : cloudHeight); }
            """;
        var result = IrisGbGlslTranslator.translate(fragment, IrisGlslTranslator.Stage.FRAGMENT,
            new LinkedHashMap<>(), "shadow.fsh");
        assertTrue(result.unsupported().isEmpty(), result.unsupported().toString());
        assertTrue(result.source().contains("const bool packFog = false;"));
        assertEquals("float", result.uboUsed().get("cloudHeight"));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(result.source(),
            IrisGlslTranslator.Stage.FRAGMENT, "shadow.fsh")));
    }

    @Test
    void compatibilityFogReadsTheLiveFogRange() throws SpirvCompiler.SpirvCompileException {
        String fragment = """
            #version 130
            void main() { gl_FragColor = gl_Fog.color * ((2.0 - gl_Fog.start) * gl_Fog.scale); }
            """;
        var result = IrisGbGlslTranslator.translate(fragment, IrisGlslTranslator.Stage.FRAGMENT,
            new LinkedHashMap<>(), "gbuffers_textured.fsh");
        assertTrue(result.unsupported().isEmpty(), result.unsupported().toString());
        assertEquals("float", result.uboUsed().get("fogStart"));
        assertEquals("float", result.uboUsed().get("fogEnd"));
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(result.source(),
            IrisGlslTranslator.Stage.FRAGMENT, "gbuffers_textured.fsh")));
    }

    @Test
    void legacyAlphaTestRunsAfterAnEarlyReturn() throws SpirvCompiler.SpirvCompileException {
        String fragment = """
            #version 120
            void main() {
                gl_FragData[0] = vec4(1.0, 1.0, 1.0, 0.25);
                return;
            }
            """;
        var result = IrisGbGlslTranslator.translate(fragment, IrisGlslTranslator.Stage.FRAGMENT,
            new LinkedHashMap<>(), "gbuffers_terrain.fsh", false, false, Map.of(),
            IrisUniformBlock.layout(Map.of()), "GREATER 0.5");
        assertTrue(result.unsupported().isEmpty(), result.unsupported().toString());
        assertTrue(result.source().contains("void main() { vkb_packMain(); if (!(vkb_FragData0.a > 0.5)) discard;"),
            result.source());
        ByteBuffer spirv = SpirvCompiler.compile(result.source(), IrisGlslTranslator.Stage.FRAGMENT, "gbuffers_terrain.fsh");
        assertTrue(SpirvCompiler.isValidSpirv(spirv));
    }

    @Test
    void legacyFogAndMatrixVaryingsDoNotOverlap() {
        String vs = """
            #version 120
            varying mat3 basis;
            varying vec2 uv;
            void main() {
                basis = mat3(1.0);
                uv = vec2(0.0);
                gl_FogFragCoord = 1.0;
                gl_Position = ftransform();
            }
            """;
        String fs = """
            #version 120
            uniform float unusedExtensionUniform;
            varying mat3 basis;
            varying vec2 uv;
            void main() { gl_FragColor = vec4(basis[0] * gl_FogFragCoord + vec3(uv, 0.0), 1.0); }
            """;
        var vertex = IrisGbGlslTranslator.translate(vs, IrisGlslTranslator.Stage.VERTEX, new LinkedHashMap<>(), "fog.vsh");
        var fragment = IrisGbGlslTranslator.translate(fs, IrisGlslTranslator.Stage.FRAGMENT, vertex.varyings(), "fog.fsh");
        assertEquals(0, vertex.varyings().get("basis"));
        assertEquals(3, vertex.varyings().get("uv"));
        assertEquals(4, vertex.varyings().get("vkb_FogFragCoord"));
        assertTrue(vertex.unsupported().isEmpty(), vertex.unsupported().toString());
        assertTrue(fragment.unsupported().isEmpty(), fragment.unsupported().toString());
        assertTrue(fragment.source().contains("layout(location = 4) in float vkb_FogFragCoord"));
    }

    @Test
    void unusedUniformMayShareANameWithALocalVariable() throws SpirvCompiler.SpirvCompileException {
        String fragment = """
            #version 130
            uniform float velocity;
            vec2 motion() {
                vec2 velocity = vec2(0.0);
                return velocity;
            }
            void main() { gl_FragColor = vec4(motion(), 0.0, 1.0); }
            """;
        var result = IrisGbGlslTranslator.translate(fragment, IrisGlslTranslator.Stage.FRAGMENT,
            new LinkedHashMap<>(), "composite6.fsh");
        assertTrue(result.unsupported().isEmpty(), result.unsupported().toString());
        assertTrue(SpirvCompiler.isValidSpirv(SpirvCompiler.compile(result.source(),
            IrisGlslTranslator.Stage.FRAGMENT, "composite6.fsh")));
    }

    @Test
    void unknownUniformNamedUnsupported() {
        String fs = """
            #version 120
            uniform float someBespokeUniform;
            void main() { gl_FragData[0] = vec4(someBespokeUniform); }
            """;
        IrisGbGlslTranslator.Result r = IrisGbGlslTranslator.translate(fs, IrisGlslTranslator.Stage.FRAGMENT, new LinkedHashMap<>(), "x.fsh");
        assertFalse(r.unsupported().isEmpty());
        assertTrue(String.join(",", r.unsupported()).contains("someBespokeUniform"));
    }

    @Test
    void shadowSamplerAndLegacyBuiltinsRewritten() {
        String vs = """
            #version 120
            attribute vec3 vaPosition;
            attribute vec3 vaNormal;
            uniform mat4 shadowModelView;
            uniform mat4 shadowProjection;
            void main() {
                gl_Position = shadowProjection * shadowModelView * vec4(vaPosition, 1.0);
                gl_FrontColor = gl_Color;
            }
            """;
        IrisGbGlslTranslator.Result r = IrisGbGlslTranslator.translate(vs, IrisGlslTranslator.Stage.VERTEX, new LinkedHashMap<>(), "shadow.vsh");
        assertTrue(r.unsupported().isEmpty(), String.join(",", r.unsupported()));
        assertTrue(r.source().contains("layout(location = 4) in vec3 vaNormal"));
        assertTrue(r.source().contains("mat4 shadowModelView"));
    }

    @Test
    void shadow2DSwizzleCompilesAsVec4() throws SpirvCompiler.SpirvCompileException {
        String fs = """
            #version 120
            uniform sampler2DShadow shadowtex0;
            varying vec2 texcoord;
            void main() {
                float s = shadow2D(shadowtex0, vec3(texcoord, 0.5)).z;
                gl_FragData[0] = vec4(s);
            }
            """;
        Map<String, Integer> varyings = new LinkedHashMap<>();
        varyings.put("texcoord", 0);
        IrisGbGlslTranslator.Result r = IrisGbGlslTranslator.translate(fs, IrisGlslTranslator.Stage.FRAGMENT, varyings, "composite.fsh");
        assertTrue(r.unsupported().isEmpty(), String.join(",", r.unsupported()));
        assertTrue(r.source().contains("vec4(texture(shadowtex0"), r.source());
        ByteBuffer spirv = SpirvCompiler.compile(r.source(), IrisGlslTranslator.Stage.FRAGMENT, "shadow.fsh");
        assertTrue(SpirvCompiler.isValidSpirv(spirv), "shadow2D(...).z must compile to valid SPIR-V");
    }
}
