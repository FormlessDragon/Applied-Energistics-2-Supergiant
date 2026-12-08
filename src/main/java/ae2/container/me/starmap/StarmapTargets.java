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
import com.google.common.collect.Iterators;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterators;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.NotNull;

import java.util.Comparator;
import java.util.Iterator;
import java.util.Objects;

final class StarmapTargets {
    private StarmapTargets() {
    }

    @SuppressWarnings("NullableProblems")
    static Iterator<PatternContainer> available(IGrid grid, EntityPlayer player, ItemStack encoded, IPatternDetails details) {
        var key = details.getDefinition();
        var form = StarmapEncoders.open(details);
        if (form == null) {
            return ObjectIterators.emptyIterator();
        }
        var encoder = StarmapEncoders.get(form.type());
        if (encoder == null) {
            return ObjectIterators.emptyIterator();
        }

        Iterable<PatternContainer> candidates;
        if (details instanceof AEProcessingPattern processing) {
            candidates = PatternProviderUploadService.processingUploadCandidates(grid, player.world, processing.getRecipeTypeUid());
        } else {
            var directory = grid.getService(ActivePatternProviderDirectory.class);
            var ordered = new ObjectArrayList<>(directory.getActiveProviders());
            ordered.sort(Comparator.comparingLong(PatternContainer::getTerminalSortOrder));
            candidates = ordered;
        }

        return Iterators.filter(candidates.iterator(), (@NotNull PatternContainer target) ->
            target.getGrid() == grid && target.isVisibleInTerminal() && !target.isReadOnly()
                && encoder.accepts(target, details) && !target.containsPattern(key)
                && firstAcceptingSlot(target.getTerminalPatternInventory(), encoded) >= 0);
    }

    static boolean insert(PatternContainer target, ItemStack encoded) {
        var key = Objects.requireNonNull(AEItemKey.of(encoded));
        if (target.isReadOnly() || !target.isVisibleInTerminal()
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
