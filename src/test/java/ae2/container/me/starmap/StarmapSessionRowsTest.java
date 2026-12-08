package ae2.container.me.starmap;

import ae2.starmap.StarmapGrid;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapSessionRowsTest {
    private static NBTTagCompound row(int id, String name) {
        var data = new NBTTagCompound();
        var definition = new NBTTagCompound();
        definition.setString("name", name);
        data.setInteger("id", id);
        data.setTag("definition", definition);
        return data;
    }

    @Test
    void searchMetadataRetainsRowIdentityAndRejectsDataForADifferentDefinition() {
        var session = new StarmapSessionRows();
        var row = row(1, "pattern");
        var ref = new UUID(12, 34);
        row.getCompoundTag("definition").setUniqueId("ref", ref);
        session.apply(true, List.of(row));
        long version = session.revision();
        var metadata = new NBTTagCompound();
        metadata.setInteger("id", 1);
        metadata.setUniqueId("ref", new UUID(99, 99));
        assertTrue(session.mergeSearch(List.of(metadata)).isEmpty());
        metadata.setUniqueId("ref", ref);
        var providers = new NBTTagList();
        providers.appendTag(new NBTTagString("Assembler"));
        metadata.setTag("providers", providers);
        assertSame(row, session.mergeSearch(List.of(metadata)).getFirst());
        assertEquals(version, session.revision());
        assertSame(row, session.activeRow(1));
        assertEquals("Assembler", row.getTagList("providers", 8).getStringTagAt(0));
        assertFalse(row.hasKey("searchInputs"));
    }

    @Test
    void bothEndsKeepRemovedRowsUntilRestoreOrReopen() {
        var server = new StarmapSessionRows();
        var client = new StarmapSessionRows();
        var a = row(1, "first");
        var b = row(2, "second");
        for (var menu : List.of(server, client)) {
            menu.apply(true, List.of(a, b));
            menu.apply(false, List.of(StarmapGrid.removal(1)));
            assertTrue(CollectionLoops.anyMatch(menu.rows(), r -> r.getBoolean("inactive")));
            assertSame(b, menu.rows().getFirst());
            assertEquals(1, menu.lastChange().removed().size());
            assertFalse(a.hasKey("inactive"));
            menu.apply(false, List.of(row(3, "first")));
            assertEquals(2, menu.rows().size());
            assertFalse(CollectionLoops.anyMatch(menu.rows(), r -> r.getBoolean("inactive")));
            menu.apply(true, List.of(row(1, "second")));
            assertTrue(CollectionLoops.anyMatch(menu.rows(), r -> r.getBoolean("inactive")
                && r.getCompoundTag("definition").equals(a.getCompoundTag("definition"))));
        }
        assertEquals(server.rows(), client.rows());
        var reopened = new StarmapSessionRows();
        reopened.apply(true, List.of(b));
        assertEquals(List.of(b), reopened.rows());
    }

    @Test
    void editRemovesItsOriginalWhileUnrelatedRemovalsStillBecomeInactive() {
        var rows = new StarmapSessionRows();
        rows.apply(true, List.of(row(1, "original"), row(2, "removed")));
        var edit = StarmapGrid.removal(1);
        edit.setBoolean("replaced", true);
        var replacement = row(3, "edited");
        rows.apply(false, List.of(edit, replacement, StarmapGrid.removal(2)));
        assertEquals(2, rows.rows().size());
        assertSame(replacement, rows.activeRow(3));
        assertTrue(CollectionLoops.anyMatch(rows.rows(), r -> r.getInteger("id") == 2 && r.getBoolean("inactive")));
    }

    @Test
    void reopeningReplacesOnlyChangedBlocksAndSeparatesDeviceDraftsFromSessionRemovals() {
        var rows = new StarmapSessionRows();
        var unchanged = row(130, "same");
        var draft = row(-1, "draft");
        draft.setBoolean("draft", true);
        rows.apply(true, List.of(row(1, "gone"), row(2, "second"), unchanged, draft));
        rows.apply(false, List.of(StarmapGrid.removal(2)));
        assertEquals(1, rows.removeSessionRows(false).removed().size());
        assertSame(draft, rows.activeRow(-1));
        var changes = rows.reconcile(List.of(row(3, "new")), false, new int[]{0});
        rows.apply(false, changes, false);
        assertFalse(rows.contains(1));
        assertTrue(rows.contains(3));
        assertSame(unchanged, rows.activeRow(130));
        assertEquals(List.of(draft), rows.removeSessionRows(true).removed());
        assertEquals(2, rows.rows().size());
    }

    @Test
    @SuppressWarnings({"CloneableClassInSecureContext", "AnonymousInnerClassMayBeStatic"})
    void deltaReadsOnlyLogicalRowsUsingTheSupportedAccessMethod() {
        var a = row(1, "first");
        var b = row(2, "second");
        var spare = row(3, "unused");
        var padded = ObjectArrayList.wrap(new NBTTagCompound[]{a, b, spare}, 2);
        var indexed = new ArrayList<>(List.of(a, b)) {
            @Override
            public @NotNull Iterator<NBTTagCompound> iterator() {
                throw new AssertionError("Expected indexed access");
            }
        };
        var sequential = new LinkedList<>(List.of(a, b)) {
            @Override
            public NBTTagCompound get(int index) {
                throw new AssertionError("Expected sequential access");
            }
        };
        for (List<NBTTagCompound> rows : List.of(padded, indexed, sequential)) {
            var session = new StarmapSessionRows();
            session.apply(false, rows);
            assertEquals(List.of(a, b), session.rows());
            assertFalse(session.contains(3));
        }
    }

    @Test
    void queuedRevisionsDiscardIntermediateRowsAndKeepDistinctCopies() {
        var changes = new StarmapSessionRows.PendingChanges();
        var old = row(1, "old");
        var middle = row(2, "temporary");
        var copy = middle.copy();
        var updated = row(3, "new");
        changes.add(new StarmapSessionRows.Change(List.of(old), List.of(middle, copy)));
        changes.add(new StarmapSessionRows.Change(List.of(middle), List.of(updated)));
        var merged = changes.drain();
        assertEquals(List.of(old), merged.removed());
        assertEquals(2, merged.added().size());
        assertSame(copy, merged.added().getFirst());
        assertSame(updated, merged.added().getLast());
        assertNull(changes.drain());
    }
}
