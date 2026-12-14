package ae2.api.crafting;

import net.minecraft.nbt.NBTTagCompound;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** CPU tasks can preserve a derived pattern independently of the item used for display. */
public final class CraftingTaskPatterns {
    private static final ConcurrentHashMap<String, Function<NBTTagCompound, Persistent>> READERS =
        new ConcurrentHashMap<>();

    private CraftingTaskPatterns() {}

    public interface Persistent extends IPatternDetails {
        String taskType();
        NBTTagCompound saveTask();
        boolean matchesSource(IPatternDetails candidate);
    }

    public static void register(String type, Function<NBTTagCompound, Persistent> reader) {
        if (type.isBlank() || READERS.putIfAbsent(type, reader) != null)
            throw new IllegalArgumentException("Invalid or duplicate task pattern " + type);
    }

    public static NBTTagCompound write(Persistent pattern) {
        var tag = new NBTTagCompound();
        tag.setString("Type", pattern.taskType());
        tag.setTag("Data", pattern.saveTask());
        return tag;
    }

    public static Persistent read(NBTTagCompound tag) {
        String type = tag.getString("Type");
        var reader = READERS.get(type);
        if (reader == null) throw new IllegalArgumentException("Unknown task pattern " + type);
        var result = reader.apply(tag.getCompoundTag("Data"));
        if (result == null || !type.equals(result.taskType()))
            throw new IllegalArgumentException("Invalid task pattern " + type);
        return result;
    }
}
