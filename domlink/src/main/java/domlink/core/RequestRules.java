package domlink.core;

import java.time.Instant;

/** 上から順に検査する。DB の時刻を渡すので、台ごとの時計のずれに依存しない。 */
public final class RequestRules {
    private RequestRules() {}
    public record Facts(boolean signatureValid, Instant createdAt, Instant now, int failures,
                        boolean codeExists, boolean codeUsed, Instant codeExpiresAt,
                        boolean mcLinkedOther, boolean discordLinkedOther) {}
    public static String reject(Facts f) {
        if (!f.signatureValid()) return "bad_signature";
        if (f.createdAt() == null || f.createdAt().isBefore(f.now().minusSeconds(120))) return "expired";
        if (f.failures() >= 5) return "rate_limited";
        if (!f.codeExists()) return "no_code";
        if (f.codeUsed()) return "code_used";
        if (f.codeExpiresAt() == null || !f.codeExpiresAt().isAfter(f.now())) return "code_expired";
        if (f.mcLinkedOther()) return "mc_linked_other";
        if (f.discordLinkedOther()) return "discord_linked_other";
        return null;
    }
    public static String message(String code) {
        return switch (code) {
            case "bad_signature" -> "署名が合いません。";
            case "expired" -> "依頼の有効期限が切れています。";
            case "rate_limited" -> "失敗回数が上限に達しました。10分ほど待って再試行してください。";
            case "no_code" -> "コードがありません。Minecraft で /link を実行してください。";
            case "code_expired" -> "コードの有効期限が切れています。Minecraft で再発行してください。";
            case "code_used" -> "このコードは使用済みです。";
            case "mc_linked_other" -> "この Minecraft アカウントは別の Discord と紐付いています。";
            case "discord_linked_other" -> "この Discord は別の Minecraft アカウントと紐付いています。";
            case "timeout" -> "依頼の処理が120秒以内に完了しませんでした。";
            default -> throw new IllegalArgumentException("不明な result code");
        };
    }
}
