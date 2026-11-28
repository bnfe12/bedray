package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.rt.sodium.DecodedSection;
import io.github.andrexarlay.vulkancompat.shaderhost.rtpipeline.RtPipelineQuadAdapter;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Vector4f;
import java.util.ArrayList;
import java.util.List;

/**
 * Maps captured world geometry (Sodium DecodedSection / RT entity interleaved buffers) into the Iris gbuffers vertex layout:
 * pos3, color4, uv0_2, uv1_2 (lightmap), normal3, midBlock3, mc_Entity4, mc_midTexCoord4, at_tangent4 = 29 floats. CPU-side
 * only; GPU upload lives in the forward executor. Terrain supplies a shared texture midpoint and tangent for each quad.
 * Block IDs still require capture from the mesher.
 */
public final class IrisGeometrySource {

    public static final int STRIDE_FLOATS = 29;

    record ItemDraw(int first, int count, int itemId) {}
    record StageDraw(IndexRange indices, int stage) {}
    record IndexRange(int first, int count) {
        int end() { return first + count; }
    }

    public record Mesh(float[] vertices, int[] indices, int strideFloats, float x, float y, float z,
                       List<ItemDraw> itemDraws, List<IndexRange> visibleRanges, List<StageDraw> stageDraws) {
        public Mesh(float[] vertices, int[] indices, int strideFloats) {
            this(vertices, indices, strideFloats, 0f, 0f, 0f, List.of(), List.of(), List.of());
        }

        Mesh translated(float dx, float dy, float dz) {
            return new Mesh(vertices, indices, strideFloats, x + dx, y + dy, z + dz, itemDraws, visibleRanges, stageDraws);
        }

        Mesh withItemDraws(List<ItemDraw> draws) {
            return new Mesh(vertices, indices, strideFloats, x, y, z, List.copyOf(draws), visibleRanges, stageDraws);
        }

        Mesh withVisibleRanges(List<IndexRange> ranges) {
            return new Mesh(vertices, indices, strideFloats, x, y, z, itemDraws, List.copyOf(ranges), stageDraws);
        }
    }

    private IrisGeometrySource() {}

    static Mesh buildBasicSky(SkyRenderState sky) {
        if (sky == null || sky.skybox != DimensionType.Skybox.OVERWORLD || sky.skyColor == null) return null;
        // Cover directions below the disc's rim with the same pack sky pass instead of exposing the fog clear color.
        float[] vertices = new float[(sky.shouldRenderDarkDisc ? 18 : 8) * STRIDE_FLOATS];
        int[] shell = {
            0, 1, 3, 0, 3, 2, 4, 6, 7, 4, 7, 5,
            0, 4, 5, 0, 5, 1, 2, 3, 7, 2, 7, 6,
            0, 2, 6, 0, 6, 4, 1, 5, 7, 1, 7, 3
        };
        for (int v = 0; v < 8; v++) {
            int at = v * STRIDE_FLOATS;
            vertices[at] = (v & 1) == 0 ? -512f : 512f;
            vertices[at + 1] = (v & 2) == 0 ? -512f : 512f;
            vertices[at + 2] = (v & 4) == 0 ? -512f : 512f;
            vertices[at + 3] = sky.skyColor.x();
            vertices[at + 4] = sky.skyColor.y();
            vertices[at + 5] = sky.skyColor.z();
            vertices[at + 6] = 1f;
        }
        if (sky.shouldRenderDarkDisc) {
            int[] indices = java.util.Arrays.copyOf(shell, shell.length + 24);
            appendDarkDisc(vertices, indices, shell.length);
            var upper = new StageDraw(new IndexRange(0, shell.length), IrisStandardMacros.RENDER_STAGES.indexOf("SKY"));
            var lower = new StageDraw(new IndexRange(shell.length, 24), IrisStandardMacros.RENDER_STAGES.indexOf("VOID"));
            return new Mesh(vertices, indices, STRIDE_FLOATS, 0f, 0f, 0f, List.of(), List.of(), List.of(upper, lower));
        }
        return new Mesh(vertices, shell, STRIDE_FLOATS);
    }

    private static void appendDarkDisc(float[] vertices, int[] indices, int firstIndex) {
        for (int v = 0; v < 10; v++) {
            int at = (8 + v) * STRIDE_FLOATS;
            float angle = (-180 + (v - 1) * 45) * Mth.DEG_TO_RAD;
            vertices[at] = v == 0 ? 0f : -512f * Mth.cos(angle);
            vertices[at + 1] = -4f;
            vertices[at + 2] = v == 0 ? 0f : 512f * Mth.sin(angle);
            vertices[at + 6] = 1f;
        }
        for (int i = 0; i < 8; i++) {
            int at = firstIndex + i * 3;
            indices[at] = 8;
            indices[at + 1] = 9 + i;
            indices[at + 2] = 10 + i;
        }
    }

    static Mesh withoutIndices(Mesh mesh, int first, int count) {
        if (first < 0 || count < 0 || first > mesh.indices().length || count > mesh.indices().length - first) {
            throw new IllegalArgumentException("Entity index range is outside the captured mesh");
        }
        int[] original = mesh.indices();
        int[] result = new int[original.length - count];
        System.arraycopy(original, 0, result, 0, first);
        System.arraycopy(original, first + count, result, first, original.length - first - count);
        int excludedEnd = first + count;
        List<ItemDraw> draws = new ArrayList<>();
        for (ItemDraw draw : mesh.itemDraws()) {
            int start = draw.first();
            int end = start + draw.count();
            int remaining = draw.count() - Math.max(0, Math.min(end, excludedEnd) - Math.max(start, first));
            if (remaining > 0) {
                int shifted = start - Math.min(count, Math.max(0, start - first));
                draws.add(new ItemDraw(shifted, remaining, draw.itemId()));
            }
        }
        return new Mesh(mesh.vertices(), result, mesh.strideFloats(), mesh.x(), mesh.y(), mesh.z(), List.copyOf(draws), List.of(), List.of());
    }

    public static Mesh buildTerrain(DecodedSection section, int pass) {
        int start = section.passQuadStart(pass);
        int count = section.quadsInPass(pass);
        return buildTerrain(section.positions, section.uvs, section.colors, section.light, section.normals,
            start, count, section.sectionX * 16f, section.sectionY * 16f, section.sectionZ * 16f);
    }

    public static Mesh buildTerrain(float[] positions, float[] uvs, int[] colors, int[] light, float[] normals,
                                    int quadStart, int quadCount, float ox, float oy, float oz) {
        float[] verts = new float[quadCount * 4 * STRIDE_FLOATS];
        int[] indices = new int[quadCount * 6];
        int vi = 0;
        int ii = 0;
        var tangent = new Vector4f();
        for (int q = quadStart; q < quadStart + quadCount; q++) {
            int base = (q - quadStart) * 4;
            int p = q * 12;
            int uv = q * 8;
            int n = q * 3;
            float centerU = (uvs[uv] + uvs[uv + 2] + uvs[uv + 4] + uvs[uv + 6]) * 0.25f;
            float centerV = (uvs[uv + 1] + uvs[uv + 3] + uvs[uv + 5] + uvs[uv + 7]) * 0.25f;
            RtPipelineQuadAdapter.computeTangent(normals[n], normals[n + 1], normals[n + 2],
                positions[p], positions[p + 1], positions[p + 2], uvs[uv], uvs[uv + 1],
                positions[p + 3], positions[p + 4], positions[p + 5], uvs[uv + 2], uvs[uv + 3],
                positions[p + 6], positions[p + 7], positions[p + 8], uvs[uv + 4], uvs[uv + 5], tangent);
            for (int v = 0; v < 4; v++) {
                float px = positions[q * 12 + v * 3] + ox;
                float py = positions[q * 12 + v * 3 + 1] + oy;
                float pz = positions[q * 12 + v * 3 + 2] + oz;
                int cw = colors[q * 4 + v];
                int lw = light[q * 4 + v];
                verts[vi++] = px;
                verts[vi++] = py;
                verts[vi++] = pz;
                verts[vi++] = (cw & 0xFF) / 255f;
                verts[vi++] = ((cw >> 8) & 0xFF) / 255f;
                verts[vi++] = ((cw >> 16) & 0xFF) / 255f;
                verts[vi++] = ((cw >> 24) & 0xFF) / 255f;
                verts[vi++] = uvs[uv + v * 2];
                verts[vi++] = uvs[uv + v * 2 + 1];
                verts[vi++] = (lw & 0xFF) / 255f;
                verts[vi++] = ((lw >> 8) & 0xFF) / 255f;
                verts[vi++] = normals[n];
                verts[vi++] = normals[n + 1];
                verts[vi++] = normals[n + 2];
                verts[vi++] = (float) Math.floor(px) + 0.5f - px;
                verts[vi++] = (float) Math.floor(py) + 0.5f - py;
                verts[vi++] = (float) Math.floor(pz) + 0.5f - pz;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = centerU;
                verts[vi++] = centerV;
                verts[vi++] = 0f;
                verts[vi++] = 1f;
                verts[vi++] = tangent.x;
                verts[vi++] = tangent.y;
                verts[vi++] = tangent.z;
                verts[vi++] = tangent.w;
            }
            indices[ii++] = base;
            indices[ii++] = base + 1;
            indices[ii++] = base + 2;
            indices[ii++] = base;
            indices[ii++] = base + 2;
            indices[ii++] = base + 3;
        }
        return new Mesh(verts, indices, STRIDE_FLOATS);
    }

    public static Mesh buildEntities(float[] interleaved10, int[] indices) {
        int count = interleaved10.length / 10;
        float[] verts = new float[count * STRIDE_FLOATS];
        int vi = 0;
        for (int i = 0; i < count; i++) {
            int o = i * 10;
            float px = interleaved10[o];
            float py = interleaved10[o + 1];
            float pz = interleaved10[o + 2];
            int cw = Float.floatToIntBits(interleaved10[o + 3]);
            int lw = Float.floatToIntBits(interleaved10[o + 6]);
            verts[vi++] = px;
            verts[vi++] = py;
            verts[vi++] = pz;
            verts[vi++] = (cw & 0xFF) / 255f;
            verts[vi++] = ((cw >> 8) & 0xFF) / 255f;
            verts[vi++] = ((cw >> 16) & 0xFF) / 255f;
            verts[vi++] = ((cw >> 24) & 0xFF) / 255f;
            verts[vi++] = interleaved10[o + 4];
            verts[vi++] = interleaved10[o + 5];
            verts[vi++] = (lw & 0xFFFF) / 65535f;
            verts[vi++] = ((lw >> 16) & 0xFFFF) / 65535f;
            verts[vi++] = interleaved10[o + 7];
            verts[vi++] = interleaved10[o + 8];
            verts[vi++] = interleaved10[o + 9];
            verts[vi++] = (float) Math.floor(px) + 0.5f - px;
            verts[vi++] = (float) Math.floor(py) + 0.5f - py;
            verts[vi++] = (float) Math.floor(pz) + 0.5f - pz;
            verts[vi++] = 0f;
            verts[vi++] = 0f;
            verts[vi++] = 0f;
            verts[vi++] = 0f;
            verts[vi++] = interleaved10[o + 4];
            verts[vi++] = interleaved10[o + 5];
            verts[vi++] = 0f;
            verts[vi++] = 0f;
            verts[vi++] = 1f;
            verts[vi++] = 0f;
            verts[vi++] = 0f;
            verts[vi++] = 1f;
        }
        return new Mesh(verts, indices.clone(), STRIDE_FLOATS);
    }
}
