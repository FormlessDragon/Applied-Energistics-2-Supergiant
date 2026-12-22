package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.server.services.compass.ServerCompassService;
import ae2.worldgen.MeteoriteWorldGen;
import it.unimi.dsi.fastutil.longs.Long2BooleanMap;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.ChunkProviderServer;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraftforge.common.util.Constants.NBT;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Per-dimension server-thread work. No live world, chunk or placer survives a slice. */
final class MeteoritePlacementQueue {
    private static final String TAG = "pendingMeteoritePlacements";
    private static final String SURVEYS = "pendingMeteoriteSurveys";
    private static final String BACKFILLS = "pendingMeteoriteBackfills";
    private static final int MAX_SURVEY_STEPS = 128;
    private static final int DIAMETER = MeteoritesWorldData.CHUNK_DIAMETER;
    private static final int MAX_PROBES = 16;
    private static final int QUANTUM = 16;
    private static final long TIME_LIMIT = TimeUnit.MILLISECONDS.toNanos(2);
    private final Long2ObjectLinkedOpenHashMap<ArrayDeque<Batch>> chunks = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<MeteoriteSurvey> surveys = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2IntLinkedOpenHashMap backfills = new Long2IntLinkedOpenHashMap();
    private int size;
    private boolean running;
    private boolean open = true;
    private long slices, finishedPieces, dormantTicks, maxSliceNanos;
    private int lastSteps;
    private boolean preferPlacement, preferBackfill;
    private long confirmed, surveySteps, neighborChecks, blockedSurveys;

    // One completeChunk invocation shares its RNG across all intersecting pieces, in snapshot order.
    private static final class Batch {
        long randomState;
        final ArrayDeque<PlacedMeteoriteSettings> pieces = new ArrayDeque<>(1);
        @Nullable NBTTagCompound progress;
        boolean placed;
        // Only a probe shortcut. The cursor is authoritative and rechecks the same cell after a reload.
        boolean waiting;
        int waitingX, waitingZ;

        Batch(MeteoriteRandom random) {
            randomState = random.state();
        }

        boolean checkColumn(ChunkProviderServer provider, int x, int z) {
            if (neighborsReady(provider, x, z)) return true;
            waiting = true;
            waitingX = x;
            waitingZ = z;
            return false;
        }
    }

    void setOpen(boolean open) {
        this.open = open;
    }

    void clear() {
        if (running) throw new IllegalStateException("Cannot replace active meteorite placement data");
        chunks.clear();
        surveys.clear();
        backfills.clear();
        preferPlacement = preferBackfill = false;
        confirmed = surveySteps = neighborChecks = blockedSurveys = 0;
        size = 0;
        slices = finishedPieces = dormantTicks = maxSliceNanos = 0;
        lastSteps = 0;
    }

    int size() {
        return size + surveys.size() + backfills.size();
    }

    MeteoritesWorldData.PlacementDiagnostics diagnostics() {
        return new MeteoritesWorldData.PlacementDiagnostics(size(), slices, finishedPieces, 0,
            dormantTicks, lastSteps, maxSliceNanos);
    }

    MeteoritesWorldData.GenerationDiagnostics generationDiagnostics() {
        return new MeteoritesWorldData.GenerationDiagnostics(surveys.size(), backfills.size(), size,
            confirmed, surveySteps, neighborChecks, blockedSurveys);
    }

    boolean surveying(int x, int z) {
        return !surveys.isEmpty() && surveys.containsKey(ChunkPos.asLong(x, z));
    }

    void survey(WorldServer world, MeteoritesWorldData data, int x, int z, MeteoriteSurvey survey) {
        surveys.put(ChunkPos.asLong(x, z), survey);
        data.markDirty();
        if (open) {
            MeteoritePlacementEvents.activate(world, data);
            boolean nested = running;
            running = true;
            try {
                MeteoriteWarmup.beforeCenter(world, survey.plan());
            } finally {
                running = nested;
            }
        }
    }

    // An unload can leave thousands of dormant journal entries ahead of a returning player. A load
    // only changes probe priority. No generation or live reads take place in the chunk callback.
    void wake(int x, int z) {
        if (!open || running) return;
        if (chunks.size() > MAX_PROBES) {
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) chunks.getAndMoveToFirst(ChunkPos.asLong(x + dx, z + dz));
            }
            chunks.getAndMoveToFirst(ChunkPos.asLong(x, z));
        }
        if (surveys.size() > MAX_PROBES / 2) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) surveys.getAndMoveToFirst(ChunkPos.asLong(x + dx, z + dz));
            }
        }
    }

    void backfill(PlacedMeteoriteSettings settings) {
        backfills.putIfAbsent(settings.pos().toLong(), 0);
    }

    boolean hasChunk(int x, int z) {
        return surveying(x, z) || (size != 0 && chunks.containsKey(ChunkPos.asLong(x, z)));
    }

    boolean contains(long meteorite, int x, int z) {
        if (size == 0) return false;
        var batches = chunks.get(ChunkPos.asLong(x, z));
        if (batches == null) return false;
        for (var batch : batches) {
            for (var settings : batch.pieces) {
                if (settings.pos().toLong() == meteorite) return true;
            }
        }
        return false;
    }

    boolean enqueue(WorldServer world, MeteoritesWorldData data, List<PlacedMeteoriteSettings> candidates,
                    int x, int z, MeteoriteRandom random) {
        Batch batch = null;
        for (var settings : candidates) {
            if (MeteoritesWorldData.getCompletedChunkIndex(settings, x, z) < 0
                || data.isCompleted(settings, x, z) || contains(settings.pos().toLong(), x, z)) continue;
            if (batch == null) batch = new Batch(random);
            batch.pieces.add(settings);
        }
        if (batch == null) return hasChunk(x, z);
        // The journal is bounded by the 81 unique pieces per registered meteorite. A long flight can
        // leave more than 2048 dormant pieces. Never force-load a new chunk to make space for one.
        chunks.computeIfAbsent(ChunkPos.asLong(x, z), _ -> new ArrayDeque<>(1)).add(batch);
        size += batch.pieces.size();
        data.markDirty();
        // A nested callback can unload the world. Queue every sibling before issuing any placement hints.
        if (open) MeteoritePlacementEvents.activate(world, data);
        return true;
    }

    void tick(WorldServer world, MeteoritesWorldData data, int maxSteps) {
        if (!open || running || maxSteps <= 0 || size() == 0) return;
        running = true;
        try {
            long start = System.nanoTime();
            lastSteps = 0;
            int steps = Math.min(65536, maxSteps);
            int surveyProbes = Math.min(surveys.size(), chunks.isEmpty() ? MAX_PROBES : MAX_PROBES / 2);
            int pieceProbes = Math.min(chunks.size(), MAX_PROBES - surveyProbes);
            boolean placed = preferPlacement && place(world, data, steps, start, pieceProbes);
            boolean prepared = !placed && open && prepare(world, data, steps, start, surveyProbes);
            if (!preferPlacement && !prepared && open) placed = place(world, data, steps, start, pieceProbes);
            if (placed || prepared) {
                preferPlacement = prepared;
                slices++;
                maxSliceNanos = Math.max(maxSliceNanos, System.nanoTime() - start);
            } else {
                dormantTicks++;
            }
        } finally {
            running = false;
        }
    }

    private boolean prepare(WorldServer world, MeteoritesWorldData data, int steps, long start, int probes) {
        if (!preferBackfill || backfills.isEmpty()) {
            for (int i = 0; i < probes && open; i++) {
                long key = surveys.firstLongKey();
                var survey = surveys.getAndMoveToLast(key);
                var provider = world.getChunkProvider();
                Chunk chunk = provider.loadedChunks.get(key);
                if (ready(chunk)) {
                    lastSteps = survey.advance(world, chunk, Math.min(steps, MAX_SURVEY_STEPS), start + TIME_LIMIT,
                        () -> open && ready(chunk) && provider.loadedChunks.get(key) == chunk);
                    if (lastSteps > 0) {
                        surveySteps += lastSteps;
                        preferBackfill = true;
                        data.markDirty();
                        if (survey.finished()) {
                            surveys.remove(key);
                            confirmed++;
                            data.finishSurvey(world, survey.settings());
                        }
                        return true;
                    }
                }
                blockedSurveys++;
            }
        }
        if (!open || backfills.isEmpty()) return false;
        // The old x-then-z traversal now admits at most one strip per preparation slice, without
        // visiting live terrain. Newly generated neighbors can already have claimed their own piece.
        long id = backfills.firstLongKey();
        int next = backfills.getAndMoveToLast(id);
        var center = BlockPos.fromLong(id);
        int limit = Math.min(steps, DIAMETER - next % DIAMETER);
        while (lastSteps < limit && next < DIAMETER * DIAMETER) {
            int dx = next / DIAMETER - DIAMETER / 2, dz = next % DIAMETER - DIAMETER / 2;
            next++;
            lastSteps++;
            if (dx == 0 && dz == 0) continue;
            neighborChecks++;
            int x = (center.getX() >> 4) + dx, z = (center.getZ() >> 4) + dz;
            if (data.hasGenerated(x, z) || hasChunk(x, z)) {
                long seed = MeteoriteWorldGen.placementSeed(world.getSeed(), x, z);
                data.completeChunk(world, x, z, new MeteoriteRandom(seed));
            }
        }
        if (next == DIAMETER * DIAMETER) backfills.remove(id);
        else backfills.put(id, next);
        preferBackfill = false;
        data.markDirty();
        return true;
    }

    private boolean place(WorldServer world, MeteoritesWorldData data, int steps, long start, int probes) {
        for (int i = 0; i < probes && open; i++) {
            long key = chunks.firstLongKey();
            // getLoadedChunk cancels scheduled unloads in 1.12.2. Never pin or supply a chunk to do a slice.
            Chunk chunk = world.getChunkProvider().loadedChunks.get(key);
            if (ready(chunk) && advance(world, data, chunk, key, steps, start)) return true;
            if (open) chunks.getAndMoveToLast(key);
        }
        return false;
    }

    static boolean ready(@Nullable Chunk chunk) {
        return chunk != null && !chunk.unloadQueued && chunk.isLoaded();
    }

    // Direct notifications, comparators and a liquid switching to its flowing variant can read up to
    // two horizontal steps away, including diagonally at a corner. Farther absent chunks are fine, but
    // vanilla area-loaded checks (e.g. log removal and lighting) also accept chunks queued for unload.
    private static boolean neighborsReady(ChunkProviderServer provider, int x, int z) {
        int localX = x & 15, localZ = z & 15;
        int cx = x >> 4, cz = z >> 4;
        for (int dx = -1; dx <= 1; dx++) {
            int distanceX = dx == 0 ? 0 : dx < 0 ? localX + 1 : 16 - localX;
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                Chunk neighbor = provider.loadedChunks.get(ChunkPos.asLong(cx + dx, cz + dz));
                if (neighbor == null) {
                    int distanceZ = dz == 0 ? 0 : dz < 0 ? localZ + 1 : 16 - localZ;
                    if (distanceX + distanceZ <= 2) return false;
                } else if (!ready(neighbor)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean advance(WorldServer world, MeteoritesWorldData data, Chunk chunk, long key, int steps, long start) {
        var batches = chunks.get(key);
        var batch = batches.getFirst();
        var settings = batch.pieces.getFirst();
        int x = chunk.x, z = chunk.z;
        var provider = world.getChunkProvider();
        if (batch.waiting && !neighborsReady(provider, batch.waitingX, batch.waitingZ)) return false;
        BooleanSupplier available = () -> open && ready(chunk) && provider.loadedChunks.get(key) == chunk;
        if (!batch.placed) {
            if (batch.progress == null && !batch.waiting) MeteoriteWarmup.beforePlacement(world, x, z);
            if (!available.getAsBoolean()) return false;
            batch.waiting = false;
            MeteoritePlacementCursor.ColumnReady columnReady = (bx, bz) -> batch.checkColumn(provider, bx, bz);
            // Keep the published cursor and its RNG at the same boundary, including during block callbacks.
            var random = MeteoriteRandom.restore(batch.randomState);
            var placer = MeteoritePlacer.resume(world, settings, bounds(x, z), random, batch.progress);
            do {
                int n = Math.min(steps, QUANTUM);
                batch.placed = placer.advance(n, available, columnReady);
                lastSteps += n - placer.remainingSteps();
                steps -= n;
                if (batch.placed || placer.remainingSteps() != 0) break;
            } while (steps > 0 && System.nanoTime() - start < TIME_LIMIT);
            if (lastSteps == 0 && !batch.placed) return false;
            batch.progress = batch.placed ? null : placer.saveProgress();
            batch.randomState = random.state();
            data.markDirty();
        }
        // A callback may have unloaded the chunk during the last cell. Retry just the index, never the loot.
        if (!batch.placed || !available.getAsBoolean()) return true;
        ServerCompassService.updateArea(world, chunk);
        batch.pieces.removeFirst();
        batch.placed = false;
        size--;
        finishedPieces++;
        if (batch.pieces.isEmpty()) batches.removeFirst();
        if (batches.isEmpty()) {
            chunks.remove(key);
            data.markGenerated(x, z);
        }
        data.markChunkCompleted(settings, x, z);
        if ((settings.pos().getX() >> 4) == x && (settings.pos().getZ() >> 4) == z) {
            // Block callbacks can have indexed the cube while the pending center was still hidden.
            ServerCompassService.clearCacheAndNotifyClients(world);
        }
        return true;
    }

    private static StructureBoundingBox bounds(int x, int z) {
        return new StructureBoundingBox(x << 4, Integer.MIN_VALUE, z << 4,
            (x << 4) + 15, Integer.MAX_VALUE, (z << 4) + 15);
    }

    void write(NBTTagCompound tag) {
        if (surveys.isEmpty()) {
            tag.removeTag(SURVEYS);
        } else {
            var pending = new NBTTagList();
            for (var entry : surveys.long2ObjectEntrySet()) {
                pending.appendTag(entry.getValue().write(entry.getLongKey()));
            }
            tag.setTag(SURVEYS, pending);
        }
        if (backfills.isEmpty()) {
            tag.removeTag(BACKFILLS);
        } else {
            var pending = new NBTTagList();
            for (var entry : backfills.long2IntEntrySet()) {
                var row = new NBTTagCompound();
                row.setLong("meteorite", entry.getLongKey());
                row.setInteger("next", entry.getIntValue());
                pending.appendTag(row);
            }
            tag.setTag(BACKFILLS, pending);
        }
        if (size == 0) {
            tag.removeTag(TAG);
            return;
        }
        var rows = new NBTTagList();
        for (var entry : chunks.long2ObjectEntrySet()) {
            for (var batch : entry.getValue()) {
                var row = new NBTTagCompound();
                row.setLong("chunk", entry.getLongKey());
                row.setLong("random", batch.randomState);
                var pieces = new NBTTagList();
                for (var settings : batch.pieces) {
                    var piece = new NBTTagCompound();
                    piece.setLong("meteorite", settings.pos().toLong());
                    pieces.appendTag(piece);
                }
                row.setTag("pieces", pieces);
                if (batch.progress != null) row.setTag("progress", batch.progress.copy());
                row.setBoolean("placed", batch.placed);
                rows.appendTag(row);
            }
        }
        tag.setTag(TAG, rows);
    }

    private static NBTTagList rows(NBTTagCompound tag, String name) {
        if (!tag.hasKey(name)) return new NBTTagList();
        if (!(tag.getTag(name) instanceof NBTTagList rows)
            || (rows.tagCount() != 0 && rows.getTagType() != NBT.TAG_COMPOUND)) {
            throw new IllegalArgumentException("Invalid meteorite list " + name);
        }
        return rows;
    }

    void read(NBTTagCompound tag, Long2ObjectMap<PlacedMeteoriteSettings> meteorites, Long2BooleanMap generated,
              MeteoritesWorldData data) {
        var candidates = rows(tag, SURVEYS);
        for (int i = 0; i < candidates.tagCount(); i++) {
            var row = candidates.getCompoundTagAt(i);
            long key = row.getLong("chunk");
            if (generated.containsKey(key) || surveys.putIfAbsent(key, MeteoriteSurvey.read(row)) != null) {
                throw new IllegalArgumentException("Duplicate or completed meteorite survey");
            }
        }
        var neighbors = rows(tag, BACKFILLS);
        for (int i = 0; i < neighbors.tagCount(); i++) {
            var row = neighbors.getCompoundTagAt(i);
            long id = row.getLong("meteorite");
            int next = row.getInteger("next");
            if (!row.hasKey("meteorite", NBT.TAG_LONG) || !row.hasKey("next", NBT.TAG_INT)
                || !meteorites.containsKey(id) || backfills.containsKey(id) || next < 0 || next >= DIAMETER * DIAMETER) {
                throw new IllegalArgumentException("Invalid meteorite backfill");
            }
            backfills.put(id, next);
        }
        var rows = rows(tag, TAG);
        for (int i = 0; i < rows.tagCount(); i++) {
            var row = rows.getCompoundTagAt(i);
            var pieces = row.getTagList("pieces", NBT.TAG_COMPOUND);
            if (!row.hasKey("chunk", NBT.TAG_LONG) || !row.hasKey("random", NBT.TAG_LONG)
                || !row.hasKey("placed", NBT.TAG_BYTE) || pieces.tagCount() == 0 || pieces.tagCount() > meteorites.size()) {
                throw new IllegalArgumentException("Invalid pending meteorite batch");
            }
            long key = row.getLong("chunk");
            int x = (int) key, z = (int) (key >>> 32);
            var batch = new Batch(MeteoriteRandom.restore(row.getLong("random")));
            if (surveys.containsKey(key)) throw new IllegalArgumentException("Pending survey already has a placement");
            var batches = chunks.computeIfAbsent(key, _ -> new ArrayDeque<>(1));
            batch.placed = row.getBoolean("placed");
            if (!batches.isEmpty() && (batch.placed || row.hasKey("progress"))) {
                throw new IllegalArgumentException("Multiple active meteorite batches in a chunk");
            }
            batches.add(batch);
            for (int j = 0; j < pieces.tagCount(); j++) {
                var piece = pieces.getCompoundTagAt(j);
                long id = piece.getLong("meteorite");
                var settings = meteorites.get(id);
                if (!piece.hasKey("meteorite", NBT.TAG_LONG) || settings == null
                    || MeteoritesWorldData.getCompletedChunkIndex(settings, x, z) < 0
                    || data.isCompleted(settings, x, z) || contains(id, x, z)) {
                    throw new IllegalArgumentException("Missing, duplicate or completed pending meteorite");
                }
                batch.pieces.add(settings);
                size++;
            }
            if (row.hasKey("progress")) {
                if (batch.placed || !row.hasKey("progress", NBT.TAG_COMPOUND)) {
                    throw new IllegalArgumentException("Invalid pending meteorite progress");
                }
                batch.progress = row.getCompoundTag("progress").copy();
                MeteoritePlacer.validateProgress(batch.pieces.getFirst(), bounds(x, z), batch.progress);
            }
        }
    }
}
