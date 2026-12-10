package ae2.client.gui.starmap;

import ae2.api.stacks.GenericStack;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.me.items.GuiSetProcessingPatternAmount;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.widgets.AETextField;
import ae2.container.implementations.ContainerPatternModifier;
import ae2.container.slot.FakeSlot;
import ae2.container.slot.FakeSlotFilterSupport;
import ae2.core.definitions.AEBlocks;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.localization.Tooltips;
import ae2.integration.Integrations;
import ae2.text.TextComponentItemStack;
import com.google.common.primitives.Longs;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.awt.Rectangle;
import java.util.List;
import java.util.function.Consumer;

final class StarmapModifierPanel {
    private static final GuiText[] MODES = {GuiText.PatternModifierMultiply, GuiText.PatternModifierReplace,
        GuiText.PatternModifierPatternMode, GuiText.PatternModifierClone};
    private static final Rectangle MATCH_AMOUNT = new Rectangle(170, 45, 69, 17);
    private static final Blitter REPLACE_ROW = Blitter.texture("guis/pattern_editor_3.png").src(4, 24, 76, 24);
    private static final Blitter INVENTORY = Blitter.texture("guis/pattern_editor_3.png").src(7, 127, 162, 76);
    final StarmapInventoryPanel backpack;
    private final Consumer<NBTTagCompound> submit;
    private final Rectangle bounds = new Rectangle();
    private final ObjectArrayList<Button> buttons = new ObjectArrayList<>();
    private final GuiStarmap screen;
    private final FakeSlot[] replaceSlots;
    private final AETextField amount;
    StarmapChart chart;
    private boolean divide;
    private boolean matchAmount;
    private int mode;
    private String action = "";
    private boolean enabled;
    private boolean open;
    private int[] pendingCopies;
    private int pendingCopyCount;

    StarmapModifierPanel(GuiStarmap screen, StarmapChart chart, GuiStyle style, Consumer<NBTTagCompound> submit) {
        this.screen = screen;
        this.chart = chart;
        var menu = screen.getContainer();
        replaceSlots = new FakeSlot[]{
            (FakeSlot) menu.getSlots(ContainerPatternModifier.PATTERN_MODIFIER_REPLACE_TARGET).getFirst(),
            (FakeSlot) menu.getSlots(ContainerPatternModifier.PATTERN_MODIFIER_REPLACE_WITH).getFirst()
        };
        for (int i = 0; i < replaceSlots.length; i++) {
            replaceSlots[i].xPos = 89 + 54 * i;
            replaceSlots[i].yPos = 46;
        }
        backpack = new StarmapInventoryPanel(menu, menu.getPlayerInventory());
        amount = new AETextField(style, Minecraft.getMinecraft().fontRenderer, 0, 0, 126, 12);
        amount.setMaxStringLength(19);
        amount.setValidator(value -> value != null && value.chars().allMatch(c -> c >= '0' && c <= '9'));
        this.submit = submit;
    }

    boolean isOpen() {
        return open;
    }

    void close() {
        blur();
        open = false;
        pendingCopies = null;
    }

    void blur() {
        if (amount.isFocused()) amount.setFocused(false);
    }

    boolean typing() {
        return open && amount.isFocused();
    }

    void tick() {
        amount.updateCursorCounter();
    }

    boolean key(char typed, int key) {
        if (!open) return false;
        if (!typing()) return false;
        if (key == Keyboard.KEY_ESCAPE || key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER) blur();
        else amount.textboxKeyTyped(typed, key);
        return true;
    }

    void open() {
        open = true;
        amount.setText("2");
        divide = false;
        matchAmount = false;
        for (var slot : replaceSlots) slot.setFilterTo(ItemStack.EMPTY);
        selectMode(0);
    }

    Rectangle bounds() {
        return bounds;
    }

    void layout(int width, int height) {
        int h = mode == 1 ? 177 : 112;
        bounds.setBounds((width - 246) / 2, (height - h) / 2, 246, h);
        amount.move(bounds.x + 41, bounds.y + 52);
        backpack.layoutGrid(bounds.x + 42, bounds.y + 69);
    }

    private void selectMode(int i) {
        pendingCopies = null;
        mode = i;
        action = switch (i) {
            case 0 -> divide ? "divide" : "multiply";
            case 1 -> "replace";
            case 3 -> "clone";
            default -> "";
        };
        blur();
        rebuild();
    }

    private void rebuild() {
        buttons.clear();
        for (int i = 0; i < MODES.length; i++) {
            int page = i;
            button(7 + 58 * i, 21, 57, MODES[i].getLocal(), () -> selectMode(page), mode == i);
        }
        if (mode == 0) {
            button(12, 49, 22, divide ? "÷" : "×", () -> {
                divide = !divide;
                choose(divide ? "divide" : "multiply", false);
            }, false);
            button(178, 49, 61, GuiText.PatternModifierClear.getLocal(), () -> choose("clear", false), action.equals("clear"));
        } else if (mode == 1) {
            button(MATCH_AMOUNT.x, MATCH_AMOUNT.y, MATCH_AMOUNT.width, GuiText.PatternModifierMatchAmount.getLocal(), () -> {
                matchAmount = !matchAmount;
                rebuild();
            }, matchAmount);
        } else if (mode == 2) {
            propertyButtons(44, "substitute");
            propertyButtons(63, "fluid");
        }
    }

    private void button(int x, int y, int width, String label, Runnable click, boolean selected) {
        buttons.add(new Button(new Rectangle(x, y, width, 17), label, click, selected));
    }

    private void choose(String operation, boolean value) {
        action = operation;
        enabled = value;
        rebuild();
    }

    private void propertyButtons(int y, String op) {
        button(126, y, 54, GuiText.PatternModifierEnable.getLocal(), () -> choose(op, true), op.equals(action) && enabled);
        button(183, y, 56, GuiText.PatternModifierDisable.getLocal(), () -> choose(op, false), op.equals(action) && !enabled);
    }

    private boolean canApply() {
        if (chart.selectionSize() == 0 || action.isEmpty()) return false;
        if (mode == 1) return !replaceSlots[0].getRawStack().isEmpty();
        if (mode != 0 || action.equals("clear")) return true;
        var factor = Longs.tryParse(amount.getText());
        return factor != null && factor > 0;
    }

    void draw(int mx, int my) {
        invalidateCopyConfirmation();
        var mc = Minecraft.getMinecraft();
        int x = bounds.x, y = bounds.y;
        StarmapPanelPaint.frame(x, y, bounds.width, bounds.height);
        mc.fontRenderer.drawString(GuiText.PatternModifier.getLocal(Integer.toString(chart.selectionSize())), x + 8, y + 7, 0x404040);
        for (var b : buttons) {
            var r = b.bounds;
            StarmapPanelPaint.button(b.label, x + r.x, y + r.y, r.width, r.height, true,
                b.selected || r.contains(mx - x, my - y));
        }
        if (mode == 0) {
            amount.drawTextBox();
        } else if (mode == 1) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(x, y, 0);
            REPLACE_ROW.dest(85, 42).blit();
            INVENTORY.dest(42, 69).blit();
            for (var slot : replaceSlots) {
                screen.drawEditorSlot(slot, AEBaseGui.isMouseOverSlotR(slot, mx - x, my - y));
            }
            GlStateManager.popMatrix();
            backpack.draw(mx, my, false);
        } else if (mode == 2) {
            mc.fontRenderer.drawString(GuiText.PatternModifierSubstitute.getLocal(), x + 8, y + 48, 0x404040);
            mc.fontRenderer.drawString(GuiText.PatternModifierFluidSubstitute.getLocal(), x + 8, y + 67, 0x404040);
        } else if (mode == 3) {
            String text = pendingCopies == null ? I18n.format("gui.ae2.starmap.controls.cloneHint")
                : I18n.format("gui.ae2.starmap.controls.confirmManyCopies", pendingCopyCount);
            mc.fontRenderer.drawSplitString(text, x + 8, y + 48, bounds.width - 16, pendingCopies == null ? 0x404040 : 0xcc2222);
        }
        int by = y + bounds.height - 24;
        StarmapPanelPaint.button(I18n.format("gui.cancel"), x + 100, by, 64, 17, true, new Rectangle(x + 100, by, 64, 17).contains(mx, my));
        StarmapPanelPaint.button(I18n.format(pendingCopies == null ? "gui.ae2.starmap.controls.confirm"
            : "gui.ae2.starmap.controls.confirmCopy"), x + 167, by, 72, 17, canApply(), new Rectangle(x + 167, by, 72, 17).contains(mx, my));
    }

    @Nullable GenericStack ingredientAt(int mx, int my) {
        if (!replacing()) return null;
        var mark = markAt(mx, my);
        return mark == null ? backpack.ingredient(mx, my) : GenericStack.fromItemStack(mark.getRawStack());
    }

    Rectangle ingredientBounds(int index) {
        var slot = replaceSlots[index];
        return new Rectangle(bounds.x + slot.xPos - 1, bounds.y + slot.yPos - 1, 18, 18);
    }

    @Nullable FakeSlot markAt(int x, int y) {
        if (replacing()) {
            for (int i = 0; i < replaceSlots.length; i++)
                if (ingredientBounds(i).contains(x, y)) return replaceSlots[i];
        }
        return null;
    }

    List<String> tooltip(int x, int y) {
        if (!replacing()) return ObjectLists.emptyList();
        if (MATCH_AMOUNT.contains(x - bounds.x, y - bounds.y)) {
            return ObjectLists.singleton((matchAmount ? GuiText.PatternModifierAmountOn : GuiText.PatternModifierAmountOff).getLocal());
        }
        var mark = markAt(x, y);
        if (mark == null) return backpack.tooltip(x, y);
        var carried = screen.getCarriedItem();
        if (carried.isEmpty() && screen.jeiEnabled() && Integrations.hei().getCurrentGhostIngredient() instanceof ItemStack dragged) {
            carried = dragged;
        }
        var emptying = FakeSlotFilterSupport.getEmptyingAction(mark, carried);
        var stack = GenericStack.fromItemStack(mark.getRawStack());
        var lines = new ObjectArrayList<String>();
        if (emptying != null) {
            for (var line : Tooltips.getEmptyingTooltip(ButtonToolTips.SetAction, carried, emptying))
                lines.add(line.getFormattedText());
        } else if (stack != null && carried.isEmpty()) {
            for (var line : GuiSetProcessingPatternAmount.amountTooltip(stack)) lines.add(line.getFormattedText());
        }
        return lines;
    }

    boolean replacing() {
        return open && mode == 1;
    }

    private void invalidateCopyConfirmation() {
        if (pendingCopies != null && !chart.selectionMatches(pendingCopies)) pendingCopies = null;
    }

    void click(int mx, int my, int mouse) {
        invalidateCopyConfirmation();
        int x = mx - bounds.x, y = my - bounds.y;
        if (mode == 0 && mouse == 0 && amount.isMouseOver(mx, my)) {
            amount.setFocused(true);
            amount.mouseClicked(mx, my, mouse);
            choose(divide ? "divide" : "multiply", false);
            return;
        }
        blur();
        if (mouse == 0) for (var b : buttons) {
            if (b.bounds.contains(x, y)) {
                b.click.run();
                return;
            }
        }
        if (mode == 1) {
            var mark = markAt(mx, my);
            if (mark != null) {
                if (mouse == 2) {
                    GuiSetProcessingPatternAmount.openForSlot(screen, mark,
                        TextComponentItemStack.of(AEBlocks.PATTERN_STARMAP_DISPATCHER.stack()));
                } else if (mouse == 0 || mouse == 1) {
                    screen.clickModifierSlot(mark, mouse);
                }
                return;
            }
            if (y >= 69 && y < 145 && backpack.click(mx, my, mouse)) return;
        }
        if (mouse != 0 || y < bounds.height - 24 || y >= bounds.height - 7) return;
        if (x >= 100 && x < 164) close();
        if (x < 167 || x >= 239 || !canApply()) return;
        var rows = chart.selectedIds();
        if (action.equals("clone") && pendingCopies == null) {
            int copies = chart.selectedPatternCount();
            if (copies > 200) {
                pendingCopies = rows;
                pendingCopyCount = copies;
                return;
            }
        }
        var args = new NBTTagCompound();
        args.setIntArray("rows", rows);
        args.setString("operation", action);
        if (mode == 0 && !action.equals("clear")) args.setLong("factor", Long.parseLong(amount.getText()));
        if (mode == 1) args.setBoolean("matchAmount", matchAmount);
        args.setBoolean("enabled", enabled);
        submit.accept(args);
        close();
    }

    private record Button(Rectangle bounds, String label, Runnable click, boolean selected) {
    }
}
