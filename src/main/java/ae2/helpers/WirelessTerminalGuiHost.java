/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2015, AlgorithmX2, All rights reserved.
 */
package ae2.helpers;

import ae2.api.cellterminal.CellTerminalContainerHost;
import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.features.Locatables;
import ae2.api.implementations.blockentities.IViewCellStorage;
import ae2.api.implementations.blockentities.IWirelessAccessPoint;
import ae2.api.implementations.guiobjects.IPortableTerminal;
import ae2.api.implementations.guiobjects.ItemGuiHost;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.security.IActionHost;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEKey;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.MEStorage;
import ae2.api.storage.StorageHelper;
import ae2.api.storage.SupplierStorage;
import ae2.api.util.IConfigManager;
import ae2.api.util.KeyTypeSelection;
import ae2.api.util.KeyTypeSelectionHost;
import ae2.cellterminal.internal.CellTerminalTempCells;
import ae2.container.ISubGui;
import ae2.core.AEConfig;
import ae2.core.definitions.AEItems;
import ae2.core.gui.locator.ItemGuiHostLocator;
import ae2.core.localization.GuiText;
import ae2.core.localization.PlayerMessages;
import ae2.items.contents.StackDependentSupplier;
import ae2.items.tools.powered.WirelessTerminalItem;
import ae2.items.tools.powered.WirelessTerminals;
import ae2.me.cluster.implementations.QuantumCluster;
import ae2.me.helpers.PlayerSource;
import ae2.me.storage.NullInventory;
import ae2.tile.networking.TileWirelessAccessPoint;
import ae2.tile.qnb.TileQuantumBridge;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.InternalInventoryHost;
import ae2.util.inv.SupplierInternalInventory;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagLong;
import net.minecraft.util.text.ITextComponent;
import org.apache.commons.lang3.mutable.MutableObject;
import org.jetbrains.annotations.Nullable;

import java.util.function.BiConsumer;

public class WirelessTerminalGuiHost<T extends WirelessTerminalItem> extends ItemGuiHost<T>
    implements IPortableTerminal, IActionHost, KeyTypeSelectionHost, IViewCellStorage, InternalInventoryHost,
    CellTerminalContainerHost {

    private static final String ENTANGLED_SINGULARITY_ID = "entangled_singularity_id";
    private static final double QUANTUM_BRIDGE_DRAIN_PER_TICK = 22.5;
    private static final long ACTION_CONNECTION_REFRESH_TICKS = 1;

    private final BiConsumer<EntityPlayer, ISubGui> returnToMainContainer;
    private final WirelessTerminalItem terminalItem;
    private final MEStorage storage;
    private final SupplierInternalInventory<InternalInventory> viewCellStorage;
    private final SupplierInternalInventory<InternalInventory> tempCellStorage;
    private final SupplierInternalInventory<InternalInventory> singularityStorage;
    private final StackDependentSupplier<WirelessTerminalMagnetHost> magnetHost;
    protected double currentDistanceFromGrid = Double.MAX_VALUE;
    protected double currentRemainingRange = Double.MIN_VALUE;
    @Nullable
    private IWirelessAccessPoint currentAccessPoint;
    private ItemStack connectionStack;
    private long lastConnectionUpdate = Long.MIN_VALUE;
    private long lastLinkStatusUpdate = Long.MIN_VALUE;
    private double lastConnectionX;
    private double lastConnectionY;
    private double lastConnectionZ;
    @Nullable
    private IActionHost currentQuantumBridge;
    private boolean currentQuantumBridgeUnpowered;
    private ILinkStatus quantumLinkStatus = ILinkStatus.ofDisconnected();
    private ILinkStatus linkStatus = ILinkStatus.ofDisconnected();

    public WirelessTerminalGuiHost(T item, EntityPlayer player, ItemGuiHostLocator locator,
                                   BiConsumer<EntityPlayer, ISubGui> returnToMainContainer) {
        this(item, item, player, locator, returnToMainContainer);
    }

    public WirelessTerminalGuiHost(T stackItem, WirelessTerminalItem terminalItem, EntityPlayer player,
                                   ItemGuiHostLocator locator,
                                   BiConsumer<EntityPlayer, ISubGui> returnToMainContainer) {
        super(stackItem, player, locator);
        this.returnToMainContainer = returnToMainContainer;
        this.terminalItem = terminalItem;
        this.storage = new SupplierStorage(new StackDependentSupplier<>(this::getItemStack, this::getStorageFromStack));
        this.viewCellStorage = new SupplierInternalInventory<>(
            new StackDependentSupplier<>(this::getItemStack, stack -> createViewCellStorage(player, stack, terminalItem)));
        this.tempCellStorage = new SupplierInternalInventory<>(
            new StackDependentSupplier<>(this::getItemStack, stack -> createTempCellStorage(player, stack, terminalItem)));
        this.singularityStorage = new SupplierInternalInventory<>(
            new StackDependentSupplier<>(this::getItemStack, stack -> createSingularityStorage(player, stack)));
        this.magnetHost = new StackDependentSupplier<>(
            this::getItemStack, stack -> new WirelessTerminalMagnetHost(stack, terminalItem));
        updateConnectedAccessPoint();
        updateLinkStatus();
    }

    private static InternalInventory createViewCellStorage(EntityPlayer player, ItemStack stack,
                                                           WirelessTerminalItem terminal) {
        var viewCellStorage = new AppEngInternalInventory(new InternalInventoryHost() {
            @Override
            public void saveChangedInventory(AppEngInternalInventory inv) {
                inv.writeToNBT(WirelessTerminals.getTerminalData(stack, terminal), WirelessTerminals.TAG_VIEW_CELLS);
            }

            @Override
            public boolean isClientSide() {
                return player.world.isRemote;
            }
        }, 5);
        NBTTagCompound tag = WirelessTerminals.getExistingTerminalData(stack, terminal);
        if (tag != null) {
            viewCellStorage.readFromNBT(tag, WirelessTerminals.TAG_VIEW_CELLS);
        }
        return viewCellStorage;
    }

    private static InternalInventory createTempCellStorage(EntityPlayer player, ItemStack stack,
                                                           WirelessTerminalItem terminal) {
        var tempCellStorage = new AppEngInternalInventory(new InternalInventoryHost() {
            @Override
            public void saveChangedInventory(AppEngInternalInventory inv) {
                inv.writeToNBT(WirelessTerminals.getTerminalData(stack, terminal), WirelessTerminals.TAG_TEMP_CELLS);
            }

            @Override
            public boolean isClientSide() {
                return player.world.isRemote;
            }
        }, CellTerminalTempCells.SLOT_COUNT, 1);
        NBTTagCompound tag = WirelessTerminals.getExistingTerminalData(stack, terminal);
        if (tag != null) {
            tempCellStorage.readFromNBT(tag, WirelessTerminals.TAG_TEMP_CELLS);
        }
        return tempCellStorage;
    }

    private static InternalInventory createSingularityStorage(EntityPlayer player, ItemStack stack) {
        var singularityStorage = new AppEngInternalInventory(new InternalInventoryHost() {
            @Override
            public void saveChangedInventory(AppEngInternalInventory inv) {
                NBTTagCompound tag = WirelessTerminals.getOrCreateTag(stack);
                ItemStack singularity = inv.getStackInSlot(0);
                if (singularity.isEmpty()) {
                    tag.removeTag(WirelessTerminals.TAG_SINGULARITY);
                } else {
                    tag.setTag(WirelessTerminals.TAG_SINGULARITY, singularity.serializeNBT());
                }
            }

            @Override
            public boolean isClientSide() {
                return player.world.isRemote;
            }
        }, 1, 1);

        NBTTagCompound tag = stack.getTagCompound();
        if (tag != null && tag.hasKey(WirelessTerminals.TAG_SINGULARITY, 10)) {
            singularityStorage.setItemDirect(0,
                new ItemStack(tag.getCompoundTag(WirelessTerminals.TAG_SINGULARITY)));
        }
        return singularityStorage;
    }

    private static long getEntangledSingularityFrequency(ItemStack singularity) {
        if (!singularity.hasTagCompound()) {
            return 0;
        }
        NBTTagCompound compound = singularity.getTagCompound();
        if (compound == null) {
            return 0;
        }
        NBTBase tag = compound.getTag(ENTANGLED_SINGULARITY_ID);
        return tag instanceof NBTTagLong frequency ? frequency.getLong() : 0;
    }

    @Override
    public ILinkStatus getLinkStatus() {
        return linkStatus;
    }

    public final WirelessTerminalItem getTerminalItem() {
        return this.terminalItem;
    }

    @Nullable
    private MEStorage getStorageFromStack(ItemStack stack) {
        if (this.connectionStack != stack) {
            updateConnectedAccessPoint();
        }
        IGridNode node = getActionableNode();
        if (node != null && node.isActive()) {
            return node.grid().getStorageService().getInventory();
        }
        return NullInventory.of();
    }

    @Override
    public MEStorage getInventory() {
        return this.storage;
    }

    @Nullable
    @Override
    public IStorageService getGridStorageService() {
        if (!this.linkStatus.connected()) {
            return null;
        }
        IGridNode node = getActionableNode();
        return node != null && node.isActive() ? node.grid().getStorageService() : null;
    }

    @Override
    public double extractAEPower(double amt, Actionable mode, PowerMultiplier usePowerMultiplier) {
        final double extracted = Math.min(amt, getItem().getAECurrentPower(getItemStack()));
        if (mode == Actionable.SIMULATE) {
            return extracted;
        }
        return getItem().usePower(getPlayer(), extracted, getItemStack()) ? extracted : 0;
    }

    @Override
    public IConfigManager getConfigManager() {
        return getItem().getConfigManager(this::getItemStack);
    }

    @Override
    public KeyTypeSelection getKeyTypeSelection() {
        return KeyTypeSelection.forStack(getItemStack(), ignored -> true);
    }

    @Override
    public InternalInventory getViewCellStorage() {
        return this.viewCellStorage;
    }

    @Override
    public InternalInventory getTempCellStorage() {
        return this.tempCellStorage;
    }

    @Override
    public NBTTagCompound loadCellTerminalSubnetLedgerTag() {
        NBTTagCompound tag = WirelessTerminals.getExistingTerminalData(getItemStack(), this.terminalItem);
        return tag == null
            ? new NBTTagCompound()
            : tag.getCompoundTag(WirelessTerminals.TAG_CELL_TERMINAL_SUBNETS).copy();
    }

    @Override
    public void saveCellTerminalSubnetLedgerTag(NBTTagCompound tag) {
        WirelessTerminals.getTerminalData(getItemStack(), this.terminalItem)
                         .setTag(WirelessTerminals.TAG_CELL_TERMINAL_SUBNETS, tag.copy());
    }

    @Nullable
    private IGrid getLinkedGrid(ItemStack stack) {
        return getItem().getLinkedGrid(stack, this.terminalItem, getPlayer().world, null);
    }

    public InternalInventory getSingularityStorage() {
        return this.singularityStorage;
    }

    public WirelessTerminalMagnetHost getMagnetHost() {
        return this.magnetHost.get();
    }

    @Override
    public IGridNode getActionableNode() {
        if (this.currentAccessPoint != null) {
            return this.currentAccessPoint.getActionableNode();
        }
        if (this.currentQuantumBridge != null
            && (this.quantumLinkStatus.connected() || this.currentQuantumBridgeUnpowered)) {
            return this.currentQuantumBridge.getActionableNode();
        }
        return null;
    }

    @Override
    public IGridNode getGridNode() {
        return getActionableNode();
    }

    protected AccessPointSignal getAccessPointSignal(IWirelessAccessPoint wap) {
        double rangeLimit = wap.getRange();
        rangeLimit *= rangeLimit;

        var dc = wap.getLocation();
        if (dc.level() == this.getPlayer().world) {
            var offX = dc.pos().getX() - this.getPlayer().posX;
            var offY = dc.pos().getY() - this.getPlayer().posY;
            var offZ = dc.pos().getZ() - this.getPlayer().posZ;
            double r = offX * offX + offY * offY + offZ * offZ;
            if (r < rangeLimit && wap.isActive()) {
                return new AccessPointSignal(r, rangeLimit - r);
            }
        }

        return new AccessPointSignal(Double.MAX_VALUE, Double.MIN_VALUE);
    }

    public final void refreshConnectionState() {
        long time = this.getPlayer().world.getTotalWorldTime();
        updateConnectedAccessPoint();
        if (this.lastLinkStatusUpdate != time) {
            updateLinkStatus();
            this.lastLinkStatusUpdate = time;
        }
    }

    @Override
    public void tick() {
        long time = this.getPlayer().world.getTotalWorldTime();
        updateConnectedAccessPoint();
        consumeIdlePower(Actionable.MODULATE);
        if (this.lastLinkStatusUpdate != time) {
            updateLinkStatus();
            this.lastLinkStatusUpdate = time;
        }
    }

    protected void updateConnectedAccessPoint() {
        ItemStack stack = getItemStack();
        long time = this.getPlayer().world.getTotalWorldTime();
        double x = this.getPlayer().posX;
        double y = this.getPlayer().posY;
        double z = this.getPlayer().posZ;
        if (this.connectionStack == stack
            && time - this.lastConnectionUpdate < ACTION_CONNECTION_REFRESH_TICKS
            && Double.compare(this.lastConnectionX, x) == 0
            && Double.compare(this.lastConnectionY, y) == 0
            && Double.compare(this.lastConnectionZ, z) == 0) {
            return;
        }

        this.connectionStack = stack;
        this.lastConnectionUpdate = time;
        this.lastConnectionX = x;
        this.lastConnectionY = y;
        this.lastConnectionZ = z;
        this.currentAccessPoint = null;
        this.currentQuantumBridge = null;
        this.currentQuantumBridgeUnpowered = false;
        this.currentDistanceFromGrid = Double.MAX_VALUE;
        this.currentRemainingRange = Double.MIN_VALUE;

        var targetGrid = getLinkedGrid(stack);
        if (targetGrid != null) {
            IWirelessAccessPoint bestWap = null;
            double bestSqDistance = Double.MAX_VALUE;
            double bestSqRemainingRange = Double.MIN_VALUE;

            for (var wap : targetGrid.getMachines(TileWirelessAccessPoint.class)) {
                var signal = getAccessPointSignal(wap);
                if (signal.distanceSquared < bestSqDistance) {
                    bestSqDistance = signal.distanceSquared;
                    bestWap = wap;
                }
                if (signal.remainingRangeSquared > bestSqRemainingRange) {
                    bestSqRemainingRange = signal.remainingRangeSquared;
                }
            }

            this.currentAccessPoint = bestWap;
            this.currentDistanceFromGrid = Math.sqrt(bestSqDistance);
            this.currentRemainingRange = Math.sqrt(bestSqRemainingRange);
        }

        this.quantumLinkStatus = updateQuantumBridge(targetGrid);
    }

    protected void updateLinkStatus() {
        if (!consumeIdlePower(Actionable.SIMULATE)) {
            this.linkStatus = ILinkStatus.ofDisconnected(GuiText.OutOfPower.text());
        } else if (currentAccessPoint != null) {
            this.linkStatus = ILinkStatus.ofConnected();
        } else if (this.quantumLinkStatus.connected()
            || this.quantumLinkStatus.statusDescription() != null) {
            this.linkStatus = this.quantumLinkStatus;
        } else {
            MutableObject<ITextComponent> errorHolder = new MutableObject<>();
            if (getItem().getLinkedGrid(getItemStack(), this.terminalItem, getPlayer().world, errorHolder::setValue) == null) {
                this.linkStatus = ILinkStatus.ofDisconnected(errorHolder.get());
            } else {
                this.linkStatus = ILinkStatus.ofDisconnected(PlayerMessages.OutOfRange.text());
            }
        }
    }

    @Override
    protected double getPowerDrainPerTick() {
        if (currentAccessPoint != null && currentDistanceFromGrid < Double.MAX_VALUE) {
            return AEConfig.instance().wireless_getDrainRate(currentDistanceFromGrid);
        }
        if (this.quantumLinkStatus.connected() || this.currentQuantumBridgeUnpowered) {
            return QUANTUM_BRIDGE_DRAIN_PER_TICK;
        }
        return 0.0;
    }

    @Override
    public void returnToMainContainer(EntityPlayer player, ISubGui subGui) {
        returnToMainContainer.accept(player, subGui);
    }

    @Override
    public ItemStack getMainContainerIcon() {
        return getItemStack();
    }

    @Override
    public boolean consumeIdlePower(Actionable action) {
        if (action == Actionable.SIMULATE) {
            rechargeFromQuantumBridge();
        }
        boolean success = super.consumeIdlePower(action);
        if (action == Actionable.SIMULATE) {
            rechargeFromQuantumBridge();
        }
        return success;
    }

    @Override
    public long insert(EntityPlayer player, AEKey what, long amount, Actionable mode) {
        if (isClientSide()) {
            return 0;
        }
        if (getLinkStatus().connected()) {
            return StorageHelper.poweredInsert(this, getInventory(), what, amount, new PlayerSource(player), mode);
        } else {
            var statusText = getLinkStatus().statusDescription();
            if (statusText != null && !mode.isSimulate()) {
                player.sendStatusMessage(statusText, false);
            }
            return 0;
        }
    }

    @Override
    public void saveChangedInventory(AppEngInternalInventory inv) {
    }

    @Override
    public String getCloseHotkey() {
        return this.terminalItem.getWirelessTerminalDefinition().hotkeyName();
    }

    private ILinkStatus updateQuantumBridge(@Nullable IGrid targetGrid) {
        if (!getUpgrades().isInstalled(AEItems.QUANTUM_BRIDGE_CARD.item())) {
            return ILinkStatus.ofDisconnected();
        }

        ItemStack singularity = this.singularityStorage.getStackInSlot(0);
        if (singularity.isEmpty() || !TileQuantumBridge.isValidEntangledSingularity(singularity)) {
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalNoSingularity.text());
        }

        long frequency = getEntangledSingularityFrequency(singularity);
        if (frequency == 0) {
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalNoSingularity.text());
        }

        IActionHost quantumBridge = findQuantumBridge(frequency);
        if (quantumBridge == null) {
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalBridgeMissing.text());
        }

        IGridNode node = quantumBridge.getActionableNode();
        if (node == null || !node.isActive()) {
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalBridgeMissing.text());
        }

        IGrid quantumGrid = node.grid();
        if (targetGrid != null && quantumGrid != targetGrid) {
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalDifferentNetwork.text());
        }
        if (!quantumGrid.getEnergyService().isNetworkPowered()) {
            this.currentQuantumBridge = quantumBridge;
            this.currentQuantumBridgeUnpowered = true;
            return ILinkStatus.ofDisconnected(GuiText.WirelessTerminalBridgeUnpowered.text());
        }

        this.currentQuantumBridge = quantumBridge;
        this.currentQuantumBridgeUnpowered = false;
        return ILinkStatus.ofConnected();
    }

    @Nullable
    private IActionHost findQuantumBridge(long frequency) {
        if (isCurrentQuantumBridgeValid(frequency)) {
            return this.currentQuantumBridge;
        }

        IActionHost quantumBridge = Locatables.quantumNetworkBridges().get(getPlayer().world, frequency);
        if (quantumBridge == null) {
            quantumBridge = Locatables.quantumNetworkBridges().get(getPlayer().world, -frequency);
        }
        return quantumBridge;
    }

    private boolean isCurrentQuantumBridgeValid(long frequency) {
        if (this.currentQuantumBridge == null) {
            return false;
        }
        if (this.currentQuantumBridge instanceof QuantumCluster quantumCluster) {
            TileQuantumBridge center = quantumCluster.getCenter();
            return center != null
                && (center.getQEFrequency() == frequency || center.getQEFrequency() == -frequency);
        }
        IGridNode node = this.currentQuantumBridge.getActionableNode();
        return node != null && node.isActive();
    }

    private void rechargeFromQuantumBridge() {
        if (!this.quantumLinkStatus.connected() && !this.currentQuantumBridgeUnpowered) {
            return;
        }

        IGridNode node = getActionableNode();
        if (node == null || !node.isActive()) {
            return;
        }

        ItemStack stack = getItemStack();
        double missing = getItem().getAEMaxPower(stack) - getItem().getAECurrentPower(stack);
        if (missing <= 0) {
            return;
        }

        var energyService = node.grid().getEnergyService();
        double safePower = energyService.getStoredPower() - energyService.getMaxStoredPower() / 2;
        if (safePower <= 0) {
            return;
        }

        double extracted = energyService.extractAEPower(Math.min(missing, safePower), Actionable.MODULATE,
            PowerMultiplier.ONE);
        getItem().injectAEPower(stack, extracted, Actionable.MODULATE);
    }

    protected static final class AccessPointSignal {
        final double distanceSquared;
        final double remainingRangeSquared;

        AccessPointSignal(double distanceSquared, double remainingRangeSquared) {
            this.distanceSquared = distanceSquared;
            this.remainingRangeSquared = remainingRangeSquared;
        }
    }
}
