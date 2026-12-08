package ae2.api.starmap;

import ae2.api.stacks.GenericStack;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.ResourceLocation;

import java.util.List;
import java.util.Objects;

/**
 * Sparse encoder slots. Empty positions are null. Options belong to the registered encoder.
 */
public record StarmapPatternForm(ResourceLocation type, List<GenericStack> inputs, List<GenericStack> outputs,
                                 NBTTagCompound options) {
    public StarmapPatternForm {
        Objects.requireNonNull(type);
        inputs = slots(inputs);
        outputs = slots(outputs);
        options = options.copy();
    }

    private static List<GenericStack> slots(List<GenericStack> source) {
        var result = new ObjectArrayList<GenericStack>(source.size());
        ListIteration.forEach(source, result::add);
        while (!result.isEmpty() && result.getLast() == null) result.removeLast();
        int size = result.size();
        if (size > 256) throw new IllegalArgumentException("Invalid starmap encoding slots");
        Object[] slots = result.elements();
        for (int i = 0; i < size; i++) {
            var slot = (GenericStack) slots[i];
            if (slot != null && slot.amount() <= 0)
                throw new IllegalArgumentException("Invalid starmap encoding slots");
        }
        return ObjectLists.unmodifiable(result);
    }

    public static StarmapPatternForm read(NBTTagCompound tag) {
        return new StarmapPatternForm(new ResourceLocation(tag.getString("type")), readSlots(tag, "inputs"),
            readSlots(tag, "outputs"), tag.getCompoundTag("options"));
    }

    private static NBTTagList writeSlots(List<GenericStack> slots) {
        var list = new NBTTagList();
        for (int i = 0, size = slots.size(); i < size; i++) list.appendTag(GenericStack.writeTag(slots.get(i)));
        return list;
    }

    private static List<GenericStack> readSlots(NBTTagCompound tag, String name) {
        var list = tag.getTagList(name, 10);
        if (list.tagCount() > 256) throw new IllegalArgumentException("Too many starmap slots");
        var result = new ObjectArrayList<GenericStack>(list.tagCount());
        for (int i = 0; i < list.tagCount(); i++) result.add(GenericStack.readTag(list.getCompoundTagAt(i)));
        return result;
    }

    @Override
    public NBTTagCompound options() {
        return options.copy();
    }

    public NBTTagCompound save() {
        var tag = new NBTTagCompound();
        tag.setString("type", type.toString());
        tag.setTag("inputs", writeSlots(inputs));
        tag.setTag("outputs", writeSlots(outputs));
        tag.setTag("options", options.copy());
        return tag;
    }
}
