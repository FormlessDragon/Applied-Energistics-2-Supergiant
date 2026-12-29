package ae2.client.gui.me.search;

import ae2.api.stacks.AEKey;
import ae2.container.me.common.GridInventoryEntry;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import net.minecraft.util.text.translation.I18n;

import java.util.Locale;

public class RepoSearch {

    private final Long2ByteOpenHashMap cache = new Long2ByteOpenHashMap();
    private final Object2ObjectOpenHashMap<AEKey, Name> names = new Object2ObjectOpenHashMap<>();
    private final AEKeySearch search = new AEKeySearch(key -> name(key).lowercase());
    private long languageVersion;

    // AEKey caches the component, but formatting it can still call mod item code on every comparison.
    private static final class Name {
        final String formatted;
        private String lowercase;

        Name(AEKey key) {
            formatted = key.getDisplayName().getFormattedText();
        }

        String lowercase() {
            if (lowercase == null) lowercase = formatted.toLowerCase(Locale.ROOT);
            return lowercase;
        }
    }

    private Name name(AEKey key) {
        return names.computeIfAbsent(key, Name::new);
    }

    public String formattedName(AEKey key) {
        return name(key).formatted;
    }

    @SuppressWarnings("deprecation") // The client I18n facade doesn't expose the language map timestamp.
    public boolean refreshLanguage() {
        long version = I18n.getLastTranslationUpdateTimeInMilliseconds();
        if (version == languageVersion) return false;
        languageVersion = version;
        clearCache();
        return true;
    }

    public String getSearchString() {
        return search.getSearchString();
    }

    public void setSearchString(String searchString) {
        if (searchString == null) {
            searchString = "";
        }
        if (!searchString.equals(this.search.getSearchString())) {
            this.search.setSearchString(searchString);
            cache.clear();
        }
    }

    public void clearCache() {
        this.cache.clear();
        names.clear();
        search.clearTooltips();
    }

    public void invalidate(AEKey key, long serial) {
        names.remove(key);
        invalidate(serial);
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
        if (serial == -1) {
            boolean matches = search.matches(key);
            names.remove(key); // Absent pins never receive a server removal.
            return matches;
        }
        byte result = cache.get(serial);
        if (result != 0) return result > 0;
        boolean matches = search.matches(key);
        cache.put(serial, (byte) (matches ? 1 : -1));
        return matches;
    }
}
