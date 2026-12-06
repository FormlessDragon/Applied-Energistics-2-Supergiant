package ae2.tile.crafting;

import ae2.api.config.Settings;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.ViewItems;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.networking.GridFlags;
import ae2.api.networking.IGrid;
import ae2.api.networking.storage.IStorageService;
import ae2.api.orientation.BlockOrientation;
import ae2.api.orientation.RelativeSide;
import ae2.api.stacks.AEItemKey;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.ITerminalHost;
import ae2.api.storage.MEStorage;
import ae2.api.storage.SupplierStorage;
import ae2.api.util.IConfigManager;
import ae2.api.util.KeyTypeSelection;
import ae2.api.util.KeyTypeSelectionHost;
import ae2.container.GuiIds;
import ae2.container.ISubGui;
import ae2.core.definitions.AEBlocks;
import ae2.core.gui.GuiOpener;
import ae2.starmap.StarmapGrid;
import ae2.tile.grid.AENetworkedTile;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.EnumFacing;
import org.jetbrains.annotations.Nullable;

import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

public final class TilePatternStarmapDispatcher extends AENetworkedTile implements ITerminalHost, KeyTypeSelectionHost {
    private final KeyTypeSelection keyTypes = new KeyTypeSelection(this::saveChanges, _ -> true);
    private final ObjectLinkedOpenHashSet<AEItemKey> drafts = new ObjectLinkedOpenHashSet<>();
    private final Set<AEItemKey> readOnlyDrafts = ObjectSets.unmodifiable(drafts);
    private final IConfigManager settings = IConfigManager.builder(this::saveChanges)
                                                          .registerSetting(Settings.SORT_BY, SortOrder.NAME)
                                                          .registerSetting(Settings.SORT_DIRECTION, SortDir.ASCENDING)
                                                          .registerSetting(Settings.VIEW_MODE, ViewItems.ALL).build();
    private UUID identity = UUID.randomUUID();
    private long draftVersion = ThreadLocalRandom.current().nextLong();
    private final Object2ObjectOpenHashMap<AEItemKey, NBTTagCompound> draftRows = new Object2ObjectOpenHashMap<>();
    private int nextDraftId;

    public @Nullable NBTTagCompound draftRow(AEItemKey key) {
        var row = draftRows.get(key);
        if (row == null) {
            var pattern = PatternDetailsHelper.decodePattern(key, getWorld());
            if (pattern == null) return null;
            row = StarmapGrid.row(pattern, true);
            row.setInteger("id", --nextDraftId);
            draftRows.put(key, row);
        }
        return row;
    }

    public TilePatternStarmapDispatcher() {
        getMainNode().setFlags(GridFlags.REQUIRE_CHANNEL).setIdlePowerUsage(0);
    }

    @Override
    public EnumSet<EnumFacing> getGridConnectableSides(BlockOrientation orientation) {
        return EnumSet.of(orientation.getSide(RelativeSide.BACK), orientation.getSide(RelativeSide.BOTTOM));
    }

    public UUID identity() {
        return identity;
    }

    public long draftVersion() {
        return draftVersion;
    }

    public Set<AEItemKey> drafts() {
        return readOnlyDrafts;
    }

    public void replaceDraft(@Nullable AEItemKey original, @Nullable AEItemKey replacement) {
        boolean changed = original != null && drafts.remove(original);
        if (replacement != null) changed |= drafts.add(replacement);
        if (changed) changedDrafts();
    }

    public void replaceDrafts(Set<AEItemKey> removed, Set<AEItemKey> added) {
        boolean changed = drafts.removeAll(removed);
        changed |= drafts.addAll(added);
        if (changed) changedDrafts();
    }

    public void reconcile(IGrid grid) {
        if (!drafts.isEmpty() && drafts.removeIf(grid.getCraftingService()::isKnownPattern)) changedDrafts();
    }

    private void changedDrafts() {
        draftRows.keySet().retainAll(drafts);
        draftVersion++;
        saveChanges();
    }

    @Override
    public void loadTag(NBTTagCompound tag) {
        super.loadTag(tag);
        if (tag.hasUniqueId("starmapId")) identity = tag.getUniqueId("starmapId");
        settings.readFromNBT(tag);
        keyTypes.readFromNBT(tag);
        drafts.clear();
        draftRows.clear();
        var list = tag.getTagList("starmapDrafts", 10);
        for (int i = 0; i < list.tagCount(); i++) {
            var item = AEItemKey.fromTag(list.getCompoundTagAt(i));
            if (item != null) drafts.add(item);
        }
        draftVersion++;
    }

    @Override
    public void saveAdditional(NBTTagCompound tag) {
        super.saveAdditional(tag);
        tag.setUniqueId("starmapId", identity);
        settings.writeToNBT(tag);
        keyTypes.writeToNBT(tag);
        var list = new NBTTagList();
        for (var draft : drafts) list.appendTag(draft.toTag());
        tag.setTag("starmapDrafts", list);
    }

    @Override
    public KeyTypeSelection getKeyTypeSelection() {
        return keyTypes;
    }

    @Override
    public IConfigManager getConfigManager() {
        return settings;
    }

    @Override
    public @Nullable IStorageService getGridStorageService() {
        var grid = getMainNode().getGrid();
        return grid != null && getMainNode().isActive() ? grid.getStorageService() : null;
    }

    @Override
    public MEStorage getInventory() {
        return new SupplierStorage(() -> {
            var service = getGridStorageService();
            return service == null ? null : service.getInventory();
        });
    }

    @Override
    public ILinkStatus getLinkStatus() {
        return ILinkStatus.ofManagedNode(getMainNode());
    }

    @Override
    public void returnToMainContainer(EntityPlayer player, ISubGui previous) {
        GuiOpener.openGui(player, GuiIds.GuiKey.PATTERN_STARMAP_DISPATCHER, this, true);
    }

    @Override
    public ItemStack getMainContainerIcon() {
        return AEBlocks.PATTERN_STARMAP_DISPATCHER.stack();
    }
}
