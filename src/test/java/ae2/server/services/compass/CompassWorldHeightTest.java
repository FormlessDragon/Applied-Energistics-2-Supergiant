package ae2.server.services.compass;

import ae2.core.definitions.AEBlocks;
import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.CraterType;
import ae2.worldgen.meteorite.MeteoritesWorldData;
import ae2.worldgen.meteorite.PlacedMeteoriteSettings;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompassWorldHeightTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        ServerCompassService.clearCache();
        environment.close();
    }

    @Test
    void committedColumnRepairsBothIndexesWithoutLoadingChunks() throws Exception {
        var world = HeightTestWorld.create(-64, 319, -65, directory);
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        var owner = MinecraftServer.class.getDeclaredField("serverThread");
        owner.setAccessible(true);
        owner.set(server, Thread.currentThread());
        var worldServer = WorldServer.class.getDeclaredField("server");
        worldServer.setAccessible(true);
        worldServer.set(world, server);

        var data = new MeteoritesWorldData();
        world.getPerWorldStorage().setData(MeteoritesWorldData.ID, data);
        var region = CompassRegion.get(world, new ChunkPos(-2, 0));
        var staleExact = new BlockPos(-17, 500, 1);
        var staleSection = -900 >> 4;
        data.syncCompassTargetsInSection(-2, 0, staleExact.getY() >> 4, ObjectList.of(staleExact));
        region.setHasCompassTarget(-2, 0, staleSection, true);

        var generated = new BlockPos(-18, 37, 1);
        var low = new BlockPos(-17, 5, 1);
        var high = new BlockPos(-17, 4101, 1);
        var neighbor = new BlockPos(-1, 5, 1);
        data.addMeteorite(world, new PlacedMeteoriteSettings(generated, 4, CraterType.NONE, FalloutMode.DEFAULT,
            false, false));
        assertTrue(ServerCompassService.replaceColumnTargets(world, -1, 0, ObjectList.of(neighbor)));

        assertThrows(IllegalArgumentException.class, () ->
            ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of(low, neighbor)));
        assertThrows(IllegalArgumentException.class, () ->
            ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of(low, low)));
        assertFalse(region.isChunkChecked(-2, 0));
        assertTrue(region.hasCompassTarget(-2, 0, staleSection));
        assertEquals(ObjectList.of(staleExact, neighbor), data.getMeteoriteTargetsInCompassRegion(-1, 0, _ -> false));

        assertTrue(ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of(generated, low, high)));
        assertTrue(region.isChunkChecked(-2, 0));
        assertFalse(region.hasCompassTarget(-2, 0, staleSection));
        assertTrue(region.hasCompassTarget(-2, 0, generated.getY() >> 4));
        assertTrue(region.hasCompassTarget(-2, 0, high.getY() >> 4));
        var extras = ObjectList.of(neighbor, low, high);
        assertEquals(extras, data.getMeteoriteTargetsInCompassRegion(-1, 0, _ -> false));
        assertFalse(ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of(high, low, generated)));

        data.readFromNBT(data.writeToNBT(new NBTTagCompound()));
        assertEquals(extras, data.getMeteoriteTargetsInCompassRegion(-1, 0, _ -> false));
        assertTrue(ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of()));
        assertFalse(data.hasCompassTargetsInChunk(-2, 0));
        assertTrue(region.getTargetSections(-2, 0).isEmpty());
        assertEquals(ObjectList.of(neighbor),
            data.getMeteoriteTargetsInCompassRegion(-1, 0, pos -> region.hasCompassTarget(-2, 0, pos.getY() >> 4)));
        assertFalse(ServerCompassService.replaceColumnTargets(world, -2, 0, ObjectList.of()));
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        assertEquals(0, world.worldDirectoryLookups);
    }

    @Test
    void paletteMissClearsBothIndexesAndCachedResultsOnce() throws Exception {
        var world = HeightTestWorld.create(-64, 319, -65, directory);
        var target = new BlockPos(-17, -33, 1);
        world.setBlockState(target, AEBlocks.MYSTERIOUS_CUBE.block().getDefaultState(), 3);
        var chunk = world.getChunk(-2, 0);
        var region = CompassRegion.get(world, chunk.getPos());
        var data = MeteoritesWorldData.get(world);
        ServerCompassService.updateArea(world, chunk);
        assertTrue(region.hasCompassTarget(-2, 0, -3));
        assertTrue(data.hasCompassTargetsInChunk(-2, 0));
        assertEquals(target, ServerCompassService.getClosestMeteorite(world, -1, 0, target, false).orElseThrow());

        var replacement = new ExtendedBlockStorage(-48, false);
        replacement.set(1, 2, 3, Blocks.STONE.getDefaultState());
        chunk.getBlockStorageArray()[1] = replacement;
        region.setDirty(false);
        data.setDirty(false);
        ServerCompassService.updateArea(world, chunk);
        assertFalse(region.hasCompassTarget(-2, 0, -3));
        assertFalse(data.hasCompassTargetsInChunk(-2, 0));
        assertTrue(ServerCompassService.getClosestMeteorite(world, -1, 0, target, false).isEmpty());
        assertTrue(region.isDirty());
        assertTrue(data.isDirty());

        region.setDirty(false);
        data.setDirty(false);
        ServerCompassService.updateArea(world, chunk);
        assertFalse(region.isDirty());
        assertFalse(data.isDirty());
        ServerCompassService.clearCache(world);
    }

    @ParameterizedTest
    @CsvSource({"0,255", "-64,319"})
    void indexingPersistenceAndRemovalUseActualSectionBases(int minY, int maxY) throws Exception {
        for (int y : new int[]{minY, minY + 15, 127, 255, maxY - 15, maxY}) {
            var world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
            var target = new BlockPos(7, y, 9);
            world.setBlockState(target, AEBlocks.MYSTERIOUS_CUBE.block().getDefaultState(), 3);
            ServerCompassService.updateArea(world, world.getChunk(0, 0));
            var region = CompassRegion.get(world, new ChunkPos(0, 0));
            assertTrue(region.hasCompassTarget(0, 0, y >> 4));
            var saved = region.writeToNBT(new NBTTagCompound());
            region.readFromNBT(saved);
            assertTrue(region.hasCompassTarget(0, 0, y >> 4));
            assertEquals(target, ServerCompassService.getClosestMeteorite(world, 0, 0, target, false).orElseThrow());

            world.setBlockState(target, Blocks.AIR.getDefaultState(), 3);
            ServerCompassService.notifyBlockChange(world, target);
            assertFalse(region.hasCompassTarget(0, 0, y >> 4));
            assertTrue(ServerCompassService.getClosestMeteorite(world, 0, 0, target, false).isEmpty());
            ServerCompassService.clearCache(world);
        }
    }
}
