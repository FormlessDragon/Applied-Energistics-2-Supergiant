package ae2.container;

import org.jetbrains.annotations.Nullable;

public final class GuiIds {

    @SuppressWarnings("unused")
    public static final int CONTROLLER_STATUS = GuiKey.CONTROLLER_STATUS.getGuiId();
    @SuppressWarnings("unused")
    public static final int ME_CHEST = GuiKey.ME_CHEST.getGuiId();
    private static final int RETURNED_FROM_SUBSCREEN_FLAG = 1 << 30;
    // Some GUI keys serve both blocks and parts. This distinguishes packed position parameters from raw XYZ.
    private static final int PACKED_POSITION_FLAG = 1 << 29;

    private GuiIds() {
    }

    public static int getGuiId(GuiKey key, boolean returnedFromSubScreen) {
        return returnedFromSubScreen ? key.getGuiId() | RETURNED_FROM_SUBSCREEN_FLAG : key.getGuiId();
    }

    public static boolean isReturnedFromSubScreen(int guiId) {
        return (guiId & RETURNED_FROM_SUBSCREEN_FLAG) != 0;
    }

    public static int getPositionedGuiId(GuiKey key, boolean returnedFromSubScreen) {
        return getGuiId(key, returnedFromSubScreen) | PACKED_POSITION_FLAG;
    }

    public static boolean hasPackedPosition(int guiId) {
        return (guiId & PACKED_POSITION_FLAG) != 0;
    }

    private static int getBaseGuiId(int guiId) {
        return guiId & ~(RETURNED_FROM_SUBSCREEN_FLAG | PACKED_POSITION_FLAG);
    }

    public enum GuiKey {
        CONTROLLER_STATUS,
        ME_CHEST,
        DRIVE,
        CELL_WORKBENCH,
        CONDENSER,
        SKY_CHEST,
        INSCRIBER,
        CRYSTAL_ASSEMBLER,
        INGREDIENT_BUFFER,
        CANER,
        IO_PORT,
        MOLECULAR_ASSEMBLER,
        VIBRATION_CHAMBER,
        QNB,
        WIRELESS_ACCESS_POINT,
        SPATIAL_IO_PORT,
        SPATIAL_ANCHOR,
        QUARTZ_KNIFE,
        NETWORK_TOOL,
        NETWORK_ANALYSER,
        TICK_ANALYSER,
        NETWORK_STATUS,
        INTERFACE,
        PATTERN_PROVIDER,
        REQUESTER,
        CRAFTING_CPU,
        IMPORT_BUS,
        EXPORT_BUS,
        STORAGE_BUS,
        OD_EXPORT_BUS,
        MOD_EXPORT_BUS,
        PRECISE_EXPORT_BUS,
        THRESHOLD_EXPORT_BUS,
        STOCK_EXPORT_BUS,
        IMPORT_EXPORT_BUS,
        ADVANCED_IO_BUS,
        OD_STORAGE_BUS,
        MOD_STORAGE_BUS,
        PRECISE_STORAGE_BUS,
        FORMATION_PLANE,
        ENERGY_LEVEL_EMITTER,
        STORAGE_LEVEL_EMITTER,
        ME_STORAGE_TERMINAL,
        CRAFTING_TERMINAL,
        PATTERN_ENCODING_TERMINAL,
        PATTERN_ACCESS_TERMINAL,
        PEA_TERMINAL,
        REQUESTER_TERMINAL,
        PORTABLE_ITEM_CELL,
        PORTABLE_CELL_WORKBENCH,
        PORTABLE_FLUID_CELL,
        WIRELESS_TERMINAL,
        WIRELESS_CRAFTING_TERMINAL,
        WIRELESS_PATTERN_ENCODING_TERMINAL,
        WIRELESS_PATTERN_ACCESS_TERMINAL,
        WIRELESS_PEA_TERMINAL,
        WIRELESS_REQUESTER_TERMINAL,
        WIRELESS_UNIVERSAL_TERMINAL_SELECTOR,
        WIRELESS_MAGNET,
        CRAFT_AMOUNT,
        CRAFT_CONFIRM,
        CRAFTING_STATUS,
        OUTPUT_SIDES,
        SET_STOCK_AMOUNT,
        PRIORITY,
        BASIC_CELL_CHEST,
        CRAFTING_TREE,
        VOID_CELL,
        PORTABLE_VOID_CELL,
        ANNIHILATION_PLANE,
        THRESHOLD_LEVEL_EMITTER,
        CONFIG_MODIFIER,
        PRIORITY_TUNER,
        PATTERN_MODIFIER,
        ADVANCED_MEMORY_CARD,
        CELL_RESTRICTION,
        RENAMER,
        WORK_INTERVAL,
        PROVIDER_SELECTION,
        PORTABLE_CELL_PICKUP_FILTER,
        CELL_TERMINAL,
        WIRELESS_CELL_TERMINAL,
        WIRELESS_TERMINAL_DYNAMIC,
        PATTERN_STARMAP_DISPATCHER;

        private static final GuiKey[] VALUES = values();

        public static @Nullable GuiKey fromId(int guiId) {
            int baseGuiId = getBaseGuiId(guiId);
            return baseGuiId >= 0 && baseGuiId < VALUES.length ? VALUES[baseGuiId] : null;
        }

        public int getGuiId() {
            return this.ordinal();
        }
    }
}
