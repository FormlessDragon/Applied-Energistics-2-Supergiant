package ae2.container.me.patternencode;

import ae2.api.networking.IGrid;
import ae2.api.storage.ITerminalHost;
import ae2.container.GuiIds;
import ae2.container.guisync.GuiSync;
import ae2.container.me.common.ContainerMEStorage;
import ae2.core.network.clientbound.ProviderDirectoryPagePacket;
import ae2.core.network.clientbound.ProviderMappingPagePacket;
import ae2.core.worlddata.PatternProviderMappingData;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

public abstract class ContainerProviderSelection extends ContainerMEStorage implements IProviderSelectionEndpoint {
    static final int MAX_PROVIDER_MAPPING_ACTION_PAYLOAD_LENGTH = 16384;
    private static final String ACTION_UPLOAD_PROCESSING_PATTERN_TO_PROVIDER = "uploadProcessingPatternToProvider";
    private static final String ACTION_BIND_PROVIDER_MAPPING = "bindProviderMapping";
    private static final String ACTION_BIND_AND_UPLOAD_PROVIDER_MAPPING = "bindAndUploadProviderMapping";
    private static final String ACTION_UNBIND_PROVIDER_MAPPING = "unbindProviderMapping";
    private static final String ACTION_REQUEST_PROVIDER_DIRECTORY_PAGE = "requestProviderDirectoryPage";
    private static final String ACTION_REQUEST_PROVIDER_MAPPING_PAGE = "requestProviderMappingPage";
    private static final String ACTION_REBUILD_MAPPINGS_FROM_ACTIVE_PROVIDERS = "rebuildMappingsFromActiveProviders";
    // Fixed JSON syntax, field names and the longest decimal forms in a valid focused request.
    private static final int MAX_PROVIDER_DIRECTORY_PAGE_REQUEST_FIXED_JSON_LENGTH = 158;
    private static final int MAX_PROVIDER_DIRECTORY_PAGE_REQUEST_PAYLOAD_LENGTH =
        MAX_PROVIDER_DIRECTORY_PAGE_REQUEST_FIXED_JSON_LENGTH
            + ProviderPageLimits.MAX_QUERY_UTF16_LENGTH * 6;
    private static final int MAX_PROVIDER_MAPPING_PAGE_REQUEST_PAYLOAD_LENGTH = 128;
    protected ProviderSelectionSession providerSelectionSession;
    @GuiSync(86)
    private long providerDirectoryRevision;
    @GuiSync(85)
    private int providerSelectionOverlayRequestNonce;
    @GuiSync(84)
    private String providerSelectionOverlaySearchText = "";
    @GuiSync(83)
    private String providerSelectionOverlayMappingText = "";

    protected ContainerProviderSelection(GuiIds.GuiKey guiKey, InventoryPlayer inventory, ITerminalHost host, boolean bindInventory) {
        super(guiKey, inventory, host, bindInventory);
    }

    protected final void initProviderSelection(ProviderHost host) {
        providerSelectionSession = new ProviderSelectionSession(host);
    }

    protected abstract IGrid getProviderSelectionGrid();

    protected abstract IGrid requireProviderSelectionGrid();

    protected PatternProviderMappingData getPatternProviderMappingData() {
        return PatternProviderMappingData.get(getPlayer().world);
    }

    protected void sendProviderDirectoryPage(ProviderDirectoryPage page) {
        sendPacketToClient(new ProviderDirectoryPagePacket(page));
    }

    protected void sendProviderMappingPage(ProviderMappingPage page) {
        sendPacketToClient(new ProviderMappingPagePacket(page));
    }

    protected final void registerProviderSelectionActions() {
        registerClientAction(ACTION_UPLOAD_PROCESSING_PATTERN_TO_PROVIDER,
            ProviderSelectionSession.ProviderEntryAction.class, this::handleProviderEntryUpload);
        registerClientAction(ACTION_BIND_PROVIDER_MAPPING, ProviderSelectionSession.ProviderMappingAction.class,
            MAX_PROVIDER_MAPPING_ACTION_PAYLOAD_LENGTH, this::handleProviderMappingBind);
        registerClientAction(ACTION_BIND_AND_UPLOAD_PROVIDER_MAPPING, ProviderSelectionSession.ProviderMappingAction.class,
            MAX_PROVIDER_MAPPING_ACTION_PAYLOAD_LENGTH, this::handleProviderMappingBindAndUpload);
        registerClientAction(ACTION_UNBIND_PROVIDER_MAPPING, ProviderSelectionSession.ProviderMappingAction.class,
            MAX_PROVIDER_MAPPING_ACTION_PAYLOAD_LENGTH, this::handleProviderMappingUnbind);
        registerClientAction(ACTION_REQUEST_PROVIDER_DIRECTORY_PAGE, ProviderDirectoryPageRequest.class,
            MAX_PROVIDER_DIRECTORY_PAGE_REQUEST_PAYLOAD_LENGTH, this::handleProviderDirectoryPageRequest);
        registerClientAction(ACTION_REQUEST_PROVIDER_MAPPING_PAGE, ProviderMappingPageRequest.class,
            MAX_PROVIDER_MAPPING_PAGE_REQUEST_PAYLOAD_LENGTH, this::handleProviderMappingPageRequest);
        registerClientAction(ACTION_REBUILD_MAPPINGS_FROM_ACTIVE_PROVIDERS,
            this::handleRebuildMappingsFromActiveProviders);
    }

    private void handleProviderEntryUpload(ProviderSelectionSession.ProviderEntryAction action) {
        if (isServerSide()) {
            this.providerSelectionSession.uploadProcessingPatternToProvider(action);
        }
    }

    private void handleProviderMappingBind(ProviderSelectionSession.ProviderMappingAction action) {
        if (isServerSide()) {
            this.providerSelectionSession.bindProviderMapping(action);
        }
    }

    private void handleProviderMappingBindAndUpload(ProviderSelectionSession.ProviderMappingAction action) {
        if (isServerSide()) {
            this.providerSelectionSession.bindAndUploadProcessingPatternToProvider(action);
        }
    }

    private void handleProviderMappingUnbind(ProviderSelectionSession.ProviderMappingAction action) {
        if (isServerSide()) {
            this.providerSelectionSession.unbindProviderMapping(action);
        }
    }

    private void handleProviderDirectoryPageRequest(ProviderDirectoryPageRequest request) {
        if (isServerSide()) {
            this.providerSelectionSession.requestProviderDirectoryPage(request);
        }
    }

    private void handleProviderMappingPageRequest(ProviderMappingPageRequest request) {
        if (isServerSide()) {
            this.providerSelectionSession.requestProviderMappingPage(request);
        }
    }

    private void handleRebuildMappingsFromActiveProviders() {
        if (isServerSide()) {
            this.providerSelectionSession.rebuildMappingsFromActiveProviders();
        }
    }

    @Override
    public void uploadProcessingPatternToProvider(long directoryRevision, long providerEntryId) {
        ProviderSelectionSession.ProviderEntryAction action =
            new ProviderSelectionSession.ProviderEntryAction(directoryRevision, providerEntryId);
        if (isClientSide()) {
            sendClientAction(ACTION_UPLOAD_PROCESSING_PATTERN_TO_PROVIDER, action);
            return;
        }
        this.providerSelectionSession.uploadProcessingPatternToProvider(action);
    }

    @Override
    public void bindProviderMapping(long directoryRevision, long providerEntryId, String mappingText) {
        ProviderSelectionSession.ProviderMappingAction action =
            new ProviderSelectionSession.ProviderMappingAction(directoryRevision, providerEntryId, mappingText);
        if (isClientSide()) {
            sendClientAction(ACTION_BIND_PROVIDER_MAPPING, action);
            return;
        }
        this.providerSelectionSession.bindProviderMapping(action);
    }

    @Override
    public void bindAndUploadProcessingPatternToProvider(long directoryRevision, long providerEntryId,
                                                         String recipeTypeUid) {
        ProviderSelectionSession.ProviderMappingAction action =
            new ProviderSelectionSession.ProviderMappingAction(directoryRevision, providerEntryId, recipeTypeUid);
        if (isClientSide()) {
            sendClientAction(ACTION_BIND_AND_UPLOAD_PROVIDER_MAPPING, action);
            return;
        }
        this.providerSelectionSession.bindAndUploadProcessingPatternToProvider(action);
    }

    @Override
    public void unbindProviderMapping(long directoryRevision, long providerEntryId) {
        unbindProviderMapping(directoryRevision, providerEntryId, null);
    }

    @Override
    public void unbindProviderMapping(long directoryRevision, long providerEntryId, @Nullable String recipeType) {
        ProviderSelectionSession.ProviderMappingAction action =
            new ProviderSelectionSession.ProviderMappingAction(directoryRevision, providerEntryId, recipeType);
        if (isClientSide()) {
            sendClientAction(ACTION_UNBIND_PROVIDER_MAPPING, action);
            return;
        }
        this.providerSelectionSession.unbindProviderMapping(action);
    }

    @Override
    public void rebuildMappingsFromActiveProviders() {
        if (isClientSide()) {
            sendClientAction(ACTION_REBUILD_MAPPINGS_FROM_ACTIVE_PROVIDERS);
            return;
        }
        this.providerSelectionSession.rebuildMappingsFromActiveProviders();
    }

    @Override
    public void requestProviderDirectoryPage(long nonce, String query, int page,
                                             @Nullable ProviderDirectoryPageRequest.Focus focus) {
        ProviderDirectoryPageRequest request = new ProviderDirectoryPageRequest(nonce, query, page, focus);
        if (isClientSide()) {
            sendClientAction(ACTION_REQUEST_PROVIDER_DIRECTORY_PAGE, request);
            return;
        }
        this.providerSelectionSession.requestProviderDirectoryPage(request);
    }

    @Override
    public void requestProviderMappingPage(long nonce, long directoryRevision, long providerEntryId, int page) {
        ProviderMappingPageRequest request =
            new ProviderMappingPageRequest(nonce, directoryRevision, providerEntryId, page);
        if (isClientSide()) {
            sendClientAction(ACTION_REQUEST_PROVIDER_MAPPING_PAGE, request);
            return;
        }
        this.providerSelectionSession.requestProviderMappingPage(request);
    }

    @Override
    public long getProviderDirectoryRevision() {
        return this.providerDirectoryRevision;
    }

    @Override
    public int getProviderSelectionOverlayRequestNonce() {
        return this.providerSelectionOverlayRequestNonce;
    }

    @Override
    public String getProviderSelectionOverlaySearchText() {
        return this.providerSelectionOverlaySearchText;
    }

    @Override
    public String getProviderSelectionOverlayMappingText() {
        return this.providerSelectionOverlayMappingText;
    }

    protected abstract class ProviderHost implements ProviderSelectionSession.Host {
        @Override
        public boolean isLinkConnected() {
            return ContainerProviderSelection.this.getHost().getLinkStatus().connected();
        }

        @Override
        public IGrid getProviderSelectionGrid() {
            return ContainerProviderSelection.this.getProviderSelectionGrid();
        }

        @Override
        public IGrid requireProviderSelectionGrid() {
            return ContainerProviderSelection.this.requireProviderSelectionGrid();
        }

        @Override
        public PatternProviderMappingData getProviderMappingData() {
            return ContainerProviderSelection.this.getPatternProviderMappingData();
        }

        @Override
        public EntityPlayer getPlayer() {
            return ContainerProviderSelection.this.getPlayer();
        }

        @Override
        public World getWorld() {
            return ContainerProviderSelection.this.getPlayer().world;
        }

        @Override
        public int getWindowId() {
            return ContainerProviderSelection.this.windowId;
        }

        @Override
        public void sendProviderDirectoryPage(ProviderDirectoryPage page) {
            ContainerProviderSelection.this.sendProviderDirectoryPage(page);
        }

        @Override
        public void sendProviderMappingPage(ProviderMappingPage page) {
            ContainerProviderSelection.this.sendProviderMappingPage(page);
        }

        @Override
        public void syncProviderDirectoryRevision(long revision) {
            ContainerProviderSelection.this.providerDirectoryRevision = revision;
        }

        @Override
        public void syncProviderSelectionOverlay(ProviderSelectionSession.ProviderSelectionOverlayOpenRequest request) {
            ContainerProviderSelection.this.providerSelectionOverlayRequestNonce = request.nonce();
            ContainerProviderSelection.this.providerSelectionOverlaySearchText = request.searchText();
            ContainerProviderSelection.this.providerSelectionOverlayMappingText = request.mappingText();
        }
    }

}
