/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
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

package ae2.container.me.crafting;

import ae2.api.stacks.AEKey;
import ae2.core.localization.PlayerMessages;
import net.minecraft.network.PacketBuffer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.Objects;

public record CraftingPlanSummaryEntry(AEKey what, long missingAmount, long storedAmount,
                                       long craftAmount, long requestCount, long intermediateCraftAmount,
                                       long inventoryAmount, boolean finalOutput, boolean batchTarget,
                                       @Nullable PlayerMessages missingReason)
    implements Comparable<CraftingPlanSummaryEntry> {
    public CraftingPlanSummaryEntry(AEKey what, long missingAmount, long storedAmount, long craftAmount,
                                    long requestCount, long intermediateCraftAmount, long inventoryAmount,
                                    boolean finalOutput, boolean batchTarget) {
        this(what, missingAmount, storedAmount, craftAmount, requestCount, intermediateCraftAmount,
            inventoryAmount, finalOutput, batchTarget, null);
    }

    private static final Comparator<CraftingPlanSummaryEntry> COMPARATOR = Comparator
        .comparing(CraftingPlanSummaryEntry::missingAmount)
        .thenComparing(CraftingPlanSummaryEntry::craftAmount)
        .thenComparing(CraftingPlanSummaryEntry::storedAmount)
        .reversed();

    public static CraftingPlanSummaryEntry read(PacketBuffer buffer) {
        var what = AEKey.readKey(buffer);
        if (what == null) {
            throw new IllegalArgumentException("Crafting plan summary entry has an invalid key");
        }

        long missingAmount = buffer.readVarLong();
        long storedAmount = buffer.readVarLong();
        long craftAmount = buffer.readVarLong();
        long requestCount = buffer.readVarLong();
        long intermediateCraftAmount = buffer.readVarLong();
        long inventoryAmount = buffer.readVarLong();
        if (missingAmount < 0 || storedAmount < 0 || craftAmount < 0 || requestCount < 0
            || intermediateCraftAmount < 0 || inventoryAmount < 0) {
            throw new IllegalArgumentException("Crafting plan summary entry contains negative amounts");
        }

        boolean finalOutput = buffer.readBoolean();
        int flags = buffer.readUnsignedByte();
        if ((flags & ~3) != 0 || (flags & 2) != 0 && missingAmount == 0) {
            throw new IllegalArgumentException("Invalid crafting plan entry flags");
        }
        var reason = (flags & 2) == 0 ? null : buffer.readEnumValue(PlayerMessages.class);
        return new CraftingPlanSummaryEntry(what, missingAmount, storedAmount, craftAmount, requestCount,
            intermediateCraftAmount, inventoryAmount, finalOutput, (flags & 1) != 0, reason);
    }

    @Override
    public int compareTo(@NotNull CraftingPlanSummaryEntry other) {
        return COMPARATOR.compare(this, other);
    }

    public void write(PacketBuffer buffer) {
        Objects.requireNonNull(this.what, "what");
        AEKey.writeKey(buffer, this.what);
        buffer.writeVarLong(this.missingAmount);
        buffer.writeVarLong(this.storedAmount);
        buffer.writeVarLong(this.craftAmount);
        buffer.writeVarLong(this.requestCount);
        buffer.writeVarLong(this.intermediateCraftAmount);
        buffer.writeVarLong(this.inventoryAmount);
        buffer.writeBoolean(this.finalOutput);
        buffer.writeByte((this.batchTarget ? 1 : 0) | (this.missingReason == null ? 0 : 2));
        if (this.missingReason != null) buffer.writeEnumValue(this.missingReason);
    }

    public long inventoryUsageAmount() {
        long amount = this.storedAmount + this.missingAmount;
        if (amount < 0) {
            return Long.MAX_VALUE;
        }
        return amount;
    }
}
