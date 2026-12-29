package ae2.container.me.starmap;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.starmap.StarmapEncoder;
import ae2.container.me.patternencode.PatternProviderUploadService;
import ae2.container.me.patternencode.PatternProviderUploadService.ProcessingPatternUploadPreparation;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternInventory.Transfer;
import ae2.me.service.ActivePatternProviderDirectory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;

/** One server-side lookup. Never carry a prepared slot across a menu action. */
final class StarmapTargets {
    private final IGrid grid;
    private final World world;
    private final Transfer transfer;
    private final StarmapEncoder encoder;

    StarmapTargets(IGrid grid, World world, IPatternDetails details, StarmapEncoder encoder) {
        this.grid = grid;
        this.world = world;
        this.transfer = Transfer.fromDecoded(details, world);
        this.encoder = encoder;
    }

    boolean duplicate() {
        return transfer.details() instanceof IAssemblerPattern && grid.getCraftingService().isKnownPattern(transfer.key());
    }

    Iterable<PatternContainer> candidates(@Nullable PatternContainer selected) {
        if (selected != null) return List.of(selected);
        if (transfer.details() instanceof AEProcessingPattern processing) {
            return PatternProviderUploadService.processingUploadCandidates(grid, world, processing.getRecipeTypeUid());
        }
        var directory = grid.getService(ActivePatternProviderDirectory.class);
        var ordered = new ObjectArrayList<>(directory.getActiveProviders());
        ordered.sort(Comparator.comparingLong(PatternContainer::getTerminalSortOrder));
        return ordered;
    }

    @Nullable ProcessingPatternUploadPreparation prepare(PatternContainer target) {
        if (target.getGrid() != grid || !target.isVisibleInTerminal() || target.containsPattern(transfer.key())) {
            return null;
        }
        return PatternProviderUploadService.findUploadSlot(grid, target, transfer, encoder::accepts);
    }

    @Nullable PatternContainer automaticTarget() {
        if (!duplicate()) {
            for (var target : candidates(null)) {
                if (prepare(target) != null) return target;
            }
        }
        return null;
    }
}
