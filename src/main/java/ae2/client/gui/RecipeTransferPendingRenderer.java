/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.client.gui;

import ae2.util.CollectionLoops;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraftforge.client.event.GuiContainerEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.lwjgl.opengl.GL11;

import java.util.RandomAccess;

/**
 * Draws pending entries as non-interactive translucent slot contents for ordinary container GUIs.
 */
public final class RecipeTransferPendingRenderer {
    public static final RecipeTransferPendingRenderer INSTANCE = new RecipeTransferPendingRenderer();

    private RecipeTransferPendingRenderer() {
    }

    private static Slot findSlot(GuiContainer gui, int slotNumber) {
        var slots = gui.inventorySlots.inventorySlots;
        // Vanilla assigns the list index. Custom containers may reorder their slots.
        if (slots instanceof RandomAccess && slotNumber < slots.size()) {
            Slot slot = slots.get(slotNumber);
            if (slot != null && slot.slotNumber == slotNumber) return slot;
        }
        return CollectionLoops.findFirst(slots, slot -> slot != null && slot.slotNumber == slotNumber).orElse(null);
    }

    @SubscribeEvent
    public void drawPending(GuiContainerEvent.DrawForeground event) {
        GuiContainer gui = event.getGuiContainer();
        if (gui.inventorySlots == null || gui.inventorySlots.windowId != RecipeTransferPendingClientState.windowId()) {
            return;
        }

        var entries = RecipeTransferPendingClientState.entries();
        if (entries.isEmpty()) {
            return;
        }
        Minecraft minecraft = Minecraft.getMinecraft();
        var renderItem = minecraft.getRenderItem();
        GL11.glDepthMask(false);
        try {
            CollectionLoops.forEach(entries, entry -> {
                Slot slot = findSlot(gui, entry.slotNumber());
                if (slot == null || !slot.getStack().isEmpty()) return;
                ItemStack display = entry.displayStack();
                PendingRecipeTransferVisuals.drawPendingItem(renderItem, display, slot.xPos, slot.yPos);
            });
        } finally {
            GL11.glDepthMask(true);
        }
    }
}
