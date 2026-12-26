package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteTerrain;
import ae2.core.AEConfig;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.MeteoriteCompassSearch;
import ae2.worldgen.MeteoriteWorldGen;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2BooleanLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraft.world.storage.MapStorage;
import net.minecraft.world.storage.WorldSavedData;
import net.minecraftforge.common.util.Constants.NBT;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.util.BitSet;
import java.util.Collection;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

public class MeteoritesWorldData extends WorldSavedData {
    public static final String ID = "ae2_meteorites";
    // Used for completion bookkeeping; compass search regions follow MeteoriteCompassSearch.REGION_SIZE_CHUNKS.
    private static final int COMPLETION_REGION_SIZE_CHUNKS = 16;
    private static final int CHUNK_RADIUS = MeteoriteTerrain.RADIUS;
    static final int CHUNK_DIAMETER = CHUNK_RADIUS * 2 + 1;
    private static final int COMPLETED_BITMAP_LENGTH = CHUNK_DIAMETER * CHUNK_DIAMETER;
    private static final int MAX_COMPLETED_BITMAP_BYTES = (COMPLETED_BITMAP_LENGTH + Byte.SIZE - 1) / Byte.SIZE;
    private static final String TAG_COMPASS_TARGETS = "compassTargets";
    private static final String TAG_TARGET_POS = "pos";
    private static final String TAG_TARGET_XYZ = "xyz";
    private static final String TAG_LEGACY_SPAWN_DATA_CHECKED = "legacySpawnDataChecked";
    private static final String TAG_LEGACY_SPAWN_DATA_SIGNATURE = "legacySpawnDataSignature";
    private static final String TAG_LEGACY_SPAWN_DATA_FAILED_FILES = "legacySpawnDataFailedFiles";
    private static final String TAG_FAILED_FILE_NAME = "name";
    private static final String TAG_FAILED_FILE_LENGTH = "length";
    private static final String TAG_FAILED_FILE_LAST_MODIFIED = "lastModified";
    private static final long LEGACY_SCAN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(30);

    private final Long2ObjectLinkedOpenHashMap<PlacedMeteoriteSettings> meteorites = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectOpenHashMap<ObjectList<PlacedMeteoriteSettings>> meteoritesByCompassRegion =
        new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<ObjectList<PlacedMeteoriteSettings>> meteoritesByCompletionRegion =
        new Long2ObjectOpenHashMap<>();
    private final ObjectLinkedOpenHashSet<BlockPos> compassTargets = new ObjectLinkedOpenHashSet<>();
    private final Long2ObjectOpenHashMap<ObjectList<BlockPos>> compassTargetsByRegion = new Long2ObjectOpenHashMap<>();
    private final Long2ObjectOpenHashMap<Int2ObjectOpenHashMap<ObjectList<BlockPos>>> compassTargetsByChunk =
        new Long2ObjectOpenHashMap<>();
    private final Long2BooleanLinkedOpenHashMap generatedChunks = new Long2BooleanLinkedOpenHashMap();
    private final Long2ObjectLinkedOpenHashMap<BitSet> completedMeteoriteChunks = new Long2ObjectLinkedOpenHashMap<>();
    private final MeteoritePlacementQueue placements = new MeteoritePlacementQueue();
    private final Object2ObjectOpenHashMap<String, LegacySpawnDataFileSignature> legacySpawnDataFailedFiles =
        new Object2ObjectOpenHashMap<>();
    private boolean loadFailed;
    private boolean legacySpawnDataChecked;
    private String legacySpawnDataSignature;
    // Per loaded world data instance only. Even a persisted, completed migration needs a first check on load.
    private boolean legacyScanAttempted;
    private long lastLegacyScanNanos;

    public MeteoritesWorldData() {
        this(ID);
    }

    public MeteoritesWorldData(String name) {
        super(name);
    }

    public static MeteoritesWorldData get(World world) {
        if (!(world instanceof WorldServer worldServer)) {
            throw new IllegalStateException("MeteoritesWorldData requires a server world");
        }

        var result = getOrLoad(worldServer);
        if (!MeteoriteTerrain.managed(worldServer)) result.checkLegacySpawnData(worldServer, System.nanoTime());
        return result;
    }

    private static MeteoritesWorldData getOrLoad(WorldServer world) {
        MapStorage storage = world.getPerWorldStorage();
        MeteoritesWorldData result = (MeteoritesWorldData) storage.getOrLoadData(MeteoritesWorldData.class, ID);
        if (result == null) {
            result = new MeteoritesWorldData();
            storage.setData(ID, result);
        }
        return result;
    }

    void checkLegacySpawnData(WorldServer world, long nowNanos) {
        if (legacyScanAttempted && nowNanos - lastLegacyScanNanos < LEGACY_SCAN_INTERVAL_NANOS) {
            return;
        }
        legacyScanAttempted = true;
        lastLegacyScanNanos = nowNanos;

        var scan = LegacySpawnDataMigration.scan(getLegacySpawnDataDirectory(world), world.provider.getDimension());
        if (scan == null) {
            return; // Directory temporarily unreadable. Keep the saved signature and failed files for the next check.
        }
        if (legacySpawnDataChecked) {
            if (legacySpawnDataSignature == null) {
                // Older saves recorded completion without a signature. Do not replay already imported targets.
                legacySpawnDataSignature = scan.signature();
                markDirty();
                return;
            }
            if (legacySpawnDataSignature.equals(scan.signature())) {
                return;
            }
        }

        var migration = LegacySpawnDataMigration.migrate(scan, this);
        boolean statusChanged = legacySpawnDataChecked != migration.complete();
        legacySpawnDataChecked = migration.complete();
        if (migration.complete()) {
            legacySpawnDataSignature = scan.signature();
        }
        if (migration.changed() || migration.stateChanged() || statusChanged || migration.complete()) {
            markDirty();
        }
        if (migration.changed()) {
            ServerCompassService.clearCacheAndNotifyClients(world);
        }
    }

    static File getLegacySpawnDataDirectory(WorldServer world) {
        File worldDir = world.getSaveHandler().getWorldDirectory();
        return new File(new File(worldDir, "AE2"), "spawndata");
    }

    public static int getCompletedChunkIndex(PlacedMeteoriteSettings settings, int chunkX, int chunkZ) {
        int meteorChunkX = settings.pos().getX() >> 4;
        int meteorChunkZ = settings.pos().getZ() >> 4;
        int relativeX = chunkX - meteorChunkX + CHUNK_RADIUS;
        int relativeZ = chunkZ - meteorChunkZ + CHUNK_RADIUS;
        if (relativeX < 0 || relativeX >= CHUNK_DIAMETER || relativeZ < 0 || relativeZ >= CHUNK_DIAMETER) {
            return -1;
        }
        return relativeX + relativeZ * CHUNK_DIAMETER;
    }

    private static long packChunk(int chunkX, int chunkZ) {
        return ((long) chunkX & 4294967295L) | (((long) chunkZ & 4294967295L) << 32);
    }

    private static long packCompassRegion(int regionX, int regionZ) {
        return packChunk(regionX, regionZ);
    }

    private static long packCompletionRegion(int regionX, int regionZ) {
        return packChunk(regionX, regionZ);
    }

    private static long getCompassRegionKey(PlacedMeteoriteSettings settings) {
        return getCompassRegionKey(settings.pos());
    }

    private static long getCompassRegionKey(BlockPos pos) {
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        return packCompassRegion(MeteoriteCompassSearch.getRegion(chunkX), MeteoriteCompassSearch.getRegion(chunkZ));
    }

    private static long getCompletionRegionKey(PlacedMeteoriteSettings settings) {
        BlockPos pos = settings.pos();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        return packCompletionRegion(Math.floorDiv(chunkX, COMPLETION_REGION_SIZE_CHUNKS),
            Math.floorDiv(chunkZ, COMPLETION_REGION_SIZE_CHUNKS));
    }

    private static int unpackChunkX(long packedChunk) {
        return (int) (packedChunk & 4294967295L);
    }

    private static int unpackChunkZ(long packedChunk) {
        return (int) (packedChunk >>> 32);
    }

    private static BitSet readCompletedChunks(NBTTagCompound tag) {
        byte[] chunks = tag.getByteArray("chunks");
        if (chunks.length > MAX_COMPLETED_BITMAP_BYTES) {
            throw new IllegalArgumentException("Meteorite completion bitmap exceeds the supported size");
        }
        BitSet completedChunks = BitSet.valueOf(chunks);
        if (completedChunks.length() > COMPLETED_BITMAP_LENGTH) {
            completedChunks.clear(COMPLETED_BITMAP_LENGTH, completedChunks.length());
        }
        return completedChunks;
    }

    private static boolean hasMeteoriteSettings(NBTTagCompound tag) {
        return tag.hasKey(Constants.TAG_POS, NBT.TAG_LONG)
            && tag.hasKey(Constants.TAG_RADIUS, NBT.TAG_FLOAT)
            && tag.hasKey(Constants.TAG_CRATER, NBT.TAG_BYTE)
            && tag.hasKey(Constants.TAG_FALLOUT, NBT.TAG_BYTE)
            && tag.hasKey(Constants.TAG_PURE, NBT.TAG_BYTE)
            && tag.hasKey(Constants.TAG_LAKE, NBT.TAG_BYTE);
    }

    private static boolean containsSameTargets(ObjectList<BlockPos> previousTargets, Collection<BlockPos> targets) {
        if (previousTargets.size() != targets.size()) {
            return false;
        }

        return new ObjectOpenHashSet<>(previousTargets).containsAll(targets);
    }

    public boolean hasGenerated(int chunkX, int chunkZ) {
        requireValid();
        return generatedChunks.containsKey(packChunk(chunkX, chunkZ));
    }

    public boolean markGenerated(int chunkX, int chunkZ) {
        requireValid();
        if (placements.surveying(chunkX, chunkZ)) return false;
        long key = packChunk(chunkX, chunkZ);
        if (!generatedChunks.containsKey(key)) {
            generatedChunks.put(key, true);
            markDirty();
            return true;
        }
        return false;
    }

    public void addMeteorite(WorldServer world, PlacedMeteoriteSettings settings) {
        if (registerMeteorite(settings)) ServerCompassService.clearCacheAndNotifyClients(world);
    }

    private boolean registerMeteorite(PlacedMeteoriteSettings settings) {
        long key = settings.pos().toLong();
        boolean changed = removeCompassTarget(settings.pos());
        if (!meteorites.containsKey(key)) {
            meteorites.put(key, settings);
            addToCompassRegionBucket(settings);
            addToCompletionRegionBucket(settings);
            changed = true;
        }
        if (changed) markDirty();
        return changed;
    }

    private void addToCompassRegionBucket(PlacedMeteoriteSettings settings) {
        long key = getCompassRegionKey(settings);
        ObjectList<PlacedMeteoriteSettings> bucket = meteoritesByCompassRegion.get(key);
        if (bucket == null) {
            bucket = new ObjectArrayList<>();
            meteoritesByCompassRegion.put(key, bucket);
        }
        bucket.add(settings);
    }

    private void addToCompletionRegionBucket(PlacedMeteoriteSettings settings) {
        long key = getCompletionRegionKey(settings);
        ObjectList<PlacedMeteoriteSettings> bucket = meteoritesByCompletionRegion.get(key);
        if (bucket == null) {
            bucket = new ObjectArrayList<>();
            meteoritesByCompletionRegion.put(key, bucket);
        }
        bucket.add(settings);
    }

    public boolean syncCompassTargetsInSection(int chunkX, int chunkZ, int sectionIndex, Collection<BlockPos> targets) {
        boolean changed = false;
        var sections = compassTargetsByChunk.get(packChunk(chunkX, chunkZ));
        var previousTargets = sections == null ? null : sections.get(sectionIndex);
        if (previousTargets != null && containsSameTargets(previousTargets, targets)) {
            return false;
        }
        if (previousTargets != null) {
            for (BlockPos pos : new ObjectArrayList<>(previousTargets)) {
                changed |= removeCompassTarget(pos);
            }
        }
        for (BlockPos pos : targets) {
            changed |= addCompassTargetIfExtra(pos);
        }
        if (changed) {
            markDirty();
        }
        return changed;
    }

    public boolean hasCompassTargetsInChunk(int chunkX, int chunkZ) {
        return compassTargetsByChunk.containsKey(packChunk(chunkX, chunkZ));
    }

    /** Update extra targets after {@link ServerCompassService#replaceColumnTargets} has validated the column. */
    @ApiStatus.Internal
    public static boolean replaceExtraCompassTargetsInColumn(WorldServer world, int chunkX, int chunkZ,
                                                             ObjectSet<BlockPos> targets) {
        var data = getOrLoad(world);
        data.requireValid();
        return data.replaceExtraCompassTargetsInColumn(chunkX, chunkZ, targets);
    }

    private boolean replaceExtraCompassTargetsInColumn(int chunkX, int chunkZ, ObjectSet<BlockPos> targets) {
        boolean changed = false;
        var sections = compassTargetsByChunk.get(packChunk(chunkX, chunkZ));
        if (sections != null) {
            var stale = new ObjectArrayList<BlockPos>();
            for (var previous : sections.values()) {
                for (BlockPos pos : previous) {
                    if (!targets.contains(pos) || isRegisteredMeteorite(pos)) stale.add(pos);
                }
            }
            for (BlockPos pos : stale) changed |= removeCompassTarget(pos);
        }
        for (BlockPos pos : targets) changed |= addCompassTargetIfExtra(pos);
        if (changed) markDirty();
        return changed;
    }

    boolean addCompassTarget(BlockPos pos) {
        return addCompassTargetIfExtra(pos);
    }

    boolean isUnchangedFailedLegacySpawnDataFile(File file) {
        LegacySpawnDataFileSignature signature = legacySpawnDataFailedFiles.get(file.getName());
        return signature != null && signature.matches(file);
    }

    boolean recordFailedLegacySpawnDataFile(File file) {
        LegacySpawnDataFileSignature signature = LegacySpawnDataFileSignature.of(file);
        LegacySpawnDataFileSignature previous = legacySpawnDataFailedFiles.put(file.getName(), signature);
        return !signature.equals(previous);
    }

    boolean clearFailedLegacySpawnDataFile(File file) {
        return legacySpawnDataFailedFiles.remove(file.getName()) != null;
    }

    boolean retainFailedLegacySpawnDataFiles(Set<String> fileNames) {
        return legacySpawnDataFailedFiles.keySet().removeIf(name -> !fileNames.contains(name));
    }

    private boolean isRegisteredMeteorite(BlockPos pos) {
        var settings = meteorites.get(pos.toLong());
        return settings != null && settings.pos().equals(pos);
    }

    private boolean addCompassTargetIfExtra(BlockPos pos) {
        pos = pos.toImmutable();
        if (isRegisteredMeteorite(pos) || !compassTargets.add(pos)) return false;
        addToCompassTargetBucket(pos);
        addToCompassTargetSectionBucket(pos);
        return true;
    }

    private boolean removeCompassTarget(BlockPos pos) {
        if (!compassTargets.remove(pos)) return false;
        removeFromCompassTargetBucket(pos);
        removeFromCompassTargetSectionBucket(pos);
        return true;
    }

    private void addToCompassTargetBucket(BlockPos pos) {
        long key = getCompassRegionKey(pos);
        ObjectList<BlockPos> bucket = compassTargetsByRegion.get(key);
        if (bucket == null) {
            bucket = new ObjectArrayList<>();
            compassTargetsByRegion.put(key, bucket);
        }
        bucket.add(pos);
    }

    private void addToCompassTargetSectionBucket(BlockPos pos) {
        long key = packChunk(pos.getX() >> 4, pos.getZ() >> 4);
        var sections = compassTargetsByChunk.computeIfAbsent(key, ignored -> new Int2ObjectOpenHashMap<>());
        var bucket = sections.computeIfAbsent(pos.getY() >> 4, ignored -> new ObjectArrayList<>());
        bucket.add(pos);
    }

    private void removeFromCompassTargetBucket(BlockPos pos) {
        long key = getCompassRegionKey(pos);
        ObjectList<BlockPos> bucket = compassTargetsByRegion.get(key);
        if (bucket == null) {
            return;
        }

        bucket.remove(pos);
        if (bucket.isEmpty()) {
            compassTargetsByRegion.remove(key);
        }
    }

    private void removeFromCompassTargetSectionBucket(BlockPos pos) {
        long key = packChunk(pos.getX() >> 4, pos.getZ() >> 4);
        var sections = compassTargetsByChunk.get(key);
        if (sections == null) return;
        int sectionIndex = pos.getY() >> 4;
        var bucket = sections.get(sectionIndex);
        if (bucket == null) return;
        bucket.remove(pos);
        if (bucket.isEmpty()) {
            sections.remove(sectionIndex);
            if (sections.isEmpty()) compassTargetsByChunk.remove(key);
        }
    }

    public Iterable<PlacedMeteoriteSettings> getNearByMeteorites(int chunkX, int chunkZ) {
        int regionX = Math.floorDiv(chunkX, COMPLETION_REGION_SIZE_CHUNKS);
        int regionZ = Math.floorDiv(chunkZ, COMPLETION_REGION_SIZE_CHUNKS);
        return snapshotMeteorites(regionX - 1, regionX + 1, regionZ - 1, regionZ + 1);
    }

    private ObjectList<PlacedMeteoriteSettings> snapshotMeteorites(int minRegionX, int maxRegionX,
                                                                 int minRegionZ, int maxRegionZ) {
        ObjectList<PlacedMeteoriteSettings> result = ObjectLists.emptyList();
        for (int candidateRegionX = minRegionX; candidateRegionX <= maxRegionX; candidateRegionX++) {
            for (int candidateRegionZ = minRegionZ; candidateRegionZ <= maxRegionZ; candidateRegionZ++) {
                ObjectList<PlacedMeteoriteSettings> bucket =
                    meteoritesByCompletionRegion.get(packCompletionRegion(candidateRegionX, candidateRegionZ));
                if (bucket != null) {
                    if (result.isEmpty()) {
                        result = new ObjectArrayList<>(bucket);
                    } else {
                        result.addAll(bucket);
                    }
                }
            }
        }
        return result;
    }

    public ObjectList<BlockPos> getMeteoriteTargetsInCompassRegion(int regionX, int regionZ,
                                                                   Predicate<BlockPos> includeGeneratedMeteoriteTarget) {
        ObjectList<BlockPos> result = new ObjectArrayList<>();
        var seen = new ObjectOpenHashSet<BlockPos>();

        ObjectList<PlacedMeteoriteSettings> meteoriteBucket =
            meteoritesByCompassRegion.get(packCompassRegion(regionX, regionZ));
        if (meteoriteBucket != null) {
            for (PlacedMeteoriteSettings settings : meteoriteBucket) {
                BlockPos pos = settings.pos();
                if (!placements.contains(pos.toLong(), pos.getX() >> 4, pos.getZ() >> 4)
                    && includeGeneratedMeteoriteTarget.test(pos) && seen.add(pos)) {
                    result.add(pos);
                }
            }
        }

        ObjectList<BlockPos> compassTargetBucket = compassTargetsByRegion.get(packCompassRegion(regionX, regionZ));
        if (compassTargetBucket != null) {
            for (BlockPos pos : compassTargetBucket) {
                if (seen.add(pos)) {
                    result.add(pos);
                }
            }
        }

        return result;
    }

    /** Only the generator's own random sequence may be suspended. Arbitrary caller RNGs remain synchronous. */
    public static Random placementRandom(long seed) {
        return AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick > 0 ? new MeteoriteRandom(seed) : new Random(seed);
    }

    /** Natural generator only. Caller-owned random sequences keep the immediate path. */
    public boolean deferCandidate(WorldServer world, int x, int z, Random random) {
        requireValid();
        if (MeteoriteTerrain.managed(world)) return true;
        if (!(random instanceof MeteoriteRandom owned)) return false;
        if (hasGenerated(x, z) || hasPendingPlacement(x, z)) return true;
        long seed = world.getSeed();
        if (owned.state() != new MeteoriteRandom(MeteoriteWorldGen.placementSeed(seed, x, z)).state()) return false;
        if (owned.nextBoolean()) {
            if (MeteoriteWorldGen.plan(seed, x, z) == null) {
                throw new IllegalArgumentException("Expected a natural meteorite candidate");
            }
            placements.survey(world, this, x, z, new MeteoriteSurvey(seed, x, z, owned));
        } else {
            // The failed spawn roll also belongs to this chunk's placement sequence.
            completeChunk(world, x, z, owned);
        }
        return true;
    }

    void finishSurvey(WorldServer world, PlacedMeteoriteSettings settings) {
        int x = settings.pos().getX() >> 4, z = settings.pos().getZ() >> 4;
        boolean changed = registerMeteorite(settings);
        // Publish the center and the backfill cursor together, before any compass callback can reenter.
        completeChunk(world, x, z, new MeteoriteRandom(MeteoriteStructure.centerSeed(world, x, z)));
        placements.backfill(settings);
        markDirty();
        if (changed) ServerCompassService.clearCacheAndNotifyClients(world);
    }

    public boolean hasPendingPlacement(int chunkX, int chunkZ) {
        requireValid();
        return placements.hasChunk(chunkX, chunkZ);
    }

    public int pendingPlacementCount() {
        requireValid();
        return placements.size();
    }

    /** Server-thread counters since this world's data was loaded. Only pending work is persisted. */
    public record PlacementDiagnostics(int pendingPieces, long slices, long finishedPieces, long synchronousFallbacks,
                                       long dormantTicks, int lastSteps, long maxSliceNanos) {
    }

    public PlacementDiagnostics placementDiagnostics() {
        requireValid();
        return placements.diagnostics();
    }

    public record GenerationDiagnostics(int pendingSurveys, int pendingBackfills, int pendingPieces,
                                        long confirmed, long surveySteps, long neighborChecks, long blockedSurveys) {
    }

    /** Server-thread counts since load. Each backfill job scans the original 9 by 9 footprint in strips. */
    public GenerationDiagnostics generationDiagnostics() {
        requireValid();
        return placements.generationDiagnostics();
    }

    void tickPlacements(WorldServer world, int maxSteps) {
        requireValid();
        placements.tick(world, this, maxSteps);
    }

    void setPlacementWorldOpen(boolean open) {
        placements.setOpen(open);
    }

    void wakePlacements(int x, int z) {
        placements.wake(x, z);
    }

    boolean isCompleted(PlacedMeteoriteSettings settings, int chunkX, int chunkZ) {
        int index = getCompletedChunkIndex(settings, chunkX, chunkZ);
        BitSet bits = completedMeteoriteChunks.get(settings.pos().toLong());
        return index >= 0 && bits != null && bits.get(index);
    }

    public void completeChunk(World world, int chunkX, int chunkZ, Random random) {
        requireValid();
        if (placements.surveying(chunkX, chunkZ)) return;
        // Placement can re-enter generation. Snapshot in region order, but claim each piece only just before use.
        var candidates = snapshotMeteorites(
            Math.floorDiv(chunkX - CHUNK_RADIUS, COMPLETION_REGION_SIZE_CHUNKS),
            Math.floorDiv(chunkX + CHUNK_RADIUS, COMPLETION_REGION_SIZE_CHUNKS),
            Math.floorDiv(chunkZ - CHUNK_RADIUS, COMPLETION_REGION_SIZE_CHUNKS),
            Math.floorDiv(chunkZ + CHUNK_RADIUS, COMPLETION_REGION_SIZE_CHUNKS));
        if (!candidates.isEmpty() && random instanceof MeteoriteRandom owned && world instanceof WorldServer server
            && !MeteoriteTerrain.managed(server)
            && placements.enqueue(server, this, candidates, chunkX, chunkZ, owned)) {
            return;
        }
        StructureBoundingBox chunkBounds = null;
        for (var settings : candidates) {
            // The completion bitmap covers exactly the piece's horizontal bounds.
            if (!markChunkCompleted(settings, chunkX, chunkZ)) {
                continue;
            }
            if (chunkBounds == null) {
                chunkBounds = new StructureBoundingBox(chunkX << 4, Integer.MIN_VALUE, chunkZ << 4,
                    (chunkX << 4) + 15, Integer.MAX_VALUE, (chunkZ << 4) + 15);
            }
            MeteoriteStructurePiece.postProcess(world, settings, random, chunkBounds);
        }
        if (!placements.hasChunk(chunkX, chunkZ)) markGenerated(chunkX, chunkZ);
    }

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        loadFailed = true;
        legacyScanAttempted = false;
        if (nbt.hasKey("completed") && !(nbt.getTag("completed") instanceof NBTTagList)) {
            throw new IllegalArgumentException("Meteorite completion data is not a list");
        }
        meteorites.clear();
        meteoritesByCompassRegion.clear();
        meteoritesByCompletionRegion.clear();
        compassTargets.clear();
        compassTargetsByRegion.clear();
        compassTargetsByChunk.clear();
        generatedChunks.clear();
        completedMeteoriteChunks.clear();
        placements.clear();
        legacySpawnDataFailedFiles.clear();
        legacySpawnDataChecked = nbt.getBoolean(TAG_LEGACY_SPAWN_DATA_CHECKED);
        legacySpawnDataSignature = nbt.hasKey(TAG_LEGACY_SPAWN_DATA_SIGNATURE, NBT.TAG_STRING)
            ? nbt.getString(TAG_LEGACY_SPAWN_DATA_SIGNATURE)
            : null;

        NBTTagList meteoriteTags = nbt.getTagList("meteorites", NBT.TAG_COMPOUND);
        for (int i = 0; i < meteoriteTags.tagCount(); i++) {
            NBTTagCompound meteoriteTag = meteoriteTags.getCompoundTagAt(i);
            if (!hasMeteoriteSettings(meteoriteTag)) {
                continue;
            }
            PlacedMeteoriteSettings settings = PlacedMeteoriteSettings.read(meteoriteTag);
            meteorites.put(settings.pos().toLong(), settings);
        }
        for (PlacedMeteoriteSettings settings : meteorites.values()) {
            addToCompassRegionBucket(settings);
            addToCompletionRegionBucket(settings);
        }

        NBTTagList compassTargetTags = nbt.getTagList(TAG_COMPASS_TARGETS, NBT.TAG_COMPOUND);
        for (int i = 0; i < compassTargetTags.tagCount(); i++) {
            NBTTagCompound targetTag = compassTargetTags.getCompoundTagAt(i);
            if (targetTag.hasKey(TAG_TARGET_XYZ, NBT.TAG_INT_ARRAY)) {
                int[] xyz = targetTag.getIntArray(TAG_TARGET_XYZ);
                if (xyz.length == 3) addCompassTarget(new BlockPos(xyz[0], xyz[1], xyz[2]));
            } else if (targetTag.hasKey(TAG_TARGET_POS, NBT.TAG_LONG)) {
                addCompassTarget(BlockPos.fromLong(targetTag.getLong(TAG_TARGET_POS)));
            }
        }

        NBTTagList chunkTags = nbt.getTagList("generated", NBT.TAG_COMPOUND);
        for (int i = 0; i < chunkTags.tagCount(); i++) {
            NBTTagCompound chunkTag = chunkTags.getCompoundTagAt(i);
            if (!chunkTag.hasKey("x", NBT.TAG_INT) || !chunkTag.hasKey("z", NBT.TAG_INT)) {
                continue;
            }
            int chunkX = chunkTag.getInteger("x");
            int chunkZ = chunkTag.getInteger("z");
            generatedChunks.put(packChunk(chunkX, chunkZ), true);
        }

        NBTTagList completedTags = nbt.getTagList("completed", NBT.TAG_COMPOUND);
        for (int i = 0; i < completedTags.tagCount(); i++) {
            NBTTagCompound completedTag = completedTags.getCompoundTagAt(i);
            if (!completedTag.hasKey("meteorite", NBT.TAG_LONG)) {
                continue;
            }
            long meteoriteKey = completedTag.getLong("meteorite");
            if (completedTag.hasKey("chunks", NBT.TAG_BYTE_ARRAY)) {
                BitSet completedChunks = readCompletedChunks(completedTag);
                if (!completedChunks.isEmpty()) {
                    completedMeteoriteChunks.put(meteoriteKey, completedChunks);
                }
            }
        }

        NBTTagList failedLegacyFiles = nbt.getTagList(TAG_LEGACY_SPAWN_DATA_FAILED_FILES, NBT.TAG_COMPOUND);
        for (int i = 0; i < failedLegacyFiles.tagCount(); i++) {
            NBTTagCompound failedFile = failedLegacyFiles.getCompoundTagAt(i);
            if (failedFile.hasKey(TAG_FAILED_FILE_NAME, NBT.TAG_STRING)
                && failedFile.hasKey(TAG_FAILED_FILE_LENGTH, NBT.TAG_LONG)
                && failedFile.hasKey(TAG_FAILED_FILE_LAST_MODIFIED, NBT.TAG_LONG)) {
                LegacySpawnDataFileSignature signature = LegacySpawnDataFileSignature.read(failedFile);
                legacySpawnDataFailedFiles.put(signature.name(), signature);
            }
        }
        placements.read(nbt, meteorites, generatedChunks, this);
        loadFailed = false;
    }

    private void requireValid() {
        if (loadFailed) {
            throw new IllegalStateException("Meteorite data failed to load; refusing to publish or overwrite it");
        }
    }

    @Override
    public @NotNull NBTTagCompound writeToNBT(NBTTagCompound compound) {
        requireValid();
        compound.setBoolean(TAG_LEGACY_SPAWN_DATA_CHECKED, legacySpawnDataChecked);
        if (legacySpawnDataSignature != null) {
            compound.setString(TAG_LEGACY_SPAWN_DATA_SIGNATURE, legacySpawnDataSignature);
        }

        NBTTagList generatedTags = new NBTTagList();
        for (long packedChunk : generatedChunks.keySet()) {
            NBTTagCompound chunkTag = new NBTTagCompound();
            chunkTag.setInteger("x", unpackChunkX(packedChunk));
            chunkTag.setInteger("z", unpackChunkZ(packedChunk));
            generatedTags.appendTag(chunkTag);
        }
        compound.setTag("generated", generatedTags);

        NBTTagList meteoriteTags = new NBTTagList();
        for (PlacedMeteoriteSettings settings : meteorites.values()) {
            meteoriteTags.appendTag(settings.write(new NBTTagCompound()));
        }
        compound.setTag("meteorites", meteoriteTags);

        NBTTagList compassTargetTags = new NBTTagList();
        for (BlockPos pos : compassTargets) {
            NBTTagCompound targetTag = new NBTTagCompound();
            long packed = pos.toLong();
            if (pos.equals(BlockPos.fromLong(packed))) {
                targetTag.setLong(TAG_TARGET_POS, packed);
            } else {
                // Packed BlockPos cannot preserve all physical coordinates in an extended-height world.
                targetTag.setIntArray(TAG_TARGET_XYZ, new int[]{pos.getX(), pos.getY(), pos.getZ()});
            }
            compassTargetTags.appendTag(targetTag);
        }
        compound.setTag(TAG_COMPASS_TARGETS, compassTargetTags);

        NBTTagList completedTags = new NBTTagList();
        for (Long2ObjectMap.Entry<BitSet> entry : completedMeteoriteChunks.long2ObjectEntrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }

            NBTTagCompound completedTag = new NBTTagCompound();
            completedTag.setLong("meteorite", entry.getLongKey());
            completedTag.setByteArray("chunks", entry.getValue().toByteArray());
            completedTags.appendTag(completedTag);
        }
        compound.setTag("completed", completedTags);
        placements.write(compound);

        NBTTagList failedLegacyFiles = new NBTTagList();
        for (LegacySpawnDataFileSignature signature : legacySpawnDataFailedFiles.values()) {
            failedLegacyFiles.appendTag(signature.write(new NBTTagCompound()));
        }
        compound.setTag(TAG_LEGACY_SPAWN_DATA_FAILED_FILES, failedLegacyFiles);

        return compound;
    }

    public boolean markChunkCompleted(PlacedMeteoriteSettings settings, int chunkX, int chunkZ) {
        if (placements.contains(settings.pos().toLong(), chunkX, chunkZ)) return false;
        int completionIndex = getCompletedChunkIndex(settings, chunkX, chunkZ);
        if (completionIndex < 0) {
            return false;
        }

        long meteoriteKey = settings.pos().toLong();
        BitSet completedChunks = completedMeteoriteChunks.get(meteoriteKey);
        if (completedChunks == null) {
            completedChunks = new BitSet(COMPLETED_BITMAP_LENGTH);
            completedMeteoriteChunks.put(meteoriteKey, completedChunks);
        }

        if (completedChunks.get(completionIndex)) {
            return false;
        }

        completedChunks.set(completionIndex);
        markDirty();
        return true;
    }

    private record LegacySpawnDataFileSignature(String name, long length, long lastModified) {
        static LegacySpawnDataFileSignature of(File file) {
            return new LegacySpawnDataFileSignature(file.getName(), file.length(), file.lastModified());
        }

        static LegacySpawnDataFileSignature read(NBTTagCompound tag) {
            return new LegacySpawnDataFileSignature(tag.getString(TAG_FAILED_FILE_NAME),
                tag.getLong(TAG_FAILED_FILE_LENGTH),
                tag.getLong(TAG_FAILED_FILE_LAST_MODIFIED));
        }

        boolean matches(File file) {
            return name.equals(file.getName()) && length == file.length() && lastModified == file.lastModified();
        }

        NBTTagCompound write(NBTTagCompound tag) {
            tag.setString(TAG_FAILED_FILE_NAME, name);
            tag.setLong(TAG_FAILED_FILE_LENGTH, length);
            tag.setLong(TAG_FAILED_FILE_LAST_MODIFIED, lastModified);
            return tag;
        }
    }
}
