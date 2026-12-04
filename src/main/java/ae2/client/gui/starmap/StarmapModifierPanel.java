package ae2.client.gui.starmap;

import ae2.client.gui.AEBaseGui;
import ae2.client.gui.style.Blitter;
import ae2.container.slot.FakeSlot;
import ae2.util.inv.AppEngInternalInventory;
import net.minecraft.inventory.Slot;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.item.ItemStack;
import ae2.api.stacks.AEItemKey;
import ae2.core.localization.GuiText;
import ae2.helpers.patternmodifier.PatternModifierActions;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;
import net.minecraft.nbt.NBTTagCompound;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.function.Consumer;

final class StarmapModifierPanel {
    private static final GuiText[] MODES = {GuiText.PatternModifierMultiply, GuiText.PatternModifierReplace,
        GuiText.PatternModifierPatternMode, GuiText.PatternModifierClone};
    private final StarmapChart chart;
    private final Consumer<NBTTagCompound> submit;
    private final Rectangle bounds = new Rectangle();
    private final ObjectArrayList<Button> buttons = new ObjectArrayList<>();
    private static final Blitter REPLACE_ROW = Blitter.texture("guis/pattern_editor_3.png").src(4, 24, 76, 24);
    private static final Blitter INVENTORY = Blitter.texture("guis/pattern_editor_3.png").src(7, 127, 162, 76);
    private final GuiStarmap screen;
    private final AppEngInternalInventory ingredients = new AppEngInternalInventory(2);
    private final FakeSlot[] replaceSlots = {new FakeSlot(ingredients, 0, 89, 46), new FakeSlot(ingredients, 1, 143, 46)};
    private final Slot[] inventorySlots = new Slot[36];
    private int mode, picking = -1;
    private String action = "";
    private int factor;
    private boolean enabled;
    private boolean open;

    private record Button(Rectangle bounds, String label, Runnable click, boolean selected) {}

    StarmapModifierPanel(GuiStarmap screen, StarmapChart chart, Consumer<NBTTagCompound> submit) {
        this.screen = screen;
        this.chart = chart;
        var inventory = Minecraft.getMinecraft().player.inventory;
        for (int i = 0; i < inventorySlots.length; i++) {
            inventorySlots[i] = new Slot(inventory, (i + 9) % 36, 43 + i % 9 * 18, 84 + i / 9 * 18 + (i >= 27 ? 4 : 0));
        }
        this.submit = submit;
    }

    boolean isOpen() { return open; }
    void close() { open = false; picking = -1; }
    void open() {
        open = true;
        ingredients.clear();
        selectMode(0);
    }

    Rectangle bounds() { return bounds; }

    void layout(int width, int height) {
        int h = mode == 1 ? 191 : 112;
        bounds.setBounds((width - 246) / 2, (height - h) / 2, 246, h);
    }

    private void selectMode(int i) {
        mode = i;
        action = i == 1 ? "replace" : i == 3 ? "clone" : "";
        picking = -1;
        rebuild();
    }

    private void rebuild() {
        buttons.clear();
        for (int i = 0; i < MODES.length; i++) {
            int page = i;
            button(7 + 58 * i, 21, 57, MODES[i].getLocal(), () -> selectMode(page), mode == i);
        }
        if (mode == 0) {
            for (int i = 0; i < PatternModifierActions.STANDALONE_FACTORS.length; i++) {
                int value = PatternModifierActions.STANDALONE_FACTORS[i];
                amountButton(7 + 42 * i, 44, value, false);
                amountButton(7 + 42 * i, 63, value, true);
            }
            button(178, 44, 61, GuiText.PatternModifierClear.getLocal(), () -> choose("clear", 0, false), action.equals("clear"));
        } else if (mode == 2) {
            propertyButtons(44, "substitute");
            propertyButtons(63, "fluid");
        }
    }

    private void button(int x, int y, int width, String label, Runnable click, boolean selected) {
        buttons.add(new Button(new Rectangle(x, y, width, 17), label, click, selected));
    }

    private void choose(String operation, int number, boolean value) {
        action = operation;
        factor = number;
        enabled = value;
        rebuild();
    }

    private void amountButton(int x, int y, int value, boolean divide) {
        String op = divide ? "divide" : "multiply";
        button(x, y, 40, (divide ? "÷" : "×") + value, () -> choose(op, value, false), op.equals(action) && factor == value);
    }

    private void propertyButtons(int y, String op) {
        button(126, y, 54, GuiText.PatternModifierEnable.getLocal(), () -> choose(op, 0, true), op.equals(action) && enabled);
        button(183, y, 56, GuiText.PatternModifierDisable.getLocal(), () -> choose(op, 0, false), op.equals(action) && !enabled);
    }

    private boolean canApply() {
        return chart.selectionSize() > 0 && !action.isEmpty() && (mode != 1 || !ingredients.getStackInSlot(0).isEmpty());
    }

    void draw(int mx, int my) {
        var mc = Minecraft.getMinecraft();
        int x = bounds.x, y = bounds.y;
        StarmapPanelPaint.frame(x, y, bounds.width, bounds.height);
        mc.fontRenderer.drawString(GuiText.PatternModifier.getLocal(Integer.toString(chart.selectionSize())), x + 8, y + 7, 0x404040);
        for (var b : buttons) {
            var r = b.bounds;
            StarmapPanelPaint.button(b.label, x + r.x, y + r.y, r.width, r.height, true,
                b.selected || r.contains(mx - x, my - y));
        }
        if (mode == 1) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(x, y, 0);
            REPLACE_ROW.dest(85, 42).blit();
            INVENTORY.dest(42, 83).blit();
            for (int i = 0; i < replaceSlots.length; i++) {
                var slot = replaceSlots[i];
                screen.drawEditorSlot(slot, i == picking || AEBaseGui.isMouseOverSlot(slot, mx - x, my - y));
            }
            for (var slot : inventorySlots) screen.drawEditorSlot(slot, AEBaseGui.isMouseOverSlot(slot, mx - x, my - y));
            GlStateManager.popMatrix();
            String hint = picking < 0 ? "pickItems" : picking == 0 ? "pickOriginal" : "pickReplacement";
            mc.fontRenderer.drawString(I18n.format("gui.ae2.starmap.controls." + hint), x + 8, y + 69, 0x404040);
        } else if (mode == 2) {
            mc.fontRenderer.drawString(GuiText.PatternModifierSubstitute.getLocal(), x + 8, y + 48, 0x404040);
            mc.fontRenderer.drawString(GuiText.PatternModifierFluidSubstitute.getLocal(), x + 8, y + 67, 0x404040);
        } else if (mode == 3) {
            mc.fontRenderer.drawSplitString(I18n.format("gui.ae2.starmap.controls.cloneHint"), x + 8, y + 48, bounds.width - 16, 0x404040);
        }
        int by = y + bounds.height - 24;
        StarmapPanelPaint.button(I18n.format("gui.cancel"), x + 100, by, 64, 17, true, new Rectangle(x + 100, by, 64, 17).contains(mx,my));
        StarmapPanelPaint.button(I18n.format("gui.done"), x + 167, by, 72, 17, canApply(), new Rectangle(x + 167, by, 72, 17).contains(mx,my));
    }

    @Nullable AEItemKey ingredientAt(int mx, int my) {
        if (!replacing()) return null;
        for (int i = 0; i < replaceSlots.length; i++) {
            if (ingredientBounds(i).contains(mx, my)) return AEItemKey.of(ingredients.getStackInSlot(i));
        }
        for (var slot : inventorySlots) {
            if (AEBaseGui.isMouseOverSlot(slot, mx - bounds.x, my - bounds.y)) return AEItemKey.of(slot.getStack());
        }
        return null;
    }

    Rectangle ingredientBounds(int index) {
        var slot = replaceSlots[index];
        return new Rectangle(bounds.x + slot.xPos - 1, bounds.y + slot.yPos - 1, 18, 18);
    }

    void ghost(int x, int y, AEItemKey key) {
        if (!open || mode != 1) return;
        for (int i = 0; i < 2; i++) if (ingredientBounds(i).contains(x, y)) replaceSlots[i].putStack(key.toStack(1));
    }

    boolean replacing() { return open && mode == 1; }

    boolean pick(@Nullable AEItemKey key) {
        if (!replacing() || picking < 0 || key == null) return false;
        replaceSlots[picking].putStack(key.toStack(1));
        picking = -1;
        return true;
    }

    void click(int mx, int my, int mouse) {
        int x = mx - bounds.x, y = my - bounds.y;
        if (mouse == 0) for (var b : buttons) {
            if (b.bounds.contains(x, y)) { b.click.run(); return; }
        }
        if (mode == 1) {
            for (int i = 0; i < 2; i++) {
                if (!ingredientBounds(i).contains(mx, my)) continue;
                if (mouse == 1) replaceSlots[i].putStack(ItemStack.EMPTY);
                picking = mouse == 0 ? i : -1;
                return;
            }
            if (mouse == 0) pick(ingredientAt(mx, my));
        }
        if (mouse != 0 || y < bounds.height - 24 || y >= bounds.height - 7) return;
        if (x >= 100 && x < 164) close();
        if (x < 167 || x >= 239 || !canApply()) return;
        var args = new NBTTagCompound();
        args.setIntArray("rows", chart.selectedIds());
        args.setString("operation", action);
        args.setInteger("factor", factor);
        args.setBoolean("enabled", enabled);
        if (!ingredients.getStackInSlot(0).isEmpty()) args.setTag("from", AEItemKey.of(ingredients.getStackInSlot(0)).toTag());
        if (!ingredients.getStackInSlot(1).isEmpty()) args.setTag("to", AEItemKey.of(ingredients.getStackInSlot(1)).toTag());
        submit.accept(args);
        close();
    }
}
