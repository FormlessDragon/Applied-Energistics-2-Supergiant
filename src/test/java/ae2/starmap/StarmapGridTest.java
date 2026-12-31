package ae2.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.inventories.InternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.storage.IStorageService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.AEKeyFilter;
import ae2.core.AEConfig;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.me.service.CraftingService;
import ae2.me.service.helpers.NetworkCraftingProviders;
import ae2.util.inv.AppEngInternalInventory;
import ae2.util.inv.CombinedInternalInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapGridTest {
    private static Field sideDelegate;
    private static Object previousSide;

    @BeforeAll
    static void bootstrap() throws ReflectiveOperationException {
        sideDelegate = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        sideDelegate.setAccessible(true);
        previousSide = sideDelegate.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            sideDelegate.set(FMLCommonHandler.instance(), proxy(IFMLSidedHandler.class,
                (_, method, _) -> {
                    if (method.getName().equals("getSide")) return Side.SERVER;
                    throw new AssertionError(method);
                }));
        }
        Bootstrap.register();
        AEConfig.init();
    }

    @AfterAll
    static void restoreForgeSide() throws IllegalAccessException {
        sideDelegate.set(FMLCommonHandler.instance(), previousSide);
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static TestPattern pattern(Item encodedItem) {
        return new TestPattern(AEItemKey.of(new ItemStack(encodedItem)),
            ObjectArrayList.of(new GenericStack(AEItemKey.of(Items.APPLE), 4), new GenericStack(AEItemKey.of(Items.COAL), 2)));
    }

    @Test
    void rowsAndPagesReuseTheIndexUntilAProviderChanges() {
        var first = pattern(Items.STICK);
        var second = pattern(Items.STRING);
        var provider = new Provider();
        provider.patterns.add(first);
        provider.patterns.add(second);
        var providers = new NetworkCraftingProviders();
        providers.addProvider(provider);
        var crafting = proxy(ICraftingService.class, (_, method, args) -> switch (method.getName()) {
            case "getCraftablesVersion" -> providers.getCraftablesRevision();
            case "getCraftables" -> providers.getCraftables((AEKeyFilter) args[0]);
            case "getCraftingFor" -> providers.getCraftingFor((AEKey) args[0]);
            default -> throw new AssertionError(method);
        });
        var grid = proxy(IGrid.class, (_, method, _) -> {
            if (method.getName().equals("getCraftingService")) return crafting;
            throw new AssertionError(method);
        });
        var index = new StarmapGrid(grid);
        var rows = index.rows();
        var pages = index.pages();
        assertEquals(2, rows.size());
        assertEquals(2, StarmapGrid.countRows(pages));
        assertSame(pages, index.searchPages(List.of()));
        var draft = StarmapGrid.row(pattern(Items.PAPER), true);
        var search = index.searchPages(List.of(draft));
        assertSame(pages.getFirst(), search.getFirst());
        assertSame(draft, search.getLast().getCompoundTagAt(0));
        assertEquals(3, StarmapGrid.countRows(search));
        assertEquals(2, StarmapGrid.countRows(pages));
        for (int open = 0; open < 5; open++) {
            assertSame(rows, index.rows());
            assertSame(pages, index.pages());
            assertSame(first, index.find(first.definition()));
            assertSame(second, index.find(second.definition()));
        }
        assertEquals(1, provider.enumerations);

        long baseline = index.revision();
        int[] manifest = index.manifest();
        assertTrue(requireNonNull(index.changesSince(baseline)).isEmpty());
        assertEquals(0, index.changedBlocks(manifest).length);
        provider.patterns.remove(first);
        providers.refreshProvider(provider);
        assertEquals(1, StarmapGrid.countRows(index.pages()));
        assertNotSame(pages, index.pages());
        assertEquals(1, requireNonNull(index.changesSince(baseline)).size());
        var changes = new ObjectArrayList<NBTTagCompound>();
        index.collectBlocks(index.changedBlocks(manifest), changes);
        assertEquals(index.rows(), changes);
        assertNull(index.find(first.definition()));
        assertSame(second, index.find(second.definition()));
        assertEquals(2, provider.enumerations);
    }

    @Test
    void sourceCountsSkipNamesAndTrackPhysicalCopiesAndReadOnlyFallback() {
        var services = new CraftingService[1];
        var grid = proxy(IGrid.class, (_, method, _) ->
            method.getName().equals("getCraftingService") ? services[0] : null);
        services[0] = new CraftingService(grid, proxy(IStorageService.class, (_, _, _) -> null), null);
        var pattern = pattern(Items.PAPER);
        var inventory = new AppEngInternalInventory(3);
        inventory.setItemDirect(1, pattern.definition().toStack(3));
        class SourceProvider extends Provider implements PatternContainer {
            int names;
            boolean readOnly;

            @Override public IGrid getGrid() { return grid; }
            @Override public InternalInventory getTerminalPatternInventory() { return inventory; }
            @Override public boolean containsPattern(AEItemKey key) { return pattern.definition().equals(key); }
            @Override public boolean isReadOnly() { return readOnly; }

            @Override
            public PatternContainerGroup getTerminalGroup() {
                names++;
                return new PatternContainerGroup(null, new TextComponentTranslation("ae2.test.source"), List.of());
            }
        }
        var provider = new SourceProvider();
        provider.getAvailablePatterns().add(pattern);
        services[0].addGlobalCraftingProvider(provider);
        var index = new StarmapGrid(grid);
        var row = index.rows().getFirst();
        assertTrue(row.getTagList("providers", 8).getStringTagAt(0).contains("\"translate\""));
        int names = provider.names;
        assertEquals(new StarmapGrid.SourceCounts(3, 0), index.sourceCounts(pattern.definition()));
        provider.readOnly = true;
        assertEquals(new StarmapGrid.SourceCounts(0, 3), index.sourceCounts(pattern.definition()));
        assertEquals(names, provider.names);
        var snapshot = index.sourceSnapshot(pattern.definition());
        assertEquals(index.sourceCounts(pattern.definition()), snapshot.counts());
        assertEquals(1, snapshot.sources().getFirst().slots().getInt(0));
        assertTrue(snapshot.sources().getFirst().displayName() instanceof TextComponentTranslation);
        provider.readOnly = false;
        inventory.setItemDirect(1, ItemStack.EMPTY);
        assertEquals(new StarmapGrid.SourceCounts(0, 1), index.sourceCounts(pattern.definition()));
    }

    @Test
    void batchReadsEveryProviderOnceEvenWhenItReturnsNewViews() {
        var services = new CraftingService[1];
        var grid = proxy(IGrid.class, (_, method, _) ->
            method.getName().equals("getCraftingService") ? services[0] : null);
        services[0] = new CraftingService(grid, proxy(IStorageService.class, (_, _, _) -> null), null);
        var inventory = new AppEngInternalInventory(128);
        class Host extends Provider implements PatternContainer {
            int requests, reads;
            boolean versioned;

            class View extends CombinedInternalInventory {
                View() {
                    super(inventory);
                }

                @Override public ItemStack getStackInSlot(int slot) {
                    reads++;
                    return super.getStackInSlot(slot);
                }
            }

            class VersionedView extends View implements VersionedInternalInventory {
                @Override public long getContentsVersion() { return 1; }
            }

            @Override public InternalInventory getTerminalPatternInventory() {
                requests++;
                return versioned ? new VersionedView() : new View();
            }

            @Override public IGrid getGrid() { return grid; }
            @Override public boolean containsPattern(AEItemKey key) { return true; }
            @Override public PatternContainerGroup getTerminalGroup() { return PatternContainerGroup.nothing(); }
        }
        var host = new Host();
        var patterns = host.getAvailablePatterns();
        for (int i = 0; i < 64; i++) {
            var stack = new ItemStack(Items.PAPER);
            stack.setTagInfo("slot", new net.minecraft.nbt.NBTTagInt(i));
            inventory.setItemDirect(i, stack);
            patterns.add(new TestPattern(AEItemKey.of(stack), pattern(Items.PAPER).outputs()));
        }
        services[0].addGlobalCraftingProvider(host);
        var index = new StarmapGrid(grid);
        index.addNode(proxy(IGridNode.class, (_, method, _) -> method.getName().equals("getOwner") ? host : null), null);
        index.rows();
        for (int pass = 0; pass < 3; pass++) {
            host.versioned = pass != 0;
            host.requests = host.reads = 0;
            inventory.setItemDirect(127, patterns.get(pass).getDefinition().toStack(2));
            var batch = index.beginSourceBatch();
            for (int i = 0; i < patterns.size(); i++) {
                var source = batch.sources(patterns.get(i).getDefinition()).getFirst();
                assertEquals(i == pass ? 3 : 1, source.count());
                assertEquals(i, source.slots().getInt(0));
                if (i == pass) assertEquals(127, source.slots().getInt(1));
            }
            assertEquals(1, host.requests);
            assertEquals(128, host.reads);
        }
    }

    @Test
    void rowSearchIncludesByproductsAndSubstitutionsWithoutAddingDependencies() {
        var pattern = pattern(Items.STICK);
        var row = StarmapGrid.row(pattern, true);
        assertTrue(row.getBoolean("draft"));
        assertEquals(pattern.getDefinition().toTag(), row.getCompoundTag("definition"));
        assertEquals(GenericStack.writeTag(pattern.getPrimaryOutput()), row.getCompoundTag("output"));

        var dependencies = row.getTagList("inputs", 10);
        assertEquals(1, dependencies.tagCount());
        assertEquals(AEItemKey.of(Items.IRON_INGOT).toTagGeneric(), dependencies.getCompoundTagAt(0));
        var ingredients = row.getTagList("searchInputs", 10);
        assertEquals(2, ingredients.tagCount());
        assertEquals(AEItemKey.of(Items.GOLD_INGOT).toTagGeneric(), ingredients.getCompoundTagAt(1));
        var products = row.getTagList("outputs", 10);
        assertEquals(2, products.tagCount());
        assertEquals(AEItemKey.of(Items.APPLE).toTagGeneric(), products.getCompoundTagAt(0));
        assertEquals(AEItemKey.of(Items.COAL).toTagGeneric(), products.getCompoundTagAt(1));
    }

    @Test
    void summaryPagesShareIngredientsAndIdentifyTheExactEditableDefinition() {
        var rows = new NBTTagList();
        var first = StarmapGrid.row(pattern(Items.PAPER), false);
        var second = StarmapGrid.row(pattern(Items.BOOK), true);
        rows.appendTag(first);
        rows.appendTag(second);
        var packet = new NBTTagCompound();
        StarmapWire.writePage(packet, rows);
        assertEquals(4, packet.getTagList("palette", 10).tagCount());
        var decoded = StarmapWire.readPage(packet);
        for (int i = 0; i < 2; i++) {
            var source = rows.getCompoundTagAt(i);
            var summary = decoded.getCompoundTagAt(i);
            var reference = summary.getCompoundTag("definition");
            assertEquals(2, reference.getSize());
            assertEquals(StarmapWire.reference(source.getCompoundTag("definition")), reference.getUniqueId("ref"));
            for (var key : List.of("inputs", "searchInputs", "outputs", "output", "draft")) {
                assertEquals(source.getTag(key), summary.getTag(key));
            }
        }
        var a = new NBTTagCompound();
        a.setInteger("Aa", 2);
        a.setInteger("BB", 3);
        var b = new NBTTagCompound();
        b.setInteger("BB", 3);
        b.setInteger("Aa", 2);
        assertEquals(StarmapWire.reference(a), StarmapWire.reference(b));
        b.setInteger("Aa", 3);
        assertNotEquals(StarmapWire.reference(a), StarmapWire.reference(b));
    }

    @Test
    void batchRejectsMissingDuplicateAndForeignPages() {
        var begin = new NBTTagCompound();
        begin.setInteger("batch", 4);
        begin.setInteger("pages", 2);
        begin.setInteger("count", 2);
        var rows = new NBTTagList();
        rows.appendTag(StarmapGrid.row(pattern(Items.PAPER), false));
        var page = new NBTTagCompound();
        StarmapWire.writePage(page, rows);
        page.setInteger("batch", 4);
        var end = new NBTTagCompound();
        end.setString("event", "end");
        end.setInteger("batch", 4);
        var batch = new StarmapWire.Batch(begin);
        assertFalse(batch.complete(end));
        batch.accept(page.copy());
        assertFalse(batch.complete(end));
        var foreign = page.copy();
        foreign.setInteger("batch", 5);
        foreign.setInteger("page", 1);
        batch.accept(foreign);
        assertFalse(batch.matches(foreign));
        assertFalse(batch.complete(end));
        batch.accept(page.copy());
        page.setInteger("page", 1);
        batch.accept(page.copy());
        assertFalse(batch.complete(end));
        var missing = new StarmapWire.Batch(begin);
        missing.accept(page.copy());
        assertFalse(missing.complete(end));
        begin.setInteger("pages", 1);
        begin.setInteger("count", 2);
        var wrongCount = new StarmapWire.Batch(begin);
        page.setInteger("page", 0);
        wrongCount.accept(page);
        assertFalse(wrongCount.complete(end));
        begin.setInteger("pages", 0);
        begin.setInteger("count", 0);
        var empty = new StarmapWire.Batch(begin);
        assertFalse(empty.complete(begin));
        assertTrue(empty.complete(end));
    }

    @Test
    void pagingKeepsLargeDefinitionsWholeAndPreservesRowOrder() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int size : new int[]{30000, 60000, 10000}) {
            var row = new NBTTagCompound();
            row.setByteArray("data", new byte[size]);
            rows.add(row);
        }
        var pages = StarmapGrid.batch(rows);
        assertEquals(3, pages.size());
        for (int i = 0; i < pages.size(); i++) {
            assertEquals(1, pages.get(i).tagCount());
            assertEquals(rows.get(i), pages.get(i).getCompoundTagAt(0));
        }
    }

    private record TestPattern(AEItemKey definition, List<GenericStack> outputs) implements IPatternDetails {
        @Override
        public AEItemKey getDefinition() {
            return definition;
        }

        @Override
        public IInput[] getInputs() {
            var alternatives = new GenericStack[]{new GenericStack(AEItemKey.of(Items.IRON_INGOT), 1),
                new GenericStack(AEItemKey.of(Items.GOLD_INGOT), 1)};
            return new IInput[]{new IInput() {
                @Override
                public GenericStack[] possibleInputs() {
                    return alternatives;
                }

                @Override
                public long getMultiplier() {
                    return 1;
                }

                @Override
                public boolean isValid(AEKey input, World level) {
                    return input.equals(alternatives[0].what()) || input.equals(alternatives[1].what());
                }

                @Override
                public AEKey getRemainingKey(AEKey template) {
                    return null;
                }
            }};
        }

        @Override
        public List<GenericStack> getOutputs() {
            return outputs;
        }
    }

    private static class Provider implements ICraftingProvider {
        private final ObjectArrayList<IPatternDetails> patterns = new ObjectArrayList<>();
        private int enumerations;

        @Override
        public List<IPatternDetails> getAvailablePatterns() {
            enumerations++;
            return patterns;
        }

        @Override
        public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputs, int multiplier) {
            return false;
        }

        @Override
        public boolean isBusy() {
            return false;
        }
    }
}
