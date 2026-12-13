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

package ae2.parts.automation;

import ae2.api.behaviors.StackExportStrategy;
import ae2.api.behaviors.StackTransferContext;
import ae2.api.config.Actionable;
import ae2.api.config.SchedulingMode;
import ae2.api.config.Setting;
import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.ICraftingForceStartRequester;
import ae2.api.networking.crafting.ICraftingLink;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingRequester;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.storage.IStorageService;
import ae2.api.parts.IPartCollisionHelper;
import ae2.api.parts.IPartItem;
import ae2.api.parts.IPartModel;
import ae2.api.stacks.AEKey;
import ae2.api.util.IConfigManager;
import ae2.api.util.IConfigManagerBuilder;
import ae2.container.GuiIds;
import ae2.core.AppEng;
import ae2.core.definitions.AEItems;
import ae2.core.settings.TickRates;
import ae2.helpers.InterfaceLogic;
import ae2.helpers.MultiCraftingTracker;
import ae2.items.parts.PartModels;
import ae2.parts.PartModel;
import ae2.util.prioritylist.DefaultPriorityList;
import com.google.common.collect.ImmutableSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Generalized base class for export buses that move stacks from network storage to an adjacent block using a non-AE
 * API.
 */
public class ExportBusPart extends IOBusPart implements ICraftingForceStartRequester {
    public static final ResourceLocation MODEL_BASE = AppEng.makeId("part/export_bus_base");
    @PartModels
    public static final IPartModel MODELS_OFF = new PartModel(MODEL_BASE,
        AppEng.makeId("part/export_bus_off"));
    @PartModels
    public static final IPartModel MODELS_ON = new PartModel(MODEL_BASE,
        AppEng.makeId("part/export_bus_on"));
    @PartModels
    public static final IPartModel MODELS_HAS_CHANNEL = new PartModel(MODEL_BASE,
        AppEng.makeId("part/export_bus_has_channel"));
    private static final StackExportStrategy NOOP_EXPORT_STRATEGY = new StackExportStrategy() {
        @Override
        public long transfer(StackTransferContext context, AEKey what, long maxAmount) {
            return 0;
        }

        @Override
        public long push(AEKey what, long maxAmount, Actionable mode) {
            return 0;
        }
    };
    private final MultiCraftingTracker craftingTracker;
    private final ObjectArrayList<AEKey> fuzzyExportCandidates = new ObjectArrayList<>();
    private int nextSlot = 0;
    @Nullable
    private StackExportStrategy exportStrategy;

    public ExportBusPart(IPartItem<?> partItem) {
        super(TickRates.ExportBus, StackWorldBehaviors.withExportStrategy(), partItem);
        this.craftingTracker = new MultiCraftingTracker(this, getConfig().size());
        getMainNode().addService(ICraftingRequester.class, this);
    }

    @Override
    protected void registerSettings(IConfigManagerBuilder builder) {
        super.registerSettings(builder);
        builder.registerSetting(Settings.CRAFT_ONLY, YesNo.NO);
        builder.registerSetting(Settings.SCHEDULING_MODE, SchedulingMode.DEFAULT);
    }

    @Override
    protected void onConfigOrUpgradesChanged() {
        if (this.craftingTracker != null) {
            this.craftingTracker.cancelCalculations();
        }
    }

    @Override
    protected void onSettingChanged(IConfigManager manager, Setting<?> setting) {
        this.onConfigOrUpgradesChanged();
        super.onSettingChanged(manager, setting);
    }

    @Override
    public void readFromNBT(NBTTagCompound extra) {
        this.craftingTracker.readConfiguration(() -> this.readConfigurationTag(extra));
    }

    private void readConfigurationTag(NBTTagCompound extra) {
        super.readFromNBT(extra);
        this.craftingTracker.readFromNBT(extra);
        this.nextSlot = extra.getInteger("nextSlot");
    }

    @Override
    public void writeToNBT(NBTTagCompound extra) {
        super.writeToNBT(extra);
        this.craftingTracker.writeToNBT(extra);
        extra.setInteger("nextSlot", this.nextSlot);
    }

    protected final StackExportStrategy getExportStrategy() {
        if (exportStrategy == null) {
            var self = this.getHost().getTileEntity();
            var side = getSide();
            if (side == null) {
                return NOOP_EXPORT_STRATEGY;
            }
            var fromPos = self.getPos().offset(side);
            var fromSide = side.getOpposite();
            exportStrategy = StackWorldBehaviors.createExportFacade((WorldServer) getLevel(), fromPos, fromSide);
        }
        return exportStrategy;
    }

    @Override
    protected boolean doBusWork(IGrid grid) {
        var storageService = grid.getStorageService();
        var cg = grid.getCraftingService();
        var fzMode = this.getConfigManager().getSetting(Settings.FUZZY_MODE);
        var schedulingMode = this.getConfigManager().getSetting(Settings.SCHEDULING_MODE);

        var context = createTransferContext(storageService, grid.getEnergyService());

        int x;
        for (x = 0; x < this.availableSlots() && context.hasOperationsLeft(); x++) {
            final int slotToExport = this.getStartingSlot(schedulingMode, x);
            var what = getConfig().getKey(slotToExport);

            if (what == null) {
                continue;
            }

            if (this.craftOnly()) {
                attemptCrafting(context, cg, slotToExport, what);
                continue;
            }

            var before = context.getOperationsRemaining();

            if (isUpgradedWith(AEItems.FUZZY_CARD)) {
                // Transfers can mutate storage or re-enter the bus. Keep each call's keys in its own range.
                int start = this.fuzzyExportCandidates.size();
                try {
                    storageService.getCachedInventory().forEachFuzzy(what, fzMode,
                        (key, amount) -> this.fuzzyExportCandidates.add(key));
                    Object[] candidates = this.fuzzyExportCandidates.elements();
                    for (int i = start, end = this.fuzzyExportCandidates.size(); i < end; i++) {
                        var fuzzyWhat = (AEKey) candidates[i];
                        // The max amount exported is scaled by the key-space's transfer factor (think millibuckets vs.
                        // items)
                        var transferFactory = fuzzyWhat.getAmountPerOperation();
                        long amount = (long) context.getOperationsRemaining() * transferFactory;
                        amount = getExportStrategy().transfer(context, fuzzyWhat, amount);
                        context.reduceOperationsRemaining(Math.max(1, amount / transferFactory));
                        if (!context.hasOperationsLeft()) {
                            break;
                        }
                    }
                } finally {
                    this.fuzzyExportCandidates.size(start);
                }
            } else {
                // The max amount exported is scaled by the key-space's transfer factor (think millibuckets vs. items)
                var transferFactor = what.getAmountPerOperation();
                long amount = (long) context.getOperationsRemaining() * transferFactor;
                amount = getExportStrategy().transfer(context, what, amount);
                if (amount > 0) {
                    context.reduceOperationsRemaining(Math.max(1, amount / transferFactor));
                }
            }

            if (before == context.getOperationsRemaining() && this.isCraftingEnabled()) {
                attemptCrafting(context, cg, slotToExport, what);
            }
        }

        // Round-robin should only advance if something was actually exported
        if (context.hasDoneWork()) {
            this.updateSchedulingMode(schedulingMode, x);
        }

        return context.hasDoneWork();
    }

    protected void attemptCrafting(StackTransferContext context, ICraftingService cg, int slotToExport, AEKey what) {
        // don't bother crafting / checking or result, if target cannot accept at least 1 of requested item
        var maxAmount = context.getOperationsRemaining() * what.getAmountPerOperation();
        var amount = getExportStrategy().push(what, maxAmount, Actionable.SIMULATE);
        if (amount > 0) {
            requestCrafting(cg, slotToExport, what, amount);
            context.reduceOperationsRemaining(Math.max(1, amount / what.getAmountPerOperation()));
        }
    }

    protected final void requestCrafting(ICraftingService cg, int configSlot, AEKey what, long amount) {
        this.craftingTracker.handleCrafting(configSlot, what, amount,
            this.getTileEntity().getWorld(), cg, this.source);
    }

    @Override
    public long insertCraftedItems(ICraftingLink link, AEKey what, long amount, Actionable mode) {
        if (this.craftingTracker.getSlot(link) < 0) {
            return 0;
        }
        var grid = getMainNode().getGrid();
        if (grid != null && getMainNode().isActive()) {
            return getExportStrategy().push(what, amount, mode);
        }

        return 0;
    }

    @NotNull
    protected StackTransferContext createTransferContext(IStorageService storageService, IEnergyService energyService) {
        return new StackTransferContextImpl(
            storageService,
            energyService,
            this.source,
            getOperationsPerTick(),
            DefaultPriorityList.INSTANCE);
    }

    @Override
    public void jobStateChange(ICraftingLink link) {
        this.craftingTracker.jobStateChange(link);
    }

    @Override
    public ImmutableSet<ICraftingLink> getRequestedJobs() {
        return this.craftingTracker.getRequestedJobs();
    }

    @Override
    public void removeFromWorld() {
        this.craftingTracker.suspendCalculations();
        super.removeFromWorld();
    }

    @Override
    public void addToWorld() {
        long generation = this.craftingTracker.suspendCalculations();
        super.addToWorld();
        this.craftingTracker.resumeCalculations(generation);
    }

    @Override
    public boolean canForceStartCrafting(ICraftingPlan plan) {
        return InterfaceLogic.isForceStartCraftingEnabled(this.getUpgrades());
    }

    protected int getStartingSlot(SchedulingMode schedulingMode, int x) {
        if (schedulingMode == SchedulingMode.RANDOM) {
            return getLevel().rand.nextInt(this.availableSlots());
        }

        if (schedulingMode == SchedulingMode.ROUNDROBIN) {
            return (this.nextSlot + x) % this.availableSlots();
        }

        return x;
    }

    protected void updateSchedulingMode(SchedulingMode schedulingMode, int x) {
        if (schedulingMode == SchedulingMode.ROUNDROBIN) {
            this.nextSlot = (this.nextSlot + x) % this.availableSlots();
        }
    }

    protected boolean craftOnly() {
        return isCraftingEnabled() && this.getConfigManager().getSetting(Settings.CRAFT_ONLY) == YesNo.YES;
    }

    protected boolean isCraftingEnabled() {
        return isUpgradedWith(AEItems.CRAFTING_CARD);
    }

    @Override
    protected GuiIds.GuiKey getGuiKey() {
        return GuiIds.GuiKey.EXPORT_BUS;
    }

    @Override
    public void getBoxes(IPartCollisionHelper bch) {
        bch.addBox(4, 4, 12, 12, 12, 14);
        bch.addBox(5, 5, 14, 11, 11, 15);
        bch.addBox(6, 6, 15, 10, 10, 16);
        bch.addBox(6, 6, 11, 10, 10, 12);
    }

    @Override
    public IPartModel getStaticModels() {
        if (this.isActive() && this.isPowered()) {
            return MODELS_HAS_CHANNEL;
        } else if (this.isPowered()) {
            return MODELS_ON;
        } else {
            return MODELS_OFF;
        }
    }
}
