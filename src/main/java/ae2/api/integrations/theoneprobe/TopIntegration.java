package ae2.api.integrations.theoneprobe;

import mcjty.theoneprobe.api.ITheOneProbe;

/**
 * Optional full native TOP integration. List implementations in
 * {@code META-INF/services/ae2.api.integrations.theoneprobe.TopIntegration}.
 * AE2 discovers this service only in TOP's IMC callback, when TOP is installed.
 * Services are invoked once in ServiceLoader discovery order on both physical sides.
 * Register element factories unconditionally and in identical order on both sides: TOP assigns runtime integer IDs.
 * Keep client rendering code out of service initialization and server-side tooltip assembly.
 */
@FunctionalInterface
public interface TopIntegration {
    void register(ITheOneProbe top);
}
