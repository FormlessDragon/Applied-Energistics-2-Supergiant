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

package ae2.me.storage;

import ae2.api.config.Actionable;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.MEStorageChangeListener;
import ae2.api.storage.MEStorageMonitor;
import ae2.core.AELog;
import ae2.core.localization.GuiText;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectRBTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectSortedMap;
import it.unimi.dsi.fastutil.ints.IntComparator;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.util.text.ITextComponent;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

public class NetworkStorage implements MEStorageMonitor {
    private static final IntComparator PRIORITY_SORTER = (first, second) -> Integer.compare(second, first);
    private final Int2ObjectSortedMap<MountBucket> priorityInventory =
        new Int2ObjectRBTreeMap<>(PRIORITY_SORTER);
    private final Map<MEStorageMonitor, ObjectArrayList<MountedStorage>> mountsByInventory = new Reference2ObjectOpenHashMap<>();
    private final ObjectArrayList<MEStorageMonitor> secondPassInventories = new ObjectArrayList<>();
    private final Reference2ObjectLinkedOpenHashMap<MEStorageChangeListener, ListenerRegistration> listeners =
        new Reference2ObjectLinkedOpenHashMap<>();
    @Nullable
    private MountBucket[] priorityOrder;
    @Nullable
    private ListenerRegistration[] listenerOrder;
    private final Supplier<KeyCounter> cachedContents;
    private final Runnable invalidationCallback;
    private final FlowRecorder flowRecorder;
    private boolean mountsInUse;
    private int lastSnapshotTypes;
    @Nullable
    private MEStorageMonitor enumeratingInventory;
    @Nullable
    private ObjectArrayList<QueuedOperation> queuedOperations;
    @Nullable
    private Set<MEStorageMonitor> queuedRemovals;
    private boolean dispatchingListeners;
    private boolean dispatchingListUpdate;
    private boolean listUpdatePending;

    public NetworkStorage(Supplier<KeyCounter> cachedContents, Runnable invalidationCallback) {
        this(cachedContents, invalidationCallback, null);
    }

    public NetworkStorage(Supplier<KeyCounter> cachedContents, Runnable invalidationCallback, FlowRecorder flowRecorder) {
        this.cachedContents = cachedContents;
        this.invalidationCallback = invalidationCallback;
        this.flowRecorder = flowRecorder;
    }

    public void mount(int priority, MEStorageMonitor inventory) {
        Objects.requireNonNull(inventory, "inventory");
        if (this.mountsInUse) {
            if (this.queuedOperations == null) {
                this.queuedOperations = new ObjectArrayList<>();
            }
            this.queuedOperations.add(new QueuedOperation(true, priority, inventory));
            return;
        }

        var bucket = this.priorityInventory.get(priority);
        if (bucket == null) {
            bucket = new MountBucket(priority);
            this.priorityInventory.put(priority, bucket);
            this.priorityOrder = null;
        }
        if (bucket.shouldCompactBeforeAppend()) {
            bucket.compact();
        }
        var mountedStorage = bucket.add(inventory);
        this.mountsByInventory.computeIfAbsent(inventory, ignored -> new ObjectArrayList<>()).add(mountedStorage);
    }

    public void unmount(MEStorageMonitor inventory) {
        Objects.requireNonNull(inventory, "inventory");
        if (this.mountsInUse) {
            if (this.queuedOperations == null) {
                this.queuedOperations = new ObjectArrayList<>();
            }
            this.queuedOperations.add(new QueuedOperation(false, 0, inventory));
            if (this.queuedRemovals == null) {
                this.queuedRemovals = new ReferenceOpenHashSet<>();
            }
            this.queuedRemovals.add(inventory);
            return;
        }

        var mountedStorages = this.mountsByInventory.remove(inventory);
        if (mountedStorages == null) {
            return;
        }

        Object[] elements = mountedStorages.elements();
        for (int i = 0, size = mountedStorages.size(); i < size; i++) {
            var mountedStorage = (MountedStorage) elements[i];
            var bucket = mountedStorage.bucket;
            bucket.remove(mountedStorage);
            if (bucket.isEmpty()) {
                this.priorityOrder = null;
                var removedBucket = this.priorityInventory.remove(bucket.priority);
                if (removedBucket != bucket) {
                    throw new IllegalStateException("Storage priority index and mount bucket diverged");
                }
            } else if (bucket.shouldCompactBeforeAppend()) {
                bucket.compact();
            }
        }
    }

    // Mount changes are deferred until traversal ends. Existing buckets keep their identity during compaction.
    private MountBucket[] priorityOrder() {
        if (this.priorityOrder == null) {
            var order = new MountBucket[this.priorityInventory.size()];
            int i = 0;
            for (var it = Int2ObjectMaps.fastIterator(this.priorityInventory); it.hasNext(); ) {
                order[i++] = it.next().getValue();
            }
            this.priorityOrder = order;
        }
        return this.priorityOrder;
    }

    @Override
    public long insert(AEKey what, long amount, Actionable mode, IActionSource source) {
        if (amount <= 0 || this.mountsInUse) {
            return 0;
        }
        long remaining = amount;
        boolean stickyStorageFound = false;

        this.mountsInUse = true;
        try {
            var buckets = priorityOrder();
            sticky:
            for (var bucket : buckets) {
                bucket.compact();
                Object[] mounts = bucket.mounts.elements();
                for (int i = 0, size = bucket.liveMountCount; i < size; i++) {
                    var inventory = ((MountedStorage) mounts[i]).inventory;
                    if (isQueuedForRemoval(inventory)) {
                        continue;
                    }
                    if (inventory.isStickyStorageFor(what, source)) {
                        long inserted = inventory.insert(what, remaining, mode, source);
                        remaining -= inserted;
                        stickyStorageFound = true;
                        if (remaining <= 0) break sticky;
                    }
                }
            }

            if (!stickyStorageFound) {
                regular:
                for (var bucket : buckets) {
                    // The sticky pass visited and compacted every bucket if it found no sticky storage.
                    this.secondPassInventories.clear();
                    Object[] mounts = bucket.mounts.elements();
                    for (int i = 0, size = bucket.liveMountCount; i < size; i++) {
                        var inventory = ((MountedStorage) mounts[i]).inventory;
                        if (isQueuedForRemoval(inventory)) {
                            continue;
                        }
                        if (inventory.isPreferredStorageFor(what, source)) {
                            long inserted = inventory.insert(what, remaining, mode, source);
                            remaining -= inserted;
                            if (remaining <= 0) break regular;
                        } else {
                            this.secondPassInventories.add(inventory);
                        }
                    }

                    Object[] deferred = this.secondPassInventories.elements();
                    for (int i = 0, size = this.secondPassInventories.size(); i < size; i++) {
                        var inventory = (MEStorageMonitor) deferred[i];
                        if (isQueuedForRemoval(inventory)) {
                            continue;
                        }
                        long inserted = inventory.insert(what, remaining, mode, source);
                        remaining -= inserted;
                        if (remaining <= 0) break regular;
                    }
                }
            }
        } finally {
            this.secondPassInventories.clear();
            this.mountsInUse = false;
            flushQueued();
        }
        long inserted = amount - remaining;
        if (mode == Actionable.MODULATE && inserted > 0 && this.flowRecorder != null) {
            this.flowRecorder.record(what, inserted, source);
        }
        return inserted;
    }

    @Override
    public long extract(AEKey what, long amount, Actionable mode, IActionSource source) {
        if (amount <= 0 || this.mountsInUse) {
            return 0;
        }
        long extracted = 0;

        this.mountsInUse = true;
        try {
            extraction:
            for (var bucket : priorityOrder()) {
                bucket.compact();
                Object[] mounts = bucket.mounts.elements();
                for (int i = 0, size = bucket.liveMountCount; i < size; i++) {
                    var inventory = ((MountedStorage) mounts[i]).inventory;
                    if (isQueuedForRemoval(inventory)) {
                        continue;
                    }
                    long extractedNow = inventory.extract(what, amount - extracted, mode, source);
                    extracted += extractedNow;
                    if (extracted >= amount) break extraction;
                }
            }
        } finally {
            this.mountsInUse = false;
            flushQueued();
        }
        if (mode == Actionable.MODULATE && extracted > 0 && this.flowRecorder != null) {
            this.flowRecorder.record(what, -extracted, source);
        }
        return extracted;
    }

    @Override
    public int getEstimatedStackCount() {
        // Never walk mounts or force a cache refresh to estimate the size of a possibly cyclic subnet.
        return lastSnapshotTypes;
    }

    @Override
    public void getAvailableStacks(KeyCounter out) {
        getAvailableStacks(out, null);
    }

    /** Filter directly into the caller's counter without copying the entire subnet first. */
    void getAvailableStacks(KeyCounter out, @Nullable Predicate<AEKey> filter) {
        if (mountsInUse) return;
        var snapshot = this.cachedContents.get();
        lastSnapshotTypes = snapshot.getPrimaryKeyCount();
        if (filter == null) {
            out.addAll(snapshot);
        } else {
            snapshot.forEach((key, amount) -> {
                if (filter.test(key)) out.add(key, amount);
            });
        }
    }

    /**
     * Enumerates mounted storage directly. Only the owning storage service uses this to rebuild its aggregate cache.
     *
     * @return false if an active operation prevented enumeration; the caller must keep its previous cache
     */
    public boolean getAvailableStacksRaw(KeyCounter out) {
        if (this.mountsInUse) {
            AELog.error("Reentrant raw network storage enumeration; invalidating the storage cache.");
            this.invalidationCallback.run();
            return false;
        }
        this.mountsInUse = true;
        try {
            for (var bucket : priorityOrder()) {
                bucket.compact();
                Object[] mounts = bucket.mounts.elements();
                for (int i = 0, size = bucket.liveMountCount; i < size; i++) {
                    var inventory = ((MountedStorage) mounts[i]).inventory;
                    if (isQueuedForRemoval(inventory)) {
                        continue;
                    }
                    this.enumeratingInventory = inventory;
                    inventory.getAvailableStacks(out);
                    this.enumeratingInventory = null;
                }
            }
            lastSnapshotTypes = out.getPrimaryKeyCount();
        } finally {
            this.enumeratingInventory = null;
            this.mountsInUse = false;
            flushQueued();
        }
        return true;
    }

    /**
     * Identifies the source whose authoritative contents are currently being read by the owning service.
     */
    public boolean isEnumerating(MEStorageMonitor inventory) {
        return this.enumeratingInventory == inventory;
    }

    @Override
    public KeyCounter getAvailableStacks() {
        var result = KeyCounter.saturating();
        getAvailableStacks(result);
        return result;
    }

    @Override
    public void addListener(MEStorageChangeListener listener, Object verificationToken) {
        if (this.listeners.containsKey(listener)) {
            throw new IllegalStateException("The storage listener is already registered.");
        }
        this.listeners.put(listener, new ListenerRegistration(listener, verificationToken));
        this.listenerOrder = null;
    }

    @Override
    public void removeListener(MEStorageChangeListener listener) {
        var registration = this.listeners.remove(listener);
        if (registration != null) {
            registration.active = false;
            this.listenerOrder = null;
        }
    }

    public boolean hasListeners() {
        return !this.listeners.isEmpty();
    }

    public boolean isDispatchingListeners() {
        return this.dispatchingListeners;
    }

    public void postChange(AEKey what, long delta) {
        dispatchListeners(what, delta, false);
    }

    public void postListUpdate() {
        dispatchListeners(null, 0, true);
    }

    private void dispatchListeners(@Nullable AEKey what, long delta, boolean listUpdate) {
        if (this.dispatchingListeners) {
            AELog.error("Reentrant network storage listener notification; scheduling a full storage refresh.");
            if (!this.listUpdatePending && !this.dispatchingListUpdate) {
                this.listUpdatePending = true;
                this.invalidationCallback.run();
            }
            return;
        }

        if (this.listeners.isEmpty()) return;
        // Callbacks may invalidate the cached order. This dispatch keeps its original registrations.
        var order = this.listenerOrder;
        if (order == null) {
            order = new ListenerRegistration[this.listeners.size()];
            int i = 0;
            for (var it = Reference2ObjectMaps.fastIterator(this.listeners); it.hasNext(); ) {
                order[i++] = it.next().getValue();
            }
            this.listenerOrder = order;
        }
        this.dispatchingListeners = true;
        this.dispatchingListUpdate = listUpdate;
        try {
            for (ListenerRegistration registration : order) {
                if (!registration.active) {
                    continue;
                }
                String callback = "isValid";
                try {
                    if (!registration.listener.isValid(registration.verificationToken)) {
                        removeRegistration(registration);
                        continue;
                    }
                    // Validation itself may unregister or replace this registration.
                    if (!registration.active) {
                        continue;
                    }
                    if (listUpdate) {
                        callback = "onListUpdate";
                        registration.listener.onListUpdate();
                    } else {
                        callback = "onStackChange";
                        registration.listener.onStackChange(what, delta);
                    }
                } catch (RuntimeException exception) {
                    removeRegistration(registration);
                    AELog.error(exception, "Network storage listener " + registration.listener.getClass().getName()
                        + " failed in " + callback + "; removing the failed registration.");
                }
            }
        } finally {
            this.dispatchingListUpdate = false;
            this.dispatchingListeners = false;
        }

        if (this.listUpdatePending) {
            this.listUpdatePending = false;
            postListUpdate();
        }
    }

    private void removeRegistration(ListenerRegistration registration) {
        registration.active = false;
        if (this.listeners.remove(registration.listener, registration)) {
            this.listenerOrder = null;
        }
    }

    @Override
    public ITextComponent getDescription() {
        return GuiText.MENetworkStorage.text();
    }

    private void flushQueued() {
        if (this.queuedOperations == null) {
            return;
        }

        var queued = this.queuedOperations;
        this.queuedOperations = null;
        this.queuedRemovals = null;
        Object[] operations = queued.elements();
        for (int i = 0, size = queued.size(); i < size; i++) {
            var operation = (QueuedOperation) operations[i];
            if (operation.mount()) {
                mount(operation.priority(), operation.inventory());
            } else {
                unmount(operation.inventory());
            }
        }
    }

    private boolean isQueuedForRemoval(MEStorageMonitor inventory) {
        return this.queuedRemovals != null && this.queuedRemovals.contains(inventory);
    }

    /**
     * Receives the signed content changes performed on this network storage. Only invoked for actual changes, i.e.
     * never for {@link Actionable#SIMULATE} and never with a zero delta.
     */
    @FunctionalInterface
    public interface FlowRecorder {
        void record(AEKey what, long delta, IActionSource source);
    }

    private record QueuedOperation(boolean mount, int priority, MEStorageMonitor inventory) {
    }

    private static final class MountBucket {
        private final int priority;
        private final ObjectArrayList<MountedStorage> mounts = new ObjectArrayList<>();
        private int liveMountCount;
        private boolean dirty;

        private MountBucket(int priority) {
            this.priority = priority;
        }

        private MountedStorage add(MEStorageMonitor inventory) {
            var mountedStorage = new MountedStorage(this, inventory, this.mounts.size());
            this.mounts.add(mountedStorage);
            this.liveMountCount++;
            return mountedStorage;
        }

        private void remove(MountedStorage mountedStorage) {
            if (!mountedStorage.active || mountedStorage.bucket != this
                || this.mounts.get(mountedStorage.index) != mountedStorage) {
                throw new IllegalStateException("Storage identity index and mount position diverged");
            }

            this.mounts.set(mountedStorage.index, null);
            mountedStorage.active = false;
            this.liveMountCount--;
            this.dirty = true;
        }

        private boolean isEmpty() {
            return this.liveMountCount == 0;
        }

        private boolean shouldCompactBeforeAppend() {
            return this.dirty && this.liveMountCount * 2 <= this.mounts.size();
        }

        private void compact() {
            if (!this.dirty) {
                return;
            }

            int writeIndex = 0;
            int physicalSize = this.mounts.size();
            Object[] elements = this.mounts.elements();
            for (int readIndex = 0; readIndex < physicalSize; readIndex++) {
                var mountedStorage = (MountedStorage) elements[readIndex];
                if (mountedStorage == null) {
                    continue;
                }

                elements[writeIndex] = mountedStorage;
                mountedStorage.index = writeIndex++;
            }

            this.mounts.size(writeIndex);
            if (writeIndex != this.liveMountCount) {
                throw new IllegalStateException("Storage mount bucket live count diverged during compaction");
            }
            this.dirty = false;
        }
    }

    private static final class MountedStorage {
        private final MountBucket bucket;
        private final MEStorageMonitor inventory;
        private int index;
        private boolean active = true;

        private MountedStorage(MountBucket bucket, MEStorageMonitor inventory, int index) {
            this.bucket = bucket;
            this.inventory = inventory;
            this.index = index;
        }
    }

    private static final class ListenerRegistration {
        private final MEStorageChangeListener listener;
        private final Object verificationToken;
        private boolean active = true;

        private ListenerRegistration(MEStorageChangeListener listener, Object verificationToken) {
            this.listener = listener;
            this.verificationToken = verificationToken;
        }
    }
}
