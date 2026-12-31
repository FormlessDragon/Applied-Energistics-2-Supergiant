package ae2.container.me.patternencode;

import ae2.api.networking.IGrid;
import ae2.core.worlddata.PatternProviderMappingData;
import ae2.me.service.ActivePatternProviderDirectory;
import net.minecraft.init.Bootstrap;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderSelectionSessionTest {
    private int scans;
    private int nonce;
    private long revision;

    @Test
    void onlyAnOpenChooserScansAndLateDismissalsCannotStopItsReplacement() {
        Bootstrap.register();
        var mappings = new PatternProviderMappingData();
        var directories = new ActivePatternProviderDirectory[1];
        var grid = (IGrid) Proxy.newProxyInstance(IGrid.class.getClassLoader(), new Class<?>[]{IGrid.class},
            (_, method, _) -> method.getName().equals("getService") ? directories[0] : null);
        directories[0] = new ActivePatternProviderDirectory(grid);
        var host = (ProviderSelectionSession.Host) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{ProviderSelectionSession.Host.class}, (_, method, args) -> switch (method.getName()) {
                case "isLinkConnected" -> true;
                case "getProviderSelectionGrid" -> grid;
                case "getProviderMappingData" -> mappings;
                case "selectableProviders" -> {
                    scans++;
                    yield List.of();
                }
                case "syncProviderDirectoryRevision" -> revision = (long) args[0];
                case "syncProviderSelectionOverlay" ->
                    nonce = ((ProviderSelectionSession.ProviderSelectionOverlayOpenRequest) args[0]).nonce();
                default -> throw new AssertionError(method);
            });
        var session = new ProviderSelectionSession(host);
        for (int i = 0; i < 20; i++) session.onBroadcastChanges();
        assertEquals(0, scans);
        session.open("", "");
        assertEquals(1, scans);
        int first = nonce;
        long firstRevision = revision;
        for (int i = 0; i < 20; i++) session.onBroadcastChanges();
        assertEquals(3, scans);
        assertEquals(firstRevision, revision);
        assertTrue(session.dismiss(first));
        for (int i = 0; i < 20; i++) session.onBroadcastChanges();
        assertEquals(3, scans);
        session.open("", "", true);
        assertTrue(revision > firstRevision);
        assertFalse(session.dismiss(first));
        for (int i = 0; i < 10; i++) session.onBroadcastChanges();
        assertEquals(5, scans);
        session.close();
        session.open("", "");
        for (int i = 0; i < 20; i++) session.onBroadcastChanges();
        assertEquals(5, scans);
    }
}
