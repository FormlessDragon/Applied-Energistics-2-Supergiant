package ae2.decorative.slab;

import net.minecraft.block.Block;
import net.minecraft.block.BlockSlab;
import net.minecraft.block.SoundType;
import net.minecraft.block.material.MapColor;
import net.minecraft.block.material.Material;
import net.minecraft.block.properties.IProperty;
import net.minecraft.block.properties.PropertyEnum;
import net.minecraft.block.state.BlockStateContainer;
import net.minecraft.block.state.IBlockState;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.IStringSerializable;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;

import java.util.Random;

@SuppressWarnings("deprecation")
public abstract class AEDecorativeSlabBlock extends BlockSlab {

    public static final PropertyEnum<Variant> VARIANT = PropertyEnum.create("variant", Variant.class);

    private Block itemBlock;

    protected AEDecorativeSlabBlock(Material material, MapColor mapColor, Block itemBlock, float hardness,
                                    float resistance) {
        super(material, mapColor);
        this.itemBlock = itemBlock;
        this.setHardness(hardness);
        this.setResistance(resistance);
        this.setSoundType(SoundType.STONE);
        this.useNeighborBrightness = true;
        IBlockState state = this.blockState.getBaseState().withProperty(VARIANT, Variant.DEFAULT);
        if (!this.isDouble()) {
            state = state.withProperty(HALF, EnumBlockHalf.BOTTOM);
        }
        this.setDefaultState(state);
    }

    public void setItemBlock(Block itemBlock) {
        this.itemBlock = itemBlock;
    }

    @Override
    public @NotNull String getTranslationKey(int meta) {
        return this.getTranslationKey();
    }

    @Override
    public @NotNull IProperty<?> getVariantProperty() {
        return VARIANT;
    }

    @Override
    public @NotNull Comparable<?> getTypeForItem(@NotNull ItemStack stack) {
        return Variant.DEFAULT;
    }

    @Override
    public int quantityDropped(@NotNull Random random) {
        return this.isDouble() ? 2 : 1;
    }

    @Override
    public @NotNull Item getItemDropped(@NotNull IBlockState state, @NotNull Random rand, int fortune) {
        return Item.getItemFromBlock(this.itemBlock == null ? this : this.itemBlock);
    }

    @Override
    public @NotNull ItemStack getItem(@NotNull World worldIn, @NotNull BlockPos pos, @NotNull IBlockState state) {
        return new ItemStack(this.itemBlock == null ? this : this.itemBlock);
    }

    @Override
    public @NotNull IBlockState getStateFromMeta(int meta) {
        IBlockState state = this.getDefaultState().withProperty(VARIANT, Variant.DEFAULT);
        if (!this.isDouble()) {
            state = state.withProperty(HALF, (meta & 8) == 0 ? EnumBlockHalf.BOTTOM : EnumBlockHalf.TOP);
        }
        return state;
    }

    @Override
    public int getMetaFromState(@NotNull IBlockState state) {
        int meta = 0;
        if (!this.isDouble() && state.getValue(HALF) == EnumBlockHalf.TOP) {
            meta |= 8;
        }
        return meta;
    }

    @Override
    protected @NotNull BlockStateContainer createBlockState() {
        return this.isDouble() ? new BlockStateContainer(this, VARIANT)
            : new BlockStateContainer(this, HALF, VARIANT);
    }

    public enum Variant implements IStringSerializable {
        DEFAULT;

        @Override
        public @NotNull String getName() {
            return "default";
        }
    }
}
