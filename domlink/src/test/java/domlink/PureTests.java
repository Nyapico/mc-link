package domlink;

import domlink.core.*;
import domlink.ops.*;
import java.io.StringReader;
import java.time.Instant;
import java.util.*;

/** 外部接続・Bukkit起動なし。失敗はAssertionErrorで終了コード1。 */
public final class PureTests {
    private static int checks;
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    public static void main(String[] args) {
        signature(); codes(); rules(); yaml(); json(); console();
        System.out.println("OK: " + checks + " checks (signature / codes / rules / YAML / JSON / console)");
    }
    private static void signature() {
        String id = "123456789012345678", name = "テスト😀", code = "ABCDEFGH", nonce = SECRET;
        // Python標準hmac/sha256で独立計算したUTF-8の既知値。
        String sig = "d033bd00c42670886e6fcce12666cfdfac4245eeaddcc120d65b52c2c1310e3c";
        eq(sig, Signature.sign(SECRET, id, name, code, nonce), "署名の既知値");
        // Bot（bot/tests/test_domlink_sign.py）と同じ固定値。両方の試験が同じ hex を出すことを確かめる。
        eq("deff187f2f8935f1099a4926468dc146d1e748ec5a55fa1a3ce949ba6dd3c592",
            Signature.sign("test-secret-0123456789abcdef0123456789abcdef", "123456789012345678", "TestUser", "ABCD2345",
                "0123456789abcdef0123456789abcdef"), "Botと同じ署名（ASCII）");
        eq("a8ea848e37cf7725e5473d6935373eb89de3b084dffe702344840d593fba828b",
            Signature.sign("日本語の秘密鍵-0123456789abcdef0123456789abcdef", "987654321098765432", "どむ 🐱", "Z9YX8765",
                "fedcba9876543210fedcba9876543210"), "Botと同じ署名（UTF-8）");
        check(Signature.verify(SECRET, id, name, code, nonce, sig), "正しい署名");
        check(!Signature.verify(SECRET, id + "0", name, code, nonce, sig), "Discord IDの改変");
        check(!Signature.verify(SECRET, id, name + "!", code, nonce, sig), "Discord名の改変");
        check(!Signature.verify(SECRET, id, name, code + "A", nonce, sig), "コードの改変");
        check(!Signature.verify(SECRET, id, name, code, nonce + "0", sig), "nonceの改変");
        check(!Signature.verify(SECRET, id, name, code, nonce, sig.toUpperCase(Locale.ROOT)), "hexは小文字固定");
        check(!Signature.verify(SECRET, id, name, code, nonce, sig + "0"), "長すぎる署名");
        check(!Signature.verify(SECRET, id, name, code, nonce, sig.substring(1)), "短すぎる署名");
        check(!Signature.verify(SECRET, id, name, code, nonce, "g".repeat(64)), "hexでない署名");
        check(!Signature.verify("", id, name, code, nonce, sig), "空の秘密鍵");
        check(!Signature.verify("x".repeat(31), id, name, code, nonce, sig), "短い秘密鍵");
        check(!Signature.verify(SECRET, id, name, code, nonce, null), "null署名");
        check(!Signature.usableSecret(null), "null鍵");
        check(Signature.usableSecret("あ".repeat(11)), "文字数でなくUTF-8バイト数");
    }
    private static void codes() {
        eq(32, CodeGenerator.ALPHABET.length(), "32種類");
        eq(32L, CodeGenerator.ALPHABET.chars().distinct().count(), "重複なし");
        for (char excluded : "0O1I".toCharArray()) check(CodeGenerator.ALPHABET.indexOf(excluded) < 0, "紛らわしい文字なし");
        CodeGenerator generator = new CodeGenerator();
        Set<String> generated = new HashSet<>();
        for (int i = 0; i < 10000; i++) {
            String code = generator.generate();
            check(code.matches("[A-HJ-NP-Z2-9]{8}"), "文字集合と長さ");
            generated.add(code);
        }
        check(generated.size() > 9900, "固定値や短い周期ではない");
    }
    private static void rules() {
        Instant now = Instant.parse("2026-10-12T00:00:00Z");
        // 判定の優先順位を全256通りで確認。8つの独立した不正条件。
        String[] expectedCodes = {"bad_signature", "expired", "rate_limited", "no_code", "code_used", "code_expired", "mc_linked_other", "discord_linked_other"};
        for (int mask = 0; mask < 256; mask++) {
            String expected = null;
            for (int bit = 0; bit < 8; bit++) if ((mask & (1 << bit)) != 0) { expected = expectedCodes[bit]; break; }
            RequestRules.Facts facts = new RequestRules.Facts((mask & 1) == 0,
                (mask & 2) != 0 ? now.minusSeconds(121) : now.minusSeconds(120), now,
                (mask & 4) != 0 ? 5 : 4, (mask & 8) == 0, (mask & 16) != 0,
                (mask & 32) != 0 ? now : now.plusMillis(1), (mask & 64) != 0, (mask & 128) != 0);
            eq(expected, RequestRules.reject(facts), "検査表 mask=" + mask);
        }
        for (String code : expectedCodes) check(!RequestRules.message(code).isBlank(), "日本語のエラー文言");
        check(!RequestRules.message("timeout").isBlank(), "timeoutの文言");
        eq("expired", RequestRules.reject(new RequestRules.Facts(true, null, now, 0, true, false, now.plusSeconds(1), false, false)), "created_at null");
        eq("code_expired", RequestRules.reject(new RequestRules.Facts(true, now, now, 0, true, false, null, false, false)), "期限null");
    }
    private static void yaml() {
        String uuid = "12345678-1234-1234-1234-123456789abc", uuid2 = "87654321-4321-4321-4321-cba987654321";
        // SRPG Links#save の書式。name は Discord の表示名（日本語可）。
        var result = SrpgImport.read(new StringReader("links:\n  '123456789012345678':\n    uuid: " + uuid + "\n    name: ちいかわ\n"
            + "  987654321098765432:\n    uuid: '" + uuid2 + "'\n    name: '987654321098765432'\n"));
        eq(2, result.entries().size(), "YAML件数");
        eq(0, result.invalid().size(), "不正行なし");
        eq("123456789012345678", result.entries().getFirst().discordId(), "Discord IDは文字列");
        eq(UUID.fromString(uuid), result.entries().getFirst().uuid(), "UUID");
        eq("ちいかわ", result.entries().getFirst().discordName(), "nameはDiscord名");
        eq("987654321098765432", result.entries().get(1).discordId(), "未引用の数値キー");
        eq(null, result.entries().get(1).discordName(), "IDと同じnameはNULL");
        eq(0, SrpgImport.read(new StringReader("# empty\n")).entries().size(), "空YAML");
        eq(0, SrpgImport.read(new StringReader("{}\n")).entries().size(), "空map");
        eq(0, SrpgImport.read(new StringReader("links:\n")).entries().size(), "空のlinks");
        var flow = SrpgImport.read(new StringReader("links: {'123': {uuid: '" + uuid + "', name: Player}}\n"));
        eq(1, flow.entries().size(), "flow形式も安全に読める");
        var mixed = SrpgImport.read(new StringReader("links:\n  abc: {uuid: '" + uuid + "'}\n  '1': {uuid: bad}\n  '2': {uuid: 1-1-1-1-1}\n"
            + "  '3': {name: x}\n  '4': {uuid: '" + uuid + "'}\n"));
        eq(1, mixed.entries().size(), "壊れた行は捨てて残りを読む");
        eq(List.of("abc", "1", "2", "3"), mixed.invalid(), "壊れた行の一覧");
        eq(null, mixed.entries().getFirst().discordName(), "name無しはNULL");
        String longName = "😀".repeat(70);
        eq(64, SrpgImport.read(new StringReader("links: {'5': {uuid: '" + uuid + "', name: '" + longName + "'}}")).entries().getFirst()
            .discordName().codePointCount(0, 128), "Discord名は64文字で切る");
        throwsArgument(() -> SrpgImport.read(new StringReader("[]")), "配列は不可");
        throwsArgument(() -> SrpgImport.read(new StringReader("'123': {uuid: '" + uuid + "', name: A}")), "links:の無い旧想定は不可");
        throwsArgument(() -> SrpgImport.read(new StringReader("links: [1]")), "linksが配列は不可");
        throwsRuntime(() -> SrpgImport.read(new StringReader("links:\n  '123': {uuid: '" + uuid + "', name: A}\n  '123': {uuid: '" + uuid + "', name: B}")), "重複キー不可");
        throwsRuntime(() -> SrpgImport.read(new StringReader("!!java.lang.ProcessBuilder {}")), "任意型を生成しない");
    }
    private static void json() {
        Map<String, Object> result = new LinkedHashMap<>();
        String text = "日本語😀\"\\\n\r\t\b\f\0\u2028\u2029";
        result.put("ok", false); result.put("code", "no_code"); result.put("message", text); result.put("optional", null);
        String json = Json.write(result);
        check(!json.contains("\n") && !json.contains("\r"), "JSONは1行");
        eq(text, Json.parseObject(json).get("message"), "JSONエスケープ往復");
        eq(false, Json.parseObject(json).get("ok"), "boolean");
        eq(null, Json.parseObject(json).get("optional"), "null");
        eq("[1,null,\"a\"]", Json.write(new Object[]{1, null, "a"}), "nullを含む配列");
        eq("null", Json.write(Double.NaN), "非数値");
        eq("\"2026-10-12T00:00:00Z\"", Json.write(Instant.parse("2026-10-12T00:00:00Z")), "Instant");
        throwsArgument(() -> Json.parseObject("[]"), "object以外を拒否");
        throwsArgument(() -> Json.parse("{\"a\":1} trailing"), "末尾ゴミを拒否");
    }
    private static void console() {
        var parsed = OpsCommandLine.parse(new String[]{"discord", "123", "--id=request-7"});
        eq(List.of("discord", "123"), parsed.args(), "IDを引数から除く");
        eq("request-7", parsed.requestId(), "要求ID");
        eq("[DOMLINK] ok {\"message\":\"なし\"}", OpsCommandLine.line(null, true, Map.of("message", "なし")), "IDなしの形式");
        eq("[DOMLINK] request-7 err {\"message\":\"失敗\\n次\"}", OpsCommandLine.line(parsed.requestId(), false, Map.of("message", "失敗\n次")), "IDあり・1行");
        eq(null, OpsCommandLine.parse(new String[]{"reload"}).requestId(), "ID未指定");
        throwsArgument(() -> OpsCommandLine.parse(new String[]{"--id=a", "--id=b"}), "重複ID不可");
        throwsArgument(() -> OpsCommandLine.parse(new String[]{"--id=x\nforge"}), "ログ改行の混入不可");
        throwsArgument(() -> OpsCommandLine.parse(new String[]{"--id="}), "空ID不可");
        throwsArgument(() -> OpsCommandLine.line("\u2028", true, Map.of()), "Unicode改行ID不可");
    }
    private static void check(boolean value, String label) { checks++; if (!value) throw new AssertionError(label); }
    private static void eq(Object expected, Object actual, String label) { check(Objects.equals(expected, actual), label + ": expected=" + expected + " actual=" + actual); }
    private static void throwsArgument(Runnable run, String label) {
        checks++; try { run.run(); } catch (IllegalArgumentException expected) { return; } throw new AssertionError(label);
    }
    private static void throwsRuntime(Runnable run, String label) {
        checks++; try { run.run(); } catch (RuntimeException expected) { return; } throw new AssertionError(label);
    }
}
