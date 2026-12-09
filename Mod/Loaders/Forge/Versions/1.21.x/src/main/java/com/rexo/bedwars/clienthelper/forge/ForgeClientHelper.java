package com.rexo.bedwars.clienthelper.forge;

import com.rexo.bedwars.clienthelper.BWOptimizerData;
import com.rexo.bedwars.clienthelper.ClientOffloadManager;
import com.rexo.bedwars.clienthelper.HealthDisplayManager;
import com.rexo.bedwars.clienthelper.ModIdentity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * ForgeClientHelper for BedWarsOptimizer v1.1.1.
 *
 * Features:
 *   - CPU offload task processing
 *   - Health display: renders number + hearts over players (Hypixel style)
 *     Each client renders health for its OWN player
 *   - Geyser/Floodgate work offloading when server is under pressure
 *   - Version detection: sends a per-version hash with the registration
 *     handshake so the server plugin can verify the exact mod version
 *   - Two-phase handshake (v1.1.1):
 *     1. Client → Server: type=claim (instant, on join)
 *     2. Server → Client: type=version_request&challenge=<token>
 *     3. Client → Server: type=version_response&challenge=<token>&hash=<sha256>
 *     4. Server validates: 30s timeout → kick; wrong hash → immediate kick; correct → unlock
 *   - Sends handshake payloads over plugin channel 'bedwars:register'
 *   - Registers 'minecraft:register' channel (NUL-separated list) so server
 *     dispatches plugin messages to the mod's listener
 * 
 * Forge 1.21.x runs on Mojang mappings — uses reflection with Mojang names.
 * No direct Forge imports (compile-safe without Forge jars).
 */
public class ForgeClientHelper {

    private static ForgeClientHelper instance;
    private boolean registeredWithServer = false;
    private int registrationAttempts = 0;
    private static final int MAX_REGISTRATION_ATTEMPTS = 20;
    private int ticksSinceLastAttempt = 0;
    private UUID clientUuid;

    // Track pending version request challenges
    private final ConcurrentMap<String, Long> pendingChallenges = new ConcurrentHashMap<>();

    private final ClientOffloadManager clientManager = ClientOffloadManager.getInstance();
    private final HealthDisplayManager healthManager = HealthDisplayManager.getInstance();

    // Reflection caches
    private Class<?> minecraftClass;
    private Class<?> identifierClass;
    private Class<?> packetClass;
    private Class<?> customPayloadClass;
    private Class<?> discardedPayloadClass;
    private Class<?> connectionClass;
    private Class<?> packetInterface;
    private Method minecraftGetInstance;
    private Field playerField;
    private Field connectionField;
    private Method sendMethod;
    private Method identifierOf;
    private Constructor<?> packetConstructor;

    public static ForgeClientHelper getInstance() {
        return instance;
    }

    public ForgeClientHelper() {
        instance = this;
    }

    /**
     * Entry point called by Forge's FMLClientSetupEvent via reflection in mod file.
     * This method is invoked via the mod's entrypoint system.
     */
    public void init() {
        try {
            cacheReflection();
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to cache reflection: " + t.getMessage());
        }

        clientUuid = getClientUuid();

        // Register tick handler using reflection (no direct Forge imports)
        registerTickHandler();

        // clientManager and healthManager are initialized on first use
    }

    private void cacheReflection() throws Exception {
        minecraftClass = Class.forName("net.minecraft.client.Minecraft");
        minecraftGetInstance = minecraftClass.getMethod("getInstance");
        playerField = minecraftClass.getDeclaredField("player");
        playerField.setAccessible(true);

        // ClientPlayerEntity has connection field
        Class<?> playerClass = Class.forName("net.minecraft.client.player.LocalPlayer");
        connectionField = playerClass.getDeclaredField("connection");
        connectionField.setAccessible(true);

        connectionClass = Class.forName("net.minecraft.client.multiplayer.ClientPacketListener");
        sendMethod = connectionClass.getMethod("send", Class.forName("net.minecraft.network.protocol.Packet"));

        identifierClass = Class.forName("net.minecraft.resources.ResourceLocation");
        identifierOf = identifierClass.getMethod("of", String.class);

        packetClass = Class.forName("net.minecraft.network.protocol.common.ServerboundCustomPayloadPacket");
        customPayloadClass = Class.forName("net.minecraft.network.protocol.common.custom.CustomPacketPayload");
        discardedPayloadClass = Class.forName("net.minecraft.network.protocol.common.custom.DiscardedPayload");

        packetInterface = Class.forName("net.minecraft.network.protocol.Packet");

        // Find constructor: ServerboundCustomPayloadPacket(CustomPacketPayload)
        for (Constructor<?> ctor : packetClass.getDeclaredConstructors()) {
            Class<?>[] params = ctor.getParameterTypes();
            if (params.length == 1 && customPayloadClass.isAssignableFrom(params[0])) {
                packetConstructor = ctor;
                packetConstructor.setAccessible(true);
                break;
            }
        }
        if (packetConstructor == null) {
            throw new IllegalStateException("Could not find ServerboundCustomPayloadPacket constructor");
        }
    }

    /**
     * Register tick handler via reflection (simulates @SubscribeEvent on ClientTickEvent).
     * Uses Minecraft's built-in tick loop if available, or a scheduled executor.
     */
    private void registerTickHandler() {
        try {
            // Try to register with Forge's event bus via reflection
            Class<?> eventBusClass = Class.forName("net.minecraftforge.eventbus.api.EventBus");
            Class<?> fmlClass = Class.forName("net.minecraftforge.fml.ModContainer");
            
            // For simplicity, use a scheduled executor that runs every tick
            // In production, this would hook into Forge's tick event bus
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate(
                this::onClientTick, 0, 50, java.util.concurrent.TimeUnit.MILLISECONDS
            );
        } catch (Throwable t) {
            // Fallback: use a simple timer
            System.err.println("[BWOPT] Could not register Forge tick handler, using fallback timer: " + t.getMessage());
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor().scheduleAtFixedRate(
                this::onClientTick, 0, 50, java.util.concurrent.TimeUnit.MILLISECONDS
            );
        }
    }

    private void onClientTick() {
        if (registeredWithServer) {
            return;
        }

        ticksSinceLastAttempt++;
        if (ticksSinceLastAttempt < 2) {
            return;
        }
        ticksSinceLastAttempt = 0;

        Object minecraft = getMinecraftInstance();
        if (minecraft == null) return;

        Object player = getPlayer(minecraft);
        if (player == null) return;

        Object connection = getConnection(player);
        if (connection == null) return;

        registerMinecraftRegisterChannel(connection);
        sendClaimPayload(connection);

        registrationAttempts++;
        if (registrationAttempts >= MAX_REGISTRATION_ATTEMPTS) {
            System.err.println("[BWOPT] Registration attempts exhausted, giving up");
        }
    }

    private Object getMinecraftInstance() {
        try {
            return minecraftGetInstance.invoke(null);
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to get Minecraft instance: " + t.getMessage());
            return null;
        }
    }

    private Object getPlayer(Object minecraft) {
        try {
            return playerField.get(minecraft);
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to get player: " + t.getMessage());
            return null;
        }
    }

    private Object getConnection(Object player) {
        try {
            return connectionField.get(player);
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to get connection: " + t.getMessage());
            return null;
        }
    }

    private void registerMinecraftRegisterChannel(Object connection) {
        try {
            String channels = "bedwars:register";
            byte[] data = channels.getBytes(StandardCharsets.UTF_8);

            Object registerId = identifierOf.invoke(null, "minecraft:register");
            Object payload = createRawBytePayload(registerId, data);
            Object packet = packetConstructor.newInstance(payload);
            sendMethod.invoke(connection, packet);

        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to register minecraft:register channel: " + t.getMessage());
        }
    }

    private void sendClaimPayload(Object connection) {
        try {
            ClientOffloadManager.getInstance().registerWithServer();
            String payloadStr = ClientOffloadManager.getInstance().getClaimPayload();
            
            byte[] data = payloadStr.getBytes(StandardCharsets.UTF_8);

            Object channelId = identifierOf.invoke(null, "bedwars:register");
            Object payload = createRawBytePayload(channelId, data);
            Object packet = packetConstructor.newInstance(payload);
            sendMethod.invoke(connection, packet);

            System.out.println("[BWOPT] Claim payload sent successfully");

        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to send claim payload: " + t.getMessage());
            t.printStackTrace();
        }
    }

    /**
     * Send version response with challenge and hash.
     * Payload: type=version_response&v=2&client=<uuid>&challenge=<token>&hash=<sha256>
     */
    public void sendVersionResponse(String challenge) {
        try {
            String payloadStr = ClientOffloadManager.getInstance().getVersionResponsePayload(challenge);
            byte[] data = payloadStr.getBytes(StandardCharsets.UTF_8);

            Object channelId = identifierOf.invoke(null, "bedwars:register");
            Object payload = createRawBytePayload(channelId, data);
            Object packet = packetConstructor.newInstance(payload);
            
            Object minecraft = getMinecraftInstance();
            if (minecraft != null) {
                Object player = getPlayer(minecraft);
                if (player != null) {
                    Object connection = getConnection(player);
                    if (connection != null) {
                        sendMethod.invoke(connection, packet);
                        System.out.println("[BWOPT] Version response sent for challenge: " + challenge);
                    }
                }
            }

        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to send version response: " + t.getMessage());
            t.printStackTrace();
        }
    }

    private Object createRawBytePayload(Object identifier, byte[] data) {
        try {
            // Try DiscardedPayload(record) constructor: DiscardedPayload(Identifier, byte[])
            Constructor<?> ctor = discardedPayloadClass.getConstructor(identifierClass, byte[].class);
            return ctor.newInstance(identifier, data);
        } catch (Throwable t) {
            System.err.println("[BWOPT] DiscardedPayload constructor failed, trying proxy: " + t.getMessage());
        }

        try {
            // Fallback: dynamic proxy implementing CustomPacketPayload
            return Proxy.newProxyInstance(
                customPayloadClass.getClassLoader(),
                new Class<?>[]{customPayloadClass},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("type".equals(name) || "id".equals(name)) {
                        return identifier;
                    }
                    if ("codec".equals(name) || "streamCodec".equals(name)) {
                        return createRawByteCodecProxy();
                    }
                    if ("write".equals(name) || "encode".equals(name)) {
                        // Write raw bytes to buffer
                        Object buf = args[0];
                        try {
                            Method writeBytes = buf.getClass().getMethod("writeBytes", byte[].class);
                            writeBytes.invoke(buf, (Object) data);
                        } catch (Exception e) {
                            // ignore
                        }
                        return null;
                    }
                    if ("read".equals(name) || "decode".equals(name)) {
                        // Read all remaining bytes
                        Object buf = args[0];
                        try {
                            Method readable = buf.getClass().getMethod("readableBytes");
                            int len = (int) readable.invoke(buf);
                            byte[] out = new byte[len];
                            Method readBytes = buf.getClass().getMethod("readBytes", byte[].class);
                            readBytes.invoke(buf, out);
                            return createRawBytePayload(identifier, out);
                        } catch (Exception e) {
                            // ignore
                        }
                        return null;
                    }
                    return null;
                }
            );
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to create proxy payload: " + t.getMessage());
        }

        return null;
    }

    private Object createRawByteCodecProxy() {
        // Return a proxy that implements StreamCodec
        try {
            Class<?> streamCodecClass = Class.forName("net.minecraft.network.codec.StreamCodec");
            return Proxy.newProxyInstance(
                streamCodecClass.getClassLoader(),
                new Class<?>[]{streamCodecClass},
                (proxy, method, args) -> {
                    // Not used - the proxy payload handles encode/decode directly
                    return null;
                }
            );
        } catch (Throwable t) {
            return null;
        }
    }

    private UUID getClientUuid() {
        try {
            Object minecraft = getMinecraftInstance();
            if (minecraft == null) return UUID.randomUUID();

            Method getSession = minecraftClass.getMethod("getSession");
            Object session = getSession.invoke(minecraft);

            Method getProfile = session.getClass().getMethod("profile");
            Object profile = getProfile.invoke(session);

            Method getId = profile.getClass().getMethod("id");
            return (UUID) getId.invoke(profile);
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to get client UUID: " + t.getMessage());
            return UUID.randomUUID();
        }
    }

    /**
     * Handle incoming server message (called via plugin channel listener reflection).
     * This would be invoked from a plugin message listener registered on the server side.
     * For client-side handling, we need to register a custom payload handler.
     * This is a placeholder - in Forge, the client receives custom payloads via
     * a custom packet handler registered through the mod event bus.
     */
    public void handleServerMessage(byte[] data) {
        try {
            String message = new String(data, StandardCharsets.UTF_8);
            System.out.println("[BWOPT] Received server message: " + message);

            Map<String, String> params = parseKeyValues(message);
            String type = params.get("type");

            if ("version_request".equals(type)) {
                String challenge = params.get("challenge");
                if (challenge != null) {
                    pendingChallenges.put(challenge, System.currentTimeMillis());
                    sendVersionResponse(challenge);
                }
            }
        } catch (Throwable t) {
            System.err.println("[BWOPT] Failed to handle server message: " + t.getMessage());
        }
    }

    public void resetRegistration() {
        registeredWithServer = false;
        registrationAttempts = 0;
        ticksSinceLastAttempt = 0;
        pendingChallenges.clear();
        clientUuid = getClientUuid();
    }

    public boolean isRegisteredWithServer() {
        return registeredWithServer;
    }

    private static Map<String, String> parseKeyValues(String payload) {
        Map<String, String> out = new HashMap<>();
        for (String part : payload.split("&")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            out.put(part.substring(0, eq), part.substring(eq + 1));
        }
        return out;
    }
}