package ae2.client.gui.me.crafting;

import ae2.client.gui.me.search.AEKeySearch;
import ae2.container.me.crafting.CraftingStatus;
import ae2.container.me.crafting.CraftingStatusEntry;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.jetbrains.annotations.Nullable;

import java.util.List;

final class CraftingStatusFilter {
    private final AEKeySearch search = new AEKeySearch();
    private final ObjectArrayList<CraftingStatusEntry> visibleEntries = new ObjectArrayList<>();
    private @Nullable CraftingStatus filteredStatus;
    private boolean hideStored;

    List<CraftingStatusEntry> getVisibleEntries(CraftingStatus status, String searchText, boolean hideStored) {
        if (this.filteredStatus == status && this.hideStored == hideStored
            && search.getSearchString().equals(searchText)) {
            return visibleEntries;
        }

        search.setSearchString(searchText);
        visibleEntries.clear();
        visibleEntries.ensureCapacity(status.entries().size());
        for (var entry : status.entries()) {
            if (hideStored && !entry.hasCraftingWork()) {
                continue;
            }
            if (entry.what() != null && search.matches(entry.what())) {
                visibleEntries.add(entry);
            }
        }
        this.filteredStatus = status;
        this.hideStored = hideStored;
        return visibleEntries;
    }
}
