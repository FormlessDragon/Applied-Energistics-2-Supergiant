/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.integration.modules.itemlists.transfer;

import ae2.api.implementations.items.WirelessTerminalApi;
import ae2.api.integrations.recipetransfer.RecipeTransferSource;
import ae2.api.networking.security.IActionSource;
import ae2.container.AEBaseContainer;
import ae2.util.inv.PlayerInternalInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.Slot;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.RandomAccess;

/**
 * Factory for the default local-inventory plus optional wireless-network source order.
 */
public final class RecipeTransferSources {
    private RecipeTransferSources() {
    }

    /** Bits refer to the player's inventory indices, independent of container slot numbers and ordering. */
    public static long playerSlots(EntityPlayer player, Container container, List<Slot> slots) {
        if (!(slots instanceof RandomAccess)) slots = new ObjectArrayList<>(slots);
        Object[] elements = slots instanceof ObjectArrayList<Slot> list ? list.elements() : null;
        int limit = Math.min(Long.SIZE, player.inventory.mainInventory.size());
        long mask = 0;
        for (int i = 0, size = slots.size(); i < size; i++) {
            Slot slot = elements == null ? slots.get(i) : (Slot) elements[i];
            if (slot.inventory != player.inventory) continue;
            int index = slot.getSlotIndex();
            if (index < 0 || index >= limit || !slot.canTakeStack(player)
                || container instanceof AEBaseContainer ae && ae.isPlayerInventorySlotLocked(index)) continue;
            mask |= 1L << index;
        }
        return mask;
    }

    public static RecipeTransferSource forPlayer(EntityPlayerMP player,
                                                 @Nullable WirelessTerminalApi.TerminalContext wireless,
                                                 long requestedSlots) {
        // A client can only narrow the slots exposed by the current server container.
        Container container = player.openContainer;
        long allowed = requestedSlots & playerSlots(player, container, container.inventorySlots);
        var sources = new ObjectArrayList<RecipeTransferSource>(2);
        sources.add(new InternalInventoryRecipeTransferSource(new PlayerInternalInventory(player.inventory),
            slot -> slot < Long.SIZE && (allowed & 1L << slot) != 0
                && WirelessTerminalApi.ofStack(player.inventory.mainInventory.get(slot)) == null));
        if (wireless != null && wireless.node() != null && wireless.node().isActive()
            && wireless.host().getLinkStatus().connected()) {
            var storage = wireless.node().grid().getStorageService();
            sources.add(new NetworkRecipeTransferSource(
                wireless.energySource(), wireless.host().getInventory(),
                IActionSource.ofPlayer(player, wireless.actionHost()), storage.getCachedInventory()));
        }
        return new CompositeRecipeTransferSource(sources);
    }

}
