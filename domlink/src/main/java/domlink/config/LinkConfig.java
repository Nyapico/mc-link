package domlink.config;

import java.util.HashMap;
import java.util.Map;
import org.bukkit.configuration.ConfigurationSection;

public final class LinkConfig {
    public static final class DbSettings {
        public final String host, database, username, password, characterEncoding, serverTimezone;
        public final int port, poolSize;
        public final boolean useSSL, allowPublicKeyRetrieval;
        public DbSettings(ConfigurationSection root) {
            host = root.getString("database.host", "localhost");
            port = root.getInt("database.port", 3306);
            database = root.getString("database.database", "minecraft");
            username = root.getString("database.username", "");
            password = root.getString("database.password", "");
            useSSL = root.getBoolean("database.useSSL", false);
            allowPublicKeyRetrieval = root.getBoolean("database.allowPublicKeyRetrieval", true);
            characterEncoding = root.getString("database.characterEncoding", "UTF-8");
            serverTimezone = root.getString("database.serverTimezone", "Asia/Tokyo");
            poolSize = Math.max(1, Math.min(32, root.getInt("database.pool-size", 8)));
        }
        public String jdbcUrl() {
            return "jdbc:mysql://" + host + ":" + port + "/" + database + "?useSSL=" + useSSL
                + "&allowPublicKeyRetrieval=" + allowPublicKeyRetrieval + "&characterEncoding=" + characterEncoding
                + "&serverTimezone=" + serverTimezone + "&connectTimeout=10000&socketTimeout=15000";
        }
        public boolean looksConfigured() { return !database.isEmpty() && !username.isEmpty(); }
    }
    public final DbSettings db;
    public final String secret;
    public final long pollTicks;
    public final int ttlMinutes;
    private final Map<String, String> messages;
    public LinkConfig(ConfigurationSection root) {
        db = new DbSettings(root);
        secret = root.getString("requests.bot-secret", "");
        pollTicks = Math.max(1, root.getLong("requests.poll-ticks", 20));
        // CHAR(8) と Discord 側の仕様を守る。長さの変更は拒否する。
        if (root.getInt("code.length", 8) != 8) throw new IllegalArgumentException("code.length は8固定です。");
        ttlMinutes = root.getInt("code.ttl-minutes", 10);
        if (ttlMinutes < 1 || ttlMinutes > 1440) throw new IllegalArgumentException("code.ttl-minutes は1〜1440です。");
        Map<String, String> m = new HashMap<>();
        ConfigurationSection section = root.getConfigurationSection("messages");
        if (section != null) for (String key : section.getKeys(false)) m.put(key, section.getString(key, ""));
        messages = Map.copyOf(m);
    }
    public String message(String key, String fallback) { return messages.getOrDefault(key, fallback); }
}
