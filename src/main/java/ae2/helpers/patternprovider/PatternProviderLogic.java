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

package ae2.helpers.patternprovider;

import ae2.api.config.Actionable;
import ae2.api.config.BlockingMode;
import ae2.api.config.LockCraftingMode;
import ae2.api.config.PatternProviderBlockingType;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.config.PatternProviderOutputSideMode;
import ae2.api.config.Setting;
import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.IPatternDetails.IInput;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.implementations.blockentities.ICraftingMachine;
import ae2.api.implementations.blockentities.IPatternProviderBatchTarget;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.GridFlags;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridConnection;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IManagedGridNode;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.extensions.GridLogicContext;
import ae2.api.networking.extensions.GridLogicExtension;
import ae2.api.networking.extensions.GridLogicExtensions;
import ae2.api.networking.security.IActionHost;
import ae2.api.networking.security.IActionSource;
import ae2.api.networking.ticking.IGridTickable;
import ae2.api.networking.ticking.TickRateModulation;
import ae2.api.networking.ticking.TickingRequest;
import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.upgrades.IUpgradeInventory;
import ae2.api.upgrades.UpgradeInventories;
import ae2.api.upgrades.Upgrades;
import ae2.api.util.IConfigManager;
import ae2.core.AEConfig;
import ae2.core.AELog;
import ae2.core.definitions.AEItems;
import ae2.core.localization.GuiText;
import ae2.core.localization.PlayerMessages;
import ae2.core.settings.TickRates;
import ae2.helpers.InterfaceLogicHost;
import ae2.helpers.WirelessTerminalActions;
import ae2.helpers.patternprovider.PatternProviderMergeHelper.ExternalTarget;
import ae2.me.helpers.MachineSource;
import ae2.me.service.CraftingService;
import ae2.parts.p2p.PatternProviderP2PTunnelPart;
import ae2.parts.p2p.PatternProviderP2PTunnelPart.OutputRoute;
import ae2.parts.p2p.PatternProviderP2PTunnelPart.TunnelIdentity;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.InternalInventoryHost;
import ae2.util.inv.PlayerInternalInventory;
import ae2.util.inv.filter.IAEItemFilter;

import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2IntArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectArrayMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.Style;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.util.Constants;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

public class PatternProviderLogic implements InternalInventoryHost, ICraftingProvider {
    public static final String NBT_PATTERNS = "patterns";
    public static final String NBT_UNLOCK_EVENT = "unlockEvent";
    public static final String NBT_UNLOCK_STACK = "unlockStack";
    public static final String NBT_PRIORITY = "priority";
    public static final String NBT_SEND_LIST = "sendList";
    public static final String NBT_SEND_DIRECTION = "sendDirection";
    public static final String NBT_PENDING_SEND_LIST = "pendingSendList";
    public static final String NBT_RETURN_INV = "returnInv";
    private static final String NBT_PENDING_SEND_STACK = "stack";
    private static final String NBT_PENDING_SEND_OUTPUT = "outputTunnel";
    private static final String NBT_PENDING_SEND_DIRECT = "direct";
    private static final String NBT_PENDING_SEND_DIRECTION = "direction";
    private static final String MEMORY_CARD_SETTINGS = "settings";
    private static final String MEMORY_CARD_PRIORITY = "priority";
    private static final String MEMORY_CARD_PATTERNS = "patterns";

    private final PatternProviderLogicHost host;
    private final IManagedGridNode mainNode;
    private final IActionSource actionSource;
    private final IConfigManager configManager;
    private final PatternInventory patternInventory;
    private final InternalInventory terminalPatternInventory;
    private final IUpgradeInventory upgrades;
    private final List<GridLogicExtension> extensions;
    private final ObjectList<IPatternDetails> patterns = new ObjectArrayList<>();
    private List<IPatternDetails> availablePatterns = this.patterns;
    private final ObjectSet<AEItemKey> patternKeys = new ObjectOpenHashSet<>();
    private final ObjectSet<AEKey> patternInputs = new ObjectOpenHashSet<>();
    // Direct deliveries own a face. A tunnel delivery owns only its physical output, even if the
    // same output can be reached from a second input. Do not keep live tunnels or handlers here.
    private final PendingSend[] pendingDirect = new PendingSend[EnumFacing.VALUES.length];
    private int pendingDirectMask;
    @Nullable
    private Object2ObjectOpenHashMap<TunnelIdentity, PendingSend> pendingOutputs;
    private final PatternProviderReturnInventory returnInv;
    private final PatternProviderTargetCache[] targetCaches = new PatternProviderTargetCache[6];
    private long terminalContentsVersion;
    private int priority;
    private YesNo redstoneState = YesNo.UNDECIDED;
    private UnlockCraftingEvent unlockEvent;
    private GenericStack unlockStack;
    private int nextExternalSide;
    private boolean wasProviderActive;
    private boolean pushing;
    @Nullable
    private AEItemKey lastSuccessfulPattern;

    @SuppressWarnings("unused")
    public PatternProviderLogic(IManagedGridNode mainNode, PatternProviderLogicHost host) {
        this(mainNode, host, host.getMainContainerIcon().getItem(),
            PatternProviderCapacity.getMaxPatternSlots(AEConfig.instance().getPatternProviderExpansionCardLimit()));
    }

    @SuppressWarnings("unused")
    public PatternProviderLogic(IManagedGridNode mainNode, PatternProviderLogicHost host, int patternInventorySize) {
        this(mainNode, host, host.getMainContainerIcon().getItem(), patternInventorySize);
    }

    public PatternProviderLogic(IManagedGridNode mainNode, PatternProviderLogicHost host, Item machineType,
                                int patternInventorySize) {
        this.host = host;
        this.mainNode = mainNode
            .setFlags(GridFlags.REQUIRE_CHANNEL)
            .addService(IGridTickable.class, new Ticker())
            .addService(ICraftingProvider.class, this);
        TileEntity hostTile = host.getTileEntity();
        IActionHost actionHost = hostTile instanceof IActionHost ? (IActionHost) hostTile : mainNode::getNode;
        this.actionSource = new MachineSource(actionHost);
        this.configManager = IConfigManager.builder(this::configChanged)
                                           .registerSetting(Settings.BLOCKING_MODE, BlockingMode.NO)
                                           .registerSetting(Settings.PATTERN_PROVIDER_BLOCKING_TYPE,
                                               PatternProviderBlockingType.NORMAL)
                                           .registerSetting(Settings.PATTERN_PROVIDER_INSERTION_MODE,
                                               PatternProviderInsertionMode.DEFAULT)
                                           .registerSetting(Settings.PATTERN_PROVIDER_OUTPUT_SIDE_MODE,
                                               PatternProviderOutputSideMode.SINGLE_SIDE)
                                           .registerSetting(Settings.PATTERN_ACCESS_TERMINAL, YesNo.YES)
                                           .registerSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.NONE)
                                           .build();
        this.patternInventory = new PatternInventory(this, patternInventorySize, false,
            () -> host.getTileEntity().getWorld(), this::getGrid);
        this.terminalPatternInventory = this.patternInventory.new Active(
            this::getActivePatternSlots, () -> this.terminalContentsVersion);
        this.upgrades = new PatternProviderUpgradeInventory(machineType,
            UpgradeInventories.getMachineUpgradeSlots(machineType,
                1 + AEConfig.instance().getPatternProviderExpansionCardLimit()));
        this.returnInv = new PatternProviderReturnInventory(() -> {
            this.mainNode.ifPresent((grid, node) -> grid.getTickManager().alertDevice(node));
            this.host.saveChanges();
        });
        var extensionContext = new GridLogicContext(machineType, host, this.mainNode, this.actionSource,
            this.upgrades, hostTile, host::getTargets);
        this.extensions = GridLogicExtensions.create(extensionContext);
        GridLogicExtensions.initialize(this.extensions, extensionContext);
    }

    private static int countItem(InventoryPlayer inventory, ItemStack needle) {
        int total = 0;
        for (int i = 0, size = inventory.getSizeInventory(); i < size; i++) {
            ItemStack stack = inventory.getStackInSlot(i);
            if (!stack.isEmpty() && ItemStack.areItemsEqual(stack, needle)
                && ItemStack.areItemStackTagsEqual(stack, needle)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private static Map<String, String> readSettings(NBTTagCompound settings) {
        Object2ObjectMap<String, String> result = new Object2ObjectOpenHashMap<>();
        for (String key : settings.getKeySet()) {
            if (settings.hasKey(key, Constants.NBT.TAG_STRING)) {
                result.put(key, settings.getString(key));
            }
        }
        return result;
    }

    @Nullable
    private static EnumFacing readDirection(byte ordinal) {
        return ordinal >= 0 && ordinal < EnumFacing.VALUES.length ? EnumFacing.VALUES[ordinal] : null;
    }

    private static void returnToPlayer(EntityPlayer player, ItemStack stack) {
        if (stack.isEmpty()) {
            return;
        }
        ItemStack remainder = stack.copy();
        if (!player.inventory.addItemStackToInventory(remainder) && !remainder.isEmpty()) {
            AELog.warn("Failed to return %s after %s; dropping it at the player", remainder, "memory card pattern restore");
            player.dropItem(remainder, false);
        }
    }

    @Nullable
    private static PatternContainerGroup getAdjacentTerminalGroup(World level, BlockPos pos, EnumFacing side) {
        TileEntity adjacent = level.getTileEntity(pos);
        if (adjacent instanceof IPartHost partHost) {
            IPart part = partHost.getPart(side);
            if (part instanceof PatternProviderP2PTunnelPart tunnel && !tunnel.isOutput()) {
                return tunnel.getCraftingMachineInfo();
            }
        }

        return PatternContainerGroup.fromMachine(level, pos, side);
    }

    public int getPriority() {
        return this.priority;
    }

    public void setPriority(int priority) {
        if (this.priority == priority) {
            return;
        }
        this.priority = priority;
        this.host.saveChanges();
        ICraftingProvider.requestUpdate(this.mainNode);
    }

    public IConfigManager getConfigManager() {
        return this.configManager;
    }

    public void saveChanges() {
        this.host.saveChanges();
    }

    private void onUpgradesChanged() {
        this.updatePatterns();
        for (int i = 0, size = this.extensions.size(); i < size; i++) {
            this.extensions.get(i).onUpgradesChanged();
        }
    }

    public void onNeighborChanged(EnumFacing side) {
        for (int i = 0, size = this.extensions.size(); i < size; i++) {
            this.extensions.get(i).onNeighborChanged(side);
        }
    }

    private boolean isPatternSlotOccupied(int slot) {
        return slot >= 0 && slot < this.patternInventory.size() && !this.patternInventory.getStackInSlot(slot).isEmpty();
    }

    public void writeToNBT(NBTTagCompound tag) {
        this.configManager.writeToNBT(tag);
        this.patternInventory.writeToNBT(tag, NBT_PATTERNS);
        this.upgrades.writeToNBT(tag, "upgrades");
        tag.setInteger(NBT_PRIORITY, this.priority);

        if (this.unlockEvent != UnlockCraftingEvent.RESULT) tag.removeTag(NBT_UNLOCK_STACK);
        if (this.unlockEvent == UnlockCraftingEvent.REDSTONE_POWER) {
            tag.setByte(NBT_UNLOCK_EVENT, (byte) 1);
        } else if (this.unlockEvent == UnlockCraftingEvent.RESULT && this.unlockStack != null) {
            tag.setByte(NBT_UNLOCK_EVENT, (byte) 2);
            tag.setTag(NBT_UNLOCK_STACK, GenericStack.writeTag(this.unlockStack));
        } else if (this.unlockEvent == UnlockCraftingEvent.REDSTONE_PULSE) {
            tag.setByte(NBT_UNLOCK_EVENT, (byte) 3);
        } else {
            tag.removeTag(NBT_UNLOCK_EVENT);
        }

        NBTTagList pendingSendListTag = new NBTTagList();
        forEachPending(pending -> {
            for (var it = Object2LongMaps.fastIterator(pending.amounts); it.hasNext(); ) {
                var entry = it.next();
                var pendingTag = new NBTTagCompound();
                pendingTag.setTag(NBT_PENDING_SEND_STACK,
                    GenericStack.writeTag(new GenericStack(entry.getKey(), entry.getLongValue())));
                pendingTag.setByte(NBT_PENDING_SEND_DIRECTION, (byte) pending.direction.ordinal());
                if (pending.remote != null) pendingTag.setTag(NBT_PENDING_SEND_OUTPUT, pending.remote.writeToTag());
                else if (!pending.legacy) pendingTag.setBoolean(NBT_PENDING_SEND_DIRECT, true);
                pendingSendListTag.appendTag(pendingTag);
            }
        });
        tag.setTag(NBT_PENDING_SEND_LIST, pendingSendListTag);
        tag.removeTag(NBT_SEND_LIST);
        tag.removeTag(NBT_SEND_DIRECTION);

        tag.setTag(NBT_RETURN_INV, this.returnInv.writeToTag());
    }

    public void readFromNBT(NBTTagCompound tag) {
        this.configManager.readFromNBT(tag);
        migrateLegacyBlockingMode(tag);
        this.patternInventory.readFromNBT(tag, NBT_PATTERNS);
        this.upgrades.readFromNBT(tag, "upgrades");
        this.priority = tag.getInteger(NBT_PRIORITY);

        byte unlockEventType = tag.getByte(NBT_UNLOCK_EVENT);
        if (unlockEventType == 1) {
            this.unlockEvent = UnlockCraftingEvent.REDSTONE_POWER;
        } else if (unlockEventType == 2) {
            this.unlockEvent = UnlockCraftingEvent.RESULT;
        } else if (unlockEventType == 3) {
            this.unlockEvent = UnlockCraftingEvent.REDSTONE_PULSE;
        } else {
            this.unlockEvent = null;
        }

        this.unlockStack = this.unlockEvent == UnlockCraftingEvent.RESULT
            ? GenericStack.readTag(tag.getCompoundTag(NBT_UNLOCK_STACK))
            : null;

        clearPending();
        if (tag.hasKey(NBT_PENDING_SEND_LIST, Constants.NBT.TAG_LIST)) {
            NBTTagList pendingSendListTag = tag.getTagList(NBT_PENDING_SEND_LIST, Constants.NBT.TAG_COMPOUND);
            for (int i = 0, size = pendingSendListTag.tagCount(); i < size; i++) {
                NBTTagCompound pendingSendTag = pendingSendListTag.getCompoundTagAt(i);
                GenericStack stack = GenericStack.readTag(pendingSendTag.getCompoundTag(NBT_PENDING_SEND_STACK));
                EnumFacing direction = readDirection(pendingSendTag.getByte(NBT_PENDING_SEND_DIRECTION));
                if (stack != null && stack.amount() > 0 && direction != null) {
                    var remote = pendingSendTag.hasKey(NBT_PENDING_SEND_OUTPUT)
                        ? OutputRoute.readFromTag(pendingSendTag.getCompoundTag(NBT_PENDING_SEND_OUTPUT)) : null;
                    boolean legacy = remote == null && !pendingSendTag.getBoolean(NBT_PENDING_SEND_DIRECT);
                    restorePending(stack, direction, remote, legacy);
                }
            }
        } else if (tag.hasKey(NBT_SEND_LIST, Constants.NBT.TAG_LIST)) {
            NBTTagList sendListTag = tag.getTagList(NBT_SEND_LIST, Constants.NBT.TAG_COMPOUND);
            EnumFacing direction = tag.hasKey(NBT_SEND_DIRECTION, Constants.NBT.TAG_BYTE)
                ? readDirection(tag.getByte(NBT_SEND_DIRECTION))
                : null;
            var stacks = GenericStack.readList(sendListTag);
            for (int i = 0, size = stacks.size(); i < size; i++) {
                var stack = stacks.get(i);
                if (stack != null && stack.amount() > 0 && direction != null) {
                    restorePending(stack, direction, null, false);
                }
            }
        }

        this.returnInv.readFromChildTag(tag, NBT_RETURN_INV);
        this.updatePatterns();
    }

    @Override
    public void saveChangedInventory(AppEngInternalInventory inv) {
        this.host.saveChanges();
    }

    @Override
    public void onChangeInventory(AppEngInternalInventory inv, int slot) {
        if (inv == this.upgrades) {
            this.onUpgradesChanged();
            return;
        }
        this.updatePatterns();
    }

    @Override
    public boolean isClientSide() {
        World level = this.host.getTileEntity().getWorld();
        return level == null || level.isRemote;
    }

    public void updatePatterns() {
        if (!CraftingService.deferPatternRebuild(mainNode.getGrid(), this, this::rebuildPatterns)) rebuildPatterns();
    }

    private void rebuildPatterns() {
        this.patterns.clear();
        this.patternKeys.clear();
        this.patternInputs.clear();

        World level = this.host.getTileEntity().getWorld();
        boolean pseudo = this.upgrades.isInstalled(AEItems.PSEUDO_CRAFTING_CARD.item());
        this.availablePatterns = pseudo ? new ObjectArrayList<>() : this.patterns;
        boolean keepLastPattern = false;
        for (int slot = 0, size = this.getActivePatternSlots(); slot < size; slot++) {
            var entry = this.patternInventory.getPattern(slot, level);
            if (entry == null) continue;
            this.patterns.add(entry.details());
            if (pseudo) this.availablePatterns.add(entry.pseudo());
            this.patternKeys.add(entry.key);
            for (var key : entry.inputs()) this.patternInputs.add(key);
            if (this.lastSuccessfulPattern != null && this.lastSuccessfulPattern.equals(entry.details().getDefinition())) {
                keepLastPattern = true;
            }
        }
        if (!keepLastPattern) this.lastSuccessfulPattern = null;
        this.terminalContentsVersion++;
        ICraftingProvider.requestUpdate(this.mainNode);
    }

    @Override
    public List<IPatternDetails> getAvailablePatterns() {
        return this.mainNode.isOnline() ? this.availablePatterns : Collections.emptyList();
    }

    @Override
    public int getPatternPriority() {
        return this.priority;
    }

    @Override
    public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier) {
        return dispatch(patternDetails, inputHolder, multiplier, null);
    }

    public boolean pushPatternThroughP2P(PatternProviderP2PTunnelPart inputTunnel, IPatternDetails patternDetails,
                                         KeyCounter[] inputHolder, int multiplier) {
        return dispatch(patternDetails, inputHolder, multiplier, inputTunnel);
    }

    private boolean dispatch(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier,
                             @Nullable PatternProviderP2PTunnelPart inputTunnel) {
        var pattern = PseudoPatternDetails.unwrap(patternDetails);
        if (multiplier <= 0 || !acceptsPattern(pattern) || multiplier > 1 && !allowsMerging(pattern)) return false;

        // A CPU may abandon a probe (no energy, missing inputs, cancellation). Never retain a handler or
        // a planned tunnel output across calls. Commit against the actual extracted keys and live targets.
        pushing = true;
        try {
            if (inputTunnel != null) {
                if (!dispatchThroughP2P(inputTunnel, pattern, inputHolder, multiplier)) return false;
                onPushPatternSuccess(pattern);
                return true;
            }
            var targets = collectPushTargets();
            if (targets == null) return false;
            Object[] machines = targets.machineTargets.elements();
            for (int i = 0, size = targets.machineTargets.size(); i < size; i++) {
                var target = (MachinePushTarget) machines[i];
                boolean accepted = target.machine instanceof PatternProviderP2PTunnelPart input
                    ? dispatchThroughP2P(input, pattern, inputHolder, multiplier)
                    : pushMachine(target.machine, target.batchTarget, target.ejectionDirection, pattern, inputHolder, multiplier);
                if (accepted) {
                    onPushPatternSuccess(pattern);
                    return true;
                }
            }
            if (!pattern.supportsPushInputsToExternalInventory() || targets.externalTargets.isEmpty()) return false;
            var amounts = PatternProviderMergeHelper.totals(inputHolder);
            int destinations = targets.externalTargets.size();
            for (int start = 0; start < destinations; ) {
                var delivery = planExternal(pattern, amounts, targets.externalTargets, 1, multiplier, start);
                if (delivery == null) return false;
                if (delivery.send(pattern, inputHolder)) {
                    nextExternalSide = targets.externalTargets.get(delivery.lastIndex).direction().ordinal() + 1;
                    onPushPatternSuccess(pattern);
                    return true;
                }
                // All writes were refused. Only in this case may we try another destination.
                start = delivery.lastIndex + 1;
            }
            return false;
        } finally {
            pushing = false;
        }
    }

    /** The CPU can skip an unavailable provider before extracting even a single copy. */
    public boolean canAccept(IPatternDetails pattern) {
        return acceptsPattern(PseudoPatternDetails.unwrap(pattern)) && !isBusy();
    }

    private boolean acceptsPattern(IPatternDetails pattern) {
        return !pushing && mainNode.isActive() && getCraftingLockedReason() == LockCraftingMode.NONE
            && patterns.contains(pattern);
    }

    @Override
    public boolean canMergePatternPush(IPatternDetails patternDetails) {
        var pattern = PseudoPatternDetails.unwrap(patternDetails);
        return acceptsPattern(pattern) && allowsMerging(pattern);
    }

    private boolean allowsMerging(IPatternDetails pattern) {
        return configManager.getSetting(Settings.LOCK_CRAFTING_MODE) != LockCraftingMode.LOCK_UNTIL_RESULT
            && (configManager.getSetting(Settings.BLOCKING_MODE) == BlockingMode.NO || shouldBypassBlockingFor(pattern))
            && getInsertionMode() != PatternProviderInsertionMode.EMPTY_ONLY;
    }

    @Override
    public int getMaxPatternPushMultiplier(IPatternDetails patternDetails, int maxMultiplier) {
        var pattern = PseudoPatternDetails.unwrap(patternDetails);
        if (maxMultiplier <= 0 || !acceptsPattern(pattern) || !allowsMerging(pattern)) return 0;
        var targets = collectPushTargets();
        if (targets == null) return 0;

        var inputs = PatternProviderMergeHelper.definitionInputs(pattern);
        KeyCounter[] single = null;
        boolean singleMachine = false;
        Object[] machines = targets.machineTargets.elements();
        for (int i = 0, size = targets.machineTargets.size(); i < size; i++) {
            var target = (MachinePushTarget) machines[i];
            // Only the CPU knows the available variant. Still require an actual destination,
            // not just a tunnel input whose outputs are all disconnected or already occupied.
            if (inputs == null) {
                if (!(target.machine instanceof PatternProviderP2PTunnelPart input)
                    || hasFreeOutput(input, pattern.supportsPushInputsToExternalInventory())) return 1;
                continue;
            }
            if (target.batchTarget == null) {
                singleMachine = true;
                continue;
            }
            if (single == null) single = buildPatternInputHolder(pattern);
            int limit = target.batchTarget.getMaxPatternPushMultiplier(pattern, single,
                maxMultiplier, target.ejectionDirection);
            if (limit > 0) return Math.min(maxMultiplier, limit);
        }
        // A single-only neighbor is a fallback. It must not cap another destination's merged batch.
        if (pattern.supportsPushInputsToExternalInventory() && !targets.externalTargets.isEmpty()) {
            if (inputs == null) return 1;
            var plan = planExternal(pattern, inputs, targets.externalTargets, maxMultiplier, 1, 0);
            if (plan != null) return plan.limit;
        }
        return singleMachine ? 1 : 0;
    }

    /**
     * For interchangeable inputs, ask the CPU for one real, available set for a candidate destination.
     * This selection is local to the current attempt. The provider never retains a view of CPU inventory.
     */
    @Nullable
    public InputSelection selectInputs(IPatternDetails details, int limit,
                                       Function<InputFilter, KeyCounter[]> preview) {
        var pattern = PseudoPatternDetails.unwrap(details);
        if (limit <= 0 || !acceptsPattern(pattern)) return null;
        var targets = collectPushTargets();
        if (targets == null) return null;
        InputSelection fallback = null;
        if (!targets.machineTargets.isEmpty()) {
            var unit = preview.apply((slot, key, amount) -> true);
            if (unit == null) return null;
            Object[] machines = targets.machineTargets.elements();
            for (int i = 0, size = targets.machineTargets.size(); i < size; ++i) {
                var machine = (MachinePushTarget) machines[i];
                if (machine.machine instanceof PatternProviderP2PTunnelPart input) {
                    var outputs = input.getOutputsInAttemptOrder();
                    for (int j = 0, count = outputs.size(); j < count; ++j) {
                        var output = outputs.get(j);
                        if (hasPendingOutput(output)) continue;
                        var remote = output.findRemoteMachineTarget();
                        if (remote != null) {
                            var selection = machineInputs(pattern, unit, limit, remote.batchTarget(),
                                remote.ejectionDirection(), preview);
                            if (selection != null) return selection;
                        } else if (pattern.supportsPushInputsToExternalInventory()) {
                            var target = output.findRemoteExternalTarget(actionSource);
                            if (target == null) continue;
                            var selection = externalInputs(pattern, target, limit, preview);
                            if (selection != null) return selection;
                        }
                    }
                } else if (machine.batchTarget == null) {
                    fallback = new InputSelection(unit, 1);
                } else {
                    var selection = machineInputs(pattern, unit, limit, machine.batchTarget,
                        machine.ejectionDirection, preview);
                    if (selection != null) return selection;
                }
            }
        }
        if (!pattern.supportsPushInputsToExternalInventory() || targets.externalTargets.isEmpty()) return fallback;
        Object[] elements = targets.externalTargets.elements();
        int count = targets.externalTargets.size();
        if (count > 1 && configManager.getSetting(Settings.PATTERN_PROVIDER_OUTPUT_SIDE_MODE)
            == PatternProviderOutputSideMode.SPLIT_BY_INGREDIENTS_TYPE) {
            var mode = getInsertionMode();
            var unit = preview.apply((slot, key, amount) -> {
                for (int i = 0; i < count; ++i) {
                    var target = ((ExternalTarget) elements[i]).target();
                    if (!isTargetBlocked(target, pattern)
                        && target.insert(key, amount, Actionable.SIMULATE, mode) > 0) return true;
                }
                return false;
            });
            if (unit == null) return fallback;
            var delivery = planExternal(pattern, PatternProviderMergeHelper.totals(unit),
                targets.externalTargets, limit, 1, 0);
            if (delivery != null) return new InputSelection(unit, delivery.limit);
        }
        for (int i = 0; i < count; ++i) {
            var target = (ExternalTarget) elements[i];
            var selection = externalInputs(pattern, target.target(), limit, preview);
            if (selection != null) return selection;
        }
        return fallback;
    }

    private static @Nullable InputSelection machineInputs(IPatternDetails pattern, KeyCounter[] unit, int limit,
                                                          @Nullable IPatternProviderBatchTarget batch, EnumFacing side,
                                                          Function<InputFilter, KeyCounter[]> preview) {
        if (batch == null) return new InputSelection(unit, 1);
        int accepted = batch.getMaxPatternPushMultiplier(pattern, unit, limit, side);
        if (accepted > 0) return new InputSelection(unit, Math.min(limit, accepted));

        // A machine can only validate a complete set. Probe each declared replacement independently,
        // without expanding the Cartesian product of all interchangeable slots.
        var slots = pattern.getInputs();
        for (int i = 0; i < slots.length; i++) {
            var variants = slots[i].possibleInputs();
            if (variants.length < 2) continue;
            int replace = i;
            for (var variant : variants) {
                if (unit[i].get(variant.what()) > 0) continue;
                var candidate = preview.apply((slot, key, amount) -> slot != replace || key.equals(variant.what()));
                if (candidate == null) continue;
                accepted = batch.getMaxPatternPushMultiplier(pattern, candidate, limit, side);
                if (accepted > 0) return new InputSelection(candidate, Math.min(limit, accepted));
            }
        }
        return null;
    }

    private @Nullable InputSelection externalInputs(IPatternDetails pattern, PatternProviderTarget target, int limit,
                                                    Function<InputFilter, KeyCounter[]> preview) {
        if (isTargetBlocked(target, pattern)) return null;
        var mode = getInsertionMode();
        var unit = preview.apply((slot, key, amount) -> target.insert(key, amount, Actionable.SIMULATE, mode) > 0);
        if (unit == null) return null;
        int accepted = PatternProviderMergeHelper.findMaxExternalMultiplier(target,
            PatternProviderMergeHelper.totals(unit), limit, mode, true);
        return accepted > 0 ? new InputSelection(unit, accepted) : null;
    }

    @FunctionalInterface
    public interface InputFilter {
        boolean test(int slot, AEKey key, long amount);
    }

    public record InputSelection(KeyCounter[] inputs, int limit) {
    }

    private static boolean pushMachine(ICraftingMachine machine, @Nullable IPatternProviderBatchTarget batch,
                                       EnumFacing side, IPatternDetails pattern, KeyCounter[] inputs, int copies) {
        if (batch == null) {
            if (copies > 1) return false;
        } else {
            var single = inputs;
            if (copies > 1) {
                single = new KeyCounter[inputs.length];
                for (int i = 0; i < inputs.length; i++) {
                    var unit = single[i] = new KeyCounter();
                    if (inputs[i].anyMatch((key, amount) -> {
                        if (amount % copies != 0) return true;
                        unit.add(key, amount / copies);
                        return false;
                    })) return false;
                }
            }
            if (batch.getMaxPatternPushMultiplier(pattern, single, copies, side) < copies) return false;
        }
        return machine.pushPattern(pattern, inputs, copies, side);
    }

    private @Nullable PushTargetSet collectPushTargets() {
        var targets = new PushTargetSet(new ObjectArrayList<>(), new ObjectArrayList<>());
        if (!findPushTargets(targets)) return null;
        // A blocked or drained face changes the list's indices. Resume after the actual face that
        // received the last delivery, without changing the priority of crafting machines.
        var external = targets.externalTargets;
        int size = external.size();
        if (size > 1 && nextExternalSide > 0 && nextExternalSide < EnumFacing.VALUES.length) {
            Object[] elements = external.elements();
            int first = 0;
            while (first < size && ((ExternalTarget) elements[first]).direction().ordinal() < nextExternalSide) first++;
            if (first > 0 && first < size) Collections.rotate(external, -first);
        }
        return targets;
    }

    /** A busy check stops at the first free route and never simulates an insertion. */
    private boolean findPushTargets(@Nullable PushTargetSet targets) {
        var tile = host.getTileEntity();
        if (!(tile.getWorld() instanceof WorldServer level)) return false;
        for (var direction : getActiveSides()) {
            if (pendingDirect[direction.ordinal()] != null) continue;
            var pos = tile.getPos().offset(direction);
            if (!level.isBlockLoaded(pos)) continue;
            var adjacent = level.getTileEntity(pos);
            var side = direction.getOpposite();
            var machine = ICraftingMachine.of(adjacent, side);
            if (machine != null && machine.acceptsPlans()) {
                if (targets == null) {
                    if (!(machine instanceof PatternProviderP2PTunnelPart input) || hasFreeOutput(input, true)) return true;
                    continue;
                }
                var batch = PatternProviderTargets.batchTarget(adjacent, machine, side);
                targets.machineTargets.add(new MachinePushTarget(machine, batch, side));
            } else if (!(machine instanceof PatternProviderP2PTunnelPart)) {
                // A disconnected tunnel must not be treated as an ordinary storage with unbound routing.
                var adapter = findAdapter(level, pos, direction, adjacent);
                if (adapter == null) continue;
                if (targets == null) return true;
                targets.externalTargets.add(new ExternalTarget(direction, adapter));
            }
        }
        return targets != null && (!targets.machineTargets.isEmpty() || !targets.externalTargets.isEmpty());
    }

    private boolean hasPendingOutput(PatternProviderP2PTunnelPart output) {
        return pendingOutputs != null && pendingOutputs.containsKey(TunnelIdentity.of(output));
    }

    private boolean hasFreeOutput(PatternProviderP2PTunnelPart input, boolean allowExternal) {
        var outputs = input.getOutputs();
        for (int i = 0, size = outputs.size(); i < size; i++) {
            var output = outputs.get(i);
            if (!hasPendingOutput(output) && (output.findRemoteMachineTarget() != null
                || allowExternal && output.findRemoteExternalTarget(actionSource) != null)) return true;
        }
        return false;
    }

    @Override
    public boolean isBusy() {
        return pushing || hasPending() && !findPushTargets(null);
    }

    public boolean resetCraftingLock() {
        if (this.unlockEvent != null || this.unlockStack != null) {
            this.unlockEvent = null;
            this.unlockStack = null;
            this.saveChanges();
            return true;
        }
        return false;
    }

    private void onPushPatternSuccess(IPatternDetails pattern) {
        this.resetCraftingLock();
        this.lastSuccessfulPattern = pattern.getDefinition();

        LockCraftingMode lockMode = this.configManager.getSetting(Settings.LOCK_CRAFTING_MODE);
        if (lockMode == LockCraftingMode.LOCK_UNTIL_PULSE) {
            if (getRedstoneState()) {
                this.unlockEvent = UnlockCraftingEvent.REDSTONE_PULSE;
            } else {
                this.unlockEvent = UnlockCraftingEvent.REDSTONE_POWER;
            }
            this.redstoneState = YesNo.UNDECIDED;
            this.saveChanges();
        } else if (lockMode == LockCraftingMode.LOCK_UNTIL_RESULT) {
            this.unlockEvent = UnlockCraftingEvent.RESULT;
            this.unlockStack = pattern.getPrimaryOutput();
            this.saveChanges();
        }
    }

    public LockCraftingMode getCraftingLockedReason() {
        LockCraftingMode lockMode = this.configManager.getSetting(Settings.LOCK_CRAFTING_MODE);
        if (lockMode == LockCraftingMode.LOCK_WHILE_LOW && !getRedstoneState()) {
            return LockCraftingMode.LOCK_WHILE_LOW;
        }
        if (lockMode == LockCraftingMode.LOCK_WHILE_HIGH && getRedstoneState()) {
            return LockCraftingMode.LOCK_WHILE_HIGH;
        }
        if (this.unlockEvent == UnlockCraftingEvent.REDSTONE_POWER
            || this.unlockEvent == UnlockCraftingEvent.REDSTONE_PULSE) {
            return LockCraftingMode.LOCK_UNTIL_PULSE;
        }
        if (this.unlockEvent == UnlockCraftingEvent.RESULT) {
            return LockCraftingMode.LOCK_UNTIL_RESULT;
        }
        return LockCraftingMode.NONE;
    }

    @Nullable
    public GenericStack getUnlockStack() {
        return this.unlockStack;
    }

    private EnumSet<EnumFacing> getActiveSides() {
        EnumSet<EnumFacing> sides = this.host.getTargets();

        IGridNode node = this.mainNode.getNode();
        if (node != null) {
            for (Entry<EnumFacing, IGridConnection> entry : node.getInWorldConnections().entrySet()) {
                IGridNode otherNode = entry.getValue().getOtherSide(node);
                if (otherNode.getOwner() instanceof PatternProviderLogicHost
                    || (otherNode.getOwner() instanceof InterfaceLogicHost
                    && otherNode.grid().equals(this.mainNode.getGrid()))) {
                    sides.remove(entry.getKey());
                }
            }
        }

        return sides;
    }

    private boolean isTargetBlocked(PatternProviderTarget target, IPatternDetails patternDetails) {
        if (shouldBypassBlockingFor(patternDetails)) {
            return false;
        }

        return switch (this.configManager.getSetting(Settings.BLOCKING_MODE)) {
            case NO -> false;
            case STRONG -> target.containsAnyStack();
            case YES -> target.containsPatternInput(this.patternInputs);
        };
    }

    private boolean shouldBypassBlockingFor(IPatternDetails patternDetails) {
        return this.configManager.getSetting(Settings.PATTERN_PROVIDER_BLOCKING_TYPE) == PatternProviderBlockingType.SMART
            && this.lastSuccessfulPattern != null && this.lastSuccessfulPattern.equals(patternDetails.getDefinition());
    }

    @Nullable
    private Delivery planExternal(IPatternDetails pattern, AEKey2LongMap amounts,
                                  ObjectArrayList<ExternalTarget> targets, int limit, int copies, int start) {
        var delivery = new Delivery(getInsertionMode(), limit);
        if (targets.size() > 1 && amounts.size() > 1
            && configManager.getSetting(Settings.PATTERN_PROVIDER_OUTPUT_SIDE_MODE)
            == PatternProviderOutputSideMode.SPLIT_BY_INGREDIENTS_TYPE) {
            var groups = PatternProviderMergeHelper.split(amounts);
            delivery.byType = new Reference2ObjectArrayMap<>(groups.size());
            for (var it = Reference2ObjectMaps.fastIterator(groups); it.hasNext(); ) {
                var entry = it.next();
                var target = delivery.select(pattern, targets, entry.getValue(), copies, start);
                if (target == null) return null;
                delivery.byType.put(entry.getKey(), target);
            }
        } else {
            delivery.single = delivery.select(pattern, targets, amounts, copies, start);
            if (delivery.single == null) return null;
        }
        return delivery;
    }

    /** One attempt only. All destinations are chosen before the first write, including split outputs. */
    private final class Delivery implements IPatternDetails.PatternInputSink {
        private final PatternProviderInsertionMode mode;
        private int limit;
        private int lastIndex = -1;
        private ExternalTarget single;
        private Reference2ObjectMap<AEKeyType, ExternalTarget> byType;
        private OutputRoute remote;
        private boolean inserted;
        @Nullable
        private PendingSend[] remainders;

        Delivery(PatternProviderInsertionMode mode, int limit) {
            this.mode = mode;
            this.limit = limit;
        }

        @Nullable
        ExternalTarget select(IPatternDetails pattern, ObjectArrayList<ExternalTarget> targets,
                              AEKey2LongMap amounts, int copies, int start) {
            Object[] elements = targets.elements();
            for (int i = start, size = targets.size(); i < size; i++) {
                var target = (ExternalTarget) elements[i];
                if (isTargetBlocked(target.target(), pattern)) continue;
                if (copies > 1 && mode == PatternProviderInsertionMode.PREFER_EMPTY && target.target().hasEmptySlots()) {
                    continue;
                }
                int accepted = PatternProviderMergeHelper.findMaxExternalMultiplier(target.target(), amounts,
                    limit, mode, copies == 1);
                if (accepted > 0) {
                    limit = accepted;
                    lastIndex = Math.max(lastIndex, i);
                    return target;
                }
            }
            return null;
        }

        boolean send(IPatternDetails pattern, KeyCounter[] inputs) {
            pattern.pushInputsToExternalInventory(inputs, this);
            // Only this attempt's shortfalls are provisional. A rejection must never release another
            // destination's queue, including when the next attempt is another face of this provider.
            if (!inserted) return false;
            if (remainders != null) {
                boolean wake = !hasPending();
                for (var pending : remainders) if (pending != null) enqueue(pending);
                saveChanges();
                if (wake) mainNode.ifPresent((grid, node) -> grid.getTickManager().alertDevice(node));
            }
            return true;
        }

        @Override
        public void pushInput(AEKey key, long amount) {
            if (amount <= 0) return;
            var target = single != null ? single : byType.get(key.getType());
            long sent = target.target().insert(key, amount, Actionable.MODULATE, mode);
            if (sent > 0) inserted = true;
            if (sent >= amount) return;
            // A delivery uses either a single tunnel output or up to six direct faces.
            if (remainders == null) remainders = new PendingSend[EnumFacing.VALUES.length];
            int index = target.direction().ordinal();
            var pending = remainders[index];
            if (pending == null) remainders[index] = pending = new PendingSend(target.direction(), remote, false);
            pending.amounts.addTo(key, amount - sent);
        }
    }

    private static KeyCounter[] buildPatternInputHolder(IPatternDetails patternDetails) {
        // definitionInputs has already verified the single candidate and the per-slot product.
        IInput[] inputs = patternDetails.getInputs();
        KeyCounter[] inputHolder = new KeyCounter[inputs.length];
        for (int slot = 0; slot < inputs.length; slot++) {
            inputHolder[slot] = new KeyCounter();
            var input = inputs[slot].possibleInputs()[0];
            inputHolder[slot].add(input.what(), input.amount() * inputs[slot].getMultiplier());
        }
        return inputHolder;
    }

    @Nullable
    private PatternProviderTarget findAdapter(WorldServer level, BlockPos pos, EnumFacing side, @Nullable TileEntity tile) {
        var cache = targetCaches[side.ordinal()];
        if (cache == null) {
            cache = new PatternProviderTargetCache(level, pos, side.getOpposite(), actionSource);
            targetCaches[side.ordinal()] = cache;
        }
        return cache.find(tile);
    }

    public void invalidateTargetCaches() {
        Arrays.fill(this.targetCaches, null);
    }

    private PatternProviderInsertionMode getInsertionMode() {
        return this.configManager.getSetting(Settings.PATTERN_PROVIDER_INSERTION_MODE);
    }

    private boolean hasPending() {
        return pendingDirectMask != 0 || pendingOutputs != null;
    }

    private void clearPending() {
        Arrays.fill(pendingDirect, null);
        pendingDirectMask = 0;
        pendingOutputs = null;
    }

    private void forEachPending(Consumer<PendingSend> action) {
        if (pendingDirectMask != 0) {
            for (var pending : pendingDirect) if (pending != null) action.accept(pending);
        }
        if (pendingOutputs != null) {
            for (var it = Object2ObjectMaps.fastIterator(pendingOutputs); it.hasNext(); ) {
                action.accept(it.next().getValue());
            }
        }
    }

    private void enqueue(PendingSend pending) {
        if (pending.remote == null || pending.remote.output() == null) {
            int index = pending.direction.ordinal();
            pendingDirect[index] = pending;
            pendingDirectMask |= 1 << index;
        } else {
            if (pendingOutputs == null) pendingOutputs = new Object2ObjectOpenHashMap<>(2);
            pendingOutputs.put(pending.remote.output(), pending);
        }
    }

    private void restorePending(GenericStack stack, EnumFacing direction, @Nullable OutputRoute remote, boolean legacy) {
        var pending = remote == null || remote.output() == null ? pendingDirect[direction.ordinal()]
            : pendingOutputs == null ? null : pendingOutputs.get(remote.output());
        if (pending == null) {
            pending = new PendingSend(direction, remote, legacy);
            enqueue(pending);
        }
        pending.amounts.addTo(stack.what(), stack.amount());
    }

    @Nullable
    private PatternProviderTarget findPendingTarget(WorldServer level, BlockPos origin, PendingSend pending) {
        if (pending.remote == OutputRoute.UNRESOLVED) return null;
        var pos = origin.offset(pending.direction);
        if (!level.isBlockLoaded(pos)) return null;
        var tile = level.getTileEntity(pos);
        var machine = ICraftingMachine.of(tile, pending.direction.getOpposite());
        // Older P2P queues recorded the tunnel face (opposite the provider face) and no output ID.
        // Keep ambiguous material recoverable as drops instead of guessing which machine owns it.
        if (pending.legacy && host.getTargets().contains(pending.direction.getOpposite())) {
            var opposite = origin.offset(pending.direction.getOpposite());
            if (!level.isBlockLoaded(opposite)) return null;
            if (ICraftingMachine.of(level, opposite, pending.direction) instanceof PatternProviderP2PTunnelPart) {
                pending.remote = OutputRoute.UNRESOLVED;
                saveChanges();
                return null;
            }
        }
        // A newly placed tunnel cannot inherit a direct delivery and forward it to an arbitrary output.
        if (machine instanceof PatternProviderP2PTunnelPart) return null;
        return findAdapter(level, pos, pending.direction, tile);
    }

    private boolean sendStacksOut() {
        if (pushing || !hasPending()) return false;
        var tile = host.getTileEntity();
        if (!(tile.getWorld() instanceof WorldServer level)) return false;
        boolean changed = false;
        var mode = getInsertionMode();
        pushing = true;
        try {
            for (int mask = pendingDirectMask; mask != 0; mask &= mask - 1) {
                int index = Integer.numberOfTrailingZeros(mask);
                var pending = pendingDirect[index];
                var target = findPendingTarget(level, tile.getPos(), pending);
                if (target == null || !pending.retry(target, mode)) continue;
                changed = true;
                if (pending.amounts.isEmpty()) {
                    pendingDirect[index] = null;
                    pendingDirectMask &= ~(1 << index);
                }
            }
            if (pendingOutputs != null && retryOutputs(level, tile.getPos(), mode)) changed = true;
        } finally {
            pushing = false;
        }
        if (changed) saveChanges();
        return changed;
    }

    private boolean retryOutputs(WorldServer level, BlockPos origin, PatternProviderInsertionMode mode) {
        // Resolve each input and enumerate its live outputs once, even if every output has a queue.
        int sides = 0;
        for (var it = Object2ObjectMaps.fastIterator(pendingOutputs); it.hasNext(); ) {
            sides |= 1 << it.next().getValue().direction.ordinal();
        }
        boolean changed = false;
        for (; sides != 0; sides &= sides - 1) {
            var direction = EnumFacing.VALUES[Integer.numberOfTrailingZeros(sides)];
            var pos = origin.offset(direction);
            if (!level.isBlockLoaded(pos)
                || !(ICraftingMachine.of(level, pos, direction.getOpposite()) instanceof PatternProviderP2PTunnelPart input)
                || !input.acceptsPlans()) continue;
            var outputs = input.getOutputs();
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                var identity = TunnelIdentity.of(output);
                var pending = pendingOutputs.get(identity);
                if (pending == null || pending.direction != direction || !pending.remote.matchesFrequency(input, output)) continue;
                var target = output.findRemoteExternalTarget(actionSource);
                if (target == null || !pending.retry(target, mode)) continue;
                changed = true;
                if (pending.amounts.isEmpty()) pendingOutputs.remove(identity);
            }
        }
        if (pendingOutputs.isEmpty()) pendingOutputs = null;
        return changed;
    }

    private boolean hasWorkToDo() {
        return hasPending() || !this.returnInv.isEmpty();
    }

    private boolean doWork() {
        IGrid grid = this.mainNode.getGrid();
        if (grid == null) {
            return false;
        }

        boolean returned = !returnInv.isEmpty() && returnInv.injectIntoNetwork(grid.getStorageService().getInventory(),
            actionSource, this::onStackReturnedToNetwork);
        return sendStacksOut() || returned;
    }

    public AppEngInternalInventory getPatternInv() {
        return this.patternInventory;
    }

    public InternalInventory getTerminalPatternInv() {
        return this.terminalPatternInventory;
    }

    public int getInstalledCapacityCards() {
        return this.upgrades.getInstalledUpgrades(AEItems.PATTERN_EXPANSION_CARD.item());
    }

    public int getActivePatternSlots() {
        return Math.min(this.patternInventory.size(),
            PatternProviderCapacity.getActivePatternSlots(this.getInstalledCapacityCards(),
                AEConfig.instance().getPatternProviderExpansionCardLimit()));
    }

    public boolean containsPattern(AEItemKey pattern) {
        return this.patternKeys.contains(pattern);
    }

    public int getPatternPageCount() {
        return PatternProviderCapacity.getPageCount(this.getActivePatternSlots());
    }

    public boolean isPatternSlotEnabled(int slot) {
        return slot >= 0 && slot < this.getActivePatternSlots();
    }

    public IUpgradeInventory getUpgrades() {
        return this.upgrades;
    }

    public void onMainNodeStateChanged() {
        boolean providerActive = this.mainNode.isOnline();
        if (this.wasProviderActive != providerActive) {
            this.wasProviderActive = providerActive;
            ICraftingProvider.requestUpdate(this.mainNode);
        }

        if (providerActive && this.mainNode.hasGridBooted() && hasWorkToDo()) {
            this.mainNode.ifPresent((grid, node) -> grid.getTickManager().alertDevice(node));
        }
    }

    public void addDrops(List<ItemStack> drops) {
        for (ItemStack stack : this.patternInventory) {
            if (!stack.isEmpty()) {
                drops.add(stack.copy());
            }
        }

        TileEntity blockEntity = this.host.getTileEntity();
        World level = blockEntity.getWorld();
        if (level != null) {
            forEachPending(pending -> pending.amounts.forEachEntry(
                (key, amount) -> key.addDrops(amount, drops, level, blockEntity.getPos())));
            this.returnInv.addDrops(drops, level, blockEntity.getPos());
        }
    }

    public void clearContent() {
        this.patternInventory.clear();
        this.upgrades.clear();
        clearPending();
        this.returnInv.clear();
    }

    public PatternProviderReturnInventory getReturnInv() {
        return this.returnInv;
    }

    public int getMaxPatternPushMultiplierThroughP2P(PatternProviderP2PTunnelPart inputTunnel,
                                                     IPatternDetails patternDetails,
                                                     KeyCounter[] inputs,
                                                     int maxMultiplier) {
        var pattern = PseudoPatternDetails.unwrap(patternDetails);
        if (maxMultiplier <= 0 || !acceptsPattern(pattern) || !allowsMerging(pattern) || !canUseTunnel(inputTunnel)) return 0;
        var outputs = inputTunnel.getOutputsInAttemptOrder();
        AEKey2LongMap amounts = null;
        for (int i = 0, size = outputs.size(); i < size; i++) {
            var output = outputs.get(i);
            if (hasPendingOutput(output)) continue;
            var machine = output.findRemoteMachineTarget();
            if (machine != null) {
                if (machine.batchTarget() == null) return 1;
                int accepted = machine.batchTarget().getMaxPatternPushMultiplier(pattern, inputs,
                    maxMultiplier, machine.ejectionDirection());
                if (accepted > 0) return Math.min(accepted, maxMultiplier);
                continue;
            }
            if (!pattern.supportsPushInputsToExternalInventory()) continue;
            var target = output.findRemoteExternalTarget(actionSource);
            if (target == null || isTargetBlocked(target, pattern)) continue;
            if (amounts == null) amounts = PatternProviderMergeHelper.totals(inputs);
            int accepted = PatternProviderMergeHelper.findMaxExternalMultiplier(target, amounts,
                maxMultiplier, getInsertionMode(), true);
            if (accepted > 0) return accepted;
        }
        return 0;
    }

    private boolean canUseTunnel(PatternProviderP2PTunnelPart input) {
        var side = input.getSide();
        return side != null && pendingDirect[side.getOpposite().ordinal()] == null && input.acceptsPlans();
    }

    private boolean dispatchThroughP2P(PatternProviderP2PTunnelPart inputTunnel, IPatternDetails pattern,
                                       KeyCounter[] inputs, int multiplier) {
        if (!canUseTunnel(inputTunnel)) return false;
        var side = inputTunnel.getSide();
        var outputs = inputTunnel.getOutputsInAttemptOrder();
        AEKey2LongMap amounts = null;
        var mode = getInsertionMode();
        for (int i = 0, size = outputs.size(); i < size; ++i) {
            var output = outputs.get(i);
            if (hasPendingOutput(output)) continue;
            var machine = output.findRemoteMachineTarget();
            if (machine != null) {
                if (!pushMachine(machine.machine(), machine.batchTarget(), machine.ejectionDirection(),
                    pattern, inputs, multiplier)) continue;
            } else {
                if (!pattern.supportsPushInputsToExternalInventory()) continue;
                var target = output.findRemoteExternalTarget(actionSource);
                if (target == null || isTargetBlocked(target, pattern)) continue;
                if (multiplier > 1 && mode == PatternProviderInsertionMode.PREFER_EMPTY && target.hasEmptySlots()) continue;
                if (amounts == null) amounts = PatternProviderMergeHelper.totals(inputs);
                if (PatternProviderMergeHelper.findMaxExternalMultiplier(target, amounts, 1,
                    mode, multiplier == 1) == 0) continue;
                var delivery = new Delivery(mode, 1);
                delivery.single = new ExternalTarget(side.getOpposite(), target);
                delivery.remote = OutputRoute.of(output);
                if (!delivery.send(pattern, inputs)) continue;
            }
            inputTunnel.onRemotePushSucceeded(output, i, size);
            return true;
        }
        return false;
    }

    public void exportSettings(NBTTagCompound output) {
        NBTTagCompound settings = new NBTTagCompound();
        for (Entry<String, String> entry : this.configManager.exportSettings().entrySet()) {
            settings.setString(entry.getKey(), entry.getValue());
        }

        output.setTag(MEMORY_CARD_SETTINGS, settings);
        output.setInteger(MEMORY_CARD_PRIORITY, this.priority);
        this.patternInventory.writeToNBT(output, MEMORY_CARD_PATTERNS);
    }

    public void importSettings(NBTTagCompound input, @Nullable EntityPlayer player) {
        if (input.hasKey(MEMORY_CARD_SETTINGS, Constants.NBT.TAG_COMPOUND)) {
            var settings = readSettings(input.getCompoundTag(MEMORY_CARD_SETTINGS));
            migrateLegacyBlockingMode(settings);
            this.configManager.importSettings(settings);
        }

        if (input.hasKey(MEMORY_CARD_PRIORITY, Constants.NBT.TAG_INT)) {
            this.setPriority(input.getInteger(MEMORY_CARD_PRIORITY));
        }

        if (player == null || player.world.isRemote || !input.hasKey(MEMORY_CARD_PATTERNS, Constants.NBT.TAG_LIST)) {
            return;
        }

        clearPatternInventory(player);

        AppEngInternalInventory desiredPatterns = new AppEngInternalInventory(this.getActivePatternSlots());
        desiredPatterns.readFromNBT(input, MEMORY_CARD_PATTERNS);

        int blankPatternsAvailable = player.capabilities.isCreativeMode
            ? Integer.MAX_VALUE
            : countItem(player.inventory, AEItems.BLANK_PATTERN.stack());
        int blankPatternsUsed = 0;
        for (int i = 0, size = desiredPatterns.size(); i < size; i++) {
            ItemStack desiredPattern = desiredPatterns.getStackInSlot(i);
            if (desiredPattern.isEmpty()) {
                continue;
            }

            IPatternDetails pattern = PatternDetailsHelper.decodePattern(desiredPattern, this.host.getTileEntity().getWorld());
            if (pattern == null) {
                continue;
            }

            if (tryInstallPatternFromWirelessNetwork(player, desiredPattern)) {
                continue;
            }

            ++blankPatternsUsed;
            if (blankPatternsAvailable >= blankPatternsUsed) {
                if (!this.terminalPatternInventory.addItems(pattern.getDefinition().toStack()).isEmpty()) {
                    blankPatternsUsed--;
                }
            }
        }

        if (blankPatternsUsed > 0 && !player.capabilities.isCreativeMode) {
            new PlayerInternalInventory(player.inventory).removeItems(blankPatternsUsed, AEItems.BLANK_PATTERN.stack(),
                null);
        }

        if (blankPatternsUsed > blankPatternsAvailable) {
            player.sendMessage(PlayerMessages.MissingBlankPatterns.text(blankPatternsUsed - blankPatternsAvailable));
        }

        this.updatePatterns();
        this.saveChanges();
    }

    private boolean tryInstallPatternFromWirelessNetwork(EntityPlayer player, ItemStack desiredPattern) {
        if (!(player instanceof EntityPlayerMP serverPlayer)) {
            return false;
        }
        if (!this.terminalPatternInventory.addItems(desiredPattern, true).isEmpty()) {
            return false;
        }

        ItemStack extracted = WirelessTerminalActions.extractStack(serverPlayer, desiredPattern, 1);
        if (extracted.isEmpty()) {
            return false;
        }

        ItemStack overflow = this.terminalPatternInventory.addItems(extracted);
        if (overflow.isEmpty()) {
            return true;
        }

        returnToPlayer(player, overflow);
        return false;
    }

    private void migrateLegacyBlockingMode(NBTTagCompound tag) {
        if (tag.hasKey(Settings.BLOCKING_MODE.getName(), Constants.NBT.TAG_STRING)
            && "YES".equals(tag.getString(Settings.BLOCKING_MODE.getName()))) {
            this.configManager.putSetting(Settings.BLOCKING_MODE, BlockingMode.YES);
        }
    }

    private void migrateLegacyBlockingMode(Map<String, String> settings) {
        if ("YES".equals(settings.get(Settings.BLOCKING_MODE.getName()))) {
            settings.put(Settings.BLOCKING_MODE.getName(), BlockingMode.YES.name());
        }
    }

    public PatternContainerGroup getTerminalGroup() {
        TileEntity blockEntity = this.host.getTileEntity();
        if (this.host.hasCustomName()) {
            String name = this.host.getCustomName();
            if (name != null) {
                return new PatternContainerGroup(this.host.getTerminalIcon(), new TextComponentString(name),
                    Collections.emptyList());
            }
        }

        EnumSet<EnumFacing> sides = getActiveSides();
        Set<PatternContainerGroup> groups = new ObjectLinkedOpenHashSet<>(sides.size());
        World level = blockEntity.getWorld();
        if (level != null) {
            for (EnumFacing side : sides) {
                PatternContainerGroup group = getAdjacentTerminalGroup(level, blockEntity.getPos().offset(side),
                    side.getOpposite());
                if (group != null) {
                    groups.add(group);
                }
            }
        }

        if (groups.size() == 1) {
            return groups.iterator().next();
        }

        ObjectList<ITextComponent> tooltip = ObjectLists.emptyList();
        if (groups.size() > 1) {
            tooltip = new ObjectArrayList<>();
            tooltip.add(GuiText.AdjacentToDifferentMachines.text()
                                                           .setStyle(new Style().setBold(true).setColor(TextFormatting.WHITE)));
            for (PatternContainerGroup group : groups) {
                tooltip.add(group.name().createCopy());
                var lines = group.tooltip();
                for (int i = 0, size = lines.size(); i < size; i++) {
                    tooltip.add(new TextComponentString("  ").appendSibling(lines.get(i).createCopy()));
                }
            }
        }

        AEItemKey hostIcon = this.host.getTerminalIcon();
        return new PatternContainerGroup(hostIcon, hostIcon.getDisplayName(), tooltip);
    }

    public long getSortValue() {
        BlockPos pos = this.host.getTileEntity().getPos();
        return ((long) pos.getZ() << 24) ^ ((long) pos.getX() << 8) ^ pos.getY();
    }

    @Nullable
    public IGrid getGrid() {
        return this.mainNode.getGrid();
    }

    public void updateRedstoneState() {
        if (this.unlockEvent == UnlockCraftingEvent.REDSTONE_POWER && this.getRedstoneState()) {
            this.unlockEvent = null;
            this.saveChanges();
        } else if (this.unlockEvent == UnlockCraftingEvent.REDSTONE_PULSE && !this.getRedstoneState()) {
            this.unlockEvent = UnlockCraftingEvent.REDSTONE_POWER;
            this.redstoneState = YesNo.UNDECIDED;
            this.saveChanges();
        } else {
            this.redstoneState = YesNo.UNDECIDED;
        }
    }

    private void onStackReturnedToNetwork(GenericStack genericStack) {
        if (this.unlockEvent != UnlockCraftingEvent.RESULT) {
            return;
        }

        if (this.unlockStack == null) {
            this.unlockEvent = null;
            this.saveChanges();
            return;
        }

        if (this.unlockStack.what().equals(genericStack.what())) {
            long remainingAmount = this.unlockStack.amount() - genericStack.amount();
            if (remainingAmount <= 0) {
                this.unlockEvent = null;
                this.unlockStack = null;
            } else {
                this.unlockStack = new GenericStack(this.unlockStack.what(), remainingAmount);
            }
            this.saveChanges();
        }
    }

    private void configChanged(IConfigManager manager, Setting<?> setting) {
        if (setting == Settings.LOCK_CRAFTING_MODE) {
            if (!this.resetCraftingLock()) {
                this.saveChanges();
            }
        } else {
            this.saveChanges();
        }
    }

    private boolean getRedstoneState() {
        if (this.redstoneState == YesNo.UNDECIDED) {
            TileEntity blockEntity = this.host.getTileEntity();
            World level = blockEntity.getWorld();
            this.redstoneState = level != null && level.isBlockPowered(blockEntity.getPos()) ? YesNo.YES : YesNo.NO;
        }
        return this.redstoneState == YesNo.YES;
    }

    private void clearPatternInventory(EntityPlayer player) {
        if (player.capabilities.isCreativeMode) {
            for (int i = 0, size = this.patternInventory.size(); i < size; i++) {
                this.patternInventory.setItemDirect(i, ItemStack.EMPTY);
            }
            return;
        }

        int blankPatternCount = 0;
        for (int i = 0, size = this.patternInventory.size(); i < size; i++) {
            ItemStack pattern = this.patternInventory.getStackInSlot(i);
            if (pattern.isEmpty()) {
                continue;
            }

            if (pattern.getItem() == AEItems.CRAFTING_PATTERN.item()
                || pattern.getItem() == AEItems.PROCESSING_PATTERN.item()
                || pattern.getItem() == AEItems.BLANK_PATTERN.item()) {
                blankPatternCount += pattern.getCount();
            } else if (!player.inventory.addItemStackToInventory(pattern.copy())) {
                player.dropItem(pattern.copy(), false);
            }

            this.patternInventory.setItemDirect(i, ItemStack.EMPTY);
        }

        if (blankPatternCount > 0) {
            ItemStack stack = AEItems.BLANK_PATTERN.stack(blankPatternCount);
            if (!player.inventory.addItemStackToInventory(stack)) {
                player.dropItem(stack, false);
            }
        }
    }


    private record MachinePushTarget(ICraftingMachine machine, @Nullable IPatternProviderBatchTarget batchTarget,
                                     EnumFacing ejectionDirection) {
    }

    private record PushTargetSet(ObjectArrayList<MachinePushTarget> machineTargets,
                                 ObjectArrayList<ExternalTarget> externalTargets) {
    }

    private static final class PendingSend {
        final EnumFacing direction;
        @Nullable
        OutputRoute remote;
        final boolean legacy;
        final AEKey2LongMap amounts = new AEKey2LongMap.LinkdOpenHashMap(2);
        private int failedRetries;

        PendingSend(EnumFacing direction, @Nullable OutputRoute remote, boolean legacy) {
            this.direction = direction;
            this.remote = remote;
            this.legacy = legacy;
        }

        boolean retry(PatternProviderTarget target, PatternProviderInsertionMode mode) {
            // Some handlers refuse large offers instead of returning a partial receipt. After two
            // stalled ticks, reduce the offer across ticks, keeping one write per key and tick.
            int shift = Math.max(0, failedRetries - 1);
            boolean changed = false;
            boolean canReduce = false;
            for (var it = Object2LongMaps.fastIterator(amounts); it.hasNext(); ) {
                var entry = it.next();
                long remaining = entry.getLongValue();
                long offered = Math.max(1, remaining >>> shift);
                long sent = target.insert(entry.getKey(), offered, Actionable.MODULATE, mode);
                if (sent <= 0) {
                    canReduce |= offered > 1;
                    continue;
                }
                if (sent == remaining) it.remove();
                else entry.setValue(remaining - sent);
                changed = true;
            }
            failedRetries = changed || !canReduce ? 0 : failedRetries + 1;
            return changed;
        }
    }

    private class Ticker implements IGridTickable {
        @Override
        public TickingRequest getTickingRequest(IGridNode node) {
            return new TickingRequest(TickRates.Interface, !hasWorkToDo());
        }

        @Override
        public TickRateModulation tickingRequest(IGridNode node, int ticksSinceLastCall) {
            if (!mainNode.isActive()) {
                return TickRateModulation.SLEEP;
            }

            boolean couldDoWork = doWork();
            if (!hasWorkToDo()) {
                return TickRateModulation.SLEEP;
            }
            return couldDoWork ? TickRateModulation.URGENT : TickRateModulation.SLOWER;
        }
    }


    private class PatternProviderUpgradeInventory extends AppEngInternalInventory implements IUpgradeInventory {
        private final Item item;
        private Reference2IntArrayMap<Item> installed;

        PatternProviderUpgradeInventory(Item item, int slots) {
            super(PatternProviderLogic.this, slots, 1);
            this.item = item;
            this.setFilter(new UpgradeInvFilter());
        }

        @Override
        public Item getUpgradableItem() {
            return this.item;
        }

        @Override
        public int getInstalledUpgrades(Item upgradeCard) {
            if (installed == null) {
                installed = new Reference2IntArrayMap<>();
                for (int slot = 0, size = size(); slot < size; slot++) {
                    var stack = getStackInSlot(slot);
                    if (stack.isEmpty()) continue;
                    var card = stack.getItem();
                    int count = installed.getInt(card);
                    if (count < getMaxInstalled(card)) installed.put(card, count + 1);
                }
            }
            return installed.getInt(upgradeCard);
        }

        @Override
        protected void onContentsChanged(int slot) {
            installed = null;
            super.onContentsChanged(slot);
        }

        @Override
        public void readFromNBT(NBTTagCompound data, String name) {
            super.readFromNBT(data, name);
            installed = null;
        }

        @Override
        public int getMaxInstalled(Item upgradeCard) {
            return Upgrades.getMaxInstallable(upgradeCard, this.item);
        }

        @Override
        public void setItemDirect(int slot, ItemStack stack) {
            ItemStack previous = this.getStackInSlot(slot);
            if (isPatternExpansionCard(previous) && !isPatternExpansionCard(stack)
                && !PatternProviderCapacity.canRemoveCapacityCards(
                this.getInstalledUpgrades(AEItems.PATTERN_EXPANSION_CARD.item()),
                previous.getCount(),
                AEConfig.instance().getPatternProviderExpansionCardLimit(),
                PatternProviderLogic.this::isPatternSlotOccupied)) {
                return;
            }
            super.setItemDirect(slot, stack);
        }

        private boolean isPatternExpansionCard(ItemStack stack) {
            return !stack.isEmpty() && stack.getItem() == AEItems.PATTERN_EXPANSION_CARD.item();
        }

        private class UpgradeInvFilter implements IAEItemFilter {
            @Override
            public boolean allowExtract(InternalInventory inv, int slot, int amount) {
                ItemStack stack = inv.getStackInSlot(slot);
                if (!isPatternExpansionCard(stack)) {
                    return true;
                }

                int removedCards = Math.min(amount, stack.getCount());
                return PatternProviderCapacity.canRemoveCapacityCards(
                    getInstalledCapacityCards(),
                    removedCards,
                    AEConfig.instance().getPatternProviderExpansionCardLimit(),
                    PatternProviderLogic.this::isPatternSlotOccupied);
            }

            @Override
            public boolean allowInsert(InternalInventory inv, int slot, ItemStack itemstack) {
                var cardItem = itemstack.getItem();
                return getInstalledUpgrades(cardItem) < getMaxInstalled(cardItem);
            }
        }
    }
}
