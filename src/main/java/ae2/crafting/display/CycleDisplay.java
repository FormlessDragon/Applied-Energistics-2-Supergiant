package ae2.crafting.display;

import ae2.crafting.NoNetOutputCycle;
import ae2.api.crafting.IPatternDetails;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.execution.CraftingSupplierLocation;
import ae2.crafting.execution.CraftingSupplierLocator;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextFormatting;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/** Resolves locations only for the patterns included in the player message. */
public final class CycleDisplay {
    private static final int MAX_LISTED = 8;

    private CycleDisplay() {}

    private static @Nullable Location locate(IPatternDetails pattern, CraftingMachines machines) {
        try {
            var info = machines.lookup(pattern);
            for (var group : info.groups()) {
                var locations = info.locations().get(group);
                if (locations != null && !locations.isEmpty()) return new Location(group.name(), locations.getFirst());
            }
        } catch (RuntimeException failure) {
            AELog.debug("Could not locate the machines of %s: %s", pattern, failure);
        }
        return null;
    }

    public static List<ITextComponent> describe(NoNetOutputCycle cycle, CraftingMachines machines) {
        var lines = new ArrayList<ITextComponent>();
        var chain = new TextComponentString("");
        for (int i = 0, iLimit = cycle.items().size(); i < iLimit && i <= MAX_LISTED; i++) {
            if (i > 0) {
                var arrow = new TextComponentString(" → ");
                arrow.getStyle().setColor(TextFormatting.GRAY);
                chain.appendSibling(arrow);
            }
            chain.appendSibling(i == MAX_LISTED ? new TextComponentString("…")
                : cycle.items().get(i).getDisplayName());
        }
        lines.add(PlayerMessages.CraftingNoNetOutputCycle.text(chain));
        for (int i = 0, iLimit = cycle.patterns().size(); i < iLimit && i < MAX_LISTED; i++) {
            var output = cycle.patterns().get(i).getPrimaryOutput().what().getDisplayName();
            var where = locate(cycle.patterns().get(i), machines);
            var location = where == null ? null : where.location();
            if (where == null || where.machine() == null || location == null) {
                lines.add(PlayerMessages.CraftingNoNetOutputPatternUnplaced.text(output));
            } else {
                lines.add(PlayerMessages.CraftingNoNetOutputPattern.text(output, where.machine(),
                    location.x(), location.y(), location.z(),
                    CraftingSupplierLocator.getDimensionName(location.dimensionId())));
            }
        }
        if (cycle.patterns().size() > MAX_LISTED) {
            lines.add(new TextComponentString("  …"));
        }
        return lines;
    }

    /**
     * @param machine  the name of a machine holding the pattern, if any holds it
     * @param location where that machine is
     */
    private record Location(@Nullable ITextComponent machine, @Nullable CraftingSupplierLocation location) {
    }
}
