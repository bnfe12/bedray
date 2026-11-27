package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.rt.sodium.DecodedSection;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.util.Mth;
import net.minecraft.world.level.dimension.DimensionType;
import java.util.ArrayList;
import java.util.List;

/**
 * Maps captured world geometry (Sodium DecodedSection / RT entity interleaved buffers) into the Iris gbuffers vertex layout:
 * pos3, color4, uv0_2, uv1_2 (lightmap), normal3, midBlock3, mc_Entity4, mc_midTexCoord4, at_tangent4 = 29 floats. CPU-side
 * only; GPU upload lives in the forward executor. midBlock is block-center minus position (pack waving/parallax). The capture
 * has no block id, mid-texcoord or tangent, so mc_Entity is zero, mc_midTexCoord approximates uv0 and at_tangent defaults +X.
 */
public final class IrisGeometrySource {

    public static final int STRIDE_FLOATS = 29;

    record ItemDraw(int first, int count, int itemId) {}

    public record Mesh(float[] vertices, int[] indices, int strideFloats, float x, float y, float z, List<ItemDraw> itemDraws) {
        public Mesh(float[] vertices, int[] indices, int strideFloats) {
            this(vertices, indices, strideFloats, 0f, 0f, 0f, List.of());
        }

        Mesh translated(float dx, float dy, float dz) {
            return new Mesh(vertices, indices, strideFloats, x + dx, y + dy, z + dz, itemDraws);
        }

        Mesh withItemDraws(List<ItemDraw> draws) {
            return new Mesh(vertices, indices, strideFloats, x, y, z, List.copyOf(draws));
        }
    }

    private IrisGeometrySource() {}

    static Mesh buildBasicSky(SkyRenderState sky) {
        if (sky == null || sky.skybox != DimensionType.Skybox.OVERWORLD || sky.skyColor == null) return null;
        int discCount = sky.shouldRenderDarkDisc ? 2 : 1;
        float[] vertices = new float[discCount * 10 * STRIDE_FLOATS];
        int[] indices = new int[discCount * 8 * 3];
        fillSkyDisc(vertices, indices, 0, 16f, 512f, sky.skyColor.x(), sky.skyColor.y(), sky.skyColor.z());
        if (discCount == 2) fillSkyDisc(vertices, indices, 1, -4f, -512f, 0f, 0f, 0f);
        return new Mesh(vertices, indices, STRIDE_FLOATS);
    }

    /** The 26.3 SkyRenderer fan, with its center vertex and eight rim segments. */
    private static void fillSkyDisc(float[] vertices, int[] indices, int disc, float y, float radius,
                                    float r, float g, float b) {
        int base = disc * 10;
        for (int v = 0; v < 10; v++) {
            int at = (base + v) * STRIDE_FLOATS;
            float angle = (-180 + (v - 1) * 45) * Mth.DEG_TO_RAD;
            vertices[at] = v == 0 ? 0f : radius * Mth.cos(angle);
            vertices[at + 1] = y;
            vertices[at + 2] = v == 0 ? 0f : 512f * Mth.sin(angle);
            vertices[at + 3] = r;
            vertices[at + 4] = g;
            vertices[at + 5] = b;
            vertices[at + 6] = 1f;
        }
        for (int i = 0; i < 8; i++) {
            int at = (disc * 8 + i) * 3;
            indices[at] = base;
            indices[at + 1] = base + i + 1;
            indices[at + 2] = base + i + 2;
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
        return new Mesh(mesh.vertices(), result, mesh.strideFloats(), mesh.x(), mesh.y(), mesh.z(), List.copyOf(draws));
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
        for (int q = quadStart; q < quadStart + quadCount; q++) {
            int base = (q - quadStart) * 4;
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
                verts[vi++] = uvs[q * 8 + v * 2];
                verts[vi++] = uvs[q * 8 + v * 2 + 1];
                verts[vi++] = (lw & 0xFF) / 255f;
                verts[vi++] = ((lw >> 8) & 0xFF) / 255f;
                verts[vi++] = normals[q * 3];
                verts[vi++] = normals[q * 3 + 1];
                verts[vi++] = normals[q * 3 + 2];
                verts[vi++] = (float) Math.floor(px) + 0.5f - px;
                verts[vi++] = (float) Math.floor(py) + 0.5f - py;
                verts[vi++] = (float) Math.floor(pz) + 0.5f - pz;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = uvs[q * 8 + v * 2];
                verts[vi++] = uvs[q * 8 + v * 2 + 1];
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 1f;
                verts[vi++] = 0f;
                verts[vi++] = 0f;
                verts[vi++] = 1f;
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
