package com.aaa.daemon.core;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * What the update server says is current: version, the jar's sha256 and size, optionally the config's, and an
 * HMAC-SHA256 over those made with the shared token. The token never travels: requests are signed too
 * (see signRequest), and the manifest signature is what stops a stranger on the network from offering a jar.
 */
public final class UpdateManifest {
    public static final long MAX_BYTES = 64L * 1024 * 1024;

    public final String version, sha256, signature;
    public final long size;
    public final String configSha256; // null when the server does not offer a config
    public final long configSize;

    private UpdateManifest(String version, String sha256, long size, String configSha256, long configSize, String signature) {
        this.version = version;
        this.sha256 = sha256;
        this.size = size;
        this.configSha256 = configSha256;
        this.configSize = configSize;
        this.signature = signature;
    }

    /** Parses and checks the shape of a manifest (not its signature). */
    public static UpdateManifest parse(String json) {
        Object root;
        try {
            root = Json.parse(json);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("the manifest is not JSON");
        }
        if (!(root instanceof Map)) throw new IllegalArgumentException("the manifest is not a JSON object");
        Map<String, Object> m = Config.map(root);
        Object v = m.get("version");
        if (!(v instanceof String) || !Version.valid((String) v)) throw new IllegalArgumentException("the manifest has no valid version");
        String sha = hex64(m.get("sha256"), "sha256");
        long size = size(m.get("size"), "size");
        String csha = null;
        long csize = 0;
        Object c = m.get("config");
        if (c != null) {
            if (!(c instanceof Map)) throw new IllegalArgumentException("the manifest config is not an object");
            csha = hex64(Config.map(c).get("sha256"), "config sha256");
            csize = size(Config.map(c).get("size"), "config size");
        }
        Object sig = m.get("signature");
        if (!(sig instanceof String) || !((String) sig).matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("the manifest is not signed");
        return new UpdateManifest((String) v, sha, size, csha, csize, ((String) sig).toLowerCase(Locale.US));
    }

    private static String hex64(Object o, String what) {
        if (!(o instanceof String) || !((String) o).matches("[0-9a-fA-F]{64}")) throw new IllegalArgumentException("the manifest has no valid " + what);
        return ((String) o).toLowerCase(Locale.US);
    }

    private static long size(Object o, String what) {
        if (!(o instanceof Number) || ((Number) o).doubleValue() != Math.rint(((Number) o).doubleValue()) || ((Number) o).longValue() <= 0
            || ((Number) o).longValue() > MAX_BYTES) {
            throw new IllegalArgumentException("the manifest has no valid " + what);
        }
        return ((Number) o).longValue();
    }

    /** The exact text that is signed. The Python server builds the same string. */
    public String signingString() {
        return "aaa-manifest-v1\n" + version + "\n" + sha256 + "\n" + size + "\n" + (configSha256 == null ? "-" : configSha256 + ":" + configSize);
    }

    /** True when the signature is HMAC-SHA256(token, signingString). */
    public boolean verify(String token) {
        return constantEquals(signature, hmacHex(token, signingString()));
    }

    public static String hmacHex(String token, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
            StringBuilder b = new StringBuilder(64);
            for (byte x : out) b.append(String.format("%02x", x & 0xff));
            return b.toString();
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The X-AAA-Auth value for a request: HMAC(token, METHOD \n path \n unix-seconds). */
    public static String signRequest(String token, String method, String path, long unixSeconds) {
        return hmacHex(token, method + "\n" + path + "\n" + unixSeconds);
    }

    public static boolean constantEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
