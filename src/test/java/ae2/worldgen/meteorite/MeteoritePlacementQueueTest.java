package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.event.world.ChunkEvent;
import net.minecraftforge.event.world.WorldEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoritePlacementQueueTest {
    private static AutoCloseable environment;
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

    @AfterEach
    void reset() {
        MeteoriteWarmup.setHandler(null);
        ServerCompassService.clearCache();
    }

    @Test
    void overlappingPiecesShareTheBatchRngAndLaterBatchesKeepTheirOwnSeeds() throws Exception {
        var plain = HeightTestWorld.create(0, 127, 100, directory);
        var world = HeightTestWorld.create(0, 127, 100, directory);
        var reference = MeteoritesWorldData.get(plain);
        var data = MeteoritesWorldData.get(world);
        for (int height : new int[]{20, 45}) {
            reference.addMeteorite(plain, piece(0, height));
            data.addMeteorite(world, piece(0, height));
        }
        reference.completeChunk(plain, 0, 0, new Random(89));
        data.completeChunk(world, 0, 0, new MeteoriteRandom(89));
        var late = piece(0, 70);
        reference.addMeteorite(plain, late);
        data.addMeteorite(world, late);
        reference.completeChunk(plain, 0, 0, new Random(73));
        data.completeChunk(world, 0, 0, new MeteoriteRandom(73));
        assertEquals(3, data.pendingPlacementCount());
        world.getChunk(0, 0);
        for (int remaining = 3; remaining > 0; remaining--) {
            var checkpoint = save(data);
            data.completeChunk(world, 0, 0, new Random(7));
            data.completeChunk(world, 0, 0, new MeteoriteRandom(3));
            assertEquals(checkpoint, save(data));
            assertFalse(data.hasGenerated(0, 0));
            data.readFromNBT(checkpoint);
            for (int tick = 0; tick < 1000 && data.pendingPlacementCount() == remaining; tick++) {
                data.tickPlacements(world, 59);
                assertTrue(data.placementDiagnostics().lastSteps() <= 59);
            }
            assertEquals(1, data.placementDiagnostics().finishedPieces());
            assertEquals(remaining - 1, data.pendingPlacementCount());
        }
        assertEquals(plain.changes, world.changes);
        assertEquals(save(reference), save(data));
        assertTrue(data.hasGenerated(0, 0));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void sleepingEdgeYieldsToReadyWorkAndResumesWithoutRepeatingOrSkippingStone() throws Exception {
        var world = HeightTestWorld.create(0, 127, 64, directory);
        var reference = HeightTestWorld.create(0, 127, 64, directory);
        var data = MeteoritesWorldData.get(world);
        var expected = MeteoritesWorldData.get(reference);
        var edge = new PlacedMeteoriteSettings(new BlockPos(-16, 25, 8), 4, CraterType.NONE,
            FalloutMode.DEFAULT, false, false);
        var other = piece(10, 25);
        for (var settings : new PlacedMeteoriteSettings[]{edge, other}) {
            data.addMeteorite(world, settings);
            expected.addMeteorite(reference, settings);
        }
        expected.completeChunk(reference, 10, 0, new Random(31));
        expected.completeChunk(reference, -1, 0, new Random(89));
        world.getChunk(-1, 0);
        data.completeChunk(world, -1, 0, new MeteoriteRandom(89));
        for (int i = 0; i < 100 && data.placementDiagnostics().dormantTicks() == 0; i++) {
            data.tickPlacements(world, 4096);
        }
        assertEquals(1, data.placementDiagnostics().dormantTicks());
        assertFalse(data.hasGenerated(-1, 0));
        assertFalse(data.isCompleted(edge, -1, 0));
        var asleep = save(data);
        data.setDirty(false);
        for (int i = 0; i < 100; i++) data.tickPlacements(world, 4096);
        assertEquals(101, data.placementDiagnostics().dormantTicks());
        assertEquals(0, data.placementDiagnostics().lastSteps());
        assertFalse(data.isDirty());
        assertTrue(world.changes.isEmpty());
        assertEquals(asleep, save(data));

        // A reload loses the transient wait hint. The first blocked attempt must still yield this very tick.
        data.readFromNBT(asleep);
        data.completeChunk(world, -1, 0, new MeteoriteRandom(9));
        assertEquals(asleep, save(data));
        world.getChunk(10, 0);
        data.completeChunk(world, 10, 0, new MeteoriteRandom(31));
        data.tickPlacements(world, 1);
        assertEquals(1, data.placementDiagnostics().lastSteps());
        for (int i = 0; i < 100 && data.hasPendingPlacement(10, 0); i++) data.tickPlacements(world, 4096);
        assertTrue(data.hasGenerated(10, 0));
        assertTrue(data.hasPendingPlacement(-1, 0));
        assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(-2, 0)));
        assertEquals(asleep.getTag("pendingMeteoritePlacements"), save(data).getTag("pendingMeteoritePlacements"));
        world.getChunk(-2, 0);
        for (int i = 0; i < 100 && data.pendingPlacementCount() > 0; i++) data.tickPlacements(world, 4096);
        assertTrue(data.isCompleted(edge, -1, 0));
        assertEquals(0, data.pendingPlacementCount());
        assertEquals(reference.changes, world.changes);
        assertEquals(save(expected), save(data));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void missingLakeNeighborPreservesPillarDepthAndBothRandomSequences() throws Exception {
        var world = HeightTestWorld.create(0, 127, 0, directory);
        var reference = HeightTestWorld.create(0, 127, 0, directory);
        var settings = new PlacedMeteoriteSettings(new BlockPos(-9, 57, -40), 6, CraterType.LAVA,
            FalloutMode.DEFAULT, false, true);
        var data = MeteoritesWorldData.get(world);
        data.addMeteorite(world, settings);
        data.completeChunk(world, -3, -3, new MeteoriteRandom(89));
        var pending = save(data);
        var cursor = new MeteoritePlacementCursor();
        cursor.begin(MeteoritePlacementCursor.Phase.LAKE, -48, 52, -40, 62);
        cursor.depth = 6;
        pending.getTagList("pendingMeteoritePlacements", 10).getCompoundTagAt(0).setTag("progress", cursor.write());
        data.readFromNBT(pending);
        var expected = MeteoritesWorldData.get(reference);
        expected.readFromNBT(pending);
        world.getChunk(-3, -3);
        data.tickPlacements(world, 1);
        assertEquals(pending, save(data));
        assertTrue(world.changes.isEmpty());

        data.readFromNBT(save(data));
        world.getChunk(-4, -3);
        reference.getChunk(-3, -3);
        reference.getChunk(-4, -3);
        data.tickPlacements(world, 1);
        expected.tickPlacements(reference, 1);
        assertEquals(7, save(data).getTagList("pendingMeteoritePlacements", 10).getCompoundTagAt(0)
            .getCompoundTag("progress").getInteger("depth"));
        assertEquals(save(expected), save(data));
        assertEquals(reference.changes, world.changes);
        assertEquals(reference.rand.nextLong(), world.rand.nextLong());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void reentrantTickAndUnloadFromAHintCannotAdvanceOrLoseThePiece() throws Exception {
        var world = HeightTestWorld.create(0, 127, 64, directory);
        var data = MeteoritesWorldData.get(world);
        data.addMeteorite(world, piece(0, 25));
        data.completeChunk(world, 0, 0, new MeteoriteRandom(99));
        world.getChunk(0, 0);
        var before = save(data);
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        var thread = MinecraftServer.class.getDeclaredField("serverThread");
        thread.setAccessible(true);
        thread.set(server, Thread.currentThread());
        var field = WorldServer.class.getDeclaredField("server");
        field.setAccessible(true);
        field.set(world, server);
        int[] callbacks = {0};
        MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
            assertEquals(MeteoriteWarmup.Phase.PLACEMENT, phase);
            callbacks[0]++;
            data.tickPlacements(level, 10000);
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(level));
        });
        data.tickPlacements(world, 10000);
        assertEquals(1, callbacks[0]);
        assertTrue(world.changes.isEmpty());
        assertEquals(before, save(data));
        MeteoriteWarmup.setHandler(null);
        MeteoritePlacementEvents.onLoad(new WorldEvent.Load(world));
        for (int i = 0; i < 100 && data.pendingPlacementCount() > 0; i++) data.tickPlacements(world, 4096);
        assertTrue(data.hasGenerated(0, 0));
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(piece(0, 25).pos()).getBlock());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void invalidPendingDataCannotBePublishedOrOverwritten() throws Exception {
        var world = HeightTestWorld.create(0, 127, 64, directory);
        var data = MeteoritesWorldData.get(world);
        data.addMeteorite(world, piece(0, 25));
        data.completeChunk(world, 0, 0, new MeteoriteRandom(7));
        world.getChunk(0, 0);
        data.tickPlacements(world, 1);
        var valid = save(data);
        for (int i = 0; i < 6; i++) {
            var bad = valid.copy();
            var rows = bad.getTagList("pendingMeteoritePlacements", 10);
            var row = rows.getCompoundTagAt(0);
            switch (i) {
                case 0 -> rows.appendTag(row.copy());
                case 1 -> row.setLong("random", 1L << 48);
                case 2 -> row.setLong("chunk", 123);
                case 3 -> row.getCompoundTag("progress").setInteger("x", -1);
                case 4 -> row.setBoolean("placed", true);
                case 5 -> bad.removeTag("meteorites");
            }
            var invalid = new MeteoritesWorldData();
            assertThrows(IllegalArgumentException.class, () -> invalid.readFromNBT(bad));
            assertThrows(IllegalStateException.class, invalid::pendingPlacementCount);
            assertThrows(IllegalStateException.class, () -> save(invalid));
            invalid.readFromNBT(valid);
            assertEquals(valid, save(invalid));
        }
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void delayedWritesDoNotDestroyInventoryOrDuplicateATileDuringDecay() throws Exception {
        var world = HeightTestWorld.create(0, 95, 55, directory);
        var data = MeteoritesWorldData.get(world);
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) world.getChunk(x, z);
        }
        var center = new BlockPos(8, 50, 8);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, true);
        data.addMeteorite(world, settings);
        data.completeChunk(world, 0, 0, new MeteoriteRandom(7));
        data.tickPlacements(world, 1);
        var positions = new BlockPos[]{center, center.down(), center.east(3), center.up(6)};
        var inventories = new TileEntityChest[positions.length];
        for (int i = 0; i < positions.length; i++) {
            var chest = new TileEntityChest();
            chest.setInventorySlotContents(0, new ItemStack(Items.DIAMOND, 12 + i));
            world.setBlockState(positions[i], Blocks.CHEST.getDefaultState(), 0);
            world.tiles.put(positions[i], chest);
            inventories[i] = chest;
        }
        world.changes.clear();
        data.readFromNBT(save(data));
        for (int t = 0; t < 1000 && data.pendingPlacementCount() > 0; t++) data.tickPlacements(world, 127);
        assertTrue(data.isCompleted(settings, 0, 0));
        for (int i = 0; i < positions.length; i++) {
            assertFalse(world.changes.containsKey(positions[i]));
            assertSame(inventories[i], world.getTileEntity(positions[i]));
            var stack = inventories[i].getStackInSlot(0);
            assertSame(Items.DIAMOND, stack.getItem());
            assertEquals(12 + i, stack.getCount());
        }
        for (var state : world.changes.values()) assertFalse(state.getBlock() == Blocks.CHEST);
        assertTrue(ServerCompassService.getClosestMeteorite(world, 0, 0, center, false).isEmpty());
        assertEquals(0, data.pendingPlacementCount());
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    @Test
    void longFlightsCannotForceSynchronousOverflowOrLoseDormantPieces() throws Exception {
        var world = HeightTestWorld.create(0, 127, 64, directory);
        var data = MeteoritesWorldData.get(world);
        for (int i = 0; i <= 2048; i++) {
            int x = i * 10;
            data.addMeteorite(world, piece(x, 25));
            data.completeChunk(world, x, 0, new MeteoriteRandom(7));
        }
        assertEquals(2049, data.pendingPlacementCount());
        assertEquals(0, data.placementDiagnostics().synchronousFallbacks());
        data.tickPlacements(world, 64);
        assertEquals(1, data.placementDiagnostics().dormantTicks());
        assertEquals(0, data.placementDiagnostics().lastSteps());
        assertTrue(data.hasPendingPlacement(0, 0));
        assertFalse(data.hasGenerated(0, 0));
        assertFalse(data.hasGenerated(20480, 0));
        assertTrue(world.changes.isEmpty());
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        var snapshot = save(data);
        data.readFromNBT(snapshot);
        assertEquals(2049, data.pendingPlacementCount());
        assertEquals(snapshot, save(data));
        MeteoritePlacementEvents.onChunkLoad(new ChunkEvent.Load(world.getChunk(20480, 0)));
        assertTrue(world.changes.isEmpty());
        data.tickPlacements(world, 1);
        assertEquals(1, data.placementDiagnostics().lastSteps());
        for (int i = 0; i < 100 && !data.hasGenerated(20480, 0); i++) data.tickPlacements(world, 4096);
        assertTrue(data.hasGenerated(20480, 0));
        assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.getBlockState(piece(20480, 25).pos()).getBlock());
        assertEquals(2048, data.pendingPlacementCount());
        assertTrue(data.hasPendingPlacement(0, 0));
        MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
    }

    private static PlacedMeteoriteSettings piece(int chunkX, int y) {
        return new PlacedMeteoriteSettings(new BlockPos((chunkX << 4) + 8, y, 8), 4, CraterType.NONE,
            FalloutMode.DEFAULT, false, false);
    }

    private static NBTTagCompound save(MeteoritesWorldData data) {
        return data.writeToNBT(new NBTTagCompound());
    }
}
