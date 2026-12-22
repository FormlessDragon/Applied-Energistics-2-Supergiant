/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.worldgen.meteorite;

import ae2.core.AEConfig;
import ae2.core.definitions.AEBlocks;
import ae2.util.ChunkSections;
import ae2.worldgen.meteorite.MeteoritePlacementCursor.Phase;
import ae2.worldgen.meteorite.fallout.Fallout;
import ae2.worldgen.meteorite.fallout.FalloutCopy;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import ae2.worldgen.meteorite.fallout.FalloutSand;
import ae2.worldgen.meteorite.fallout.FalloutSnow;
import net.minecraft.block.Block;
import net.minecraft.block.BlockDirectional;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.BooleanSupplier;

public final class MeteoritePlacer {
    private final IBlockState skyStone;
    private final List<IBlockState> quartzBlocks;
    private final List<IBlockState> quartzBuds;
    private final MeteoriteBlockPutter putter;
    private final World level;
    private final Random random;
    private final Fallout type;
    private final BlockPos pos;
    private final int x;
    private final int y;
    private final int z;
    private final double craterBase;
    private final double squaredMeteoriteSize;
    private final double crater;
    private final boolean placeCrater;
    private final CraterType craterType;
    private final boolean pureCrater;
    private final boolean craterLake;
    private final StructureBoundingBox boundingBox;
    private final @Nullable MeteoritePlacementCursor cursor;

    private MeteoritePlacer(World level, PlacedMeteoriteSettings settings, StructureBoundingBox boundingBox,
                            Random random, @Nullable MeteoritePlacementCursor cursor) {
        this.cursor = cursor;
        this.putter = new MeteoriteBlockPutter(cursor != null);
        this.boundingBox = boundingBox;
        this.level = level;
        this.random = random;
        this.pos = settings.pos();
        this.x = settings.pos().getX();
        this.y = settings.pos().getY();
        this.z = settings.pos().getZ();
        double meteoriteSize = settings.meteoriteRadius();
        this.placeCrater = settings.shouldPlaceCrater();
        this.craterType = settings.craterType();
        this.pureCrater = settings.pureCrater();
        this.craterLake = settings.craterLake();
        this.squaredMeteoriteSize = meteoriteSize * meteoriteSize;

        double realCrater = meteoriteSize * 2 + 5;
        this.crater = realCrater * realCrater;

        this.quartzBlocks = getQuartzBudList(cursor == null ? AEConfig.instance().isSpawnFlawlessOnlyEnabled()
            : cursor.flawlessOnly);
        this.quartzBuds = Arrays.asList(
            AEBlocks.SMALL_QUARTZ_BUD.block().getDefaultState(),
            AEBlocks.MEDIUM_QUARTZ_BUD.block().getDefaultState(),
            AEBlocks.LARGE_QUARTZ_BUD.block().getDefaultState());
        this.skyStone = AEBlocks.SKY_STONE_BLOCK.block().getDefaultState();

        this.type = getFallout(level, new BlockPos(
            (boundingBox.minX + boundingBox.maxX) / 2,
            this.y,
            (boundingBox.minZ + boundingBox.maxZ) / 2), settings.fallout());
        this.craterBase = y - meteoriteSize + 1 + type.adjustCrater();
    }

    public static void place(World world, PlacedMeteoriteSettings settings, StructureBoundingBox boundingBox,
                             Random random) {
        var previous = MeteoriteCraterDrops.suspend();
        try {
            MeteoritePlacer placer = new MeteoritePlacer(world, settings, boundingBox, random, null);
            placer.place();
        } finally {
            MeteoriteCraterDrops.restore(previous);
        }
    }

    static MeteoritePlacer resume(World level, PlacedMeteoriteSettings settings, StructureBoundingBox bounds,
                                  Random random, @Nullable NBTTagCompound progress) {
        boolean fresh = progress == null || progress.isEmpty();
        var cursor = fresh ? new MeteoritePlacementCursor() : MeteoritePlacementCursor.read(settings, bounds, progress);
        var placer = new MeteoritePlacer(level, settings, bounds, random, cursor);
        if (fresh) {
            if (placer.placeCrater) {
                cursor.begin(Phase.CRATER, bounds.minX, placer.y - 5, bounds.minZ, placer.craterTop());
            } else {
                placer.beginStone(cursor);
            }
        }
        return placer;
    }

    static void validateProgress(PlacedMeteoriteSettings settings, StructureBoundingBox bounds, NBTTagCompound progress) {
        MeteoritePlacementCursor.read(settings, bounds, progress);
    }

    NBTTagCompound saveProgress() {
        if (cursor == null) throw new IllegalStateException("Synchronous placement has no cursor");
        return cursor.write();
    }

    // The block and its bud or scheduled water update form one indivisible operation. Even a single
    // downward pillar can yield between blocks. The caller owns the chunk RNG and checkpoints it alongside us.
    boolean advance(int maxSteps) {
        return advance(maxSteps, null);
    }

    boolean advance(int maxSteps, @Nullable BooleanSupplier canContinue) {
        return advance(maxSteps, canContinue, null);
    }

    boolean advance(int maxSteps, @Nullable BooleanSupplier canContinue,
                    MeteoritePlacementCursor.@Nullable ColumnReady columnReady) {
        if (cursor == null) throw new IllegalStateException("Synchronous placement has no cursor");
        if (cursor.running) return false;
        cursor.running = true;
        var previous = MeteoriteCraterDrops.suspend();
        cursor.remaining = Math.max(0, maxSteps);
        cursor.canContinue = canContinue;
        cursor.columnReady = columnReady;
        try {
            return runSlice(cursor);
        } finally {
            cursor.canContinue = null;
            cursor.columnReady = null;
            cursor.running = false;
            MeteoriteCraterDrops.restore(previous);
        }
    }

    int remainingSteps() {
        if (cursor == null) throw new IllegalStateException("Synchronous placement has no cursor");
        return cursor.remaining;
    }

    private boolean runSlice(MeteoritePlacementCursor cursor) {
        while (cursor.remaining > 0) {
            switch (cursor.phase) {
                case CRATER -> {
                    try (var drops = new MeteoriteCraterDrops(level)) {
                        if (!placeCrater(cursor, drops)) return false;
                    }
                    beginStone(cursor);
                }
                case STONE -> {
                    if (!placeMeteoriteSkyStone(cursor)) return false;
                    cursor.phase = Phase.CHEST;
                }
                case CHEST -> {
                    boolean inside = boundingBox.isVecInside(pos);
                    if (!cursor.take(x, z, inside && cursor.presses)) return false;
                    if (inside) placeChest();
                    if (placeCrater) {
                        cursor.begin(Phase.DECAY, minX(x - 30), y - 9, minZ(z - 30), y + 29);
                    } else {
                        beginLake(cursor);
                    }
                }
                case DECAY -> {
                    if (!decay(cursor)) return false;
                    beginLake(cursor);
                }
                case LAKE_LEVEL -> {
                    if (!cursor.take()) return false;
                    int top = level.getSeaLevel() - 1;
                    if (top >= y - 5) {
                        cursor.begin(Phase.LAKE, boundingBox.minX, y - 5, boundingBox.minZ, top);
                    } else {
                        cursor.phase = Phase.DONE;
                    }
                }
                case LAKE -> {
                    if (!placeCraterLake(cursor)) return false;
                    cursor.phase = Phase.DONE;
                }
                case DONE -> { return true; }
            }
        }
        return cursor.phase == Phase.DONE;
    }

    private void beginStone(MeteoritePlacementCursor cursor) {
        cursor.begin(Phase.STONE, minX(x - 8), y - 8, minZ(z - 8), y + 7);
    }

    private void beginLake(MeteoritePlacementCursor cursor) {
        if (craterLake) {
            cursor.begin(Phase.LAKE_LEVEL, boundingBox.minX, y - 5, boundingBox.minZ, y - 5);
        } else {
            cursor.phase = Phase.DONE;
        }
    }

    private List<IBlockState> getQuartzBudList(boolean flawlessOnly) {
        if (flawlessOnly) {
            return Collections.singletonList(AEBlocks.FLAWLESS_BUDDING_QUARTZ.block().getDefaultState());
        }
        return Arrays.asList(
            AEBlocks.QUARTZ_BLOCK.block().getDefaultState(),
            AEBlocks.DAMAGED_BUDDING_QUARTZ.block().getDefaultState(),
            AEBlocks.CHIPPED_BUDDING_QUARTZ.block().getDefaultState(),
            AEBlocks.FLAWED_BUDDING_QUARTZ.block().getDefaultState(),
            AEBlocks.FLAWLESS_BUDDING_QUARTZ.block().getDefaultState());
    }

    public void place() {
        if (placeCrater) {
            try (var drops = new MeteoriteCraterDrops(level)) {
                placeCrater(null, drops);
            }
        }

        placeMeteoriteSkyStone(null);
        if (boundingBox.isVecInside(pos)) {
            placeChest();
        }

        if (placeCrater) {
            this.decay(null);
        }
        if (craterLake) {
            this.placeCraterLake(null);
        }
    }

    private int minX(int x) {
        if (x < boundingBox.minX) {
            return boundingBox.minX;
        } else if (x > boundingBox.maxX) {
            return boundingBox.maxX;
        }
        return x;
    }

    private int minZ(int x) {
        if (x < boundingBox.minZ) {
            return boundingBox.minZ;
        } else if (x > boundingBox.maxZ) {
            return boundingBox.maxZ;
        }
        return x;
    }

    private int maxX(int x) {
        if (x < boundingBox.minX) {
            return boundingBox.minX;
        } else if (x > boundingBox.maxX) {
            return boundingBox.maxX;
        }
        return x;
    }

    private int maxZ(int x) {
        if (x < boundingBox.minZ) {
            return boundingBox.minZ;
        } else if (x > boundingBox.maxZ) {
            return boundingBox.maxZ;
        }
        return x;
    }

    private double craterFloor(int columnX, int columnZ) {
        double dx = columnX - x;
        double dz = columnZ - z;
        return craterBase + (dx * dx + dz * dz) * 0.02;
    }

    private int craterTop() {
        return ChunkSections.maxBlockY(level.getChunk(boundingBox.minX >> 4, boundingBox.minZ >> 4), y + 30);
    }

    private boolean placeCrater(@Nullable MeteoritePlacementCursor progress, MeteoriteCraterDrops drops) {
        int maxY = progress == null ? craterTop() : progress.maxY;
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        IBlockState filler = craterType.getFiller().getDefaultState();
        IBlockState air = Blocks.AIR.getDefaultState();

        // The nearest column has the lowest floor. Reject whole layers and rows without reordering writes.
        int nearestZ = minZ(z);
        double lowestFloor = craterFloor(minX(x), nearestZ);
        int i = progress == null ? boundingBox.minX : progress.x;
        int k = progress == null ? boundingBox.minZ : progress.z;
        for (int j = progress == null ? y - 5 : progress.y; j <= maxY; j++) {
            if (j <= lowestFloor) {
                if (progress != null && !progress.take(i, j, k, false)) return false;
                continue;
            }
            for (; i <= boundingBox.maxX; i++) {
                if (j <= craterFloor(i, nearestZ)) {
                    if (progress != null && !progress.take(i, j, k, false)) return false;
                    continue;
                }
                for (; k <= boundingBox.maxZ; k++) {
                    boolean carve = j > craterFloor(i, k);
                    if (progress != null && !progress.take(i, j, k, carve)) return false;
                    if (carve) {
                        blockPos.setPos(i, j, k);
                        IBlockState currentBlock = level.getBlockState(blockPos);
                        // Most of a high, clipped rim may already be vanilla air. The cursor has still
                        // consumed the cell. Keep snapshot callbacks and do not infer air from material.
                        if (currentBlock == air && !level.captureBlockSnapshots && !level.restoringBlockSnapshots) {
                            continue;
                        }
                        boolean fill = craterType != CraterType.NORMAL && j < y && currentBlock.isFullBlock();
                        drops.put(putter, blockPos, currentBlock, fill ? filler : air);
                    }
                }
                k = boundingBox.minZ;
            }
            i = boundingBox.minX;
        }
        return true;
    }

    private void placeChest() {
        if (cursor == null ? AEConfig.instance().isSpawnPressesInMeteoritesEnabled() : cursor.presses) {
            this.putter.put(level, pos, AEBlocks.MYSTERIOUS_CUBE.block().getDefaultState());
        }
    }

    private boolean placeMeteoriteSkyStone(@Nullable MeteoritePlacementCursor progress) {
        final int meteorXLength = minX(x - 8);
        final int meteorXHeight = maxX(x + 8);
        final int meteorZLength = minZ(z - 8);
        final int meteorZHeight = maxZ(z + 8);

        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int j = progress == null ? y - 8 : progress.y;
        int k = progress == null ? meteorZLength : progress.z;
        for (int i = progress == null ? meteorXLength : progress.x; i <= meteorXHeight; i++) {
            for (; j < y + 8; j++) {
                for (; k <= meteorZHeight; k++) {
                    int dx = i - x;
                    int dy = j - y;
                    int dz = k - z;
                    boolean stone = dx * dx * 0.7 + dy * dy * (j > y ? 1.4 : 0.8) + dz * dz * 0.7 < squaredMeteoriteSize;
                    if (progress != null && !progress.take(i, j, k, stone)) return false;
                    if (stone) {
                        pos.setPos(i, j, k);
                        if (Math.abs(dx) <= 1 && Math.abs(dy) <= 1 && Math.abs(dz) <= 1) {
                            if (dy == -1) {
                                int certusIndex = random.nextInt(quartzBlocks.size());
                                var base = level.getBlockState(pos);
                                this.putter.put(level, pos, base, quartzBlocks.get(certusIndex));
                                if (certusIndex != 0 && (dx != 0 || dz != 0) && random.nextFloat() <= 0.7F) {
                                    IBlockState bud = quartzBuds.get(random.nextInt(quartzBuds.size()))
                                                                .withProperty(BlockDirectional.FACING, EnumFacing.UP);
                                    if (!putter.protectedTile(base)) this.putter.put(level, pos.up(), bud);
                                }
                            }
                        } else {
                            this.putter.put(level, pos, skyStone);
                        }
                    }
                }
                k = meteorZLength;
            }
            j = y - 8;
        }
        return true;
    }

    private boolean decay(@Nullable MeteoritePlacementCursor progress) {
        int fallen = progress == null ? 0 : progress.fallen;

        final int meteorXLength = minX(x - 30);
        final int meteorXHeight = maxX(x + 30);
        final int meteorZLength = minZ(z - 30);
        final int meteorZHeight = maxZ(z + 30);

        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos blockPosUp = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos blockPosDown = new BlockPos.MutableBlockPos();
        int k = progress == null ? meteorZLength : progress.z;
        int j = progress == null ? y - 9 : progress.y;
        for (int i = progress == null ? meteorXLength : progress.x; i <= meteorXHeight; i++) {
            for (; k <= meteorZHeight; k++) {
                for (; j < y + 30; j++) {
                    if (progress != null && !progress.take(i, j, k, true)) {
                        progress.fallen = fallen;
                        return false;
                    }
                    blockPos.setPos(i, j, k);
                    blockPosUp.setPos(i, j + 1, k);
                    blockPosDown.setPos(i, j - 1, k);
                    IBlockState state = level.getBlockState(blockPos);
                    Block blk = state.getBlock();

                    if (this.pureCrater && blk == craterType.getFiller()) {
                        continue;
                    }

                    if (state.getMaterial().isReplaceable()) {
                        if (!level.isAirBlock(blockPosUp)) {
                            final IBlockState stateUp = level.getBlockState(blockPosUp);
                            if (!putter.protectedTile(state) && !putter.protectedTile(stateUp)) {
                                level.setBlockState(blockPos, stateUp, 3);
                            }
                        } else if (fallen < 100 * this.crater) {
                            final double dx = i - x;
                            final double dy = j - y;
                            final double dz = k - z;
                            final double dist = dx * dx + dy * dy + dz * dz;

                            final IBlockState xf = level.getBlockState(blockPosDown);
                            if (!xf.getMaterial().isReplaceable()) {
                                final double extraRange = random.nextDouble() * 0.6;
                                final double height = this.crater * (extraRange + 0.2)
                                    - Math.abs(dist - this.crater * 1.7);

                                if (!xf.getMaterial().isLiquid() && !xf.getBlock().isAir(xf, level, blockPosDown)
                                    && height > 0 && random.nextDouble() > 0.6) {
                                    fallen++;
                                    this.type.getRandomFall(level, blockPos);
                                }
                            }
                        }
                    } else if (level.isAirBlock(blockPosUp) && random.nextDouble() > 0.4) {
                        final double dx = i - x;
                        final double dy = j - y;
                        final double dz = k - z;
                        double dr2 = dx * dx + dy * dy + dz * dz;

                        if (!(Math.abs(dx) <= 1 && Math.abs(dy) <= 1 && Math.abs(dz) <= 1) && dr2 < this.crater * 1.6) {
                            this.type.getRandomInset(level, blockPos);
                        }
                    }
                }
                j = y - 9;
            }
            k = meteorZLength;
        }
        return true;
    }

    private boolean placeCraterLake(@Nullable MeteoritePlacementCursor progress) {
        final int maxY = progress == null ? level.getSeaLevel() - 1 : progress.maxY;
        BlockPos.MutableBlockPos blockPos = new BlockPos.MutableBlockPos();

        int currentZ = progress == null ? boundingBox.minZ : progress.z;
        int currentY = progress == null ? y - 5 : progress.y;
        for (int currentX = progress == null ? boundingBox.minX : progress.x; currentX <= boundingBox.maxX; currentX++) {
            for (; currentZ <= boundingBox.maxZ; currentZ++) {
                double floor = craterFloor(currentX, currentZ);
                for (; currentY <= maxY; currentY++) {
                    boolean water = currentY > floor;
                    boolean enclose = !water && maxY + (maxY - currentY) * 2 + 2 > floor;
                    if (progress != null && !progress.take(currentX, currentY, currentZ, water || enclose)) return false;
                    if (water) {
                        blockPos.setPos(currentX, currentY, currentZ);
                        IBlockState currentBlock = level.getBlockState(blockPos);
                        if (currentBlock.getBlock() == Blocks.AIR) {
                            this.putter.put(level, blockPos, currentBlock, Blocks.WATER.getDefaultState());

                            if (currentY == maxY) {
                                level.scheduleUpdate(blockPos, Blocks.WATER, 0);
                            }
                        }
                    } else if (enclose) {
                        int depth = progress == null ? 0 : progress.depth;
                        blockPos.setPos(currentX, currentY - depth, currentZ);
                        while (!placeEnclosingBlock(blockPos) && ++depth < 20) {
                            if (progress != null && !progress.take(currentX, currentY, currentZ, true)) {
                                progress.depth = depth;
                                return false;
                            }
                            blockPos.move(EnumFacing.DOWN);
                        }
                        if (progress != null) progress.depth = 0;
                    } else {
                        // The slope limit only decreases, and the floor is already above the waterline.
                        break;
                    }
                }
                currentY = y - 5;
            }
            currentZ = boundingBox.minZ;
        }
        return true;
    }

    private boolean placeEnclosingBlock(BlockPos.MutableBlockPos enclosingBlockPos) {
        IBlockState currentState = level.getBlockState(enclosingBlockPos);
        if (currentState.getBlock() == Blocks.AIR ||
            (!currentState.getMaterial().isLiquid() &&
                (currentState.getMaterial().isReplaceable()
                    || currentState.getBlock().isReplaceable(level, enclosingBlockPos)))) {

            if (craterType == CraterType.LAVA && level.rand.nextFloat() < 0.075f) {
                this.putter.put(level, enclosingBlockPos, Blocks.MAGMA.getDefaultState());
            } else {
                this.type.getRandomFall(level, enclosingBlockPos);
            }
        } else {
            return true;
        }
        return false;
    }

    private Fallout getFallout(World level, BlockPos pos, FalloutMode mode) {
        return switch (mode) {
            case SAND -> new FalloutSand(level, pos, this.putter, this.skyStone, random);
            case TERRACOTTA -> new FalloutCopy(level, pos, this.putter, this.skyStone, random);
            case ICE_SNOW -> new FalloutSnow(level, pos, this.putter, this.skyStone, random);
            default -> new Fallout(this.putter, this.skyStone, random);
        };
    }
}
