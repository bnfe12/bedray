package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.rt.entity.EntityCaptureManager;
import io.github.andrexarlay.vulkancompat.rt.entity.EntityGeometryFrame;
import io.github.andrexarlay.vulkancompat.rt.sodium.DecodedSection;
import io.github.andrexarlay.vulkancompat.rt.sodium.SectionGeometryRegistry;
import io.github.andrexarlay.vulkancompat.rt.world.SectionGeometryIdentity;
import it.unimi.dsi.fastutil.longs.LongSet;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Builds the per-frame geometry meshes the Iris forward executor draws, keyed by source ("terrain", "water", "entities").
 * Render thread only.
 *
 * <p>Terrain is cached section-local (positions in [0,16], so float precision is exact and {@code at_midBlock} is computed
 * against block-aligned coordinates). The aggregate uses a nearby integral origin and is rebuilt when the registry or
 * origin changes. The executor adds {@code origin - cameraPosition} in the vertex shader. Entities arrive camera-relative from
 * the capture ({@link EntityGeometryFrame}). Solid + cutout quads feed "terrain"; translucent quads feed "water".
 */
public final class IrisFrameGeometry {

    private static final class CachedSection {
        private DecodedSection source;
        private final IrisGeometrySource.Mesh terrain;
        private final IrisGeometrySource.Mesh water;

        private CachedSection(DecodedSection source) {
            this.source = source;
            int translucentStart = source.passQuadStart(DecodedSection.PASS_TRANSLUCENT);
            terrain = local(source, 0, translucentStart);
            water = local(source, translucentStart, source.quadsInPass(DecodedSection.PASS_TRANSLUCENT));
        }

        private boolean matches(DecodedSection section) {
            return source == section || source.rawWords != null && section.rawWords != null
                && SectionGeometryIdentity.same(source, section);
        }
    }
    record TerrainSection(long key, IrisGeometrySource.IndexRange indices) {}

    private long version = -1;
    private Map<Long, CachedSection> sections = new LinkedHashMap<>();
    private double originX, originY, originZ;
    private IrisGeometrySource.Mesh terrain;
    private IrisGeometrySource.Mesh water;
    private List<TerrainSection> terrainSections = List.of();

    void clear() {
        version = -1;
        sections.clear();
        terrain = null;
        water = null;
        terrainSections = List.of();
    }

    public Map<String, IrisGeometrySource.Mesh> build(double camX, double camY, double camZ, EntityGeometryFrame entityFrame,
                                                     Map<String, Integer> itemIds) {
        long v = SectionGeometryRegistry.INSTANCE.version();
        boolean rebase = Math.abs(originX - camX) > 128 || Math.abs(originY - camY) > 128 || Math.abs(originZ - camZ) > 128;
        if (rebase) {
            originX = Math.floor(camX);
            originY = Math.floor(camY);
            originZ = Math.floor(camZ);
        }
        if (v != version || rebase) refresh(v, rebase);
        Map<String, IrisGeometrySource.Mesh> out = new LinkedHashMap<>();
        float x = (float) (originX - camX);
        float y = (float) (originY - camY);
        float z = (float) (originZ - camZ);
        if (terrain.indices().length > 0) out.put("terrain", terrain.translated(x, y, z));
        if (water.indices().length > 0) out.put("water", water.translated(x, y, z));
        if (entityFrame != null && entityFrame.vertexData() != null && entityFrame.indexData() != null
            && entityFrame.totalVertices() > 0 && entityFrame.totalIndices() >= 3) {
            var entities = IrisGeometrySource.buildEntities(entityFrame.vertexData(), entityFrame.indexData());
            if (!itemIds.isEmpty() && !entityFrame.itemDraws().isEmpty()) {
                var draws = new ArrayList<IrisGeometrySource.ItemDraw>();
                for (var draw : entityFrame.itemDraws()) {
                    Integer itemId = itemIds.get(draw.itemKey().toString());
                    if (itemId != null && itemId != 0) {
                        draws.add(new IrisGeometrySource.ItemDraw(draw.firstIndex(), draw.indexCount(), itemId));
                    }
                }
                entities = entities.withItemDraws(draws);
            }
            var self = EntityCaptureManager.getInstance().selfAvatarIndices(entityFrame);
            if (self != null) {
                // The hidden first-person avatar can cast a shadow without blocking the main camera.
                out.put("shadowEntities", entities);
                entities = IrisGeometrySource.withoutIndices(entities, self.firstIndex(), self.indexCount());
            }
            if (entities.indices().length > 0) out.put("entities", entities);
        }
        return out;
    }

    List<IrisGeometrySource.IndexRange> visibleTerrainRanges(LongSet visible) {
        return visibleTerrainRanges(terrainSections, visible);
    }

    // Keep aggregate buffers and section ordering stable as the camera changes. Empty means draw the full mesh.
    static List<IrisGeometrySource.IndexRange> visibleTerrainRanges(List<TerrainSection> sections, LongSet visible) {
        if (visible.isEmpty()) return List.of();
        var ranges = new ArrayList<IrisGeometrySource.IndexRange>();
        int selected = 0;
        for (TerrainSection section : sections) {
            if (!visible.contains(section.key())) continue;
            var next = section.indices();
            if (!ranges.isEmpty() && ranges.getLast().end() == next.first()) {
                var previous = ranges.removeLast();
                next = new IrisGeometrySource.IndexRange(previous.first(), previous.count() + next.count());
            }
            ranges.add(next);
            selected++;
        }
        // No overlap is possible in the first frames before capture reaches Sodium's current visible list.
        return selected == sections.size() ? List.of() : ranges;
    }

    private void refresh(long registryVersion, boolean rebase) {
        Map<Long, CachedSection> current = new LinkedHashMap<>();
        SectionGeometryRegistry.INSTANCE.forEachSection(section -> {
            CachedSection cached = sections.get(section.key);
            if (cached == null || !cached.matches(section)) {
                cached = new CachedSection(section);
            } else {
                cached.source = section;
            }
            current.put(section.key, cached);
        });
        boolean keepAggregate = !rebase && terrain != null && current.equals(sections);
        if (!keepAggregate) rebuildAggregate(current);
        sections = current;
        version = registryVersion;
    }

    private void rebuildAggregate(Map<Long, CachedSection> current) {
        List<IrisGeometrySource.Mesh> terrainParts = new ArrayList<>();
        List<IrisGeometrySource.Mesh> waterParts = new ArrayList<>();
        List<TerrainSection> currentTerrainSections = new ArrayList<>();
        for (CachedSection s : current.values()) {
            DecodedSection source = s.source;
            float x = (float) (source.sectionX * 16.0 - originX);
            float y = (float) (source.sectionY * 16.0 - originY);
            float z = (float) (source.sectionZ * 16.0 - originZ);
            if (s.terrain.indices().length > 0) {
                int first = currentTerrainSections.isEmpty() ? 0 : currentTerrainSections.getLast().indices().end();
                currentTerrainSections.add(new TerrainSection(source.key, new IrisGeometrySource.IndexRange(first, s.terrain.indices().length)));
                terrainParts.add(s.terrain.translated(x, y, z));
            }
            if (s.water.indices().length > 0) waterParts.add(s.water.translated(x, y, z));
        }
        var newTerrain = merge(terrainParts);
        water = merge(waterParts);
        terrain = newTerrain;
        terrainSections = currentTerrainSections;
    }

    private static IrisGeometrySource.Mesh local(DecodedSection sec, int quadStart, int quadCount) {
        return IrisGeometrySource.buildTerrain(sec.positions, sec.uvs, sec.colors, sec.light, sec.normals,
            quadStart, quadCount, 0f, 0f, 0f);
    }

    /** Concatenates and positions meshes, rebasing each part's indices by the running vertex count. */
    static IrisGeometrySource.Mesh merge(List<IrisGeometrySource.Mesh> parts) {
        int stride = IrisGeometrySource.STRIDE_FLOATS;
        int totalV = 0;
        int totalI = 0;
        for (IrisGeometrySource.Mesh m : parts) {
            totalV += m.vertices().length;
            totalI += m.indices().length;
        }
        float[] v = new float[totalV];
        int[] idx = new int[totalI];
        int vo = 0;
        int io = 0;
        int base = 0;
        for (IrisGeometrySource.Mesh m : parts) {
            System.arraycopy(m.vertices(), 0, v, vo, m.vertices().length);
            if (m.x() != 0f || m.y() != 0f || m.z() != 0f) {
                for (int i = vo; i < vo + m.vertices().length; i += stride) {
                    v[i] += m.x();
                    v[i + 1] += m.y();
                    v[i + 2] += m.z();
                }
            }
            for (int i = 0; i < m.indices().length; i++) {
                idx[io + i] = m.indices()[i] + base;
            }
            vo += m.vertices().length;
            io += m.indices().length;
            base += m.vertices().length / stride;
        }
        return new IrisGeometrySource.Mesh(v, idx, stride);
    }
}
