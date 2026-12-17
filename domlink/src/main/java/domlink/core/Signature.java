package domlink.core;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** DB の文字列を加工せず、SPEC の改行区切りをそのまま署名する。 */
public final class Signature {
    private Signature() {}
    public static boolean usableSecret(String secret) {
        return secret != null && secret.getBytes(StandardCharsets.UTF_8).length >= 32;
    }
    public static String sign(String secret, String discordId, String discordName, String code, String nonce) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((discordId + "\n" + discordName + "\n" + code + "\n" + nonce)
                .getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 が使えません", e);
        }
    }
    public static boolean verify(String secret, String discordId, String discordName, String code, String nonce, String sig) {
        if (!usableSecret(secret) || sig == null || discordId == null || discordName == null || code == null || nonce == null) return false;
        byte[] given = new byte[64];
        boolean valid = sig.length() == 64;
        for (int i = 0; i < given.length; i++) {
            char ch = i < sig.length() ? sig.charAt(i) : '\0';
            valid &= (ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f');
            given[i] = (byte) ch;
        }
        boolean equal = MessageDigest.isEqual(sign(secret, discordId, discordName, code, nonce)
            .getBytes(StandardCharsets.US_ASCII), given);
        return valid & equal;
    }
}
