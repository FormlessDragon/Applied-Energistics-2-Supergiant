package ae2.api.stacks;

import ae2.api.storage.AEKeyFilter;
import ae2.core.AELog;
import ae2.text.TextComponentItemStack;
import mcp.MethodsReturnNonnullByDefault;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.World;
import net.minecraftforge.oredict.OreDictionary;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.annotation.ParametersAreNonnullByDefault;
import java.lang.ref.WeakReference;
import java.util.List;

public final class AEItemKey extends AEKey {
    @NotNull
    private final ItemStack stack;
    private final int hashCode;
    private final int maxStackSize;
    private final int maxDamage;
    private @Nullable WeakReference<ItemStack> renderStack;

    private AEItemKey(ItemStack stack) {
        var tag = stack.getTagCompound();
        if (tag == null || tag.isEmpty()) {
            stack.setTagCompound(OnlyReadNBTTagCompound.onlyReadEmptyNBT);
        } else if (!(tag instanceof OnlyReadNBTTagCompound)) {
            stack.setTagCompound(new OnlyReadNBTTagCompound(tag));
        }
        this.stack = stack;
        stack.setCount(1);
        this.hashCode = hashStack(stack);
        this.maxStackSize = stack.getMaxStackSize();
        this.maxDamage = stack.getMaxDamage();
    }

    @Nullable
    public static AEItemKey of(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }

        return new AEItemKey(stack.copy());
    }

    public static boolean matches(AEKey what, ItemStack itemStack) {
        return what instanceof AEItemKey itemKey && itemKey.matches(itemStack);
    }

    public static boolean is(AEKey what) {
        return what instanceof AEItemKey;
    }

    public static AEKeyFilter filter() {
        return AEItemKey::is;
    }

    public static AEItemKey of(Item item) {
        return of(new ItemStack(item));
    }

    @Nullable
    public static AEItemKey fromTag(NBTTagCompound tag) {
        try {
            var stack = new ItemStack(tag);
            return of(stack);
        } catch (Exception e) {
            AELog.debug("Tried to load an invalid item key from NBT: %s", tag, e);
            return null;
        }
    }

    public static AEItemKey fromPacket(PacketBuffer data) {
        try {
            return of(data.readItemStack());
        } catch (Exception e) {
            throw new IllegalArgumentException("Could not read item key", e);
        }
    }

    private static int hashStack(ItemStack stack) {
        int result = stack.getItem().hashCode();
        result = 31 * result + stack.getMetadata();
        var tag = nonEmptyTag(stack);
        result = 31 * result + (tag == null ? 0 : tag.hashCode());
        return result;
    }

    private static @Nullable NBTTagCompound nonEmptyTag(ItemStack stack) {
        var tag = stack.getTagCompound();
        return tag == null || tag.isEmpty() ? null : tag;
    }

    private static boolean sameStack(ItemStack left, ItemStack right) {
        if (nonEmptyTag(left) == null) {
            // Preserve vanilla equality for untagged stacks even with the empty compound installed.
            return !left.isEmpty() && !right.isEmpty() && nonEmptyTag(right) == null
                && left.getCount() == right.getCount() && left.getItem() == right.getItem()
                && left.itemDamage == right.itemDamage;
        }
        return ItemStack.areItemStacksEqual(left, right);
    }

    @Override
    public AEKeyType getType() {
        return AEKeyType.items();
    }

    @Override
    public AEItemKey dropSecondary() {
        return of(new ItemStack(stack.getItem()));
    }

    private static UnsupportedOperationException tagWrite(String key) {
        return new UnsupportedOperationException("Cannot write NBT (" + key
            + ") on an AEItemKey identity stack. Use toStack() or getRenderStack() instead.");
    }

    @Override
    public AEItemKey withoutExMsg() {
        if (!hasTagCompound()) {
            return this;
        }
        return of(new ItemStack(getItem(), 1, stack.getMetadata()));
    }

    @Override
    public int hashCode() {
        return hashCode;
    }

    public boolean is(Item item) {
        return stack.getItem() == item;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (o == null || getClass() != o.getClass()) {
            return false;
        }
        AEItemKey aeItemKey = (AEItemKey) o;
        return this.hashCode == aeItemKey.hashCode && sameStack(stack, aeItemKey.stack);
    }

    public boolean matches(Ingredient ingredient) {
        return ingredient.apply(getReadOnlyStack());
    }

    public boolean matches(ItemStack stack) {
        if (stack.isEmpty() || stack.getItem() != this.stack.getItem()
            || stack.getItemDamage() != this.stack.getItemDamage()) {
            return false;
        }
        var compare = stack.copy();
        compare.setCount(1);
        return sameStack(this.stack, compare);
    }

    /**
     * Internal identity stack. Never pass it to renderers or tooltip hooks. See {@link #getRenderStack()}.
     */
    @NotNull
    public ItemStack getReadOnlyStack() {
        return stack;
    }

    public ItemStack toStack() {
        return toStack(1);
    }

    /**
     * For transient client rendering and tooltip callbacks, which may write to their argument.
     * Never put this borrowed stack into an inventory. Use {@link #toStack()} for owned copies.
     */
    public @NotNull ItemStack getRenderStack() {
        var reference = renderStack;
        var display = reference == null ? null : reference.get();
        if (display == null || !sameStack(stack, display)) {
            display = toStack();
            renderStack = new WeakReference<>(display);
        }
        return display;
    }

    public Item getItem() {
        return stack.getItem();
    }

    public ItemStack toStack(int count) {
        if (count <= 0) {
            return ItemStack.EMPTY;
        }

        var result = stack.copy();
        if (result.getTagCompound() != null && result.getTagCompound().isEmpty()) {
            result.setTagCompound(null);
        }
        result.setCount(count);
        return result;
    }

    @Override
    public Object getPrimaryKey() {
        return stack.getItem();
    }

    @Override
    public int getFuzzySearchValue() {
        return this.stack.getItemDamage();
    }

    @Override
    public int getFuzzySearchMaxValue() {
        return maxDamage;
    }

    @Override
    @Nullable
    public ResourceLocation getId() {
        return Item.REGISTRY.getNameForObject(stack.getItem());
    }

    @Override
    public ItemStack wrapForDisplayOrFilter() {
        return toStack();
    }

    @Override
    public void addDrops(long amount, List<ItemStack> drops, World level, BlockPos pos) {
        long estimatedDrops = (amount + getMaxStackSize() - 1) / getMaxStackSize();
        if (estimatedDrops > 500) {
            super.addDrops(amount, drops, level, pos);
            return;
        }

        while (amount > 0) {
            if (drops.size() > 500) {
                AELog.warn("Tried dropping an excessive amount of items, ignoring %s %ss", amount, stack.getItem());
                break;
            }

            var taken = Math.min(amount, getMaxStackSize());
            amount -= taken;
            drops.add(toStack((int) taken));
        }
    }

    @Override
    protected ITextComponent computeDisplayName() {
        return TextComponentItemStack.of(getReadOnlyStack());
    }

    @Override
    public NBTTagCompound toTag() {
        var result = new NBTTagCompound();
        stack.writeToNBT(result);
        if (!hasTagCompound()) {
            result.removeTag("tag");
        }
        return result;
    }

    @Override
    public boolean isOD(String tag) {
        if (tag == null || tag.isEmpty()) {
            return false;
        }

        for (var oreId : OreDictionary.getOreIDs(stack)) {
            if (OreDictionary.getOreName(oreId).equals(tag)) {
                return true;
            }
        }

        return false;
    }

    @Override
    public boolean hasTagCompound() {
        return nonEmptyTag(stack) != null;
    }

    @Override
    public @Nullable NBTBase get(String componentId) {
        var tag = stack.getTagCompound();
        return tag == null ? null : tag.getTag(componentId);
    }

    @Override
    public int getTagCompoundSize() {
        var tag = stack.getTagCompound();
        return tag == null ? 0 : tag.getSize();
    }

    @SuppressWarnings("unused")
    public boolean isDamaged() {
        return stack.isItemDamaged();
    }

    public int getMaxStackSize() {
        return maxStackSize;
    }

    @Override
    public @Nullable NBTTagCompound getTagCompound() {
        return nonEmptyTag(stack);
    }

    @Override
    public void writeToPacket(PacketBuffer data) {
        var item = stack.getItem();
        data.writeItemStack(!hasTagCompound() && (item.isDamageable() || item.getShareTag()) ? toStack() : stack);
    }

    @Override
    public String toString() {
        var id = Item.REGISTRY.getNameForObject(stack.getItem());
        String idString = id != null ? id.toString() : stack.getItem().getClass().getSimpleName() + "(unregistered)";
        return hasTagCompound() ? idString + " (with tag)" : idString;
    }

    @MethodsReturnNonnullByDefault
    @ParametersAreNonnullByDefault
    static final class OnlyReadNBTTagCompound extends NBTTagCompound {
        static final NBTTagCompound onlyReadEmptyNBT = new OnlyReadNBTTagCompound(new NBTTagCompound());

        OnlyReadNBTTagCompound(NBTTagCompound compound) {
            for (var key : compound.getKeySet()) {
                super.setTag(key, compound.getTag(key));
            }
        }

        @Override
        public NBTTagCompound getCompoundTag(String key) {
            return getTag(key) instanceof NBTTagCompound child ? child : onlyReadEmptyNBT;
        }

        @Override
        public void setTag(String key, NBTBase value) {
            throw tagWrite(key);
        }

        @Override
        public void setByte(String key, byte value) {
            throw tagWrite(key);
        }

        @Override
        public void setShort(String key, short value) {
            throw tagWrite(key);
        }

        @Override
        public void setInteger(String key, int value) {
            throw tagWrite(key);
        }

        @Override
        public void setLong(String key, long value) {
            throw tagWrite(key);
        }

        @Override
        public void setFloat(String key, float value) {
            throw tagWrite(key);
        }

        @Override
        public void setDouble(String key, double value) {
            throw tagWrite(key);
        }

        @Override
        public void setString(String key, String value) {
            throw tagWrite(key);
        }

        @Override
        public void setByteArray(String key, byte[] value) {
            throw tagWrite(key);
        }

        @Override
        public void setIntArray(String key, int[] value) {
            throw tagWrite(key);
        }

        @Override
        public void removeTag(String key) {
            throw tagWrite(key);
        }

        @Override
        public void merge(NBTTagCompound other) {
            throw tagWrite("merge");
        }
    }
}
