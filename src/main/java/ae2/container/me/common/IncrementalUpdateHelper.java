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

package ae2.container.me.common;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.Spliterator;
import java.util.function.Consumer;

/**
 * This utility class helps menus send grouped {@link AEKey} data to the client and keep it updated without resending
 * the full key each time. This matters when an item stack is serialized using its tag, since echoing that stack back
 * can break server-side identity or merge distinct server-side entries on the client when they share the same tag.
 */
public class IncrementalUpdateHelper implements Iterable<AEKey> {

    /**
     * Maps stacks to serial numbers. This relies on the fact that these stacks are equal iff their type is equal, and
     * two stacks with different counts are still equal.
     */
    private final AEKey2LongMap mapping = new AEKey2LongMap.OpenHashMap();
    private final Long2ObjectOpenHashMap<AEKey> bySerial = new Long2ObjectOpenHashMap<>();
    private final ObjectLinkedOpenHashSet<AEKey> changes = new ObjectLinkedOpenHashSet<>();
    private long serial;
    private boolean fullUpdate = true;

    /** Serials start at one. Zero never identifies a live entry. */
    public long getSerialOrZero(AEKey stack) {
        return this.mapping.getLong(stack);
    }

    @Nullable
    public Long getSerial(AEKey stack) {
        long value = getSerialOrZero(stack);
        return value == 0 ? null : value;
    }

    public Long getOrAssignSerial(AEKey key) {
        return getOrAssignSerialLong(key);
    }

    public long getOrAssignSerialLong(AEKey key) {
        long existing = this.mapping.putIfAbsent(key, this.serial + 1);
        if (existing != 0) return existing;
        this.bySerial.put(++this.serial, key);
        return this.serial;
    }

    @Nullable
    public AEKey getBySerial(Long serial) {
        return this.bySerial.get(serial.longValue());
    }

    public void clear() {
        this.changes.clear();
        this.fullUpdate = true;
    }

    public void reset() {
        clear();
        this.serial = 0;
        this.mapping.clear();
        this.bySerial.clear();
    }

    public void addChange(AEKey entry) {
        this.changes.addAndMoveToLast(entry);
    }

    public void removeSerial(AEKey what) {
        long removed = this.mapping.removeLong(what);
        if (removed != 0) this.bySerial.remove(removed);
    }

    public void commitChanges() {
        this.changes.clear();
        this.fullUpdate = false;
    }

    public boolean hasChanges() {
        return this.fullUpdate || !this.changes.isEmpty();
    }

    public boolean isFullUpdate() {
        return this.fullUpdate;
    }

    @Override
    @NotNull
    public Iterator<AEKey> iterator() {
        return this.changes.iterator();
    }

    @Override
    public void forEach(Consumer<? super AEKey> action) {
        this.changes.forEach(action);
    }

    @Override
    public Spliterator<AEKey> spliterator() {
        return this.changes.spliterator();
    }
}
