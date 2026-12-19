package ae2.tile.misc;

import ae2.block.misc.CrystalAssemblerBlock;
import ae2.core.definitions.AEBlocks;
import ae2.recipes.AERecipeTypes;
import ae2.recipes.handlers.CrystalAssemblerRecipe;
import ae2.util.HeightTestWorld;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrystalAssemblerAnimationTest {
    private static AutoCloseable bootstrap;
    private static CrystalAssemblerRecipe recipe;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        var input = new CrystalAssemblerRecipe.SizedIngredient(Ingredient.fromItems(Items.PAPER), 1);
        recipe = new CrystalAssemblerRecipe(List.of(input), null, new ItemStack(Items.BOOK));
        AERecipeTypes.CRYSTAL_ASSEMBLER.register(recipe);
    }

    @AfterAll
    static void restore() throws Exception {
        AERecipeTypes.CRYSTAL_ASSEMBLER.remove(recipe);
        bootstrap.close();
    }

    @Test
    void onlineMachineStopsWhenIdleStarvedOrBlockedAndResumesWithProgress() {
        var tile = new TileCrystalAssembler() {
            @Override
            public boolean isPowered() {
                return true;
            }
        };
        var client = new TileCrystalAssembler();
        assertAnimation(tile, client, false);
        tile.getInput().setItemDirect(0, new ItemStack(Items.PAPER));
        tile.setInternalCurrentPower(100);
        tile.tickingRequest(null, 1);
        assertAnimation(tile, client, true);
        int progress = tile.getProcessingTime();
        assertTrue(progress > 0);

        tile.setInternalCurrentPower(0);
        tile.tickingRequest(null, 1);
        assertAnimation(tile, client, false);
        assertEquals(progress, tile.getProcessingTime());
        tile.setInternalCurrentPower(100);
        tile.tickingRequest(null, 1);
        assertAnimation(tile, client, true);
        assertTrue(tile.getProcessingTime() > progress);

        tile.getOutput().setItemDirect(0, new ItemStack(Items.BOOK, 64));
        tile.tickingRequest(null, 1);
        assertAnimation(tile, client, false);
    }

    @Test
    void internalPowerKeepsAnimationRunningBetweenBatchesUntilLastOutput() {
        var tile = new TileCrystalAssembler();
        var client = new TileCrystalAssembler();
        tile.getInput().setItemDirect(0, new ItemStack(Items.PAPER, 2));
        tile.setInternalCurrentPower(8000);
        for (int tick = 1; tick <= TileCrystalAssembler.MAX_PROCESSING_TIME; tick++) {
            tile.tickingRequest(null, 1);
            assertEquals(tick < TileCrystalAssembler.MAX_PROCESSING_TIME, tile.isWorking());
            if (tick == TileCrystalAssembler.MAX_PROCESSING_TIME / 2) {
                assertEquals(1, tile.getOutput().getStackInSlot(0).getCount());
                assertAnimation(tile, client, true);
            }
        }
        assertEquals(2, tile.getOutput().getStackInSlot(0).getCount());
        assertAnimation(tile, client, false);
    }

    private static void assertAnimation(TileCrystalAssembler tile, TileCrystalAssembler client, boolean expected) {
        client.handleUpdateTag(tile.getUpdatePacket().getNbtCompound());
        assertEquals(expected, client.isWorking());
        var block = AEBlocks.CRYSTAL_ASSEMBLER.block();
        var state = block.getTileEntityBlockState(block.getDefaultState(), client);
        assertEquals(expected, state.getValue(CrystalAssemblerBlock.POWERED));
    }
}
