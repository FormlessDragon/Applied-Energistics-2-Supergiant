package ae2.worldgen.meteorite;

import ae2.core.definitions.AEBlocks;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.MeteoritePlacementCursor.Phase;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraftforge.event.world.WorldEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteNotificationTest {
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

    @ParameterizedTest
    @CsvSource({"CRATER, WEST", "CRATER, EAST", "CRATER, NORTH", "CRATER, SOUTH",
        "DECAY, WEST", "DECAY, EAST", "DECAY, NORTH", "DECAY, SOUTH"})
    void edgeWriteWaitsForNeighborAndResumesWithBothNotifications(Phase phase, EnumFacing side) throws Exception {
        var world = HeightTestWorld.create(0, 127, 51, directory);
        try {
            var pos = new BlockPos(-24, 50, -40).offset(side,
                side.getAxisDirection() == EnumFacing.AxisDirection.POSITIVE ? 7 : 8);
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            var adjacent = pos.offset(side);
            var neighbor = new ChunkPos(adjacent);
            world.getChunk(x, z);
            if (phase == Phase.DECAY) {
                // A replaceable cell under solid stone triggers decay's direct setBlockState(..., 3).
                world.setBlockState(pos, Blocks.AIR.getDefaultState(), 0);
                world.changes.clear();
            }
            var reads = new ArrayList<BlockPos>();
            world.enableBlockNotifications(p -> reads.add(p.toImmutable()));

            var settings = new PlacedMeteoriteSettings(pos, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
            var data = MeteoritesWorldData.get(world);
            var saved = startAt(world, data, settings, phase);

            data.tickPlacements(world, 1);
            assertFalse(reads.contains(adjacent));
            assertFalse(world.getChunkProvider().loadedChunks.containsKey(ChunkPos.asLong(neighbor.x, neighbor.z)));
            assertEquals(saved, data.writeToNBT(new NBTTagCompound()));
            assertTrue(world.changes.isEmpty());

            var returning = world.getChunk(neighbor.x, neighbor.z);
            returning.unloadQueued = true;
            data.tickPlacements(world, 1);
            assertTrue(returning.unloadQueued);
            assertFalse(reads.contains(adjacent));
            assertEquals(saved, data.writeToNBT(new NBTTagCompound()));
            assertFalse(data.hasGenerated(x, z));
            assertFalse(data.isCompleted(settings, x, z));

            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            data.readFromNBT(saved);
            MeteoritePlacementEvents.onLoad(new WorldEvent.Load(world));
            returning.unloadQueued = false;
            data.tickPlacements(world, 1);
            assertEquals(1, data.placementDiagnostics().lastSteps());
            assertEquals(phase == Phase.CRATER ? Blocks.AIR : Blocks.STONE, world.changes.get(pos).getBlock());
            // World.neighborChanged and World.observedNeighborChanged must both reach the adjacent block.
            assertEquals(2, Collections.frequency(reads, adjacent));
        } finally {
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            ServerCompassService.clearCache();
        }
    }

    @ParameterizedTest
    @CsvSource({"1, 8, WEST", "0, 0, NORTH"})
    void stillWaterNotifiesObserversTwoBlocksAwayOrAcrossACorner(int localX, int localZ, EnumFacing direction)
        throws Exception {
        var world = HeightTestWorld.create(0, 127, 51, directory);
        try {
            var pos = new BlockPos(-32 + localX, 50, -48 + localZ);
            var water = pos.west();
            var observer = water.offset(direction);
            world.getChunk(pos);
            world.getChunk(pos.north());
            world.setBlockState(water, Blocks.WATER.getDefaultState(), 0);
            world.changes.clear();
            var reads = new ArrayList<BlockPos>();
            world.enableBlockNotifications(p -> reads.add(p.toImmutable()));
            var settings = new PlacedMeteoriteSettings(pos, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
            var data = MeteoritesWorldData.get(world);
            var saved = startAt(world, data, settings, Phase.CRATER);
            data.tickPlacements(world, 1);
            assertFalse(reads.contains(observer));
            assertTrue(world.changes.isEmpty());
            assertEquals(saved, data.writeToNBT(new NBTTagCompound()));

            world.getChunk(observer);
            data.tickPlacements(world, 1);
            assertEquals(Blocks.AIR, world.changes.get(pos).getBlock());
            assertEquals(Blocks.FLOWING_WATER, world.changes.get(water).getBlock());
            assertEquals(1, Collections.frequency(reads, observer));
        } finally {
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            ServerCompassService.clearCache();
        }
    }

    @Test
    void chestChecksItsOwnColumnAndOnlyRetriesTheCompassAfterAnUnload() throws Exception {
        var world = HeightTestWorld.create(0, 127, 51, directory);
        try {
            var pos = new BlockPos(-32, 50, -40);
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            world.getChunk(x, z);
            var data = MeteoritesWorldData.get(world);
            var settings = new PlacedMeteoriteSettings(pos, 4, CraterType.NONE, FalloutMode.DEFAULT, false, false);
            data.addMeteorite(world, settings);
            data.completeChunk(world, x, z, new MeteoriteRandom(89));
            var saved = data.writeToNBT(new NBTTagCompound());
            // The saved stone traversal ended inside the chunk, but the actual cube borders the west chunk.
            var cursor = new MeteoritePlacementCursor();
            cursor.begin(Phase.CHEST, pos.getX() + 7, 57, pos.getZ(), 57);
            saved.getTagList("pendingMeteoritePlacements", 10).getCompoundTagAt(0).setTag("progress", cursor.write());
            data.readFromNBT(saved);
            var reads = new ArrayList<BlockPos>();
            world.enableBlockNotifications(p -> {
                reads.add(p.toImmutable());
                if (p.equals(pos.south()) && Collections.frequency(reads, p) == 2) {
                    MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
                }
            });
            data.tickPlacements(world, 1);
            assertEquals(saved, data.writeToNBT(new NBTTagCompound()));
            assertTrue(reads.isEmpty());
            world.getChunk(pos.west());
            data.tickPlacements(world, 1);
            var placed = data.writeToNBT(new NBTTagCompound());
            assertTrue(placed.getTagList("pendingMeteoritePlacements", 10).getCompoundTagAt(0).getBoolean("placed"));
            assertEquals(AEBlocks.MYSTERIOUS_CUBE.block(), world.changes.get(pos).getBlock());
            assertFalse(data.isCompleted(settings, x, z));
            world.getChunkProvider().loadedChunks.remove(ChunkPos.asLong(x - 1, z));
            world.changes.clear();
            reads.clear();
            data.readFromNBT(placed);
            MeteoritePlacementEvents.onLoad(new WorldEvent.Load(world));
            data.tickPlacements(world, 1);
            assertEquals(0, data.pendingPlacementCount());
            assertTrue(data.isCompleted(settings, x, z));
            assertTrue(data.hasGenerated(x, z));
            assertTrue(world.changes.isEmpty());
            assertTrue(reads.isEmpty());
        } finally {
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            ServerCompassService.clearCache();
        }
    }

    @Test
    void removingALogDoesNotCancelAnUnloadBeyondTheImmediateNotificationArea() throws Exception {
        var world = HeightTestWorld.create(0, 127, 51, directory);
        try {
            var pos = new BlockPos(-30, 50, -40);
            world.setBlockState(pos, Blocks.LOG.getDefaultState(), 0);
            world.changes.clear();
            var west = world.getChunk(pos.west(4));
            west.unloadQueued = true;
            var reads = new ArrayList<BlockPos>();
            world.enableBlockNotifications(p -> reads.add(p.toImmutable()));
            var settings = new PlacedMeteoriteSettings(pos, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
            var data = MeteoritesWorldData.get(world);
            var saved = startAt(world, data, settings, Phase.CRATER);
            data.tickPlacements(world, 1);
            assertTrue(west.unloadQueued);
            assertTrue(world.changes.isEmpty());
            assertEquals(saved, data.writeToNBT(new NBTTagCompound()));

            west.unloadQueued = false;
            data.tickPlacements(world, 1);
            assertTrue(reads.contains(pos.west(4)));
            assertEquals(Blocks.AIR, world.changes.get(pos).getBlock());
        } finally {
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            ServerCompassService.clearCache();
        }
    }

    @Test
    void unloadQueuedByFirstCellsObserverStopsTheNextWriteInTheSameSlice() throws Exception {
        var world = HeightTestWorld.create(0, 127, 51, directory);
        try {
            var first = new BlockPos(-32, 50, -40);
            var second = first.south();
            world.getChunk(first);
            var west = world.getChunk(first.west());
            var reads = new ArrayList<BlockPos>();
            world.enableBlockNotifications(p -> {
                reads.add(p.toImmutable());
                // The south observer runs last, after the first update has finished reading the west chunk.
                if (p.equals(second) && Collections.frequency(reads, second) == 2) west.unloadQueued = true;
            });
            var settings = new PlacedMeteoriteSettings(first, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
            var data = MeteoritesWorldData.get(world);
            startAt(world, data, settings, Phase.CRATER);
            data.tickPlacements(world, 2);
            assertTrue(west.unloadQueued);
            assertEquals(1, data.placementDiagnostics().lastSteps());
            assertTrue(world.changes.containsKey(first));
            assertFalse(world.changes.containsKey(second));
            assertFalse(reads.contains(second.west()));

            var checkpoint = data.writeToNBT(new NBTTagCompound());
            data.readFromNBT(checkpoint);
            west.unloadQueued = false;
            data.tickPlacements(world, 1);
            assertEquals(Blocks.AIR, world.changes.get(second).getBlock());
            assertEquals(2, Collections.frequency(reads, first.west()));
            assertEquals(2, Collections.frequency(reads, second.west()));
        } finally {
            MeteoritePlacementEvents.onUnload(new WorldEvent.Unload(world));
            ServerCompassService.clearCache();
        }
    }

    private static NBTTagCompound startAt(HeightTestWorld world, MeteoritesWorldData data,
                                          PlacedMeteoriteSettings settings, Phase phase) {
        var pos = settings.pos();
        data.addMeteorite(world, settings);
        data.completeChunk(world, pos.getX() >> 4, pos.getZ() >> 4, new MeteoriteRandom(89));
        var saved = data.writeToNBT(new NBTTagCompound());
        var cursor = new MeteoritePlacementCursor();
        cursor.begin(phase, pos.getX(), pos.getY(), pos.getZ(), pos.getY() + (phase == Phase.CRATER ? 30 : 29));
        saved.getTagList("pendingMeteoritePlacements", 10).getCompoundTagAt(0).setTag("progress", cursor.write());
        data.readFromNBT(saved);
        return saved;
    }
}
