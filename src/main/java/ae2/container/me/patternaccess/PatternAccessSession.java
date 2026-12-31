package ae2.container.me.patternaccess;

import ae2.api.config.ShowPatternProviders;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.inventories.InternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.container.AEBaseContainer;
import ae2.core.gui.PatternContainerGuiReturnContext;
import ae2.core.network.ClientboundPacket;
import ae2.core.network.clientbound.ClearPatternAccessTerminalPacket;
import ae2.core.network.clientbound.PatternAccessTerminalInfoPacket;
import ae2.core.network.clientbound.PatternAccessTerminalPacket;
import ae2.core.worlddata.PatternProviderMappingData.ProviderReference;
import ae2.helpers.InventoryAction;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternInventory;
import ae2.helpers.patternprovider.PatternInventory.Transfer;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.CraftingService;
import ae2.parts.AEBasePart;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Shared server-side behavior for containers that expose pattern provider inventories.
 * <p>
 * PAT and PEAT own their GUI-specific state. This support owns only provider discovery, provider state indexes,
 * provider inventory interaction, server validation, and packet emission.
 */
public final class PatternAccessSession<C extends AEBaseContainer & IPatternAccess> {
    private static final int MAX_CUSTOM_NAME_LENGTH = 32;
    private static final int PROVIDER_DIRECTORY_SCAN_INTERVAL_TICKS = 10;
    private static long inventorySerial = Long.MIN_VALUE;

    private final Supplier<@Nullable IGrid> gridSupplier;
    private final Supplier<ShowPatternProviders> shownProvidersSupplier;
    private final Supplier<@Nullable World> worldSupplier;
    private final Predicate<Slot> sourceSlotAllowed;
    private final Consumer<ClientboundPacket> packetSender;
    private final PlayerHandAccess playerHandAccess;
    private final C ownerContainer;
    private Reference2ObjectMap<PatternContainer, ContainerTracker> diList = new Reference2ObjectLinkedOpenHashMap<>();
    private Long2ObjectOpenHashMap<ContainerTracker> byId = new Long2ObjectOpenHashMap<>();
    private final ReferenceSet<PatternContainer> pinnedHosts = new ReferenceOpenHashSet<>();
    private final Reference2LongOpenHashMap<PatternContainer> providerIdentityOrdinals = new Reference2LongOpenHashMap<>();
    @Nullable
    private IGrid observedGrid;
    @Nullable
    private List<PatternContainer> observedProviders;
    @Nullable
    private ShowPatternProviders observedShownProviders;
    private long nextProviderIdentityOrdinal;
    private int ticksUntilProviderDirectoryScan;
    private boolean providerDirectoryInitialized;

    public PatternAccessSession(Supplier<@Nullable IGrid> gridSupplier,
                                Supplier<ShowPatternProviders> shownProvidersSupplier,
                                Supplier<@Nullable World> worldSupplier,
                                Predicate<Slot> sourceSlotAllowed,
                                Consumer<ClientboundPacket> packetSender,
                                PlayerHandAccess playerHandAccess,
                                C ownerContainer) {
        this.gridSupplier = gridSupplier;
        this.shownProvidersSupplier = shownProvidersSupplier;
        this.worldSupplier = worldSupplier;
        this.sourceSlotAllowed = sourceSlotAllowed;
        this.packetSender = packetSender;
        this.playerHandAccess = playerHandAccess;
        this.ownerContainer = ownerContainer;
        this.providerIdentityOrdinals.defaultReturnValue(-1);
    }

    @Nullable
    static InternalInventory getVisibleInventory(PatternContainer container, ShowPatternProviders shownProviders,
                                                boolean pinned, ActivePatternProviderDirectory directory) {
        boolean visible = container.isVisibleInTerminal();
        if (!isVisibleInPatternAccess(visible, shownProviders)) return null;

        var inventory = container.getTerminalPatternInventory();
        if (container.isReadOnly() && inventory.isEmpty()) return null;
        if (shownProviders == ShowPatternProviders.NOT_FULL && !pinned
            && directory.getEmptySlots(container, inventory) == 0) {
            return null;
        }
        return inventory;
    }

    private static boolean isVisibleInPatternAccess(boolean visible, ShowPatternProviders shownProviders) {
        return switch (shownProviders) {
            case VISIBLE, NOT_FULL -> visible;
            case HIDDEN -> !visible;
            case ALL -> true;
        };
    }

    private static boolean isAcceptedByContainer(PatternContainer container, @Nullable IPatternDetails details) {
        return details != null && (details instanceof IAssemblerPattern) == container.isAssemblerPatternContainer();
    }

    private static int compareProviderEntries(ProviderDirectoryEntry left, ProviderDirectoryEntry right) {
        int comparison = Long.compare(left.sortBy(), right.sortBy());
        if (comparison != 0) {
            return comparison;
        }
        comparison = compareProviderReferences(left.reference(), right.reference());
        if (comparison != 0) {
            return comparison;
        }
        return Long.compare(left.identityOrdinal(), right.identityOrdinal());
    }

    private static int compareProviderReferences(@Nullable ProviderReference left,
                                                 @Nullable ProviderReference right) {
        if (left == right) {
            return 0;
        }
        if (left == null) {
            return 1;
        }
        if (right == null) {
            return -1;
        }
        int comparison = Integer.compare(left.dimension(), right.dimension());
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(left.pos(), right.pos());
        return comparison != 0 ? comparison : Integer.compare(left.side(), right.side());
    }

    @Nullable
    private static ProviderReference getProviderLocation(PatternContainer container) {
        if (container instanceof TileEntity tile) {
            return getProviderLocation(tile, null);
        }
        if (container instanceof AEBasePart part) {
            return getProviderLocation(part.getTileEntity(), part.getSide());
        }
        if (container instanceof PatternProviderLogicHost host) {
            return getProviderLocation(host.getTileEntity(), null);
        }
        return null;
    }

    @Nullable
    private static ProviderReference getProviderLocation(@Nullable TileEntity tile, @Nullable EnumFacing side) {
        if (tile == null || tile.getWorld() == null) {
            return null;
        }

        return new ProviderReference(tile.getWorld().provider.getDimension(), tile.getPos().toLong(),
            side == null ? -1 : side.ordinal());
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    private static boolean isValidCustomName(@Nullable String name) {
        return name != null && name.length() <= MAX_CUSTOM_NAME_LENGTH;
    }

    public void updateProviderVisibility() {
        updateProviderVisibility(this.gridSupplier.get(), null);
    }

    public void updateProviderVisibility(@Nullable List<PatternContainer> discovery) {
        updateProviderVisibility(discovery == null ? null : this.gridSupplier.get(), discovery);
    }

    private void updateProviderVisibility(@Nullable IGrid grid, @Nullable List<PatternContainer> discovery) {
        if (grid == null) {
            if (this.observedGrid != null) {
                this.pinnedHosts.clear();
                this.providerIdentityOrdinals.clear();
                this.byId.clear();
                this.diList.clear();
                this.observedGrid = null;
                this.observedProviders = null;
                this.packetSender.accept(new ClearPatternAccessTerminalPacket());
            }
            return;
        }

        var shown = getShownProviders();
        var directory = grid.getService(ActivePatternProviderDirectory.class);
        var discovered = discovery == null ? directory.getActiveProviders() : discovery;
        if (grid == this.observedGrid && shown == this.observedShownProviders
            && discovered == this.observedProviders && --this.ticksUntilProviderDirectoryScan > 0
            && sendIncrementalUpdate()) return;

        if (grid != this.observedGrid) {
            this.pinnedHosts.clear();
            this.providerIdentityOrdinals.clear();
        }
        boolean reset = grid != this.observedGrid || !this.providerDirectoryInitialized;
        var providers = collectPatternAccessProviders(discovered, shown, directory, reset);
        this.observedGrid = grid;
        this.observedProviders = discovered;
        this.observedShownProviders = shown;
        this.ticksUntilProviderDirectoryScan = PROVIDER_DIRECTORY_SCAN_INTERVAL_TICKS;
        if (!reset && matchesDirectory(providers) && sendIncrementalUpdate()) return;

        providers.sort((a, b) -> compareProviderEntries(a.provider, b.provider));
        synchronizeDirectory(providers, reset || !this.providerDirectoryInitialized);
    }

    private boolean matchesDirectory(ObjectArrayList<ContainerTracker> providers) {
        int size = providers.size();
        if (size != this.diList.size()) return false;
        Object[] entries = providers.elements();
        for (int i = 0; i < size; i++) {
            var tracker = (ContainerTracker) entries[i];
            if (this.diList.get(tracker.container) != tracker) return false;
        }
        return true;
    }

    public void openProvider(EntityPlayer player, long inventoryId) {
        ProviderActionContext actionContext = createProviderActionContext();
        ContainerTracker tracker = getCurrentProviderTracker(actionContext, inventoryId);
        if (tracker == null) {
            return;
        }

        PatternContainerGuiReturnContext.openFromPatternAccessTerminal(player, this.ownerContainer,
            () -> tracker.container.openTerminalPatternContainerGui(player));
    }

    public void renameProvider(long inventoryId, @Nullable String name) {
        if (!isValidCustomName(name)) {
            return;
        }

        ProviderActionContext actionContext = createProviderActionContext();
        ContainerTracker tracker = getCurrentProviderTracker(actionContext, inventoryId);
        if (tracker == null || !tracker.container.canEditTerminalName()) {
            return;
        }

        tracker.container.setTerminalCustomName(name);
        refreshDirectory();
    }

    public void renameGroup(long @Nullable [] inventoryIds, @Nullable String name) {
        if (inventoryIds == null || !isValidCustomName(name)) {
            return;
        }
        if (inventoryIds.length > this.byId.size()) {
            return;
        }
        ProviderActionContext actionContext = createProviderActionContext();
        if (actionContext == null) {
            return;
        }

        LongOpenHashSet visited = new LongOpenHashSet(inventoryIds.length);
        boolean changedAny = false;
        for (long inventoryId : inventoryIds) {
            if (!visited.add(inventoryId)) {
                continue;
            }
            ContainerTracker tracker = getCurrentProviderTracker(actionContext, inventoryId);
            if (tracker == null || !tracker.container.canEditTerminalName()) {
                continue;
            }
            tracker.container.setTerminalCustomName(name);
            changedAny = true;
        }

        if (changedAny) {
            refreshDirectory();
        }
    }

    public void renameGroup(@Nullable RenamePatternGroupPayload payload) {
        if (payload == null) {
            return;
        }
        renameGroup(payload.inventoryIds(), payload.name());
    }

    public void toggleProviderVisibility(long inventoryId) {
        ProviderActionContext actionContext = createProviderActionContext();
        ContainerTracker tracker = getCurrentProviderTracker(actionContext, inventoryId);
        if (tracker == null || !tracker.container.canModifyTerminalVisibility()) {
            return;
        }

        boolean visible = tracker.container.isVisibleInTerminal();
        tracker.container.setTerminalVisibility(!visible);
        refreshDirectory();
    }

    public void renameProvider(@Nullable RenamePatternProviderPayload payload) {
        if (payload == null) {
            return;
        }
        renameProvider(payload.inventoryId(), payload.name());
    }

    public boolean doAction(EntityPlayerMP player, InventoryAction action, int slot, long id) {
        var context = createProviderActionContext();
        var tracker = getCurrentProviderTracker(context, id);
        if (tracker == null) return this.byId.containsKey(id);
        var inventory = tracker.server;
        if (tracker.container.isReadOnly() || slot < 0 || slot >= inventory.size()) return true;

        ItemStack inSlot = inventory.getStackInSlot(slot);
        ItemStack carried = this.playerHandAccess.getCarried();
        switch (action) {
            case PICKUP_OR_SET_DOWN, SPLIT_OR_PLACE_SINGLE -> {
                boolean single = action == InventoryAction.SPLIT_OR_PLACE_SINGLE;
                if (carried.isEmpty()) {
                    if (!inSlot.isEmpty()) {
                        int amount = single ? (inSlot.getCount() + 1) / 2 : inSlot.getCount();
                        this.playerHandAccess.setCarried(inventory.extractItem(slot, amount, false));
                    }
                } else if (inSlot.isEmpty() || !single && carried.getCount() == 1) {
                    insertOrSwap(tracker, slot, player.world, context.grid, carried, inSlot, single);
                }
            }
            case SHIFT_CLICK, PICKUP_SINGLE ->
                moveToPlayer(player, inventory, slot, action == InventoryAction.PICKUP_SINGLE);
            case MOVE_REGION -> {
                if (context.grid.getCraftingService() instanceof CraftingService crafting) {
                    crafting.batchPatternChanges(() -> {
                        moveRegion(player, inventory);
                        return null;
                    });
                } else {
                    moveRegion(player, inventory);
                }
            }
            case CREATIVE_DUPLICATE -> {
                if (player.capabilities.isCreativeMode && carried.isEmpty()) {
                    this.playerHandAccess.setCarried(inSlot.copy());
                }
            }
            default -> {
            }
        }
        return true;
    }

    private void insertOrSwap(ContainerTracker tracker, int slot, World level, IGrid grid, ItemStack carried,
                              ItemStack inSlot, boolean single) {
        var inventory = tracker.server;
        var pattern = Transfer.decode(carried, level, grid);
        if (pattern == null || pattern.isAssembler() != tracker.container.isAssemblerPatternContainer()) return;

        if (inventory instanceof PatternInventory.Active active) {
            if (!active.setPattern(slot, pattern, inSlot)) return;
            if (carried.getCount() == 1) this.playerHandAccess.setCarried(inSlot);
            else carried.shrink(1);
        } else if (inSlot.isEmpty()) {
            var remainder = inventory.insertItem(slot, single ? pattern.key().toStack() : carried, false);
            if (single) {
                if (remainder.isEmpty()) carried.shrink(1);
            } else {
                this.playerHandAccess.setCarried(remainder);
            }
        } else {
            // Third-party inventories may enforce additional rules in insertItem.
            inventory.setItemDirect(slot, ItemStack.EMPTY);
            boolean inserted = false;
            try {
                inserted = inventory.insertItem(slot, carried, false).isEmpty();
            } finally {
                if (!inserted) inventory.setItemDirect(slot, inSlot);
            }
            if (inserted) this.playerHandAccess.setCarried(inSlot);
        }
    }

    private static void moveRegion(EntityPlayerMP player, InternalInventory inventory) {
        for (int slot = 0, size = inventory.size(); slot < size; slot++) {
            moveToPlayer(player, inventory, slot, false);
        }
    }

    private static void moveToPlayer(EntityPlayerMP player, InternalInventory inventory, int slot, boolean single) {
        var stack = inventory.getStackInSlot(slot);
        if (stack.isEmpty()) return;
        var remainder = stack.copy();
        int offered = single ? 1 : stack.getCount();
        remainder.setCount(offered);
        player.inventory.addItemStackToInventory(remainder);
        int moved = offered - remainder.getCount();
        if (moved == 0) return;
        int left = stack.getCount() - moved;
        if (left > 0) remainder.setCount(left);
        inventory.setItemDirect(slot, left == 0 ? ItemStack.EMPTY : remainder);
    }

    private boolean sendIncrementalUpdate() {
        for (var it = Reference2ObjectMaps.fastIterator(this.diList); it.hasNext(); ) {
            var tracker = it.next().getValue();
            if (tracker.hasInventorySizeChanged()) return false;
            var packet = tracker.createUpdatePacket();
            if (packet == null) continue;
            if (!sendPatternAccessPacket(packet)) return false;
            tracker.synchronizeClientSnapshot();
        }
        return true;
    }

    public void quickMovePattern(@Nullable EntityPlayerMP player, Slot sourceSlot, LongList allowedPatternContainerIds,
                                 LongList allowedPatternSlots) {
        if (!this.sourceSlotAllowed.test(sourceSlot)) return;
        var context = createProviderActionContext();
        if (context == null) return;

        ItemStack stack = sourceSlot.getStack();
        var pattern = Transfer.decode(stack, player != null ? player.world : this.worldSupplier.get(), context.grid);
        if (pattern == null) return;
        if (pattern.isAssembler()) {
            quickMoveAssemblerPattern(context, sourceSlot, pattern);
            return;
        }

        // Validate the entire visible group before moving anything. A provider normally spans several rows.
        int count = Math.min(allowedPatternContainerIds.size(), allowedPatternSlots.size());
        if (count == 0) return;
        long[] ids = allowedPatternContainerIds instanceof LongArrayList list
            ? list.elements() : allowedPatternContainerIds.toLongArray();
        long[] slots = allowedPatternSlots instanceof LongArrayList list
            ? list.elements() : allowedPatternSlots.toLongArray();
        var targets = new ContainerTracker[count];
        PatternContainerGroup group = null;
        ContainerTracker target = null;
        int limit = 0;
        long previousId = 0;
        for (int i = 0; i < count; i++) {
            long id = ids[i];
            if (i == 0 || id != previousId) {
                previousId = id;
                target = getCurrentProviderTracker(context, id);
                if (target != null) {
                    if (target.container.isAssemblerPatternContainer() || target.container.isReadOnly()) {
                        target = null;
                    } else if (group == null) {
                        group = target.provider.group();
                    } else if (!group.equals(target.provider.group())) {
                        return;
                    }
                    if (target != null && containsPattern(target, pattern)) target = null;
                    if (target != null) limit = target.server.size();
                }
            }
            if (slots[i] >= 0 && slots[i] < limit) targets[i] = target;
        }

        // Stackable third-party patterns may be distributed once per provider, even for interleaved ids.
        var used = stack.getCount() > 1 ? new ReferenceOpenHashSet<ContainerTracker>() : null;
        for (int i = 0; i < count; i++) {
            target = targets[i];
            if (target == null || used != null && used.contains(target)) continue;
            int slot = (int) slots[i];
            if (target.server.getStackInSlot(slot).isEmpty() && insertPattern(target.server, slot, pattern)) {
                sourceSlot.decrStackSize(1);
                if (used == null || sourceSlot.getStack().isEmpty()) return;
                used.add(target);
            }
        }
    }

    private void refreshDirectory() {
        this.ticksUntilProviderDirectoryScan = 0;
        updateProviderVisibility();
    }

    private void scheduleProviderDirectoryRebuild() {
        this.providerDirectoryInitialized = false;
        this.ticksUntilProviderDirectoryScan = 0;
    }

    private void synchronizeDirectory(ObjectArrayList<ContainerTracker> providers, boolean reset) {
        int count = providers.size();
        var nextTrackers = new Reference2ObjectLinkedOpenHashMap<PatternContainer, ContainerTracker>(count);
        var nextTrackersById = new Long2ObjectOpenHashMap<ContainerTracker>(count);
        var trackers = new ObjectArrayList<ContainerTracker>();
        var packets = new ObjectArrayList<ClientboundPacket>();
        Object[] entries = providers.elements();
        for (int i = 0; i < count; i++) {
            var tracker = (ContainerTracker) entries[i];
            if (this.diList.get(tracker.container) != tracker) trackers.add(tracker);
            nextTrackers.put(tracker.container, tracker);
            nextTrackersById.put(tracker.serverId, tracker);
        }

        Object[] updated = trackers.elements();
        int updates = trackers.size();
        for (int i = 0; i < updates; i++) {
            var tracker = (ContainerTracker) updated[i];
            List<ClientboundPacket> updatePackets = PatternAccessTerminalPacket.createPackets(
                tracker.createFullPacket(), this.ownerContainer.windowId);
            if (updatePackets == null) {
                this.packetSender.accept(new ClearPatternAccessTerminalPacket());
                scheduleProviderDirectoryRebuild();
                return;
            }
            packets.addAll(updatePackets);
            PatternAccessTerminalInfoPacket infoPacket = tracker.createInfoPacket();
            if (infoPacket != null) {
                packets.add(infoPacket);
            }
        }

        if (reset) {
            this.packetSender.accept(new ClearPatternAccessTerminalPacket());
        } else {
            for (var it = Reference2ObjectMaps.fastIterator(this.diList); it.hasNext(); ) {
                var previous = it.next().getValue();
                if (!nextTrackers.containsKey(previous.container)) {
                    this.packetSender.accept(new ClearPatternAccessTerminalPacket(previous.serverId));
                }
            }
        }
        this.providerDirectoryInitialized = true;
        this.byId = nextTrackersById;
        this.diList = nextTrackers;
        ListIteration.forEach(packets, this.packetSender);
        for (int i = 0; i < updates; i++) {
            ((ContainerTracker) updated[i]).synchronizeClientSnapshot();
        }
        if (!reset && !sendIncrementalUpdate()) {
            scheduleProviderDirectoryRebuild();
        }
    }

    private boolean sendPatternAccessPacket(PatternAccessTerminalPacket packet) {
        List<ClientboundPacket> packets = PatternAccessTerminalPacket.createPackets(packet, this.ownerContainer.windowId);
        if (packets == null) {
            this.packetSender.accept(new ClearPatternAccessTerminalPacket());
            scheduleProviderDirectoryRebuild();
            return false;
        }
        ListIteration.forEach(packets, this.packetSender);
        return true;
    }

    private long getOrCreateProviderIdentityOrdinal(PatternContainer container) {
        long ordinal = this.providerIdentityOrdinals.getLong(container);
        if (ordinal >= 0) {
            return ordinal;
        }
        ordinal = this.nextProviderIdentityOrdinal;
        this.nextProviderIdentityOrdinal = Math.incrementExact(this.nextProviderIdentityOrdinal);
        this.providerIdentityOrdinals.put(container, ordinal);
        return ordinal;
    }

    private ObjectArrayList<ContainerTracker> collectPatternAccessProviders(
        List<PatternContainer> discoveredProviders, ShowPatternProviders shownProviders,
        ActivePatternProviderDirectory directory, boolean reset) {
        boolean pin = shownProviders == ShowPatternProviders.NOT_FULL;
        if (!pin) this.pinnedHosts.clear();

        int size = discoveredProviders.size();
        var providers = new ObjectArrayList<ContainerTracker>(size);
        ListIteration.forEach(discoveredProviders, container -> {
            long identityOrdinal = getOrCreateProviderIdentityOrdinal(container);
            var inventory = getVisibleInventory(container, shownProviders, pinnedHosts.contains(container), directory);
            if (inventory == null) return;
            var provider = ProviderDirectoryEntry.of(container, identityOrdinal, inventory.size());
            var tracker = reset ? null : this.diList.get(container);
            if (tracker == null || !tracker.provider.equals(provider) || !tracker.bindInventory(inventory)) {
                long serverId = tracker == null ? inventorySerial++ : tracker.serverId;
                tracker = new ContainerTracker(provider, inventory, this.worldSupplier.get(),
                    PatternDetailsHelper::decodePattern, serverId);
            }
            providers.add(tracker);
            if (pin) this.pinnedHosts.add(container);
        });

        // Every discovered host now has an ordinal. Only a removal can leave extra entries.
        if (this.providerIdentityOrdinals.size() > size) {
            Predicate<PatternContainer> removed;
            if (discoveredProviders == directory.getActiveProviders()) {
                removed = container -> !directory.isActiveProvider(container);
            } else {
                var discovered = new ReferenceOpenHashSet<>(discoveredProviders);
                removed = container -> !discovered.contains(container);
            }
            this.pinnedHosts.removeIf(removed);
            this.providerIdentityOrdinals.keySet().removeIf(removed);
        }
        return providers;
    }

    private ShowPatternProviders getShownProviders() {
        return this.shownProvidersSupplier.get();
    }

    @Nullable
    private ProviderActionContext createProviderActionContext() {
        IGrid grid = this.gridSupplier.get();
        if (grid == null || grid != this.observedGrid) {
            return null;
        }

        return new ProviderActionContext(grid, getShownProviders(), grid.getService(ActivePatternProviderDirectory.class));
    }

    @Nullable
    private ContainerTracker getCurrentProviderTracker(@Nullable ProviderActionContext context, long inventoryId) {
        var tracker = this.byId.get(inventoryId);
        return tracker != null && context != null && isCurrentProvider(context, tracker) ? tracker : null;
    }

    private boolean isCurrentProvider(ProviderActionContext context, ContainerTracker tracker) {
        var container = tracker.container;
        if (!context.directory.isActiveProvider(container) || container.getGrid() != context.grid) return false;
        var inventory = getVisibleInventory(container, context.shownProviders, pinnedHosts.contains(container),
            context.directory);
        if (inventory == null) return false;
        if (!tracker.bindInventory(inventory)) {
            this.ticksUntilProviderDirectoryScan = 0;
            return false;
        }
        return true;
    }

    private void quickMoveAssemblerPattern(ProviderActionContext context, Slot sourceSlot, Transfer pattern) {
        for (var it = Reference2ObjectMaps.fastIterator(this.diList); it.hasNext(); ) {
            var tracker = it.next().getValue();
            var container = tracker.container;
            if (!container.isAssemblerPatternContainer() || container.isReadOnly()
                || !isCurrentProvider(context, tracker) || containsPattern(tracker, pattern)) continue;

            var inventory = tracker.server;
            if (inventory instanceof VersionedInternalInventory && context.directory.getEmptySlots(container, inventory) == 0)
                continue;
            for (int slot = 0, size = inventory.size(); slot < size; slot++) {
                if (inventory.getStackInSlot(slot).isEmpty() && insertPattern(inventory, slot, pattern)) {
                    sourceSlot.decrStackSize(1);
                    if (sourceSlot.getStack().isEmpty()) return;
                    break;
                }
            }
        }
    }

    private static boolean containsPattern(ContainerTracker target, Transfer pattern) {
        return target.server instanceof PatternInventory.Active active
            ? active.contains(pattern.key()) : target.container.containsPattern(pattern.key());
    }

    private static boolean insertPattern(InternalInventory inventory, int slot, Transfer pattern) {
        if (inventory instanceof PatternInventory.Active active) {
            return active.setPattern(slot, pattern, ItemStack.EMPTY);
        }
        return inventory.insertItem(slot, pattern.key().toStack(), false).isEmpty();
    }

    public interface PlayerHandAccess {
        ItemStack getCarried();

        void setCarried(ItemStack stack);
    }

    @FunctionalInterface
    interface PatternDecoder {
        @Nullable
        IPatternDetails decode(ItemStack stack, @Nullable World level);
    }

    public record RenamePatternProviderPayload(long inventoryId, String name) {
    }

    public record RenamePatternGroupPayload(long[] inventoryIds, String name) {
    }

    private record ProviderActionContext(IGrid grid, ShowPatternProviders shownProviders,
                                         ActivePatternProviderDirectory directory) {
    }

    record ProviderDirectoryEntry(PatternContainer container, long identityOrdinal, long sortBy,
                                  PatternContainerGroup group, int inventorySize,
                                  boolean visibleInTerminal,
                                  boolean canEditTerminalName, boolean canModifyTerminalVisibility,
                                  boolean readOnly,
                                  @Nullable ProviderReference reference) {

        private static ProviderDirectoryEntry of(PatternContainer container, long identityOrdinal, int size) {
            return new ProviderDirectoryEntry(container, identityOrdinal, container.getTerminalSortOrder(),
                container.getTerminalGroup(), size,
                container.isVisibleInTerminal(), container.canEditTerminalName(),
                container.canModifyTerminalVisibility(), container.isReadOnly(), getProviderLocation(container));
        }
    }

    static final class ContainerTracker {
        private final ProviderDirectoryEntry provider;
        private final ItemStack[] decodedStacks;
        private final boolean[] acceptedSlots;
        private final PatternContainer container;
        private final long serverId;
        private InternalInventory server;
        private final ItemStack[] client;
        private Int2ObjectMap<ItemStack> preparedSlots;
        @Nullable
        private final World level;
        private final PatternDecoder patternDecoder;
        private boolean contentsVersionKnown;
        private long contentsVersion;
        private long preparedVersion;
        private boolean assemblerContainer;

        ContainerTracker(ProviderDirectoryEntry provider, InternalInventory inventory,
                         @Nullable World level, PatternDecoder patternDecoder,
                         long serverId) {
            this.container = provider.container();
            this.provider = provider;
            this.serverId = serverId;
            this.server = inventory;
            int size = provider.inventorySize();
            this.client = new ItemStack[size];
            Arrays.fill(this.client, ItemStack.EMPTY);
            boolean nativeInventory = this.server instanceof PatternInventory.Active;
            this.decodedStacks = nativeInventory ? null : new ItemStack[size];
            this.acceptedSlots = nativeInventory ? null : new boolean[size];
            this.assemblerContainer = this.container.isAssemblerPatternContainer();
            this.level = level;
            this.patternDecoder = patternDecoder;
        }

        private static boolean isDifferent(ItemStack a, ItemStack b) {
            return a != b && !ItemStack.areItemStacksEqual(a, b);
        }

        // A provider may expose the same slots through a fresh facade on every lookup. Keep the
        // client snapshot and decoded slots, but never compare revisions across distinct views.
        private boolean bindInventory(InternalInventory inventory) {
            if (inventory.size() != client.length) return false;
            if (server == inventory) return true;
            if ((server instanceof PatternInventory.Active) != (inventory instanceof PatternInventory.Active)) return false;
            server = inventory;
            contentsVersionKnown = false;
            return true;
        }

        PatternAccessTerminalPacket createFullPacket() {
            this.preparedVersion = currentContentsVersion();
            int size = this.client.length;
            this.preparedSlots = new Int2ObjectOpenHashMap<>(size);
            for (int i = 0; i < size; i++) {
                ItemStack stack = getVisibleStack(i);
                if (!stack.isEmpty()) this.preparedSlots.put(i, stack);
            }
            return PatternAccessTerminalPacket.fullUpdate(this.serverId, size, provider.sortBy(),
                provider.canEditTerminalName(), provider.canModifyTerminalVisibility(), provider.readOnly(),
                provider.group(), this.preparedSlots);
        }

        @Nullable
        PatternAccessTerminalPacket createUpdatePacket() {
            long version = currentContentsVersion();
            boolean assembler = this.container.isAssemblerPatternContainer();
            if (assembler != this.assemblerContainer) {
                if (this.decodedStacks != null) Arrays.fill(this.decodedStacks, null);
                this.assemblerContainer = assembler;
            } else if (this.contentsVersionKnown && version == this.contentsVersion) {
                return null;
            }

            Int2ObjectMap<ItemStack> changes = null;
            for (int i = 0; i < this.client.length; i++) {
                var stack = getVisibleStack(i);
                if (isDifferent(stack, this.client[i])) {
                    if (changes == null) changes = new Int2ObjectOpenHashMap<>(2);
                    changes.put(i, stack);
                }
            }
            if (changes == null) {
                this.contentsVersion = version;
                this.contentsVersionKnown = this.server instanceof VersionedInternalInventory;
                return null;
            }
            this.preparedVersion = version;
            this.preparedSlots = changes;
            return PatternAccessTerminalPacket.incrementalUpdate(this.serverId, changes);
        }

        private boolean hasInventorySizeChanged() {
            return this.client.length != this.server.size();
        }

        void synchronizeClientSnapshot() {
            for (var it = Int2ObjectMaps.fastIterator(this.preparedSlots); it.hasNext(); ) {
                var entry = it.next();
                this.client[entry.getIntKey()] = entry.getValue();
            }
            this.preparedSlots = null;
            this.contentsVersion = this.preparedVersion;
            this.contentsVersionKnown = this.server instanceof VersionedInternalInventory;
        }

        private long currentContentsVersion() {
            return this.server instanceof VersionedInternalInventory inventory
                ? inventory.getContentsVersion() : 0;
        }

        @Nullable
        private PatternAccessTerminalInfoPacket createInfoPacket() {
            var reference = provider.reference();
            if (reference == null) return null;
            EnumFacing face = reference.side() < 0 ? null : EnumFacing.byIndex(reference.side());
            return new PatternAccessTerminalInfoPacket(this.serverId, reference.dimension(),
                BlockPos.fromLong(reference.pos()), face);
        }

        private ItemStack getVisibleStack(int slot) {
            if (this.server instanceof PatternInventory.Active active) {
                return active.getDisplayStack(slot, this.assemblerContainer);
            }
            ItemStack stack = this.server.getStackInSlot(slot);
            var previous = this.decodedStacks[slot];
            if (previous == null || isDifferent(stack, previous)) {
                this.decodedStacks[slot] = stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
                this.acceptedSlots[slot] = !stack.isEmpty()
                    && isAcceptedByContainer(this.container, this.patternDecoder.decode(stack, this.level));
            }
            return this.acceptedSlots[slot] ? this.decodedStacks[slot] : ItemStack.EMPTY;
        }
    }

}
