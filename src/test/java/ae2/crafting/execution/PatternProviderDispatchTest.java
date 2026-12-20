package ae2.crafting.execution;

import ae2.api.AECapabilities;
import ae2.api.config.Actionable;
import ae2.api.config.BlockingMode;
import ae2.api.config.LockCraftingMode;
import ae2.api.config.PatternProviderBlockingType;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.config.PatternProviderOutputSideMode;
import ae2.api.config.Settings;
import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.ICraftingMachine;
import ae2.api.implementations.blockentities.IPatternProviderBatchTarget;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IManagedGridNode;
import ae2.api.networking.crafting.CraftingJobOptions;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.energy.IEnergyService;
import ae2.api.networking.security.IActionSource;
import ae2.api.networking.storage.IStorageService;
import ae2.api.networking.ticking.IGridTickable;
import ae2.api.networking.ticking.ITickManager;
import ae2.api.networking.ticking.TickRateModulation;
import ae2.api.parts.IPartHost;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.api.storage.MEStorage;
import ae2.api.storage.MEStorageMonitor;
import ae2.crafting.CraftingAttemptMetrics;
import ae2.crafting.CraftingLink;
import ae2.crafting.CraftingPlan;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternProviderLogic;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.items.parts.PartItem;
import ae2.me.cluster.implementations.CraftingCPUCluster;
import ae2.parts.p2p.PatternProviderP2PTunnelPart;
import ae2.tile.misc.TileCaner;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldProviderSurface;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.FluidTank;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.IFluidTankProperties;
import net.minecraftforge.items.CapabilityItemHandler;
import net.minecraftforge.items.ItemStackHandler;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.*;

/** Real CPU, processing pattern and provider. Only the network and adjacent inventories are fixtures. */
class PatternProviderDispatchTest {
    private static AutoCloseable bootstrap;
    private static final ObjectArrayList<Field> capabilities = new ObjectArrayList<>();
    private static AEItemKey copper, tin, bronze;
    private static final BlockPos ORIGIN = new BlockPos(0, 64, 0);
    private TestWorld world;
    private Host host;
    private IPatternDetails alloy;
    private CraftingCpuLogic cpu;
    private ExecutingCraftingJob job;
    private double spent;
    private int powerChecks;
    private double available = Double.MAX_VALUE;

    @BeforeAll
    static void start() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        inject(AECapabilities.class, "ME_STORAGE");
        inject(AECapabilities.class, "CRAFTING_MACHINE");
        inject(AECapabilities.class, "PATTERN_PROVIDER_BATCH_TARGET");
        inject(CapabilityItemHandler.class, "ITEM_HANDLER_CAPABILITY");
        inject(CapabilityFluidHandler.class, "FLUID_HANDLER_CAPABILITY");
        copper = AEItemKey.of(Items.IRON_INGOT);
        tin = AEItemKey.of(Items.GOLD_INGOT);
        bronze = AEItemKey.of(Items.BRICK);
    }

    private static void inject(Class<?> owner, String fieldName) throws Exception {
        var field = owner.getField(fieldName);
        if (field.get(null) == null) {
            capabilities.add(field);
            field.set(null, HeightTestWorld.allocate(Capability.class));
        }
    }

    @AfterAll
    static void stop() throws Exception {
        Object[] fields = capabilities.elements();
        for (int i = 0, size = capabilities.size(); i < size; i++) ((Field) fields[i]).set(null, null);
        capabilities.clear();
        bootstrap.close();
    }

    @BeforeEach
    void setup() throws Exception {
        world = HeightTestWorld.allocate(TestWorld.class);
        var provider = World.class.getDeclaredField("provider");
        provider.setAccessible(true);
        provider.set(world, new WorldProviderSurface());
        world.tiles = new Object2ObjectOpenHashMap<>();
        host = new Host();
        world.place(ORIGIN, host);
        alloy = pattern(new GenericStack(copper, 3), new GenericStack(tin, 1));
        host.logic.getAvailablePatterns().add(alloy);
    }

    private static IPatternDetails pattern(GenericStack... inputs) {
        var stack = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(stack, List.of(inputs), List.of(new GenericStack(bronze, 4)));
        return new AEProcessingPattern(AEItemKey.of(stack));
    }

    private static KeyCounter[] inputs(IPatternDetails pattern, int count) {
        var slots = pattern.getInputs();
        var inputs = new KeyCounter[slots.length];
        for (int i = 0; i < slots.length; i++) {
            var first = slots[i].possibleInputs()[0];
            inputs[i] = new KeyCounter();
            inputs[i].add(first.what(), first.amount() * slots[i].getMultiplier() * count);
        }
        return inputs;
    }

    private void startJob(int count) throws Exception {
        var cluster = new CraftingCPUCluster(BlockPos.ORIGIN, BlockPos.ORIGIN);
        cpu = cluster.craftingLogic;
        var link = new CraftingLink(CraftingCpuHelper.generateLinkData(UUID.randomUUID(), true, false), cluster);
        var times = new Object2LongOpenHashMap<IPatternDetails>();
        times.put(alloy, count);
        var plan = new CraftingPlan(new GenericStack(bronze, 4L * count), 128, false, false,
            new KeyCounter(), new KeyCounter(), new KeyCounter(), 0, times, null, List.of(), null,
            new CraftingAttemptMetrics(), null);
        job = new ExecutingCraftingJob(plan, _ -> {}, link, null, CraftingJobOptions.DEFAULT);
        var field = CraftingCpuLogic.class.getDeclaredField("job");
        field.setAccessible(true);
        field.set(cpu, job);
        cpu.getInventory().insert(copper, 3L * count, Actionable.MODULATE);
        cpu.getInventory().insert(tin, count, Actionable.MODULATE);
    }

    private int run(int budget) {
        return run(budget, List.of(host.logic));
    }

    private int run(int budget, List<ICraftingProvider> providers) {
        var energy = proxy(IEnergyService.class, (_, method, args) -> {
            assertEquals("extractAEPower", method.getName());
            double amount = Math.min((double) args[0], available);
            if (args[1] == Actionable.MODULATE) spent += amount;
            else powerChecks++;
            return amount;
        });
        return cpu.executeCraftingWithProviderLookup(budget, energy, world, _ -> providers);
    }

    @ParameterizedTest
    @ValueSource(ints = {21, 22, 50})
    void partialAlloyBatchRetainsEveryIngredientAndSchedulesOnlyOneRetry(int count) throws Exception {
        var target = new Storage();
        target.capacity = 64;
        world.place(ORIGIN.east(), target);
        startJob(count + 1);
        assertEquals(count, run(count));
        assertEquals(3, cpu.getStored(copper));
        assertEquals(1, cpu.getStored(tin));
        assertEquals(4L * count, job.waitingFor.extract(bronze, Long.MAX_VALUE, Actionable.SIMULATE));
        assertEquals(4D * count, spent);
        long pending = Math.max(0, 3L * count - 64);
        assertEquals(pending, host.pending(copper));
        assertEquals(count, target.stored.get(tin));
        assertEquals(pending > 0, host.logic.isBusy());
        assertEquals(pending > 0 ? 1 : 0, host.alerts);
        assertEquals(2, target.writes, "no synchronous retry on a full machine");
        if (pending > 0) {
            assertEquals(0, run(1));
            assertEquals(TickRateModulation.SLOWER, host.tick());
        }
        for (int i = 0; i < count; i++) {
            assertTrue(target.stored.get(copper) >= 3 && target.stored.get(tin) >= 1);
            target.stored.remove(copper, 3);
            target.stored.remove(tin, 1);
            assertEquals(4, cpu.insert(bronze, 4, Actionable.MODULATE));
            if (host.logic.isBusy()) {
                pending = Math.max(0, pending - 3);
                assertEquals(pending == 0 ? TickRateModulation.SLEEP : TickRateModulation.URGENT, host.tick());
                assertEquals(pending, host.pending(copper));
            }
        }
        assertFalse(host.logic.isBusy());
        assertEquals(0, target.stored.get(copper));
        assertEquals(0, target.stored.get(tin));
        assertEquals(4L * count, cpu.getStored(bronze));
        assertEquals(0, job.waitingFor.list.get(bronze));
        assertEquals(4D * count, spent);
        assertEquals(1, run(1));
        assertEquals(4, cpu.insert(bronze, 4, Actionable.MODULATE));
        assertTrue(job.link.isDone());
        assertEquals(0, cpu.insert(bronze, 4, Actionable.MODULATE));
    }

    @Test
    void inserterCallbacksCannotStartASecondBatchBeforeTheFirstReceipt() {
        var batch = inputs(alloy, 3);
        var target = new Storage() {
            public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
                if (mode == Actionable.MODULATE) {
                    assertTrue(host.logic.isBusy());
                    assertFalse(host.logic.pushPattern(alloy, batch, 3));
                }
                return super.insert(key, amount, mode, source);
            }
        };
        world.place(ORIGIN.east(), target);
        target.capacity = 4;
        assertTrue(host.logic.pushPattern(alloy, batch, 3));
        assertEquals(5, host.pending(copper));
        target.capacity = 9;
        host.tick();
        assertEquals(9, target.stored.get(copper));
        assertEquals(3, target.stored.get(tin));
        assertEquals(3, target.writes);
        assertFalse(host.logic.isBusy());
    }

    @Test
    void rejectingAllActualInsertsReturnsTheWholeBatchToTheCpu() throws Exception {
        var target = new Storage();
        target.capacity = 0;
        world.place(ORIGIN.east(), target);
        startJob(50);
        assertEquals(0, run(50));
        assertEquals(150, cpu.getStored(copper));
        assertEquals(50, cpu.getStored(tin));
        assertEquals(0, job.waitingFor.extract(bronze, Long.MAX_VALUE, Actionable.SIMULATE));
        assertEquals(0, spent);
        assertFalse(host.logic.isBusy());
        assertEquals(0, host.alerts);
        target.capacity = 150;
        assertEquals(50, run(50));
    }

    @Test
    void splitBatchSurvivesPowerLossAndReloadWithoutDuplicatingOrChangingSides() {
        var target = new Storage();
        target.capacity = 10;
        world.place(ORIGIN.east(), target);
        host.getConfigManager().putSetting(Settings.PATTERN_PROVIDER_OUTPUT_SIDE_MODE,
            PatternProviderOutputSideMode.SPLIT_BY_INGREDIENTS_TYPE);
        assertEquals(50, host.logic.getMaxPatternPushMultiplier(alloy, 50));
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 50), 50));
        assertEquals(140, host.pending(copper));
        assertEquals(40, host.pending(tin));
        assertEquals(1, host.alerts);
        host.active = false;
        target.capacity = 150;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(2, target.writes);
        var saved = host.save();
        host = new Host();
        world.place(ORIGIN, host);
        host.logic.readFromNBT(saved);
        assertTrue(host.logic.isBusy());
        host.logic.onMainNodeStateChanged();
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertFalse(host.logic.isBusy());
        assertEquals(150, target.stored.get(copper));
        assertEquals(50, target.stored.get(tin));
    }

    @Test
    void noBatchCapabilityStillLetsAnOrdinaryMachineCraftOne() throws Exception {
        var machine = new Machine();
        world.place(ORIGIN.east(), machine);
        startJob(50);
        assertEquals(1, run(50));
        assertEquals(1, machine.received);
        assertEquals(147, cpu.getStored(copper));
        assertFalse(new TileCaner().hasCapability(AECapabilities.PATTERN_PROVIDER_BATCH_TARGET, EnumFacing.WEST));
    }

    @Test
    void singleOnlyMachineCannotThrottleAnIndependentBatchDestination() throws Exception {
        var machine = new Machine();
        host.sides.add(EnumFacing.NORTH);
        world.place(ORIGIN.north(), machine);
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        startJob(51);
        assertEquals(50, run(50));
        assertEquals(0, machine.received);
        assertEquals(150, target.stored.get(copper));
        assertEquals(50, target.stored.get(tin));
        world.tiles.remove(ORIGIN.east());
        assertEquals(1, run(1));
        assertEquals(1, machine.received);
        assertEquals(204, spent);
    }

    @Test
    void machineProbesAlwaysReceiveOneCopyEvenWhenTheCpuReducesTheBatch() throws Exception {
        var machine = new BatchMachine();
        world.place(ORIGIN.east(), machine);
        startJob(50);
        available = 28;
        assertEquals(7, run(50));
        assertEquals(7, machine.received);
    }

    @Test
    void aCancelledProbeCannotRetainAFormerNeighbor() throws Exception {
        var previous = new Storage();
        world.place(ORIGIN.east(), previous);
        startJob(50);
        available = 0;
        assertEquals(0, run(50));
        var current = new Storage();
        world.place(ORIGIN.east(), current);
        host.logic.invalidateTargetCaches();
        host.getConfigManager().putSetting(Settings.BLOCKING_MODE, BlockingMode.YES);
        available = 100;
        assertEquals(1, run(50));
        assertEquals(0, previous.writes);
        assertEquals(2, current.writes);
    }

    @Test
    void twoIngredientsCannotClaimTheSameForgeSlotOrTank() {
        var items = new ForgeInventory(new ItemStackHandler(1), null);
        world.place(ORIGIN.east(), items);
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(alloy, 50));
        assertFalse(host.logic.pushPattern(alloy, inputs(alloy, 1), 1));
        assertTrue(items.items.getStackInSlot(0).isEmpty());

        var fluids = pattern(new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000),
            new GenericStack(AEFluidKey.of(FluidRegistry.LAVA), 1000));
        host.logic.getAvailablePatterns().add(fluids);
        var tank = new FluidTank(2000);
        world.place(ORIGIN.east(), new ForgeInventory(null, tank));
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(fluids, 50));
        assertFalse(host.logic.pushPattern(fluids, inputs(fluids, 1), 1));
        assertEquals(0, tank.getFluidAmount());
        assertFalse(host.logic.isBusy());
    }

    @Test
    void existingFluidUsesItsOwnTankAndLeavesTheEmptyTankForTheOtherKey() {
        var water = new FluidTank(new FluidStack(FluidRegistry.WATER, 1000), 4000);
        var lava = new FluidTank(3000);
        var handler = new IFluidHandler() {
            public IFluidTankProperties[] getTankProperties() {
                return new IFluidTankProperties[]{lava.getTankProperties()[0], water.getTankProperties()[0]};
            }

            public int fill(FluidStack stack, boolean commit) {
                int filled = water.fill(stack, commit);
                return filled > 0 ? filled : lava.fill(stack, commit);
            }

            public FluidStack drain(FluidStack stack, boolean commit) { return null; }
            public FluidStack drain(int amount, boolean commit) { return null; }
        };
        world.place(ORIGIN.east(), new ForgeInventory(null, handler));
        var fluids = pattern(new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000),
            new GenericStack(AEFluidKey.of(FluidRegistry.LAVA), 1000));
        host.logic.getAvailablePatterns().add(fluids);
        assertEquals(3, host.logic.getMaxPatternPushMultiplier(fluids, 50));
        assertTrue(host.logic.pushPattern(fluids, inputs(fluids, 3), 3));
        assertEquals(4000, water.getFluidAmount());
        assertEquals(3000, lava.getFluidAmount());
        assertSame(FluidRegistry.LAVA, lava.getFluid().getFluid());
        assertFalse(host.logic.isBusy());
    }

    @Test
    void twoTagsOfTheSameItemCannotShareOneSlot() {
        var a = copper.toStack();
        var b = copper.toStack();
        a.setStackDisplayName("A");
        b.setStackDisplayName("B");
        var keyA = AEItemKey.of(a);
        var keyB = AEItemKey.of(b);
        var tagged = pattern(new GenericStack(keyA, 1), new GenericStack(keyB, 2));
        host.logic.getAvailablePatterns().add(tagged);
        var slots = new ItemStackHandler(1);
        world.place(ORIGIN.east(), new ForgeInventory(slots, null));
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(tagged, 50));
        assertTrue(slots.getStackInSlot(0).isEmpty());
        var target = new Storage();
        target.capacity = 2;
        world.place(ORIGIN.east(), target);
        assertTrue(host.logic.pushPattern(tagged, inputs(tagged, 10), 10));
        assertEquals(8, host.pending(keyA));
        assertEquals(18, host.pending(keyB));
        host.logic.readFromNBT(host.save());
        target.capacity = 20;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(10, target.stored.get(keyA));
        assertEquals(20, target.stored.get(keyB));
    }

    @Test
    void aSmallerJointBatchLeavesRoomForTheSecondIngredient() {
        var slots = new ItemStackHandler(2);
        world.place(ORIGIN.east(), new ForgeInventory(slots, null));
        assertEquals(21, host.logic.getMaxPatternPushMultiplier(alloy, 50));
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 21), 21));
        assertEquals(63, slots.getStackInSlot(0).getCount());
        assertEquals(21, slots.getStackInSlot(1).getCount());
        assertFalse(host.logic.isBusy());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void flexibleIngredientLeavesTheOnlyUsableSlotForARestrictedOne(boolean prefilled) throws Exception {
        var slots = new ItemStackHandler(2) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                return slot == 0 || copper.matches(stack) ? super.insertItem(slot, stack, simulate) : stack;
            }
        };
        if (prefilled) slots.setStackInSlot(1, copper.toStack(4));
        world.place(ORIGIN.east(), new ForgeInventory(slots, null));
        startJob(50);
        int copies = prefilled ? 20 : 21;
        assertEquals(copies, host.logic.getMaxPatternPushMultiplier(alloy, 50));
        assertTrue(slots.getStackInSlot(0).isEmpty());
        assertEquals(prefilled ? 4 : 0, slots.getStackInSlot(1).getCount());
        assertEquals(copies, run(50));
        assertTrue(tin.matches(slots.getStackInSlot(0)));
        assertEquals(copies, slots.getStackInSlot(0).getCount());
        assertTrue(copper.matches(slots.getStackInSlot(1)));
        assertEquals(3 * copies + (prefilled ? 4 : 0), slots.getStackInSlot(1).getCount());
        assertFalse(host.logic.isBusy());
    }

    @Test
    void splitTypesRetryOnlyTheirOwnSideAndDrainIndependently() {
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var mixed = pattern(new GenericStack(copper, 3), new GenericStack(water, 1000));
        host.logic.getAvailablePatterns().add(mixed);
        host.sides.add(EnumFacing.NORTH);
        var items = new Storage();
        items.accept = copper;
        items.capacity = 5;
        var fluids = new Storage();
        fluids.accept = water;
        fluids.capacity = 500;
        world.place(ORIGIN.north(), items);
        world.place(ORIGIN.east(), fluids);
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(mixed, 4));
        host.getConfigManager().putSetting(Settings.PATTERN_PROVIDER_OUTPUT_SIDE_MODE,
            PatternProviderOutputSideMode.SPLIT_BY_INGREDIENTS_TYPE);
        assertEquals(4, host.logic.getMaxPatternPushMultiplier(mixed, 4));
        assertTrue(host.logic.pushPattern(mixed, inputs(mixed, 4), 4));
        assertEquals(7, host.pending(copper));
        assertEquals(3500, host.pending(water));
        assertTrue(host.logic.isBusy());
        assertEquals(1, host.alerts);
        fluids.capacity = 4000;
        assertEquals(TickRateModulation.URGENT, host.tick());
        assertEquals(0, host.pending(water));
        assertEquals(7, host.pending(copper));
        assertFalse(host.logic.isBusy(), "the fluid side has drained");
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(mixed, 4));
        assertFalse(host.logic.pushPattern(mixed, inputs(mixed, 1), 1));
        assertEquals(2, fluids.writes, "never send an orphan fluid input");
        var fluidOnly = pattern(new GenericStack(water, 1000));
        host.logic.getAvailablePatterns().add(fluidOnly);
        fluids.capacity = 5000;
        assertTrue(host.logic.pushPattern(fluidOnly, inputs(fluidOnly, 1), 1));
        assertEquals(7, host.pending(copper));
        items.capacity = 12;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(5000, fluids.stored.get(water));
        assertEquals(12, items.stored.get(copper));
        assertEquals(0, items.stored.get(water));
        assertEquals(0, fluids.stored.get(copper));
        assertEquals(3, fluids.writes);
    }

    @Test
    void repeatedSparseSlotsKeepTheirOrderAndCoalesceTheRemainder() {
        var sparse = pattern(new GenericStack(copper, 2), new GenericStack(tin, 1), new GenericStack(copper, 1));
        host.logic.getAvailablePatterns().add(sparse);
        var target = new Storage();
        target.capacity = 5;
        world.place(ORIGIN.east(), target);
        assertEquals(10, host.logic.getMaxPatternPushMultiplier(sparse, 10));
        assertTrue(host.logic.pushPattern(sparse, inputs(sparse, 10), 10));
        assertEquals(3, target.writes);
        assertEquals(2, host.save().getTagList(PatternProviderLogic.NBT_PENDING_SEND_LIST, 10).tagCount());
        assertEquals(1, host.alerts);
        assertEquals(25, host.pending(copper));
        assertEquals(5, host.pending(tin));
        target.capacity = 100;
        int before = target.lookups;
        host.tick();
        assertEquals(before + 1, target.lookups);
        assertEquals(30, target.stored.get(copper));
        assertEquals(10, target.stored.get(tin));
    }

    @Test
    void oversizeSingleInputAndCancellationKeepOwnershipUntilDeliveredOrDropped() throws Exception {
        var target = new Storage();
        target.capacity = 2;
        target.honest = true;
        world.place(ORIGIN.east(), target);
        startJob(50);
        assertEquals(1, run(50));
        assertEquals(1, host.pending(copper));
        assertEquals(1, target.stored.get(tin));
        cpu.cancel();
        assertTrue(job.link.isCanceled());
        assertEquals(0, run(50));
        var drops = new ObjectArrayList<ItemStack>();
        host.logic.addDrops(drops);
        assertEquals(1, drops.size());
        assertTrue(copper.matches(drops.getFirst()));
        assertEquals(1, drops.getFirst().getCount());
        target.capacity = 3;
        host.tick();
        assertFalse(host.logic.isBusy());
        assertEquals(3, target.stored.get(copper));
        assertEquals(147, cpu.getStored(copper));
    }

    private IPatternDetails interchangeablePattern(boolean requireCopper) {
        var definition = AEItemKey.of(Items.PAPER);
        var alternative = new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() {
                return new GenericStack[]{new GenericStack(copper, 1), new GenericStack(tin, 1)};
            }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey key, World level) { return key.equals(copper) || key.equals(tin); }
            public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var copperSlot = pattern(new GenericStack(copper, 1)).getInputs()[0];
        return new IPatternDetails() {
            public AEItemKey getDefinition() { return definition; }
            public IInput[] getInputs() {
                return requireCopper ? new IInput[]{alternative, copperSlot} : new IInput[]{alternative};
            }
            public List<GenericStack> getOutputs() { return List.of(new GenericStack(bronze, 4)); }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void alternativeDeclaredAfterAnUnavailableOrRejectedKeyCanStillBeBatched(boolean firstInStock) throws Exception {
        alloy = interchangeablePattern(false);
        host.logic.getAvailablePatterns().add(alloy);
        var target = new Storage();
        target.accept = tin;
        world.place(ORIGIN.east(), target);
        startJob(50);
        if (!firstInStock) cpu.getInventory().extract(copper, 150, Actionable.MODULATE);
        assertEquals(50, run(50));
        assertEquals(50, target.stored.get(tin));
        assertEquals(0, cpu.getStored(tin));
        assertEquals(firstInStock ? 150 : 0, cpu.getStored(copper));
        assertEquals(200, job.waitingFor.list.get(bronze));
        assertEquals(50, spent);
    }

    @Test
    void alternateSlotCannotExhaustTheOnlyKeyForAFixedSlot() throws Exception {
        alloy = interchangeablePattern(true);
        host.logic.getAvailablePatterns().add(alloy);
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        startJob(1);
        cpu.getInventory().extract(copper, 2, Actionable.MODULATE);
        assertEquals(1, run(1));
        assertEquals(1, target.stored.get(tin));
        assertEquals(1, target.stored.get(copper));
        assertEquals(2, spent);
    }

    @Test
    void batchMachineCanRejectTheFirstInStockVariantWithoutConsumingIt() throws Exception {
        alloy = interchangeablePattern(false);
        host.logic.getAvailablePatterns().add(alloy);
        class SelectiveMachine extends Machine implements IPatternProviderBatchTarget {
            int probes;

            @Override
            public int getMaxPatternPushMultiplier(IPatternDetails details, KeyCounter[] inputs, int limit, EnumFacing side) {
                probes++;
                return inputs[0].get(tin) == 1 ? limit : 0;
            }

            @Override
            public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int count, EnumFacing side) {
                assertEquals(count, inputs[0].get(tin));
                received += count;
                return true;
            }
        }
        var machine = new SelectiveMachine();
        world.place(ORIGIN.east(), machine);
        startJob(50);
        assertEquals(50, run(50));
        assertEquals(3, machine.probes);
        assertEquals(50, machine.received);
        assertEquals(150, cpu.getStored(copper));
        assertEquals(0, cpu.getStored(tin));
        assertEquals(50, spent);
    }

    @Test
    void smartBlockingDoesNotConfuseTwoDefinitionsWithTheSameHash() {
        var first = pattern(new GenericStack(copper, 2), new GenericStack(tin, 32));
        var second = pattern(new GenericStack(copper, 3), new GenericStack(tin, 1));
        assertNotEquals(first.getDefinition(), second.getDefinition());
        assertEquals(first.getDefinition().hashCode(), second.getDefinition().hashCode());
        host.logic.getAvailablePatterns().add(first);
        host.logic.getAvailablePatterns().add(second);
        host.getConfigManager().putSetting(Settings.BLOCKING_MODE, BlockingMode.STRONG);
        host.getConfigManager().putSetting(Settings.PATTERN_PROVIDER_BLOCKING_TYPE, PatternProviderBlockingType.SMART);
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        assertTrue(host.logic.pushPattern(first, inputs(first, 1), 1));
        assertTrue(host.logic.canMergePatternPush(first));
        assertFalse(host.logic.canMergePatternPush(second));
        assertFalse(host.logic.pushPattern(second, inputs(second, 1), 1));
        assertEquals(2, target.writes);
    }

    @Test
    void tunnelRetrySurvivesReloadAndNeverFallsThroughToTheNextOutputOrOppositeInventory() {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        var first = new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true);
        var second = new Tunnel(world, ORIGIN.east(20), EnumFacing.EAST, true);
        input.outputs.add(first);
        input.outputs.add(second);
        var destination = new Storage();
        destination.capacity = 64;
        var other = new Storage();
        var unrelated = new Storage();
        world.place(ORIGIN.east(11), destination);
        world.place(ORIGIN.east(21), other);
        world.place(ORIGIN.west(), unrelated);
        assertEquals(50, host.logic.getMaxPatternPushMultiplier(alloy, 50));
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 50), 50));
        assertEquals(86, host.pending(copper));
        assertFalse(host.logic.isBusy());
        assertEquals(1, input.getMaxPatternPushMultiplier(alloy, inputs(alloy, 1), 1, EnumFacing.WEST));
        assertSame(second, input.getOutputsInAttemptOrder().getFirst());
        assertEquals(0, unrelated.writes);
        var saved = host.save();
        host = new Host();
        world.place(ORIGIN, host);
        host.logic.readFromNBT(saved);
        destination.capacity = 150;
        input.outputs.remove(first);
        assertEquals(TickRateModulation.SLOWER, host.tick());
        input.outputs.add(0, first);
        input.frequency++;
        assertEquals(TickRateModulation.SLOWER, host.tick());
        input.frequency--;
        world.unloaded = ORIGIN.east(11);
        assertEquals(TickRateModulation.SLOWER, host.tick());
        world.unloaded = null;
        assertEquals(86, host.pending(copper));
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(150, destination.stored.get(copper));
        assertEquals(50, destination.stored.get(tin));
        assertEquals(0, unrelated.writes);
        assertEquals(0, other.writes);
        assertSame(second, input.getOutputsInAttemptOrder().getFirst());
        assertFalse(host.logic.isBusy());
    }

    @Test
    void retryRecognizesARecreatedOutputButNotAMovedOrReorientedOne() {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        var pos = ORIGIN.east(10);
        var output = new Tunnel(world, pos, EnumFacing.EAST, true);
        input.outputs.add(output);
        var original = new Storage();
        original.capacity = 10;
        world.place(pos.east(), original);
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 10), 10));
        assertTrue(host.logic.isBusy());
        original.capacity = 30;

        var unrelated = new Storage();
        var tile = output.getTileEntity();
        tile.setPos(pos.east(10));
        world.place(tile.getPos().east(), unrelated);
        assertFalse(host.logic.isBusy());
        assertEquals(TickRateModulation.SLOWER, host.tick());
        tile.setPos(pos);
        assertTrue(host.logic.isBusy());
        output.setPartHostInfo(EnumFacing.NORTH, output.getHost(), tile);
        world.place(pos.north(), unrelated);
        assertFalse(host.logic.isBusy());
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(0, unrelated.writes);

        output.setPartHostInfo(EnumFacing.EAST, output.getHost(), tile);
        assertTrue(host.logic.isBusy());
        int dimension = world.provider.getDimension();
        world.provider.setDimension(dimension + 1);
        assertFalse(host.logic.isBusy());
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(20, host.pending(copper));
        world.provider.setDimension(dimension);
        input.outputs.set(0, new Tunnel(world, pos, EnumFacing.EAST, true));
        assertTrue(host.logic.isBusy());
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(30, original.stored.get(copper));
        assertEquals(10, original.stored.get(tin));
        assertFalse(host.logic.isBusy());
    }

    @Test
    void aBlockedFaceDoesNotOwnTheOtherFacesOrTheirRejectedInputs() throws Exception {
        var first = new Storage();
        var second = new Storage();
        first.capacity = 5;
        second.capacity = 0;
        world.place(ORIGIN.north(), first);
        world.place(ORIGIN.east(), second);
        host.sides.add(EnumFacing.NORTH);
        startJob(30);
        assertEquals(10, run(10));
        assertEquals(25, host.pending(copper));
        assertEquals(5, host.pending(tin));
        int probes = first.probes, saves = host.saves;
        assertFalse(host.logic.isBusy());
        assertEquals(0, run(10));
        assertEquals(2, second.writes, "the free face was attempted");
        assertEquals(25, host.pending(copper));
        assertEquals(5, host.pending(tin));
        assertEquals(saves, host.saves);
        assertEquals(40, spent);
        assertEquals(60, cpu.getStored(copper));
        assertEquals(20, cpu.getStored(tin));

        second.capacity = 19;
        assertEquals(10, run(10));
        assertEquals(36, host.pending(copper));
        assertEquals(5, host.pending(tin));
        assertTrue(host.logic.isBusy());
        assertEquals(0, run(10));
        assertEquals(probes, first.probes);
        assertEquals(2, first.writes);
        assertEquals(1, host.alerts);
        second.capacity = 60;
        assertEquals(TickRateModulation.URGENT, host.tick());
        assertFalse(host.logic.isBusy());
        assertEquals(10, run(10));
        assertEquals(60, second.stored.get(copper));
        assertEquals(20, second.stored.get(tin));
        assertEquals(25, host.pending(copper));
        first.capacity = 30;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(30, first.stored.get(copper));
        assertEquals(10, first.stored.get(tin));
        assertEquals(120, spent);
        assertEquals(120, job.waitingFor.list.get(bronze));
        assertEquals(120, cpu.insert(bronze, 120, Actionable.MODULATE));
        assertTrue(job.link.isDone());
    }

    @Test
    void directRoundRobinFollowsFacesWhenOneLeavesAndRejoins() throws Exception {
        var north = new Storage();
        var south = new Storage();
        var east = new Storage();
        north.capacity = 10;
        world.place(ORIGIN.north(), north);
        world.place(ORIGIN.south(), south);
        world.place(ORIGIN.east(), east);
        host.sides.add(EnumFacing.NORTH);
        host.sides.add(EnumFacing.SOUTH);
        startJob(60);
        assertEquals(10, run(10));
        assertEquals(20, host.pending(copper));
        int northLookups = north.lookups;
        for (int i = 1; i <= 2; i++) {
            assertEquals(10, run(10));
            assertEquals(30 * i, south.stored.get(copper));
            assertEquals(30 * (i - 1), east.stored.get(copper));
            assertEquals(10, run(10));
            assertEquals(30 * i, east.stored.get(copper));
        }
        assertEquals(northLookups, north.lookups, "no probe or commit may touch the stalled face");
        assertEquals(1, host.alerts);
        north.capacity = 60;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(10, run(10));
        assertEquals(60, north.stored.get(copper));
        assertEquals(20, north.stored.get(tin));
        assertEquals(240, spent);
    }

    @Test
    void threeTunnelOutputsCanStallAndResumeIndependentlyAcrossReload() throws Exception {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        var targets = new Storage[3];
        for (int i = 0; i < targets.length; i++) {
            var pos = ORIGIN.east(10 * (i + 1));
            input.outputs.add(new Tunnel(world, pos, EnumFacing.EAST, true));
            var target = targets[i] = new Storage();
            target.capacity = 10 + i;
            world.place(pos.east(), target);
        }
        startJob(50);
        for (int i = 0; i < targets.length; i++) {
            assertFalse(host.logic.isBusy());
            assertEquals(10, run(10));
            assertEquals(10 + i, targets[i].stored.get(copper));
            assertEquals(10, targets[i].stored.get(tin));
        }
        assertTrue(host.logic.isBusy());
        int checks = powerChecks;
        assertEquals(0, run(10));
        assertEquals(checks, powerChecks);
        assertEquals(57, host.pending(copper));
        assertEquals(1, host.alerts);
        assertEquals(120, spent);
        var saved = host.save();
        host = new Host();
        world.place(ORIGIN, host);
        host.logic.readFromNBT(saved);
        host.logic.getAvailablePatterns().add(alloy);
        assertTrue(host.logic.isBusy());
        int firstProbes = targets[0].probes;
        var disconnected = input.outputs.remove(0);
        targets[0].capacity = 100;
        targets[1].capacity = 90;
        assertEquals(TickRateModulation.URGENT, host.tick());
        assertEquals(38, host.pending(copper));
        assertEquals(10, targets[0].stored.get(copper));
        assertEquals(30, targets[1].stored.get(copper));
        assertFalse(host.logic.isBusy());
        assertEquals(10, run(10));
        input.outputs.add(0, disconnected);
        assertEquals(10, run(10));
        assertEquals(90, targets[1].stored.get(copper));
        assertEquals(30, targets[1].stored.get(tin));
        assertEquals(firstProbes, targets[0].probes);
        assertEquals(2, targets[0].writes);
        targets[2].capacity = 30;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(30, targets[0].stored.get(copper));
        assertEquals(30, targets[2].stored.get(copper));
        assertEquals(0, host.pending(copper));
        assertEquals(200, job.waitingFor.list.get(bronze));
        assertEquals(200, spent);
        assertEquals(0, cpu.getStored(copper));
        assertEquals(0, cpu.getStored(tin));
    }

    @Test
    void aSecondInputCannotBypassAnOutputQueueAndABadFallbackCannotClearIt() {
        var east = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        var north = new Tunnel(world, ORIGIN.north(), EnumFacing.SOUTH, false);
        host.sides.add(EnumFacing.NORTH);
        var shared = new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true);
        var rejected = new Tunnel(world, ORIGIN.east(20), EnumFacing.EAST, true);
        var free = new Tunnel(world, ORIGIN.east(30), EnumFacing.EAST, true);
        var first = new Storage();
        var second = new Storage();
        var third = new Storage();
        first.capacity = 10;
        second.capacity = 0;
        world.place(ORIGIN.east(11), first);
        world.place(ORIGIN.east(21), second);
        world.place(ORIGIN.east(31), third);
        east.outputs.add(shared);
        north.outputs.add(shared);
        assertTrue(east.pushPattern(alloy, inputs(alloy, 10), 10, EnumFacing.WEST));
        assertTrue(host.logic.isBusy());
        assertEquals(0, north.getMaxPatternPushMultiplier(alloy, inputs(alloy, 1), 10, EnumFacing.SOUTH));
        assertFalse(north.pushPattern(alloy, inputs(alloy, 10), 10, EnumFacing.SOUTH));
        first.capacity = 100;
        north.outputs.add(rejected);
        north.outputs.add(free);
        assertFalse(host.logic.isBusy());
        assertTrue(north.pushPattern(alloy, inputs(alloy, 10), 10, EnumFacing.SOUTH));
        assertEquals(20, host.pending(copper));
        assertEquals(2, first.writes);
        assertEquals(2, second.writes);
        assertEquals(30, third.stored.get(copper));
        assertEquals(10, third.stored.get(tin));
        east.outputs.clear();
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(10, first.stored.get(copper), "only the original input can deliver its remainder");
        east.outputs.add(shared);
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(30, first.stored.get(copper));
        assertEquals(0, host.pending(copper));
    }

    @Test
    void alternateInputsAreChosenOnlyAgainstAnUnblockedOutput() throws Exception {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        input.outputs.add(new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true));
        var first = new Storage();
        first.capacity = 10;
        world.place(ORIGIN.east(11), first);
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 10), 10));
        int probes = first.probes;
        alloy = interchangeablePattern(false);
        host.logic.getAvailablePatterns().add(alloy);
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(alloy, 20));
        input.outputs.add(new Tunnel(world, ORIGIN.east(20), EnumFacing.EAST, true));
        assertEquals(0, host.logic.getMaxPatternPushMultiplier(alloy, 20), "an unconnected exit is not a destination");
        var second = new Storage();
        second.accept = tin;
        world.place(ORIGIN.east(21), second);
        assertEquals(1, host.logic.getMaxPatternPushMultiplier(alloy, 20), "only the CPU knows the available variant");
        startJob(20);
        assertEquals(20, run(20));
        assertEquals(20, second.stored.get(tin));
        assertEquals(60, cpu.getStored(copper));
        assertEquals(0, cpu.getStored(tin));
        assertEquals(20, host.pending(copper));
        assertEquals(probes, first.probes);
        assertEquals(20, spent);
    }

    @Test
    void pendingDirectAndTunnelDeliveriesPersistDropAndClearIndependently() {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        input.outputs.add(new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true));
        var remote = new Storage();
        var local = new Storage();
        remote.capacity = 10;
        local.capacity = 4;
        host.sides.add(EnumFacing.NORTH);
        world.place(ORIGIN.north(), local);
        world.place(ORIGIN.east(11), remote);
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 10), 10));
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 10), 10));
        assertTrue(host.logic.isBusy());
        assertEquals(46, host.pending(copper));
        assertEquals(6, host.pending(tin));
        var data = host.save();
        host.logic.readFromNBT(data);
        host.logic.getAvailablePatterns().add(alloy);
        assertTrue(host.logic.isBusy());
        host.active = false;
        remote.capacity = 60;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(46, host.pending(copper));
        host.active = true;
        host.logic.onMainNodeStateChanged();
        assertEquals(TickRateModulation.URGENT, host.tick());
        assertEquals(26, host.pending(copper));
        assertEquals(6, host.pending(tin));
        assertFalse(host.logic.isBusy());
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 10), 10));
        assertEquals(60, remote.stored.get(copper));
        assertEquals(20, remote.stored.get(tin));
        assertEquals(4, local.stored.get(copper));
        assertEquals(4, local.stored.get(tin));
        host.logic.readFromNBT(data);
        var drops = new ObjectArrayList<ItemStack>();
        host.logic.addDrops(drops);
        var amounts = new KeyCounter();
        Object[] entries = drops.elements();
        for (int i = 0, size = drops.size(); i < size; ++i) {
            var stack = (ItemStack) entries[i];
            amounts.add(AEItemKey.of(stack), stack.getCount());
        }
        assertEquals(46, amounts.get(copper));
        assertEquals(6, amounts.get(tin));
        host.logic.clearContent();
        assertEquals(0, host.pending(copper));
        assertEquals(0, host.pending(tin));
        assertTrue(host.ticker.getTickingRequest(null).isSleeping());
        assertFalse(host.logic.isBusy());
    }

    @Test
    void oneRetryEnumeratesEachTunnelOnlyOnceRegardlessOfQueueCount() {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        var targets = new Storage[64];
        for (int i = 0; i < targets.length; i++) {
            var pos = ORIGIN.east(10 + 2 * i);
            var target = targets[i] = new Storage();
            target.capacity = 5;
            world.place(pos.east(), target);
            input.outputs.add(new Tunnel(world, pos, EnumFacing.EAST, true));
        }
        var batch = inputs(alloy, 10);
        for (int i = 0; i < targets.length; i++) assertTrue(host.logic.pushPattern(alloy, batch, 10));
        assertEquals(targets.length, input.enumerations, "a push must reuse its own output snapshot to advance the cursor");
        assertTrue(host.logic.isBusy());
        assertEquals(25L * targets.length, host.pending(copper));
        assertEquals(5L * targets.length, host.pending(tin));
        assertEquals(1, host.alerts);
        int before = input.enumerations;
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(before + 1, input.enumerations);
        for (var target : targets) {
            assertEquals(4, target.writes);
            target.capacity = 30;
        }
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(before + 2, input.enumerations);
        for (var target : targets) {
            assertEquals(30, target.stored.get(copper));
            assertEquals(10, target.stored.get(tin));
        }
        assertFalse(host.logic.isBusy());
        assertTrue(host.ticker.getTickingRequest(null).isSleeping());
    }

    @Test
    void busyProviderDoesNotSpendEnergyOrBlockTheNextProvider() throws Exception {
        var full = new Storage();
        full.capacity = 5;
        world.place(ORIGIN.east(), full);
        var other = new Host();
        world.place(ORIGIN.north(2), other);
        other.logic.getAvailablePatterns().add(alloy);
        var availableTarget = new Storage();
        world.place(ORIGIN.north(2).east(), availableTarget);
        startJob(10);
        assertEquals(5, run(5));
        assertTrue(host.logic.isBusy());
        int saves = host.saves;
        int probes = full.probes;
        for (int i = 0; i < 50; i++) {
            assertEquals(0, run(5));
            assertEquals(TickRateModulation.SLOWER, host.tick());
        }
        assertEquals(saves, host.saves);
        assertEquals(probes, full.probes);
        assertEquals(10, host.pending(copper));
        assertEquals(1, host.alerts);
        assertEquals(20, spent);
        assertEquals(5, run(5, List.of(host.logic, other.logic)));
        assertEquals(40, spent);
        assertEquals(15, availableTarget.stored.get(copper));
        assertEquals(40, job.waitingFor.list.get(bronze));
        full.capacity = 15;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(15, full.stored.get(copper));
        assertEquals(1, host.saves - saves);
        assertEquals(0, host.pending(copper));
    }

    @Test
    void offlineAndRedstoneLockedProvidersSkipPowerAndInventoryWork() throws Exception {
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        startJob(50);
        host.active = false;
        assertEquals(0, run(50));
        host.active = true;
        host.getConfigManager().putSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.LOCK_WHILE_LOW);
        assertEquals(0, run(50));
        assertEquals(0, powerChecks);
        assertEquals(0, target.lookups);
        assertEquals(150, cpu.getStored(copper));
        assertEquals(50, cpu.getStored(tin));
        world.powered = true;
        host.logic.updateRedstoneState();
        assertEquals(50, run(50));
        assertEquals(200, spent);
    }

    @Test
    void aFreeTunnelOutputCannotBypassProviderWideLocks() throws Exception {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        input.outputs.add(new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true));
        input.outputs.add(new Tunnel(world, ORIGIN.east(20), EnumFacing.EAST, true));
        var first = new Storage();
        first.capacity = 2;
        var second = new Storage();
        world.place(ORIGIN.east(11), first);
        world.place(ORIGIN.east(21), second);
        var config = host.getConfigManager();
        config.putSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.LOCK_UNTIL_RESULT);
        startJob(12);
        assertEquals(1, run(10));
        assertEquals(1, host.pending(copper));
        assertEquals(0, run(10));
        assertFalse(input.pushPattern(alloy, inputs(alloy, 1), 1, EnumFacing.WEST));
        assertEquals(0, second.writes);
        first.capacity = 3;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(0, run(10));
        host.logic.getReturnInv().setStack(0, new GenericStack(bronze, 4));
        host.tick();
        config.putSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.LOCK_UNTIL_PULSE);
        second.capacity = 10;
        assertEquals(10, run(10));
        assertEquals(20, host.pending(copper));
        assertEquals(0, run(1));
        assertEquals(3, first.writes, "initial two inputs plus a retry");
        world.powered = true;
        host.logic.updateRedstoneState();
        first.capacity = 6;
        assertEquals(1, run(1));
        assertEquals(6, first.stored.get(copper));
        assertEquals(20, host.pending(copper));
        second.capacity = 30;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(30, second.stored.get(copper));
        assertEquals(LockCraftingMode.LOCK_UNTIL_PULSE, host.logic.getCraftingLockedReason());
        assertEquals(48, spent);
    }

    @Test
    void pulseAndBlockingPreventNewBatchesButCannotStrandAcceptedInputs() throws Exception {
        host.getConfigManager().putSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.LOCK_UNTIL_PULSE);
        var target = new Storage();
        target.capacity = 64;
        world.place(ORIGIN.east(), target);
        startJob(51);
        assertEquals(50, run(50));
        assertEquals(LockCraftingMode.LOCK_UNTIL_PULSE, host.logic.getCraftingLockedReason());
        host.getConfigManager().putSetting(Settings.BLOCKING_MODE, BlockingMode.STRONG);
        target.capacity = 150;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(150, target.stored.get(copper));
        assertFalse(host.logic.isBusy());
        assertEquals(0, run(1));
        world.powered = true;
        host.logic.updateRedstoneState();
        assertEquals(LockCraftingMode.NONE, host.logic.getCraftingLockedReason());
        assertEquals(0, run(1));
        target.stored.clear();
        assertEquals(1, run(1));
    }

    @Test
    void resultLockWaitsForAllOutputsEvenAfterTheRemainderDrains() throws Exception {
        host.getConfigManager().putSetting(Settings.LOCK_CRAFTING_MODE, LockCraftingMode.LOCK_UNTIL_RESULT);
        var target = new Storage();
        target.capacity = 2;
        world.place(ORIGIN.east(), target);
        startJob(10);
        assertEquals(1, run(10));
        assertEquals(1, host.pending(copper));
        var tag = host.save();
        target.capacity = 6;
        host.logic.getReturnInv().setStack(0, new GenericStack(bronze, 3));
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertFalse(host.logic.isBusy());
        assertEquals(3, target.stored.get(copper));
        assertEquals(new GenericStack(bronze, 1), host.logic.getUnlockStack());
        assertEquals(0, run(10));
        host.logic.getReturnInv().setStack(0, new GenericStack(bronze, 1));
        host.tick();
        assertEquals(LockCraftingMode.NONE, host.logic.getCraftingLockedReason());
        host.logic.writeToNBT(tag);
        assertFalse(tag.hasKey(PatternProviderLogic.NBT_UNLOCK_EVENT));
        assertFalse(tag.hasKey(PatternProviderLogic.NBT_UNLOCK_STACK));
        assertEquals(0, tag.getTagList(PatternProviderLogic.NBT_PENDING_SEND_LIST, 10).tagCount());
        assertEquals(1, run(10));
    }

    @Test
    void aHandlerThatRejectsLargeWritesDrainsWithoutASynchronousRetryLoop() throws Exception {
        var target = new Storage() {
            @Override
            public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
                if (mode == Actionable.MODULATE && amount > 64) {
                    writes++;
                    return 0;
                }
                return super.insert(key, amount, mode, source);
            }
        };
        world.place(ORIGIN.east(), target);
        startJob(50);
        assertEquals(50, run(50));
        assertEquals(150, host.pending(copper));
        assertEquals(50, target.stored.get(tin));
        assertEquals(2, target.writes);
        int probes = target.probes;
        for (int i = 0; i < 16 && host.logic.isBusy(); ++i) {
            int writes = target.writes;
            host.tick();
            assertEquals(writes + 1, target.writes);
            assertEquals(150, target.stored.get(copper) + host.pending(copper));
        }
        assertFalse(host.logic.isBusy());
        assertEquals(probes, target.probes);
        assertEquals(150, target.stored.get(copper));
        assertEquals(50, target.stored.get(tin));
        assertEquals(200, spent);
    }

    @Test
    void onlyAnEntirelyRejectedBatchMayTryAnotherDirection() throws Exception {
        var first = new Storage();
        first.capacity = 0;
        var second = new Storage();
        world.place(ORIGIN.north(), first);
        world.place(ORIGIN.east(), second);
        host.sides.add(EnumFacing.NORTH);
        startJob(100);
        assertEquals(50, run(50));
        assertEquals(2, first.writes);
        assertEquals(150, second.stored.get(copper));
        assertEquals(50, second.stored.get(tin));
        assertFalse(host.logic.isBusy());
        first.capacity = 64;
        assertEquals(50, run(50));
        assertEquals(64, first.stored.get(copper));
        assertEquals(50, first.stored.get(tin));
        assertEquals(86, host.pending(copper));
        assertEquals(2, second.writes);
        assertEquals(400, spent);
        assertEquals(400, job.waitingFor.list.get(bronze));
    }

    @Test
    void ambiguousOldTunnelDirectionCannotDeliverToTheWrongNeighbor() {
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        input.outputs.add(new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true));
        var destination = new Storage();
        var opposite = new Storage();
        world.place(ORIGIN.west(), opposite);
        world.place(ORIGIN.east(11), destination);
        destination.capacity = 64;
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 50), 50));
        var saved = host.save();
        var entry = saved.getTagList(PatternProviderLogic.NBT_PENDING_SEND_LIST, 10).getCompoundTagAt(0);
        entry.removeTag("outputTunnel");
        entry.setByte("direction", (byte) EnumFacing.WEST.ordinal());
        host.logic.readFromNBT(saved);
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(0, opposite.writes);
        world.tiles.remove(ORIGIN.east());
        host.logic.readFromNBT(host.save());
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(0, opposite.writes);
        assertEquals(86, host.pending(copper));
        var drops = new ObjectArrayList<ItemStack>();
        host.logic.addDrops(drops);
        int amount = 0;
        Object[] elements = drops.elements();
        for (int i = 0, size = drops.size(); i < size; ++i) amount += ((ItemStack) elements[i]).getCount();
        assertEquals(86, amount);
    }

    @Test
    void directRetryNeverUsesAReplacementTunnelOrLoadsAChunk() {
        var target = new Storage();
        target.capacity = 64;
        world.place(ORIGIN.east(), target);
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, 50), 50));
        var input = new Tunnel(world, ORIGIN.east(), EnumFacing.WEST, false);
        input.outputs.add(new Tunnel(world, ORIGIN.east(10), EnumFacing.EAST, true));
        var other = new Storage();
        world.place(ORIGIN.east(11), other);
        assertEquals(TickRateModulation.SLOWER, host.tick());
        assertEquals(0, other.writes);
        assertEquals(86, host.pending(copper));
        world.place(ORIGIN.east(), target);
        world.unloaded = ORIGIN.east();
        target.capacity = 150;
        assertEquals(TickRateModulation.SLOWER, host.tick());
        world.unloaded = null;
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(150, target.stored.get(copper));
    }

    @Test
    void oldSendListsRestoreAndCombineOnlyEntriesForTheSameDirection() {
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        var tag = host.save();
        tag.removeTag(PatternProviderLogic.NBT_PENDING_SEND_LIST);
        tag.setByte(PatternProviderLogic.NBT_SEND_DIRECTION, (byte) EnumFacing.EAST.ordinal());
        tag.setTag(PatternProviderLogic.NBT_SEND_LIST, GenericStack.writeList(
            List.of(new GenericStack(copper, 5), new GenericStack(copper, 7))));
        host.logic.readFromNBT(tag);
        assertEquals(12, host.pending(copper));
        var migrated = host.save();
        var list = migrated.getTagList(PatternProviderLogic.NBT_PENDING_SEND_LIST, 10);
        assertEquals(1, list.tagCount());
        assertFalse(migrated.hasKey(PatternProviderLogic.NBT_SEND_LIST));
        var second = list.getCompoundTagAt(0).copy();
        second.setByte("direction", (byte) EnumFacing.WEST.ordinal());
        list.appendTag(second);
        host.logic.readFromNBT(migrated);
        assertEquals(TickRateModulation.URGENT, host.tick());
        assertEquals(12, host.pending(copper));
        var other = new Storage();
        world.place(ORIGIN.west(), other);
        assertEquals(TickRateModulation.SLEEP, host.tick());
        assertEquals(12, other.stored.get(copper));
        assertEquals(12, target.stored.get(copper));
    }

    @Test
    void emptySlotModesKeepSingleDispatchAndNeverUseAnOccupiedSlotForEmptyOnly() throws Exception {
        var slots = new ItemStackHandler(3);
        slots.setStackInSlot(0, copper.toStack(1));
        world.place(ORIGIN.east(), new ForgeInventory(slots, null));
        var config = host.getConfigManager();
        config.putSetting(Settings.PATTERN_PROVIDER_INSERTION_MODE, PatternProviderInsertionMode.PREFER_EMPTY);
        startJob(4);
        assertEquals(1, run(4));
        assertEquals(1, slots.getStackInSlot(0).getCount());
        assertEquals(3, slots.getStackInSlot(1).getCount());
        assertEquals(1, slots.getStackInSlot(2).getCount());
        config.putSetting(Settings.PATTERN_PROVIDER_INSERTION_MODE, PatternProviderInsertionMode.EMPTY_ONLY);
        assertFalse(host.logic.canMergePatternPush(alloy));
        assertEquals(0, run(3));
        assertEquals(4, spent);
        config.putSetting(Settings.PATTERN_PROVIDER_INSERTION_MODE, PatternProviderInsertionMode.PREFER_EMPTY);
        assertEquals(3, run(3));
        assertEquals(4, slots.getStackInSlot(2).getCount());
    }

    @Test
    void reportWarmedProviderCost() {
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        var input = inputs(alloy, 50);
        int iterations = 5_000;
        long[] samples = new long[7];
        int warmups = 6;
        for (int round = -warmups; round < samples.length; round++) {
            target.probes = 0;
            var start = System.nanoTime();
            for (int i = 0; i < iterations; ++i) {
                if (!host.logic.canMergePatternPush(alloy)
                    || host.logic.getMaxPatternPushMultiplier(alloy, 50) != 50
                    || !host.logic.pushPattern(alloy, input, 50)) fail("Unexpected rejection");
            }
            if (round >= 0) samples[round] = System.nanoTime() - start;
        }
        long total = 50L * iterations * (warmups + samples.length);
        assertEquals(3 * total, target.stored.get(copper));
        assertEquals(total, target.stored.get(tin));
        java.util.Arrays.sort(samples);
        System.out.printf("Provider / 50 copies: %d ns, %d simulated inserts per push%n",
            samples[samples.length / 2] / iterations, target.probes / iterations);
    }

    @Test
    void exactInputsUseOneInventoryReadPerCondensedKeyEvenAtTheIntegerLimit() {
        class CountingInventory extends ListCraftingInventory {
            int reads;

            CountingInventory() {
                super(_ -> {});
            }

            @Override
            public long extract(AEKey what, long amount, Actionable mode) {
                assertTrue(amount > 0);
                if (mode == Actionable.SIMULATE) reads++;
                return super.extract(what, amount, mode);
            }

            @Override
            public Iterable<AEKey> findFuzzyTemplates(AEKey input) {
                throw new AssertionError("An exact processing input must not scan variants");
            }
        }
        var inventory = new CountingInventory();
        var sparse = pattern(new GenericStack(copper, 2), new GenericStack(tin, 1), new GenericStack(copper, 1));
        inventory.insert(copper, 64, Actionable.MODULATE);
        inventory.insert(tin, 50, Actionable.MODULATE);
        assertEquals(21, CraftingCpuHelper.getMaxExtractablePatternMultiplier(sparse, inventory, world, Integer.MAX_VALUE));
        assertEquals(2, inventory.reads);
        var outputs = new KeyCounter();
        var taken = CraftingCpuHelper.extractPatternInputs(sparse, inventory, world, outputs, new KeyCounter(), 21);
        assertNotNull(taken);
        assertEquals(63, taken[0].get(copper));
        assertEquals(21, taken[1].get(tin));
        assertEquals(84, outputs.get(bronze));
        assertEquals(1, inventory.list.get(copper));
        assertEquals(29, inventory.list.get(tin));
        long huge = Long.MAX_VALUE / 2 + 1;
        inventory.list.set(copper, Long.MAX_VALUE);
        assertEquals(1, CraftingCpuHelper.getMaxExtractablePatternMultiplier(
            pattern(new GenericStack(copper, huge)), inventory, world, Integer.MAX_VALUE));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 21, 50, 64, 4096})
    void fullCapacityNeedsAtMostTwoSimulationPasses(int copies) {
        var target = new Storage();
        world.place(ORIGIN.east(), target);
        assertTrue(host.logic.canMergePatternPush(alloy));
        assertEquals(copies, host.logic.getMaxPatternPushMultiplier(alloy, copies));
        assertTrue(host.logic.pushPattern(alloy, inputs(alloy, copies), copies));
        assertTrue(target.probes <= 4, "simulation calls: " + target.probes);
        assertEquals(2, target.lookups, "one lookup for sizing, one for the live commit");
        assertEquals(2, target.writes);
        assertEquals(3L * copies, target.stored.get(copper));
        assertEquals(copies, target.stored.get(tin));
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static final class TestWorld extends WorldServer {
        Object2ObjectOpenHashMap<BlockPos, TileEntity> tiles;
        BlockPos unloaded;
        boolean powered;

        private TestWorld() {
            super(null, null, null, 0, null);
        }

        void place(BlockPos pos, TileEntity tile) {
            tile.setWorld(this);
            tile.setPos(pos);
            tiles.put(pos, tile);
        }

        @Override
        public TileEntity getTileEntity(BlockPos pos) {
            if (pos.equals(unloaded)) fail("Tried to load a chunk during retry");
            return tiles.get(pos);
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) { return Blocks.AIR.getDefaultState(); }

        @Override
        public void notifyNeighborsOfStateChange(BlockPos pos, Block block, boolean observers) {}

        @Override
        public boolean isBlockLoaded(BlockPos pos) { return !pos.equals(unloaded); }

        @Override
        public boolean isBlockPowered(BlockPos pos) { return powered; }
    }

    private static final class ForgeInventory extends TileEntity {
        final ItemStackHandler items;
        final IFluidHandler tank;

        ForgeInventory(ItemStackHandler items, IFluidHandler tank) {
            this.items = items;
            this.tank = tank;
        }

        public boolean hasCapability(Capability<?> capability, EnumFacing side) {
            return getCapability(capability, side) != null;
        }

        public <T> T getCapability(Capability<T> capability, EnumFacing side) {
            if (capability == CapabilityItemHandler.ITEM_HANDLER_CAPABILITY)
                return CapabilityItemHandler.ITEM_HANDLER_CAPABILITY.cast(items);
            if (capability == CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY)
                return CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY.cast(tank);
            return null;
        }
    }

    private static final class Tunnel extends PatternProviderP2PTunnelPart {
        final ObjectArrayList<PatternProviderP2PTunnelPart> outputs = new ObjectArrayList<>();
        final boolean output;
        short frequency = 7;
        int enumerations;

        Tunnel(TestWorld world, BlockPos pos, EnumFacing side, boolean output) {
            super(new PartItem<>(PatternProviderP2PTunnelPart.class, PatternProviderP2PTunnelPart::new));
            this.output = output;
            var tile = new TileEntity() {
                public <T> T getCapability(Capability<T> capability, EnumFacing facing) {
                    if (facing == side && capability == AECapabilities.CRAFTING_MACHINE)
                        return AECapabilities.CRAFTING_MACHINE.cast(Tunnel.this);
                    if (facing == side && capability == AECapabilities.ME_STORAGE)
                        return AECapabilities.ME_STORAGE.cast(getInputStorageApi());
                    return null;
                }
            };
            world.place(pos, tile);
            setPartHostInfo(side, proxy(IPartHost.class, (_, _, _) -> null), tile);
        }

        public boolean isOutput() { return output; }
        public boolean isActive() { return true; }
        public short getFrequency() { return frequency; }
        public List<PatternProviderP2PTunnelPart> getOutputs() {
            enumerations++;
            return new ObjectArrayList<>(outputs);
        }
    }

    private static class Storage extends TileEntity implements MEStorage {
        final KeyCounter stored = new KeyCounter();
        long capacity = Long.MAX_VALUE;
        int probes, writes, lookups;
        AEKey accept;
        boolean honest;

        @Override
        public long insert(AEKey key, long amount, Actionable mode, IActionSource source) {
            if (accept != null && !accept.equals(key)) return 0;
            if (mode == Actionable.SIMULATE) {
                probes++;
                return honest ? Math.min(amount, capacity - stored.get(key)) : amount;
            }
            writes++;
            long inserted = Math.min(amount, capacity - stored.get(key));
            if (inserted > 0) stored.add(key, inserted);
            return inserted;
        }

        public void getAvailableStacks(KeyCounter result) { result.addAll(stored); }
        public ITextComponent getDescription() { return null; }
        public boolean hasCapability(Capability<?> capability, EnumFacing side) {
            return capability == AECapabilities.ME_STORAGE;
        }

        public <T> T getCapability(Capability<T> capability, EnumFacing side) {
            if (!hasCapability(capability, side)) return null;
            lookups++;
            return AECapabilities.ME_STORAGE.cast(this);
        }
    }

    private static class Machine extends TileEntity implements ICraftingMachine {
        int received;
        public PatternContainerGroup getCraftingMachineInfo() { return null; }
        public boolean acceptsPlans() { return true; }
        public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int multiplier, EnumFacing side) {
            assertEquals(3L * multiplier, inputs[0].get(copper));
            assertEquals(multiplier, inputs[1].get(tin));
            received += multiplier;
            return true;
        }
    }

    private static final class BatchMachine extends Machine implements IPatternProviderBatchTarget {
        public int getMaxPatternPushMultiplier(IPatternDetails details, KeyCounter[] inputs, int max, EnumFacing side) {
            assertEquals(3, inputs[0].get(copper));
            assertEquals(1, inputs[1].get(tin));
            return max;
        }
    }

    private static final class Host extends TileEntity implements PatternProviderLogicHost {
        final PatternProviderLogic logic;
        final EnumSet<EnumFacing> sides = EnumSet.of(EnumFacing.EAST);
        boolean active = true;
        IGridTickable ticker;
        int alerts, saves;

        @SuppressWarnings("unchecked")
        Host() {
            var ticks = proxy(ITickManager.class, (_, method, _) -> {
                assertEquals("alertDevice", method.getName());
                alerts++;
                return true;
            });
            var monitor = proxy(MEStorageMonitor.class, (_, method, args) -> {
                assertEquals("insert", method.getName());
                return args[1];
            });
            var storage = proxy(IStorageService.class, (_, _, _) -> monitor);
            var grid = proxy(IGrid.class, (_, method, _) -> switch (method.getName()) {
                case "getTickManager" -> ticks;
                case "getStorageService" -> storage;
                default -> null;
            });
            var node = proxy(IManagedGridNode.class, (self, method, args) -> switch (method.getName()) {
                case "setFlags" -> self;
                case "addService" -> {
                    if (args[0] == IGridTickable.class) ticker = (IGridTickable) args[1];
                    yield self;
                }
                case "isActive", "isOnline", "hasGridBooted" -> active;
                case "getGrid" -> grid;
                case "ifPresent" -> {
                    ((BiConsumer<IGrid, IGridNode>) args[0]).accept(grid, null);
                    yield null;
                }
                default -> null;
            });
            logic = new PatternProviderLogic(node, this, Items.PAPER, 9);
        }

        TickRateModulation tick() { return ticker.tickingRequest(null, 5); }

        NBTTagCompound save() {
            var tag = new NBTTagCompound();
            logic.writeToNBT(tag);
            return tag;
        }

        long pending(AEKey key) {
            var list = save().getTagList(PatternProviderLogic.NBT_PENDING_SEND_LIST, 10);
            long amount = 0;
            for (int i = 0, size = list.tagCount(); i < size; i++) {
                var entry = GenericStack.readTag(list.getCompoundTagAt(i).getCompoundTag("stack"));
                if (entry.what().equals(key)) amount += entry.amount();
            }
            return amount;
        }

        public PatternProviderLogic getLogic() { return logic; }
        public TileEntity getTileEntity() { return this; }
        public EnumSet<EnumFacing> getTargets() { return sides.clone(); }
        public void saveChanges() { saves++; }
        public String getCustomName() { return null; }
        public boolean hasCustomName() { return false; }
        public void setCustomName(String name) {}
        public AEItemKey getTerminalIcon() { return AEItemKey.of(Items.PAPER); }
        public ItemStack getMainContainerIcon() { return new ItemStack(Items.PAPER); }
    }
}
