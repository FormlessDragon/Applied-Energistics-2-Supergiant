/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021 TeamAppliedEnergistics
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
 * of the Software, and to permit persons to whom the Software is furnished to
 * do so, subject to the following conditions:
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

import ae2.api.movable.BlockEntityMoveStrategies.MoveId;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import org.jetbrains.annotations.Nullable;

/**
 * Explicitly opts a spatial mover in to preparing transactional tile entity moves.
 * The ordinary in-world move still uses the two inherited legacy callbacks.
 *
 * <p>Register during mod initialization through {@link BlockEntityMoveStrategies#add}. Selection uses the same
 * side-effect-free class predicate and first-match order as standalone moves. A legacy-only first match blocks
 * transactional moves of that type, preserving its protection. Match only types whose complete relocation
 * semantics you own or have audited. Return {@code null} from either transactional
 * callback if there is no safe description for this move. The host must reject the entire swap
 * before its first persistent mutation when any required description is unavailable.
 */
public interface ITransactionalBlockEntityMoveStrategy extends IBlockEntityMoveStrategy {
    /**
     * A unique ID stable across process restarts. Keep compatible decoders for previously captured
     * payloads or register a different ID for a breaking change.
     */
    ResourceLocation strategyId();

    /**
     * Describes a tile at the source without changing the tile, its world, capabilities, tickets,
     * pending updates, or any other state. Called on the server thread with the source pinned by
     * the host. Return complete tile NBT including the registered tile type and source coordinates.
     * Do not retain the tile or its world. Only call a tile or capability serializer known to be
     * safe to run here. In particular, do not call {@link #beginMove(TileEntity)}.
     */
    @Nullable
    NBTTagCompound capture(MoveId id, TileEntity tile);

    /**
     * Produces complete tile NBT for the same registered type at {@code id.targetPosition()}.
     * This pure conversion may run on a worker or after a restart. Return equivalent target NBT
     * for the same ID and capture on every call. Do not access any live game object or run
     * {@link #completeMove}. The transaction host owns installing the result and recovering
     * delivery by the supplied ID. A custom side effect that cannot be represented this way must
     * be refused by the strategy.
     */
    @Nullable
    NBTTagCompound relocate(MoveId id, NBTTagCompound captured);
}
