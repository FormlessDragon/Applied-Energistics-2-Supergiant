package ae2.api.implementations.blockentities;

import ae2.api.stacks.AEItemKey;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextComponentString;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class PatternContainerGroupTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void namedMachinesShareTheirIconButDifferentSubtypesAndMissingIconsFallBack() {
        var fallback = AEItemKey.of(Items.STICK);
        var icon = AEItemKey.of(new ItemStack(Items.DYE, 1, 3));
        var groups = new ObjectLinkedOpenHashSet<PatternContainerGroup>();
        var first = new PatternContainerGroup(icon, new TextComponentString("A"), List.of());
        groups.add(first);
        assertSame(first, PatternContainerGroup.merge(groups, fallback));
        groups.add(new PatternContainerGroup(icon, new TextComponentString("B"), List.of()));
        var merged = PatternContainerGroup.merge(groups, fallback);
        assertEquals(icon, merged.icon());
        assertEquals("A", merged.tooltip().get(1).getUnformattedText());
        assertEquals("B", merged.tooltip().get(2).getUnformattedText());
        var other = new PatternContainerGroup(AEItemKey.of(new ItemStack(Items.DYE, 1, 4)),
            new TextComponentString("C"), List.of());
        groups.add(other);
        assertEquals(fallback, PatternContainerGroup.merge(groups, fallback).icon());
        groups.remove(other);
        groups.add(PatternContainerGroup.nothing());
        assertEquals(fallback, PatternContainerGroup.merge(groups, fallback).icon());
    }
}
