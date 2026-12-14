package ae2.crafting.graph;

import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.stacks.AEKey;
import ae2.crafting.execution.CraftingSupplierLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Immutable display-only projection of one legacy compatibility unit.
 * Supplied collections are owned by the fragment and must not be mutated after construction.
 */
public record LocalDisplayFragment(AEKey output, long amount, long missing, List<Process> processes) {
    public LocalDisplayFragment {
        processes = Collections.unmodifiableList(processes);
    }

    public record Process(long times, @Nullable IPatternDetails pattern,
                          List<PatternContainerGroup> machines,
                          Map<PatternContainerGroup, List<CraftingSupplierLocation>> locations,
                          List<LocalDisplayFragment> inputs) {

        public Process {
            locations = CraftingGraphDisplaySnapshot.filterLocations(machines, locations);
            machines = Collections.unmodifiableList(machines);
            inputs = Collections.unmodifiableList(inputs);
        }
    }
}
