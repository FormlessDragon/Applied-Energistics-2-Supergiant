package ae2.items.tools.powered;

import ae2.api.implementations.items.WirelessTerminalDefinition;
import ae2.api.inventories.InternalInventory;
import ae2.api.upgrades.IUpgradeInventory;
import ae2.api.upgrades.Upgrades;
import ae2.core.definitions.AEItems;
import ae2.util.Platform;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.InternalInventoryHost;
import ae2.util.inv.filter.IAEItemFilter;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.jetbrains.annotations.ApiStatus;

import java.util.Set;

import static ae2.api.upgrades.ItemUpgradeInventory.TAG_UPGRADES;

@ApiStatus.Internal
public final class WirelessUniversalTerminalUpgradeInventory extends AppEngInternalInventory
    implements InternalInventoryHost, IUpgradeInventory {
    private final WirelessUniversalTerminalItem item;
    private final ItemStack stack;
    private Reference2IntMap<Item> installed;

    WirelessUniversalTerminalUpgradeInventory(WirelessUniversalTerminalItem item, ItemStack stack) {
        super(null, getSlotCount(item, stack), 1);
        this.item = item;
        this.stack = stack;
        this.setHost(this);
        this.setFilter(new UpgradeFilter());

        if (stack.hasTagCompound()) {
            readFromNBT(stack.getTagCompound(), TAG_UPGRADES);
        }
    }

    private static int getSlotCount(WirelessUniversalTerminalItem item, ItemStack stack) {
        int slots = 0;
        for (String id : item.getInstalledTerminalIds(stack)) {
            WirelessTerminalDefinition definition = WirelessTerminalRegistry.definitionOfId(id);
            if (definition != null) {
                slots += definition.upgradeSlots();
            }
        }
        return slots;
    }

    private static boolean isUniqueWirelessUpgrade(Item upgradeCard) {
        return upgradeCard == AEItems.QUANTUM_BRIDGE_CARD.item()
            || upgradeCard == AEItems.MAGNET_CARD.item();
    }

    @Override
    public Item getUpgradableItem() {
        return stack.getItem();
    }

    @Override
    public int getInstalledUpgrades(Item upgradeCard) {
        if (installed == null) {
            var counts = new Reference2IntOpenHashMap<Item>(2);
            for (int i = 0, slots = size(); i < slots; i++) {
                var card = getStackInSlot(i);
                if (!card.isEmpty()) counts.addTo(card.getItem(), 1);
            }
            if (!counts.isEmpty()) {
                var ids = item.getInstalledTerminalIds(stack);
                for (var it = Reference2IntMaps.fastIterator(counts); it.hasNext(); ) {
                    var entry = it.next();
                    int limit = getMaxInstalled(entry.getKey(), ids);
                    if (entry.getIntValue() > limit) entry.setValue(Math.max(0, limit));
                }
            }
            installed = counts;
        }
        return installed.getInt(upgradeCard);
    }

    @Override
    public int getMaxInstalled(Item upgradeCard) {
        return getMaxInstalled(upgradeCard, item.getInstalledTerminalIds(stack));
    }

    private static int getMaxInstalled(Item upgradeCard, Set<String> ids) {
        int max = 0;
        for (String id : ids) {
            WirelessTerminalDefinition definition = WirelessTerminalRegistry.definitionOfId(id);
            if (definition != null) {
                max += Upgrades.getMaxInstallable(upgradeCard, definition.item());
            }
        }
        return isUniqueWirelessUpgrade(upgradeCard) ? Math.min(1, max) : max;
    }

    @Override
    public void readFromNBT(NBTTagCompound data, String subtag) {
        super.readFromNBT(data, subtag);
        this.installed = null;
    }

    @Override
    public void saveChangedInventory(AppEngInternalInventory inv) {
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null) {
            tag = new NBTTagCompound();
        }
        writeToNBT(tag, TAG_UPGRADES);
        stack.setTagCompound(Platform.isNbtEmpty(tag) ? null : tag);
    }

    @Override
    public void onChangeInventory(AppEngInternalInventory inv, int slot) {
        this.installed = null;
        item.onUpgradesChanged(stack, this);
    }

    @Override
    public boolean isClientSide() {
        return false;
    }

    private class UpgradeFilter implements IAEItemFilter {
        @Override
        public boolean allowInsert(InternalInventory inv, int slot, ItemStack stack) {
            Item cardItem = stack.getItem();
            return Upgrades.isUpgradeCardItem(stack) && getInstalledUpgrades(cardItem) < getMaxInstalled(cardItem);
        }
    }
}
