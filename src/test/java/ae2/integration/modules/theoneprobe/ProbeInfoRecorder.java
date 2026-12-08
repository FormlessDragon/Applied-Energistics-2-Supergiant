package ae2.integration.modules.theoneprobe;

import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.ITextStyle;
import mcjty.theoneprobe.apiimpl.styles.EntityStyle;
import mcjty.theoneprobe.apiimpl.styles.IconStyle;
import mcjty.theoneprobe.apiimpl.styles.ItemStyle;
import mcjty.theoneprobe.apiimpl.styles.LayoutStyle;
import mcjty.theoneprobe.apiimpl.styles.ProgressStyle;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Records assembly without loading TOP's client renderer. Uses the styles from the pinned TOP dependency.
 */
public final class ProbeInfoRecorder {
    public final List<Call> calls = new ArrayList<>();
    public final IProbeInfo info = (IProbeInfo) Proxy.newProxyInstance(IProbeInfo.class.getClassLoader(),
        new Class<?>[]{IProbeInfo.class}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "defaultLayoutStyle" -> new LayoutStyle();
                case "defaultProgressStyle" -> new ProgressStyle();
                case "defaultItemStyle" -> new ItemStyle();
                case "defaultEntityStyle" -> new EntityStyle();
                case "defaultIconStyle" -> new IconStyle();
                case "defaultTextStyle" -> new ITextStyle() {
                };
                case "horizontal", "vertical" -> {
                    var child = new ProbeInfoRecorder();
                    calls.add(new Call(method.getName(), Arrays.asList(args), child));
                    yield child.info;
                }
                case "toString" -> "probe recorder";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> {
                    calls.add(new Call(method.getName(), Arrays.asList(args), null));
                    yield proxy;
                }
            };
        });

    public record Call(String method, List<Object> arguments, ProbeInfoRecorder child) {
    }
}
