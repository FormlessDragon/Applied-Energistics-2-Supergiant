package ae2.me;

import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ManagedGridNodePersistenceTest {
    @Test
    void saveBeforeFirstTickRetainsOnlyTheNamedNodeAndDoesNotAliasItsData() {
        var node = new ManagedGridNode(this, (_, _) -> {}).setTagName("proxy");
        var data = new NBTTagCompound();
        data.setInteger("p", 42);
        data.setString("service", "saved");
        var input = new NBTTagCompound();
        input.setTag("proxy", data);
        input.setInteger("unrelated", 1);
        node.loadFromNBT(input);

        var saved = new NBTTagCompound();
        node.saveToNBT(saved);
        assertEquals(data, saved.getCompoundTag("proxy"));
        assertFalse(saved.hasKey("unrelated"));
        saved.getCompoundTag("proxy").removeTag("p");
        node.saveToNBT(saved);
        assertEquals(42, saved.getCompoundTag("proxy").getInteger("p"));
    }
}
