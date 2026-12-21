package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.server.services.compass.ServerCompassService;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.Chunk;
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
    private static final int CAPACITY = 2048;
    private static final int MAX_PROBES = 16;
    private static final int QUANTUM = 64;
    private static final long TIME_LIMIT = TimeUnit.MILLISECONDS.toNanos(2);
    private final Long2ObjectLinkedOpenHashMap<ArrayDeque<Batch>> chunks = new Long2ObjectLinkedOpenHashMap<>();
    private int size;
    private boolean running;
    private boolean open = true;
    private long slices, finishedPieces, synchronousFallbacks, dormantTicks, maxSliceNanos;
    private int lastSteps;

    // One completeChunk invocation shares its RNG across all intersecting pieces, in snapshot order.
    private static final class Batch {
        long randomState;
        final ArrayDeque<PlacedMeteoriteSettings> pieces = new ArrayDeque<>();
        @Nullable NBTTagCompound progress;
        boolean placed;

        Batch(MeteoriteRandom random) {
            randomState = random.state();
        }
    }

    void setOpen(boolean open) {
        this.open = open;
    }

    void clear() {
        if (running) throw new IllegalStateException("Cannot replace active meteorite placement data");
        chunks.clear();
        size = 0;
        slices = finishedPieces = synchronousFallbacks = dormantTicks = maxSliceNanos = 0;
        lastSteps = 0;
    }

    int size() {
        return size;
    }

    MeteoritesWorldData.PlacementDiagnostics diagnostics() {
        return new MeteoritesWorldData.PlacementDiagnostics(size, slices, finishedPieces, synchronousFallbacks,
            dormantTicks, lastSteps, maxSliceNanos);
    }

    boolean hasChunk(int x, int z) {
        return size != 0 && chunks.containsKey(ChunkPos.asLong(x, z));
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
        // Backpressure applies only to new work. Never evict or restart a partially placed piece.
        if (batch.pieces.size() > CAPACITY - size) {
            synchronousFallbacks += batch.pieces.size();
            return false;
        }
        chunks.computeIfAbsent(ChunkPos.asLong(x, z), _ -> new ArrayDeque<>()).add(batch);
        size += batch.pieces.size();
        data.markDirty();
        // A nested callback can unload the world. Queue every sibling before issuing any placement hints.
        if (open) MeteoritePlacementEvents.activate(world, data);
        return true;
    }

    void tick(WorldServer world, MeteoritesWorldData data, int maxSteps) {
        if (!open || running || maxSteps <= 0 || size == 0) return;
        running = true;
        try {
            long start = System.nanoTime();
            lastSteps = 0;
            int probes = Math.min(chunks.size(), MAX_PROBES);
            for (int i = 0; i < probes; i++) {
                long key = chunks.firstLongKey();
                // getLoadedChunk cancels scheduled unloads in 1.12.2. Never pin or supply a chunk to do a slice.
                Chunk chunk = world.getChunkProvider().loadedChunks.get(key);
                if (chunk == null || !chunk.isLoaded() || chunk.unloadQueued) {
                    chunks.getAndMoveToLast(key);
                    continue;
                }
                advance(world, data, chunk, key, Math.min(65536, maxSteps), start);
                slices++;
                maxSliceNanos = Math.max(maxSliceNanos, System.nanoTime() - start);
                return; // At most one piece and one final compass scan per world tick.
            }
            dormantTicks++;
        } finally {
            running = false;
        }
    }

    private void advance(WorldServer world, MeteoritesWorldData data, Chunk chunk, long key, int steps, long start) {
        var batches = chunks.get(key);
        var batch = batches.getFirst();
        var settings = batch.pieces.getFirst();
        int x = chunk.x, z = chunk.z;
        BooleanSupplier available = () -> open && chunk.isLoaded() && !chunk.unloadQueued;
        if (!batch.placed) {
            if (batch.progress == null) MeteoriteWarmup.beforePlacement(world, x, z);
            if (!available.getAsBoolean()) return;
            // Keep the published cursor and its RNG at the same boundary, including during block callbacks.
            var random = MeteoriteRandom.restore(batch.randomState);
            var placer = MeteoritePlacer.resume(world, settings, bounds(x, z), random, batch.progress);
            do {
                int n = Math.min(steps, QUANTUM);
                batch.placed = placer.advance(n, available);
                lastSteps += n - placer.remainingSteps();
                steps -= n;
                if (batch.placed || placer.remainingSteps() != 0) break;
            } while (steps > 0 && System.nanoTime() - start < TIME_LIMIT);
            batch.progress = batch.placed ? null : placer.saveProgress();
            batch.randomState = random.state();
            data.markDirty();
        }
        // A callback may have unloaded the chunk during the last cell. Retry just the index, never the loot.
        if (!batch.placed || !available.getAsBoolean() || world.getChunkProvider().loadedChunks.get(key) != chunk) {
            return;
        }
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
    }

    private static StructureBoundingBox bounds(int x, int z) {
        return new StructureBoundingBox(x << 4, Integer.MIN_VALUE, z << 4,
            (x << 4) + 15, Integer.MAX_VALUE, (z << 4) + 15);
    }

    void write(NBTTagCompound tag) {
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

    void read(NBTTagCompound tag, Long2ObjectMap<PlacedMeteoriteSettings> meteorites, MeteoritesWorldData data) {
        if (!tag.hasKey(TAG)) return;
        if (!(tag.getTag(TAG) instanceof NBTTagList rows)
            || (rows.tagCount() != 0 && rows.getTagType() != NBT.TAG_COMPOUND)) {
            throw new IllegalArgumentException("Invalid pending meteorite list");
        }
        for (int i = 0; i < rows.tagCount(); i++) {
            var row = rows.getCompoundTagAt(i);
            var pieces = row.getTagList("pieces", NBT.TAG_COMPOUND);
            if (!row.hasKey("chunk", NBT.TAG_LONG) || !row.hasKey("random", NBT.TAG_LONG)
                || !row.hasKey("placed", NBT.TAG_BYTE) || pieces.tagCount() == 0 || pieces.tagCount() > CAPACITY - size) {
                throw new IllegalArgumentException("Invalid pending meteorite batch");
            }
            long key = row.getLong("chunk");
            int x = (int) key, z = (int) (key >>> 32);
            var batch = new Batch(MeteoriteRandom.restore(row.getLong("random")));
            var batches = chunks.computeIfAbsent(key, _ -> new ArrayDeque<>());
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
