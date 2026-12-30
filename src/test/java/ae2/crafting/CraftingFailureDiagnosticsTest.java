package ae2.crafting;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.localization.PlayerMessages;
import ae2.container.ContainerConstants;
import ae2.container.me.crafting.CraftingPlanSummary;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.crafting.pattern.AECraftingPattern;
import com.google.gson.JsonParser;
import io.netty.buffer.Unpooled;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingFailureDiagnosticsTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger RECIPE_IDS = new AtomicInteger();

    private static CraftingPlanSummary roundTrip(CraftingPlanSummary summary) {
        var buffer = new PacketBuffer(Unpooled.buffer());
        try {
            summary.write(buffer);
            var decoded = CraftingPlanSummary.read(buffer);
            assertEquals(summary, decoded);
            assertFalse(buffer.isReadable());
            return decoded;
        } finally {
            buffer.release();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10000})
    void vanillaFurnaceDistinguishesMissingProviderFromMissingCobble(int cache) throws Exception {
        memo(cache);
        var net = new CraftingTestNetwork();
        var furnace = AEItemKey.of(new ItemStack(Blocks.FURNACE));
        var cobble = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        ShapedRecipes recipe;
        try (var stream = getClass().getResourceAsStream("/assets/minecraft/recipes/furnace.json")) {
            assertNotNull(stream);
            recipe = ShapedRecipes.deserialize(new JsonParser().parse(
                new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject());
        }
        recipe.setRegistryName("ae2_diagnostics_test", "furnace_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);
        var slots = new ItemStack[9];
        for (int i = 0; i < slots.length; i++) slots[i] = i == 4 ? ItemStack.EMPTY : cobble.toStack();
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, recipe, slots, recipe.getRecipeOutput(), false, false);
        var pattern = new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world());
        var old = net.plan(furnace, 10);
        assertEquals(18, old.bytes());
        materials(old.missingItems(), furnace, 10);
        assertTrue(old.patternTimes().isEmpty());
        net.addPattern(pattern, 1);
        assertEquals(PlayerMessages.CraftingNoPatternCandidates,
            roundTrip(CraftingPlanSummary.fromJob(net.grid(), old)).entries().getFirst().missingReason());
        var shortPlan = net.plan(furnace, 10);
        materials(shortPlan.missingItems(), cobble, 80);
        assertEquals(108, shortPlan.bytes());
        for (var entry : roundTrip(CraftingPlanSummary.fromJob(net.grid(), shortPlan)).entries())
            assertNull(entry.missingReason());
        net.store(cobble, 80);
        for (int i = 0; i < 3; i++) {
            var plan = net.plan(furnace, 10);
            complete(net, plan, furnace, 10);
            materials(plan.usedItems(), cobble, 80);
            assertNull(recipe.getRecipeOutput().getTagCompound());
            assertFalse(((AEItemKey) pattern.getPrimaryOutput().what()).hasTagCompound());
            complete(net, net.plan(furnace, 1), furnace, 1);
        }
    }

    @Test
    void fixedGridOnlyInvokesTheCreationHookToResolveAnEncodedTransformation() {
        var calls = new AtomicInteger();
        var output = new Item() {
            @Override
            public void onCreated(ItemStack stack, World world, EntityPlayer player) {
                calls.incrementAndGet();
                stack.setStackDisplayName("transformed");
            }
        };
        output.setRegistryName("ae2_diagnostics_test", "fixed_event_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.ITEMS.register(output);
        var recipe = new ShapelessRecipes("", new ItemStack(output),
            NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.APPLE)));
        recipe.setRegistryName("ae2_diagnostics_test", "fixed_event_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);
        var slots = new ItemStack[9];
        Arrays.fill(slots, ItemStack.EMPTY);
        slots[0] = new ItemStack(Items.APPLE);
        for (boolean transformed : new boolean[]{false, true}) {
            var target = new ItemStack(output);
            if (transformed) target.setStackDisplayName("transformed");
            var encoded = new ItemStack(Items.PAPER);
            AECraftingPattern.encode(encoded, recipe, slots, target, false, false);
            var net = new CraftingTestNetwork();
            var pattern = net.addPattern(new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world()), 0);
            net.store(item(Items.APPLE), 10);
            for (int i = 1; i <= 3; i++) {
                var key = AEItemKey.of(target);
                complete(net, net.plan(key, i), key, i);
                assertEquals(transformed ? 1 : 0, calls.get());
            }
            var wrong = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
            wrong.setInventorySlotContents(0, new ItemStack(Items.STICK));
            assertTrue(pattern.assemble(wrong, CraftingTestNetwork.world()).isEmpty());
        }
    }

    @Test
    void emptyCompoundAndUntaggedOutputAreEquivalentForCustomRecipes() {
        var net = new CraftingTestNetwork();
        var actual = new ItemStack(Items.CARROT);
        actual.setTagCompound(new NBTTagCompound());
        var calls = new AtomicInteger();
        var pattern = nativePattern(actual, calls);
        net.addPattern(pattern, 1);
        net.store(item(Items.APPLE), 10);
        for (int i = 1; i <= 3; i++) complete(net, net.plan(item(Items.CARROT), i), item(Items.CARROT), i);
        assertTrue(calls.get() >= 3, "custom recipe output still follows world state");
        assertNotNull(actual.getTagCompound());
    }

    @Test
    void rejectedLocalRecipeRetainsItsReasonOnTheMissingPlan() {
        var f = new Fixture();
        var enabled = new AtomicBoolean(true);
        var rule = f.jointRule("diagnose_local_rejection", item(Items.CARROT),
            new Slot[]{exact(item(Items.APPLE))}, grid -> enabled.get(), CraftingRemainderFixtures::remaining);
        f.stock(item(Items.APPLE), 1);
        enabled.set(false);
        var before = amounts(f.net.stock);

        var plan = (CraftingPlan) f.net.plan(rule.output.what(), 1);
        materials(plan.missingItems(), rule.output.what(), 1);
        assertTrue(plan.patternTimes().isEmpty());
        assertTrue(plan.usedItems().isEmpty());
        var summary = roundTrip(CraftingPlanSummary.fromJob(f.net.grid(), plan)).entries().getFirst();
        assertEquals(PlayerMessages.CraftingRecipeRejectedGrid, summary.missingReason());
        var batch = BatchCraftingPlan.combine(plan.finalOutput(), List.of(plan), List.of());
        var entry = roundTrip(CraftingPlanSummary.fromJob(f.net.grid(), batch)).entries().getFirst();
        assertTrue(entry.batchTarget());
        assertEquals(summary.missingReason(), entry.missingReason());
        assertEquals(1, summary.missingAmount());
        assertEquals(0, summary.craftAmount());
        assertEquals(0, summary.requestCount());
        var branch = plan.unavailableReason(rule.output.what());
        assertNotNull(branch);
        assertEquals(PlayerMessages.CraftingRecipeRejectedGrid, branch.getDiagnosticReason());
        assertTrue(branch.getMessage().contains("stage=select-with-missing"));
        assertTrue(branch.getMessage().contains("actualOutput=EMPTY"));
        assertTrue(branch.getMessage().contains("diagnose_local_rejection"));
        assertTrue(branch.getMessage().contains("minecraft:apple"));
        assertTrue(branch.getMessage().contains("observedGrid="));
        assertTrue(branch.getMessage().contains("recipeId=ae2_remainder_test:diagnose_local_rejection"));
        assertFalse(branch.hasExplicitMessageKey(), "diagnostics must not change branch fallback semantics");
        assertEquals(before, amounts(f.net.stock));
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "item", "amount", "nbt"})
    void cachedRejectionsPreserveObservedOutputsWithoutCallingRecipeAgain(String kind) {
        var f = new Fixture();
        var rule = f.rule("diagnose_" + kind, item(Items.CARROT), false,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        var actual = switch (kind) {
            case "empty" -> ItemStack.EMPTY;
            case "item" -> new ItemStack(Items.STICK);
            case "amount" -> new ItemStack(Items.CARROT, 2);
            default -> {
                var stack = new ItemStack(Items.CARROT);
                var tag = new NBTTagCompound();
                tag.setString("diagnostic_marker", "observed_nbt");
                stack.setTagCompound(tag);
                yield stack;
            }
        };
        var callbacks = new AtomicInteger();
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals("assemble")) {
                    callbacks.incrementAndGet();
                    return actual;
                }
                return method.invoke(rule.pattern, args);
            });
        f.stock(item(Items.APPLE), 1);
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        var simulation = new CraftingAssemblerSimulation(adapter, CraftingTestNetwork.world());
        assertNull(simulation.defaultRemainders());
        assertNull(simulation.select(inventory, true));
        int observedCallbacks = callbacks.get();
        var first = simulation.selectionFailure(rule.output.what(), 1, "first");
        assertNull(simulation.select(inventory, true));
        var cached = simulation.selectionFailure(rule.output.what(), 1, "cached");

        assertEquals(observedCallbacks, callbacks.get(), "diagnostics and cache hits must not reevaluate a recipe");
        assertEquals(first.getDiagnosticReason(), cached.getDiagnosticReason());
        assertEquals(first.getDiagnosticDetails().replace("stage=first", "stage=cached"), cached.getDiagnosticDetails());
        assertTrue(cached.getMessage().contains("expectedOutput="));
        assertTrue(cached.getMessage().contains(switch (kind) {
            case "empty" -> "actualOutput=EMPTY";
            case "item" -> "minecraft:stick";
            case "amount" -> " x 2";
            default -> "observed_nbt";
        }));
    }

    @Test
    void emptyInputCandidatesAndInsufficientCombinedStockHaveDifferentReasons() {
        var f = new Fixture();
        var apple = item(Items.APPLE);
        var rule = f.rule("diagnose_stock", item(Items.CARROT), false,
            new Slot[]{exact(apple), exact(apple)}, CraftingRemainderFixtures::remaining);
        var simulation = new CraftingAssemblerSimulation(rule.pattern, CraftingTestNetwork.world());
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), false));
        var missing = simulation.selectionFailure(rule.output.what(), 1, "empty-stock");
        assertEquals(PlayerMessages.CraftingNoInputCandidate, missing.getDiagnosticReason());
        assertTrue(missing.getMessage().contains("inputSlot=0"));

        f.stock(apple, 1);
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), false));
        var insufficient = simulation.selectionFailure(rule.output.what(), 1, "shared-stock");
        assertEquals(PlayerMessages.CraftingGridInsufficientStock, insufficient.getDiagnosticReason());
        assertTrue(insufficient.getMessage().contains("evaluatedGrids=0"));
        assertTrue(insufficient.getMessage().contains("stockRejectedBranches=1"));
        assertTrue(insufficient.getMessage().contains("0 multiplier=1"), insufficient::getMessage);
        assertTrue(insufficient.getMessage().contains("1 multiplier=1"), insufficient::getMessage);
    }

    @Test
    void anInputWithoutAnyEncodedOptionsMakesTheProducerUnavailable() {
        var f = new Fixture();
        var rule = f.rule("diagnose_no_options", item(Items.CARROT), false,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        var input = new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() { return new GenericStack[0]; }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey key, World world) { return false; }
            public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> method.getName().equals("getInputs")
                ? new IPatternDetails.IInput[]{input} : method.invoke(rule.pattern, args));
        var simulation = new CraftingAssemblerSimulation(adapter, CraftingTestNetwork.world());
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), true));
        var failure = simulation.selectionFailure(rule.output.what(), 1, "empty-options");
        assertEquals(PlayerMessages.CraftingNoInputCandidate, failure.getDiagnosticReason());
        assertTrue(failure.getMessage().contains("allowMissing=true"));
        assertTrue(failure.getMessage().contains("options=[]"));
        f.net.removePattern(rule.pattern);
        f.net.addPattern(adapter, 0);
        var plan = (CraftingPlan) f.net.plan(rule.output.what(), 1);
        materials(plan.missingItems(), rule.output.what(), 1);
        assertTrue(plan.patternTimes().isEmpty());
        assertTrue(plan.usedItems().isEmpty());
        var branch = plan.unavailableReason(rule.output.what());
        assertNotNull(branch);
        assertEquals(PlayerMessages.CraftingNoInputCandidate, branch.getDiagnosticReason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"fillCraftingGrid", "assemble", "getRemainingItems"})
    void callbackExceptionsKeepTheirCauseAndIdentifyTheFailingCallback(String callback) {
        var f = new Fixture();
        var rule = f.rule("diagnose_callback", item(Items.CARROT), false,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        var original = new IllegalArgumentException("third-party callback failed");
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                if (method.getName().equals(callback)) throw original;
                return method.invoke(rule.pattern, args);
            });
        var simulation = new CraftingAssemblerSimulation(adapter, CraftingTestNetwork.world());
        var failure = assertThrows(IllegalStateException.class,
            () -> simulation.select(new NetworkCraftingSimulationState(f.net.stock), true));
        assertSame(original, failure.getCause());
        assertTrue(failure.getMessage().contains("stage=" + callback));
        assertTrue(failure.getMessage().contains("selectedInputs="));
        assertTrue(failure.getMessage().contains("diagnose_callback"));
    }

    @Test
    void ordinaryMissingMaterialsStillProduceAPlan() {
        var f = new Fixture();
        var apple = item(Items.APPLE);
        var rule = f.rule("diagnose_normal_shortage", item(Items.CARROT), true,
            new Slot[]{exact(apple)}, CraftingRemainderFixtures::remaining);
        var plan = f.net.plan(rule.output.what(), 3);
        assertTrue(plan.simulation());
        materials(plan.missingItems(), apple, 3);
        assertEquals(3, CraftingTestNetwork.crafts(plan, rule.pattern));
    }

    @Test
    void aLocalPreviewWithoutPatternsIdentifiesTheFailedStage() {
        var f = new Fixture();
        var output = item(Items.CARROT);
        var calculation = f.net.calculation(output, 1);
        var failure = assertThrows(CraftBranchFailure.class, () -> calculation.previewLocalUnit(output,
            List.of(), 1, Set.of(output), new NetworkCraftingSimulationState(f.net.stock)));
        assertEquals(PlayerMessages.CraftingNoPatternCandidates, failure.getDiagnosticReason());
        assertTrue(failure.getMessage().contains("stage=previewLocalUnit"));
    }

    @Test
    void hittingTheGridBudgetDoesNotClaimEveryCombinationIsInvalid() {
        var f = new Fixture();
        var rule = f.rule("diagnose_grid_budget", item(Items.CARROT), false,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        var input = new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() { return new GenericStack[]{new GenericStack(damage(0), 1)}; }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey key, World world) { return true; }
            public AEKey getRemainingKey(AEKey key) { return null; }
        };
        var inputs = new IPatternDetails.IInput[]{input, input, input, input};
        var callbacks = new AtomicInteger();
        var adapter = (IAssemblerPattern) Proxy.newProxyInstance(IAssemblerPattern.class.getClassLoader(),
            new Class<?>[]{IAssemblerPattern.class}, (proxy, method, args) -> {
                switch (method.getName()) {
                    case "getInputs": return inputs;
                    case "fillCraftingGrid": {
                        var table = (KeyCounter[]) args[0];
                        var grid = (IAssemblerPattern.CraftingGridAccessor) args[1];
                        for (int slot = 0, size = table.length; slot < size; slot++) {
                            int index = slot;
                            table[slot].forEach((key, amount) -> grid.set(index, ((AEItemKey) key).toStack((int) amount)));
                        }
                        return null;
                    }
                    case "assemble":
                        callbacks.incrementAndGet();
                        return ItemStack.EMPTY;
                    default: return method.invoke(rule.pattern, args);
                }
            });
        // Supply enough distinct coherent sets to actually hit the bounded fallback.
        for (int variant = 0; variant <= CraftingAssemblerSimulation.MAX_GRID_CHOICES; variant++) {
            f.stock(damage(variant), 4);
        }
        var simulation = new CraftingAssemblerSimulation(adapter, CraftingTestNetwork.world());
        var inventory = new NetworkCraftingSimulationState(f.net.stock);
        assertNull(simulation.select(inventory, false));
        var failure = simulation.selectionFailure(rule.output.what(), 1, "budget");
        assertEquals(PlayerMessages.CraftingGridSearchLimit, failure.getDiagnosticReason());
        assertTrue(failure.getMessage().contains("evaluatedGrids=" + CraftingAssemblerSimulation.MAX_GRID_CHOICES));
        assertEquals(CraftingAssemblerSimulation.MAX_GRID_CHOICES, callbacks.get());
        int evaluated = callbacks.get();
        assertNull(simulation.select(inventory, false));
        assertEquals(failure.getDiagnosticReason(), simulation.selectionFailure(rule.output.what(), 1, "budget").getDiagnosticReason());
        assertEquals(evaluated, callbacks.get());
    }

    @Test
    void swallowedItemCreationExceptionSurvivesAsTheMissingReason() {
        var f = new Fixture();
        var original = new IllegalStateException("creation hook rejected the simulated player");
        var output = new Item() {
            @Override
            public void onCreated(ItemStack stack, World world, EntityPlayer player) {
                throw original;
            }
        };
        output.setRegistryName("ae2_diagnostics_test", "event_failure_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.ITEMS.register(output);
        var rule = f.rule("diagnose_event", item(output), true,
            new Slot[]{exact(item(Items.APPLE))}, CraftingRemainderFixtures::remaining);
        f.stock(item(Items.APPLE), 1);
        var plan = (CraftingPlan) f.net.plan(rule.output.what(), 1);
        materials(plan.missingItems(), rule.output.what(), 1);
        assertTrue(plan.patternTimes().isEmpty());
        assertTrue(plan.usedItems().isEmpty());
        var branch = plan.unavailableReason(rule.output.what());
        assertNotNull(branch);
        assertEquals(PlayerMessages.CraftingCraftingEventFailed, branch.getDiagnosticReason());
        assertSame(original, branch.getCause());
        assertTrue(branch.getMessage().contains("recipeId=ae2_remainder_test:diagnose_event"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"empty", "amount", "nbt"})
    void nativePatternReportsTheRecipeResultBeforeItIsConvertedToEmpty(String kind) {
        var f = new Fixture();
        var actual = kind.equals("empty") ? ItemStack.EMPTY : new ItemStack(Items.CARROT, kind.equals("amount") ? 2 : 1);
        if (kind.equals("nbt")) actual.setStackDisplayName("native_observed_nbt");
        var calls = new AtomicInteger();
        var pattern = nativePattern(actual, calls);
        var simulation = new CraftingAssemblerSimulation(pattern, CraftingTestNetwork.world());
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), true));
        int observedCalls = calls.get();
        var failure = simulation.selectionFailure(item(Items.CARROT), 1, "native-output");
        assertEquals(kind.equals("empty") ? PlayerMessages.CraftingRecipeEmptyOutput : PlayerMessages.CraftingGridOutputMismatch,
            failure.getDiagnosticReason());
        assertTrue(failure.getMessage().contains(switch (kind) {
            case "empty" -> "actualOutput=EMPTY";
            case "amount" -> " x 2";
            default -> "native_observed_nbt";
        }));
        assertEquals(observedCalls, calls.get());
    }

    @Test
    void nativePatternSeparatesGridShapeAndFixedInputRejections() {
        new Fixture();
        var calls = new AtomicInteger();
        var pattern = nativePattern(new ItemStack(Items.CARROT), calls);
        var observed = new AtomicReference<AECraftingPattern.AssemblyFailure>();
        var small = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 2, 2);
        assertTrue(pattern.assemble(small, CraftingTestNetwork.world(), observed::set).isEmpty());
        assertEquals(PlayerMessages.CraftingGridShapeInvalid, observed.get().reason());
        assertEquals(2, observed.get().width());
        var wrongInput = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, 3, 3);
        wrongInput.setInventorySlotContents(0, new ItemStack(Items.STICK));
        assertTrue(pattern.assemble(wrongInput, CraftingTestNetwork.world(), observed::set).isEmpty());
        assertEquals(PlayerMessages.CraftingFixedInputsMismatch, observed.get().reason());
        assertEquals(0, calls.get(), "shape and fixed-input rejection must not invoke the recipe result callback");
    }

    @Test
    void nativeSubclassesKeepTheirOverriddenAssemblyCallback() {
        var f = new Fixture();
        var base = nativePattern(new ItemStack(Items.CARROT), new AtomicInteger());
        var calls = new AtomicInteger();
        var subclass = new AECraftingPattern(base.getDefinition(), CraftingTestNetwork.world()) {
            @Override
            public ItemStack assemble(InventoryCrafting input, World level) {
                calls.incrementAndGet();
                return ItemStack.EMPTY;
            }
        };
        var simulation = new CraftingAssemblerSimulation(subclass, CraftingTestNetwork.world());
        assertNull(simulation.select(new NetworkCraftingSimulationState(f.net.stock), true));
        assertTrue(calls.get() > 0);
        assertEquals(PlayerMessages.CraftingGridOutputMismatch,
            simulation.selectionFailure(item(Items.CARROT), 1, "subclass").getDiagnosticReason());
    }

    private static AECraftingPattern nativePattern(ItemStack actual, AtomicInteger calls) {
        var recipe = new ShapelessRecipes("", new ItemStack(Items.CARROT),
            NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.APPLE))) {
            @Override
            public ItemStack getCraftingResult(InventoryCrafting input) {
                calls.incrementAndGet();
                return actual.copy();
            }
        };
        recipe.setRegistryName("ae2_diagnostics_test", "native_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);
        var inputs = new ItemStack[9];
        Arrays.fill(inputs, ItemStack.EMPTY);
        inputs[0] = new ItemStack(Items.APPLE);
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, recipe, inputs, new ItemStack(Items.CARROT), false, false);
        return new AECraftingPattern(AEItemKey.of(encoded), CraftingTestNetwork.world());
    }
}
