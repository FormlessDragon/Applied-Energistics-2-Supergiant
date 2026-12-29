package ae2.client.gui.me.patternaccess;

import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.container.me.patternencode.ProviderPageLimits;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.util.text.translation.LanguageMap;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderDirectoryPageCacheTest {
    @Test
    void localizedSearchKeepsSourceOffsetsAcrossEvictionAndMetadataMatches() {
        LanguageMap.inject(new ByteArrayInputStream(
            "ae2.test.matrix=§bME §e矩阵通信接口\n".getBytes(StandardCharsets.UTF_8)));
        var cache = new ProviderDirectoryPageCache(1);
        cache.reset(" me 矩阵 ");
        int size = ProviderPageLimits.PAGE_SIZE;
        var rows = new ObjectArrayList<ProviderDirectoryPage.Entry>(size);
        for (int i = 0; i < size; i++) rows.add(entry(i, new TextComponentString("Other"), i == 3));
        var first = new ProviderDirectoryPage(1, 1, 1, 0, size + 1, rows);
        var last = new ProviderDirectoryPage(1, 1, 1, 1, size + 1,
            List.of(entry(size, new TextComponentTranslation("ae2.test.matrix"), false)));
        assertEquals(0, cache.nextSearchPage());
        cache.put(first);
        assertEquals(1, cache.nextSearchPage());
        var view = cache.put(last);
        assertTrue(view.entries().getFirst().providerName().contains("矩阵通信接口"));
        assertNull(cache.getDirectoryPage(1, 1, 1, 0));
        assertEquals(-1, cache.nextSearchPage());
        cache.put(first);
        assertEquals(2, cache.resultCount());
        assertEquals(3, cache.sourceIndex(0));
        assertEquals(size, cache.sourceIndex(1));

        cache.reset("");
        cache.put(first);
        assertEquals(size + 1, cache.resultCount());
        assertEquals(0, cache.sourceIndex(0));
        assertEquals(-1, cache.nextSearchPage());
    }

    private static ProviderDirectoryPage.Entry entry(long id, ITextComponent name, boolean metadata) {
        return new ProviderDirectoryPage.Entry(id, null, name, metadata, 1, 0, List.of(), true, false, 0, 0L, -1);
    }
}
