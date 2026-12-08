package ae2.client.commands;

import ae2.client.gui.style.GuiStyleReloader;
import ae2.core.AEConfig;
import ae2.core.localization.PlayerMessages;
import ae2.util.Platform;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.client.ClientCommandHandler;
import org.jetbrains.annotations.NotNull;

import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class ClientCommands {
    private static final List<String> DEBUG_COMMANDS = ObjectLists.singleton("highlight_gui_areas");
    private static final List<String> RELOAD_COMMANDS = ObjectLists.singleton("reload_screens");

    private ClientCommands() {
    }

    public static void register() {
        ClientCommandHandler.instance.registerCommand(new AE2ClientCommand());
    }

    private static final class AE2ClientCommand extends CommandBase {
        @Override
        public @NotNull String getName() {
            return "ae2client";
        }

        @Override
        public @NotNull String getUsage(@NotNull ICommandSender sender) {
            return "commands.ae2client.usage";
        }

        @Override
        public int getRequiredPermissionLevel() {
            return 0;
        }

        @Override
        public boolean checkPermission(@NotNull MinecraftServer server, @NotNull ICommandSender sender) {
            return true;
        }

        @Override
        public void execute(@NotNull MinecraftServer server, @NotNull ICommandSender sender, String[] args) throws CommandException {
            if (args.length != 1) {
                throw new WrongUsageException(getUsage(sender));
            }

            String action = args[0].toLowerCase(Locale.ROOT);
            if ("reload_screens".equals(action) && Platform.isDev()) {
                GuiStyleReloader.reloadAll(sender);
                return;
            }
            if ("highlight_gui_areas".equals(action) && AEConfig.instance().isDebugToolsEnabled()) {
                boolean enabled = !AEConfig.instance().isShowDebugGuiOverlays();
                AEConfig.instance().setShowDebugGuiOverlays(enabled);
                sender.sendMessage((enabled ? PlayerMessages.GuiOverlaysEnabled : PlayerMessages.GuiOverlaysDisabled).text());
                return;
            }

            throw new WrongUsageException(getUsage(sender));
        }

        @Override
        public @NotNull List<String> getTabCompletions(@NotNull MinecraftServer server, @NotNull ICommandSender sender, String[] args,
                                                       BlockPos targetPos) {
            if (args.length != 1) {
                return Collections.emptyList();
            }

            List<String> commands = new ObjectArrayList<>(RELOAD_COMMANDS);
            if (AEConfig.instance().isDebugToolsEnabled()) {
                commands.addAll(DEBUG_COMMANDS);
            }
            return getListOfStringsMatchingLastWord(args, commands);
        }
    }
}
