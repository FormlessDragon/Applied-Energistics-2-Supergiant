/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021 TeamAppliedEnergistics
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package ae2.api.movable;

import ae2.tile.AEBaseTile;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;

/**
 *
 * <p/>
 * To blacklist blocks or tile entities from being moved in and out of spatial storage, use the
 * registered spatial move strategies for the affected block entities.
 */
public final class BlockEntityMoveStrategies {

    private static final IBlockEntityMoveStrategy DEFAULT_STRATEGY = new DefaultBlockEntityMoveStrategy() {
        @Override
        public boolean canHandle(Class<? extends TileEntity> type) {
            return true;
        }
    };
    private static final NativeSpatialBlockEntityMoveStrategy NATIVE_STRATEGY = new NativeSpatialBlockEntityMoveStrategy();
    private static final ObjectList<IBlockEntityMoveStrategy> strategies = new ObjectArrayList<>();
    private static final Reference2ObjectMap<Class<? extends TileEntity>, IBlockEntityMoveStrategy> valid = new Reference2ObjectOpenHashMap<>();
    private static final Object2ObjectOpenHashMap<ResourceLocation, ITransactionalBlockEntityMoveStrategy>
        transactional = new Object2ObjectOpenHashMap<>();
    private static final Reference2ObjectMap<ITransactionalBlockEntityMoveStrategy, ResourceLocation>
        transactionalIds = new Reference2ObjectOpenHashMap<>();

    /**
     * Adds a custom strategy for moving certain tile entities.
     *
     * @param strategy The strategy to add.
     */
    public synchronized static void add(IBlockEntityMoveStrategy strategy) {
        Objects.requireNonNull(strategy, "handler");
        if (strategy instanceof ITransactionalBlockEntityMoveStrategy mover) {
            var id = Objects.requireNonNull(mover.strategyId(), "strategyId");
            if (id.getPath().isEmpty()) throw new IllegalArgumentException("Empty spatial move strategy ID");
            var existing = transactional.get(id);
            if (existing == mover) return;
            if (existing != null || transactionalIds.containsKey(mover)
                || NativeSpatialBlockEntityMoveStrategy.ID.equals(id)) {
                throw new IllegalArgumentException("Duplicate spatial move strategy " + id);
            }
            transactional.put(id, mover);
            transactionalIds.put(mover, id);
        }
        strategies.add(strategy);
        valid.clear();
    }

    /**
     * Retrieves the strategy for moving the given tile entity to a different location.
     *
     * @return The strategy for moving the given tile entity. If no custom strategy was {@link #add registered}, the
     * {@link #getDefault() default strategy} will be returned.
     */
    public synchronized static IBlockEntityMoveStrategy get(TileEntity blockEntity) {
        Objects.requireNonNull(blockEntity, "blockEntity");

        var type = blockEntity.getClass();
        // Prefer a cached handler if possible
        var result = valid.get(type);
        if (result == null) {
            result = match(type);
            valid.put(type, result);
        }
        return result;
    }

    private static IBlockEntityMoveStrategy match(Class<? extends TileEntity> type) {
        for (var strategy : strategies) {
            if (strategy.canHandle(type)) return strategy;
        }
        return DEFAULT_STRATEGY;
    }

    private static synchronized IBlockEntityMoveStrategy selectForCapture(Class<? extends TileEntity> type) {
        var cached = valid.get(type);
        // A preflight does not seed the legacy movement cache.
        return cached != null ? cached : match(type);
    }

    /**
     * @return The default handler for moving tile entities.
     */
    public static IBlockEntityMoveStrategy getDefault() {
        return DEFAULT_STRATEGY;
    }

    /**
     * Reserve an audited native instance on its server owner thread. A destination may be reserved after its NBT,
     * world and position have been installed on the object, before it enters the live tile index. The host still
     * owns the world and chunk fences, and must recheck any previously captured source image under the lease.
     */
    public static @Nullable NativeLease tryAcquireNative(UUID operationId, TileEntity tile) {
        Objects.requireNonNull(operationId, "operationId");
        if (!(tile instanceof AEBaseTile nativeTile) || !(tile.getWorld() instanceof WorldServer level)
            || level.isRemote || tile.isInvalid() || nativeTile.isNativeSpatialLocked()) return null;
        var server = level.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread()) return null;
        if (selectForCapture(tile.getClass()) != DEFAULT_STRATEGY
            || !NativeSpatialBlockEntityMoveStrategy.isSupportedTile(tile)) return null;

        var lease = new NativeLease(operationId, server, level, nativeTile);
        return nativeTile.beginNativeSpatialLease(lease) ? lease : null;
    }

    public static final class NativeLease implements AutoCloseable {
        private final UUID operationId;
        private final MinecraftServer server;
        private final WorldServer level;
        private final AEBaseTile tile;
        private final BlockPos pos;
        private final boolean installedAtAcquisition;
        private boolean retired;
        private boolean closed;

        private NativeLease(UUID operationId, MinecraftServer server, WorldServer level, AEBaseTile tile) {
            this.operationId = operationId;
            this.server = server;
            this.level = level;
            this.tile = tile;
            this.pos = tile.getPos().toImmutable();
            this.installedAtAcquisition = isInTileIndex(level, pos, tile);
        }

        public UUID operationId() {
            return operationId;
        }

        @ApiStatus.Internal
        public boolean belongsTo(AEBaseTile target) {
            return tile == target && !closed && !retired && server.isCallingFromMinecraftThread();
        }

        /** Permanently discard the storage of this exact source after the host has removed it from the world. */
        public void retire() {
            requireOwner();
            if (retired) return;
            if (closed) throw new IllegalStateException("Cannot retire a closed spatial tile lease");
            if (!installedAtAcquisition) throw new IllegalStateException("Cannot retire a private destination tile");
            if (isInTileIndex(level, pos, tile) || tile.getWorld() instanceof WorldServer current
                && isInTileIndex(current, tile.getPos(), tile)) {
                throw new IllegalStateException("Cannot retire a spatial tile that is still installed");
            }
            tile.retireNativeSpatialLease(this);
            retired = true;
        }

        @Override
        public void close() {
            if (closed) return;
            requireOwner();
            tile.endNativeSpatialLease(this);
            closed = true;
        }

        private void requireOwner() {
            if (!server.isCallingFromMinecraftThread()) {
                throw new IllegalStateException("Spatial tile leases require their server owner thread");
            }
        }

        private static boolean isInTileIndex(WorldServer level, BlockPos pos, AEBaseTile tile) {
            var chunk = level.getChunkProvider().loadedChunks.get(ChunkPos.asLong(pos.getX() >> 4, pos.getZ() >> 4));
            return chunk != null && chunk.getTileEntityMap().get(pos) == tile;
        }
    }

    /**
     * Identifies one tile move inside an operation. The UUID is scoped to the host's save.
     * The directional endpoints distinguish multiple moves within a swap, including its reverse side.
     */
    public record MoveId(UUID operationId, int sourceDimension, BlockPos sourcePosition,
                         int targetDimension, BlockPos targetPosition) {
        public MoveId {
            Objects.requireNonNull(operationId, "operationId");
            sourcePosition = Objects.requireNonNull(sourcePosition, "sourcePosition").toImmutable();
            targetPosition = Objects.requireNonNull(targetPosition, "targetPosition").toImmutable();
            if (sourceDimension == targetDimension && sourcePosition.equals(targetPosition)) {
                throw new IllegalArgumentException("Identical spatial move endpoints");
            }
        }
    }

    public enum CaptureStatus {
        ABSENT,
        CAPTURED,
        UNSUPPORTED
    }

    public static final class CaptureResult {
        private static final CaptureResult ABSENT = new CaptureResult(CaptureStatus.ABSENT, null);
        private static final CaptureResult UNSUPPORTED = new CaptureResult(CaptureStatus.UNSUPPORTED, null);

        private final CaptureStatus status;
        private final @Nullable CapturedMove move;

        private CaptureResult(CaptureStatus status, @Nullable CapturedMove move) {
            this.status = status;
            this.move = move;
        }

        public CaptureStatus status() {
            return status;
        }

        @Nullable
        public CapturedMove move() {
            return move;
        }
    }

    /**
     * Detached capture for the host's journal. Contains no world, live entity or strategy instance.
     */
    public static final class CapturedMove {
        private static final int FORMAT = 1;
        private final MoveId id;
        private final ResourceLocation strategyId;
        private final ResourceLocation tileType;
        private final NBTTagCompound source;

        private CapturedMove(MoveId id, ResourceLocation strategyId, ResourceLocation tileType, NBTTagCompound source) {
            this.id = id;
            this.strategyId = strategyId;
            this.tileType = tileType;
            this.source = source.copy();
        }

        public MoveId id() {
            return id;
        }

        public ResourceLocation strategyId() {
            return strategyId;
        }

        public ResourceLocation tileType() {
            return tileType;
        }

        public NBTTagCompound source() {
            return source.copy();
        }

        public NBTTagCompound write() {
            var tag = new NBTTagCompound();
            tag.setInteger("format", FORMAT);
            tag.setUniqueId("operation", id.operationId());
            tag.setTag("from", writeEndpoint(id.sourceDimension(), id.sourcePosition()));
            tag.setTag("to", writeEndpoint(id.targetDimension(), id.targetPosition()));
            tag.setString("strategy", strategyId.toString());
            tag.setString("tile", tileType.toString());
            tag.setTag("source", source.copy());
            return tag;
        }

        /**
         * Decodes the journal independently of registration order or the currently loaded worlds.
         * Missing strategies are rejected when the host requests relocation.
         */
        public static CapturedMove read(NBTTagCompound tag) {
            Objects.requireNonNull(tag, "tag");
            if (tag.getInteger("format") != FORMAT || !tag.hasUniqueId("operation")) {
                throw new IllegalArgumentException("Unsupported spatial tile capture format");
            }
            var from = tag.getCompoundTag("from");
            var to = tag.getCompoundTag("to");
            var id = new MoveId(tag.getUniqueId("operation"), from.getInteger("dimension"), readPosition(from),
                to.getInteger("dimension"), readPosition(to));
            var strategy = new ResourceLocation(tag.getString("strategy"));
            var tile = new ResourceLocation(tag.getString("tile"));
            var result = new CapturedMove(id, strategy, tile, tag.getCompoundTag("source"));
            if (strategy.getPath().isEmpty() || tile.getPath().isEmpty()
                || !matches(result.source, tile, id.sourcePosition()) || !tag.equals(result.write())) {
                throw new IllegalArgumentException("Invalid spatial tile capture");
            }
            return result;
        }

        private static NBTTagCompound writeEndpoint(int dimension, BlockPos pos) {
            var tag = new NBTTagCompound();
            tag.setInteger("dimension", dimension);
            tag.setInteger("x", pos.getX());
            tag.setInteger("y", pos.getY());
            tag.setInteger("z", pos.getZ());
            return tag;
        }

        private static BlockPos readPosition(NBTTagCompound tag) {
            return new BlockPos(tag.getInteger("x"), tag.getInteger("y"), tag.getInteger("z"));
        }
    }

    /**
     * Describes an already resolved source tile on the server thread. Pass {@code null} only for
     * a known empty source, for example when scanning a complete, pinned tile entity index.
     * An unloaded, unknown, or lazily pending tile cannot be reported as absent.
     *
     * <p>The host must reject its whole swap if this operation returns {@link CaptureStatus#UNSUPPORTED}
     * or throws. A matching strategy that implements only the legacy callbacks is unsupported here.
     * With no registered match, only the audited built-in tile types may use AE2's transactional fallback.
     */
    public static CaptureResult capture(MoveId id, @Nullable TileEntity tile) {
        Objects.requireNonNull(id, "id");
        if (tile == null) return CaptureResult.ABSENT;
        if (!(tile.getWorld() instanceof WorldServer world) || world.getMinecraftServer() == null
            || !world.getMinecraftServer().isCallingFromMinecraftThread()) {
            throw new IllegalStateException("Spatial tile capture requires the source server thread");
        }
        if (tile.isInvalid() || world.provider.getDimension() != id.sourceDimension()
            || !id.sourcePosition().equals(tile.getPos())) {
            return CaptureResult.UNSUPPORTED;
        }
        if (tile instanceof AEBaseTile nativeTile && !nativeTile.allowsNativeSpatialCapture(id.operationId())) {
            return CaptureResult.UNSUPPORTED;
        }
        var selected = selectForCapture(tile.getClass());
        ITransactionalBlockEntityMoveStrategy mover;
        if (selected instanceof ITransactionalBlockEntityMoveStrategy optedIn) {
            mover = optedIn;
        } else if (selected == DEFAULT_STRATEGY && NATIVE_STRATEGY.canHandle(tile.getClass())) {
            mover = NATIVE_STRATEGY;
        } else {
            return CaptureResult.UNSUPPORTED;
        }
        var type = TileEntity.getKey(tile.getClass());
        var strategyId = registeredId(mover);
        if (type == null || strategyId == null) return CaptureResult.UNSUPPORTED;
        var snapshot = mover.capture(id, tile);
        if (snapshot == null || !matches(snapshot, type, id.sourcePosition())) return CaptureResult.UNSUPPORTED;
        return new CaptureResult(CaptureStatus.CAPTURED, new CapturedMove(id, strategyId, type, snapshot));
    }

    /**
     * Recomputes the target snapshot without finding or installing any live tile or chunk. An
     * unavailable strategy or invalid output returns {@code null}. The host must also verify the
     * destination's world, position and block state before putting the result in its transaction.
     * No live replay is performed here. The host journals installation under {@link CapturedMove#id()}.
     */
    @Nullable
    public static NBTTagCompound relocate(CapturedMove move) {
        Objects.requireNonNull(move, "move");
        var strategy = registeredStrategy(move.strategyId);
        if (strategy == null) return null;
        var target = strategy.relocate(move.id, move.source());
        return target != null && matches(target, move.tileType, move.id.targetPosition()) ? target.copy() : null;
    }

    private static synchronized @Nullable ResourceLocation registeredId(ITransactionalBlockEntityMoveStrategy mover) {
        return mover == NATIVE_STRATEGY ? NativeSpatialBlockEntityMoveStrategy.ID : transactionalIds.get(mover);
    }

    private static synchronized @Nullable ITransactionalBlockEntityMoveStrategy registeredStrategy(ResourceLocation id) {
        return NativeSpatialBlockEntityMoveStrategy.ID.equals(id) ? NATIVE_STRATEGY : transactional.get(id);
    }

    private static boolean matches(NBTTagCompound tag, ResourceLocation type, BlockPos position) {
        return tag.hasKey("id", 8) && type.toString().equals(tag.getString("id"))
            && tag.hasKey("x", 3) && tag.getInteger("x") == position.getX()
            && tag.hasKey("y", 3) && tag.getInteger("y") == position.getY()
            && tag.hasKey("z", 3) && tag.getInteger("z") == position.getZ();
    }
}
