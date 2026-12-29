package ae2.api.stacks;

import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AEItemKeyMatchesTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void untaggedIdentityUsesTheSharedReadOnlyTag() {
        var untagged = new ItemStack(Items.IRON_PICKAXE);
        var emptyTag = untagged.copy();
        emptyTag.setTagCompound(new NBTTagCompound());
        var key = AEItemKey.of(untagged);
        var identity = key.getReadOnlyStack();
        assertSame(ItemStack.class, identity.getClass());
        assertSame(AEItemKey.OnlyReadNBTTagCompound.onlyReadEmptyNBT, identity.getTagCompound());
        assertSame(identity.getTagCompound(), AEItemKey.of(emptyTag).getReadOnlyStack().getTagCompound());
        if (!identity.hasTagCompound()) {
            identity.setTagCompound(new NBTTagCompound());
        }
        assertThrows(UnsupportedOperationException.class,
            () -> identity.getTagCompound().setTag("chiseldata", new NBTTagCompound()));
        assertFalse(key.hasTagCompound());
        assertNull(key.getTagCompound());
        assertNull(key.toStack().getTagCompound());
        assertNull(key.getRenderStack().getTagCompound());
        assertFalse(key.toTag().hasKey("tag"));
        assertEquals(key, AEItemKey.of(emptyTag));
        assertTrue(key.matches(untagged));
        assertTrue(key.matches(emptyTag));
    }

    @Test
    void identityTagRejectsChiselWritesButOwnedAndRenderStacksRemainWritable() {
        var input = new ItemStack(Items.IRON_PICKAXE);
        input.setTagInfo("tool", new NBTTagCompound());
        var key = AEItemKey.of(input);
        var identity = key.getReadOnlyStack();
        assertSame(identity.getTagCompound(), key.getTagCompound());
        assertSame(identity.getSubCompound("tool"), key.get("tool"));
        assertThrows(UnsupportedOperationException.class, () -> identity.getOrCreateSubCompound("chiseldata"));
        assertThrows(UnsupportedOperationException.class, () -> identity.getTagCompound().setTag("chiseldata", new NBTTagCompound()));
        input.getOrCreateSubCompound("chiseldata");
        key.getRenderStack().getOrCreateSubCompound("chiseldata");
        key.toStack().getOrCreateSubCompound("chiseldata");
        assertFalse(identity.getTagCompound().hasKey("chiseldata"));
    }

    @Test
    void renderCallbacksCannotChangeIdentityOrPoisonTheNextFrame() {
        var key = AEItemKey.of(Items.IRON_PICKAXE);
        var index = ObjectOpenHashSet.of(key);
        var before = key.toTag();
        var display = key.getRenderStack();
        assertNotSame(key.getReadOnlyStack(), display);
        assertSame(display, key.getRenderStack());
        display.setTagInfo("chiseldata", new NBTTagCompound());
        var clean = key.getRenderStack();
        assertNotSame(display, clean);
        assertFalse(clean.hasTagCompound());
        clean.setItemDamage(7);
        assertEquals(0, key.getRenderStack().getItemDamage());
        key.getRenderStack().shrink(1);
        assertEquals(1, key.getRenderStack().getCount());
        assertEquals(before, key.toTag());
        assertTrue(index.contains(AEItemKey.of(Items.IRON_PICKAXE)));
    }

    @Test
    void fastRejectsEmptyDifferentItemAndDamageBeforeFullComparison() {
        var key = AEItemKey.of(new ItemStack(Items.IRON_PICKAXE));
        assertFalse(key.matches(ItemStack.EMPTY));
        assertFalse(key.matches(new ItemStack(Items.APPLE)));

        var differentDamage = new ItemStack(Items.IRON_PICKAXE);
        differentDamage.setItemDamage(1);
        assertFalse(key.matches(differentDamage));

        var equal = new ItemStack(Items.IRON_PICKAXE, 16);
        assertTrue(key.matches(equal));
    }
}
