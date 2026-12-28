package ae2.crafting;

import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEItemKey;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.OreIngredient;
import net.minecraftforge.oredict.ShapedOreRecipe;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingTestNetwork.crafts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingOreSubstitutionTest extends CraftingRecipeTestSupport {
    private static ShapedOreRecipe consumerRecipe;

    @BeforeAll
    static void registerOreRecipe() {
        CraftingTestNetwork.bootstrap();
        // Share one registration under a name reserved for this test class.
        var oreName = "ingotAe2CraftingOreSubstitutionTest";
        OreDictionary.registerOre(oreName, Items.IRON_INGOT);
        OreDictionary.registerOre(oreName, Items.GOLD_INGOT);
        var id = new ResourceLocation("ae2_ore_substitution_test", "consumer");
        consumerRecipe = new ShapedOreRecipe(id, new ItemStack(Items.CLOCK),
            "II", "II", 'I', new OreIngredient(oreName));
        consumerRecipe.setRegistryName(id);
        ForgeRegistries.RECIPES.register(consumerRecipe);
    }

    @Test
    void usesStoredVariantsBeforeCraftingTheAvailableSubstitute() {
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 2);
        scenario.fixture.stock(scenario.alternateMaterial, 4);

        var plan = scenario.plan(1);

        scenario.assertProduction(plan, 1, 0, 1);
        materials(plan.usedItems(), scenario.encodedIngot, 1, scenario.alternateIngot, 2,
            scenario.alternateMaterial, 1);
    }

    @Test
    void craftsTheEncodedVariantWhenBothProducersCanFillTheShortage() {
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 2);
        scenario.fixture.stock(scenario.encodedMaterial, 4);
        scenario.fixture.stock(scenario.alternateMaterial, 4);

        var plan = scenario.plan(1);

        scenario.assertProduction(plan, 1, 1, 0);
        materials(plan.usedItems(), scenario.encodedIngot, 1, scenario.alternateIngot, 2,
            scenario.encodedMaterial, 1);
    }

    @Test
    void combinesBothProducersWhenNeitherCanFillTheShortageAlone() {
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 1);
        scenario.fixture.stock(scenario.encodedMaterial, 1);
        scenario.fixture.stock(scenario.alternateMaterial, 1);

        var plan = scenario.plan(1);

        scenario.assertProduction(plan, 1, 1, 1);
        materials(plan.usedItems(), scenario.encodedIngot, 1, scenario.alternateIngot, 1,
            scenario.encodedMaterial, 1, scenario.alternateMaterial, 1);
    }

    @Test
    void usesStoredVariantsAcrossSeveralCraftsOnRepeatedRequests() {
        memo(10_000);
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 6);
        scenario.fixture.stock(scenario.alternateMaterial, 12);

        for (int attempt = 0; attempt < 2; attempt++) {
            var plan = scenario.plan(3);

            scenario.assertProduction(plan, 3, 0, 5);
            materials(plan.usedItems(), scenario.encodedIngot, 1, scenario.alternateIngot, 6,
                scenario.alternateMaterial, 5);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "1, 0, 0, 0, 4",
        "2, 0, 3, 1, 4",
        "3, 1, 5, 2, 4",
        "3, 2, 1, 5, 4",
        "4, 8, 3, 4, 1",
        "5, 2, 7, 7, 4",
        "1000000, 0, 0, 1000001, 2999999"
    })
    void consumesExactlyTheStockAndProducerCapacityAcrossBatchBoundaries(int count, int a, int b, int rawA, int rawB) {
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, a);
        scenario.fixture.stock(scenario.alternateIngot, b);
        scenario.fixture.stock(scenario.encodedMaterial, rawA);
        scenario.fixture.stock(scenario.alternateMaterial, rawB);
        var plan = scenario.plan(count);
        scenario.assertProduction(plan, count, rawA, rawB);
        materials(plan.usedItems(), scenario.encodedIngot, a, scenario.alternateIngot, b,
            scenario.encodedMaterial, rawA, scenario.alternateMaterial, rawB);
    }

    @Test
    void reportsOnlyTheUncoveredRawMaterialAndCanCraftTheSmallerAmount() {
        var scenario = new Scenario(true);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 2);
        scenario.fixture.stock(scenario.encodedMaterial, 1);
        scenario.fixture.stock(scenario.alternateMaterial, 3);
        var missing = scenario.plan(2);
        assertTrue(missing.simulation());
        materials(missing.usedItems(), scenario.encodedIngot, 1, scenario.alternateIngot, 2,
            scenario.encodedMaterial, 1, scenario.alternateMaterial, 3);
        materials(missing.missingItems(), scenario.encodedMaterial, 1);
        var smaller = scenario.fixture.net.plan(scenario.output, 2, CalculationStrategy.CRAFT_LESS);
        complete(scenario.fixture.net, smaller, scenario.output, 1);
        assertEquals(1, crafts(smaller, scenario.makeEncodedIngot) + crafts(smaller, scenario.makeAlternateIngot));
    }

    @Test
    void aSharedRawIngredientCannotFundTwoSlotsOfAnIntermediateProducer() {
        var scenario = new Scenario(true);
        var stick = item(Items.STICK);
        var makeIntermediate = scenario.fixture.rule("two_sticks", scenario.encodedMaterial, false,
            new Slot[]{exact(stick), exact(stick)}, CraftingRemainderFixtures::remaining);
        scenario.fixture.stock(stick, 1);
        scenario.fixture.stock(scenario.alternateIngot, 3);
        scenario.fixture.stock(scenario.alternateMaterial, 1);
        var plan = scenario.plan(1);
        scenario.assertProduction(plan, 1, 0, 1);
        assertEquals(0, crafts(plan, makeIntermediate.pattern));
        materials(plan.usedItems(), scenario.alternateIngot, 3, scenario.alternateMaterial, 1);
    }

    @Test
    void disablingSubstitutionUsesOnlyTheEncodedVariant() {
        var scenario = new Scenario(false);
        scenario.fixture.stock(scenario.encodedIngot, 1);
        scenario.fixture.stock(scenario.alternateIngot, 3);
        scenario.fixture.stock(scenario.encodedMaterial, 3);
        scenario.fixture.stock(scenario.alternateMaterial, 4);

        var plan = scenario.plan(1);

        scenario.assertProduction(plan, 1, 3, 0);
        materials(plan.usedItems(), scenario.encodedIngot, 1, scenario.encodedMaterial, 3);
    }

    private static final class Scenario {
        private final Fixture fixture = new Fixture();
        private final AEItemKey encodedIngot = item(Items.IRON_INGOT);
        private final AEItemKey alternateIngot = item(Items.GOLD_INGOT);
        private final AEItemKey encodedMaterial = item(Items.FLINT);
        private final AEItemKey alternateMaterial = item(Items.QUARTZ);
        private final AEItemKey output = item(Items.CLOCK);
        private final AECraftingPattern consumer;
        private final AECraftingPattern makeEncodedIngot;
        private final AECraftingPattern makeAlternateIngot;

        Scenario(boolean substitutes) {
            makeEncodedIngot = fixture.rule("ore_encoded_producer", encodedIngot, false,
                new Slot[]{exact(encodedMaterial)}, CraftingRemainderFixtures::remaining).pattern;
            makeAlternateIngot = fixture.rule("ore_alternate_producer", alternateIngot, false,
                new Slot[]{exact(alternateMaterial)}, CraftingRemainderFixtures::remaining).pattern;
            var inputs = new ItemStack[9];
            Arrays.fill(inputs, ItemStack.EMPTY);
            for (int slot : new int[]{0, 1, 3, 4}) inputs[slot] = encodedIngot.toStack();
            var encoded = new ItemStack(Items.PAPER);
            AECraftingPattern.encode(encoded, consumerRecipe, inputs, output.toStack(), substitutes, false);
            consumer = fixture.net.addPattern(new AECraftingPattern(
                AEItemKey.of(encoded), CraftingTestNetwork.world()), 0);
        }

        ICraftingPlan plan(int amount) {
            return fixture.net.plan(output, amount);
        }

        void assertProduction(ICraftingPlan plan, int amount, int encodedCrafts, int alternateCrafts) {
            complete(fixture.net, plan, output, amount);
            assertEquals(amount, crafts(plan, consumer), "consumer crafts");
            assertEquals(encodedCrafts, crafts(plan, makeEncodedIngot), "encoded variant crafts");
            assertEquals(alternateCrafts, crafts(plan, makeAlternateIngot), "alternate variant crafts");
        }
    }
}
