package ae2.api.stacks;

import ae2.api.stacks.AEItemKey.OnlyReadNBTTagCompound;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.common.util.Constants;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnlyReadNBTTagCompoundTest {
    @Test
    void rejectsWritesToRoot() {
        var original = new NBTTagCompound();
        original.setInteger("n", 42);
        original.setTag("child", new NBTTagCompound());
        var before = original.copy();
        var view = new OnlyReadNBTTagCompound(original);
        var changes = new NBTTagCompound();
        changes.setTag("child", before.copy());
        assertThrows(UnsupportedOperationException.class, () -> view.setInteger("n", 0));
        assertThrows(UnsupportedOperationException.class, () -> view.setBoolean("b", true));
        assertThrows(UnsupportedOperationException.class, () -> view.setUniqueId("id", new UUID(1, 2)));
        assertThrows(UnsupportedOperationException.class, () -> view.setTag("child", changes));
        assertThrows(UnsupportedOperationException.class, () -> view.removeTag("n"));
        assertThrows(UnsupportedOperationException.class, () -> view.merge(changes));
        assertEquals(before, original);
        assertEquals(before, view);
    }

    @Test
    void borrowsChildCompoundsAndSharesTheEmptyFallback() {
        var original = new NBTTagCompound();
        var child = new NBTTagCompound();
        original.setTag("child", child);
        var view = new OnlyReadNBTTagCompound(original);
        assertSame(view.getTag("child"), view.getCompoundTag("child"));
        assertNull(view.getTag("missing"));
        var empty = view.getCompoundTag("missing");
        assertSame(OnlyReadNBTTagCompound.onlyReadEmptyNBT, empty);
        assertSame(empty, view.getCompoundTag("other"));
        assertThrows(UnsupportedOperationException.class, () -> empty.setInteger("n", 1));
        assertTrue(empty.isEmpty());
    }

    @Test
    void borrowsArraysAndListsWithoutCloning() {
        var original = new NBTTagCompound();
        original.setByteArray("bytes", new byte[]{1});
        original.setIntArray("ints", new int[]{2});
        var list = new NBTTagList();
        list.appendTag(new NBTTagCompound());
        original.setTag("list", list);
        var view = new OnlyReadNBTTagCompound(original);
        assertSame(view.getByteArray("bytes"), view.getByteArray("bytes"));
        assertSame(view.getIntArray("ints"), view.getIntArray("ints"));
        assertSame(view.getTag("list"), view.getTagList("list", Constants.NBT.TAG_COMPOUND));
        assertTrue(view.getTagList("list", Constants.NBT.TAG_STRING).isEmpty());
    }

    @Test
    void vanillaReadersSeeTheContentsAndCopiesAreWritable() throws IOException {
        var original = new NBTTagCompound();
        var id = new UUID(123, 456);
        original.setUniqueId("id", id);
        original.setInteger("n", 5);
        original.setTag("child", new NBTTagCompound());
        var view = new OnlyReadNBTTagCompound(original);
        assertTrue(view.hasUniqueId("id"));
        assertEquals(id, view.getUniqueId("id"));
        assertEquals(original.getSize(), view.getSize());
        assertEquals(original, view);
        assertEquals(view, original);
        assertEquals(original.hashCode(), view.hashCode());
        var merged = new NBTTagCompound();
        merged.merge(view);
        assertEquals(original, merged);
        var out = new ByteArrayOutputStream();
        CompressedStreamTools.writeCompressed(view, out);
        assertEquals(original, CompressedStreamTools.readCompressed(new ByteArrayInputStream(out.toByteArray())));
        var copy = view.copy();
        copy.removeTag("n");
        copy.getCompoundTag("child").setInteger("n", 7);
        assertEquals(5, view.getInteger("n"));
        assertTrue(view.getCompoundTag("child").isEmpty());
        assertFalse(copy.hasKey("n"));
    }
}
