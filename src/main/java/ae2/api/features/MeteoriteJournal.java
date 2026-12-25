package ae2.api.features;

import ae2.api.features.MeteoriteTerrain.Decision;
import ae2.api.features.MeteoriteTerrain.Delivery;
import ae2.api.features.MeteoriteTerrain.Effect;
import ae2.api.features.MeteoriteTerrain.Kind;
import ae2.api.features.MeteoriteTerrain.Scope;
import ae2.api.features.MeteoriteTerrain.Site;
import ae2.core.definitions.AEBlocks;
import ae2.worldgen.MeteoriteWorldGen;
import ae2.worldgen.meteorite.CraterType;
import ae2.worldgen.meteorite.MeteoritePlanning.Delta;
import ae2.worldgen.meteorite.PlacedMeteoriteSettings;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.AbstractObjectList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.block.BlockLiquid;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.zip.CRC32C;

/** Detached, versioned data owned by the host's transaction, never a second save queue. */
final class MeteoriteJournal {
    private static final int CUBE = 1, TICK = 2, GRAVEL = 3, SAND = 4, FIRST_BUD = 5, FIRST_LIQUID = 8;
    private static final IBlockState[] STATES = new IBlockState[FIRST_LIQUID + 64];
    private static final Reference2IntOpenHashMap<IBlockState> CODES =
        new Reference2IntOpenHashMap<>(STATES.length - 1);

    static {
        STATES[CUBE] = AEBlocks.MYSTERIOUS_CUBE.block().getDefaultState();
        STATES[TICK] = Blocks.WATER.getDefaultState();
        STATES[GRAVEL] = Blocks.GRAVEL.getDefaultState();
        STATES[SAND] = Blocks.SAND.getDefaultState();
        STATES[FIRST_BUD] = AEBlocks.SMALL_QUARTZ_BUD.block().getDefaultState();
        STATES[FIRST_BUD + 1] = AEBlocks.MEDIUM_QUARTZ_BUD.block().getDefaultState();
        STATES[FIRST_BUD + 2] = AEBlocks.LARGE_QUARTZ_BUD.block().getDefaultState();
        BlockLiquid[] liquids = {Blocks.WATER, Blocks.LAVA, Blocks.FLOWING_WATER, Blocks.FLOWING_LAVA};
        for (int i = 0; i < liquids.length; i++) {
            for (int level = 0; level < 16; level++) {
                STATES[FIRST_LIQUID + i * 16 + level] = liquids[i].getDefaultState().withProperty(BlockLiquid.LEVEL, level);
            }
        }
        // TICK and still water deliberately share the same state but have separate operation IDs.
        for (int i = 1; i < STATES.length; i++) CODES.put(STATES[i], i);
    }

    private MeteoriteJournal() {
    }

    static void initialize() {
        // Force class initialization on the owner. Never enumerate a runtime registry on a worker.
    }

    private static Kind kind(int code) {
        if (code == CUBE) return Kind.CUBE;
        if (code == TICK) return Kind.WATER_TICK;
        if (code < FIRST_BUD) return Kind.FALLING;
        return code < FIRST_LIQUID ? Kind.SUPPORT : Kind.FLUID;
    }

    /** One packed int per effect. Y is relative to the signed layout, never a legacy packed BlockPos. */
    static final class Effects extends AbstractObjectList<Effect> implements RandomAccess {
        final int chunkX, chunkZ, minY;
        private final int[] entries;
        private final int ticks;

        Effects(int chunkX, int chunkZ, int minY, int[] entries) {
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
            this.minY = minY;
            this.entries = entries;
            int i = entries.length;
            while (i > 0 && entries[i - 1] >>> 24 == TICK) i--;
            ticks = i;
        }

        /** The main run uses Y/Z/X, the explicit tick suffix uses X/Z. Both are unique within a run. */
        int find(int key, boolean tick) {
            int lo = tick ? ticks : 0, hi = tick ? entries.length : ticks;
            int target = order(key, tick);
            while (lo < hi) {
                int mid = (lo + hi) >>> 1, code = entries[mid] & 0xFFFFFF;
                int current = order(code, tick);
                if (current < target) lo = mid + 1;
                else if (current > target) hi = mid;
                else return code == key ? mid : -1;
            }
            return -1;
        }

        private static int order(int key, boolean tick) {
            return tick ? ((key & 15) << 4) | ((key >>> 4) & 15) : key;
        }

        @Override
        public int size() {
            return entries.length;
        }

        @Override
        public Effect get(int index) {
            int e = entries[Objects.checkIndex(index, entries.length)];
            int code = e >>> 24;
            return new Effect(index, kind(code), (chunkX << 4) | (e & 15), minY + ((e >>> 8) & 65535),
                (chunkZ << 4) | ((e >>> 4) & 15), STATES[code]);
        }
    }

    static Effects effects(Site site, Delta delta) {
        var entries = new IntArrayList();
        int min = site.scope.minY();
        for (int i = 0; i < delta.size(); i++) {
            if (delta.enclosedWater(i)) continue;
            int code = CODES.getInt(delta.after(i));
            if (code != 0) {
                entries.add((code << 24) | ((delta.y(i) - min) << 8) | ((delta.z(i) & 15) << 4) | (delta.x(i) & 15));
            }
        }
        // Explicit water ticks follow the original X/Z order. A carve followed by a refill can
        // restore the pre-feature state, leaving an effect even when the final delta is empty.
        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int column = (z << 4) | x;
                if (delta.waterTick(column)) {
                    entries.add((TICK << 24) | ((site.scope.seaLevel() - 1 - min) << 8) | column);
                }
            }
        }
        return new Effects(delta.chunkX(), delta.chunkZ(), min, entries.toIntArray());
    }

    private static NBTTagCompound header(Site site) {
        var scope = site.scope;
        var tag = new NBTTagCompound();
        tag.setInteger("format", MeteoriteTerrain.FORMAT);
        tag.setString("world", scope.worldKey());
        tag.setInteger("dimension", scope.dimension());
        tag.setLong("rules", scope.rulesVersion());
        tag.setLong("seed", scope.seed());
        tag.setInteger("minY", scope.minY());
        tag.setInteger("maxY", scope.maxYExclusive());
        tag.setInteger("seaLevel", scope.seaLevel());
        tag.setBoolean("presses", scope.presses());
        tag.setBoolean("flawless", scope.flawlessOnly());
        tag.setLong("survey", site.revision);
        tag.setInteger("x", site.centerX());
        tag.setInteger("y", site.centerY());
        tag.setInteger("z", site.centerZ());
        tag.setFloat("radius", site.radius());
        tag.setString("crater", site.crater());
        tag.setString("fallout", site.fallout());
        tag.setBoolean("pure", site.pureCrater());
        tag.setBoolean("lake", site.craterLake());
        return tag;
    }

    static NBTTagCompound write(Site site) {
        return seal(header(site));
    }

    static NBTTagCompound write(Decision decision) {
        var tag = header(decision.site);
        tag.setBoolean("accepted", decision.accepted);
        tag.setLong("low", decision.low);
        tag.setLong("high", decision.high);
        return seal(tag);
    }

    static Site readSite(Scope scope, NBTTagCompound tag) {
        var site = decodeSite(scope, tag);
        if (!tag.equals(write(site))) throw new IllegalArgumentException("Corrupt or incompatible meteorite site");
        return site;
    }

    private static Site decodeSite(Scope scope, NBTTagCompound tag) {
        int x = tag.getInteger("x"), y = tag.getInteger("y"), z = tag.getInteger("z");
        var plan = MeteoriteWorldGen.plan(scope.seed(), x >> 4, z >> 4);
        if (plan == null || plan.centerX() != x || plan.centerZ() != z || plan.radius() != tag.getFloat("radius")
            || y < (scope.minY() & ~15) - 1 || y > scope.maxYExclusive() + 9) {
            throw new IllegalArgumentException("Invalid meteorite center");
        }
        var settings = new PlacedMeteoriteSettings(new BlockPos(x, y, z), plan.radius(),
            CraterType.valueOf(tag.getString("crater")), FalloutMode.valueOf(tag.getString("fallout")),
            tag.getBoolean("pure"), tag.getBoolean("lake"));
        if (settings.fallout() == FalloutMode.NONE) throw new IllegalArgumentException("Invalid meteorite fallout");
        return new Site(scope, settings, tag.getLong("survey"));
    }

    static Decision readDecision(Scope scope, NBTTagCompound tag) {
        var site = decodeSite(scope, tag);
        var result = new Decision(site, tag.getBoolean("accepted"), tag.getLong("low"), tag.getLong("high"));
        if ((result.high >>> (MeteoriteTerrain.TARGETS - 64)) != 0 || !result.accepted && result.completedCount() != 0
            || !tag.equals(write(result))) {
            throw new IllegalArgumentException("Corrupt or incompatible meteorite decision");
        }
        return result;
    }

    static NBTTagCompound write(Delivery delivery) {
        var tag = header(delivery.site);
        tag.setInteger("chunkX", delivery.chunkX());
        tag.setInteger("chunkZ", delivery.chunkZ());
        tag.setLong("input", delivery.revision);
        tag.setIntArray("effects", delivery.effects.entries.clone());
        tag.setByteArray("retired", delivery.retired.toByteArray());
        tag.setInteger("next", delivery.next);
        return seal(tag);
    }

    static Delivery readDelivery(Site site, NBTTagCompound tag) {
        int x = tag.getInteger("chunkX"), z = tag.getInteger("chunkZ");
        int[] entries = tag.getIntArray("effects");
        byte[] retired = tag.getByteArray("retired");
        int next = tag.getInteger("next");
        int height = site.scope.maxYExclusive() - site.scope.minY();
        if (site.targetIndex(x, z) < 0 || next < 0 || next > entries.length
            || entries.length > 256 * (height + 1) || retired.length > (entries.length + 7) / 8) {
            throw new IllegalArgumentException("Invalid meteorite delivery target or progress");
        }
        var effects = new Effects(x, z, site.scope.minY(), entries.clone());
        int previous = -1, previousTick = -1;
        for (int i = 0; i < entries.length; i++) {
            int entry = entries[i], code = entry >>> 24;
            int key = entry & 0xFFFFFF;
            if (code == 0 || code >= STATES.length || (key >>> 8) >= height) {
                throw new IllegalArgumentException("Invalid meteorite effect");
            }
            if (code == TICK) {
                int order = (key & 15) * 16 + ((key >>> 4) & 15);
                if (order <= previousTick || effects.get(i).y() != site.scope.seaLevel() - 1 || !site.craterLake()) {
                    throw new IllegalArgumentException("Invalid meteorite water tick");
                }
                previousTick = order;
            } else {
                if (previousTick >= 0 || key <= previous) throw new IllegalArgumentException("Unordered meteorite effects");
                previous = key;
                if (code == CUBE) {
                    var effect = effects.get(i);
                    if (!site.scope.presses() || effect.x() != site.centerX() || effect.y() != site.centerY()
                        || effect.z() != site.centerZ()) throw new IllegalArgumentException("Invalid cube location");
                }
            }
        }
        var result = new Delivery(site, effects, tag.getLong("input"), next);
        result.retired.or(BitSet.valueOf(retired));
        if (result.retired.length() > entries.length || !tag.equals(write(result))) {
            throw new IllegalArgumentException("Corrupt or incompatible meteorite delivery");
        }
        return result;
    }

    // Canonical key order and explicit byte order keep the integrity check independent of NBT map layout.
    private static NBTTagCompound seal(NBTTagCompound tag) {
        var crc = new CRC32C();
        var keys = tag.getKeySet().toArray(String[]::new);
        Arrays.sort(keys);
        for (String key : keys) {
            crc.update(key.getBytes(StandardCharsets.UTF_8));
            crc.update(tag.getTagId(key));
            switch (tag.getTagId(key)) {
                case 1 -> crc.update(tag.getByte(key));
                case 3 -> update(crc, tag.getInteger(key));
                case 4 -> {
                    long n = tag.getLong(key);
                    update(crc, (int) (n >>> 32));
                    update(crc, (int) n);
                }
                case 5 -> update(crc, Float.floatToIntBits(tag.getFloat(key)));
                case 7 -> crc.update(tag.getByteArray(key));
                case 8 -> crc.update(tag.getString(key).getBytes(StandardCharsets.UTF_8));
                case 11 -> {
                    for (int n : tag.getIntArray(key)) update(crc, n);
                }
                default -> throw new IllegalStateException("Unsupported journal field " + key);
            }
        }
        tag.setInteger("crc", (int) crc.getValue());
        return tag;
    }

    private static void update(CRC32C crc, int n) {
        crc.update(n >>> 24);
        crc.update(n >>> 16);
        crc.update(n >>> 8);
        crc.update(n);
    }
}
