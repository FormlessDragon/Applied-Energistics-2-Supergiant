package ae2.util;

import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.jetbrains.annotations.Nullable;

/** Reads section coordinates from storage rather than assuming an array starts at world Y zero. */
public final class ChunkSections {
    private ChunkSections() {
    }

    @Nullable
    public static ExtendedBlockStorage find(Chunk chunk, int sectionIndex) {
        var sections = chunk.getBlockStorageArray();
        if (sectionIndex >= 0 && sectionIndex < sections.length) {
            var section = sections[sectionIndex];
            if (section != null && (section.getYLocation() >> 4) == sectionIndex) return section;
        }
        for (var section : sections) {
            if (section != null && (section.getYLocation() >> 4) == sectionIndex) return section;
        }
        return null;
    }

    public static int minBlockY(Chunk chunk, int fallback) {
        int min = Integer.MAX_VALUE;
        for (var section : chunk.getBlockStorageArray()) {
            if (section != null && !section.isEmpty()) min = Math.min(min, section.getYLocation());
        }
        return min == Integer.MAX_VALUE ? fallback : min;
    }

    public static int maxBlockY(Chunk chunk, int fallback) {
        int max = fallback;
        for (var section : chunk.getBlockStorageArray()) {
            if (section != null && !section.isEmpty()) max = Math.max(max, section.getYLocation() | 15);
        }
        return max;
    }
}
