package ae2.integration.modules.hei;

import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockFluidRenderer;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelRotation;
import net.minecraft.client.renderer.color.BlockColors;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.init.Bootstrap;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.client.model.ModelFluid;
import net.minecraftforge.fluids.BlockFluidBase;
import net.minecraftforge.fluids.BlockFluidClassic;
import net.minecraftforge.fluids.BlockFluidFinite;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.opengl.GL11;
import sun.misc.Unsafe;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FluidBlockDrawableTest {
    private static BlockRendererDispatcher dispatcher;
    private static BlockFluidRenderer original;

    @BeforeAll
    static void bootstrap() throws ReflectiveOperationException {
        Bootstrap.register();
        // Only the renderer constructors need the client singleton to resolve atlas sprites.
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        var client = (Minecraft) ((Unsafe) field.get(null)).allocateInstance(Minecraft.class);
        var atlas = new TextureMap("textures");
        addSprite(atlas, FluidRegistry.WATER.getStill(), 0);
        addSprite(atlas, FluidRegistry.WATER.getFlowing(), 16);
        addSprite(atlas, FluidRegistry.LAVA.getStill(), 32);
        addSprite(atlas, FluidRegistry.LAVA.getFlowing(), 48);
        addSprite(atlas, new ResourceLocation("ae2", "still"), 64);
        addSprite(atlas, new ResourceLocation("ae2", "flow"), 80);
        var textures = Minecraft.class.getDeclaredField("textureMapBlocks");
        textures.setAccessible(true);
        textures.set(client, atlas);
        var instance = Minecraft.class.getDeclaredField("instance");
        instance.setAccessible(true);
        var previous = instance.get(null);
        instance.set(null, client);
        try {
            var colors = BlockColors.init();
            original = new BlockFluidRenderer(colors);
            dispatcher = new BlockRendererDispatcher(null, colors) {
                @Override
                public IBakedModel getModelForState(IBlockState state) {
                    var fluid = ((BlockFluidBase) state.getBlock()).getFluid();
                    return new ModelFluid(fluid).bake(ModelRotation.X0_Y0, DefaultVertexFormats.BLOCK,
                        texture -> atlas.getAtlasSprite(texture.toString()));
                }
            };
        } finally {
            instance.set(null, previous);
        }
    }

    @Test
    void vanillaVerticesMatchOriginalRenderer() {
        checkVanilla(FluidRegistry.WATER);
        checkVanilla(FluidRegistry.LAVA);
    }

    private static void addSprite(TextureMap atlas, ResourceLocation texture, int x) {
        var sprite = new TextureAtlasSprite(texture.toString()) {
        };
        sprite.setIconWidth(16);
        sprite.setIconHeight(16);
        sprite.initSprite(128, 16, x, 0, false);
        atlas.mapUploadedSprites.put(texture.toString(), sprite);
    }

    private static void checkVanilla(Fluid fluid) {
        var state = fluid.getBlock().getDefaultState();
        var world = new FluidBlockDrawable.FluidBlockAccess(state);
        var expected = begin();
        original.renderFluid(world, state, BlockPos.ORIGIN, expected);
        expected.finishDrawing();
        var actual = render(world);
        assertEquals(expected.getByteBuffer(), actual.getByteBuffer());
    }

    @Test
    void forgeFluidBlocksRenderTheirModels() {
        var classic = register("ae2_icon_classic");
        var finite = register("ae2_icon_finite");
        var classicBlock = new BlockFluidClassic(classic, Material.WATER);
        var finiteBlock = new BlockFluidFinite(finite, Material.WATER);
        render(new FluidBlockDrawable.FluidBlockAccess(classicBlock.getDefaultState()));
        render(new FluidBlockDrawable.FluidBlockAccess(finiteBlock.getDefaultState()));
    }

    private static Fluid register(String name) {
        var fluid = new Fluid(name, new ResourceLocation("ae2", "still"), new ResourceLocation("ae2", "flow"));
        FluidRegistry.registerFluid(fluid);
        return fluid;
    }

    private static BufferBuilder begin() {
        var buffer = new BufferBuilder(4096);
        buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.BLOCK);
        return buffer;
    }

    private static BufferBuilder render(FluidBlockDrawable.FluidBlockAccess world) {
        var buffer = begin();
        world.render(dispatcher, buffer);
        buffer.finishDrawing();
        assertTrue(buffer.getVertexCount() >= 24);
        return buffer;
    }
}
