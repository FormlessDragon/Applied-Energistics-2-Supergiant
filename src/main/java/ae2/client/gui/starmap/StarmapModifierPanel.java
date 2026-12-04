package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.AEItemKey;
import ae2.core.localization.GuiText;
import ae2.client.gui.Icon;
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
    private final AEItemKey[] ingredients = new AEItemKey[2];
    private int mode, picking = -1;
    private String action = "";
    private int factor;
    private boolean enabled;
    private boolean open;

    private record Button(Rectangle bounds, String label, Runnable click, boolean selected) {}

    StarmapModifierPanel(StarmapChart chart, Consumer<NBTTagCompound> submit) {
        this.chart = chart;
        this.submit = submit;
    }

    boolean isOpen() { return open; }
    void close() { open = false; picking = -1; }
    void open() {
        open = true;
        ingredients[0] = ingredients[1] = null;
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
        return chart.selectionSize() > 0 && !action.isEmpty() && (mode != 1 || ingredients[0] != null);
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
            for (int i = 0; i < 2; i++) {
                var r = ingredientBounds(i);
                if (picking == i) StarmapChromeSkin.field(r, true);
                StarmapPanelPaint.icon(Icon.SLOT_BACKGROUND, r.x + 1, r.y + 1, 18, 18);
                if (ingredients[i] != null) AEKeyRendering.drawInGui(mc, r.x + 2, r.y + 2, ingredients[i]);
            }
            mc.fontRenderer.drawString("→", x + 120, y + 48, 0x404040);
            mc.fontRenderer.drawString(I18n.format("gui.ae2.starmap.controls.pickItems"), x + 8, y + 69, 0x404040);
            for (int i = 0; i < 36; i++) {
                int sx = x + 42 + i % 9 * 18, sy = y + 83 + i / 9 * 18;
                StarmapPanelPaint.icon(Icon.SLOT_BACKGROUND, sx, sy, 18, 18);
                var key = AEItemKey.of(mc.player.inventory.getStackInSlot((i + 9) % 36));
                if (key != null) AEKeyRendering.drawInGui(mc, sx + 1, sy + 1, key);
            }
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
        for (int i = 0; i < 2; i++) if (ingredientBounds(i).contains(mx, my)) return ingredients[i];
        int x = mx - bounds.x - 42, y = my - bounds.y - 83;
        if (x < 0 || x >= 162 || y < 0 || y >= 72) return null;
        return AEItemKey.of(Minecraft.getMinecraft().player.inventory.getStackInSlot((y / 18 * 9 + x / 18 + 9) % 36));
    }

    Rectangle ingredientBounds(int slot) {
        return new Rectangle(bounds.x + 85 + slot * 57, bounds.y + 41, 20, 20);
    }

    void ghost(int x, int y, AEItemKey key) {
        if (!open || mode != 1) return;
        for (int i = 0; i < 2; i++) if (ingredientBounds(i).contains(x, y)) ingredients[i] = key;
    }

    boolean replacing() { return open && mode == 1; }

    boolean pick(@Nullable AEItemKey key) {
        if (!replacing() || picking < 0 || key == null) return false;
        ingredients[picking] = key;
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
                if (mouse == 1) ingredients[i] = null;
                picking = mouse == 0 ? i : -1;
                return;
            }
            if (mouse == 0 && x >= 42 && x < 204 && y >= 83 && y < 155) {
                int slot = ((y - 83) / 18 * 9 + (x - 42) / 18 + 9) % 36;
                pick(AEItemKey.of(Minecraft.getMinecraft().player.inventory.getStackInSlot(slot)));
            }
        }
        if (mouse != 0 || y < bounds.height - 24 || y >= bounds.height - 7) return;
        if (x >= 100 && x < 164) close();
        if (x < 167 || x >= 239 || !canApply()) return;
        var args = new NBTTagCompound();
        args.setIntArray("rows", chart.selectedIds());
        args.setString("operation", action);
        args.setInteger("factor", factor);
        args.setBoolean("enabled", enabled);
        if (ingredients[0] != null) args.setTag("from", ingredients[0].toTag());
        if (ingredients[1] != null) args.setTag("to", ingredients[1].toTag());
        submit.accept(args);
        close();
    }
}
