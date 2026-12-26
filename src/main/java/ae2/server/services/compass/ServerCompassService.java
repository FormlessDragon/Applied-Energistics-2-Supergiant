package ae2.server.services.compass;

import ae2.core.definitions.AEBlocks;
import ae2.core.network.InitNetwork;
import ae2.core.network.clientbound.ClearCompassCachePacket;
import ae2.util.ChunkSections;
import ae2.util.MeteoriteCompassSearch;
import ae2.worldgen.meteorite.MeteoritesWorldData;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.BlockStateContainer;
import net.minecraft.world.chunk.BlockStatePaletteHashMap;
import net.minecraft.world.chunk.BlockStatePaletteLinear;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IBlockStatePalette;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

public final class ServerCompassService {
    private static final int LOADED_CHUNK_INDEX_RADIUS = 8;
    @Nullable
    private static final VarHandle SECTION_PALETTE =
        findContainerField(IBlockStatePalette.class, "palette", "field_186022_c");
    @Nullable
    private static final VarHandle SECTION_BITS = findContainerField(int.class, "bits", "field_186024_e");
    @SuppressWarnings("deprecation")
    private static final Cache<ChunkIndexQuery, Boolean> CHUNK_INDEX_ATTEMPT_CACHE = CacheBuilder.newBuilder()
                                                                                                 .maximumSize(4096)
                                                                                                 .expireAfterWrite(5,
                                                                                                     TimeUnit.SECONDS)
                                                                                                 .build();
    @SuppressWarnings("deprecation")
    private static final LoadingCache<RegionQuery, ObjectList<BlockPos>> METEORITE_TARGET_CACHE =
        CacheBuilder.newBuilder()
                    .maximumSize(512)
                    .expireAfterWrite(5, TimeUnit.SECONDS)
                    .build(new CacheLoader<>() {
                        @Override
                        public @NotNull ObjectList<BlockPos> load(@NotNull RegionQuery query) {
                            return findMeteoriteTargets(query.level, query.regionX, query.regionZ);
                        }
                    });

    public static Optional<BlockPos> getClosestMeteorite(WorldServer level, int regionX, int regionZ, BlockPos origin,
                                                         boolean indexLoadedChunks) {
        if (indexLoadedChunks) {
            ensureLoadedChunksIndexed(level, regionX, regionZ, origin);
        }
        return findClosest(METEORITE_TARGET_CACHE.getUnchecked(new RegionQuery(level, regionX, regionZ)), origin);
    }

    public static void clearCache() {
        CHUNK_INDEX_ATTEMPT_CACHE.invalidateAll();
        CHUNK_INDEX_ATTEMPT_CACHE.cleanUp();
        METEORITE_TARGET_CACHE.invalidateAll();
        METEORITE_TARGET_CACHE.cleanUp();
    }

    public static void clearCache(WorldServer level) {
        CHUNK_INDEX_ATTEMPT_CACHE.asMap().keySet().removeIf(query -> query.level == level);
        CHUNK_INDEX_ATTEMPT_CACHE.cleanUp();
        METEORITE_TARGET_CACHE.asMap().keySet().removeIf(query -> query.level == level);
        METEORITE_TARGET_CACHE.cleanUp();
    }

    public static void clearCacheAndNotifyClients(WorldServer level) {
        clearCache(level);
        notifyClients(level);
    }

    /**
     * Replace both compass indexes from the complete, committed list of mysterious cubes in a chunk column.
     * Call on the server owner thread. An empty list marks the column as checked and clears all its targets.
     * Positions must be distinct and belong to the column. All signed block Y coordinates are supported.
     * This reads saved index data only. If anything changed, the caller can batch cache invalidation and
     * client notification through {@link #clearCacheAndNotifyClients(WorldServer)}.
     *
     * @return whether the checked state, a section marker, or an exact extra target changed
     */
    public static boolean replaceColumnTargets(WorldServer level, int chunkX, int chunkZ, Collection<BlockPos> targets) {
        var server = level.getMinecraftServer();
        if (level.isRemote || server == null || !server.isCallingFromMinecraftThread()) {
            throw new IllegalStateException("Compass column replacement requires the server owner thread.");
        }
        if (chunkX < (Integer.MIN_VALUE >> 4) || chunkX > (Integer.MAX_VALUE >> 4)
            || chunkZ < (Integer.MIN_VALUE >> 4) || chunkZ > (Integer.MAX_VALUE >> 4)) {
            throw new IllegalArgumentException("Compass chunk coordinates are outside the block coordinate range.");
        }

        Objects.requireNonNull(targets, "targets");
        var positions = new ObjectLinkedOpenHashSet<BlockPos>(targets.size());
        var occupiedSections = new IntOpenHashSet();
        for (BlockPos target : targets) {
            if (target == null) throw new IllegalArgumentException("Missing compass target position.");
            var pos = target.toImmutable();
            if ((pos.getX() >> 4) != chunkX || (pos.getZ() >> 4) != chunkZ || !positions.add(pos)) {
                throw new IllegalArgumentException("Unexpected or duplicate compass target: " + pos);
            }
            occupiedSections.add(pos.getY() >> 4);
        }

        var region = CompassRegion.get(level, new ChunkPos(chunkX, chunkZ));
        boolean changed = MeteoritesWorldData.replaceExtraCompassTargetsInColumn(level, chunkX, chunkZ, positions);
        var previousSections = region.getTargetSections(chunkX, chunkZ);
        for (var it = previousSections.iterator(); it.hasNext(); ) {
            int index = it.nextInt();
            if (!occupiedSections.remove(index)) changed |= region.setHasCompassTarget(chunkX, chunkZ, index, false);
        }
        for (var it = occupiedSections.iterator(); it.hasNext(); ) {
            changed |= region.setHasCompassTarget(chunkX, chunkZ, it.nextInt(), true);
        }
        changed |= region.markChunkChecked(chunkX, chunkZ);
        return changed;
    }

    private static ObjectList<BlockPos> findMeteoriteTargets(WorldServer level, int regionX, int regionZ) {
        return ObjectLists.unmodifiable(MeteoritesWorldData.get(level).getMeteoriteTargetsInCompassRegion(regionX,
            regionZ, pos -> shouldUseGeneratedMeteoriteTarget(level, pos)));
    }

    private static Optional<BlockPos> findClosest(ObjectList<BlockPos> candidates, BlockPos origin) {
        long closestDistance = Long.MAX_VALUE;
        BlockPos closest = null;
        for (BlockPos pos : candidates) {
            long dx = (long) pos.getX() - origin.getX();
            long dz = (long) pos.getZ() - origin.getZ();
            long distance = dx * dx + dz * dz;
            if (distance < closestDistance) {
                closestDistance = distance;
                closest = pos;
            }
        }
        return Optional.ofNullable(closest);
    }

    private static boolean shouldUseGeneratedMeteoriteTarget(WorldServer level, BlockPos pos) {
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        Chunk chunk = level.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
        if (chunk != null) {
            return chunk.getBlockState(pos).getBlock() == AEBlocks.MYSTERIOUS_CUBE.block();
        }

        CompassRegion compassRegion = CompassRegion.get(level, new ChunkPos(chunkX, chunkZ));
        int sectionIndex = pos.getY() >> 4;
        return !compassRegion.isChunkChecked(chunkX, chunkZ)
            || compassRegion.hasCompassTarget(chunkX, chunkZ, sectionIndex);
    }

    private static void ensureLoadedChunksIndexed(WorldServer level, int regionX, int regionZ, BlockPos origin) {
        int minChunkX = MeteoriteCompassSearch.getRegionMinChunk(regionX);
        int maxChunkX = MeteoriteCompassSearch.getRegionMaxChunk(regionX);
        int minChunkZ = MeteoriteCompassSearch.getRegionMinChunk(regionZ);
        int maxChunkZ = MeteoriteCompassSearch.getRegionMaxChunk(regionZ);
        int originChunkX = origin.getX() >> 4;
        int originChunkZ = origin.getZ() >> 4;
        indexLoadedChunks(level,
            Math.max(minChunkX, originChunkX - LOADED_CHUNK_INDEX_RADIUS),
            Math.min(maxChunkX, originChunkX + LOADED_CHUNK_INDEX_RADIUS),
            Math.max(minChunkZ, originChunkZ - LOADED_CHUNK_INDEX_RADIUS),
            Math.min(maxChunkZ, originChunkZ + LOADED_CHUNK_INDEX_RADIUS));
    }

    private static void indexLoadedChunks(WorldServer level, int minChunkX, int maxChunkX, int minChunkZ,
                                          int maxChunkZ) {
        boolean changed = false;
        for (int chunkX = minChunkX; chunkX <= maxChunkX; chunkX++) {
            for (int chunkZ = minChunkZ; chunkZ <= maxChunkZ; chunkZ++) {
                Chunk chunk = level.getChunkProvider().getLoadedChunk(chunkX, chunkZ);
                if (chunk == null) {
                    continue;
                }

                var query = new ChunkIndexQuery(level, chunkX, chunkZ);
                if (CHUNK_INDEX_ATTEMPT_CACHE.getIfPresent(query) != null) {
                    continue;
                }
                CHUNK_INDEX_ATTEMPT_CACHE.put(query, Boolean.TRUE);

                MeteoritesWorldData meteorites = MeteoritesWorldData.get(level);
                CompassRegion compassRegion = CompassRegion.get(level, new ChunkPos(chunkX, chunkZ));
                if (compassRegion.isChunkChecked(chunkX, chunkZ)
                    && !meteorites.hasCompassTargetsInChunk(chunkX, chunkZ)) {
                    continue;
                }

                changed |= updateAreaWithoutNotifying(level, chunk, compassRegion, meteorites);
            }
        }
        if (changed) {
            clearCacheAndNotifyClients(level);
        }
    }

    public static void updateArea(WorldServer level, Chunk chunk) {
        boolean changed = updateAreaWithoutNotifying(level, chunk, CompassRegion.get(level, chunk.getPos()), null);
        if (changed) {
            clearCacheAndNotifyClients(level);
        }
    }

    private static boolean updateAreaWithoutNotifying(WorldServer level, Chunk chunk, CompassRegion compassRegion,
                                                       @Nullable MeteoritesWorldData meteorites) {
        boolean changed = false;
        ExtendedBlockStorage[] sections = chunk.getBlockStorageArray();
        var scanned = new IntOpenHashSet();
        for (var section : sections) {
            if (section == null) continue;
            if (meteorites == null) meteorites = MeteoritesWorldData.get(level);
            int index = section.getYLocation() >> 4;
            changed |= updateSection(meteorites, compassRegion, chunk, index, section);
            scanned.add(index);
        }
        // Targets learned from block changes can belong to sections omitted by a chunk's array view.
        var known = compassRegion.getTargetSections(chunk.x, chunk.z);
        int[] indices = known.elements();
        for (int i = 0, size = known.size(); i < size; i++) {
            int index = indices[i];
            if (scanned.contains(index)) continue;
            if (meteorites == null) meteorites = MeteoritesWorldData.get(level);
            changed |= updateSection(meteorites, compassRegion, chunk, index, null);
        }
        changed |= compassRegion.markChunkChecked(chunk.x, chunk.z);
        return changed;
    }

    public static void notifyBlockChange(WorldServer level, BlockPos pos) {
        Chunk chunk = level.getChunkProvider().getLoadedChunk(pos.getX() >> 4, pos.getZ() >> 4);
        if (chunk == null) {
            return;
        }

        var compassRegion = CompassRegion.get(level, chunk.getPos());
        int sectionIndex = pos.getY() >> 4;
        boolean changed = updateSection(MeteoritesWorldData.get(level), compassRegion, chunk, sectionIndex,
            ChunkSections.find(chunk, sectionIndex));
        changed |= compassRegion.markChunkChecked(chunk.x, chunk.z);
        if (changed) {
            clearCacheAndNotifyClients(level);
        }
    }

    private static boolean updateSection(MeteoritesWorldData meteorites, CompassRegion compassRegion, Chunk chunk,
                                         int sectionIndex, @Nullable ExtendedBlockStorage section) {
        int cx = chunk.x;
        int cz = chunk.z;
        List<BlockPos> targets = section != null && section.isEmpty() ? List.of()
            : findTargets(chunk, sectionIndex, section, AEBlocks.MYSTERIOUS_CUBE.block());
        boolean changed = compassRegion.setHasCompassTarget(cx, cz, sectionIndex, !targets.isEmpty());
        changed |= meteorites.syncCompassTargetsInSection(cx, cz, sectionIndex, targets);
        return changed;
    }

    @Nullable
    private static VarHandle findContainerField(Class<?> type, String... names) {
        for (String name : names) {
            try {
                var lookup = MethodHandles.privateLookupIn(BlockStateContainer.class, MethodHandles.lookup());
                return lookup.findVarHandle(BlockStateContainer.class, name, type);
            } catch (ReflectiveOperationException | SecurityException ignored) {
                // Try the other mapping. Without access the regular storage scan is always valid.
            }
        }
        return null;
    }

    // Only a miss is conclusive. Local palettes can retain states after the last block was removed.
    private static boolean paletteExcludes(ExtendedBlockStorage section, Block desiredBlock) {
        if (SECTION_PALETTE == null || SECTION_BITS == null || section.getClass() != ExtendedBlockStorage.class
            || desiredBlock == Blocks.AIR) return false;
        try {
            var data = section.getData();
            if (data == null || data.getClass() != BlockStateContainer.class) return false;
            var palette = (IBlockStatePalette) SECTION_PALETTE.get(data);
            int bits = (int) SECTION_BITS.get(data);
            if (bits < 4 || bits > 8 || palette == null
                || palette.getClass() != (bits == 4 ? BlockStatePaletteLinear.class : BlockStatePaletteHashMap.class)) {
                return false;
            }
            // Check every addressable ID, including any entries following a hole. idFor would mutate the palette.
            for (int id = 0, limit = 1 << bits; id < limit; id++) {
                var state = palette.getBlockState(id);
                if (state != null && state.getBlock() == desiredBlock) return false;
            }
            return true;
        } catch (RuntimeException ignored) {
            // A transformed palette may not permit direct access to every ID.
            return false;
        }
    }

    static ObjectArrayList<BlockPos> findTargets(Chunk chunk, int sectionIndex,
                                                 @Nullable ExtendedBlockStorage section, Block desiredBlock) {
        var targets = new ObjectArrayList<BlockPos>();
        if (section != null && paletteExcludes(section, desiredBlock)) return targets;
        var pos = section == null ? new BlockPos.MutableBlockPos() : null;
        int baseX = chunk.x << 4;
        int baseZ = chunk.z << 4;
        int baseY = sectionIndex << 4;
        for (int localX = 0; localX < 16; localX++) {
            for (int localY = 0; localY < 16; localY++) {
                for (int localZ = 0; localZ < 16; localZ++) {
                    var state = section != null ? section.get(localX, localY, localZ)
                        : chunk.getBlockState(pos.setPos(baseX + localX, baseY + localY, baseZ + localZ));
                    if (state.getBlock() == desiredBlock) {
                        targets.add(new BlockPos(baseX + localX, baseY + localY, baseZ + localZ));
                    }
                }
            }
        }
        return targets;
    }

    private static void notifyClients(WorldServer level) {
        var packet = new ClearCompassCachePacket();
        for (var player : level.playerEntities) {
            if (player instanceof EntityPlayerMP playerMp) {
                InitNetwork.sendToClient(playerMp, packet);
            }
        }
    }

    private record RegionQuery(WorldServer level, int regionX, int regionZ) {

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof RegionQuery(WorldServer level1, int regionX1, int regionZ1))) {
                return false;
            }
            return this.level == level1 && this.regionX == regionX1 && this.regionZ == regionZ1;
        }

        @Override
        public int hashCode() {
            int result = System.identityHashCode(this.level);
            result = 31 * result + this.regionX;
            result = 31 * result + this.regionZ;
            return result;
        }
    }

    private record ChunkIndexQuery(WorldServer level, int chunkX, int chunkZ) {

        @Override
        public boolean equals(Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof ChunkIndexQuery(WorldServer level1, int chunkX1, int chunkZ1))) {
                return false;
            }
            return this.level == level1 && this.chunkX == chunkX1 && this.chunkZ == chunkZ1;
        }

        @Override
        public int hashCode() {
            int result = System.identityHashCode(this.level);
            result = 31 * result + this.chunkX;
            result = 31 * result + this.chunkZ;
            return result;
        }
    }
}
