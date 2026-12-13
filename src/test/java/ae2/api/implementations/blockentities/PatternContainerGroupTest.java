package ae2.api.implementations.blockentities;

import ae2.api.stacks.AEItemKey;
import ae2.core.localization.GuiText;
import ae2.text.TextComponentItemStack;
import ae2.text.TextComponents;
import io.netty.buffer.Unpooled;
import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketBuffer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.world.IWorldNameable;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PatternContainerGroupTest {

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void compactConstructorReplacesNullNameWithIconDisplayName() {
        var icon = AEItemKey.of(Items.IRON_INGOT);
        assertNotNull(icon);

        var group = new PatternContainerGroup(icon, null, null);

        assertNotNull(group.name());
        assertEquals(icon.getDisplayName(), group.name());
        assertTrue(group.tooltip().isEmpty());
    }

    @Test
    void compactConstructorReplacesNullNameWithoutIconWithNothing() {
        var group = new PatternContainerGroup(null, null, null);

        assertNotNull(group.name());
        assertEquals(GuiText.Nothing.text(), group.name());
        assertTrue(group.tooltip().isEmpty());
    }

    @Test
    void resolveTileEntityNameFallsBackToTargetItemWhenDisplayNameIsNull() {
        var target = new NullDisplayNameTileEntity(Blocks.FURNACE, true, null);
        var stack = new ItemStack(Items.IRON_INGOT);

        ITextComponent resolved = PatternContainerGroup.resolveTileEntityName(target, stack);

        assertNotNull(resolved);
        assertInstanceOf(TextComponentItemStack.class, resolved);
        assertEquals(TextComponentItemStack.of(stack), resolved);
    }

    @Test
    void resolveTileEntityNameFallsBackToBlockTranslationWhenStackEmptyAndDisplayNameIsNull() {
        var target = new NullDisplayNameTileEntity(Blocks.FURNACE, true, null);

        ITextComponent resolved = PatternContainerGroup.resolveTileEntityName(target, ItemStack.EMPTY);

        assertNotNull(resolved);
        assertEquals(new TextComponentTranslation(Blocks.FURNACE.getTranslationKey() + ".name"), resolved);
    }

    @Test
    void resolveTileEntityNamePreservesNonNullCustomDisplayName() {
        var target = new NullDisplayNameTileEntity(Blocks.FURNACE, true, new TextComponentString("Custom Machine"));

        ITextComponent resolved = PatternContainerGroup.resolveTileEntityName(target, new ItemStack(Items.IRON_INGOT));

        assertEquals(new TextComponentString("Custom Machine"), resolved);
    }

    @Test
    void readFromPacketNormalizesNullNameAndSkipsNullTooltipLines() {
        var icon = AEItemKey.of(Items.IRON_INGOT);
        assertNotNull(icon);

        var buffer = new PacketBuffer(Unpooled.buffer());
        buffer.writeBoolean(true);
        icon.writeToPacket(buffer);
        TextComponents.writeToPacket(buffer, null);
        buffer.writeVarInt(2);
        TextComponents.writeToPacket(buffer, null);
        TextComponents.writeToPacket(buffer, new TextComponentString("detail"));

        var decoded = PatternContainerGroup.readFromPacket(buffer);

        assertNotNull(decoded.name());
        assertEquals(icon.getDisplayName(), decoded.name());
        assertEquals(List.of(new TextComponentString("detail")), decoded.tooltip());
    }

    private static final class NullDisplayNameTileEntity extends TileEntity implements IWorldNameable {
        private final Block block;
        private final boolean customName;
        @Nullable
        private final ITextComponent displayName;

        private NullDisplayNameTileEntity(Block block, boolean customName, @Nullable ITextComponent displayName) {
            this.block = block;
            this.customName = customName;
            this.displayName = displayName;
        }

        @Override
        public Block getBlockType() {
            return this.block;
        }

        @Override
        public String getName() {
            return "test.tile";
        }

        @Override
        public boolean hasCustomName() {
            return this.customName;
        }

        @Override
        public ITextComponent getDisplayName() {
            return this.displayName;
        }
    }
}
