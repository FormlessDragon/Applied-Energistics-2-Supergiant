package ae2.worldgen.meteorite;

import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.util.MeteoriteCompassSearch;
import ae2.worldgen.MeteoriteWorldGen;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraftforge.common.util.Constants.NBT;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteDeferredGenerationTest {
    // The seed-17 center overlaps both the north and west chunks across a negative region boundary.
    private static final int X = -15, Z = -33;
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
    void rememberConfig() {
        previousSteps = AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick;
    }

    @AfterEach
    void reset() {
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = previousSteps;
        ServerCompassService.clearCache();
    }

    @Test
    void generatorAndEarlierAndLaterNeighborsMatchImmediatePlacementAcrossSaveAndReload() throws Exception {
        assertEquals(0, new AEConfig.WorldGen().meteoritePlacementStepsPerTick);
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        var reference = HeightTestWorld.create(0, 127, 86, directory);
        var expected = MeteoritesWorldData.get(reference);
        expected.markGenerated(X, Z - 1);
        generate(reference, X, Z);
        generate(reference, X - 1, Z);
        assertEquals(0, expected.pendingPlacementCount());
        var center = center(expected);
        assertEquals(AEBlocks.SKY_STONE_BLOCK.block(), reference.getBlockState(center.north(4)).getBlock());
        assertEquals(AEBlocks.SKY_STONE_BLOCK.block(), reference.getBlockState(center.west(8)).getBlock());

        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 257;
        var world = HeightTestWorld.create(0, 127, 86, directory);
        var data = MeteoritesWorldData.get(world);
        data.markGenerated(X, Z - 1);
        generate(world, X, Z);
        assertTrue(world.changes.isEmpty());
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        assertEquals(1, data.generationDiagnostics().pendingSurveys());
        assertEquals(0, save(data).getTagList("meteorites", NBT.TAG_COMPOUND).tagCount());
        assertTrue(closest(world, center).isEmpty());
        loadArea(world, X, Z);
        confirm(world, data);
        assertEquals(center, center(data));
        assertTrue(world.changes.isEmpty());
        assertEquals(1, data.generationDiagnostics().pendingBackfills());
        for (int tick = 0; tick < 100 && data.generationDiagnostics().pendingBackfills() > 0; tick++) {
            data.tickPlacements(world, 257);
        }
        assertEquals(80, data.generationDiagnostics().neighborChecks());
        assertTrue(data.hasPendingPlacement(X, Z));
        assertTrue(data.hasPendingPlacement(X, Z - 1));
        assertFalse(data.hasGenerated(X, Z));
        assertTrue(data.hasGenerated(X, Z - 1));
        assertEquals(0, save(data).getTagList("completed", NBT.TAG_COMPOUND).tagCount());
        assertTrue(closest(world, center).isEmpty());

        data.setDirty(false);
        int before = world.changes.size();
        data.tickPlacements(world, 257);
        assertTrue(data.isDirty());
        assertTrue(world.changes.size() - before <= 257);
        assertEquals(2, data.pendingPlacementCount());
        data = reload(world, data);
        var checkpoint = save(data);
        generate(world, X, Z);
        generate(world, X, Z - 1);
        assertEquals(checkpoint, save(data));
        assertTrue(closest(world, center).isEmpty());

        loadArea(world, X, Z - 1);
        finish(world, data);
        assertTrue(data.hasGenerated(X, Z));
        assertEquals(center, closest(world, center).orElseThrow());
        assertFalse(data.hasGenerated(X - 1, Z));
        generate(world, X - 1, Z);
        assertTrue(data.hasPendingPlacement(X - 1, Z));
        loadArea(world, X - 1, Z);
        finish(world, data);
        assertEquals(reference.changes, world.changes);
        assertEquals(reference.rand.nextLong(), world.rand.nextLong());
        assertEquals(save(expected), save(data));
        assertEquals(center, closest(world, center).orElseThrow());

        world.setBlockState(center, Blocks.AIR.getDefaultState(), 3);
        ServerCompassService.notifyBlockChange(world, center);
        data = reload(world, data);
        generate(world, X, Z);
        generate(world, X - 1, Z);
        assertEquals(0, data.pendingPlacementCount());
        assertTrue(world.isAirBlock(center));
        assertTrue(closest(world, center).isEmpty());
    }

    @Test
    void missingAndUnloadingChunksStayDormantAndDoNotBlockOtherWork() throws Exception {
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 4096;
        var world = HeightTestWorld.create(0, 127, 86, directory);
        var data = MeteoritesWorldData.get(world);
        // A directly adjacent piece may itself have to wait for the unloading chunk.
        data.markGenerated(X, Z - 2);
        generate(world, X, Z);
        var chunk = world.getChunk(X, Z);
        chunk.unloadQueued = true;
        var before = save(data);
        data.setDirty(false);
        data.tickPlacements(world, 4096);
        assertTrue(chunk.unloadQueued);
        assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(X, Z - 2)));
        assertFalse(data.isDirty());
        assertEquals(before, save(data));
        assertTrue(world.changes.isEmpty());

        loadArea(world, X, Z);
        confirm(world, data);
        chunk.unloadQueued = true;
        for (int tick = 0; tick < 100 && data.generationDiagnostics().pendingBackfills() > 0; tick++) {
            data.tickPlacements(world, 4096);
        }
        assertTrue(data.hasPendingPlacement(X, Z - 2));
        assertTrue(chunk.unloadQueued);
        assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(X, Z - 2)));
        loadArea(world, X, Z - 2);
        for (int tick = 0; tick < 1000 && data.hasPendingPlacement(X, Z - 2); tick++) {
            data.tickPlacements(world, 4096);
        }
        assertFalse(data.hasPendingPlacement(X, Z - 2));
        assertTrue(chunk.unloadQueued);
        assertTrue(data.hasPendingPlacement(X, Z));
        assertFalse(data.hasGenerated(X, Z));
        loadArea(world, X, Z);
        finish(world, data);
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center(data)).getBlock());
    }

    @Test
    void aHarvestedCubeCannotRespawnWhenAnInterruptedWorldResumesWithTheOptionOff() throws Exception {
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 127;
        var world = HeightTestWorld.create(0, 127, 86, directory);
        var data = MeteoritesWorldData.get(world);
        generate(world, X, Z);
        loadArea(world, X, Z);
        confirm(world, data);
        var center = center(data);
        for (int tick = 0; tick < 1000 && world.getBlockState(center).getBlock() != AEBlocks.MYSTERIOUS_CUBE.block(); tick++) {
            data.tickPlacements(world, 127);
        }
        // The center exists, but the per-chunk decay pass is still pending.
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center).getBlock());
        assertTrue(data.hasPendingPlacement(X, Z));
        ServerCompassService.notifyBlockChange(world, center);
        assertTrue(closest(world, center).isEmpty());
        world.setBlockState(center, Blocks.AIR.getDefaultState(), 3);
        ServerCompassService.notifyBlockChange(world, center);
        var checkpoint = save(data);
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
        data.tickPlacements(world, 4096);
        assertEquals(checkpoint, save(data));
        AEConfig.WORLD_GEN.meteoritePlacementStepsPerTick = 0;
        data = reload(world, data);
        MeteoritePlacementEvents.onTick(new TickEvent.WorldTickEvent(Side.SERVER, TickEvent.Phase.START, world));
        assertEquals(checkpoint, save(data));
        for (int tick = 0; tick < 1000 && data.hasPendingPlacement(X, Z); tick++) {
            MeteoritePlacementEvents.onTick(new TickEvent.WorldTickEvent(Side.SERVER, TickEvent.Phase.END, world));
        }
        assertTrue(data.hasGenerated(X, Z));
        assertEquals(0, data.pendingPlacementCount());
        assertNotEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(center).getBlock());
        assertTrue(closest(world, center).isEmpty());
    }

    private static void confirm(HeightTestWorld world, MeteoritesWorldData data) {
        for (int tick = 0; tick < 100 && data.generationDiagnostics().pendingSurveys() > 0; tick++) {
            data.tickPlacements(world, 257);
        }
        assertEquals(1, data.generationDiagnostics().confirmed());
    }

    private static void loadArea(HeightTestWorld world, int x, int z) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) world.getChunk(x + dx, z + dz);
        }
    }

    private static void generate(HeightTestWorld world, int x, int z) {
        new MeteoriteWorldGen().generate(new Random(5), x, z, world, null, null);
    }

    private static void finish(HeightTestWorld world, MeteoritesWorldData data) {
        for (int tick = 0; tick < 2000 && data.pendingPlacementCount() > 0; tick++) {
            int before = data.pendingPlacementCount();
            data.tickPlacements(world, 257);
            assertTrue(before - data.pendingPlacementCount() <= 1);
        }
        assertEquals(0, data.pendingPlacementCount());
    }

    private static NBTTagCompound save(MeteoritesWorldData data) {
        return data.writeToNBT(new NBTTagCompound());
    }

    private static MeteoritesWorldData reload(HeightTestWorld world, MeteoritesWorldData data) {
        var saved = save(data);
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
        ServerCompassService.clearCache(world);
        var restored = new MeteoritesWorldData();
        restored.readFromNBT(saved);
        world.getPerWorldStorage().setData(MeteoritesWorldData.ID, restored);
        MeteoritePlacementEvents.onLoad(new WorldEvent.Load(world));
        assertEquals(saved, save(restored));
        return restored;
    }

    private static BlockPos center(MeteoritesWorldData data) {
        var rows = save(data).getTagList("meteorites", NBT.TAG_COMPOUND);
        assertEquals(1, rows.tagCount());
        return PlacedMeteoriteSettings.read(rows.getCompoundTagAt(0)).pos();
    }

    private static Optional<BlockPos> closest(HeightTestWorld world, BlockPos center) {
        return ServerCompassService.getClosestMeteorite(world, MeteoriteCompassSearch.getRegion(X),
            MeteoriteCompassSearch.getRegion(Z), center, false);
    }
}
