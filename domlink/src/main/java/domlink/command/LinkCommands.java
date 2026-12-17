package domlink.command;

import domlink.DomLinkPlugin;
import domlink.api.Link;
import domlink.core.SrpgImport;
import domlink.db.LinkRepository;
import domlink.ops.OpsCommandLine;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.*;
import org.bukkit.entity.Player;

public final class LinkCommands implements CommandExecutor, TabCompleter {
    private record Confirmation(Link link, long until) {}
    private final Map<UUID, Confirmation> confirmations = new HashMap<>();
    private final DomLinkPlugin plugin;
    public LinkCommands(DomLinkPlugin plugin) { this.plugin = plugin; }
    public void forget(UUID uuid) { confirmations.remove(uuid); }
    public static boolean isConsole(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }
    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] rawArgs) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        boolean admin = name.equals("whois") || name.equals("domlink");
        if (admin && !isConsole(sender) && !(sender instanceof Player)) {
            sender.sendMessage("このコマンドはプレイヤーまたはコンソールから実行してください。"); return true;
        }
        String id = null;
        List<String> args;
        try {
            if (admin) {
                OpsCommandLine.Parsed parsed = OpsCommandLine.parse(rawArgs);
                id = parsed.requestId(); args = parsed.args();
            } else args = List.of(rawArgs);
        } catch (IllegalArgumentException e) { reply(sender, null, false, message(e.getMessage())); return true; }
        if (!sender.hasPermission(admin ? "domlink.admin" : "domlink.link")) {
            reply(sender, id, false, message("権限がありません。")); return true;
        }
        if (!plugin.ready()) { reply(sender, id, false, message("DomLink は初期化中または停止中です。")); return true; }
        try {
            switch (name) {
                case "link" -> link(sender, args);
                case "unlink" -> unlink(sender, args);
                case "whois" -> whois(sender, args, id);
                case "domlink" -> admin(sender, args, id);
                default -> reply(sender, id, false, message("不明なコマンドです。"));
            }
        } catch (IllegalArgumentException e) { reply(sender, id, false, message(e.getMessage())); }
        return true;
    }
    private void link(CommandSender sender, List<String> args) {
        Player player = player(sender);
        if (args.size() > 1 || (!args.isEmpty() && !args.getFirst().equalsIgnoreCase("status")))
            throw new IllegalArgumentException("使い方: /link [status]");
        UUID uuid = player.getUniqueId();
        if (!args.isEmpty()) {
            finish(sender, null, plugin.async(() -> plugin.repository().byUuid(uuid)), found -> showStatus(player, found));
            return;
        }
        String name = player.getName();
        int minutes = plugin.settings().ttlMinutes;
        finish(sender, null, plugin.async(() -> plugin.repository().issue(uuid, name, minutes)), issued -> {
            if (issued.link().isPresent()) { showStatus(player, issued.link()); return; }
            String text = plugin.settings().message("code", "Discord で /link {code}（{minutes}分以内）を実行してください。")
                .replace("{code}", issued.code()).replace("{minutes}", Integer.toString(minutes));
            player.sendMessage(Component.text(text).clickEvent(ClickEvent.copyToClipboard(issued.code())));
        });
    }
    private void unlink(CommandSender sender, List<String> args) {
        Player player = player(sender);
        UUID uuid = player.getUniqueId();
        if (args.isEmpty()) {
            finish(sender, null, plugin.async(() -> plugin.repository().byUuid(uuid)), found -> {
                if (found.isEmpty()) { showStatus(player, found); return; }
                confirmations.put(uuid, new Confirmation(found.get(), System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30)));
                player.sendMessage(plugin.settings().message("unlink-confirm", "解除するには30秒以内に /unlink confirm を実行してください。"));
            }); return;
        }
        if (args.size() != 1 || !args.getFirst().equalsIgnoreCase("confirm")) throw new IllegalArgumentException("使い方: /unlink [confirm]");
        Confirmation confirmation = confirmations.remove(uuid);
        if (confirmation == null || confirmation.until() <= System.nanoTime())
            throw new IllegalArgumentException("先に /unlink を実行し、30秒以内に確認してください。");
        finish(sender, null, plugin.async(() -> {
            Optional<Link> previous = plugin.repository().unlinkConfirmed(confirmation.link());
            previous.ifPresent(link -> plugin.changed(uuid, Optional.empty()));
            return previous;
        }), found -> player.sendMessage(found.isPresent() ? plugin.settings().message("unlinked", "Discord の紐付けを解除しました。")
            : "紐付けが変わったか、既に解除されています。/unlink からやり直してください。"));
    }
    private void whois(CommandSender sender, List<String> args, String id) {
        CompletableFuture<Optional<Link>> future;
        if (args.size() == 1) {
            String name = mcName(args.getFirst());
            UUID known = knownUuid(name);
            future = known != null ? plugin.async(() -> plugin.repository().byUuid(known))
                : plugin.async(() -> plugin.repository().byName(name));
        } else if (args.size() == 2 && args.getFirst().equalsIgnoreCase("discord")) {
            String discord = args.get(1);
            if (!discord.matches("[0-9]{1,32}")) throw new IllegalArgumentException("Discord IDが不正です。");
            future = plugin.async(() -> plugin.repository().byDiscord(discord));
        } else throw new IllegalArgumentException("使い方: /whois <MCID> または /whois discord <ID>");
        finish(sender, id, future, found -> {
            if (found.isEmpty()) { reply(sender, id, true, Map.of("linked", false, "message", "なし")); return; }
            Link link = found.get();
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("linked", true); result.put("mcUuid", link.uuid()); result.put("mcName", link.mcName());
            result.put("discordId", link.discordId()); result.put("discordName", link.discordName()); result.put("linkedAt", link.linkedAt());
            result.put("message", link.mcName() + " → Discord ID: " + link.discordId() + " / 名前: " + displayName(link) + " / 紐付け日時: " + link.linkedAt());
            reply(sender, id, true, result);
        });
    }
    private void admin(CommandSender sender, List<String> args, String id) {
        if (args.isEmpty()) throw new IllegalArgumentException("使い方: /domlink <unlink|import-srpg|reload>");
        switch (args.getFirst().toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                if (args.size() != 1) throw new IllegalArgumentException("使い方: /domlink reload");
                plugin.reloadSettings();
                reply(sender, id, true, message(plugin.settings().message("reloaded", "設定を読み直しました（DB 接続を除く）。")));
            }
            case "unlink" -> {
                if (args.size() != 2) throw new IllegalArgumentException("使い方: /domlink unlink <MCID>");
                String name = mcName(args.get(1));
                UUID known = knownUuid(name);
                finish(sender, id, plugin.async(() -> {
                    Optional<Link> removed = known != null ? plugin.repository().unlink(known) : plugin.repository().unlinkByName(name);
                    removed.ifPresent(link -> plugin.changed(link.uuid(), Optional.empty())); return removed;
                }), removed -> reply(sender, id, true, Map.of("unlinked", removed.isPresent(), "mcName", name,
                    "message", removed.isPresent() ? "紐付けを解除しました。" : "なし")));
            }
            case "import-srpg" -> {
                if (!isConsole(sender)) throw new IllegalArgumentException("import-srpg はコンソール専用です。");
                if (args.size() < 2) throw new IllegalArgumentException("使い方: /domlink import-srpg <links.yml のパス>");
                String pathText = String.join(" ", args.subList(1, args.size()));
                if (pathText.length() >= 2 && pathText.startsWith("\"") && pathText.endsWith("\"")) pathText = pathText.substring(1, pathText.length() - 1);
                Path path = Path.of(pathText);
                finish(sender, id, plugin.async(() -> {
                    try { return SrpgImport.read(path); }
                    catch (java.io.IOException e) { throw new IllegalArgumentException("links.yml を読めません（" + e.getClass().getSimpleName() + "）。"); }
                }), parsed -> {
                    // links.yml の name は Discord 名。MCID はこの台の usercache から UUID で引く（メインスレッド）。
                    Map<UUID, String> names = new HashMap<>();
                    for (SrpgImport.Entry entry : parsed.entries()) {
                        String known = org.bukkit.Bukkit.getOfflinePlayer(entry.uuid()).getName();
                        if (known != null && known.length() <= 16) names.put(entry.uuid(), known);
                    }
                    finish(sender, id, plugin.async(() -> {
                        LinkRepository.ImportResult imported = plugin.repository().importEntries(parsed.entries(), names);
                        for (Link link : imported.changed()) plugin.changed(link.uuid(), Optional.of(link));
                        return imported;
                    }), imported -> reply(sender, id, true, Map.of("imported", imported.imported(), "skipped", imported.skipped(),
                        "conflicts", imported.conflicts(), "invalid", parsed.invalid(), "message", "SRPG の取込が完了しました。")));
                });
            }
            default -> throw new IllegalArgumentException("使い方: /domlink <unlink|import-srpg|reload>");
        }
    }
    private <T> void finish(CommandSender sender, String id, CompletableFuture<T> future, Consumer<T> success) {
        future.whenComplete((value, error) -> plugin.main(() -> {
            if (sender instanceof Player player && !player.isOnline()) return;
            Throwable cause = error instanceof java.util.concurrent.CompletionException && error.getCause() != null ? error.getCause() : error;
            if (cause instanceof IllegalArgumentException bad) {
                reply(sender, id, false, message(bad.getMessage()));   // こちらで組んだ文言だけ。秘匿値は含まない
            } else if (error != null) {
                plugin.logFailure("コマンド", error);
                reply(sender, id, false, message(plugin.settings().message("error", "処理に失敗しました。時間をおいて再試行してください。")));
            } else success.accept(value);
        }));
    }
    private void showStatus(Player player, Optional<Link> link) {
        player.sendMessage(link.map(value -> plugin.settings().message("linked", "Discord（{name}）と紐付いています。")
            .replace("{name}", displayName(value))).orElseGet(() -> plugin.settings().message("none", "Discord の紐付けはありません。")));
    }
    private void reply(CommandSender sender, String id, boolean ok, Map<String, Object> result) {
        if (isConsole(sender)) plugin.getLogger().info(OpsCommandLine.line(id, ok, result));
        else sender.sendMessage(String.valueOf(result.getOrDefault("message", ok ? "完了しました。" : "処理に失敗しました。")));
    }
    private static Map<String, Object> message(String text) { return Map.of("message", text); }
    private static String displayName(Link link) { return link.discordName() == null || link.discordName().isBlank() ? link.discordId() : link.discordName(); }
    private static String mcName(String text) {
        if (!text.matches("[A-Za-z0-9_]{1,16}")) throw new IllegalArgumentException("MCIDが不正です。"); return text;
    }
    /** メインスレッド専用。今の名前の持ち主（オンライン → この台の usercache）。分からなければ null。 */
    private static UUID knownUuid(String name) {
        Player online = org.bukkit.Bukkit.getPlayerExact(name);
        if (online != null) return online.getUniqueId();
        org.bukkit.OfflinePlayer cached = org.bukkit.Bukkit.getOfflinePlayerIfCached(name);
        return cached == null ? null : cached.getUniqueId();
    }
    private static Player player(CommandSender sender) {
        if (!(sender instanceof Player player)) throw new IllegalArgumentException("このコマンドはプレイヤー専用です。"); return player;
    }
    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        String name = command.getName().toLowerCase(Locale.ROOT);
        if (name.equals("whois") || name.equals("domlink")) {
            if (!sender.hasPermission("domlink.admin")) return List.of();
        } else if (!sender.hasPermission("domlink.link")) return List.of();
        List<String> candidates = args.length == 1 ? switch (name) {
            case "link" -> List.of("status"); case "unlink" -> List.of("confirm");
            case "domlink" -> isConsole(sender) ? List.of("unlink", "import-srpg", "reload") : List.of("unlink", "reload");
            case "whois" -> List.of("discord"); default -> List.of();
        } : List.of();
        String prefix = args.length == 0 ? "" : args[args.length - 1].toLowerCase(Locale.ROOT);
        return candidates.stream().filter(candidate -> candidate.startsWith(prefix)).toList();
    }
}
