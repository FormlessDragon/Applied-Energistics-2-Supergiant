package ae2.integration.modules.hei;

import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.init.Biomes;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.WorldType;
import net.minecraft.world.biome.Biome;
import net.minecraftforge.fluids.Fluid;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.NotNull;
import org.lwjgl.opengl.GL11;

public final class FluidBlockDrawable {
    private static final int SIZE = 16;
    private static final float ANGLE = 36.0F;
    private static final float ROTATION = 45.0F;

    public FluidBlockDrawable() {
    }

    public static void draw(Fluid fluid, int x, int y) {
        var block = fluid.getBlock();
        if (block == null) {
            return;
        }
        var world = new FluidBlockAccess(block.getDefaultState());
        var minecraft = Minecraft.getMinecraft();

        GlStateManager.pushMatrix();
        try {
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.enableTexture2D();
            minecraft.getTextureManager().bindTexture(TextureMap.LOCATION_BLOCKS_TEXTURE);
            GlStateManager.enableAlpha();
            GlStateManager.enableBlend();
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            GlStateManager.disableLighting();
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.clear(GL11.GL_DEPTH_BUFFER_BIT);
            GlStateManager.disableCull();

            GlStateManager.translate(x + SIZE / 2.0F, y + SIZE / 2.0F, 0.0F);
            GlStateManager.scale(SIZE, SIZE, SIZE);
            GlStateManager.scale(1.0F, 1.0F, -1.0F);
            GlStateManager.rotate(-180.0F, 0.0F, 1.0F, 0.0F);
            GlStateManager.rotate(180.0F, 0.0F, 0.0F, 1.0F);
            GlStateManager.rotate(ANGLE, 1.0F, 0.0F, 0.0F);
            GlStateManager.rotate(ROTATION, 0.0F, 1.0F, 0.0F);
            GlStateManager.translate(-0.5F, -0.5F, -0.5F);

            Tessellator tessellator = Tessellator.getInstance();
            BufferBuilder buffer = tessellator.getBuffer();
            buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
            world.render(minecraft.getBlockRendererDispatcher(), buffer);
            tessellator.draw();
        } finally {
            GlStateManager.popMatrix();
            GlStateManager.enableTexture2D();
            GlStateManager.enableAlpha();
            GlStateManager.enableBlend();
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            GlStateManager.disableLighting();
            GlStateManager.disableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.enableCull();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    record FluidBlockAccess(IBlockState fluidState) implements IBlockAccess {
        void render(BlockRendererDispatcher dispatcher, BufferBuilder buffer) {
            dispatcher.renderBlock(fluidState, BlockPos.ORIGIN, this, buffer);
        }

        @Nullable
        @Override
        public TileEntity getTileEntity(@NotNull BlockPos pos) {
            return null;
        }

        @Override
        public int getCombinedLight(@NotNull BlockPos pos, int lightValue) {
            return 0xF000F0;
        }

        @Override
        public @NotNull IBlockState getBlockState(@NotNull BlockPos pos) {
            return BlockPos.ORIGIN.equals(pos) ? fluidState : Blocks.AIR.getDefaultState();
        }

        @Override
        public boolean isAirBlock(@NotNull BlockPos pos) {
            return !BlockPos.ORIGIN.equals(pos);
        }

        @Override
        public @NotNull Biome getBiome(@NotNull BlockPos pos) {
            return Biomes.PLAINS;
        }

        @Override
        public int getStrongPower(@NotNull BlockPos pos, @NotNull EnumFacing direction) {
            return 0;
        }

        @Override
        public @NotNull WorldType getWorldType() {
            return WorldType.DEFAULT;
        }

        @Override
        public boolean isSideSolid(@NotNull BlockPos pos, @NotNull EnumFacing side, boolean defaultValue) {
            return false;
        }
    }
}
