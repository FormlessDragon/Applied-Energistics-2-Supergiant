package ae2.core.network.serverbound;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.KeyCounter;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NetworkAmountQueryPacketTest {
    @Test
    void ignoringNbtPreservesMetadataAndSaturatesMatchingAmounts() {
        Bootstrap.register();
        var inventory = new KeyCounter();
        var plain = AEItemKey.of(new ItemStack(Items.DYE, 1, 2));
        var tagged = new ItemStack(Items.DYE, 1, 2);
        var tag = new NBTTagCompound();
        tag.setString("note", "variant");
        tagged.setTagCompound(tag);
        inventory.add(plain, 7);
        inventory.add(AEItemKey.of(tagged), 3);
        inventory.add(AEItemKey.of(new ItemStack(Items.DYE, 1, 3)), 20);
        inventory.add(AEItemKey.of(Items.APPLE), 40);
        assertEquals(10, NetworkAmountQueryPacket.sumIgnoringNbt(inventory, plain));
        inventory.set(plain, Long.MAX_VALUE - 1);
        assertEquals(Long.MAX_VALUE, NetworkAmountQueryPacket.sumIgnoringNbt(inventory, plain));
    }
}
