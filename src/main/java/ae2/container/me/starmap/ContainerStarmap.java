package ae2.container.me.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoder;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.container.GuiIds;
import ae2.container.implementations.ContainerPatternModifier;
import ae2.container.me.patternencode.ContainerProviderSelection;
import ae2.container.me.patternencode.PatternProviderUploadService.ProcessingPatternUploadPreparation;
import ae2.container.me.patternencode.PatternProviderUploadService.ProcessingPatternUploadResult;
import ae2.container.me.patternencode.ProviderSelectionSession;
import ae2.container.slot.FakeSlot;
import ae2.core.AELog;
import ae2.core.network.StarmapWindowMessage;
import ae2.core.network.clientbound.StarmapUpdatePacket;
import ae2.core.network.serverbound.StarmapCommandPacket;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.me.Grid;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.ActivePatternProviderDirectory.ProviderDescriptor;
import ae2.me.service.ActivePatternProviderDirectory.ProviderKey;
import ae2.me.service.CraftingService;
import ae2.starmap.StarmapGrid;
import ae2.starmap.StarmapWire;
import ae2.text.TextComponents;
import ae2.tile.crafting.TilePatternStarmapDispatcher;
import ae2.util.ConfigGuiInventory;
import ae2.util.ConfigInventory;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class ContainerStarmap extends ContainerProviderSelection implements StarmapGrid.EditListener {
    public final StarmapWindowMessage.Assembler incomingStarmap;
    private final TilePatternStarmapDispatcher device;
    private final StarmapTransfers transfers;
    private final ConfigGuiInventory replaceMarks = ConfigInventory.configStacks(2)
                                                                   .allowOverstacking(true).build().createGuiWrapper();
    private final ObjectArrayFIFOQueue<StarmapWindowMessage> frames = new ObjectArrayFIFOQueue<>();
    private final Object2ObjectOpenHashMap<AEItemKey, NBTTagCompound> draftRows = new Object2ObjectOpenHashMap<>();
    private final Object2ObjectOpenHashMap<AEItemKey, AEItemKey> editedLive = new Object2ObjectOpenHashMap<>();
    private final Object2ObjectOpenHashMap<AEItemKey, AEItemKey> editedDrafts = new Object2ObjectOpenHashMap<>();
    private final ObjectArrayFIFOQueue<StarmapWindowMessage> variantFrames = new ObjectArrayFIFOQueue<>();
    private final ObjectArrayFIFOQueue<NBTTagCompound> clientEvents = new ObjectArrayFIFOQueue<>();
    private long connection;
    private long editorToken;
    private IGrid observedGrid;
    private long sentCrafting = Long.MIN_VALUE;
    private long sentIndex = Long.MIN_VALUE, sentNames = Long.MIN_VALUE;
    private long sentDrafts = Long.MIN_VALUE;
    private List<NBTTagList> outgoing = ObjectLists.emptyList();
    private int nextPage, outgoingBatch;
    private boolean searchEnabled, searchPending, outgoingSearch, outgoingSearchIncluded, receivingSearch, receivingSearchIncluded;
    private List<NBTTagCompound> searchUpdates;
    private boolean searchLoaded;
    private StarmapSessionRows sessionRows = new StarmapSessionRows();
    private long clientDraftVersion, requestedDraftVersion;
    private boolean requestedDrafts, reuseDrafts;
    private boolean fullSync, awaitingBaseline, openingSnapshot, hasBaseline;
    private long baselineRevision, clientRevision;
    private int networkId = -1;
    private boolean newSession;
    private int[] variantRequests = new int[0];
    private int nextVariant;
    private int[] clientBlocks = new int[0], receivingBlocks, baselineBlocks;
    private boolean fullReset, clearDrafts, snapshotComplete, resyncing;
    private long incomingDraftVersion;
    private int[] incomingManifest;
    private List<NBTTagCompound> serverBaseline;
    private boolean receivingFull;
    private boolean receivedSnapshot;
    private String origin = "";
    private AEItemKey original;
    private StarmapPatternForm baseline;
    private Encoded chooserPattern;
    private StarmapPatternForm tooltipForm;
    private Encoded tooltipPattern;
    private long tooltipExpiry;
    private boolean chooserCopy;
    private long targetGeneration;
    private int writableCount;
    private int readOnlyCount;
    private boolean allowIndependentCopy;
    private long nextSourceCheck;
    private StarmapSessionRows.PendingChanges pendingGraph;
    private UUID clientDevice;
    private StarmapWire.Batch incomingBatch;
    // Client-side import preference shared by the embedded editor and its JEI transfer handler.
    private boolean mergeProcessingInputs = true;
    public ContainerStarmap(InventoryPlayer inventory, TilePatternStarmapDispatcher device) {
        super(GuiIds.GuiKey.PATTERN_STARMAP_DISPATCHER, inventory, device, true);
        this.device = device;
        incomingStarmap = new StarmapWindowMessage.Assembler(isClientSide());
        this.transfers = new StarmapTransfers(this);
        initProviderSelection(new DispatcherProviderHost());
        registerProviderSelectionActions();
        addSlot(new FakeSlot(replaceMarks, 0, 0, 0), ContainerPatternModifier.PATTERN_MODIFIER_REPLACE_TARGET);
        addSlot(new FakeSlot(replaceMarks, 1, 0, 0), ContainerPatternModifier.PATTERN_MODIFIER_REPLACE_WITH);
    }

    private static NBTTagCompound message(String event) {
        var tag = new NBTTagCompound();
        tag.setString("event", event);
        return tag;
    }

    private static boolean known(StarmapGrid index, AEItemKey key) {
        return index.find(key) != null;
    }

    public boolean searchLoaded() {
        return searchLoaded;
    }

    public @Nullable List<NBTTagCompound> takeSearchUpdates() {
        var updates = searchUpdates;
        searchUpdates = null;
        return updates;
    }

    public void requestSearch() {
        sendCommand("search", new NBTTagCompound());
    }

    public long clientDraftVersion() {
        return clientDraftVersion;
    }

    public int[] clientBlocks() {
        return clientBlocks;
    }

    private void materializeServerRows() {
        if (serverBaseline != null) {
            sessionRows.apply(true, serverBaseline);
            if (!draftRows.isEmpty()) {
                sessionRows.apply(false, new ObjectArrayList<>(draftRows.values()));
            }
            serverBaseline = null;
        }
    }

    public boolean snapshotComplete() {
        return snapshotComplete;
    }

    public boolean takeNewSession() {
        boolean result = newSession;
        newSession = false;
        return result;
    }

    public int networkId() {
        return networkId;
    }

    public long clientRevision() {
        return clientRevision;
    }

    public StarmapSessionRows sessionRows() {
        return sessionRows;
    }

    public void requestSnapshot(@Nullable StarmapSessionRows cached, long revision, int[] blocks, boolean drafts, long draftVersion, boolean search) {
        var request = new NBTTagCompound();
        request.setBoolean("search", search);
        searchLoaded = search;
        sessionRows = cached != null ? cached : new StarmapSessionRows();
        pendingGraph = cached == null ? null : new StarmapSessionRows.PendingChanges();
        if (cached != null) {
            receivedSnapshot = true;
            clientRevision = revision;
            clientDraftVersion = draftVersion;
            request.setLong("revision", revision);
            request.setIntArray("blocks", blocks);
            clientBlocks = blocks;
            if (drafts) request.setLong("draftVersion", draftVersion);
        }
        sendCommand("snapshot", request);
    }

    public boolean mergeProcessingInputs() {
        return mergeProcessingInputs;
    }

    public void toggleProcessingMerge() {
        mergeProcessingInputs = !mergeProcessingInputs;
    }

    public List<NBTTagCompound> rows() {
        return sessionRows.rows();
    }

    public @Nullable List<NBTTagCompound> incomingRows() {
        return incomingBatch == null ? null : incomingBatch.rows();
    }

    public boolean graphReady() {
        return receivedSnapshot;
    }

    public long graphRevision() {
        return sessionRows.revision();
    }

    public StarmapSessionRows.Change startGraphUpdates() {
        pendingGraph = new StarmapSessionRows.PendingChanges();
        return new StarmapSessionRows.Change(ObjectLists.emptyList(), rows());
    }

    public @Nullable StarmapSessionRows.Change pollGraphUpdates() {
        return pendingGraph.drain();
    }

    private void applyClientRows(boolean full, List<NBTTagCompound> changes) {
        long revision = sessionRows.revision();
        sessionRows.apply(full, changes, !fullReset);
        if (full) receivedSnapshot = true;
        if (pendingGraph != null && sessionRows.revision() != revision) pendingGraph.add(sessionRows.lastChange());
    }

    public @Nullable UUID deviceId() {
        return clientDevice;
    }

    public @Nullable NBTTagCompound pollEvent() {
        if (clientEvents.isEmpty()) return null;
        var event = clientEvents.dequeue();
        // An input made before the screen consumes a new editor/chooser still belongs to the old one.
        switch (event.getString("event")) {
            case "editor" -> editorToken = event.getLong("editor");
            case "targets" -> targetGeneration = event.getLong("generation");
        }
        if ("editor".equals(event.getString("event")) || "counts".equals(event.getString("event"))) {
            writableCount = event.getInteger("writable");
            readOnlyCount = event.getInteger("readonly");
        }
        return event;
    }

    public void sendCommand(String action, NBTTagCompound args) {
        if (!isClientSide() || connection == 0) return;
        var tag = args.copy();
        tag.setString("action", action);
        tag.setLong("connection", connection);
        tag.setLong("editor", editorToken);
        tag.setLong("generation", targetGeneration);
        if (action.equals("confirm")) {
            tag.setInteger("expectedWritable", writableCount);
            tag.setInteger("expectedReadonly", readOnlyCount);
        }
        StarmapCommandPacket.send(windowId, tag);
    }

    public void receiveUpdate(NBTTagCompound update) {
        if (!isClientSide()) return;
        String event = update.getString("event");
        if (event.equals("session")) {
            if (connection != 0) {
                clientEvents.clear();
                clientEvents.enqueue(message("reset"));
            }
            connection = update.getLong("connection");
            clientDevice = update.getUniqueId("device");
            networkId = update.getInteger("network");
            newSession = true;
            receivedSnapshot = false;
            snapshotComplete = false;
            searchUpdates = null;
            searchLoaded = false;
            pendingGraph = null;
            editorToken = 0;
            targetGeneration = 0;
            incomingBatch = null;
            resyncing = false;
            return;
        }
        if (update.getLong("connection") != connection || connection == 0) return;
        switch (event) {
            case "ready" -> {
                if (incomingBatch != null || clientRevision != update.getLong("base")) {
                    requestResync();
                    return;
                }
                if (resyncing) return;
                clientDraftVersion = update.getLong("draftVersion");
                snapshotComplete = true;
                receivedSnapshot = true;
                clientRevision = update.getLong("revision");
            }
            case "begin" -> {
                receivingSearch = update.getBoolean("searchOnly");
                receivingSearchIncluded = update.getBoolean("searchIncluded");
                if (!receivingSearch) snapshotComplete = false;
                receivingFull = update.getBoolean("full");
                if (!receivingFull && (resyncing || incomingBatch != null || clientRevision != update.getLong("base"))) {
                    requestResync();
                    return;
                }
                resyncing = false;
                incomingBatch = new StarmapWire.Batch(update);
                incomingDraftVersion = update.getLong("draftVersion");
                clearDrafts = update.getBoolean("clearDrafts");
                fullReset = update.getBoolean("opening");
                incomingManifest = update.hasKey("manifest") ? update.getIntArray("manifest") : null;
                receivingBlocks = update.hasKey("blocks") ? update.getIntArray("blocks") : null;
            }
            case "page" -> {
                if (incomingBatch != null) incomingBatch.accept(update);
            }
            case "end" -> {
                if (incomingBatch == null || !incomingBatch.matches(update)) return;
                var batch = incomingBatch;
                incomingBatch = null;
                if (!batch.complete(update)) {
                    requestResync();
                    return;
                }
                if (receivingSearch) {
                    searchUpdates = sessionRows.mergeSearch(batch.rows());
                    searchLoaded = true;
                    return;
                }
                if (clearDrafts && pendingGraph != null) pendingGraph.add(sessionRows.removeSessionRows(true));
                if (fullReset && pendingGraph != null) {
                    var corrections = sessionRows.reconcile(batch.rows(), receivingFull, receivingBlocks);
                    applyClientRows(false, corrections);
                } else applyClientRows(receivingFull, batch.rows());
                if (incomingManifest != null) clientBlocks = incomingManifest;
                clientDraftVersion = incomingDraftVersion;
                clientRevision = update.getLong("revision");
                receivedSnapshot = true;
                snapshotComplete = true;
                if (receivingSearchIncluded) searchLoaded = true;
                fullReset = false;
            }
            default -> clientEvents.enqueue(update);
        }
    }

    private void requestResync() {
        incomingBatch = null;
        snapshotComplete = false;
        if (!resyncing) {
            resyncing = true;
            sendCommand("resync", new NBTTagCompound());
        }
    }

    private void send(NBTTagCompound tag) {
        tag.setLong("connection", connection);
        try {
            StarmapUpdatePacket.send((EntityPlayerMP) getPlayer(), windowId, tag);
        } catch (IndexOutOfBoundsException tooLarge) {
            var warning = message("notice");
            warning.setString("key", "gui.ae2.Starmap.detailTooLarge");
            warning.setLong("connection", connection);
            StarmapUpdatePacket.send((EntityPlayerMP) getPlayer(), windowId, warning);
        }
    }

    private @Nullable IGrid activeGrid() {
        var node = device.getMainNode();
        return node.isActive() ? node.getGrid() : null;
    }

    @Override
    public void broadcastChanges() {
        super.broadcastChanges();
        if (!isServerSide() || !isValidContainer() || getPlayer().openContainer != this || listeners.isEmpty()) return;
        var grid = activeGrid();
        if (connection == 0 || observedGrid != grid) {
            boolean initial = connection == 0;
            if (observedGrid != null) observedGrid.getService(StarmapGrid.class).removeEditListener(this);
            observedGrid = grid;
            if (grid != null) grid.getService(StarmapGrid.class).addEditListener(this);
            outgoing = ObjectLists.emptyList();
            nextPage = 0;
            frames.clear();
            variantFrames.clear();
            nextVariant = variantRequests.length;
            connection = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
            editorToken++;
            origin = "";
            original = null;
            baseline = null;
            dismissTargets();
            sentDrafts = Long.MIN_VALUE;
            fullSync = true;
            openingSnapshot = true;
            awaitingBaseline = true;
            hasBaseline = false;
            serverBaseline = null;
            draftRows.clear();
            editedLive.clear();
            editedDrafts.clear();
            requestedDrafts = false;
            searchEnabled = searchPending = outgoingSearch = false;
            var hello = message("session");
            hello.setUniqueId("device", device.identity());
            hello.setInteger("network", grid instanceof Grid concrete ? concrete.getSerialNumber() : -1);
            send(hello);
            if (initial) {
                var view = message("view");
                view.setTag("view", readView());
                send(view);
            }
        }
        if (awaitingBaseline) return;
        if (chooserPattern != null) providerSelectionSession.onBroadcastChanges();
        long crafting = grid == null ? Long.MIN_VALUE : grid.getCraftingService().getCraftablesVersion();
        var index = grid == null ? null : grid.getService(StarmapGrid.class);
        if (outgoing.isEmpty() && (openingSnapshot || crafting != sentCrafting || device.draftVersion() != sentDrafts
            || index != null && index.namesRevision() != sentNames)) {
            if (index == null || index.prepare(getPlayer().world.getTotalWorldTime())) {
                if (index != null) index.reconcileDevice(device);
                synchronizeRows(index);
                openingSnapshot = false;
                sentCrafting = crafting;
                sentIndex = index == null ? Long.MIN_VALUE : index.revision();
                sentNames = index == null ? Long.MIN_VALUE : index.namesRevision();
                sentDrafts = device.draftVersion();
            }
        }
        if (searchPending && outgoing.isEmpty() && index != null && index.prepare(getPlayer().world.getTotalWorldTime())) {
            startSearch(index);
        }
        for (int budget = 8; budget > 0 && (!frames.isEmpty() || nextPage < outgoing.size()); budget--) {
            if (frames.isEmpty()) {
                var page = message("page");
                page.setLong("connection", connection);
                page.setInteger("batch", outgoingBatch);
                page.setInteger("page", nextPage);
                StarmapWire.writePage(page, outgoing.get(nextPage++), outgoingSearchIncluded, outgoingSearch);
                StarmapWindowMessage.send(windowId, page, frames::enqueue);
            }
            StarmapUpdatePacket.sendFrame((EntityPlayerMP) getPlayer(), frames.dequeue());
            if (frames.isEmpty() && nextPage == outgoing.size()) {
                endBatch(sentIndex);
                outgoing = ObjectLists.emptyList();
            }
        }
        for (int budget = 4; budget > 0 && (!variantFrames.isEmpty() || nextVariant < variantRequests.length); budget--) {
            if (variantFrames.isEmpty()) {
                var row = sessionRows.activeRow(variantRequests[nextVariant++]);
                if (row == null) continue;
                var item = message("variantItem");
                item.setLong("connection", connection);
                StarmapWire.copyReference(row, item);
                item.setTag("definition", row.getCompoundTag("definition"));
                try {
                    StarmapWindowMessage.send(windowId, item, variantFrames::enqueue);
                } catch (IndexOutOfBoundsException tooLarge) {
                    notice("detailTooLarge");
                    continue;
                }
            }
            StarmapUpdatePacket.sendFrame((EntityPlayerMP) getPlayer(), variantFrames.dequeue());
        }
        long tick = getPlayer().world.getTotalWorldTime();
        if (grid != null && original != null && (origin.equals("live") || origin.equals("readonly"))
            && tick >= nextSourceCheck) {
            nextSourceCheck = tick + 10;
            refreshSourceCounts(grid.getService(StarmapGrid.class).sourceCounts(original));
        }
    }

    private void startSearch(StarmapGrid index) {
        outgoing = index.searchPages(draftRows.values());
        outgoingSearch = outgoingSearchIncluded = true;
        searchPending = false;
        nextPage = 0;
        var begin = message("begin");
        begin.setBoolean("searchOnly", true);
        begin.setLong("base", sentIndex);
        begin.setInteger("batch", ++outgoingBatch);
        begin.setInteger("pages", outgoing.size());
        begin.setInteger("count", StarmapGrid.countRows(outgoing));
        send(begin);
        if (outgoing.isEmpty()) endBatch(sentIndex);
    }

    private void endBatch(long revision) {
        var tag = message("end");
        tag.setInteger("batch", outgoingBatch);
        tag.setLong("revision", revision);
        send(tag);
    }

    private void synchronizeRows(@Nullable StarmapGrid index) {
        outgoingSearch = false;
        outgoingSearchIncluded = searchEnabled;
        var changed = new ObjectArrayList<NBTTagCompound>();
        var pages = new ObjectArrayList<NBTTagList>();
        int omitted = index == null ? 0 : index.omittedRows();
        int[] replacedBlocks = null;
        reuseDrafts = openingSnapshot && hasBaseline && requestedDrafts && requestedDraftVersion == device.draftVersion();
        if (index != null) {
            if (openingSnapshot && hasBaseline) {
                fullSync = false;
                var changes = index.changesSince(baselineRevision);
                if (changes != null) {
                    changed.addAll(changes);
                } else {
                    replacedBlocks = index.changedBlocks(baselineBlocks);
                    index.collectBlocks(replacedBlocks, changed);
                }
            }
            if (fullSync) {
                pages.addAll(index.pages());
            } else if (!openingSnapshot) {
                materializeServerRows();
                var delta = index.changesSince(sentIndex);
                if (delta != null) changed.addAll(delta);
                else {
                    var ids = new IntOpenHashSet();
                    for (var row : index.rows()) {
                        int id = row.getInteger("id");
                        ids.add(id);
                        if (!row.equals(sessionRows.activeRow(id))) changed.add(row);
                    }
                    for (int id : sessionRows.activeIds()) {
                        if (id > 0 && !ids.contains(id)) changed.add(StarmapGrid.removal(id));
                    }
                }
            }
        }
        if (fullSync || sentDrafts != device.draftVersion()) omitted += collectDraftChanges(changed);
        if (!editedLive.isEmpty() || !editedDrafts.isEmpty()) {
            markReplacements(changed, index);
            if (index != null && sentCrafting != observedGrid.getCraftingService().getCraftablesVersion())
                editedLive.clear();
            if (sentDrafts != device.draftVersion()) editedDrafts.clear();
        }
        var patch = StarmapGrid.batch(changed);
        omitted += changed.size() - StarmapGrid.countRows(patch);
        pages.addAll(patch);
        if (omitted > 0) {
            var warning = message("notice");
            warning.setString("key", "gui.ae2.Starmap.omitted");
            warning.setInteger("skipped", omitted);
            send(warning);
        }
        long revision = index == null ? Long.MIN_VALUE : index.revision();
        if (openingSnapshot && !fullSync && index != null) {
            sessionRows = new StarmapSessionRows();
            serverBaseline = index.rows();
        }
        if (fullSync || !pages.isEmpty() || replacedBlocks != null || openingSnapshot && requestedDrafts && !reuseDrafts) {
            var delivered = new ObjectArrayList<NBTTagCompound>();
            Object[] batches = pages.elements();
            for (int p = 0, size = pages.size(); p < size; p++) {
                var page = (NBTTagList) batches[p];
                for (int i = 0; i < page.tagCount(); i++) delivered.add(page.getCompoundTagAt(i));
            }
            materializeServerRows();
            sessionRows.apply(fullSync, delivered);
            var begin = message("begin");
            begin.setLong("base", openingSnapshot ? baselineRevision : sentIndex);
            begin.setInteger("batch", ++outgoingBatch);
            begin.setInteger("pages", pages.size());
            begin.setInteger("count", delivered.size());
            begin.setBoolean("full", fullSync);
            begin.setBoolean("searchIncluded", searchEnabled);
            begin.setBoolean("opening", openingSnapshot);
            begin.setLong("draftVersion", device.draftVersion());
            begin.setBoolean("clearDrafts", openingSnapshot && requestedDrafts && !reuseDrafts);
            if (index != null) begin.setIntArray("manifest", index.manifest());
            if (replacedBlocks != null) begin.setIntArray("blocks", replacedBlocks);
            send(begin);
            outgoing = pages;
            nextPage = 0;
            if (pages.isEmpty()) endBatch(revision);
        } else if (openingSnapshot || revision != sentIndex || device.draftVersion() != sentDrafts) {
            var ready = message("ready");
            ready.setLong("base", openingSnapshot ? baselineRevision : sentIndex);
            ready.setLong("revision", revision);
            ready.setLong("draftVersion", device.draftVersion());
            send(ready);
        }
        fullSync = false;
    }

    private void markReplacements(ObjectArrayList<NBTTagCompound> changes, @Nullable StarmapGrid index) {
        var additions = new Object2IntOpenHashMap<AEItemKey>();
        additions.defaultReturnValue(-1);
        for (int i = 0; i < changes.size(); i++) {
            var row = changes.get(i);
            if (row.hasKey("definition")) additions.put(AEItemKey.fromTag(row.getCompoundTag("definition")), i);
        }
        var seen = new ObjectOpenHashSet<AEItemKey>();
        for (int i = 0; i < changes.size(); i++) {
            var change = changes.get(i);
            if (change.hasKey("definition")) continue;
            var old = sessionRows.activeRow(change.getInteger("id"));
            if (old == null) continue;
            var edits = old.getBoolean("draft") ? editedDrafts : editedLive;
            var next = edits.get(AEItemKey.fromTag(old.getCompoundTag("definition")));
            if (next == null) continue;
            // A definition can be edited twice before this viewer receives the next delta.
            seen.clear();
            while (!additions.containsKey(next) && edits.containsKey(next) && seen.add(next)) next = edits.get(next);
            int addedIndex = additions.removeInt(next);
            if (addedIndex < 0 && !device.drafts().contains(next) && (index == null || index.find(next) == null))
                continue;
            var removal = change.copy();
            removal.setBoolean("replaced", true);
            changes.set(i, removal);
            if (addedIndex >= 0) {
                var successor = changes.get(addedIndex).copy();
                successor.setInteger("layoutId", old.getInteger(old.hasKey("layoutId") ? "layoutId" : "id"));
                changes.set(addedIndex, successor);
            }
        }
    }

    @Override
    public void patternEdited(@Nullable TilePatternStarmapDispatcher draftOwner, AEItemKey from, AEItemKey to) {
        if (draftOwner == null) editedLive.put(from, to);
        else if (draftOwner == device) editedDrafts.put(from, to);
    }

    private int collectDraftChanges(List<NBTTagCompound> changed) {
        int omitted = 0;
        var drafts = Object2ObjectMaps.fastIterator(draftRows);
        while (drafts.hasNext()) {
            var entry = drafts.next();
            if (device.drafts().contains(entry.getKey())) continue;
            changed.add(StarmapGrid.removal(entry.getValue().getInteger("id")));
            drafts.remove();
        }
        for (var definition : device.drafts()) {
            var row = draftRows.get(definition);
            if (row == null) {
                try {
                    row = device.draftRow(definition);
                    if (row != null) draftRows.put(definition, row);
                } catch (RuntimeException e) {
                    AELog.debug("Unable to read a saved starmap pattern: %s", e.toString());
                }
            }
            if (row == null) {
                omitted++;
                continue;
            }
            int id = row.getInteger("id");
            if (!reuseDrafts && (fullSync || !sessionRows.contains(id))) changed.add(row);
        }
        return omitted;
    }

    private NBTTagCompound readView() {
        return getPlayer().getEntityData().getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG)
                          .getCompoundTag("ae2:starmapViews").getCompoundTag(device.identity().toString()).copy();
    }

    private void saveView(NBTTagCompound input) {
        int filter = input.getInteger("filter");
        double x = input.getDouble("x"), y = input.getDouble("y"), z = input.getDouble("z");
        if (filter < 0 || filter > 2 || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
            || input.hasKey("z") && z <= 0) return;
        var view = new NBTTagCompound();
        view.setInteger("filter", filter);
        if (input.hasKey("z")) {
            view.setDouble("x", x);
            view.setDouble("y", y);
            view.setDouble("z", z);
        }
        if (input.hasKey("graph")) {
            view.setLong("graph", input.getLong("graph"));
            if (input.hasKey("layout")) view.setLong("layout", input.getLong("layout"));
            view.setInteger("patterns", input.getInteger("patterns"));
        }
        view.setBoolean("jei", input.getBoolean("jei"));
        var entity = getPlayer().getEntityData();
        var persisted = entity.getCompoundTag(EntityPlayer.PERSISTED_NBT_TAG);
        var views = persisted.getCompoundTag("ae2:starmapViews");
        views.setTag(device.identity().toString(), view);
        persisted.setTag("ae2:starmapViews", views);
        entity.setTag(EntityPlayer.PERSISTED_NBT_TAG, persisted);
    }

    public void handleCommand(NBTTagCompound args) {
        if (!isServerSide() || getPlayer().openContainer != this || !canInteractWith(getPlayer())
            || connection == 0 || args.getLong("connection") != connection) return;
        String action = args.getString("action");
        if (action.equals("snapshot")) {
            if (awaitingBaseline) {
                awaitingBaseline = false;
                searchEnabled = args.getBoolean("search");
                hasBaseline = args.hasKey("revision") && observedGrid != null;
                baselineRevision = args.getLong("revision");
                baselineBlocks = args.getIntArray("blocks");
                requestedDrafts = args.hasKey("draftVersion");
                requestedDraftVersion = args.getLong("draftVersion");
                sessionRows = new StarmapSessionRows();
            }
            return;
        }
        if (action.equals("search")) {
            if (!searchEnabled) {
                searchEnabled = true;
                searchPending = true;
            }
            return;
        }
        if (action.equals("resync") && !awaitingBaseline) {
            outgoing = ObjectLists.emptyList();
            frames.clear();
            nextPage = 0;
            fullSync = openingSnapshot = true;
            serverBaseline = null;
            sessionRows = new StarmapSessionRows();
            hasBaseline = false;
            return;
        }
        //noinspection IfCanBeSwitch
        if (action.equals("view")) {
            saveView(args.getCompoundTag("view"));
            return;
        }
        if (action.equals("closeTargets")) {
            if (args.getLong("editor") == editorToken && args.getLong("generation") == targetGeneration)
                dismissTargets();
            return;
        }
        if (action.equals("close")) {
            if (args.getLong("editor") == editorToken) {
                editorToken++;
                baseline = null;
                origin = "";
                original = null;
                dismissTargets();
            }
            return;
        }
        var grid = activeGrid();
        if (grid == null || grid != observedGrid) {
            notice("offline");
            return;
        }
        var index = grid.getService(StarmapGrid.class);
        try {
            switch (action) {
                case "variantItems" -> {
                    materializeServerRows();
                    int[] ids = args.getIntArray("rows");
                    if (ids.length > 36) return;
                    variantRequests = ids;
                    nextVariant = 0;
                }
                case "modifySelection" -> {
                    materializeServerRows();
                    var result = ((CraftingService) grid.getCraftingService()).batchPatternChanges(() ->
                        StarmapBatchModifier.apply(args, sessionRows, device, grid, index, transfers, getPlayer().world, replaceMarks));
                    report("batch", result);
                }
                case "detail", "edit", "extract", "remove" -> nodeAction(action, args, grid, index);
                case "material" -> {
                    var key = AEKey.fromTagGeneric(args.getCompoundTag("item"));
                    if (key == null) return;
                    var form = new StarmapPatternForm(StarmapEncoders.PROCESSING, ObjectLists.emptyList(),
                        ObjectLists.singleton(new GenericStack(key, 1)), new NBTTagCompound());
                    send(editorEvent("material", null, form, null, false, index));
                }
                case "blank" -> {
                    var form = new StarmapPatternForm(StarmapEncoders.CRAFTING, ObjectLists.emptyList(),
                        ObjectLists.emptyList(), new NBTTagCompound());
                    var event = editorEvent("unsaved", null, form, null, false, index);
                    double x = args.getDouble("anchorX"), y = args.getDouble("anchorY");
                    if (Double.isFinite(x) && Double.isFinite(y)) {
                        event.setDouble("anchorX", x);
                        event.setDouble("anchorY", y);
                    }
                    send(event);
                }
                case "import" -> {
                    var form = readForm(args);
                    var encoded = encode(form);
                    if (encoded == null) {
                        notice("invalid");
                        return;
                    }
                    if (form.type().equals(StarmapEncoders.CRAFTING) && (form.outputs().isEmpty()
                        || !encoded.details().getPrimaryOutput().equals(form.outputs().getFirst()))) {
                        notice("invalid");
                        return;
                    }
                    var key = encoded.details().getDefinition();
                    boolean live = known(index, key);
                    boolean duplicate = live || device.drafts().contains(key);
                    openEncoded("unsaved", encoded, duplicate ? key : null, !live, index);
                }
                case "uploadTarget" -> {
                    if (baseline == null || args.getLong("editor") != editorToken) return;
                    var form = readForm(args);
                    long now = getPlayer().world.getTotalWorldTime();
                    // Only the hint may reuse a decoded form. Actual edits and uploads revalidate it.
                    if (tooltipPattern == null || now >= tooltipExpiry || !form.equals(tooltipForm)) {
                        tooltipPattern = encode(form);
                        tooltipForm = form;
                        tooltipExpiry = now + 40;
                    }
                    var target = tooltipPattern == null ? null : targets(grid, tooltipPattern).automaticTarget();
                    var response = message("uploadTarget");
                    response.setLong("editor", editorToken);
                    response.setInteger("revision", args.getInteger("revision"));
                    if (target != null) response.setString("name", TextComponents.componentKey(target.getTerminalGroup().name()));
                    send(response);
                }
                case "preview" -> {
                    if (baseline == null || args.getLong("editor") != editorToken) return;
                    var preview = message("preview");
                    preview.setLong("editor", editorToken);
                    preview.setInteger("revision", args.getInteger("revision"));
                    var encoded = encode(readForm(args));
                    if (encoded != null) preview.setTag("definition", encoded.details().getDefinition().toTag());
                    send(preview);
                }
                case "confirm", "upload", "take", "targets" -> {
                    if (baseline == null || args.getLong("editor") != editorToken) {
                        notice("stale");
                        return;
                    }
                    editAction(action, args, grid, index);
                }
            }
        } catch (RuntimeException ex) {
            AELog.debug("Unable to process starmap command %s: %s", action, ex.toString());
            notice("invalid");
        }
    }

    private void nodeAction(String action, NBTTagCompound args, IGrid grid, StarmapGrid index) {
        NBTTagCompound definition;
        if (args.hasKey("row")) {
            materializeServerRows();
            var row = sessionRows.activeRow(args.getInteger("row"));
            if (row == null || !StarmapWire.sameReference(row, args)) {
                notice("stale");
                return;
            }
            definition = row.getCompoundTag("definition");
        } else definition = args.getCompoundTag("definition");
        var key = AEItemKey.fromTag(definition);
        if (key == null) return;
        boolean draft = args.getBoolean("draft");
        if (action.equals("remove")) {
            if (device.drafts().contains(key)) device.replaceDraft(key, null);
            else notice("stale");
            return;
        }
        var pattern = draft ? (device.drafts().contains(key) ? PatternDetailsHelper.decodePattern(key, getPlayer().world) : null)
            : index.find(key);
        if (pattern == null) {
            notice("stale");
            return;
        }
        switch (action) {
            case "extract" -> {
                if (!draft)
                    report("extracted", ((CraftingService) grid.getCraftingService()).batchPatternChanges(() -> transfers.extract(grid, key)));
            }
            case "detail" -> {
                var detail = message("detail");
                detail.setTag("definition", key.toTag());
                detail.setBoolean("draft", draft);
                var list = new NBTTagList();
                if (!draft) for (var source : index.sources(key)) {
                    var tag = new NBTTagCompound();
                    tag.setString("name", TextComponents.componentKey(source.displayName()));
                    tag.setInteger("count", source.count());
                    tag.setBoolean("readonly", !source.writable());
                    list.appendTag(tag);
                }
                detail.setTag("sources", list);
                send(detail);
            }
            case "edit" -> {
                var form = StarmapEncoders.open(pattern);
                if (form == null) {
                    notice("unsupported");
                    return;
                }
                send(editorEvent(draft ? "draft" : "live", key, form, null, false, index));
            }
        }
    }

    private void openEncoded(String kind, Encoded encoded, @Nullable AEItemKey duplicate, boolean duplicateDraft, StarmapGrid index) {
        var form = StarmapEncoders.open(encoded.details());
        if (form == null) {
            notice("unsupported");
            return;
        }
        send(editorEvent(kind, encoded.details().getDefinition(), form, duplicate, duplicateDraft, index));
    }

    private NBTTagCompound editorEvent(String kind, @Nullable AEItemKey key, StarmapPatternForm form, @Nullable AEItemKey duplicate,
                                       boolean duplicateDraft, StarmapGrid index) {
        var response = message("editor");
        writableCount = readOnlyCount = 0;
        if (kind.equals("live") && key != null) {
            var counts = index.sourceCounts(key);
            writableCount = counts.writable();
            readOnlyCount = counts.readOnly();
            nextSourceCheck = getPlayer().world.getTotalWorldTime() + 10;
            if (writableCount == 0 && readOnlyCount > 0) kind = "readonly";
        }
        allowIndependentCopy = kind.equals("readonly");
        original = key;
        baseline = form;
        tooltipPattern = null;
        tooltipForm = null;
        origin = kind;
        dismissTargets();
        response.setString("origin", origin);
        response.setLong("editor", ++editorToken);
        response.setInteger("writable", writableCount);
        response.setInteger("readonly", readOnlyCount);
        response.setTag("form", form.save());
        if (key != null) response.setTag("definition", key.toTag());
        if (duplicate != null) {
            response.setTag("duplicate", duplicate.toTag());
            response.setBoolean("duplicateDraft", duplicateDraft);
        }
        return response;
    }

    private boolean refreshSourceCounts(StarmapGrid.SourceCounts counts) {
        int writable = counts.writable(), readonly = counts.readOnly();
        if (writable == writableCount && readonly == readOnlyCount) return false;
        writableCount = writable;
        readOnlyCount = readonly;
        if (writable == 0 && readonly > 0) allowIndependentCopy = true;
        var event = message("counts");
        event.setInteger("writable", writable);
        event.setInteger("readonly", readonly);
        send(event);
        return true;
    }

    private StarmapPatternForm readForm(NBTTagCompound args) {
        return StarmapPatternForm.read(args.getCompoundTag("form"));
    }

    private @Nullable Encoded encode(StarmapPatternForm form) {
        var encoder = StarmapEncoders.get(form.type());
        if (encoder == null) return null;
        var stack = encoder.encode(getPlayer().world, form);
        if (stack == null || stack.isEmpty()) return null;
        stack = stack.copy();
        stack.setCount(1);
        var pattern = PatternDetailsHelper.decodePattern(stack, getPlayer().world);
        return pattern != null && pattern.getDefinition().matches(stack) && encoder.open(pattern) != null
            ? new Encoded(stack, pattern, encoder) : null;
    }

    private void editAction(String action, NBTTagCompound args, IGrid grid, StarmapGrid index) {
        var form = readForm(args);
        boolean dirty = !baseline.equals(form);
        boolean copy = allowIndependentCopy && args.getBoolean("copy");
        boolean confirmedOrigin = !origin.equals("material") && !origin.equals("unsaved") && !copy;
        if (dirty && confirmedOrigin && action.equals("take")) {
            notice("confirm_first");
            return;
        }
        if (origin.equals("readonly") && !copy && (dirty || action.equals("confirm"))) {
            notice("readonly");
            return;
        }
        if (origin.equals("draft") && !device.drafts().contains(original)
            || (origin.equals("live") || origin.equals("readonly")) && !copy && !known(index, original)) {
            notice("stale");
            return;
        }
        Encoded encoded;
        if (!dirty && original != null) {
            var details = PatternDetailsHelper.decodePattern(original, getPlayer().world);
            var opened = details == null ? null : StarmapEncoders.open(details);
            encoded = opened == null ? null : new Encoded(original.toStack(1), details, StarmapEncoders.get(opened.type()));
        } else encoded = encode(form);
        if (encoded == null) {
            notice("invalid");
            return;
        }
        var key = encoded.details().getDefinition();
        switch (action) {
            case "confirm" -> {
                if (origin.equals("live") && !copy) {
                    var snapshot = index.sourceSnapshot(original);
                    if (refreshSourceCounts(snapshot.counts()) || args.getInteger("expectedWritable") != writableCount
                        || args.getInteger("expectedReadonly") != readOnlyCount) {
                        notice("sources_changed");
                        return;
                    }
                    var result = ((CraftingService) grid.getCraftingService()).batchPatternChanges(
                        () -> transfers.replace(grid, original, encoded.stack(), encoded.details(), snapshot.sources()));
                    report("modified", result);
                    if (result.changed() > 0) {
                        if (result.skipped() == 0) index.patternEdited(null, original, key);
                        openEncoded("live", encoded, null, false, index);
                    }
                } else {
                    boolean live = known(index, key);
                    if (origin.equals("draft")) index.patternEdited(device, original, key);
                    device.replaceDraft(origin.equals("draft") ? original : null, live ? null : key);
                    openEncoded(live ? "live" : "draft", encoded, null, false, index);
                }
            }
            case "take" -> report("delivered", transfers.take(grid, encoded.stack(), args.getBoolean("shift")));
            case "targets" -> {
                chooserPattern = encoded;
                chooserCopy = copy;
                boolean processing = encoded.details() instanceof AEProcessingPattern;
                String mapping = processing ? ((AEProcessingPattern) encoded.details()).getRecipeTypeUid() : "";
                providerSelectionSession.open("", mapping, !processing);
            }
            case "upload" -> {
                var result = transfers.upload(grid, targets(grid, encoded), null);
                report("uploaded", result);
                if (result.changed() > 0) finishUpload(encoded, index);
            }
        }
    }

    private void finishUpload(Encoded encoded, StarmapGrid index) {
        if (origin.equals("draft")) index.patternEdited(device, original, encoded.details().getDefinition());
        device.replaceDraft(origin.equals("draft") ? original : encoded.details().getDefinition(), null);
        openEncoded("live", encoded, null, false, index);
    }

    @Override
    protected IGrid getProviderSelectionGrid() {
        if (chooserPattern == null || baseline == null || getPlayer().openContainer != this || !canInteractWith(getPlayer()))
            return null;
        var grid = activeGrid();
        if (grid == null || grid != observedGrid) return null;
        if (origin.equals("draft") && !device.drafts().contains(original)) return null;
        if (!chooserCopy && (origin.equals("live") || origin.equals("readonly")) && !known(grid.getService(StarmapGrid.class), original))
            return null;
        return grid;
    }

    @Override
    protected IGrid requireProviderSelectionGrid() {
        var grid = getProviderSelectionGrid();
        if (grid == null) notice("stale");
        return grid;
    }

    @Override
    public void closeProviderSelection() {
        if (isClientSide()) sendCommand("closeTargets", new NBTTagCompound());
    }

    private void dismissTargets() {
        chooserPattern = null;
        providerSelectionSession.dismiss();
    }

    @Override
    public void onContainerClosed(@NotNull EntityPlayer player) {
        if (observedGrid != null) observedGrid.getService(StarmapGrid.class).removeEditListener(this);
        chooserPattern = null;
        providerSelectionSession.close();
        super.onContainerClosed(player);
    }

    private void report(String success, StarmapTransfers.Result result) {
        String reason = result.reason().isEmpty() ? success : result.reason();
        var message = message("notice");
        message.setString("key", "gui.ae2.Starmap." + reason);
        message.setInteger("changed", result.changed());
        message.setInteger("skipped", result.skipped());
        var retained = new NBTTagList();
        for (String text : result.retained()) retained.appendTag(new NBTTagString(text));
        message.setTag("retained", retained);
        send(message);
    }

    private void notice(String reason) {
        var tag = message("notice");
        tag.setString("key", "gui.ae2.Starmap." + reason);
        send(tag);
    }

    private StarmapTargets targets(IGrid grid, Encoded encoded) {
        return new StarmapTargets(grid, getPlayer().world, encoded.details(), encoded.encoder());
    }

    private record Encoded(ItemStack stack, IPatternDetails details, StarmapEncoder encoder) {
    }

    private final class DispatcherProviderHost extends ProviderHost {
        private IGrid chargedGrid;

        @Override
        public boolean validatesSelectedUpload() {
            return true;
        }

        @Override
        public void syncProviderSelectionOverlay(ProviderSelectionSession.ProviderSelectionOverlayOpenRequest request) {
            var response = message("targets");
            response.setLong("generation", ++targetGeneration);
            response.setString("mapping", request.mappingText());
            response.setBoolean("processing", chooserPattern.details() instanceof AEProcessingPattern);
            send(response);
        }

        @Override
        public List<ProviderDescriptor> selectableProviders(ActivePatternProviderDirectory directory, boolean assemblers) {
            var entries = new ObjectArrayList<ProviderDescriptor>();
            var grid = getProviderSelectionGrid();
            if (grid != null) {
                var lookup = targets(grid, chooserPattern);
                for (var target : lookup.candidates(null)) {
                    if (lookup.prepare(target) == null) continue;
                    var descriptor = lookup.describe(target);
                    if (descriptor != null) entries.add(descriptor);
                }
            }
            return entries;
        }

        @Override
        public PatternContainer resolveProvider(ActivePatternProviderDirectory directory, ProviderKey key, boolean assemblers) {
            return directory.resolveActive(key);
        }

        @Override
        public ItemStack getEncodedPattern() {
            return chooserPattern.stack().copy();
        }

        @Override
        public ProcessingPatternUploadResult uploadProcessingPattern(ItemStack stack, IGrid grid, ProviderKey key) {
            var target = grid.getService(ActivePatternProviderDirectory.class).resolveActive(key);
            if (target == null) return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
            var result = transfers.upload(grid, targets(grid, chooserPattern), target);
            report("uploaded", result);
            if (result.changed() == 0) return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
            finishUpload(chooserPattern, grid.getService(StarmapGrid.class));
            return ProcessingPatternUploadResult.SUCCESS;
        }

        @Override
        public ProcessingPatternUploadPreparation prepareProcessingPatternUpload(ItemStack stack, IGrid grid, ProviderKey key) {
            var target = grid.getService(ActivePatternProviderDirectory.class).resolveActive(key);
            if (target != null) {
                var prepared = targets(grid, chooserPattern).prepare(target);
                if (prepared != null) return prepared;
            }
            notice("no_target");
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET);
        }

        @Override
        public boolean consumeUploadSource(ItemStack pattern) {
            var grid = activeGrid();
            if (grid == null || grid != observedGrid || transfers.withdrawBlanks(grid, 1) != 1) {
                notice(grid == null ? "stale" : "no_blank");
                return false;
            }
            chargedGrid = grid;
            return true;
        }

        @Override
        public void restoreUploadSource() {
            if (chargedGrid != null) transfers.returnBlanks(chargedGrid, 1);
            chargedGrid = null;
        }

        @Override
        public void boundUploadComplete() {
            var grid = chargedGrid;
            chargedGrid = null;
            report("uploaded", StarmapTransfers.Result.delivered(1));
            finishUpload(chooserPattern, grid.getService(StarmapGrid.class));
        }
    }
}
