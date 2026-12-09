package com.rexo.bedwars.optimizer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Server-side mod identity — the expected mod version + its hash (v1.1.1).
 *
 * The client mod computes a deterministic hash from its version:
 * <pre>
 *   hash = SHA-256("bedwars-optimizer::<version>")   (lowercase hex)
 * </pre>
 * and sends it with the registration handshake on the
 * {@code bedwars:register} plugin channel. The plugin validates the
 * received hash against {@link #EXPECTED_MOD_HASH}: if it does not match,
 * the client is running the wrong mod version (or none at all) and is
 * disconnected.
 *
 * When a new mod version ships, update EXPECTED_MOD_VERSION here and the
 * expected hash follows automatically.
 */
public final class ModIdentity {

    /** Mod identifier, part of the hash input (shared with the client mod). */
    public static final String MOD_ID = "bedwars-optimizer";

    /** Mod version this plugin requires. */
    public static final String EXPECTED_MOD_VERSION = "1.1.1";

    /** Hash the client must present to be accepted. */
    public static final String EXPECTED_MOD_HASH = computeHash(EXPECTED_MOD_VERSION);

    private ModIdentity() {
    }

    /**
     * Compute the version hash: SHA-256 of "bedwars-optimizer::<version>",
     * lowercase hex. Must stay in sync with the client mod's formula.
     *
     * @param version the mod version (e.g. "1.1.1")
     * @return 64-char lowercase hex string
     */
    public static String computeHash(String version) {
        String input = MOD_ID + "::" + version;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b & 0xFF));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable — cannot compute mod hash", e);
        }
    }

    /**
     * Check whether a client-presented hash matches the expected version.
     *
     * @param hash the hash received from the client (may be null)
     * @return true only if it equals {@link #EXPECTED_MOD_HASH}
     */
    public static boolean isValidHash(String hash) {
        return hash != null && EXPECTED_MOD_HASH.equalsIgnoreCase(hash.trim());
    }

    /** Short form for log output (first 12 chars + ellipsis). */
    public static String abbreviate(String hash) {
        if (hash == null) return "null";
        String t = hash.trim();
        return t.length() > 12 ? t.substring(0, 12) + "…" : t;
    }
}
