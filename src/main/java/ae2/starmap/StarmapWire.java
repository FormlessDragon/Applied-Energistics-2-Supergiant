package ae2.starmap;

import com.google.common.hash.Hashing;
import com.google.common.hash.HashingOutputStream;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTPrimitive;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.UUID;

public final class StarmapWire {
    private static final String[] LISTS = {"inputs", "searchInputs", "outputs"};

    private StarmapWire() {
    }

    @SuppressWarnings("UnstableApiUsage")
    public static UUID reference(NBTTagCompound definition) {
        var digest = new HashingOutputStream(Hashing.sha256(), OutputStream.nullOutputStream());
        try {
            writeCanonical(new DataOutputStream(digest), definition);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        var bytes = ByteBuffer.wrap(digest.hash().asBytes());
        return new UUID(bytes.getLong(), bytes.getLong());
    }

    private static void writeCanonical(DataOutputStream out, NBTBase tag) throws IOException {
        out.writeByte(tag.getId());
        switch (tag) {
            case NBTTagCompound compound -> {
                var keys = compound.getKeySet().toArray(String[]::new);
                Arrays.sort(keys);
                out.writeInt(keys.length);
                for (var key : keys) {
                    out.writeUTF(key);
                    writeCanonical(out, compound.getTag(key));
                }
            }
            case NBTTagList list -> {
                out.writeInt(list.tagCount());
                for (int i = 0; i < list.tagCount(); i++) writeCanonical(out, list.get(i));
            }
            case NBTPrimitive number -> {
                switch (tag.getId()) {
                    case 5 -> out.writeFloat(number.getFloat());
                    case 6 -> out.writeDouble(number.getDouble());
                    default -> out.writeLong(number.getLong());
                }
            }
            case NBTTagString string -> out.writeUTF(string.getString());
            default -> {
                var scalar = new NBTTagCompound();
                scalar.setTag("", tag);
                CompressedStreamTools.write(scalar, out);
            }
        }
    }

    public static void copyReference(NBTTagCompound source, NBTTagCompound target) {
        target.setLong("refMost", source.getLong("refMost"));
        target.setLong("refLeast", source.getLong("refLeast"));
    }

    public static boolean sameReference(NBTTagCompound first, NBTTagCompound second) {
        return first.getLong("refMost") == second.getLong("refMost")
            && first.getLong("refLeast") == second.getLong("refLeast");
    }

    public static void writePage(NBTTagCompound message, NBTTagList rows) {
        writePage(message, rows, true, false);
    }

    public static void writePage(NBTTagCompound message, NBTTagList rows, boolean search, boolean searchOnly) {
        var palette = new NBTTagList();
        var keys = new Object2IntOpenHashMap<NBTTagCompound>();
        keys.defaultReturnValue(-1);
        var result = new NBTTagList();
        for (int i = 0; i < rows.tagCount(); i++) {
            var row = rows.getCompoundTagAt(i);
            var wire = new NBTTagCompound();
            for (var key : row.getKeySet()) {
                boolean searchField = key.equals("searchInputs") || key.equals("outputs") || key.equals("providers");
                if (searchField && !search) continue;
                if (searchOnly && !searchField && !key.equals("id") && !key.equals("refMost") && !key.equals("refLeast"))
                    continue;
                switch (key) {
                    case "definition" -> {
                        var ref = new NBTTagCompound();
                        copyReference(row, ref);
                        wire.setTag(key, ref);
                    }
                    case "refMost", "refLeast" -> {
                        if (searchOnly) wire.setTag(key, row.getTag(key));
                    }
                    case "inputs", "searchInputs", "outputs" -> {
                        var list = row.getTagList(key, 10);
                        int[] ids = new int[list.tagCount()];
                        for (int j = 0; j < ids.length; j++) {
                            var item = list.getCompoundTagAt(j);
                            int id = keys.putIfAbsent(item, palette.tagCount());
                            if (id < 0) {
                                id = palette.tagCount();
                                palette.appendTag(item);
                            }
                            ids[j] = id;
                        }
                        wire.setIntArray(key, ids);
                    }
                    default -> wire.setTag(key, row.getTag(key));
                }
            }
            result.appendTag(wire);
        }
        message.setTag("palette", palette);
        message.setTag("rows", result);
    }

    public static NBTTagList readPage(NBTTagCompound message) {
        var rows = message.getTagList("rows", 10);
        var palette = message.getTagList("palette", 10);
        for (int i = 0; i < rows.tagCount(); i++) {
            var row = rows.getCompoundTagAt(i);
            for (var key : LISTS) {
                if (!row.hasKey(key, 11)) continue;
                var list = new NBTTagList();
                for (int id : row.getIntArray(key)) {
                    if (id < 0 || id >= palette.tagCount())
                        throw new IllegalArgumentException("Invalid starmap item index");
                    list.appendTag(palette.getCompoundTagAt(id));
                }
                row.setTag(key, list);
            }
        }
        return rows;
    }

    public static final class Batch {
        private final int id, pages, count;
        private final ObjectArrayList<NBTTagCompound> rows = new ObjectArrayList<>();
        private int nextPage;
        private boolean invalid;

        public Batch(NBTTagCompound begin) {
            id = begin.getInteger("batch");
            pages = begin.getInteger("pages");
            count = begin.getInteger("count");
        }

        public ObjectArrayList<NBTTagCompound> rows() {
            return rows;
        }

        public void accept(NBTTagCompound message) {
            if (id != message.getInteger("batch") || invalid) return;
            if (nextPage >= pages || nextPage != message.getInteger("page")) {
                invalid = true;
                return;
            }
            var page = readPage(message);
            if (page.tagCount() > count - rows.size()) {
                invalid = true;
                return;
            }
            for (int i = 0; i < page.tagCount(); i++) rows.add(page.getCompoundTagAt(i));
            nextPage++;
        }

        public boolean matches(NBTTagCompound end) {
            return end.getInteger("batch") == id;
        }

        public boolean complete(NBTTagCompound end) {
            return "end".equals(end.getString("event")) && matches(end) && !invalid && nextPage == pages && rows.size() == count;
        }
    }
}
