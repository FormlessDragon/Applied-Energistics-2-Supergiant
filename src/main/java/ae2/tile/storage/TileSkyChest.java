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
package ae2.tile.storage;

import ae2.api.inventories.InternalInventory;
import ae2.tile.AEBaseInvTile;
import ae2.tile.ClientTickingTile;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.filter.IAEItemFilter;
import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.SoundEvents;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.SoundCategory;
import org.jetbrains.annotations.ApiStatus;

import java.util.List;

public class TileSkyChest extends AEBaseInvTile implements ClientTickingTile {
    private final ChestInventory inv = new ChestInventory();

    private int numPlayersUsing;
    private long lastEvent;
    private float lidAngle;
    private float prevLidAngle;

    @Override
    protected void writeToStream(ByteBuf data) {
        super.writeToStream(data);
        data.writeBoolean(this.numPlayersUsing > 0);
    }

    @Override
    protected boolean readFromStream(ByteBuf data) {
        boolean changed = super.readFromStream(data);
        int wasOpen = this.numPlayersUsing;
        this.numPlayersUsing = data.readBoolean() ? 1 : 0;
        if (wasOpen != this.numPlayersUsing) {
            this.lastEvent = System.currentTimeMillis();
            changed = true;
        }
        return changed;
    }

    @Override
    public InternalInventory getInternalInventory() {
        return this.inv;
    }

    /** A live viewer retains the old inventory instance and must close it before the chest can move. */
    @ApiStatus.Internal
    public final boolean isIdleForSpatialMove() {
        return this.numPlayersUsing == 0;
    }

    public void openInventory(EntityPlayer player) {
        if (isNativeSpatialLocked()) return;
        if (!player.isSpectator()) {
            this.numPlayersUsing++;
            this.world.addBlockEvent(this.pos, this.getBlockType(), 1, this.numPlayersUsing);
            if (this.numPlayersUsing == 1) {
                this.world.playSound(player, this.pos.getX() + 0.5D, this.pos.getY() + 0.5D, this.pos.getZ() + 0.5D,
                    SoundEvents.BLOCK_CHEST_OPEN, SoundCategory.BLOCKS, 0.5F,
                    this.world.rand.nextFloat() * 0.1F + 0.9F);
                markForUpdate();
            }
        }
    }

    public void closeInventory(EntityPlayer player) {
        if (isNativeSpatialLocked()) return;
        if (!player.isSpectator()) {
            this.numPlayersUsing--;
            this.world.addBlockEvent(this.pos, this.getBlockType(), 1, this.numPlayersUsing);

            if (this.numPlayersUsing < 0) {
                this.numPlayersUsing = 0;
            }

            if (this.numPlayersUsing == 0) {
                this.world.playSound(player, this.pos.getX() + 0.5D, this.pos.getY() + 0.5D, this.pos.getZ() + 0.5D,
                    SoundEvents.BLOCK_CHEST_CLOSE, SoundCategory.BLOCKS, 0.5F,
                    this.world.rand.nextFloat() * 0.1F + 0.9F);
                markForUpdate();
            }
        }
    }

    @Override
    public void clientTick() {
        this.prevLidAngle = this.lidAngle;
        if (this.numPlayersUsing == 0 && this.lidAngle > 0.0F || this.numPlayersUsing > 0 && this.lidAngle < 1.0F) {
            if (this.numPlayersUsing > 0) {
                this.lidAngle += 0.1F;
            } else {
                this.lidAngle -= 0.1F;
            }

            if (this.lidAngle > 1.0F) {
                this.lidAngle = 1.0F;
            }
            if (this.lidAngle < 0.0F) {
                this.lidAngle = 0.0F;
            }
        }
    }

    @Override
    public boolean receiveClientEvent(int id, int type) {
        if (id == 1) {
            if (isNativeSpatialLocked()) return false;
            this.numPlayersUsing = type;
            return true;
        }
        return super.receiveClientEvent(id, type);
    }

    public float getLidAngle() {
        return this.lidAngle;
    }

    public float getPrevLidAngle() {
        return this.prevLidAngle;
    }

    public long getLastEvent() {
        return this.lastEvent;
    }

    @Override
    public void addAdditionalDrops(List<ItemStack> drops) {
        if (!isNativeSpatialLocked()) super.addAdditionalDrops(drops);
    }

    @Override
    protected void detachNativeSpatialAliases() {
        inv.detachStacks();
    }

    @Override
    protected void discardRetiredNativeSpatialContents() {
        inv.discardStacks();
    }

    private final class ChestInventory extends AppEngInternalInventory {
        private ChestInventory() {
            super(TileSkyChest.this, 9 * 4);
        }

        private void detachStacks() {
            var detached = new ItemStack[size()];
            for (int i = 0; i < detached.length; i++) detached[i] = copyWithoutCapabilities(super.getStackInSlot(i));
            for (int i = 0; i < detached.length; i++) super.setItemDirect(i, detached[i]);
        }

        private void discardStacks() {
            for (int i = 0; i < size(); i++) super.setItemDirect(i, ItemStack.EMPTY);
        }

        private static ItemStack copyWithoutCapabilities(ItemStack stack) {
            if (stack.isEmpty()) return ItemStack.EMPTY;
            if (stack.capabilities != null) throw new IllegalStateException("Cannot detach a stack with Forge capabilities");
            // ItemStack.copy() initializes item and third-party capabilities even if the source has none.
            var copy = new ItemStack(stack.getItem(), (Object) null);
            copy.delegate = stack.delegate;
            copy.itemDamage = stack.itemDamage;
            copy.setCount(stack.getCount());
            copy.setAnimationsToGo(stack.getAnimationsToGo());
            if (stack.getTagCompound() != null) copy.setTagCompound(stack.getTagCompound().copy());
            return copy;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            if (isNativeSpatialRetired()) return ItemStack.EMPTY;
            var stack = super.getStackInSlot(slot);
            return isNativeSpatialLocked() ? copyWithoutCapabilities(stack) : stack;
        }

        @Override
        public void setItemDirect(int slot, ItemStack stack) {
            if (!isNativeSpatialLocked()) super.setItemDirect(slot, stack);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            return isNativeSpatialLocked() ? stack : super.insertItem(slot, stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return isNativeSpatialLocked() ? ItemStack.EMPTY : super.extractItem(slot, amount, simulate);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return !isNativeSpatialLocked() && super.isItemValid(slot, stack);
        }

        @Override
        protected void onContentsChanged(int slot) {
            if (!isNativeSpatialLocked()) super.onContentsChanged(slot);
        }

        @Override
        public void setFilter(IAEItemFilter filter) {
            if (!isNativeSpatialLocked()) super.setFilter(filter);
        }

        @Override
        public void setMaxStackSize(int slot, int size) {
            if (!isNativeSpatialLocked()) super.setMaxStackSize(slot, size);
        }

        @Override
        public void setEnableClientEvents(boolean enableClientEvents) {
            if (!isNativeSpatialLocked()) super.setEnableClientEvents(enableClientEvents);
        }

        @Override
        public void readFromNBT(NBTTagCompound data, String name) {
            if (!isNativeSpatialLocked()) super.readFromNBT(data, name);
        }

        @Override
        public void writeToNBT(NBTTagCompound data, String name) {
            super.writeToNBT(data, name);
            if (isNativeSpatialLocked() && data.hasKey(name)) data.setTag(name, data.getTag(name).copy());
        }
    }
}
