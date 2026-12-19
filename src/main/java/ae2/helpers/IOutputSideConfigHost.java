package ae2.helpers;

import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.api.orientation.BlockOrientation;
import ae2.api.orientation.RelativeSide;
import ae2.api.storage.ISubGuiHost;
import ae2.api.util.IConfigurableObject;
import net.minecraft.util.EnumFacing;

import java.util.EnumSet;

public interface IOutputSideConfigHost extends ISubGuiHost {
    /**
     * Checked on the server before opening the side selector. Hosts with a custom export mode
     * can override this instead of registering {@link Settings#AUTO_EXPORT}.
     */
    default boolean canConfigureOutputSides() {
        if (!(this instanceof IConfigurableObject configurable)) {
            return false;
        }
        var config = configurable.getConfigManager();
        return config.hasSetting(Settings.AUTO_EXPORT) && config.getSetting(Settings.AUTO_EXPORT) == YesNo.YES;
    }

    EnumSet<EnumFacing> getOutputSides();

    void setOutputSideEnabled(EnumFacing side, boolean enabled);

    BlockOrientation getBlockOrientation();

    default void clearOutputSides() {
        for (EnumFacing side : EnumFacing.VALUES) {
            setOutputSideEnabled(side, false);
        }
    }

    EnumSet<EnumFacing> getAllowedOutputSides();

    default boolean isOutputSideAllowed(EnumFacing side) {
        return getAllowedOutputSides().contains(side);
    }

    default boolean isRelativeOutputSideAllowed(RelativeSide side) {
        return isOutputSideAllowed(getBlockOrientation().getSide(side));
    }

    default boolean isOutputSideEnabled(EnumFacing side) {
        return getOutputSides().contains(side);
    }
}
