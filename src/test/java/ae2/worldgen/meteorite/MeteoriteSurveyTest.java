package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteSurveyTest {
    private static final long SEED = 3527129814L;
    private static final int X = 412, Z = 5;
    private static final String SURVEYS = "pendingMeteoriteSurveys";
    private static final String BACKFILLS = "pendingMeteoriteBackfills";
    private static AutoCloseable environment;
    private int previousSteps;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    @BeforeEach
    void enable() {
        previousSteps = AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick;
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 4096;
    }

    @AfterEach
    void reset() {
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = previousSteps;
        MeteoriteWarmup.setHandler(null);
        ServerCompassService.clearCache();
    }

    @Test
    void centerAndRimWaitForRealColumnsAcrossReloadWithoutLoadingOrUnqueuing() throws Exception {
        var world = world(52);
        var data = MeteoritesWorldData.get(world);
        var plan = MeteoriteWorldGen.plan(SEED, X, Z);
        assertNotNull(plan);
        var reads = new ArrayList<BlockPos>();
        world.enableBlockNotifications(p -> reads.add(p.toImmutable()));
        generate(world, X, Z);
        var initial = save(data);
        assertEquals(1, data.pendingPlacementCount());
        assertTrue(data.hasPendingPlacement(X, Z));
        assertFalse(data.hasGenerated(X, Z));
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        data.setDirty(false);
        data.tickPlacements(world, 4096);
        assertEquals(initial, save(data));
        assertFalse(data.isDirty());
        data = reload(world, data);
        world.getChunk(X, Z);
        data.tickPlacements(world, 4096);
        var awaitingSurface = save(data);
        var first = new ChunkPos((plan.centerX() - plan.scanRadius()) >> 4, (plan.centerZ() - plan.scanRadius()) >> 4);
        data.tickPlacements(world, 4096);
        assertTrue(reads.isEmpty());
        assertEquals(1, world.getChunkProvider().loadedChunks.size());
        var firstChunk = world.getChunk(first.x, first.z);
        firstChunk.unloadQueued = true;
        data.tickPlacements(world, 4096);
        assertTrue(firstChunk.unloadQueued);
        assertEquals(awaitingSurface, save(data));
        assertTrue(reads.isEmpty());

        for (int x = first.x; x <= (plan.centerX() + plan.scanRadius()) >> 4; x++) {
            for (int z = first.z; z <= (plan.centerZ() + plan.scanRadius()) >> 4; z++) world.getChunk(x, z);
        }
        data.tickPlacements(world, 7);
        assertEquals(7, survey(data).getIntArray("heights").length);
        data = reload(world, data);
        generate(world, X, Z);
        for (int i = 0; i < 100 && !survey(data).hasKey("nextRim"); i++) {
            data.tickPlacements(world, 128);
            assertTrue(data.placementDiagnostics().lastSteps() <= 128);
        }
        assertEquals(46, survey(data).getInteger("centerY"));
        assertEquals(0, survey(data).getInteger("nextRim"));
        int columns = 0;
        for (var read : reads) {
            if (read.getY() == world.maxY) columns++;
        }
        int width = 2 * plan.scanRadius() + 1;
        assertEquals(width * width, columns);
        var rim = new ArrayList<BlockPos>();
        assertTrue(plan.visitRim(46, 63, (x, z) -> rim.add(new BlockPos(x, 63, z))));
        var target = rim.getFirst();
        assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(target.getX() >> 4, target.getZ() >> 4)));
        reads.clear();
        var checkpoint = save(data);
        data.setDirty(false);
        for (int i = 0; i < 100; i++) data.tickPlacements(world, 4096);
        assertTrue(reads.isEmpty());
        assertEquals(checkpoint, save(data));
        assertFalse(data.isDirty());
        assertEquals(0, checkpoint.getTagList("meteorites", 10).tagCount());
        var neighbor = world.getChunk(target);
        neighbor.unloadQueued = true;
        data.tickPlacements(world, 1);
        assertTrue(neighbor.unloadQueued);
        assertEquals(checkpoint, save(data));
        data = reload(world, data);
        neighbor.unloadQueued = false;
        data.tickPlacements(world, 1);
        assertEquals(rim, reads);
        assertTrue(world.changes.isEmpty());
        assertFalse(data.hasGenerated(X, Z));
        assertEquals(1, data.generationDiagnostics().pendingBackfills());
        assertEquals(1, data.generationDiagnostics().pendingPieces());
        assertEquals(new PlacedMeteoriteSettings(new BlockPos(6596, 46, 81), 5.721511f, CraterType.NORMAL,
            FalloutMode.DEFAULT, true, true), settings(data));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void dryRimAndOceanFloorPreserveActualQueryOrderAcrossOneStepSaves(boolean ocean) throws Exception {
        var world = world(ocean ? 53 : 52);
        var reference = world(ocean ? 53 : 52);
        var plan = MeteoriteWorldGen.plan(SEED, X, Z);
        assertNotNull(plan);
        var rim = new ArrayList<BlockPos>();
        plan.visitRim(46, 63, (x, z) -> {
            rim.add(new BlockPos(x, 63, z));
            return false;
        });
        assertTrue(rim.size() > 5);
        for (var target : new HeightTestWorld[]{world, reference}) {
            if (ocean) target.biome = Biomes.OCEAN;
            area(target, X, Z, 2);
            for (int i = 0; i < (ocean ? 5 : rim.size()); i++) {
                target.setBlockState(rim.get(i), Blocks.STONE.getDefaultState(), 0);
            }
            target.changes.clear();
        }
        var expected = new ArrayList<BlockPos>();
        reference.enableBlockNotifications(p -> expected.add(p.toImmutable()));
        int y = MeteoriteStructure.getMeteoriteCenterY(reference, plan.centerX(), plan.centerZ(), plan.radius(),
            (int) Math.ceil(plan.radius()) + 1, reference.biome);
        assertEquals(46, y);
        boolean lake = MeteoriteStructure.locateWaterAroundTheCrater(reference,
            new BlockPos(plan.centerX(), y, plan.centerZ()), plan.radius());
        assertEquals(ocean, lake);
        var actual = new ArrayList<BlockPos>();
        world.enableBlockNotifications(p -> actual.add(p.toImmutable()));
        var data = MeteoritesWorldData.get(world);
        generate(world, X, Z);
        boolean resumedRim = false;
        for (int step = 0; step < 3000 && data.generationDiagnostics().pendingSurveys() > 0; step++) {
            data.tickPlacements(world, 1);
            assertEquals(1, data.placementDiagnostics().lastSteps());
            if (data.generationDiagnostics().pendingSurveys() > 0 && survey(data).getInteger("nextRim") == 3) {
                data = reload(world, data);
                resumedRim = true;
            }
        }
        assertTrue(resumedRim);
        assertEquals(0, data.generationDiagnostics().pendingSurveys());
        assertEquals(expected, actual);
        assertEquals(y, settings(data).pos().getY());
        assertEquals(lake, settings(data).craterLake());
        assertEquals(ocean ? CraterType.NONE : CraterType.NORMAL, settings(data).craterType());
        assertTrue(world.changes.isEmpty());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void fiftyFourIntersectionsStayBoundedAndFinishExactlyOnceAfterDisablingAndReloading() throws Exception {
        var world = world(52);
        var reference = world(52);
        var data = MeteoritesWorldData.get(world);
        var expected = MeteoritesWorldData.get(reference);
        for (int x = X - 4; x <= X + 4; x++) {
            for (int z = 1; z <= 6; z++) {
                if (x != X || z != Z) {
                    data.markGenerated(x, z);
                    expected.markGenerated(x, z);
                }
            }
        }
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        generate(reference, X, Z);
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 4096;
        generate(world, X, Z);
        assertTrue(world.changes.isEmpty());
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        area(world, X, Z, 2);
        for (int t = 0; t < 100 && data.generationDiagnostics().pendingSurveys() > 0; t++) {
            data.tickPlacements(world, 4096);
        }
        assertEquals(settings(expected), settings(data));
        assertTrue(world.changes.isEmpty());
        var center = settings(data);
        var centerChunk = world.getChunk(X, Z);
        centerChunk.unloadQueued = true;
        data.tickPlacements(world, 3);
        assertEquals(3, data.generationDiagnostics().neighborChecks());
        assertEquals(4, data.generationDiagnostics().pendingPieces());
        assertEquals(3, save(data).getTagList(BACKFILLS, 10).getCompoundTagAt(0).getInteger("next"));
        assertEquals(25, world.getChunkProvider().loadedChunks.size());
        assertTrue(centerChunk.unloadQueued);
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        data = reload(world, data);
        area(world, X, Z, 5);
        for (int tick = 0; tick < 5000 && data.pendingPlacementCount() != 0; tick++) {
            var before = data.generationDiagnostics();
            long completed = data.placementDiagnostics().finishedPieces();
            MeteoritePlacementEvents.onTick(new TickEvent.WorldTickEvent(Side.SERVER, TickEvent.Phase.END, world));
            assertTrue(data.placementDiagnostics().finishedPieces() - completed <= 1);
            assertTrue(data.generationDiagnostics().neighborChecks() - before.neighborChecks() <= 9);
            assertTrue(data.placementDiagnostics().lastSteps() <= 4096);
        }
        assertEquals(0, data.pendingPlacementCount());
        assertEquals(54, data.placementDiagnostics().finishedPieces());
        assertEquals(77, data.generationDiagnostics().neighborChecks());
        assertEquals(0, data.placementDiagnostics().synchronousFallbacks());
        var completed = save(data).getTagList("completed", 10).getCompoundTagAt(0).getByteArray("chunks");
        assertEquals(54, BitSet.valueOf(completed).cardinality());
        assertEquals(save(expected), save(data));
        assertEquals(reference.changes, world.changes);
        assertEquals(reference.rand.nextLong(), world.rand.nextLong());
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center.pos()).getBlock());
        var snapshot = save(data);
        generate(world, X, Z);
        generate(world, X - 4, Z - 4);
        assertEquals(snapshot, save(data));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void nestedGenerationAndUnloadDuringRimHintsLeaveAValidCheckpoint() throws Exception {
        var world = world(52);
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        var thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(server, Thread.currentThread());
        var field = WorldServer.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(world, server);
        area(world, X, Z, 2);
        var data = MeteoritesWorldData.get(world);
        var phases = new ArrayList<MeteoriteWarmup.Phase>();
        MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
            if (!phases.contains(phase)) phases.add(phase);
            var before = save(data);
            generate(world, X, Z);
            data.tickPlacements(level, 4096);
            assertEquals(before, save(data));
            if (phase == MeteoriteWarmup.Phase.RIM) {
                MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(level));
            }
        });
        generate(world, X, Z);
        assertEquals(0, data.generationDiagnostics().surveySteps());
        for (int tick = 0; tick < 100 && phases.size() < 2; tick++) data.tickPlacements(world, 128);
        assertEquals(List.of(MeteoriteWarmup.Phase.CENTER, MeteoriteWarmup.Phase.RIM), phases);
        assertEquals(1, data.generationDiagnostics().pendingSurveys());
        assertTrue(world.changes.isEmpty());
        var stopped = save(data);
        data.tickPlacements(world, 4096);
        assertEquals(stopped, save(data));
        MeteoriteWarmup.setHandler(null);
        var restored = reload(world, data);
        for (int tick = 0; tick < 100 && restored.generationDiagnostics().pendingSurveys() > 0; tick++) {
            restored.tickPlacements(world, 128);
        }
        assertEquals(1, restored.generationDiagnostics().confirmed());
        assertTrue(settings(restored).craterLake());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void missingCenterDoesNotBlockAnotherSurveyOrALaterNeighbor() throws Exception {
        var world = world(52);
        var data = MeteoritesWorldData.get(world);
        generate(world, 248, 2);
        generate(world, X, Z);
        generate(world, X - 1, Z);
        assertTrue(data.hasGenerated(X - 1, Z));
        assertEquals(2, data.generationDiagnostics().pendingSurveys());
        area(world, X, Z, 2);
        for (int t = 0; t < 100 && data.generationDiagnostics().confirmed() == 0; t++) data.tickPlacements(world, 128);
        assertEquals(1, data.generationDiagnostics().pendingSurveys());
        assertEquals(X, settings(data).pos().getX() >> 4);
        assertTrue(data.hasPendingPlacement(248, 2));
        assertFalse(data.hasGenerated(248, 2));
        generate(world, X + 1, Z);
        assertTrue(data.hasPendingPlacement(X + 1, Z));
        for (int t = 0; t < 1000 && data.placementDiagnostics().finishedPieces() < 3; t++) {
            data.tickPlacements(world, 4096);
        }
        assertEquals(3, data.placementDiagnostics().finishedPieces());
        assertEquals(1, data.pendingPlacementCount());
        assertTrue(data.isCompleted(settings(data), X - 1, Z));
        assertTrue(data.isCompleted(settings(data), X + 1, Z));
        assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(248, 2)));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void invalidSurveyAndBackfillCheckpointsCannotPublishOrOverwriteData() throws Exception {
        var world = world(52);
        var data = MeteoritesWorldData.get(world);
        generate(world, X, Z);
        area(world, X, Z, 2);
        data.tickPlacements(world, 1);
        var saved = save(data);
        for (int i = 0; i < 5; i++) {
            var bad = saved.copy();
            var rows = bad.getTagList(SURVEYS, 10);
            var row = rows.getCompoundTagAt(0);
            switch (i) {
                case 0 -> rows.appendTag(row.copy());
                case 1 -> row.removeTag("chunk");
                case 2 -> row.setIntArray("heights", new int[1024]);
                case 3 -> row.setString("crater", "UNKNOWN");
                case 4 -> row.setInteger("nextRim", 0);
            }
            reject(bad);
        }
        for (int i = 0; i < 100 && data.generationDiagnostics().pendingSurveys() > 0; i++) data.tickPlacements(world, 128);
        for (int i = 0; i < 3; i++) {
            var bad = save(data);
            var rows = bad.getTagList(BACKFILLS, 10);
            var row = rows.getCompoundTagAt(0);
            switch (i) {
                case 0 -> rows.appendTag(row.copy());
                case 1 -> row.setLong("meteorite", 17L);
                case 2 -> row.setInteger("next", 81);
            }
            reject(bad);
        }
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    private static void reject(NBTTagCompound bad) {
        var restored = new MeteoritesWorldData();
        assertThrows(IllegalArgumentException.class, () -> restored.readFromNBT(bad));
        assertThrows(IllegalStateException.class, restored::pendingPlacementCount);
        assertThrows(IllegalStateException.class, () -> save(restored));
    }

    private HeightTestWorld world(int groundY) throws Exception {
        var world = HeightTestWorld.create(0, 95, groundY, directory);
        world.seed = SEED;
        return world;
    }

    private static void area(HeightTestWorld world, int x, int z, int range) {
        for (int dx = -range; dx <= range; dx++) {
            for (int dz = -range; dz <= range; dz++) world.getChunk(x + dx, z + dz);
        }
    }

    private static void generate(HeightTestWorld world, int x, int z) {
        new MeteoriteWorldGen().generate(new Random(5), x, z, world, null, null);
    }

    private static NBTTagCompound save(MeteoritesWorldData data) {
        return data.writeToNBT(new NBTTagCompound());
    }

    private static NBTTagCompound survey(MeteoritesWorldData data) {
        return save(data).getTagList(SURVEYS, 10).getCompoundTagAt(0);
    }

    private static PlacedMeteoriteSettings settings(MeteoritesWorldData data) {
        var rows = save(data).getTagList("meteorites", 10);
        assertEquals(1, rows.tagCount());
        return PlacedMeteoriteSettings.read(rows.getCompoundTagAt(0));
    }

    private static MeteoritesWorldData reload(HeightTestWorld world, MeteoritesWorldData data) throws Exception {
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
        var serialized = new ByteArrayOutputStream();
        var checkpoint = save(data);
        CompressedStreamTools.writeCompressed(checkpoint, serialized);
        var restored = new MeteoritesWorldData();
        restored.readFromNBT(CompressedStreamTools.readCompressed(new ByteArrayInputStream(serialized.toByteArray())));
        world.getPerWorldStorage().setData(MeteoritesWorldData.ID, restored);
        MeteoritePlacementEvents.onLoad(new WorldEvent.Load(world));
        assertEquals(checkpoint, save(restored));
        return restored;
    }
}
