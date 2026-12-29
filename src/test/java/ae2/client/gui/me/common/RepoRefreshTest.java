package ae2.client.gui.me.common;

import ae2.api.config.PinDisplayMode;
import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.api.config.ViewItems;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKeyType;
import ae2.client.gui.me.search.RepoSearch;
import ae2.client.gui.widgets.ISortSource;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.GridInventoryEntry;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.longs.LongLongPair;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RepoRefreshTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void missingPinsWithSharedSerialAreSearchedIndividually() {
        var search = new RepoSearch();
        search.setSearchString("&minecraft:apple");
        assertTrue(search.matches(new GridInventoryEntry(-1, AEItemKey.of(Items.APPLE), 0, 0, false)));
        assertFalse(search.matches(new GridInventoryEntry(-1, AEItemKey.of(Items.STICK), 0, 0, false)));
    }

    @Test
    void sortingAndSearchShareNamesAcrossQueriesAndAmountUpdates(@TempDir Path folder) throws Exception {
        try (var ignored = PlayerPinRecoveryTest.useTemporaryPinStorage(folder)) {
            var source = new SortSource();
            source.order = SortOrder.NAME;
            var repo = new Repo(() -> 0, source);
            var item = new Item() {
                int calls;
                String name = "Iron Plate";

                @Override
                public String getItemStackDisplayName(ItemStack stack) {
                    calls++;
                    return name;
                }
            };
            var plate = AEItemKey.of(item);
            var apple = AEItemKey.of(Items.APPLE);
            var data = List.of(new GridInventoryEntry(1, plate, 4, 0, false),
                new GridInventoryEntry(2, apple, 8, 0, false));
            repo.handleUpdate(true, data);
            assertEquals(1, item.calls);
            for (String query : List.of("I", "IR", "iron PLATE", "plate|nonexistent")) {
                repo.setSearchString(query);
                repo.updateView();
                assertEquals(1, repo.size());
                assertEquals(plate, repo.get(0).what());
            }
            repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 11, 0, true)));
            assertEquals(11, repo.get(0).storedAmount());
            assertTrue(repo.get(0).craftable());
            repo.setSearchString("");
            repo.updateView();
            assertEquals(apple, repo.get(0).what());
            assertEquals(1, item.calls);

            item.name = "Aluminium";
            repo.setSearchString("plate");
            repo.handleUpdate(true, data);
            assertEquals(0, repo.size());
            assertEquals(2, item.calls);
        }
    }

    @Test
    void cachedOrderTracksSerialReplacementDirectionAndAmount(@TempDir Path folder) throws Exception {
        try (var ignored = PlayerPinRecoveryTest.useTemporaryPinStorage(folder)) {
            var source = new SortSource();
            source.order = SortOrder.NAME;
            var repo = new Repo(() -> 0, source);
            var apple = AEItemKey.of(Items.APPLE);
            var book = AEItemKey.of(Items.BOOK);
            var stick = AEItemKey.of(Items.STICK);
            repo.handleUpdate(true, List.of(new GridInventoryEntry(3, apple, 4, 0, false),
                new GridInventoryEntry(2, book, 7, 0, false), new GridInventoryEntry(1, apple, 9, 0, false)));
            repo.setSearchString("apple");
            repo.updateView();
            assertEquals(1, repo.get(0).serial());
            assertEquals(3, repo.get(1).serial());
            repo.handleUpdate(false, List.of(new GridInventoryEntry(1, stick, 3, 0, false)));
            assertEquals(1, repo.size());
            assertEquals(3, repo.get(0).serial());
            repo.setSearchString("");
            repo.updateView();
            assertEquals(stick, repo.get(2).what());
            source.direction = SortDir.DESCENDING;
            repo.updateView();
            assertEquals(stick, repo.get(0).what());
            source.order = SortOrder.MOD;
            source.direction = SortDir.ASCENDING;
            repo.updateView();
            assertEquals(apple, repo.get(0).what());
            source.order = SortOrder.AMOUNT;
            repo.updateView();
            assertEquals(stick, repo.get(0).what());
            repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 17, 0, false)));
            assertEquals(stick, repo.get(2).what());
            repo.handleUpdate(false, List.of(new GridInventoryEntry(3, null, 0, 0, false)));
            assertEquals(book, repo.get(0).what());
            repo.handleUpdate(false, List.of(new GridInventoryEntry(3, apple, 1, 0, false)));
            assertEquals(apple, repo.get(0).what());
        }
    }

    @Test
    void flowOnlyRowsDoNotEnterTheCachedInventoryOrder(@TempDir Path folder) throws Exception {
        try (var ignored = PlayerPinRecoveryTest.useTemporaryPinStorage(folder)) {
            var source = new SortSource();
            source.order = SortOrder.NAME;
            var repo = new Repo(() -> 0, source);
            var apple = AEItemKey.of(Items.APPLE);
            var book = AEItemKey.of(Items.BOOK);
            repo.handleUpdate(true, List.of(new GridInventoryEntry(1, book, 1, 0, false)));
            source.mode = ViewItems.FLOWING;
            repo.updateFlowRates(Object2ObjectMaps.singleton(apple, LongLongPair.of(1, 0)));
            repo.setSearchString("apple");
            repo.updateView();
            assertEquals(1, repo.size());
            assertEquals(apple, repo.get(0).what());
            repo.updateFlowRates(Object2ObjectMaps.singleton(book, LongLongPair.of(0, 2)));
            repo.updateView();
            assertEquals(0, repo.size());
            source.mode = ViewItems.ALL;
            repo.setSearchString("");
            repo.updateView();
            assertEquals(1, repo.size());
            assertEquals(book, repo.get(0).what());
        }
    }

    @Test
    void duplicateKeysRemainCraftableUntilTheirLastCraftableSerialDisappears() {
        var repo = Repo.forLookup();
        var apple = AEItemKey.of(Items.APPLE);
        var stick = AEItemKey.of(Items.STICK);
        repo.handleUpdate(true, List.of(new GridInventoryEntry(1, apple, 0, 0, true),
            new GridInventoryEntry(2, apple, 8, 0, true), new GridInventoryEntry(3, apple, 1, 0, false)));
        assertTrue(repo.isCraftable(apple));
        repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 0, 0, false)));
        assertTrue(repo.isCraftable(apple));
        repo.handleUpdate(false, List.of(new GridInventoryEntry(2, null, 8, 0, false)));
        assertFalse(repo.isCraftable(apple));
        repo.handleUpdate(false, List.of(new GridInventoryEntry(3, null, 0, 0, true)));
        assertTrue(repo.isCraftable(apple));
        repo.handleUpdate(false, List.of(new GridInventoryEntry(3, stick, 0, 0, true)));
        assertFalse(repo.isCraftable(apple));
        assertTrue(repo.isCraftable(stick));
        repo.handleUpdate(true, List.of(new GridInventoryEntry(1, apple, 0, 0, true)));
        assertFalse(repo.isCraftable(stick));
        assertTrue(repo.isCraftable(apple));
    }

    @Test
    void refreshReadsTypesOnceAndFrozenSlotsFollowKeysWhenSerialsChange() throws Exception {
        var loaded = PinnedKeys.class.getDeclaredField("playerPinsLoaded");
        loaded.setAccessible(true);
        boolean previous = loaded.getBoolean(null);
        // No Minecraft client or player pin file is needed for this view.
        loaded.setBoolean(null, true);
        try {
            var source = new SortSource();
            var repo = new Repo(() -> 0, source);
            var apple = AEItemKey.of(Items.APPLE);
            var stick = AEItemKey.of(Items.STICK);
            repo.handleUpdate(true, List.of(new GridInventoryEntry(1, apple, 4, 0, true),
                new GridInventoryEntry(2, stick, 9, 0, false)));
            var ingredient = Ingredient.fromStacks(new ItemStack(Items.APPLE), new ItemStack(Items.APPLE, 1, 1));
            assertEquals(1, repo.getByIngredient(ingredient).size());
            assertTrue(repo.hasCraftableIngredient(ingredient));
            assertTrue(repo.hasUniqueKeys());
            assertEquals(1, source.reads);
            assertEquals(2, repo.size());
            repo.setPaused(true);
            repo.handleUpdate(true, List.of(new GridInventoryEntry(2, apple, 15, 0, false),
                new GridInventoryEntry(1, stick, 1, 0, false)));
            assertEquals(2, source.reads);
            assertFalse(repo.hasCraftableIngredient(ingredient));
            assertEquals(2, repo.size());
            assertEquals(apple, repo.get(0).what());
            assertEquals(15, repo.get(0).storedAmount());
            assertEquals(2, repo.get(0).serial());
            assertEquals(stick, repo.get(1).what());
            repo.setPaused(false);
            assertEquals(stick, repo.get(0).what());
            repo.setSearchString("&minecraft:apple");
            repo.updateView();
            assertEquals(1, repo.size());
            repo.handleUpdate(false, List.of(new GridInventoryEntry(2, stick, 5, 0, false),
                new GridInventoryEntry(1, apple, 2, 0, false)));
            assertEquals(1, repo.size());
            assertEquals(apple, repo.get(0).what());
            assertEquals(1, repo.get(0).serial());
            source.types = Set.of();
            repo.updateView();
            assertEquals(0, repo.size());
            repo.handleUpdate(true, List.of(new GridInventoryEntry(1, apple, 4, 0, true),
                new GridInventoryEntry(2, apple, 9, 0, false)));
            assertFalse(repo.hasUniqueKeys());
            assertTrue(repo.isCraftable(apple));
        } finally {
            loaded.setBoolean(null, previous);
        }
    }

    @ParameterizedTest
    @EnumSource(PinDisplayMode.class)
    void frozenPinMovesLiveStackWithoutResortingOtherEntries(PinDisplayMode mode, @TempDir Path folder) throws Exception {
        try (var ignored = PlayerPinRecoveryTest.useTemporaryPinStorage(folder)) {
            var source = new SortSource();
            source.pinDisplayMode = mode;
            var repo = new Repo(() -> 0, source);
            repo.setTerminalRows(6);
            var interaction = new TerminalGridInteraction(HeightTestWorld.allocate(ContainerMEStorage.class),
                repo, () -> true, () -> false, repo::updateView);
            var apple = AEItemKey.of(Items.APPLE);
            var brick = AEItemKey.of(Items.BRICK);
            var book = AEItemKey.of(Items.BOOK);
            repo.handleUpdate(true, List.of(new GridInventoryEntry(1, apple, 1, 0, false),
                new GridInventoryEntry(2, brick, 12, 0, true), new GridInventoryEntry(3, book, 30, 0, false)));
            repo.setPaused(true);
            repo.handleUpdate(false, List.of(new GridInventoryEntry(1, null, 50, 0, false)));
            interaction.acceptAutoPin(brick);
            assertEquals(11, repo.size());
            assertEquals(new GridInventoryEntry(2, brick, 12, 0, true), repo.get(0));
            assertEquals(apple, repo.get(9).what());
            assertEquals(book, repo.get(10).what());

            repo.handleUpdate(false, List.of(new GridInventoryEntry(2, null, 19, 0, true)));
            assertEquals(19, repo.get(0).storedAmount());
            interaction.toggleAutoPin(brick);
            assertTrue(repo.isPaused());
            assertEquals(12, repo.size());
            assertTrue(repo.isEmptyUserPinSlot(0));
            assertEquals(apple, repo.get(9).what());
            assertEquals(book, repo.get(10).what());
            assertEquals(new GridInventoryEntry(2, brick, 19, 0, true), repo.get(11));
        }
    }

    private static final class SortSource implements ISortSource {
        int reads;
        SortOrder order = SortOrder.AMOUNT;
        SortDir direction = SortDir.ASCENDING;
        ViewItems mode = ViewItems.ALL;
        Set<AEKeyType> types = Set.of(AEKeyType.items());
        PinDisplayMode pinDisplayMode = PinDisplayMode.SORT_TOP;

        @Override
        public PinDisplayMode getPinDisplayMode() {
            return pinDisplayMode;
        }

        @Override
        public SortOrder getSortBy() {
            return order;
        }

        @Override
        public SortDir getSortDir() {
            return direction;
        }

        @Override
        public ViewItems getSortDisplay() {
            return mode;
        }

        @Override
        public Set<AEKeyType> getSortKeyTypes() {
            this.reads++;
            return this.types;
        }
    }
}
