package ae2.crafting.execution;

import ae2.api.config.Actionable;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.IPatternDetailsDecoder;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.networking.crafting.CraftingJobOptions;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingAttemptMetrics;
import ae2.crafting.CraftingLink;
import ae2.crafting.CraftingPlan;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Drives real dispatch without a tile/world tick; the fixture alone supplies machine completion events.
 */
public final class CraftingCpuTestDriver {
    private final CraftingCpuLogic logic;
    private final ObjectArrayList<IPatternDetails> patterns;
    private final World world;
    private final IEnergyService energy = (IEnergyService) Proxy.newProxyInstance(IEnergyService.class.getClassLoader(),
        new Class<?>[]{IEnergyService.class}, (p, method, args) -> {
            if (method.getName().equals("extractAEPower")) return args[0];
            throw new UnsupportedOperationException(method.getName());
        });
    private ExecutingCraftingJob job;

    public CraftingCpuTestDriver(IPatternDetails pattern, long count, World world) {
        this(singlePatternPlan(pattern, count), world);
    }

    public CraftingCpuTestDriver(ICraftingPlan plan, World world) {
        this.world = world;
        this.patterns = new ObjectArrayList<>(plan.patternTimes().keySet());
        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        logic = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        job = new ExecutingCraftingJob(plan, key -> {
        }, link, null, CraftingJobOptions.DEFAULT);
        attach();
    }

    private static CraftingPlan singlePatternPlan(IPatternDetails pattern, long count) {
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(pattern, count);
        var result = pattern.getPrimaryOutput();
        return new CraftingPlan(new GenericStack(result.what(), count * result.amount()), 128, false, false,
            new KeyCounter(), new KeyCounter(), new KeyCounter(), 0, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
    }

    private void attach() {
        try {
            var field = CraftingCpuLogic.class.getDeclaredField("job");
            field.setAccessible(true);
            field.set(logic, job);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    public void saveAndRestore() throws Exception {
        saveAndRestore(saved -> {
        });
    }

    public void saveAndRestore(Consumer<NBTTagCompound> edit) throws Exception {
        var inventory = logic.getInventory().writeToNBT();
        var saved = job.writeToNBT();
        edit.accept(saved);
        // Decode real encoded fixtures afresh; synthetic fixtures retain their exact test-only details.
        var decoder = new IPatternDetailsDecoder() {
            public boolean isEncodedPattern(ItemStack stack) {
                return CollectionLoops.anyMatch(patterns, pattern -> pattern.getDefinition().equals(AEItemKey.of(stack)));
            }

            public IPatternDetails decodePattern(AEItemKey key, World ignored) {
                Object[] entries = patterns.elements();
                for (int i = 0, size = patterns.size(); i < size; i++) {
                    var pattern = PseudoPatternDetails.unwrap((IPatternDetails) entries[i]);
                    if (!pattern.getDefinition().equals(key)) continue;
                    if (pattern instanceof AEProcessingPattern) return new AEProcessingPattern(key);
                    if (pattern instanceof AECraftingPattern) return new AECraftingPattern(key, world);
                    return pattern;
                }
                return null;
            }
        };
        var field = PatternDetailsHelper.class.getDeclaredField("DECODERS");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        var decoders = (List<IPatternDetailsDecoder>) field.get(null);
        PatternDetailsHelper.registerDecoder(decoder);
        try {
            job = new ExecutingCraftingJob(saved, key -> {
            }, logic);
            logic.getInventory().readFromNBT(inventory);
            attach();
        } finally {
            decoders.remove(decoder);
        }
    }

    public void waitForMissing(KeyCounter missing) {
        job.addMissingItems(missing);
    }

    public void stock(AEKey key, long amount) {
        logic.getInventory().insert(key, amount, Actionable.MODULATE);
    }

    public void merge(ICraftingPlan plan) {
        for (var pattern : plan.patternTimes().keySet()) {
            if (CollectionLoops.noneMatch(this.patterns, p -> p.getDefinition().equals(pattern.getDefinition())))
                this.patterns.add(pattern);
        }
        plan.usedItems().forEach(this::stock);
        job.merge(plan, new KeyCounter(), 0);
    }

    public long stored(AEKey key) {
        return logic.getStored(key);
    }

    public long scheduled(AEKey key) {
        return logic.getPendingOutputs(key);
    }

    public KeyCounter visibleItems() {
        var items = new KeyCounter();
        logic.getAllItems(items);
        return items;
    }

    public long remainingWork() {
        return job.timeTracker.getRemainingWorkUnits();
    }

    public long pending(AEKey key) {
        return job.waitingFor.extract(key, Long.MAX_VALUE, Actionable.SIMULATE);
    }

    public long deliver(AEKey key, long amount) {
        return logic.insert(key, amount, Actionable.MODULATE);
    }

    public long remaining() {
        return CollectionLoops.sumLong(job.tasks.values(), p -> p.value);
    }

    public int run(ICraftingProvider provider, int budget) {
        return logic.executeCraftingWithProviderLookup(budget, energy, world,
            pattern -> job.isTemporaryPattern(pattern) ? job.getProvidersForPattern(pattern) : List.of(provider));
    }
}
