package ae2.client;

import ae2.api.implementations.items.WirelessTerminalApi;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AmountFormat;
import ae2.api.stacks.GenericStack;
import ae2.client.gui.me.common.GuiMEStorage;
import ae2.client.gui.me.common.RepoSlot;
import ae2.container.me.common.ContainerMEStorage;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.common.IClientRepo;
import ae2.core.AEConfig;
import ae2.core.localization.GuiText;
import ae2.core.network.InitNetwork;
import ae2.core.network.clientbound.NetworkAmountResultPacket;
import ae2.core.network.serverbound.NetworkAmountQueryPacket;
import ae2.integration.Integrations;
import ae2.integration.modules.baubles.BaublesIntegration;
import ae2.integration.modules.hei.GenericIngredientHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.event.entity.player.ItemTooltipEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.WeakHashMap;

@SideOnly(Side.CLIENT)
public class NetworkAmount {

    public static final NetworkAmount INSTANCE = new NetworkAmount();

    private static final int REFRESH_TICKS = 20;

    private static final int IDLE_TICKS = 40;
    private static final int SCAN_TICKS = 20;
    // Keep the cache weak. A query must not retain its own key through its value.
    private static final WeakHashMap<AEKey, Query> QUERIES = new WeakHashMap<>();
    private static final WeakHashMap<AEKey, AEKey> FALLBACK = new WeakHashMap<>();
    private static long inventoryTerminals;
    private static long baubleTerminals;
    private static int clientTicks;
    private static int scanCountdown = SCAN_TICKS;

    private NetworkAmount() {
    }

    private static final class Query {
        long amount = NetworkAmountResultPacket.NO_ANSWER;
        int refreshAt;
        boolean answered;
        boolean craftable;
    }

    public static void tick() {
        clientTicks++;
        if (--scanCountdown <= 0) {
            scanCountdown = SCAN_TICKS;
            scanWirelessTerminals(Minecraft.getMinecraft().player);
        }
    }

    public static void clear() {
        QUERIES.clear();
        FALLBACK.clear();
        scanCountdown = 0;
    }

    public static long knownAmount(AEKey what) {
        var query = QUERIES.get(sent(what));
        return query == null ? NetworkAmountResultPacket.NO_ANSWER : query.amount;
    }

    public static boolean knownCraftable(AEKey what) {
        var query = QUERIES.get(sent(what));
        return query != null && query.craftable;
    }

    public static boolean isQueryPending(AEKey what) {
        if (!hasWirelessTerminal()) return false;
        var query = QUERIES.get(sent(what));
        return query == null || !query.answered && query.refreshAt >= 0;
    }

    public static void requestAmount(AEKey what) {
        if (hasWirelessTerminal()) request(what);
    }

    private static Query request(AEKey what) {
        AEKey reduced = FALLBACK.get(what);
        boolean useNBT = reduced == null;
        AEKey sent = useNBT ? what : reduced;
        var query = QUERIES.computeIfAbsent(sent, _ -> new Query());
        if (query.refreshAt < 0 || clientTicks < query.refreshAt) return query;
        if (!NetworkAmountQueryPacket.fitsInPacket(sent, useNBT)) {
            if (useNBT) reduced = what.withoutExMsg();
            if (!useNBT || !NetworkAmountQueryPacket.fitsInPacket(reduced, false)) {
                query.refreshAt = -1;
                return query;
            }

            FALLBACK.put(what, reduced);
            sent = reduced;
            useNBT = false;
            query = QUERIES.computeIfAbsent(sent, _ -> new Query());
        }
        query.refreshAt = clientTicks + REFRESH_TICKS;
        InitNetwork.sendToServer(new NetworkAmountQueryPacket(sent, inventoryTerminals, baubleTerminals, useNBT));
        return query;
    }

    private static AEKey sent(AEKey what) {
        return FALLBACK.getOrDefault(what, what);
    }

    public static void acceptAmountResult(AEKey what, long amount, boolean craftable) {
        var query = QUERIES.computeIfAbsent(what, _ -> new Query());
        query.amount = amount;
        query.craftable = craftable;
        query.answered = true;
        query.refreshAt = clientTicks + (amount == NetworkAmountResultPacket.NO_ANSWER ? IDLE_TICKS : REFRESH_TICKS);
        if (amount == NetworkAmountResultPacket.NO_ANSWER) {
            scanCountdown = 0;
        }
        Integrations.hei().refreshRecipeTransferLayouts();
    }

    public static void appendTooltipLine(@Nullable Object ingredient, List<String> tooltip) {
        if (!AEConfig.instance().isShowAmountsInNetwork()) {
            return;
        }

        if (GenericIngredientHelper.hasItemStackTooltip(ingredient)) {
            return;
        }

        appendLine(tooltip, toStack(ingredient));
    }

    private static void appendLine(List<String> tooltip, @Nullable GenericStack stack) {
        if (stack == null) {
            return;
        }

        AEKey what = stack.what();
        if (resolveFromOpenTerminal(tooltip, what)) {
            return;
        }

        if (!hasWirelessTerminal()) {
            return;
        }

        var query = request(what);
        if (query.refreshAt < 0) {
            tooltip.add(TextFormatting.RED + GuiText.AmountsInNetworkFailed.getLocal());
            return;
        }

        if (query.answered) {
            long amount = query.amount;
            if (amount == NetworkAmountResultPacket.NO_ANSWER) {
                return;
            }
            if (FALLBACK.containsKey(what)) {
                tooltip.add(TextFormatting.GREEN + GuiText.AmountsInNetworkIgnoringNBT.getLocal(
                    what.formatAmount(amount, AmountFormat.FULL)));
            } else {
                appendLine(tooltip, what, amount);
            }
        } else {
            tooltip.add(TextFormatting.GRAY + GuiText.AmountsInNetworkQuerying.getLocal());
        }
    }

    private static boolean resolveFromOpenTerminal(List<String> tooltip, AEKey what) {
        var minecraft = Minecraft.getMinecraft();
        if (minecraft.player == null || !(minecraft.player.openContainer instanceof ContainerMEStorage container)) {
            return false;
        }

        if (minecraft.currentScreen instanceof GuiMEStorage<?> guiME && guiME.getSlotUnderMouse() instanceof RepoSlot) {
            return true;
        }

        IClientRepo repo = container.getClientRepo();
        if (repo == null) {
            return false;
        }

        GridInventoryEntry entry = repo.getByKey(what);
        appendLine(tooltip, what, entry != null ? entry.storedAmount() : 0);
        return true;
    }

    private static void appendLine(List<String> tooltip, AEKey what, long amount) {
        tooltip.add(TextFormatting.GREEN + GuiText.AmountsInNetwork.getLocal(what.formatAmount(amount, AmountFormat.FULL)));
    }

    private static boolean hasWirelessTerminal() {
        return inventoryTerminals != 0 || baubleTerminals != 0;
    }

    private static void scanWirelessTerminals(EntityPlayer player) {
        if (player == null) {
            return;
        }

        long inventory = scanTerminals(player, player.inventory.getSizeInventory(), false);
        long baubles = scanTerminals(player, BaublesIntegration.getSlots(player), true);
        if (inventory != inventoryTerminals || baubles != baubleTerminals) {
            QUERIES.clear();
        }

        inventoryTerminals = inventory;
        baubleTerminals = baubles;
    }

    public static boolean refreshWirelessTerminals(EntityPlayer player) {
        scanWirelessTerminals(player);
        return hasWirelessTerminal();
    }

    private static long scanTerminals(EntityPlayer player, int slots, boolean isBaubleSlot) {
        long terminals = 0;
        for (int slot = 0, limit = Math.min(slots, Long.SIZE); slot < limit; slot++) {
            ItemStack stack = isBaubleSlot
                ? BaublesIntegration.getStackInSlot(player, slot)
                : player.inventory.getStackInSlot(slot);
            if (WirelessTerminalApi.ofStack(stack) != null) {
                terminals |= 1L << slot;
            }
        }
        return terminals;
    }

    private static GenericStack toStack(@Nullable Object ingredient) {
        if (ingredient == null) {
            return null;
        }

        if (ingredient instanceof ItemStack itemStack) {
            GenericStack wrapped = GenericStack.unwrapItemStack(itemStack);
            if (wrapped != null) {
                return wrapped;
            }

            return GenericStack.fromItemStack(itemStack);
        }

        return Integrations.hei().ingredientToStack(ingredient);
    }

    @SubscribeEvent
    public void addNetworkAmountTooltip(ItemTooltipEvent event) {
        if (!AEConfig.instance().isShowAmountsInNetwork()) {
            return;
        }
        var stack = toStack(event.getItemStack());
        if (stack == null) stack = toStack(Integrations.hei().getHoveredInBookmark());
        appendLine(event.getToolTip(), stack);
    }
}
