package ae2.me.service;

import ae2.api.config.Actionable;
import ae2.api.config.FuzzyMode;
import ae2.api.config.IncludeExclude;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.MEStorageChangeListener;
import ae2.core.AEConfig;
import ae2.core.definitions.AEItems;
import ae2.me.cells.BasicCellInventory;
import ae2.me.storage.MEInventoryHandler;
import ae2.me.storage.NetworkStorage;
import ae2.util.prioritylist.PrecisePriorityList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.lang.reflect.Proxy;
import java.util.concurrent.TimeUnit;

/** Storage snapshots and service rebuilds. All Minecraft initialization and data generation run outside timing. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms1g", "-Xmx1g"})
@Warmup(iterations = 4, time = 1)
@Measurement(iterations = 6, time = 1)
public class InventoryBenchmark {
    private static final int TYPES = 63;
    private static final int CELLS = 100;
    private static final int BANKS = 10;

    private BasicCellInventory emptyCell;
    private BasicCellInventory fullCell;
    private NetworkStorage bank;
    private MEInventoryHandler filtered;
    private StorageService service;
    private StorageService observed;
    private KeyCounter tools;
    private AEItemKey wornTool;

    @Setup
    public void setup() throws ReflectiveOperationException {
        // Standalone JMH forks have no FML server to install the sided delegate.
        var side = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        side.setAccessible(true);
        if (side.get(FMLCommonHandler.instance()) == null) {
            side.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(IFMLSidedHandler.class.getClassLoader(),
                new Class<?>[]{IFMLSidedHandler.class}, (_, method, _) -> {
                    if (method.getName().equals("getSide")) return Side.SERVER;
                    throw new UnsupportedOperationException(method.getName());
                }));
        }
        Bootstrap.register();
        AEConfig.init();
        var cell = AEItems.ITEM_CELL_1K.item();
        emptyCell = BasicCellInventory.createInventory(new ItemStack(cell), () -> {});
        service = new StorageService(null);
        var root = (NetworkStorage) service.getInventory();
        observed = new StorageService(null);
        var observedRoot = (NetworkStorage) observed.getInventory();
        observedRoot.addListener(new MEStorageChangeListener() {
            public boolean isValid(Object token) { return true; }
            public void onStackChange(AEKey key, long delta) {}
            public void onListUpdate() {}
        }, this);
        // A mix of plain items, damageable tools and multiple NBT variants of the same item.
        Item[] items = new Item[2048];
        for (int i = 0; i < items.length; i++) {
            items[i] = i % 8 == 0 ? new Item().setMaxDamage(512) : new Item();
        }
        int serial = 0;
        for (int b = 0; b < BANKS; b++) {
            var subnet = new StorageService(null);
            bank = (NetworkStorage) subnet.getInventory();
            for (int c = 0; c < CELLS; c++) {
                fullCell = BasicCellInventory.createInventory(new ItemStack(cell), () -> {});
                for (int t = 0; t < TYPES; t++, serial++) {
                    var stack = new ItemStack(items[serial % items.length]);
                    int variant = serial / items.length;
                    if (stack.getMaxDamage() > 0) stack.setItemDamage(variant);
                    if (variant > 0) {
                        var tag = new NBTTagCompound();
                        tag.setInteger("variant", variant);
                        stack.setTagCompound(tag);
                    }
                    if (fullCell.insert(AEItemKey.of(stack), 1, Actionable.MODULATE, IActionSource.empty()) != 1) {
                        throw new IllegalStateException("Could not fill cell at " + serial);
                    }
                }
                bank.mount(0, fullCell);
            }
            root.mount(0, bank);
            observedRoot.mount(0, bank);
        }
        filtered = new MEInventoryHandler(bank);
        filtered.setWhitelist(IncludeExclude.BLACKLIST);
        filtered.setExtractFiltering(true, true);
        var filter = new KeyCounter();
        filter.add(AEItemKey.of(Items.APPLE), 1);
        filtered.setPartitionList(new PrecisePriorityList(filter));
        if (service.getCachedInventory().size() != serial || observed.getCachedInventory().size() != serial
            || filtered.getAvailableStacks().size() != CELLS * TYPES) {
            throw new IllegalStateException("Incomplete storage benchmark fixture");
        }
        tools = new KeyCounter();
        for (int damage = 0; damage < 512; damage++) {
            tools.add(AEItemKey.of(new ItemStack(items[0], 1, damage)), 1);
        }
        wornTool = AEItemKey.of(new ItemStack(items[0], 1, 500));
        if (tools.findFuzzy(wornTool, FuzzyMode.PERCENT_25).size() != 127) {
            throw new IllegalStateException("Unexpected tool partition");
        }
    }

    @Benchmark
    public KeyCounter emptyCell() {
        return emptyCell.getAvailableStacks();
    }

    @Benchmark
    public KeyCounter fullCell() {
        return fullCell.getAvailableStacks();
    }

    @Benchmark
    public KeyCounter networkStorage() {
        return bank.getAvailableStacks();
    }

    @Benchmark
    public KeyCounter inventoryHandler() {
        return filtered.getAvailableStacks();
    }

    @Benchmark
    public KeyCounter rebuildService() {
        service.invalidateCache();
        return service.getCachedInventory();
    }

    @Benchmark
    public KeyCounter rebuildObservedService() {
        observed.invalidateCache();
        return observed.getCachedInventory();
    }

    @Benchmark
    public void fuzzyToolRange(Blackhole bh) {
        tools.forEachFuzzy(wornTool, FuzzyMode.PERCENT_25, (key, amount) -> bh.consume(key));
    }
}
