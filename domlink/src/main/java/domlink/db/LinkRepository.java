package domlink.db;

import domlink.api.Link;
import domlink.config.LinkConfig;
import domlink.core.CodeGenerator;
import domlink.core.RequestRules;
import domlink.core.Signature;
import domlink.core.SrpgImport;
import domlink.ops.Json;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.logging.Logger;

/** 全メソッドはブロックする。呼出元は必ず非同期スレッド。 */
public final class LinkRepository extends Db {
    private final CodeGenerator codes = new CodeGenerator();
    public record Issued(Optional<Link> link, String code) {}
    public record Request(long id, String discordId, String discordName, String code, String nonce,
                          String sig, Instant createdAt) {}
    public record Outcome(Optional<Link> changed) {}
    public record ImportResult(int imported, int skipped, List<Map<String, Object>> conflicts, List<Link> changed) {}

    public LinkRepository(Logger log, LinkConfig.DbSettings settings) { super(log, settings, false); }

    public void ensureSchema() throws SQLException {
        run(c -> {
            // TIMESTAMP NOT NULL には必ず明示の DEFAULT を付ける。MariaDB 10.10 未満の既定
            // （explicit_defaults_for_timestamp=OFF）では、DEFAULT の無い最初の TIMESTAMP 列に
            // ON UPDATE CURRENT_TIMESTAMP が黙って付き、notified 等の UPDATE で linked_at が書き換わる。
            execute(c, "CREATE TABLE IF NOT EXISTS dom_links (mc_uuid CHAR(36) PRIMARY KEY, mc_name VARCHAR(16) NOT NULL, "
                + "discord_id VARCHAR(32) NOT NULL UNIQUE, discord_name VARCHAR(64) NULL, linked_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), "
                + "updated_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), notified TINYINT NOT NULL DEFAULT 0) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
            execute(c, "CREATE TABLE IF NOT EXISTS dom_link_codes (code CHAR(8) PRIMARY KEY, mc_uuid CHAR(36) NOT NULL, "
                + "mc_name VARCHAR(16) NOT NULL, expires_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3), used_at TIMESTAMP(3) NULL, "
                + "KEY(mc_uuid)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
            execute(c, "CREATE TABLE IF NOT EXISTS dom_link_requests (id BIGINT AUTO_INCREMENT PRIMARY KEY, discord_id VARCHAR(32) NOT NULL, "
                + "discord_name VARCHAR(64) NOT NULL, code VARCHAR(16) NOT NULL, nonce CHAR(32) NOT NULL UNIQUE, sig CHAR(64) NOT NULL, "
                + "state VARCHAR(8) NOT NULL DEFAULT 'PENDING', result TEXT NULL, picked_by VARCHAR(32) NULL, "
                + "created_at TIMESTAMP(3) DEFAULT CURRENT_TIMESTAMP(3), done_at TIMESTAMP(3) NULL, "
                + "KEY(state,id), KEY(discord_id,created_at)) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin");
            // 既存表を使う場合も1060/1061だけを無視し、それ以外は起動失敗にする。
            try { execute(c, "ALTER TABLE dom_links ADD COLUMN notified TINYINT NOT NULL DEFAULT 0"); }
            catch (SQLException e) { if (e.getErrorCode() != 1060 && e.getErrorCode() != 1061) throw e; }
            update(c, "DELETE FROM dom_link_requests WHERE done_at < DATE_SUB(CURRENT_TIMESTAMP(3), INTERVAL 30 DAY) AND state IN ('OK','ERR')");
        });
    }

    public Optional<Link> byUuid(UUID uuid) throws SQLException {
        return call(c -> find(c, "mc_uuid=?", uuid.toString()));
    }
    public Optional<Link> byDiscord(String discordId) throws SQLException {
        return call(c -> find(c, "discord_id=?", discordId));
    }
    public Optional<Link> byName(String mcName) throws SQLException {
        return call(c -> find(c, "LOWER(mc_name)=LOWER(?)", mcName));
    }

    /** 再発行で古いコードを全て削除。同行がまだ無いときも台間のロックで直列化する。 */
    public Issued issue(UUID uuid, String name, int ttlMinutes) throws SQLException {
        return mutation(c -> {
            Optional<Link> link = find(c, "mc_uuid=?", uuid.toString());
            if (link.isPresent()) return new Issued(link, null);
            update(c, "DELETE FROM dom_link_codes WHERE mc_uuid=?", uuid.toString());
            for (int i = 0; i < 16; i++) {
                String code = codes.generate();
                try {
                    update(c, "INSERT INTO dom_link_codes(code,mc_uuid,mc_name,expires_at) VALUES(?,?,?,DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? MINUTE))",
                        code, uuid.toString(), name, ttlMinutes);
                    return new Issued(Optional.empty(), code);
                } catch (SQLException e) { if (e.getErrorCode() != 1062) throw e; }
            }
            throw new SQLException("コード生成が衝突しました。");
        });
    }
    public Optional<Link> unlink(UUID uuid) throws SQLException {
        return mutation(c -> {
            Optional<Link> previous = find(c, "mc_uuid=?", uuid.toString());
            update(c, "DELETE FROM dom_link_codes WHERE mc_uuid=?", uuid.toString());
            update(c, "DELETE FROM dom_links WHERE mc_uuid=?", uuid.toString());
            return previous;
        });
    }
    public Optional<Link> unlinkConfirmed(Link expected) throws SQLException {
        return mutation(c -> {
            Optional<Link> current = find(c, "mc_uuid=?", expected.uuid().toString());
            if (current.isEmpty() || !current.get().discordId().equals(expected.discordId())
                || !current.get().linkedAt().equals(expected.linkedAt())) return Optional.empty();
            return unlink(expected.uuid());
        });
    }
    public Optional<Link> unlinkByName(String name) throws SQLException {
        return mutation(c -> {
            Optional<Link> previous = find(c, "LOWER(mc_name)=LOWER(?)", name);
            if (previous.isPresent()) unlink(previous.get().uuid());
            return previous;
        });
    }

    /** Bot専用のINSERTは行わない。取得のUPDATEを通した台だけが処理する。 */
    public List<Long> pick(String worker, int batch) throws SQLException {
        return call(c -> {
            List<Long> pending = new ArrayList<>(), picked = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id FROM dom_link_requests WHERE state='PENDING' ORDER BY id LIMIT ?")) {
                ps.setInt(1, batch);
                try (ResultSet rs = ps.executeQuery()) { while (rs.next()) pending.add(rs.getLong(1)); }
            }
            for (long id : pending) {
                String running = Json.write(Map.of("pickedAtEpochMs", now(c).toEpochMilli()));
                if (update(c, "UPDATE dom_link_requests SET state='RUNNING',picked_by=?,result=? WHERE id=? AND state='PENDING'",
                    worker, running, id) == 1) picked.add(id);
            }
            return picked;
        });
    }

    public Outcome process(long id, String worker, String secret) throws SQLException {
        return mutation(c -> {
            Request r;
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM dom_link_requests WHERE id=? AND state='RUNNING' AND picked_by=? FOR UPDATE")) {
                bind(ps, id, worker);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return new Outcome(Optional.empty());
                    r = new Request(id, rs.getString("discord_id"), rs.getString("discord_name"), rs.getString("code"),
                        rs.getString("nonce"), rs.getString("sig"), instant(rs, "created_at"));
                }
            }
            Instant now = now(c);
            boolean signature = Signature.verify(secret, r.discordId(), r.discordName(), r.code(), r.nonce(), r.sig());
            // 検査順序を守り、署名の不正な依頼ではコード表や紐付け表を読まない。
            String reject = RequestRules.reject(new RequestRules.Facts(signature, r.createdAt(), now, 0, true, false, now.plusSeconds(1), false, false));
            if (reject != null) { fail(c, id, reject); return new Outcome(Optional.empty()); }
            int failures;
            try (PreparedStatement ps = c.prepareStatement("SELECT COUNT(*) FROM dom_link_requests WHERE discord_id=? AND state='ERR' AND done_at>=DATE_SUB(CURRENT_TIMESTAMP(3),INTERVAL 10 MINUTE)")) {
                ps.setString(1, r.discordId());
                try (ResultSet rs = ps.executeQuery()) { rs.next(); failures = rs.getInt(1); }
            }
            if (failures >= 5) { fail(c, id, "rate_limited"); return new Outcome(Optional.empty()); }
            UUID uuid = null;
            String name = null;
            Instant expires = null, used = null;
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM dom_link_codes WHERE code=? FOR UPDATE")) {
                ps.setString(1, r.code());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        uuid = UUID.fromString(rs.getString("mc_uuid")); name = rs.getString("mc_name");
                        expires = instant(rs, "expires_at"); used = instant(rs, "used_at");
                    }
                }
            }
            reject = RequestRules.reject(new RequestRules.Facts(true, r.createdAt(), now, failures, uuid != null, used != null, expires, false, false));
            if (reject != null) { fail(c, id, reject); return new Outcome(Optional.empty()); }
            Optional<Link> mc = find(c, "mc_uuid=?", uuid.toString());
            Optional<Link> discord = find(c, "discord_id=?", r.discordId());
            reject = RequestRules.reject(new RequestRules.Facts(true, r.createdAt(), now, failures, true, false, expires,
                mc.isPresent() && !mc.get().discordId().equals(r.discordId()),
                discord.isPresent() && !discord.get().uuid().equals(uuid)));
            if (reject != null) { fail(c, id, reject); return new Outcome(Optional.empty()); }
            if (mc.isPresent()) {
                update(c, "UPDATE dom_links SET mc_name=?,discord_name=?,updated_at=CURRENT_TIMESTAMP(3),notified=0 WHERE mc_uuid=? AND discord_id=?",
                    name, r.discordName(), uuid.toString(), r.discordId());
            } else {
                update(c, "INSERT INTO dom_links(mc_uuid,mc_name,discord_id,discord_name,linked_at,updated_at,notified) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),0)",
                    uuid.toString(), name, r.discordId(), r.discordName());
            }
            update(c, "UPDATE dom_link_codes SET used_at=CURRENT_TIMESTAMP(3) WHERE code=?", r.code());
            Link link = find(c, "mc_uuid=?", uuid.toString()).orElseThrow();
            update(c, "UPDATE dom_link_requests SET state='OK',result=?,done_at=CURRENT_TIMESTAMP(3) WHERE id=? AND state='RUNNING'",
                Json.write(Map.of("ok", true, "mcName", link.mcName(), "mcUuid", link.uuid().toString())), id);
            return new Outcome(Optional.of(link));
        });
    }

    /** result は RUNNING 中だけ開始時刻のメタデータ。完了時に SPEC の JSON に置換する。 */
    public int timeoutStale() throws SQLException {
        return mutation(c -> {
            Instant current = now(c);
            List<Long> ids = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement("SELECT id,result,created_at FROM dom_link_requests WHERE state='RUNNING' FOR UPDATE");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Instant start = instant(rs, "created_at");
                    try {
                        Object ms = Json.parseObject(rs.getString("result")).get("pickedAtEpochMs");
                        if (ms instanceof Number n) start = Instant.ofEpochMilli(n.longValue());
                    } catch (RuntimeException ignored) { /* 他バージョンの残行はcreated_atを使う。 */ }
                    if (start == null || !start.isAfter(current.minusSeconds(120))) ids.add(rs.getLong("id"));
                }
            }
            for (long id : ids) fail(c, id, "timeout");
            return ids.size();
        });
    }

    /**
     * SRPG の links.yml の取込。既にある組は飛ばし、衝突・MCID 不明は一覧で返す。既存の行は上書きしない。
     * 取り込んだ行は notified=1（SRPG で結び済みの人に「紐付けました」を出さない）。
     *
     * @param names UUID → MCID。メインスレッドで OfflinePlayer から引いたもの。無い UUID は mc_name_unknown
     */
    public ImportResult importEntries(List<SrpgImport.Entry> entries, Map<UUID, String> names) throws SQLException {
        return mutation(c -> {
            int imported = 0, skipped = 0;
            List<Map<String, Object>> conflicts = new ArrayList<>();
            List<Link> changed = new ArrayList<>();
            for (SrpgImport.Entry e : entries) {
                Optional<Link> mc = find(c, "mc_uuid=?", e.uuid().toString());
                Optional<Link> dc = find(c, "discord_id=?", e.discordId());
                if (mc.isPresent() && mc.get().discordId().equals(e.discordId())) { skipped++; continue; }
                String mcName = names.get(e.uuid());
                String code = mc.isPresent() ? "mc_linked_other" : dc.isPresent() ? "discord_linked_other"
                    : mcName == null ? "mc_name_unknown" : null;
                if (code != null) {
                    Map<String, Object> conflict = new LinkedHashMap<>();
                    conflict.put("mcUuid", e.uuid()); conflict.put("mcName", mcName); conflict.put("discordId", e.discordId());
                    conflict.put("code", code);
                    conflicts.add(conflict); continue;
                }
                update(c, "INSERT INTO dom_links(mc_uuid,mc_name,discord_id,discord_name,linked_at,updated_at,notified) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),1)",
                    e.uuid().toString(), mcName, e.discordId(), e.discordName());
                changed.add(find(c, "mc_uuid=?", e.uuid().toString()).orElseThrow()); imported++;
            }
            return new ImportResult(imported, skipped, List.copyOf(conflicts), List.copyOf(changed));
        });
    }

    /** 参加時に MCID を最新にする（改名後に /whois 名前・/domlink unlink 名前 が別人に当たらないように）。 */
    public boolean refreshName(UUID uuid, String name) throws SQLException {
        return call(c -> update(c, "UPDATE dom_links SET mc_name=? WHERE mc_uuid=? AND mc_name<>?", name, uuid.toString(), name) > 0);
    }

    /** 未通知の人だけを 1 本の SELECT（ロック無し）で絞る。毎秒、全員ぶんの FOR UPDATE を打たないため。 */
    public Set<UUID> pendingNotices(Collection<UUID> uuids) throws SQLException {
        if (uuids.isEmpty()) return Set.of();
        return call(c -> {
            Set<UUID> out = new HashSet<>();
            List<UUID> all = new ArrayList<>(uuids);
            for (int from = 0; from < all.size(); from += 500) {
                List<UUID> part = all.subList(from, Math.min(all.size(), from + 500));
                String marks = String.join(",", Collections.nCopies(part.size(), "?"));
                try (PreparedStatement ps = c.prepareStatement("SELECT mc_uuid FROM dom_links WHERE notified=0 AND mc_uuid IN (" + marks + ")")) {
                    for (int i = 0; i < part.size(); i++) ps.setString(i + 1, part.get(i).toString());
                    try (ResultSet rs = ps.executeQuery()) { while (rs.next()) out.add(UUID.fromString(rs.getString(1))); }
                }
            }
            return out;
        });
    }

    /** 行ロック中にオンライン本人へ通知し、送れたときだけ notified を更新する。
     * 通知を待つ非同期側には上限を設ける。メインスレッドからDBは呼ばない。 */
    public boolean deliverNotice(UUID uuid, java.util.function.Predicate<Link> deliver) throws SQLException {
        return inTransaction(c -> {
            Link value;
            try (PreparedStatement ps = c.prepareStatement("SELECT * FROM dom_links WHERE mc_uuid=? AND notified=0 FOR UPDATE")) {
                ps.setString(1, uuid.toString());
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) return false;
                    value = link(rs);
                }
            }
            if (!deliver.test(value)) return false;
            update(c, "UPDATE dom_links SET notified=1 WHERE mc_uuid=? AND notified=0", uuid.toString());
            return true;
        });
    }

    /** 短い変更処理を全台で直列化する。表・列を増やさず、空のUUID/Discordの競合も防ぐ。 */
    private <T> T mutation(SqlCall<T> body) throws SQLException {
        return call(c -> {
            boolean nested = !c.getAutoCommit();
            if (nested) return body.run(c);
            try (PreparedStatement ps = c.prepareStatement("SELECT GET_LOCK('domlink:mutation',10)"); ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getInt(1) != 1) throw new SQLException("DomLink の変更ロックを取得できません。");
            }
            try { return inTransaction(body); }
            finally {
                try (PreparedStatement ps = c.prepareStatement("SELECT RELEASE_LOCK('domlink:mutation')")) { ps.execute(); }
                catch (SQLException e) { c.close(); throw e; }
            }
        });
    }
    private static Optional<Link> find(Connection c, String where, String key) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT * FROM dom_links WHERE " + where + " ORDER BY updated_at DESC,mc_uuid LIMIT 1")) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? Optional.of(link(rs)) : Optional.empty(); }
        }
    }
    private static Link link(ResultSet rs) throws SQLException {
        return new Link(UUID.fromString(rs.getString("mc_uuid")), rs.getString("mc_name"), rs.getString("discord_id"),
            rs.getString("discord_name"), instant(rs, "linked_at"));
    }
    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column); return value == null ? null : value.toInstant();
    }
    private static Instant now(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT CURRENT_TIMESTAMP(3)")) {
            rs.next(); return rs.getTimestamp(1).toInstant();
        }
    }
    private static void fail(Connection c, long id, String code) throws SQLException {
        update(c, "UPDATE dom_link_requests SET state='ERR',result=?,done_at=CURRENT_TIMESTAMP(3) WHERE id=? AND state='RUNNING'",
            Json.write(Map.of("ok", false, "code", code, "message", RequestRules.message(code))), id);
    }
    private static void execute(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement()) { s.execute(sql); } }
    private static void bind(PreparedStatement ps, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
    }
    private static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) { bind(ps, args); return ps.executeUpdate(); }
    }
}
