package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteTerrain;
import ae2.api.features.MeteoriteTerrain.Climate;
import ae2.api.features.MeteoriteTerrain.Decision;
import ae2.api.features.MeteoriteTerrain.Delivery;
import ae2.api.features.MeteoriteTerrain.Effect;
import ae2.api.features.MeteoriteTerrain.Kind;
import ae2.api.features.MeteoriteTerrain.Operation;
import ae2.api.features.MeteoriteTerrain.Scope;
import ae2.api.features.MeteoriteTerrain.Site;
import ae2.api.features.MeteoriteTerrain.Slice;
import ae2.api.features.MeteoriteWarmup;
import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.tile.misc.TileMysteriousCube;
import ae2.util.CollectionLoops;
import ae2.util.HeightTestWorld;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static ae2.api.features.MeteoriteTerrain.EMPTY;
import static ae2.api.features.MeteoriteTerrain.UNKNOWN;
import static org.junit.jupiter.api.Assertions.*;

class MeteoritePipelineTest {
    private static final long SEED = 3527129814L;
    private static final int X = 412, Z = 5;
    private static AutoCloseable environment;
    private int steps;
    private boolean presses, flawless;
    private HeightTestWorld world;
    private Scope scope;
    private Flat flat;
    @TempDir
    Path directory;

    @BeforeAll
    static void bootstrap() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void shutdown() throws Exception {
        environment.close();
    }

    @BeforeEach
    void open() throws Exception {
        steps = AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick;
        presses = AEConfig.WORLD_GEN.spawnPressesInMeteoritesEnabled;
        flawless = AEConfig.WORLD_GEN.spawnFlawlessOnly;
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        AEConfig.WORLD_GEN.spawnPressesInMeteoritesEnabled = true;
        AEConfig.WORLD_GEN.spawnFlawlessOnly = false;
        world = world(SEED, 52);
        scope = MeteoriteTerrain.open(world, "world-A", 19, -64, 320);
        flat = new Flat(52, Biomes.PLAINS);
    }

    @AfterEach
    void reset() {
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
        MeteoriteWarmup.setHandler(null);
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = steps;
        AEConfig.WORLD_GEN.spawnPressesInMeteoritesEnabled = presses;
        AEConfig.WORLD_GEN.spawnFlawlessOnly = flawless;
        ServerCompassService.clearCache();
    }

    private HeightTestWorld world(long seed, int ground) throws Exception {
        var result = HeightTestWorld.create(-64, 319, ground, directory);
        result.seed = seed;
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        var thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(server, Thread.currentThread());
        var field = WorldServer.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(result, server);
        return result;
    }

    private static class Flat implements MeteoriteTerrain.Columns, MeteoriteTerrain.Terrain {
        final Climate climate;
        final int ground;
        long version = 73;

        Flat(int ground, Biome biome) {
            this.climate = MeteoriteTerrain.climate(biome);
            this.ground = ground;
        }

        @Override public int surfaceY(int x, int z) { return ground + 1; }
        @Override public int oceanFloorY(int x, int z) { return Math.min(63, ground); }
        @Override public int minSectionY(int x, int z) { return -64; }
        @Override public int topY() { return ground | 15; }
        @Override public long revision() { return version; }
        @Override public Climate climate(int x, int y, int z) { return climate; }

        @Override
        public IBlockState get(int x, int y, int z) {
            return (y <= ground ? Blocks.STONE : Blocks.AIR).getDefaultState();
        }
    }

    private static class Page implements MeteoriteTerrain.Writer {
        final int tx, tz;
        final Flat input;
        final Object2ObjectOpenHashMap<BlockPos, IBlockState> writes = new Object2ObjectOpenHashMap<>();
        long previous = Long.MIN_VALUE;

        Page(int tx, int tz, Flat input) {
            this.tx = tx;
            this.tz = tz;
            this.input = input;
        }

        @Override public int chunkX() { return tx; }
        @Override public int chunkZ() { return tz; }
        @Override public long revision() { return input.revision(); }

        @Override
        public boolean replace(int x, int y, int z, IBlockState before, IBlockState state) {
            assertEquals(tx, x >> 4);
            assertEquals(tz, z >> 4);
            long key = ((long) y << 8) | ((z & 15) << 4) | (x & 15);
            assertTrue(key > previous);
            previous = key;
            assertSame(input.get(x, y, z), before);
            assertNotSame(before, state);
            assertNull(writes.put(new BlockPos(x, y, z), state));
            return true;
        }
    }

    private Site survey() {
        return MeteoriteTerrain.survey(scope, X, Z, flat.climate, flat);
    }

    private static void generate(HeightTestWorld world, int x, int z) {
        new MeteoriteWorldGen().generate(new Random(5), x, z, world, null, null);
    }

    private static NBTTagCompound roundTrip(NBTTagCompound tag) throws Exception {
        var bytes = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(tag, bytes);
        return CompressedStreamTools.readCompressed(new ByteArrayInputStream(bytes.toByteArray()));
    }

    @Test
    void reverseLookupEqualsExhaustiveForwardEnumerationAcrossRegionSeams() {
        for (long seed : new long[]{SEED, 17, -739, Long.MIN_VALUE, Long.MAX_VALUE}) {
            var all = new Long2ObjectOpenHashMap<MeteoriteWarmup.Plan>();
            for (int x = -103; x <= 103; x++) {
                for (int z = -103; z <= 103; z++) {
                    var plan = MeteoriteWorldGen.plan(seed, x, z);
                    if (plan == null) continue;
                    for (int tx = x - 4; tx <= x + 4; tx++) {
                        for (int tz = z - 4; tz <= z + 4; tz++) {
                            assertNull(all.put(((long) tx << 32) ^ (tz & 0xFFFFFFFFL), plan));
                        }
                    }
                }
            }
            for (int x = -99; x <= 99; x++) {
                for (int z = -99; z <= 99; z++) {
                    assertEquals(all.get(((long) x << 32) ^ (z & 0xFFFFFFFFL)), MeteoriteTerrain.candidate(seed, x, z));
                }
            }
        }
        assertNull(MeteoriteTerrain.candidate(SEED, Integer.MAX_VALUE, Integer.MIN_VALUE));
    }

    @Test
    void managedWorldSuppressesBothLegacyModesAndHintsButIndependentWorldStillGenerates() throws Exception {
        var independent = world(SEED, 52);
        assertThrows(IllegalStateException.class, () -> MeteoriteTerrain.open(world, "wrong", 1, -64, 320));
        MeteoriteWarmup.setHandler((level, _, _, _, _, _) -> assertNotSame(world, level));
        for (int limit : new int[]{0, 4096}) {
            AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = limit;
            generate(world, X, Z);
            generate(world, X - 1, Z);
            assertEquals(0, MeteoriteWarmup.preview(world, X, Z, 64));
            MeteoritePlacementEvents.onTick(new TickEvent.WorldTickEvent(Side.SERVER, TickEvent.Phase.END, world));
        }
        assertEquals(0, world.worldDirectoryLookups);
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        assertTrue(world.changes.isEmpty());
        assertEquals(new Random(17).nextLong(), world.rand.nextLong());
        var legacyData = MeteoritesWorldData.get(world);
        var rng = new Random(17);
        assertFalse(MeteoriteStructure.trySpawn(world, X, Z, rng, legacyData));
        assertEquals(new Random(17).nextLong(), rng.nextLong());
        assertTrue(legacyData.deferCandidate(world, X, Z, new MeteoriteRandom(SEED)));
        assertEquals(0, legacyData.pendingPlacementCount());
        assertEquals(0, world.worldDirectoryLookups);
        generate(independent, X, Z);
        var pending = MeteoritesWorldData.get(independent);
        assertEquals(1, pending.pendingPlacementCount());
        assertThrows(IllegalStateException.class, () -> MeteoriteTerrain.open(independent, "B", 19, -64, 320));
        assertEquals(1, pending.pendingPlacementCount());
        assertFalse(MeteoriteTerrain.managed(independent));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(independent));
        MeteoriteTerrain.close(world, scope);
        assertFalse(MeteoriteTerrain.managed(world));
        world.provider.setDimension(-1);
        assertNull(MeteoriteTerrain.open(world, "disabled", 19, -64, 320));
        world.provider.setDimension(0);
        MeteoriteWarmup.setHandler(null);
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        generate(world, X, Z);
        assertFalse(world.changes.isEmpty());
        assertTrue(MeteoritesWorldData.get(world).hasGenerated(X, Z));
    }

    @Test
    void orderedSurveyRejectsMissingInputsAndNeverUsesAnUnneededRimColumn() {
        var surface = new AtomicInteger();
        var rim = new AtomicInteger();
        var plan = MeteoriteTerrain.candidate(SEED, X - 4, Z - 4);
        var source = new Flat(52, Biomes.PLAINS) {
            @Override
            public int surfaceY(int x, int z) {
                int i = surface.getAndIncrement();
                assertEquals(plan.centerX() - 11 + i / 23, x);
                assertEquals(plan.centerZ() - 11 + i % 23, z);
                return 53;
            }

            @Override
            public int oceanFloorY(int x, int z) {
                assertEquals(0, rim.getAndIncrement());
                return 52;
            }
        };
        var site = MeteoriteTerrain.survey(scope, X, Z, source.climate, source);
        assertEquals(529, surface.get());
        assertEquals(1, rim.get());
        assertEquals(6596, site.centerX());
        assertEquals(46, site.centerY());
        assertEquals(81, site.centerZ());
        assertEquals(5.721511F, site.radius());
        assertEquals("NORMAL", site.crater());
        assertEquals("DEFAULT", site.fallout());
        assertTrue(site.pureCrater());
        assertTrue(site.craterLake());
        assertNull(MeteoriteTerrain.survey(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int surfaceY(int x, int z) { return UNKNOWN; }
            @Override public int minSectionY(int x, int z) { throw new AssertionError(); }
        }));
        assertNull(MeteoriteTerrain.survey(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int minSectionY(int x, int z) { return UNKNOWN; }
        }));
        assertNull(MeteoriteTerrain.survey(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int oceanFloorY(int x, int z) { return UNKNOWN; }
        }));
        assertNull(MeteoriteTerrain.survey(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int oceanFloorY(int x, int z) { version++; return 52; }
        }));
        var ocean = new Flat(53, Biomes.OCEAN) {
            @Override public int surfaceY(int x, int z) { throw new AssertionError(); }
        };
        assertEquals("NONE", MeteoriteTerrain.survey(scope, X, Z, ocean.climate, ocean).crater());
        assertEquals(46, MeteoriteTerrain.survey(scope, X, Z, ocean.climate, ocean).centerY());
        assertEquals(60, MeteoriteTerrain.survey(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int minSectionY(int x, int z) { return EMPTY; }
        }).centerY());
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
    }

    @Test
    void concurrentTargetsAndRestartMatchLiveGeneratorForTheRecordedFiftyFourPieceFootprint() throws Exception {
        var reference = world(SEED, 52);
        var site = survey();
        var order = new IntArrayList();
        generate(reference, X, Z);
        for (int i = 0; i < 81; i++) {
            int x = site.targetX(i), z = site.targetZ(i);
            assertEquals(i, site.targetIndex(x, z));
            if (z > 6) continue;
            order.add(i);
            if (x != X || z != Z) generate(reference, x, z);
        }
        assertEquals(54, order.size());
        var expected = new Object2ObjectOpenHashMap<>(reference.changes);
        expected.entrySet().removeIf(e -> {
            var pos = e.getKey();
            return flat.get(pos.getX(), pos.getY(), pos.getZ()) == e.getValue();
        });

        var baseline = new Int2ObjectOpenHashMap<Slice>();
        for (int j = 0; j < order.size(); j++) {
            int i = order.getInt(j);
            baseline.put(i, MeteoriteTerrain.prepare(site, site.targetX(i), site.targetZ(i), flat));
        }
        Collections.reverse(order);
        var decision = MeteoriteTerrain.decide(site, true);
        var actual = new Object2ObjectOpenHashMap<BlockPos, IBlockState>();
        int ticks = 0, cubes = 0;
        try (var pool = Executors.newFixedThreadPool(3)) {
            for (int pass = 0; pass < 2; pass++) {
                var current = decision.site();
                var half = new IntArrayList(order.subList(pass * 27, (pass + 1) * 27));
                var futures = new Int2ObjectOpenHashMap<CompletableFuture<Slice>>();
                for (int j = 0; j < half.size(); j++) {
                    int i = half.getInt(j);
                    futures.put(i, CompletableFuture.supplyAsync(() ->
                        MeteoriteTerrain.prepare(current, current.targetX(i), current.targetZ(i), flat), pool));
                }
                Collections.shuffle(half, new Random(pass));
                for (int j = 0; j < half.size(); j++) {
                    int i = half.getInt(j);
                    var slice = futures.get(i).get();
                    assertSameSlice(baseline.get(i), slice);
                    var page = new Page(slice.chunkX(), slice.chunkZ(), flat);
                    var result = decision.apply(slice, page);
                    assertNotNull(result);
                    decision = result.decision();
                    actual.putAll(page.writes);
                    var delivery = Delivery.read(decision, roundTrip(result.delivery().write()));
                    assertEquals(slice.effects(), delivery.effects());
                    for (var effect : slice.effects()) {
                        if (effect.kind() == Kind.WATER_TICK) ticks++;
                        if (effect.kind() == Kind.CUBE) cubes++;
                    }
                }
                var saved = roundTrip(decision.write());
                MeteoriteTerrain.close(world, scope);
                scope = MeteoriteTerrain.open(world, "world-A", 19, -64, 320);
                decision = Decision.read(scope, saved);
                assertEquals((pass + 1) * 27, decision.completedCount());
            }
        }
        assertEquals(3225, ticks);
        assertEquals(1, cubes);
        assertEquals(expected, actual);
        for (int i = 0; i < 81; i++) {
            assertEquals(site.targetZ(i) <= 6, decision.completed(site.targetX(i), site.targetZ(i)));
        }
        assertEquals(0, world.worldDirectoryLookups);
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        assertTrue(world.changes.isEmpty());
        assertEquals(new Random(17).nextLong(), world.rand.nextLong());
    }

    private static void assertSameSlice(Slice expected, Slice actual) {
        assertEquals(expected.size(), actual.size());
        assertEquals(expected.effects(), actual.effects());
        for (int i = 0; i < actual.size(); i++) {
            assertEquals(expected.x(i), actual.x(i));
            assertEquals(expected.y(i), actual.y(i));
            assertEquals(expected.z(i), actual.z(i));
            assertSame(expected.before(i), actual.before(i));
            assertSame(expected.after(i), actual.after(i));
        }
    }

    @Test
    void incompleteOrConflictingTargetCannotPublishOrConsumeACompletionSlot() {
        var site = survey();
        var decision = MeteoriteTerrain.decide(site, true);
        var denied = MeteoriteTerrain.decide(site, false);
        var original = decision.write();
        assertNull(MeteoriteTerrain.prepare(site, X, Z, new Flat(52, Biomes.PLAINS) {
            @Override public int topY() { return UNKNOWN; }
        }));
        assertNull(MeteoriteTerrain.prepare(site, X, Z, new Flat(52, Biomes.PLAINS) {
            int reads;
            @Override public IBlockState get(int x, int y, int z) { return ++reads == 500 ? null : super.get(x, y, z); }
        }));
        assertNull(MeteoriteTerrain.prepare(site, X, Z, new Flat(52, Biomes.PLAINS) {
            @Override public int topY() { version++; return super.topY(); }
        }));
        assertThrows(IllegalArgumentException.class, () -> MeteoriteTerrain.prepare(site, X - 5, Z, flat));
        var slice = MeteoriteTerrain.prepare(site, X, Z, flat);
        var page = new Page(X, Z, flat);
        assertThrows(IllegalStateException.class, () -> denied.apply(slice, page));
        assertFalse(Decision.read(scope, denied.write()).accepted());
        assertTrue(page.writes.isEmpty());
        assertNull(decision.apply(slice, new Page(X + 1, Z, flat)));
        flat.version++;
        assertNull(decision.apply(slice, page));
        flat.version--;
        var scratch = new Page(X, Z, flat) {
            @Override
            public boolean replace(int x, int y, int z, IBlockState before, IBlockState after) {
                return writes.size() < 5 && super.replace(x, y, z, before, after);
            }
        };
        assertNull(decision.apply(slice, scratch));
        assertEquals(5, scratch.writes.size());
        assertEquals(original, decision.write());
        assertTrue(world.changes.isEmpty());
        var next = decision.apply(slice, page).decision();
        assertTrue(next.completed(X, Z));
        assertThrows(IllegalStateException.class, () -> next.apply(slice, new Page(X, Z, flat)));
        assertEquals(1, next.completedCount());
        assertEquals(0, decision.completedCount());
    }

    @Test
    void ownerInstallsCubeOnceAndRecoversTheUnacknowledgedOperationAfterInterruption() throws Exception {
        var site = survey();
        var page = new Page(X, Z, flat);
        var result = MeteoriteTerrain.decide(site, true).apply(MeteoriteTerrain.prepare(site, X, Z, flat), page);
        var delivery = result.delivery();
        var chunk = world.getChunk(X, Z);
        page.writes.forEach((pos, state) -> world.setBlockState(pos, state, 0));
        var center = new BlockPos(site.centerX(), site.centerY(), site.centerZ());
        assertSame(AEBlocks.MYSTERIOUS_CUBE.block(), chunk.getBlockState(center).getBlock());
        assertNull(chunk.getTileEntityMap().get(center));
        assertTrue(delivery.effects().size() > 10);
        assertEquals(1, CollectionLoops.count(delivery.effects(), e -> e.kind() == Kind.CUBE));
        var operations = new ObjectOpenHashSet<Operation>();
        var fifo = new ObjectArrayList<Effect>();
        assertFalse(MeteoriteTerrain.install(world, chunk, delivery, (key, effect) -> {
            assertFalse(MeteoriteTerrain.install(world, chunk, delivery, (_, _) -> fail("Reentrant effect")));
            if (operations.size() == 5) return false;
            assertTrue(operations.add(key));
            fifo.add(effect);
            return true;
        }));
        var interrupted = delivery.next();
        assertTrue(interrupted >= 5);
        var inDoubt = delivery.operation(interrupted);
        assertThrows(IllegalStateException.class, () -> MeteoriteTerrain.install(world, chunk, delivery, (key, effect) -> {
            assertEquals(inDoubt, key);
            assertTrue(operations.add(key));
            fifo.add(effect);
            throw new IllegalStateException("Effect journal persisted before the chunk checkpoint");
        }));
        assertEquals(interrupted, delivery.next());
        var saved = roundTrip(delivery.write());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
        scope = MeteoriteTerrain.open(world, "world-A", 19, -64, 320);
        MeteoriteTerrain.close(world, site.scope());
        assertTrue(MeteoriteTerrain.managed(world));
        assertFalse(MeteoriteTerrain.install(world, chunk, delivery, (_, _) -> fail("Expired lease")));
        var restored = Delivery.read(Decision.read(scope, roundTrip(result.decision().write())), saved);
        assertEquals(inDoubt, restored.operation(restored.next()));
        assertFalse(MeteoriteTerrain.install(world, world.getChunk(X + 1, Z), restored, (_, _) -> fail("Wrong target")));
        chunk.unloadQueued = true;
        assertFalse(MeteoriteTerrain.install(world, chunk, restored, (_, _) -> fail("Unloading chunk")));
        assertTrue(chunk.unloadQueued);
        chunk.unloadQueued = false;
        CompletableFuture.runAsync(() -> assertThrows(IllegalStateException.class, () ->
            MeteoriteTerrain.install(world, chunk, restored, (_, _) -> fail("Worker effect")))).get();
        assertEquals(saved, restored.write());
        assertTrue(MeteoriteTerrain.install(world, chunk, restored, (key, effect) -> {
            if (operations.add(key)) fifo.add(effect);
            return true;
        }));
        assertTrue(restored.finished());
        assertEquals(CollectionLoops.filter(restored.effects(), e -> e.kind() != Kind.CUBE), fifo);
        assertEquals(restored.effects().size() - 1, operations.size());
        var tile = chunk.getTileEntityMap().get(center);
        assertInstanceOf(TileMysteriousCube.class, tile);
        assertEquals(center, tile.getPos());
        assertSame(world, tile.getWorld());
        assertTrue(MeteoriteTerrain.install(world, chunk, restored, (_, _) -> fail("Repeated effect")));
        assertSame(tile, chunk.getTileEntityMap().get(center));
        assertEquals(center, ServerCompassService.getClosestMeteorite(world, Math.floorDiv(X, 24),
            Math.floorDiv(Z, 24), center, false).orElseThrow());
        assertEquals(0, MeteoritesWorldData.get(world).pendingPlacementCount());
        assertEquals(2, world.getChunkProvider().loadedChunks.size());
        // Simulate a later player removal and the ordinary compass hook, then resume the finished journal.
        chunk.getTileEntityMap().remove(center);
        world.setBlockState(center, Blocks.AIR.getDefaultState(), 0);
        ServerCompassService.notifyBlockChange(world, center);
        var complete = Delivery.read(Decision.read(scope, result.decision().write()), roundTrip(restored.write()));
        assertTrue(MeteoriteTerrain.install(world, chunk, complete, (_, _) -> fail("Replayed loot")));
        assertNull(chunk.getTileEntityMap().get(center));
        assertTrue(ServerCompassService.getClosestMeteorite(world, Math.floorDiv(X, 24), Math.floorDiv(Z, 24),
            center, false).isEmpty());
    }

    @Test
    void protectedCellsAndLaterOverwritesNeverBecomeEmptyCopiedInventoriesOrDuplicateLoot() {
        var site = survey();
        var center = new BlockPos(site.centerX(), site.centerY(), site.centerZ());
        var withChest = new Flat(52, Biomes.PLAINS) {
            @Override
            public IBlockState get(int x, int y, int z) {
                if (center.equals(new BlockPos(x, y, z))) return Blocks.CHEST.getDefaultState();
                return super.get(x, y, z);
            }
        };
        var protectedSlice = MeteoriteTerrain.prepare(site, X, Z, withChest);
        var protectedPage = new Page(X, Z, withChest);
        assertNotNull(MeteoriteTerrain.decide(site, true).apply(protectedSlice, protectedPage));
        assertFalse(protectedPage.writes.containsKey(center));
        assertFalse(protectedPage.writes.containsValue(Blocks.CHEST.getDefaultState()));
        assertTrue(CollectionLoops.noneMatch(protectedSlice.effects(), e -> e.kind() == Kind.CUBE));

        var normal = MeteoriteTerrain.prepare(site, X, Z, flat);
        var page = new Page(X, Z, flat);
        var commit = MeteoriteTerrain.decide(site, true).apply(normal, page);
        var chunk = world.getChunk(X, Z);
        world.setBlockState(center, Blocks.CHEST.getDefaultState(), 0);
        var chest = new TileEntityChest();
        chunk.addTileEntity(center, chest);
        assertTrue(MeteoriteTerrain.install(world, chunk, commit.delivery(), (_, _) -> fail("Overwritten effect")));
        assertTrue(commit.delivery().finished());
        assertSame(chest, chunk.getTileEntityMap().get(center));
        assertSame(Blocks.CHEST, chunk.getBlockState(center).getBlock());
        assertTrue(ServerCompassService.getClosestMeteorite(world, Math.floorDiv(X, 24),
            Math.floorDiv(Z, 24), center, false).isEmpty());
    }

    @Test
    void corruptedOrMismatchedCheckpointsCannotBeTreatedAsMissing() throws Exception {
        var site = survey();
        var slice = MeteoriteTerrain.prepare(site, X, Z, flat);
        var decision = MeteoriteTerrain.decide(site, true);
        var commit = decision.apply(slice, new Page(X, Z, flat));
        var good = commit.decision().write();
        var delivery = commit.delivery().write();
        for (String key : good.getKeySet()) {
            var broken = good.copy();
            broken.removeTag(key);
            assertThrows(IllegalArgumentException.class, () -> Decision.read(scope, broken), key);
        }
        for (String key : delivery.getKeySet()) {
            var broken = delivery.copy();
            broken.removeTag(key);
            assertThrows(IllegalArgumentException.class, () -> Delivery.read(commit.decision(), broken), key);
        }
        var bits = good.copy();
        bits.setLong("high", 1L << 17);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(scope, bits));
        var moved = good.copy();
        moved.setInteger("y", site.centerY() + 1);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(scope, moved));
        var shifted = good.copy();
        shifted.setByte("low", (byte) 0);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(scope, shifted));
        assertThrows(IllegalArgumentException.class, () -> Delivery.read(decision, delivery));
        var other = world(SEED, 52);
        var otherScope = MeteoriteTerrain.open(other, "world-B", 19, -64, 320);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(otherScope, good));
        MeteoriteTerrain.close(other, otherScope);
        var newVersion = MeteoriteTerrain.open(other, "world-A", 20, -64, 320);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(newVersion, good));
        MeteoriteTerrain.close(other, newVersion);
        var changedHeight = MeteoriteTerrain.open(other, "world-A", 19, -64, 321);
        assertThrows(IllegalArgumentException.class, () -> Decision.read(changedHeight, good));
        MeteoriteTerrain.close(other, changedHeight);
        var invalid = delivery.copy();
        invalid.getIntArray("effects")[0] = 0;
        assertThrows(IllegalArgumentException.class, () -> Delivery.read(commit.decision(), invalid));
        assertEquals(delivery, commit.delivery().write());
        var badCursor = delivery.copy();
        badCursor.setInteger("next", 2);
        assertThrows(IllegalArgumentException.class, () -> Delivery.read(commit.decision(), badCursor));
        var read = Delivery.read(commit.decision(), delivery);
        delivery.getIntArray("effects")[0] = 0;
        assertEquals(commit.delivery().effects(), read.effects());
        assertThrows(UnsupportedOperationException.class, () -> slice.effects().removeFirst());
    }

    @Test
    void reFilledWaterKeepsSurfaceTicksEvenWhenTheStateIsUnchanged() {
        var site = survey();
        var flooded = new Flat(52, Biomes.PLAINS) {
            @Override public int topY() { return 63; }
            @Override public IBlockState get(int x, int y, int z) {
                return y > ground && y < 63 ? Blocks.WATER.getDefaultState() : super.get(x, y, z);
            }
        };
        var slice = MeteoriteTerrain.prepare(site, X, Z, flooded);
        var page = new Page(X, Z, flooded);
        var result = MeteoriteTerrain.decide(site, true).apply(slice, page);
        var ticks = CollectionLoops.filter(result.delivery().effects(), e -> e.kind() == Kind.WATER_TICK);
        assertEquals(256, ticks.size());
        for (int i = 0; i < ticks.size(); i++) {
            var tick = ticks.get(i);
            assertEquals((X << 4) + i / 16, tick.x());
            assertEquals((Z << 4) + i % 16, tick.z());
            assertEquals(62, tick.y());
            assertFalse(page.writes.containsKey(new BlockPos(tick.x(), tick.y(), tick.z())));
        }
    }

    @Test
    void allEightyOneTargetsIncludingEmptyOnesAreRecoverableInAnyOrder() throws Exception {
        var high = new Flat(274, Biomes.PLAINS);
        var site = MeteoriteTerrain.survey(scope, X, Z, high.climate, high);
        assertTrue(site.centerY() > 255);
        var decision = MeteoriteTerrain.decide(site, true);
        int empty = 0;
        for (int step = 0; step < 81; step++) {
            int i = (step * 43) % 81;
            int x = site.targetX(i), z = site.targetZ(i);
            var slice = MeteoriteTerrain.prepare(site, x, z, high);
            var page = new Page(x, z, high);
            var result = decision.apply(slice, page);
            decision = Decision.read(scope, roundTrip(result.decision().write()));
            if (slice.size() == 0) {
                assertTrue(result.delivery().finished());
                empty++;
            }
            assertTrue(decision.completed(x, z));
            assertTrue(CollectionLoops.allMatch(page.writes.keySet(), pos -> pos.getY() > 255));
        }
        assertTrue(empty > 0);
        assertEquals(81, decision.completedCount());
        assertThrows(IndexOutOfBoundsException.class, () -> site.targetX(81));
        assertThrows(IndexOutOfBoundsException.class, () -> site.targetZ(-1));
    }

    @Test
    void delayedRimReusesFrozenCenterAndDemandsTheOriginalProjection() {
        var center = MeteoriteTerrain.sampleCenter(scope, X, Z, flat.climate, new Flat(52, Biomes.PLAINS) {
            @Override public int oceanFloorY(int x, int z) { throw new AssertionError("Premature rim read"); }
        });
        var order = new ObjectArrayList<BlockPos>();
        assertFalse(center.visitRim((x, z) -> {
            order.add(new BlockPos(x, 63, z));
            return false;
        }));
        assertTrue(order.size() > 5);
        var visited = new ObjectArrayList<BlockPos>();
        var rim = new Flat(52, Biomes.PLAINS) {
            @Override public int surfaceY(int x, int z) { throw new AssertionError("Resampled center"); }
            @Override public int minSectionY(int x, int z) { throw new AssertionError("Resampled section"); }
            @Override public int oceanFloorY(int x, int z) {
                visited.add(new BlockPos(x, 63, z));
                if (visited.size() < 3) return 63;
                return visited.size() == 3 ? UNKNOWN : 52;
            }
        };
        assertNull(MeteoriteTerrain.finishSurvey(center, rim));
        assertEquals(order.subList(0, 3), visited);
        rim.version++;
        assertNull(MeteoriteTerrain.finishSurvey(center, rim));
        assertEquals(3, visited.size());
        rim.version--;
        var loaded = MeteoriteTerrain.finishSurvey(center, rim);
        assertTrue(loaded.craterLake());
        assertEquals(46, loaded.centerY());
        assertEquals(order.getFirst(), visited.getLast());
        assertEquals(MeteoriteTerrain.decide(survey(), true).write(), MeteoriteTerrain.decide(loaded, true).write());
    }

    @Test
    void boundedInstallationRetiresSupersededOperationsAndStopsWhenHostLeaseChanges() throws Exception {
        var site = survey();
        var page = new Page(X, Z, flat);
        var result = MeteoriteTerrain.decide(site, true).apply(MeteoriteTerrain.prepare(site, X, Z, flat), page);
        var delivery = result.delivery();
        var chunk = world.getChunk(X, Z);
        page.writes.forEach((pos, state) -> world.setBlockState(pos, state, 0));
        int cube = CollectionLoops.findFirst(delivery.effects(), e -> e.kind() == Kind.CUBE).orElseThrow().ordinal();
        assertTrue(delivery.retire(cube));
        assertFalse(delivery.retire(cube));
        assertTrue(delivery.retired(cube));
        int other = cube == 0 ? 1 : 0;
        assertTrue(delivery.retire(other));
        var pending = Delivery.read(result.decision(), roundTrip(delivery.write()));
        assertTrue(pending.retired(cube));
        assertTrue(pending.retired(other));
        var seen = new ObjectOpenHashSet<Operation>();
        MeteoriteTerrain.EffectSink sink = (id, effect) -> {
            assertNotEquals(Kind.CUBE, effect.kind());
            assertNotEquals(other, effect.ordinal());
            assertTrue(seen.add(id));
            assertThrows(IllegalStateException.class, () -> pending.retire(effect.ordinal()));
            return true;
        };
        assertFalse(MeteoriteTerrain.install(world, chunk, pending, sink, () -> false, 32));
        assertEquals(0, pending.next());
        assertFalse(MeteoriteTerrain.install(world, chunk, pending, sink, seen::isEmpty, 32));
        assertEquals(1, seen.size());
        while (!pending.finished()) {
            int before = pending.next();
            assertEquals(before + 13 >= pending.effects().size(),
                MeteoriteTerrain.install(world, chunk, pending, sink, () -> true, 13));
            assertEquals(Math.min(before + 13, pending.effects().size()), pending.next());
        }
        assertEquals(pending.effects().size() - 2, seen.size());
        assertTrue(chunk.getTileEntityMap().isEmpty());
        assertFalse(pending.retire(pending.next() - 1));
    }

    @Test
    void columnAdapterSeparatesSurfaceSeaFloorAndEmptyFromMissing() {
        class Profile implements MeteoriteTerrain.ColumnSource {
            int height = 91, reads;
            boolean missing, unknownFoliage;

            @Override public int motionTop(int x, int z) { return height; }
            @Override public Boolean foliage(int x, int y, int z, IBlockState state) {
                if (unknownFoliage) return null;
                return y == 90;
            }
            @Override public IBlockState get(int x, int y, int z) {
                assertEquals(-17, x);
                assertEquals(20, z);
                assertTrue(y >= -64 && y < 320);
                reads++;
                if (missing) return null;
                if (y == 90 || y == 79 || y == 42) return Blocks.STONE.getDefaultState();
                return (y > 63 ? Blocks.AIR : Blocks.WATER).getDefaultState();
            }
        }
        var source = new Profile();
        assertEquals(80, MeteoriteTerrain.surfaceY(scope, source, -17, 20));
        assertEquals(42, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -64));
        source.unknownFoliage = true;
        assertEquals(UNKNOWN, MeteoriteTerrain.surfaceY(scope, source, -17, 20));
        source.missing = true;
        assertEquals(UNKNOWN, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -64));
        source.reads = 0;
        source.height = 43;
        assertEquals(42, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -64));
        source.height = -63;
        assertEquals(-64, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -64));
        source.height = EMPTY;
        assertEquals(-64, MeteoriteTerrain.surfaceY(scope, source, -17, 20));
        assertEquals(63, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, EMPTY));
        assertEquals(UNKNOWN, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, UNKNOWN));
        assertEquals(-32, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -32));
        assertEquals(0, source.reads);
        source.height = UNKNOWN;
        source.missing = source.unknownFoliage = false;
        assertEquals(80, MeteoriteTerrain.surfaceY(scope, source, -17, 20));
        assertEquals(42, MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -64));
        source.height = 321;
        assertThrows(IllegalArgumentException.class, () -> MeteoriteTerrain.surfaceY(scope, source, -17, 20));
        assertThrows(IllegalArgumentException.class, () -> MeteoriteTerrain.oceanFloorY(scope, source, -17, 20, -63));
    }

    @Test
    void privateTargetsMatchIndependentBiomeRulesAndStayWithinPartialSignedLayouts() throws Exception {
        var biomes = new Biome[]{Biomes.PLAINS, Biomes.OCEAN, Biomes.DESERT, Biomes.MESA, Biomes.ICE_PLAINS,
            Biomes.FOREST, Biomes.BEACH};
        var modes = new ObjectOpenHashSet<String>();
        var types = new ObjectOpenHashSet<String>();
        var random = new Random(198297L);
        for (int i = 0; i < 42; i++) {
            long seed = i == 0 ? Long.MIN_VALUE : i == 1 ? Long.MAX_VALUE : random.nextLong();
            int ground = switch (i % 5) {
                case 0 -> -27;
                case 1 -> 288;
                case 2 -> 59;
                case 3 -> 77;
                default -> 51;
            };
            int cx, cz;
            do {
                int rx = random.nextInt(61) - 30, rz = random.nextInt(61) - 30;
                var draws = new Random(seed + 124895654L + rx * 341873128712L + rz * 132897987541L);
                cx = rx * 24 + draws.nextInt(16);
                cz = rz * 24 + draws.nextInt(16);
            } while (MeteoriteWorldGen.plan(seed, cx, cz) == null);
            var biome = biomes[i % biomes.length];
            var input = new Flat(ground, biome) {
                @Override public IBlockState get(int x, int y, int z) {
                    if (y < -64 || y >= 319) throw new AssertionError("Out of range " + y);
                    return super.get(x, y, z);
                }
            };
            var independent = world(seed, ground);
            independent.biome = biome;
            var owner = world(seed, ground);
            AEConfig.WORLD_GEN.spawnFlawlessOnly = i % 3 == 0;
            AEConfig.WORLD_GEN.spawnPressesInMeteoritesEnabled = i % 4 != 0;
            var s = MeteoriteTerrain.open(owner, "trial-" + i, 19, -64, 319);
            var site = MeteoriteTerrain.survey(s, cx, cz, input.climate, input);
            modes.add(site.fallout());
            types.add(site.crater());
            var first = MeteoriteTerrain.prepare(site, cx, cz, input);
            assertNotNull(first);
            var page = new Page(cx, cz, input);
            var published = MeteoriteTerrain.decide(site, true).apply(first, page);
            assertNotNull(published);
            var restored = Decision.read(s, roundTrip(published.decision().write()));
            assertSameSlice(first, MeteoriteTerrain.prepare(restored.site(), cx, cz, input));
            assertEquals(first.effects(), Delivery.read(restored, roundTrip(published.delivery().write())).effects());
            assertTrue(CollectionLoops.allMatch(first.effects(), e -> e.y() >= -64 && e.y() < 319));
            assertEquals(AEConfig.WORLD_GEN.spawnPressesInMeteoritesEnabled,
                CollectionLoops.anyMatch(first.effects(), e -> e.kind() == Kind.CUBE));
            generate(independent, cx, cz);
            var live = MeteoritesWorldData.get(independent).getNearByMeteorites(cx, cz).iterator().next();
            assertEquals(live.pos(), new BlockPos(site.centerX(), site.centerY(), site.centerZ()));
            assertEquals(live.craterType().name(), site.crater());
            assertEquals(live.fallout().name(), site.fallout());
            assertEquals(live.craterLake(), site.craterLake());
            assertEquals(live.pureCrater(), site.pureCrater());
            if (live.craterType() != CraterType.LAVA || !live.craterLake()) {
                var expected = new Object2ObjectOpenHashMap<>(independent.changes);
                expected.entrySet().removeIf(entry -> {
                    var p = entry.getKey();
                    return input.get(p.getX(), p.getY(), p.getZ()) == entry.getValue();
                });
                assertEquals(expected, page.writes, "case " + i);
            }
            assertTrue(owner.getChunkProvider().loadedChunks.isEmpty());
            assertEquals(new Random(17).nextLong(), owner.rand.nextLong());
            MeteoriteTerrain.close(owner, s);
            ServerCompassService.clearCache(independent);
        }
        // All vanilla MESA entries are also SANDY. Preserve that branch's priority.
        assertEquals(java.util.Set.of("DEFAULT", "SAND", "ICE_SNOW"), modes);
        assertTrue(types.containsAll(java.util.Set.of("NONE", "NORMAL", "LAVA", "WATER")), types::toString);
    }

    @Test
    void explicitClayModeAndLavaPillarsUseTheSameGeometryWithThePrivateMagmaStream() throws Exception {
        int x = X - 2, z = Z;
        var target = new StructureBoundingBox(x << 4, -64, z << 4, (x << 4) + 15, 319, (z << 4) + 15);
        long seed = MeteoriteWorldGen.placementSeed(SEED, x, z);
        var settings = new PlacedMeteoriteSettings(new BlockPos(6596, 57, 81), 6, CraterType.LAVA,
            FalloutMode.TERRACOTTA, false, true);
        var reference = world(SEED, 1);
        reference.biome = Biomes.MESA;
        reference.rand.setSeed(seed ^ 0x4D41474D415FL);
        var input = new Flat(1, Biomes.MESA);
        MeteoritePlacer.place(reference, settings, target, new Random(seed));
        var delta = MeteoritePlanning.prepare(scope, settings, x, z, input);
        var actual = new Object2ObjectOpenHashMap<BlockPos, IBlockState>();
        for (int i = 0; i < delta.size(); i++) {
            actual.put(new BlockPos(delta.x(i), delta.y(i), delta.z(i)), delta.after(i));
        }
        assertTrue(actual.containsValue(Blocks.MAGMA.getDefaultState()));
        assertTrue(actual.containsValue(Blocks.HARDENED_CLAY.getDefaultState()));
        assertEquals(reference.changes, actual);
        assertEquals(new Random(17).nextLong(), world.rand.nextLong());
    }

    @Test
    void hostCanOwnTheOnlyTargetLedgerAndRestoreUnrequestedSlicesFromTheFrozenSite() throws Exception {
        var site = survey();
        var record = roundTrip(site.write());
        var north = MeteoriteTerrain.prepare(site, X, Z - 1, flat);
        var payload = roundTrip(north.delivery().write());
        var east = MeteoriteTerrain.prepare(site, X + 1, Z, flat);
        var ids = new IntOpenHashSet();
        for (var s : new Slice[]{north, east}) {
            for (var e : s.effects()) assertTrue(ids.add(s.sourceOrdinal(e.ordinal())));
        }
        assertFalse(ids.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Decision.read(scope, record));
        assertThrows(IllegalArgumentException.class, () -> Site.read(scope, MeteoriteTerrain.decide(site, true).write()));
        MeteoriteTerrain.close(world, scope);
        scope = MeteoriteTerrain.open(world, "world-A", 19, -64, 320);
        var restored = Site.read(scope, record);
        var delivery = Delivery.read(restored, payload);
        assertEquals(X, delivery.chunkX());
        assertEquals(Z - 1, delivery.chunkZ());
        assertEquals(north.effects(), delivery.effects());
        assertEquals(north.delivery().operation(0), delivery.operation(0));
        // A later target needs only its own original input. Never query the player's current center.
        var later = new Flat(52, Biomes.PLAINS) {
            @Override public int surfaceY(int x, int z) { throw new AssertionError("Re-surveyed center"); }
            @Override public int oceanFloorY(int x, int z) { throw new AssertionError("Re-surveyed rim"); }
            @Override public IBlockState get(int x, int y, int z) {
                assertEquals(X + 1, x >> 4);
                assertEquals(Z, z >> 4);
                return super.get(x, y, z);
            }
        };
        assertSameSlice(east, MeteoriteTerrain.prepare(restored, X + 1, Z, later));
        var wrongProjection = record.copy();
        wrongProjection.setLong("survey", 0);
        assertThrows(IllegalArgumentException.class, () -> Site.read(scope, wrongProjection));
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
    }

    @Test
    void onlyProvenSixSidedStillWaterCanOmitActivationAndNoBoundaryIsAssumed() {
        var site = survey();
        var page = new Page(X, Z, flat);
        var slice = MeteoriteTerrain.prepare(site, X, Z, flat);
        var result = MeteoriteTerrain.decide(site, true).apply(slice, page);
        var fluid = new ObjectOpenHashSet<BlockPos>();
        var ticks = new ObjectOpenHashSet<BlockPos>();
        for (var effect : result.delivery().effects()) {
            var pos = new BlockPos(effect.x(), effect.y(), effect.z());
            if (effect.kind() == Kind.FLUID) assertTrue(fluid.add(pos));
            if (effect.kind() == Kind.WATER_TICK) assertTrue(ticks.add(pos));
        }
        int enclosed = 0;
        var water = Blocks.WATER.getDefaultState();
        for (var entry : page.writes.entrySet()) {
            if (entry.getValue() != water) continue;
            var pos = entry.getKey();
            if (pos.getY() == 62) assertTrue(ticks.contains(pos));
            if (fluid.contains(pos)) continue;
            enclosed++;
            for (var direction : net.minecraft.util.EnumFacing.VALUES) {
                assertSame(water, page.writes.get(pos.offset(direction)));
            }
        }
        assertTrue(enclosed > 500);
        assertEquals(256, ticks.size());
    }

    @Test
    void installationValidatesTheExplicitInstanceWithoutLookingUpAWorldBlock() throws Exception {
        var site = survey();
        var page = new Page(X, Z, flat);
        var commit = MeteoriteTerrain.decide(site, true).apply(MeteoriteTerrain.prepare(site, X, Z, flat), page);
        var chunk = world.getChunk(X, Z);
        page.writes.forEach((pos, state) -> world.setBlockState(pos, state, 0));
        var wrong = new net.minecraft.world.chunk.Chunk(world, X, Z);
        chunk.unloadQueued = true;
        assertFalse(MeteoriteTerrain.install(world, wrong, commit.delivery(), (_, _) -> fail("Replaced instance")));
        assertTrue(chunk.unloadQueued);
        chunk.unloadQueued = false;
        world.enableBlockNotifications(pos -> fail("Read the World while installing " + pos));
        assertTrue(MeteoriteTerrain.install(world, chunk, commit.delivery(), (_, _) -> true));
        assertEquals(1, chunk.getTileEntityMap().size());
        assertEquals(0, world.worldDirectoryLookups);
        assertEquals(1, world.getChunkProvider().loadedChunks.size());
    }

    @Test
    void overwritingAnAnchorRetiresItsActivationAndExplicitTickByAbsoluteCoordinate() throws Exception {
        var site = survey();
        var delivery = MeteoriteTerrain.prepare(site, X, Z, flat).delivery();
        var expected = new Object2IntOpenHashMap<BlockPos>();
        for (var effect : delivery.effects()) {
            expected.addTo(new BlockPos(effect.x(), effect.y(), effect.z()), 1);
        }
        assertTrue(expected.containsValue(2));
        assertTrue(expected.containsValue(1));
        for (var entry : expected.object2IntEntrySet()) {
            var p = entry.getKey();
            assertEquals(entry.getIntValue(), delivery.retireAt(p.getX(), p.getY(), p.getZ()));
            assertEquals(0, delivery.retireAt(p.getX(), p.getY(), p.getZ()));
        }
        assertEquals(0, delivery.retireAt(X << 4, -64, Z << 4));
        assertThrows(IllegalArgumentException.class, () -> delivery.retireAt((X - 1) << 4, 62, Z << 4));
        var after = Delivery.read(site, roundTrip(delivery.write()));
        for (int i = 0; i < after.effects().size(); i++) assertTrue(after.retired(i));
        assertTrue(MeteoriteTerrain.install(world, world.getChunk(X, Z), after, (_, _) -> fail("Retired twice")));
    }
}
