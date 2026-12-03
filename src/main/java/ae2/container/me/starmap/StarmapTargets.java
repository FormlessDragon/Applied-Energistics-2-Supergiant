package ae2.container.me.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEItemKey;
import ae2.api.starmap.StarmapEncoders;
import ae2.container.me.patternencode.PatternProviderUploadService;
import ae2.core.AELog;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.me.service.ActivePatternProviderDirectory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;

import java.util.Comparator;
import java.util.List;

final class StarmapTargets {
    private StarmapTargets() {
    }

    static List<PatternContainer> available(IGrid grid, EntityPlayer player, ItemStack encoded, IPatternDetails details) {
        var key = AEItemKey.of(encoded);
        var form = StarmapEncoders.open(details);
        if (key == null || form == null || encoded.getCount() != 1 || !key.equals(details.getDefinition())) {
            return ObjectLists.emptyList();
        }
        var encoder = StarmapEncoders.get(form.type());
        if (encoder == null) {
            return ObjectLists.emptyList();
        }

        var directory = grid.getService(ActivePatternProviderDirectory.class);
        var candidates = new ReferenceLinkedOpenHashSet<PatternContainer>();
        if (details instanceof AEProcessingPattern processing) {
            for (var provider : PatternProviderUploadService.processingUploadCandidates(grid, player.world, processing.getRecipeTypeUid())) {
                candidates.add(provider);
            }
        } else {
            var ordered = new ObjectArrayList<>(directory.getActiveProviders());
            ordered.sort(Comparator.comparingLong(PatternContainer::getTerminalSortOrder));
            candidates.addAll(ordered);
        }

        var available = new ObjectArrayList<PatternContainer>();
        for (var target : candidates) {
            if (target.getGrid() == grid && target.isVisibleInTerminal() && !target.isReadOnly()
                && encoder.accepts(target, details) && !target.containsPattern(key)
                && firstAcceptingSlot(target.getTerminalPatternInventory(), encoded) >= 0) {
                available.add(target);
            }
        }
        return available;
    }

    static boolean insert(PatternContainer target, ItemStack encoded) {
        var key = AEItemKey.of(encoded);
        if (key == null || encoded.getCount() != 1 || target.isReadOnly() || !target.isVisibleInTerminal()
            || target.containsPattern(key)) {
            return false;
        }
        var inventory = target.getTerminalPatternInventory();
        int slot = firstAcceptingSlot(inventory, encoded);
        if (slot < 0) {
            return false;
        }
        try {
            if (inventory.insertItem(slot, encoded.copy(), false).isEmpty()) {
                return true;
            }
        } catch (RuntimeException e) {
            AELog.warn(e, "Starmap upload failed in %s slot %d", target.getClass().getName(), slot);
        }
        // A provider notification can fail after the item was already stored. Charge for the delivered pattern.
        return key.matches(inventory.getStackInSlot(slot));
    }

    static int firstAcceptingSlot(InternalInventory inventory, ItemStack encoded) {
        for (int slot = 0; slot < inventory.size(); slot++) {
            if (inventory.getStackInSlot(slot).isEmpty() && inventory.insertItem(slot, encoded.copy(), true).isEmpty()) {
                return slot;
            }
        }
        return -1;
    }
}
