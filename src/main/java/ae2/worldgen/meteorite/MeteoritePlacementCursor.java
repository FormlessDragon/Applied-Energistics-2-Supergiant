package ae2.worldgen.meteorite;

import ae2.core.AEConfig;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import net.minecraftforge.common.util.Constants.NBT;
import org.jetbrains.annotations.Nullable;

import java.util.function.BooleanSupplier;

/** The next operation in a piece. Coordinates are absolute, including the original top of a partially cut crater. */
final class MeteoritePlacementCursor {
    enum Phase { CRATER, STONE, CHEST, DECAY, LAKE_LEVEL, LAKE, DONE }

    @FunctionalInterface
    interface ColumnReady {
        boolean test(int x, int z);
    }

    final boolean flawlessOnly;
    final boolean presses;
    Phase phase;
    int x, y, z, maxY;
    int fallen;
    int depth;
    int remaining;
    boolean running;
    @Nullable BooleanSupplier canContinue;
    @Nullable ColumnReady columnReady;

    MeteoritePlacementCursor() {
        this(AEConfig.instance().isSpawnFlawlessOnlyEnabled(), AEConfig.instance().isSpawnPressesInMeteoritesEnabled());
    }

    private MeteoritePlacementCursor(boolean flawlessOnly, boolean presses) {
        this.flawlessOnly = flawlessOnly;
        this.presses = presses;
    }

    void begin(Phase phase, int x, int y, int z, int maxY) {
        this.phase = phase;
        this.x = x;
        this.y = y;
        this.z = z;
        this.maxY = maxY;
        this.fallen = 0;
        this.depth = 0;
    }

    boolean take() {
        return take(0, 0, false);
    }

    // Check before consuming the operation or drawing any random values. CHEST uses its actual position,
    // but the saved traversal coordinates must remain those of the preceding stone pass.
    boolean take(int x, int z, boolean mayWrite) {
        if (remaining <= 0 || (canContinue != null && !canContinue.getAsBoolean())) return false;
        if (mayWrite && columnReady != null && !columnReady.test(x, z)) return false;
        remaining--;
        return true;
    }

    boolean take(int x, int y, int z, boolean mayWrite) {
        if (take(x, z, mayWrite)) return true;
        this.x = x;
        this.y = y;
        this.z = z;
        return false;
    }

    NBTTagCompound write() {
        if (phase == Phase.DONE) throw new IllegalStateException("Cannot checkpoint a completed piece");
        var tag = new NBTTagCompound();
        tag.setString("phase", phase.name());
        tag.setInteger("x", x);
        tag.setInteger("y", y);
        tag.setInteger("z", z);
        tag.setInteger("maxY", maxY);
        tag.setInteger("fallen", fallen);
        tag.setInteger("depth", depth);
        tag.setBoolean("flawlessOnly", flawlessOnly);
        tag.setBoolean("presses", presses);
        return tag;
    }

    static MeteoritePlacementCursor read(PlacedMeteoriteSettings settings, StructureBoundingBox bounds,
                                         NBTTagCompound tag) {
        if (!tag.hasKey("phase", NBT.TAG_STRING) || !tag.hasKey("x", NBT.TAG_INT) || !tag.hasKey("y", NBT.TAG_INT)
            || !tag.hasKey("z", NBT.TAG_INT) || !tag.hasKey("maxY", NBT.TAG_INT) || !tag.hasKey("fallen", NBT.TAG_INT)
            || !tag.hasKey("depth", NBT.TAG_INT) || !tag.hasKey("flawlessOnly", NBT.TAG_BYTE)
            || !tag.hasKey("presses", NBT.TAG_BYTE)) {
            throw new IllegalArgumentException("Incomplete meteorite placement cursor");
        }
        var cursor = new MeteoritePlacementCursor(tag.getBoolean("flawlessOnly"), tag.getBoolean("presses"));
        cursor.begin(Phase.valueOf(tag.getString("phase")), tag.getInteger("x"), tag.getInteger("y"),
            tag.getInteger("z"), tag.getInteger("maxY"));
        cursor.fallen = tag.getInteger("fallen");
        cursor.depth = tag.getInteger("depth");
        if (!cursor.isValid(settings, bounds)) {
            throw new IllegalArgumentException("Meteorite placement cursor outside its piece");
        }
        return cursor;
    }

    private boolean isValid(PlacedMeteoriteSettings settings, StructureBoundingBox bounds) {
        if (x < bounds.minX || x > bounds.maxX || z < bounds.minZ || z > bounds.maxZ
            || y > maxY || maxY == Integer.MAX_VALUE || depth < 0 || depth >= 20 || fallen < 0
            || (depth != 0 && phase != Phase.LAKE) || (fallen != 0 && phase != Phase.DECAY)) return false;
        var center = settings.pos();
        int cy = center.getY();
        // CHEST still carries the bounds of the preceding traversal.
        return switch (phase) {
            case CRATER -> settings.shouldPlaceCrater() && y >= cy - 5 && maxY >= cy + 30;
            case STONE, CHEST -> y >= cy - 8 && maxY == cy + 7 && withinRadius(settings, bounds, 8);
            case DECAY -> settings.shouldPlaceCrater() && y >= cy - 9 && maxY == cy + 29
                && withinRadius(settings, bounds, 30) && fallen <= 39L * bounds.getXSize() * bounds.getZSize();
            case LAKE_LEVEL -> settings.craterLake() && y == cy - 5 && maxY == y;
            case LAKE -> settings.craterLake() && y >= cy - 5;
            case DONE -> false;
        };
    }

    private boolean withinRadius(PlacedMeteoriteSettings settings, StructureBoundingBox bounds, int radius) {
        var center = settings.pos();
        return x >= Math.clamp(center.getX() - radius, bounds.minX, bounds.maxX)
            && x <= Math.clamp(center.getX() + radius, bounds.minX, bounds.maxX)
            && z >= Math.clamp(center.getZ() - radius, bounds.minZ, bounds.maxZ)
            && z <= Math.clamp(center.getZ() + radius, bounds.minZ, bounds.maxZ);
    }
}
