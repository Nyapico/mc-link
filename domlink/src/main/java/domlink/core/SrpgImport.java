package domlink.core;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Bukkit 非依存。SRPG の plugins/SRPG/links.yml を読む。任意の YAML 型は生成しない。
 *
 * <p>SRPG（dev.shiba.mcrpg.web.Links#save）の書式は
 * {@code links.<discord_id>.uuid} と {@code links.<discord_id>.name}。
 * <b>name は Discord の表示名</b>であって MCID ではない（MCID はファイルに無いので、取込側で UUID から引く）。</p>
 *
 * <p>SRPG の load() と同じく、壊れた行は捨てる（ここでは invalid に discord_id を返す）。
 * ルートや links が対応表でない・キー重複などファイル全体が怪しいときは例外にして何も取り込まない。</p>
 */
public final class SrpgImport {
    private SrpgImport() {}
    public static final int DISCORD_NAME_MAX = 64;
    public record Entry(String discordId, UUID uuid, String discordName) {}
    public record Result(List<Entry> entries, List<String> invalid) {}
    public static Result read(Path path) throws IOException {
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) { return read(reader); }
    }
    public static Result read(Reader reader) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(0);
        Object root = new Yaml(new SafeConstructor(options)).load(reader);
        if (root == null) return new Result(List.of(), List.of());
        if (!(root instanceof Map<?, ?> map)) throw new IllegalArgumentException("links.yml のルートは対応表です。");
        if (!map.isEmpty() && !map.containsKey("links")) throw new IllegalArgumentException("links.yml に links: がありません。");
        Object section = map.get("links");
        if (section == null) return new Result(List.of(), List.of());
        if (!(section instanceof Map<?, ?> links)) throw new IllegalArgumentException("links: は対応表です。");
        List<Entry> entries = new ArrayList<>();
        List<String> invalid = new ArrayList<>();
        for (var item : links.entrySet()) {
            String id = String.valueOf(item.getKey());
            Entry entry = entry(id, item.getValue());
            if (entry == null) invalid.add(id.length() > 40 ? id.substring(0, 40) : id);
            else entries.add(entry);
        }
        return new Result(List.copyOf(entries), List.copyOf(invalid));
    }
    private static Entry entry(String id, Object raw) {
        if (!id.matches("[0-9]{1,32}") || !(raw instanceof Map<?, ?> value)) return null;
        if (!(value.get("uuid") instanceof String uuid)) return null;
        UUID parsed;
        try { parsed = UUID.fromString(uuid); } catch (IllegalArgumentException e) { return null; }
        if (!parsed.toString().equalsIgnoreCase(uuid)) return null;
        Object rawName = value.get("name");
        String name = rawName instanceof String s ? truncate(s.strip(), DISCORD_NAME_MAX) : null;
        // SRPG は名前が無いとき discord_id を入れていた。表示名として意味が無いので NULL にする。
        if (name != null && (name.isEmpty() || name.equals(id))) name = null;
        return new Entry(id, parsed, name);
    }
    /** VARCHAR(n) は文字（コードポイント）数。サロゲートの途中で切らない。 */
    static String truncate(String s, int max) {
        if (s.codePointCount(0, s.length()) <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max));
    }
}
