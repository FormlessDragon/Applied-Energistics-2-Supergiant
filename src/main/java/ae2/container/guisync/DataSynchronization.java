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

package ae2.container.guisync;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.shorts.Short2ObjectMaps;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;

public class DataSynchronization {
    private final Short2ObjectOpenHashMap<SynchronizedField> fields = new Short2ObjectOpenHashMap<>();
    private final short[] ids;
    private final SynchronizedField[] orderedFields;

    public DataSynchronization(Object host) {
        for (Class<?> type = host.getClass(); type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                var sync = field.getAnnotation(GuiSync.class);
                if (sync == null) continue;
                short id = sync.value();
                if (this.fields.containsKey(id)) {
                    throw new IllegalStateException("Class " + host.getClass() + " declares the same sync id twice: " + id);
                }
                this.fields.put(id, SynchronizedField.create(host, field));
            }
        }

        // The set of fields is fixed. Preserve wire order without traversing the hash table every tick.
        this.ids = new short[this.fields.size()];
        this.orderedFields = new SynchronizedField[this.ids.length];
        int index = 0;
        for (var it = Short2ObjectMaps.fastIterator(this.fields); it.hasNext(); ) {
            var entry = it.next();
            this.ids[index] = entry.getShortKey();
            this.orderedFields[index++] = entry.getValue();
        }
    }

    public boolean hasChanges() {
        return firstChange() < this.orderedFields.length;
    }

    private int firstChange() {
        for (int i = 0; i < this.orderedFields.length; i++) {
            if (this.orderedFields[i].hasChanges()) return i;
        }
        return this.orderedFields.length;
    }

    /** Encode once for all listeners. An idle tick needs neither a buffer nor a packet. */
    public byte @Nullable [] createUpdate() {
        int first = firstChange();
        if (first == this.orderedFields.length) return null;
        ByteBuf data = Unpooled.buffer();
        try {
            writeFields(data, false, first);
            byte[] payload = new byte[data.readableBytes()];
            data.readBytes(payload);
            return payload;
        } finally {
            data.release();
        }
    }

    public void writeFull(ByteBuf data) {
        writeFields(data, true, 0);
    }

    public void writeUpdate(ByteBuf data) {
        writeFields(data, false, firstChange());
    }

    private void writeFields(ByteBuf data, boolean includeUnchanged, int first) {
        for (int i = first; i < this.orderedFields.length; i++) {
            var field = this.orderedFields[i];
            if (includeUnchanged || i == first || field.hasChanges()) {
                data.writeShort(this.ids[i]);
                field.write(data);
            }
        }
        data.writeShort(-1);
    }

    public ShortSet readUpdate(ByteBuf data) {
        ShortSet updatedFields = new ShortOpenHashSet();
        readUpdate(data, updatedFields);
        return updatedFields;
    }

    public void readUpdate(ByteBuf data, ShortSet updatedFields) {
        for (short key = data.readShort(); key != -1; key = data.readShort()) {
            SynchronizedField field = this.fields.get(key);
            if (field == null) {
                throw new IllegalArgumentException("Server sent unknown GUI field " + key);
            }

            field.read(data);
            updatedFields.add(key);
        }
    }

    public boolean hasFields() {
        return this.orderedFields.length != 0;
    }
}
