package io.github.andrexarlay.vulkancompat.shaderhost.iris;

import io.github.andrexarlay.vulkancompat.shaderhost.pack.IrisPackSettings;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex;
import net.caffeinemc.mods.sodium.client.render.chunk.lists.ChunkRenderListIterable;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.core.SectionPos;

/** Same-frame opaque section selection from Sodium's world draw. Render thread only. */
public final class IrisSodiumTerrain {
    private static final LongOpenHashSet visible = new LongOpenHashSet();
    private static boolean capture;
    private static boolean suspendedForAutotest;

    private IrisSodiumTerrain() {}

    static void beginFrame(IrisPackSettings settings) {
        visible.clear();
        capture = !suspendedForAutotest && settings != null && settings.usesTerrainCulling();
    }

    public static void collect(ChunkRenderListIterable renderLists, TerrainRenderPass pass) {
        if (!capture || pass != DefaultTerrainRenderPasses.SOLID) return;
        for (var lists = renderLists.iterator(false); lists.hasNext(); ) {
            var list = lists.next();
            var region = list.getRegion();
            var sections = list.sectionsWithGeometryIterator(false);
            if (sections == null) continue;
            while (sections.hasNext()) {
                int local = sections.nextByteAsInt();
                visible.add(SectionPos.asLong(
                    region.getChunkX() + LocalSectionIndex.unpackX(local),
                    region.getChunkY() + LocalSectionIndex.unpackY(local),
                    region.getChunkZ() + LocalSectionIndex.unpackZ(local)));
            }
        }
    }

    static LongSet visibleSections() {
        return visible;
    }

    public static void suspendForAutotest(boolean suspend) {
        suspendedForAutotest = suspend;
    }

    public static int visibleSectionCountForAutotest() {
        return visible.size();
    }
}
