/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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

package ae2.container.implementations;

import ae2.api.networking.crafting.CraftingDemand;
import ae2.api.networking.crafting.CraftingRoute;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.security.IActionHost;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.ISubGuiHost;
import ae2.container.AEBaseContainer;
import ae2.container.GuiIds;
import ae2.container.ISubGui;
import ae2.container.SlotSemantics;
import ae2.container.guisync.GuiSync;
import ae2.container.slot.AppEngSlot;
import ae2.container.slot.InaccessibleSlot;
import ae2.core.gui.locator.GuiHostLocator;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.ConfirmAutoCraftPacket;
import ae2.core.network.serverbound.SwitchGuisPacket;
import ae2.util.inv.AppEngInternalInventory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Container;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public class ContainerCraftAmount extends AEBaseContainer implements ISubGui {
    private final AppEngSlot craftingItem;
    private final ISubGuiHost host;
    @GuiSync(4)
    public long initialAmount = 1;
    @Nullable
    private AEKey whatToCraft;

    public ContainerCraftAmount(InventoryPlayer ip, ISubGuiHost host) {
        super(ip, host);
        this.host = host;
        this.craftingItem = new InaccessibleSlot(new AppEngInternalInventory(1), 0);
        this.craftingItem.setHideAmount(true);
        this.addSlot(this.craftingItem, SlotSemantics.MACHINE_OUTPUT);
    }

    public static void open(EntityPlayerMP player, GuiHostLocator locator, AEKey whatToCraft, long initialAmount) {
        open(player, locator, whatToCraft, initialAmount, null);
    }

    public static void open(EntityPlayerMP player, GuiHostLocator locator, AEKey whatToCraft, long initialAmount,
                            @Nullable Container returnToContainerOverride) {
        SwitchGuisPacket.openSubGui(player, locator, GuiIds.GuiKey.CRAFT_AMOUNT, returnToContainerOverride);

        if (player.openContainer instanceof ContainerCraftAmount container) {
            container.setWhatToCraft(whatToCraft, initialAmount);
            container.detectAndSendChanges();
        }
    }

    @Override
    public ISubGuiHost getHost() {
        return this.host;
    }

    public World getLevel() {
        return this.getPlayerInventory().player.world;
    }

    private void setWhatToCraft(AEKey whatToCraft, long initialAmount) {
        this.whatToCraft = Objects.requireNonNull(whatToCraft, "whatToCraft");
        this.initialAmount = Math.max(initialAmount, 1);
        this.craftingItem.putStack(GenericStack.wrapInItemStack(whatToCraft, 1));
    }

    public void confirm(long amount, boolean craftMissingAmount, boolean autoStart) {
        if (!isServerSide()) {
            InitNetwork.sendToServer(new ConfirmAutoCraftPacket(this.windowId, amount, craftMissingAmount, autoStart));
            return;
        }

        if (amount > 0) confirm(new CraftingDemand(amount, craftMissingAmount), autoStart, CraftingRoute.OPEN);
    }

    @Nullable
    public IGridNode getRequestNode() {
        IActionHost host = getActionHost();
        return host == null ? null : host.getActionableNode();
    }

    public long resolveDemand(CraftingDemand demand) {
        var node = getRequestNode();
        if (whatToCraft == null || node == null || node.grid() == null) return 0;
        return demand.required(demand.fillTo()
            ? node.grid().getStorageService().getCachedInventory().get(whatToCraft) : 0);
    }

    public void confirm(CraftingDemand demand, boolean autoStart, CraftingRoute route) {
        if (!isServerSide() || whatToCraft == null) return;
        long amount = resolveDemand(demand);
        GuiHostLocator locator = getLocator();
        if (locator != null) {
            EntityPlayer player = getPlayer();
            if (player instanceof EntityPlayerMP serverPlayer) {
                if (amount > 0) {
                    SwitchGuisPacket.openSubGui(serverPlayer, locator, GuiIds.GuiKey.CRAFT_CONFIRM,
                        getReturnToContainerOverride());

                    if (serverPlayer.openContainer instanceof ContainerCraftConfirm container) {
                        container.setAutoStart(autoStart);
                        container.planJob(this.whatToCraft, amount, CalculationStrategy.REPORT_MISSING_ITEMS, route,
                            demand.quantity() - amount);
                        container.detectAndSendChanges();
                    }
                } else {
                    this.host.returnToMainContainer(serverPlayer, this);
                }
            }
        }
    }

    @Nullable
    public GenericStack getWhatToCraft() {
        return isServerSide() && whatToCraft != null ? new GenericStack(whatToCraft, 1)
            : GenericStack.unwrapItemStack(this.craftingItem.getDisplayStack());
    }

    public long getInitialAmount() {
        return this.initialAmount;
    }
}
