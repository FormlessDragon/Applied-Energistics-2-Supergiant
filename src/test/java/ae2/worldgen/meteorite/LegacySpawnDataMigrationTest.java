package ae2.worldgen.meteorite;

import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.common.util.Constants.NBT;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacySpawnDataMigrationTest {
    private static final long INTERVAL = TimeUnit.SECONDS.toNanos(30);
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
    void repeatedLookupsSkipTheFilesystemUntilRefreshAndImportNewTargets() throws Exception {
        var world = HeightTestWorld.create(0, 255, 64, directory);
        var data = MeteoritesWorldData.get(world);
        long start = System.nanoTime();
        assertTrue(data.isDirty());
        assertEquals("v1:0", save(data).getString("legacySpawnDataSignature"));
        assertTrue(ServerCompassService.getClosestMeteorite(world, 0, 0, BlockPos.ORIGIN, false).isEmpty());
        data.setDirty(false);

        var path = writeLegacyFile("0_-2_1.dat", 3);
        for (int i = 0; i < 10_000; i++) {
            assertSame(data, MeteoritesWorldData.get(world));
        }
        assertEquals(1, world.worldDirectoryLookups);
        assertFalse(data.hasGenerated(3, 0));
        assertFalse(data.isDirty());

        data.checkLegacySpawnData(world, start + INTERVAL);
        assertEquals(2, world.worldDirectoryLookups);
        assertTrue(data.hasGenerated(3, 0));
        assertTrue(data.isDirty());
        assertEquals(target(3), ServerCompassService.getClosestMeteorite(world, 0, 0, BlockPos.ORIGIN, false)
            .orElseThrow());
        data.setDirty(false);
        data.checkLegacySpawnData(world, start + 2 * INTERVAL - 1);
        assertEquals(2, world.worldDirectoryLookups);
        data.checkLegacySpawnData(world, start + 2 * INTERVAL);
        assertEquals(3, world.worldDirectoryLookups);
        assertFalse(data.isDirty());

        long modified = Files.getLastModifiedTime(path).toMillis();
        writeLegacyFile("0_-2_1.dat", 4);
        Files.setLastModifiedTime(path, FileTime.fromMillis(modified + 10_000));
        data.checkLegacySpawnData(world, start + 3 * INTERVAL);
        assertTrue(data.hasGenerated(4, 0));
        Files.delete(path);
        data.setDirty(false);
        data.checkLegacySpawnData(world, start + 4 * INTERVAL);
        assertTrue(data.isDirty());
        assertEquals("v1:0", save(data).getString("legacySpawnDataSignature"));
        assertTrue(data.hasGenerated(3, 0));
        assertTrue(data.hasCompassTargetsInChunk(4, 0));
    }

    @Test
    void reloadingAndReopeningDoNotShareTheRefreshWindowOrMixDimensions() throws Exception {
        var world = HeightTestWorld.create(0, 255, 64, directory);
        var data = MeteoritesWorldData.get(world);
        var saved = save(data);
        writeLegacyFile("0_1_0.dat", 1);
        writeLegacyFile("-1_1_0.dat", -2);
        data.readFromNBT(saved);
        assertTrue(MeteoritesWorldData.get(world).hasGenerated(1, 0));
        assertFalse(data.hasGenerated(-2, 0));
        assertEquals(2, world.worldDirectoryLookups);

        var reopened = HeightTestWorld.create(0, 255, 64, directory);
        var restored = new MeteoritesWorldData();
        restored.readFromNBT(save(data));
        reopened.getPerWorldStorage().setData(MeteoritesWorldData.ID, restored);
        writeLegacyFile("0_2_0.dat", 2);
        assertTrue(MeteoritesWorldData.get(reopened).hasGenerated(2, 0));
        assertFalse(data.hasGenerated(2, 0));

        var nether = HeightTestWorld.create(0, 255, 64, directory);
        nether.provider.setDimension(-1);
        var other = MeteoritesWorldData.get(nether);
        assertTrue(other.hasGenerated(-2, 0));
        assertFalse(other.hasGenerated(1, 0));
        assertTrue(save(other).getString("legacySpawnDataSignature").startsWith("v1:-1|-1_1_0.dat:"));
    }

    @Test
    void checkedSaveWithoutSignatureAdoptsTheBaselineWithoutReplayingOldTargets() throws Exception {
        var world = HeightTestWorld.create(0, 255, 64, directory);
        var data = new MeteoritesWorldData();
        var old = new NBTTagCompound();
        old.setBoolean("legacySpawnDataChecked", true);
        data.readFromNBT(old);
        writeLegacyFile("0_0_0.dat", 5);
        data.checkLegacySpawnData(world, 0);
        assertTrue(data.isDirty());
        assertFalse(data.hasGenerated(5, 0));
        assertFalse(data.hasCompassTargetsInChunk(5, 0));
        assertTrue(save(data).getString("legacySpawnDataSignature").startsWith("v1:0|0_0_0.dat:"));
        data.setDirty(false);
        data.checkLegacySpawnData(world, INTERVAL);
        assertFalse(data.isDirty());
        writeLegacyFile("0_1_0.dat", 6);
        data.checkLegacySpawnData(world, 2 * INTERVAL);
        assertTrue(data.hasGenerated(6, 0));
    }

    @Test
    void partialImportKeepsFailuresAcrossReloadAndRetriesRepairedFiles() throws Exception {
        var world = HeightTestWorld.create(0, 255, 64, directory);
        var data = new MeteoritesWorldData();
        data.checkLegacySpawnData(world, 0);
        var good = writeLegacyFile("0_0_0.dat", 7);
        Files.writeString(good.resolveSibling("0_1_0.dat"), "broken");
        var removed = Files.writeString(good.resolveSibling("0_2_0.dat"), "broken");
        data.checkLegacySpawnData(world, INTERVAL);
        var partial = save(data);
        assertTrue(data.hasGenerated(7, 0));
        assertFalse(partial.getBoolean("legacySpawnDataChecked"));
        assertEquals("v1:0", partial.getString("legacySpawnDataSignature"));
        assertEquals(2, partial.getTagList("legacySpawnDataFailedFiles", NBT.TAG_COMPOUND).tagCount());
        var restored = new MeteoritesWorldData();
        restored.readFromNBT(partial);
        restored.checkLegacySpawnData(world, 0);
        assertFalse(restored.isDirty());
        assertFalse(save(restored).getBoolean("legacySpawnDataChecked"));

        writeLegacyFile("0_1_0.dat", 8);
        Files.delete(removed);
        restored.checkLegacySpawnData(world, INTERVAL - 1);
        assertFalse(restored.hasGenerated(8, 0));
        restored.checkLegacySpawnData(world, INTERVAL);
        assertTrue(restored.hasGenerated(8, 0));
        assertTrue(restored.isDirty());
        var complete = save(restored);
        assertTrue(complete.getBoolean("legacySpawnDataChecked"));
        assertEquals(0, complete.getTagList("legacySpawnDataFailedFiles", NBT.TAG_COMPOUND).tagCount());
    }

    @Test
    void failedListingDoesNotCommitAnEmptySignatureOrForgetFailures() throws Exception {
        var world = HeightTestWorld.create(0, 255, 64, directory);
        var data = new MeteoritesWorldData();
        var path = Files.createDirectories(directory.resolve("AE2")).resolve("spawndata");
        Files.writeString(path, "not a directory");
        data.recordFailedLegacySpawnDataFile(path.resolve("0_0_0.dat").toFile());
        var before = save(data);
        data.checkLegacySpawnData(world, 0);
        assertEquals(before, save(data));
        assertFalse(data.isDirty());
        Files.delete(path);
        writeLegacyFile("0_0_0.dat", 9);
        data.checkLegacySpawnData(world, INTERVAL);
        assertTrue(data.hasGenerated(9, 0));
        assertTrue(save(data).getBoolean("legacySpawnDataChecked"));
    }

    @Test
    void oneListingProvidesSortedSignatureAndOriginalImportOrder() throws Exception {
        var first = writeLegacyFile("0_2_0.dat", 2).toFile();
        var second = writeLegacyFile("0_1_0.dat", 1).toFile();
        var dir = new File(first.getParent()) {
            int listings;

            @Override
            public File[] listFiles() {
                listings++;
                return new File[]{first, second};
            }
        };
        var scan = LegacySpawnDataMigration.scan(dir, 0);
        assertNotNull(scan);
        assertEquals("v1:0|0_1_0.dat:" + second.length() + ":" + second.lastModified()
            + "|0_2_0.dat:" + first.length() + ":" + first.lastModified(), scan.signature());
        var data = new MeteoritesWorldData();
        assertTrue(LegacySpawnDataMigration.migrate(scan, data).complete());
        assertEquals(1, dir.listings);
        assertEquals(List.of(target(2), target(1)), data.getMeteoriteTargetsInCompassRegion(0, 0, _ -> true));
    }

    private Path writeLegacyFile(String name, int chunkX) throws IOException {
        var path = Files.createDirectories(directory.resolve("AE2/spawndata")).resolve(name);
        var tag = new NBTTagCompound();
        tag.setBoolean(chunkX + ",0", true);
        var pos = target(chunkX);
        var meteorite = new NBTTagCompound();
        meteorite.setInteger("x", pos.getX());
        meteorite.setInteger("y", pos.getY());
        meteorite.setInteger("z", pos.getZ());
        tag.setTag("0", meteorite);
        try (var output = Files.newOutputStream(path)) {
            CompressedStreamTools.writeCompressed(tag, output);
        }
        return path;
    }

    private static BlockPos target(int chunkX) {
        return new BlockPos((chunkX << 4) + 1, 42, 1);
    }

    private static NBTTagCompound save(MeteoritesWorldData data) {
        return data.writeToNBT(new NBTTagCompound());
    }
}
