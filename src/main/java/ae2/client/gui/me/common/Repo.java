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

package ae2.client.gui.me.common;

import ae2.api.config.PinDisplayMode;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.ViewItems;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.AEKeyType;
import ae2.client.gui.me.search.RepoSearch;
import ae2.client.gui.widgets.IScrollSource;
import ae2.client.gui.widgets.ISortSource;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.common.IClientRepo;
import ae2.core.AELog;
import ae2.util.CollectionLoops;
import ae2.util.prioritylist.IPartitionList;
import com.google.common.collect.BiMap;
import com.google.common.collect.HashBiMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongLongPair;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.item.Item;
import net.minecraft.item.crafting.Ingredient;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * For showing the network content of a storage channel, this class will maintain a client-side copy of the current
 * server-side storage, which is continuously synchronized to the client while it is open.
 */
public class Repo implements IClientRepo {
    public static final Comparator<GridInventoryEntry> AMOUNT_ASC = Comparator
        .comparingDouble((GridInventoryEntry entry) -> {
            var what = Objects.requireNonNull(entry.what());
            return ((double) entry.storedAmount()) / ((double) what.getAmountPerUnit());
        });
    public static final Comparator<GridInventoryEntry> AMOUNT_DESC = AMOUNT_ASC.reversed();
    private static final int NO_USER_PIN_SLOT = -1;
    /**
     * Serials at or below this value belong to client-only entries; the server only hands out positive serials and
     * uses -1 for "no entry".
     */
    private static final long FIRST_FLOW_ONLY_SERIAL = -2;
    private static final Comparator<GridInventoryEntry> PINNED_ROW_COMPARATOR = Comparator.comparing(entry -> {
        var pinInfo = PinnedKeys.getCraftingPinInfo(entry.what());
        return pinInfo != null ? pinInfo.since : Instant.MAX;
    });
    private final BiMap<Long, GridInventoryEntry> entries = HashBiMap.create();
    private final ObjectArrayList<GridInventoryEntry> view = new ObjectArrayList<>();
    private final ObjectArrayList<GridInventoryEntry> pinnedSlots = new ObjectArrayList<>();
    private final IntArrayList pinnedSlotUserSlotIndexes = new IntArrayList();
    private final ObjectArrayList<GridInventoryEntry> scrollableUserPinSlots = new ObjectArrayList<>();
    private final IntArrayList scrollableUserPinSlotIndexes = new IntArrayList();
    private final ObjectArrayList<GridInventoryEntry> craftingPinnedEntries = new ObjectArrayList<>();
    private final ObjectArrayList<GridInventoryEntry> playerPinnedEntries = new ObjectArrayList<>();
    private final Map<AEKey, PinnedKeys.PinReason> pinnedReasons = new Object2ObjectOpenHashMap<>();
    private final AEKey2LongMap flowOnlySerials = new AEKey2LongMap.OpenHashMap();
    /**
     * Entries by item ID to speed up ingredient matching.
     */
    private final Int2ObjectOpenHashMap<ObjectArrayList<GridInventoryEntry>> entriesByItemId = new Int2ObjectOpenHashMap<>();
    /**
     * Live server entries keyed by AEKey so a frozen view can resolve the current serial.
     */
    private final Object2ObjectOpenHashMap<AEKey, GridInventoryEntry> liveEntriesByKey = new Object2ObjectOpenHashMap<>();
    @Nullable
    private Object2IntOpenHashMap<AEKey> craftableSerialCounts;
    private final RepoSearch search = new RepoSearch();
    private final KeySorters keySorters = new KeySorters(search::formattedName);
    private final RepoOrder order = new RepoOrder();
    private final IScrollSource src;
    @Nullable
    private final ISortSource sortSrc;
    private Map<AEKey, LongLongPair> flowRates = new Object2ObjectOpenHashMap<>();
    private long flowSourceGeneration = Long.MIN_VALUE;
    private long flowSnapshotId = Long.MIN_VALUE;
    @Nullable
    private FlowPageAssembly flowPages;
    private long nextFlowOnlySerial = FIRST_FLOW_ONLY_SERIAL;
    private int rowSize = 9;
    private int terminalRows = 1;
    private int pinnedRowCount;
    private int visiblePlayerPinRows;
    private int configuredPlayerPinRows;
    private boolean enabled = false;
    private IPartitionList partitionList;
    private Runnable updateViewListener;
    private boolean paused;

    public Repo(IScrollSource src, @Nullable ISortSource sortSrc) {
        this.src = src;
        this.sortSrc = sortSrc;
    }

    /** Terminals without a storage grid only need the live indexes for ingredient lookups. */
    public static IClientRepo forLookup() {
        return new Repo(() -> 0, null);
    }

    private static boolean takeOverSlotOccupiedByRemovedItem(GridInventoryEntry serverEntry,
                                                             Map<AEKey, IntList> freeSlots, List<GridInventoryEntry> slots) {
        IntList freeSlotIndices = freeSlots.get(serverEntry.what());
        if (freeSlotIndices == null) {
            return false;
        }

        int i = freeSlotIndices.removeInt(freeSlotIndices.size() - 1);
        if (freeSlotIndices.isEmpty()) {
            freeSlots.remove(serverEntry.what());
        }

        slots.set(i, serverEntry);
        return true;
    }

    @Nullable
    private static GridInventoryEntry findPinnedEntry(ObjectArrayList<GridInventoryEntry> entries, AEKey key) {
        Object[] elements = entries.elements();
        for (int i = 0, size = entries.size(); i < size; i++) {
            var entry = (GridInventoryEntry) elements[i];
            if (key.equals(entry.what())) {
                return entry;
            }
        }
        return null;
    }

    private static void addShownKeys(Set<AEKey> shownKeys, ObjectArrayList<GridInventoryEntry> shownEntries) {
        Object[] elements = shownEntries.elements();
        for (int i = 0, size = shownEntries.size(); i < size; i++) {
            shownKeys.add(((GridInventoryEntry) elements[i]).what());
        }
    }

    private static boolean isFlowOnlyEntry(GridInventoryEntry entry) {
        return entry.serial() <= FIRST_FLOW_ONLY_SERIAL;
    }

    private static boolean isExternalSortOrder(SortOrder sortOrder) {
        return sortOrder == SortOrder.INVTWEAKS || sortOrder == SortOrder.HEI;
    }

    public void setPartitionList(IPartitionList partitionList) {
        if (partitionList != this.partitionList) {
            this.partitionList = partitionList;
            this.updateView();
        }
    }

    @Override
    public final void handleUpdate(boolean fullUpdate, List<GridInventoryEntry> entries) {
        if (fullUpdate) {
            if (isPaused()) {
                clearEntries();
            } else {
                clear();
            }
        }

        CollectionLoops.forEach(entries, this::handleUpdate);

        updateView(true);
    }

    private void handleUpdate(GridInventoryEntry serverEntry) {
        var localEntry = entries.get(serverEntry.serial());
        if (localEntry == null) {
            // First time we're seeing this serial -> create new entry
            if (serverEntry.what() == null) {
                AELog.warn("First time seeing serial %s, but incomplete info received", serverEntry.serial());
                return;
            }
            if (serverEntry.isMeaningful()) {
                order.clear();
                entries.put(serverEntry.serial(), serverEntry);
                addEntryByItemId(serverEntry);
            }
            return;
        }

        // Update the local entry
        if (!serverEntry.isMeaningful()) {
            order.clear();
            entries.remove(serverEntry.serial());
            search.invalidate(localEntry.what(), serverEntry.serial());
            removeEntryByItemId(localEntry);
        } else if (serverEntry.what() == null) {
            var updatedEntry = new GridInventoryEntry(
                serverEntry.serial(),
                localEntry.what(),
                serverEntry.storedAmount(),
                serverEntry.requestableAmount(),
                serverEntry.craftable());
            entries.put(serverEntry.serial(), updatedEntry);
            replaceEntryByItemId(localEntry, updatedEntry);
        } else {
            if (!serverEntry.what().equals(localEntry.what())) {
                search.invalidate(localEntry.what(), serverEntry.serial());
            }
            entries.put(serverEntry.serial(), serverEntry);
            replaceEntryByItemId(localEntry, serverEntry);
        }
    }

    private record ViewFilters(ViewItems mode, Set<AEKeyType> keyTypes, boolean lockedPins) {
    }

    private void addEntriesToView(Collection<GridInventoryEntry> entries, ViewFilters filters) {
        if (entries.isEmpty()) return;
        boolean pinned = !PinnedKeys.isEmpty();
        // Locked player slots depend on how many rows crafting pins occupy, including later entries.
        if (pinned && filters.lockedPins()) {
            CollectionLoops.forEach(entries, entry -> {
                if (PinnedKeys.isCraftingPinned(entry.what())) craftingPinnedEntries.add(entry);
            });
        }
        int visiblePinSlots = pinned && filters.lockedPins()
            ? getVisiblePlayerPinRowsForCurrentView() * this.rowSize : Integer.MAX_VALUE;
        CollectionLoops.forEach(entries, entry -> {
            if (pinned && PinnedKeys.isCraftingPinned(entry.what())) {
                if (!filters.lockedPins()) craftingPinnedEntries.add(entry);
                return;
            }
            if (!passesViewFilters(entry, filters)) return;
            int pin = pinned ? PinnedKeys.getPlayerPinSlotIndex(entry.what()) : -1;
            if (pin >= 0 && pin < visiblePinSlots) {
                playerPinnedEntries.add(entry);
            } else {
                this.view.add(entry);
            }
        });
    }

    // Let the next frozen refresh place just this key again, keeping all other entries in order.
    void invalidateFrozenPin(AEKey key) {
        if (!paused) return;
        var previousSlots = PinnedKeys.isPlayerPinned(key) ? view : playerPinnedEntries;
        Object[] elements = previousSlots.elements();
        for (int i = previousSlots.size() - 1; i >= 0; i--) {
            if (key.equals(((GridInventoryEntry) elements[i]).what())) previousSlots.remove(i);
        }
    }

    public final void updateView() {
        updateView(false);
    }

    private void updateView(boolean inventoryUpdate) {
        if (sortSrc == null) return;
        if (search.refreshLanguage()) order.clear();
        // GuiMEStorage materializes its selected key types. Share one snapshot across this refresh only.
        var filters = new ViewFilters(this.sortSrc.getSortDisplay(), this.sortSrc.getSortKeyTypes(),
            this.sortSrc.getPinDisplayMode() == PinDisplayMode.LOCKED_GRID);
        // While the view is paused, we try to only append to the view list in order to avoid mis-clicks by the
        // player due to items shifting under their mouse cursor.
        if (isPaused()) {
            // First pass -> detect and update
            var visibleSerials = new LongOpenHashSet(this.view.size());
            var craftingPinnedFreeSlots = updateEntriesWhilePaused(craftingPinnedEntries, visibleSerials);
            var playerPinnedFreeSlots = updateEntriesWhilePaused(playerPinnedEntries, visibleSerials);
            var viewFreeSlots = updateEntriesWhilePaused(view, visibleSerials);

            var newEntries = new ObjectArrayList<GridInventoryEntry>(this.entries.size() - visibleSerials.size());

            // Collect first because HashBiMap does not provide a stable iteration order.
            for (var serverEntry : entries.values()) {
                if (!visibleSerials.contains(serverEntry.serial())) {
                    newEntries.add(serverEntry);
                }
            }
            newEntries.sort(Comparator.comparingLong(GridInventoryEntry::serial));

            int entriesToAppend = 0;
            Object[] elements = newEntries.elements();
            for (int i = 0, size = newEntries.size(); i < size; i++) {
                var serverEntry = (GridInventoryEntry) elements[i];
                // First, try to find an empty/meaningless slot in the view that is visually indistinguishable
                // and fill it
                if (takeOverSlotOccupiedByRemovedItem(serverEntry, craftingPinnedFreeSlots, craftingPinnedEntries)
                    || takeOverSlotOccupiedByRemovedItem(serverEntry, playerPinnedFreeSlots, playerPinnedEntries)
                    || takeOverSlotOccupiedByRemovedItem(serverEntry, viewFreeSlots, view)) {
                    continue;
                }

                elements[entriesToAppend++] = serverEntry;
            }
            newEntries.size(entriesToAppend);

            addEntriesToView(newEntries, filters);
            addFlowOnlyEntriesToView(filters);
        } else {
            this.view.clear();
            this.craftingPinnedEntries.clear();
            this.playerPinnedEntries.clear();
            this.view.ensureCapacity(this.entries.size());
            var sortOrder = this.sortSrc.getSortBy();
            var sortDir = this.sortSrc.getSortDir();
            // Flow-only rows are absent from the live inventory. External ranks can change independently.
            boolean ordered = order.matches(sortOrder, sortDir);
            // A busy network can invalidate amount order every tick. Sort just the hits until the next edit.
            boolean reuseOrder = filters.mode() != ViewItems.FLOWING && !isExternalSortOrder(sortOrder)
                && (ordered || !inventoryUpdate || search.getSearchString().isEmpty());
            if (reuseOrder && !ordered) {
                order.rebuild(entries.values(), sortOrder, sortDir, getComparator(sortOrder, sortDir));
            }
            addEntriesToView(reuseOrder ? order.entries() : entries.values(), filters);
            addFlowOnlyEntriesToView(filters);
            craftingPinnedEntries.sort(PINNED_ROW_COMPARATOR);
            if (isExternalSortOrder(sortOrder)) {
                Throwable failure = ExternalSortFallback.sort(
                    this.view,
                    getComparator(sortOrder, sortDir),
                    getFallbackComparator(sortDir));
                if (failure != null) {
                    AELog.warn(failure, "External terminal sorting failed for %s; using stable ordering", sortOrder);
                }
            } else if (!reuseOrder) {
                this.view.sort(getComparator(sortOrder, sortDir));
            }
        }

        rebuildPinnedSlots(filters);

        if (this.updateViewListener != null) {
            this.updateViewListener.run();
        }
    }

    /**
     * The server drops keys that are no longer stored, requestable or craftable, but they may still have flow inside
     * the tracking window. Show those keys in the flowing view as zero-amount entries so their flow can still be
     * inspected and located. Interactions with them are ignored, see {@link #resolveInteractionEntry}.
     */
    private void addFlowOnlyEntriesToView(ViewFilters filters) {
        if (filters.mode() != ViewItems.FLOWING || this.flowRates.isEmpty()) {
            if (!flowOnlySerials.isEmpty()) {
                flowOnlySerials.forEachEntry(search::invalidate);
                flowOnlySerials.clear();
            }
            return;
        }
        for (var it = Object2LongMaps.fastIterator(flowOnlySerials); it.hasNext(); ) {
            var entry = it.next();
            if (!flowRates.containsKey(entry.getKey())) {
                search.invalidate(entry.getKey(), entry.getLongValue());
                it.remove();
            }
        }

        var shownKeys = new ObjectOpenHashSet<AEKey>(this.view.size() + this.playerPinnedEntries.size()
            + this.craftingPinnedEntries.size());
        addShownKeys(shownKeys, this.view);
        addShownKeys(shownKeys, this.playerPinnedEntries);
        addShownKeys(shownKeys, this.craftingPinnedEntries);

        for (var what : this.flowRates.keySet()) {
            if (this.liveEntriesByKey.containsKey(what) || shownKeys.contains(what)) {
                continue;
            }
            long serial = this.flowOnlySerials.computeIfAbsent(what, ignored -> this.nextFlowOnlySerial--);
            var entry = new GridInventoryEntry(serial, what, 0, 0, false);
            if (passesViewFilters(entry, filters)) {
                this.view.add(entry);
            }
        }
    }

    private boolean passesViewFilters(GridInventoryEntry entry, ViewFilters filters) {
        AEKey what = Objects.requireNonNull(entry.what());

        if (this.partitionList != null && !this.partitionList.isListed(what)) {
            return false;
        }

        var viewMode = filters.mode();
        if (viewMode == ViewItems.CRAFTABLE && !entry.craftable()) {
            return false;
        }

        if (viewMode == ViewItems.STORED && entry.storedAmount() == 0) {
            return false;
        }

        if (viewMode == ViewItems.FLOWING && !this.flowRates.containsKey(what)) {
            return false;
        }

        if (!filters.keyTypes().contains(what.getType())) {
            return false;
        }

        return search.matches(entry);
    }

    private int getVisiblePlayerPinRowsForCurrentView() {
        int craftingRows = getRowsFor(craftingPinnedEntries.size());
        int maxPlayerRows = Math.max(0, this.terminalRows - 1 - craftingRows);
        return Math.min(PinnedKeys.getPlayerPinRows(), Math.min(PinnedKeys.MAX_PLAYER_PIN_ROWS, maxPlayerRows));
    }

    private void rebuildPinnedSlots(ViewFilters filters) {
        this.pinnedSlots.clear();
        this.pinnedSlotUserSlotIndexes.clear();
        this.scrollableUserPinSlots.clear();
        this.scrollableUserPinSlotIndexes.clear();
        this.pinnedReasons.clear();

        int craftingRows = getRowsFor(craftingPinnedEntries.size());
        this.configuredPlayerPinRows = PinnedKeys.getPlayerPinRows();
        boolean lockedGridPins = filters.lockedPins();
        this.visiblePlayerPinRows = lockedGridPins ? getVisiblePlayerPinRowsForCurrentView() : 0;
        this.pinnedRowCount = craftingRows + this.visiblePlayerPinRows;
        int pinnedSlotCount = this.pinnedRowCount * this.rowSize;
        int playerSlotCount = this.configuredPlayerPinRows * this.rowSize;
        int scrollableUserPinSlotCount = lockedGridPins ? 0 : playerSlotCount;
        this.pinnedSlots.ensureCapacity(pinnedSlotCount);
        this.pinnedSlotUserSlotIndexes.ensureCapacity(pinnedSlotCount);
        this.scrollableUserPinSlots.ensureCapacity(scrollableUserPinSlotCount);
        this.scrollableUserPinSlotIndexes.ensureCapacity(scrollableUserPinSlotCount);

        Object[] elements = craftingPinnedEntries.elements();
        for (int i = 0, size = craftingPinnedEntries.size(); i < size; i++) {
            var entry = (GridInventoryEntry) elements[i];
            pinnedSlots.add(entry);
            pinnedSlotUserSlotIndexes.add(NO_USER_PIN_SLOT);
            pinnedReasons.put(entry.what(), PinnedKeys.PinReason.CRAFTING);
        }
        for (int i = pinnedSlots.size(), end = craftingRows * rowSize; i < end; i++) {
            pinnedSlots.add(null);
            pinnedSlotUserSlotIndexes.add(NO_USER_PIN_SLOT);
        }

        var slots = lockedGridPins ? pinnedSlots : scrollableUserPinSlots;
        var indexes = lockedGridPins ? pinnedSlotUserSlotIndexes : scrollableUserPinSlotIndexes;
        int count = lockedGridPins ? this.visiblePlayerPinRows * this.rowSize : playerSlotCount;
        for (int slotIndex = 0; slotIndex < count; slotIndex++) {
            slots.add(getVisibleUserPinEntry(slotIndex, filters));
            indexes.add(slotIndex);
        }
    }

    @Nullable
    private GridInventoryEntry getVisibleUserPinEntry(int slotIndex, ViewFilters filters) {
        PinnedKeys.PlayerPin pin = PinnedKeys.getPlayerPinSlot(slotIndex);
        if (pin == null || PinnedKeys.isCraftingPinned(pin.key())) {
            return null;
        }

        GridInventoryEntry entry = findPinnedEntry(playerPinnedEntries, pin.key());
        if (entry != null) {
            pinnedReasons.put(pin.key(), PinnedKeys.PinReason.PLAYER);
            return entry;
        }

        GridInventoryEntry fakeEntry = new GridInventoryEntry(-1, pin.key(), 0, 0, false);
        if (passesViewFilters(fakeEntry, filters)) {
            pinnedReasons.put(pin.key(), PinnedKeys.PinReason.PLAYER);
            return fakeEntry;
        }
        return null;
    }

    private int getRowsFor(int entryCount) {
        if (entryCount <= 0) {
            return 0;
        }
        return (entryCount + this.rowSize - 1) / this.rowSize;
    }

    private Map<AEKey, IntList> updateEntriesWhilePaused(ObjectArrayList<GridInventoryEntry> slots,
                                                           LongSet visibleSerials) {
        var freeSlots = new Object2ObjectOpenHashMap<AEKey, IntList>();
        Object[] elements = slots.elements();
        // Highest index first, so taking the last free slot restores the earliest matching position.
        for (int i = slots.size() - 1; i >= 0; i--) {
            var entry = (GridInventoryEntry) elements[i];
            var live = entries.get(entry.serial());
            if (live != null && entry.what().equals(live.what())) {
                elements[i] = live;
                visibleSerials.add(live.serial());
            } else {
                if (entry.isMeaningful()) {
                    elements[i] = new GridInventoryEntry(entry.serial(), entry.what(), 0, 0, false);
                }
                freeSlots.computeIfAbsent(entry.what(), ignored -> new IntArrayList(1)).add(i);
            }
        }
        return freeSlots;
    }

    private Comparator<? super GridInventoryEntry> getComparator(SortOrder sortOrder, SortDir sortDir) {
        if (sortOrder == SortOrder.AMOUNT) {
            return sortDir == SortDir.ASCENDING ? AMOUNT_ASC : AMOUNT_DESC;
        }

        return Comparator.comparing(GridInventoryEntry::what, keySorters.getComparator(sortOrder, sortDir))
                         .thenComparingLong(GridInventoryEntry::serial);
    }

    private Comparator<? super GridInventoryEntry> getFallbackComparator(SortDir sortDir) {
        return Comparator.comparing(GridInventoryEntry::what, keySorters.typeGroupedFallback(sortDir))
                         .thenComparingLong(GridInventoryEntry::serial);
    }

    public List<GridInventoryEntry> getPinnedEntries() {
        int size = this.pinnedSlots.size();
        ObjectArrayList<GridInventoryEntry> entries = new ObjectArrayList<>(size);
        Object[] elements = this.pinnedSlots.elements();
        for (int i = 0; i < size; i++) {
            var entry = (GridInventoryEntry) elements[i];
            if (entry != null) {
                entries.add(entry);
            }
        }
        return Collections.unmodifiableList(entries);
    }

    @Nullable
    public final GridInventoryEntry get(int idx) {
        int pinnedSlots = this.pinnedRowCount * this.rowSize;
        if (idx < pinnedSlots) {
            if (idx < this.pinnedSlots.size()) {
                return this.pinnedSlots.get(idx);
            }
            return null;
        }
        idx -= pinnedSlots;

        idx = getScrollableIndex(idx);

        if (idx < this.scrollableUserPinSlots.size()) {
            return this.scrollableUserPinSlots.get(idx);
        }
        idx -= this.scrollableUserPinSlots.size();
        if (idx >= this.view.size()) {
            return null;
        }
        return this.view.get(idx);
    }

    /**
     * Maps a displayed (possibly frozen) entry to the live server entry that should be used for extraction.
     * While paused, the visible serial may have been reused; the live table is keyed by {@link AEKey}.
     * Flow-only entries are unknown to the server and resolve the same way.
     */
    @Nullable
    public final GridInventoryEntry resolveInteractionEntry(@Nullable GridInventoryEntry displayed) {
        if (displayed == null || displayed.what() == null) {
            return displayed;
        }
        if (!isPaused() && !isFlowOnlyEntry(displayed)) {
            return displayed;
        }

        var live = this.liveEntriesByKey.get(displayed.what());
        return live != null && live.isMeaningful() ? live : null;
    }

    private int getScrollableIndex(int visibleOffset) {
        return visibleOffset + this.src.getCurrentScroll() * this.rowSize;
    }

    public final int size() {
        return this.view.size() + this.scrollableUserPinSlots.size() + this.pinnedRowCount * this.rowSize;
    }

    public final int getScrollableSize() {
        return this.view.size() + this.scrollableUserPinSlots.size();
    }

    public final void clear() {
        clearEntries();
        this.flowRates = new Object2ObjectOpenHashMap<>();
        this.view.clear();
        this.pinnedSlots.clear();
        this.pinnedSlotUserSlotIndexes.clear();
        this.scrollableUserPinSlots.clear();
        this.scrollableUserPinSlotIndexes.clear();
        this.craftingPinnedEntries.clear();
        this.playerPinnedEntries.clear();
        this.pinnedReasons.clear();
        this.pinnedRowCount = 0;
        this.visiblePlayerPinRows = 0;
        this.configuredPlayerPinRows = 0;
    }

    private void clearEntries() {
        order.clear();
        this.entries.clear();
        this.search.clearCache();
        this.entriesByItemId.clear();
        this.liveEntriesByKey.clear();
        this.craftableSerialCounts = null;
    }

    public final boolean hasPinnedRow() {
        return this.pinnedRowCount > 0;
    }

    public final int getPinnedRowCount() {
        return this.pinnedRowCount;
    }

    public final int getPlayerPinCapacity() {
        return PinnedKeys.getPlayerPinRows() * this.rowSize;
    }

    public final boolean canRemoveEmptyPlayerPinRow() {
        return PinnedKeys.canRemoveEmptyPlayerPinRow(this.rowSize);
    }

    @Nullable
    public final PinnedKeys.PinReason getPinReason(GridInventoryEntry entry) {
        return entry != null && entry.what() != null ? this.pinnedReasons.get(entry.what()) : null;
    }

    public final boolean isUserPinSlot(int idx) {
        return getUserPinSlotIndex(idx) >= 0;
    }

    public final boolean isEmptyUserPinSlot(int idx) {
        int slotIndex = getUserPinSlotIndex(idx);
        return slotIndex >= 0 && PinnedKeys.getPlayerPinSlot(slotIndex) == null;
    }

    public final int getUserPinSlotIndex(int idx) {
        int fixedSlots = this.pinnedRowCount * this.rowSize;
        if (idx < fixedSlots) {
            if (idx >= 0 && idx < this.pinnedSlotUserSlotIndexes.size()) {
                return this.pinnedSlotUserSlotIndexes.getInt(idx);
            }
            return NO_USER_PIN_SLOT;
        }

        int scrollableIndex = getScrollableIndex(idx - fixedSlots);
        if (scrollableIndex >= 0 && scrollableIndex < this.scrollableUserPinSlotIndexes.size()) {
            return this.scrollableUserPinSlotIndexes.getInt(scrollableIndex);
        }
        return NO_USER_PIN_SLOT;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public final int getRowSize() {
        return this.rowSize;
    }

    public final void setRowSize(int rowSize) {
        this.rowSize = rowSize;
    }

    public final void setTerminalRows(int terminalRows) {
        this.terminalRows = Math.max(1, terminalRows);
    }

    public final String getSearchString() {
        return this.search.getSearchString();
    }

    public final void setSearchString(String searchString) {
        this.search.setSearchString(searchString);
    }

    public boolean isPaused() {
        return paused;
    }

    public void setPaused(boolean paused) {
        if (this.paused != paused) {
            this.paused = paused;
            AELog.debug("Toggling client-repo pause mode to %s", this.paused);
            if (!paused) {
                updateView(); // resort on unpause
            }
        }
    }

    public LongLongPair getFlowRate(AEKey what) {
        return this.flowRates.get(what);
    }

    public void updateFlowRates(final Map<AEKey, LongLongPair> rates) {
        this.flowRates = rates;
    }

    public boolean updateFlowRates(long sourceGeneration, Map<AEKey, LongLongPair> rates) {
        return updateFlowRates(sourceGeneration, 0, 0, 1, true, rates);
    }

    public boolean clearFlowRates(long sourceGeneration) {
        return clearFlowRates(sourceGeneration, 0);
    }

    public boolean updateFlowRates(long sourceGeneration, long snapshotId, int pageIndex, int pageCount,
                                   boolean complete, Map<AEKey, LongLongPair> rates) {
        if (sourceGeneration < this.flowSourceGeneration
            || sourceGeneration == this.flowSourceGeneration
            && (snapshotId < this.flowSnapshotId
            || snapshotId > 0 && snapshotId == this.flowSnapshotId
            || this.flowPages != null && snapshotId < this.flowPages.snapshotId)) {
            return false;
        }

        if (sourceGeneration > this.flowSourceGeneration) {
            this.flowSourceGeneration = sourceGeneration;
            this.flowSnapshotId = Long.MIN_VALUE;
            this.flowPages = null;
        }

        if (!complete) {
            this.flowSnapshotId = snapshotId;
            this.flowPages = null;
            boolean changed = !this.flowRates.isEmpty();
            this.flowRates = new Object2ObjectOpenHashMap<>();
            return changed;
        }

        if (pageIndex < 0 || pageIndex >= pageCount) {
            return false;
        }
        if (pageCount == 1) {
            this.flowSnapshotId = snapshotId;
            this.flowPages = null;
            this.flowRates = new Object2ObjectOpenHashMap<>(rates);
            return true;
        }

        if (this.flowPages == null || snapshotId > this.flowPages.snapshotId) {
            this.flowPages = new FlowPageAssembly(snapshotId, pageCount);
        }
        if (snapshotId < this.flowPages.snapshotId || pageCount != this.flowPages.pageCount) {
            return false;
        }

        if (this.flowPages.pages.containsKey(pageIndex)) {
            return false;
        }
        this.flowPages.pages.put(pageIndex, new Object2ObjectOpenHashMap<>(rates));
        if (this.flowPages.pages.size() != pageCount) {
            return false;
        }

        var combined = new Object2ObjectOpenHashMap<AEKey, LongLongPair>();
        for (var it = Int2ObjectMaps.fastIterator(this.flowPages.pages); it.hasNext(); ) {
            combined.putAll(it.next().getValue());
        }
        this.flowSnapshotId = snapshotId;
        this.flowPages = null;
        this.flowRates = combined;
        return true;
    }

    public boolean clearFlowRates(long sourceGeneration, long snapshotId) {
        if (sourceGeneration < this.flowSourceGeneration) {
            return false;
        }
        if (sourceGeneration == this.flowSourceGeneration
            && (snapshotId < this.flowSnapshotId
            || this.flowPages != null && snapshotId < this.flowPages.snapshotId)) {
            return false;
        }

        this.flowSourceGeneration = sourceGeneration;
        this.flowSnapshotId = snapshotId;
        boolean changed = !this.flowRates.isEmpty() || this.flowPages != null;
        this.flowPages = null;
        this.flowRates = new Object2ObjectOpenHashMap<>();
        return changed;
    }

    public void clearFlowRates() {
        this.flowPages = null;
        if (!this.flowRates.isEmpty()) {
            this.flowRates = new Object2ObjectOpenHashMap<>();
        }
    }

    @Override
    public Set<GridInventoryEntry> getAllEntries() {
        return entries.values();
    }

    @Override
    public List<GridInventoryEntry> getByIngredient(Ingredient ingredient) {
        var matches = new ObjectArrayList<GridInventoryEntry>();
        matchIngredient(ingredient, matches);
        return matches;
    }

    public boolean hasCraftableIngredient(Ingredient ingredient) {
        return matchIngredient(ingredient, null);
    }

    // A null destination only asks whether a craftable variant exists.
    private boolean matchIngredient(Ingredient ingredient, @Nullable ObjectArrayList<GridInventoryEntry> matches) {
        var stacks = ingredient.getMatchingStacks();
        var visited = stacks.length > 1 ? new IntOpenHashSet() : null;
        for (var stack : stacks) {
            int id = Item.getIdFromItem(stack.getItem());
            if (visited != null && !visited.add(id)) continue;
            var variants = this.entriesByItemId.get(id);
            if (variants == null) continue;
            Object[] elements = variants.elements();
            for (int i = 0, size = variants.size(); i < size; i++) {
                var entry = (GridInventoryEntry) elements[i];
                if (matches == null && !entry.craftable()) continue;
                if (!((AEItemKey) entry.what()).matches(ingredient)) continue;
                if (matches == null) return true;
                matches.add(entry);
            }
        }
        return false;
    }

    private void replaceEntryByItemId(GridInventoryEntry oldEntry, GridInventoryEntry newEntry) {
        if (oldEntry == newEntry) {
            return;
        }
        order.replace(oldEntry, newEntry);
        removeEntryByItemId(oldEntry);
        addEntryByItemId(newEntry);
    }

    private void addEntryByItemId(GridInventoryEntry entry) {
        addLiveEntry(entry);
        if (!(entry.what() instanceof AEItemKey itemKey)) {
            return;
        }
        this.entriesByItemId.computeIfAbsent(Item.getIdFromItem(itemKey.getItem()), ignored -> new ObjectArrayList<>(1))
                            .add(entry);
    }

    private void removeEntryByItemId(GridInventoryEntry entry) {
        removeLiveEntry(entry);
        if (!(entry.what() instanceof AEItemKey itemKey)) {
            return;
        }
        int itemId = Item.getIdFromItem(itemKey.getItem());
        var currentList = this.entriesByItemId.get(itemId);
        if (currentList == null) {
            return;
        }
        currentList.remove(entry);
        if (currentList.isEmpty()) {
            this.entriesByItemId.remove(itemId);
        }
    }

    private void addLiveEntry(GridInventoryEntry entry) {
        if (entry.what() != null) {
            this.liveEntriesByKey.put(entry.what(), entry);
            if (craftableSerialCounts != null && entry.craftable()) craftableSerialCounts.addTo(entry.what(), 1);
        }
    }

    private void removeLiveEntry(GridInventoryEntry entry) {
        if (entry.what() == null) {
            return;
        }
        var current = this.liveEntriesByKey.get(entry.what());
        if (current == entry) {
            this.liveEntriesByKey.remove(entry.what());
        }
        if (craftableSerialCounts != null && entry.craftable() && craftableSerialCounts.addTo(entry.what(), -1) == 1) {
            craftableSerialCounts.removeInt(entry.what());
        }
    }

    @Override
    public boolean isCraftable(AEKey what) {
        // Distinct server serials can share a client key. Only build the extra index if that
        // actually happens, so looking up each visible encoding slot never rescans the grid.
        if (craftableSerialCounts == null) {
            if (hasUniqueKeys()) {
                var entry = liveEntriesByKey.get(what);
                return entry != null && entry.craftable();
            }
            craftableSerialCounts = new Object2IntOpenHashMap<>();
            for (var entry : entries.values()) {
                if (entry.craftable()) craftableSerialCounts.addTo(entry.what(), 1);
            }
        }
        return craftableSerialCounts.containsKey(what);
    }

    public final GridInventoryEntry getByKey(AEKey what) {
        return this.liveEntriesByKey.get(what);
    }

    public final void setUpdateViewListener(Runnable updateViewListener) {
        this.updateViewListener = updateViewListener;
    }

    @Override
    public boolean hasUniqueKeys() {
        return this.liveEntriesByKey.size() == this.entries.size();
    }

    private static final class FlowPageAssembly {
        private final long snapshotId;
        private final int pageCount;
        private final Int2ObjectMap<Map<AEKey, LongLongPair>> pages = new Int2ObjectOpenHashMap<>();

        private FlowPageAssembly(long snapshotId, int pageCount) {
            this.snapshotId = snapshotId;
            this.pageCount = pageCount;
        }
    }
}
