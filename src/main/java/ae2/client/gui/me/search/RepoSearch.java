package ae2.client.gui.me.search;

import ae2.container.me.common.GridInventoryEntry;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;

public class RepoSearch {

    private final Long2ByteOpenHashMap cache = new Long2ByteOpenHashMap();
    private final AEKeySearch search = new AEKeySearch();

    public String getSearchString() {
        return search.getSearchString();
    }

    public void setSearchString(String searchString) {
        if (searchString == null) {
            searchString = "";
        }
        if (!searchString.equals(this.search.getSearchString())) {
            this.search.setSearchString(searchString);
            clearCache();
        }
    }

    public void clearCache() {
        this.cache.clear();
    }

    public void invalidate(long serial) {
        this.cache.remove(serial);
    }

    public boolean matches(GridInventoryEntry entry) {
        var key = entry.what();
        if (key == null) return false;
        if (search.getSearchString().isEmpty()) return true;
        // All absent player pins share -1, so they cannot use the per-serial cache.
        long serial = entry.serial();
        if (serial == -1) return search.matches(key);
        byte result = cache.get(serial);
        if (result != 0) return result > 0;
        boolean matches = search.matches(key);
        cache.put(serial, (byte) (matches ? 1 : -1));
        return matches;
    }
}
