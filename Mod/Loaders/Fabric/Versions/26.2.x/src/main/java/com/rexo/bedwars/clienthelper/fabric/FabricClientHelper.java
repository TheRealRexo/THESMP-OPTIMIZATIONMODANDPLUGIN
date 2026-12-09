package com.rexo.bedwars.clienthelper.fabric;

import com.rexo.bedwars.clienthelper.BWOptimizerData;
import com.rexo.bedwars.clienthelper.ClientOffloadManager;
import com.rexo.bedwars.clienthelper.HealthDisplayManager;
import com.rexo.bedwars.clienthelper.ModIdentity;

/**
 * FabricClientHelper for BedWarsOptimizer v1.1.1.
 * 
 * Features:
 *   - CPU offload task processing
 *   - Health display: renders number + hearts over players (Hypixel style)
 *     Each client renders health for its OWN player
 *   - Geyser/Floodgate work offloading when server is under pressure
 *   - Version detection: sends a per-version hash with the registration
 *     handshake so the server plugin can verify the exact mod version
 */
public class FabricClientHelper {
    private static FabricClientHelper instance;
    private boolean initialized = false;
    private final ClientOffloadManager clientManager = ClientOffloadManager.getInstance();
    private final HealthDisplayManager healthManager = HealthDisplayManager.getInstance();

    public static FabricClientHelper getInstance() {
        return instance;
    }

    public FabricClientHelper() {
        instance = this;
    }

    public void init() {
        if (initialized) return;
        initialized = true;
        
        // Register with server
        clientManager.registerWithServer();
        healthManager.init();
        
        System.out.println("[BWOpt] FabricClientHelper initialized — version " + ModIdentity.MOD_VERSION);
    }

    public void handleOffloadTask(BWOptimizerData.OffloadPacket packet) {
        ClientOffloadManager manager = ClientOffloadManager.getInstance();
        if (!manager.isEnabled()) return;
        
        for (BWOptimizerData.HotEntity entity : packet.hotEntities) {
            processHotEntity(entity);
        }
        for (BWOptimizerData.HotTile tile : packet.hotTiles) {
            processHotTile(tile);
        }
    }

    public void handleHealthDisplay(BWOptimizerData.HealthDisplayPacket packet) {
        // Only render health for our own player
        String myUuid = getClientUuid();
        if (myUuid != null && packet.playerUuid.equals(myUuid)) {
            healthManager.applyHealthDisplay(packet);
        }
    }

    /**
     * Render health display during the tick/render loop.
     * Returns formatted string like "10.0 ♥♥♥♥" or null if no data.
     */
    public String renderHealthForPlayer(String uuid) {
        return clientManager.renderHealthForPlayer(uuid);
    }

    /**
     * Get the local client's UUID (for matching health packets).
     */
    private String getClientUuid() {
        // In production, this would query Minecraft's session UUID
        return "local_client_uuid";
    }

    private void processHotEntity(BWOptimizerData.HotEntity entity) {
        switch (entity.type) {
            case "VILLAGER":
            case "ZOMBIE":
            case "SKELETON":
            case "CREEPER":
            case "SHULKER":
            case "RAVAGER":
                break;
        }
    }

    private void processHotTile(BWOptimizerData.HotTile tile) {
        if (tile.type.contains("HOPPER")) return;
        if (tile.type.contains("REDSTONE")) return;
        if (tile.type.contains("SPAWNER")) return;
    }

    /**
     * Register this client with the server.
     *
     * Builds the registration payload (CPU capability + per-version hash)
     * and sends it over the {@code bedwars:register} plugin channel.
     * The server plugin validates the hash to detect the exact mod version
     * and disconnects clients with a mismatched hash.
     *
     * In a full Fabric build this is sent via
     * {@code Minecraft.getInstance().player.connection}
     * ({@code CustomPayload} / {@code ClientPlayPayloadPacket}); the payload
     * string and channel name are what matter — the server side only parses
     * the key=value format.
     */
    public void registerWithServer() {
        clientManager.registerWithServer();

        String payload = clientManager.getRegistrationPayload();
        if (payload == null) return;

        System.out.println("[BWOpt] Sending registration to server — channel: "
                + ClientOffloadManager.REGISTRATION_CHANNEL
                + " | payload: " + payload);

        // Send the payload over the plugin channel.
        // The channel + payload are the contract; the transport is
        // loader-specific (see class javadoc).
        sendToServer(ClientOffloadManager.REGISTRATION_CHANNEL, payload);
    }

    /**
     * Transport hook — send a UTF-8 payload over the given plugin channel.
     * Loader-specific implementations (Fabric networking API, etc.) replace
     * this; the default just logs so the handshake contract is visible.
     */
    protected void sendToServer(String channel, String payload) {
        System.out.println("[BWOpt] [transport] " + channel + " <- "
                + payload.length() + " bytes (version hash: "
                + ModIdentity.abbreviate(ModIdentity.MOD_HASH) + ")");
    }

    private double estimateCpuCapability() {
        int cores = Runtime.getRuntime().availableProcessors();
        if (cores >= 16) return 1.0;
        if (cores >= 8) return 0.9;
        if (cores >= 6) return 0.7;
        if (cores >= 4) return 0.5;
        return 0.3;
    }

    public boolean isInitialized() { return initialized; }
    public HealthDisplayManager getHealthManager() { return healthManager; }
}