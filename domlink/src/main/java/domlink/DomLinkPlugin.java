package domlink;

import domlink.api.*;
import domlink.command.LinkCommands;
import domlink.config.LinkConfig;
import domlink.core.Signature;
import domlink.db.LinkRepository;
import domlink.service.CachedLinkService;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class DomLinkPlugin extends JavaPlugin implements Listener {
    private volatile LinkConfig settings;
    private LinkRepository repository;
    private CachedLinkService links;
    private LinkCommands commands;
    private volatile boolean ready;
    private BukkitTask pollTask;
    private final String worker = UUID.randomUUID().toString().replace("-", "");
    private final AtomicBoolean polling = new AtomicBoolean();
    private final Set<UUID> notifying = ConcurrentHashMap.newKeySet();
    private final Set<CompletableFuture<?>> pending = ConcurrentHashMap.newKeySet();

    @Override public void onEnable() {
        saveDefaultConfig();
        try { settings = new LinkConfig(getConfig()); }
        catch (IllegalArgumentException e) { getLogger().severe(e.getMessage()); getServer().getPluginManager().disablePlugin(this); return; }
        warnSecret();
        if (!settings.db.looksConfigured()) {
            getLogger().severe("database の設定が空です。config.yml を埋めてください。");
            getServer().getPluginManager().disablePlugin(this); return;
        }
        repository = new LinkRepository(getLogger(), settings.db);
        links = new CachedLinkService(repository, new CachedLinkService.Runner() {
            @Override public <T> CompletableFuture<T> submit(CachedLinkService.Task<T> task) { return async(task::run); }
        });
        commands = new LinkCommands(this);
        for (String name : List.of("link", "unlink", "whois", "domlink")) {
            Objects.requireNonNull(getCommand(name)).setExecutor(commands);
            getCommand(name).setTabCompleter(commands);
        }
        getServer().getPluginManager().registerEvents(this, this);
        // 表作成も接続もメインスレッドで行わない。
        async(() -> { repository.ensureSchema(); return null; }).whenComplete((ignored, error) -> main(() -> {
            if (error != null) {
                logFailure("DB の初期化", error);
                getServer().getPluginManager().disablePlugin(this); return;
            }
            ready = true;
            getServer().getServicesManager().register(LinkService.class, links, this, ServicePriority.Normal);
            startPoll();
            notifyMany(Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList());
            getLogger().info("DomLink 1.0.0 の初期化が完了しました。");
        }));
    }
    @Override public void onDisable() {
        ready = false;
        if (pollTask != null) pollTask.cancel();
        getServer().getServicesManager().unregisterAll(this);
        for (CompletableFuture<?> future : pending) future.completeExceptionally(new CancellationException("DomLink 停止"));
        pending.clear();
        if (links != null) links.invalidate();
        if (repository != null) repository.close();
    }
    public boolean ready() { return ready; }
    public LinkConfig settings() { return settings; }
    public LinkRepository repository() { return repository; }
    public CachedLinkService links() { return links; }
    /** メインスレッドのみ。接続先とプールは起動時の値を維持する。 */
    public void reloadSettings() {
        reloadConfig();
        LinkConfig next = new LinkConfig(getConfig());
        settings = next;
        warnSecret();
        startPoll();
    }
    public void changed(UUID uuid, Optional<Link> link) {
        links.invalidate();
        main(() -> {
            Bukkit.getPluginManager().callEvent(new LinkChangedEvent(uuid, link));
            if (link.isPresent()) notifyOnline(uuid);
        });
    }
    @FunctionalInterface public interface Work<T> { T run() throws Exception; }
    public <T> CompletableFuture<T> async(Work<T> work) {
        CompletableFuture<T> future = new CompletableFuture<>();
        pending.add(future);
        future.whenComplete((result, error) -> pending.remove(future));
        if (!isEnabled()) { future.completeExceptionally(new CancellationException("DomLink 停止")); return future; }
        try {
            Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
                if (future.isDone()) return;
                try { future.complete(work.run()); } catch (Exception | LinkageError e) { future.completeExceptionally(e); }
            });
        } catch (RuntimeException e) { future.completeExceptionally(e); }
        return future;
    }
    public void main(Runnable runnable) {
        if (!isEnabled()) return;
        if (Bukkit.isPrimaryThread()) runnable.run();
        else {
            try { Bukkit.getScheduler().runTask(this, () -> { if (isEnabled()) runnable.run(); }); }
            catch (org.bukkit.plugin.IllegalPluginAccessException ignored) { /* 停止と競合した。 */ }
        }
    }
    public void logFailure(String operation, Throwable error) {
        Throwable cause = error;
        while (cause.getCause() != null) cause = cause.getCause();
        // SQLや例外本文には資格情報・署名・コードが混ざり得るため、型とエラー番号のみ。
        String detail = cause instanceof java.sql.SQLException sql ? "SQL error=" + sql.getErrorCode() : cause.getClass().getSimpleName();
        getLogger().warning(operation + "に失敗しました（" + detail + "）。");
    }
    @EventHandler public void onJoin(PlayerJoinEvent event) {
        if (!ready) return;
        UUID uuid = event.getPlayer().getUniqueId();
        String name = event.getPlayer().getName();
        // 改名を dom_links.mc_name に反映してから通知する（名前で引くコマンドが旧名・別人に当たらないように）。
        async(() -> repository.refreshName(uuid, name)).whenComplete((renamed, error) -> {
            if (error != null && ready) logFailure("MCID の更新", error);
            else if (Boolean.TRUE.equals(renamed)) links.invalidate();
            main(() -> notifyOnline(uuid));
        });
    }
    @EventHandler public void onQuit(PlayerQuitEvent event) { commands.forget(event.getPlayer().getUniqueId()); }

    private void warnSecret() {
        if (!Signature.usableSecret(settings.secret)) getLogger().warning("requests.bot-secret が空または32バイト未満なので、依頼表を処理しません。");
    }
    private void startPoll() {
        if (pollTask != null) pollTask.cancel();
        pollTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!ready || !polling.compareAndSet(false, true)) return;
            List<UUID> online = Bukkit.getOnlinePlayers().stream().map(Player::getUniqueId).toList();
            LinkConfig config = settings;
            async(() -> {
                if (Signature.usableSecret(config.secret)) {
                    repository.timeoutStale();
                    for (long id : repository.pick(worker, 10)) {
                        if (!ready) break;
                        LinkRepository.Outcome result = repository.process(id, worker, config.secret);
                        result.changed().ifPresent(link -> changed(link.uuid(), Optional.of(link)));
                    }
                }
                return null;
            }).whenComplete((result, error) -> {
                polling.set(false);
                if (error != null && ready) logFailure("依頼表の処理", error);
                main(() -> notifyMany(online));
            });
        }, 20L, settings.pollTicks);
    }
    public void notifyOnline(UUID uuid) { notifyMany(List.of(uuid)); }
    private void notifyMany(List<UUID> candidates) {
        if (!ready) return;
        List<UUID> selected = new ArrayList<>();
        for (UUID uuid : candidates) if (Bukkit.getPlayer(uuid) != null && notifying.add(uuid)) selected.add(uuid);
        if (selected.isEmpty()) return;
        // 人数ぶんの非同期タスクを作らず、1本で順に流してプール待ちのスレッドを増やさない。
        async(() -> {
            Set<UUID> due = repository.pendingNotices(selected);
            for (UUID uuid : selected) {
                if (!ready) break;
                if (due.contains(uuid) && repository.deliverNotice(uuid, this::deliverOnMain)) links.invalidate();
                notifying.remove(uuid);
            }
            return null;
        }).whenComplete((ignored, error) -> {
            selected.forEach(notifying::remove);
            if (error != null && ready) logFailure("紐付け通知", error);
        });
    }
    private boolean deliverOnMain(Link link) {
        CompletableFuture<Boolean> delivered = new CompletableFuture<>();
        pending.add(delivered);
        main(() -> {
            if (delivered.isDone()) return;
            Player player = Bukkit.getPlayer(link.uuid());
            if (player == null || !player.isOnline() || !ready) { delivered.complete(false); return; }
            String name = link.discordName() == null || link.discordName().isBlank() ? link.discordId() : link.discordName();
            player.sendMessage(settings.message("notified", "Discord（{name}）と紐付けました。").replace("{name}", name));
            delivered.complete(true);
        });
        try { return delivered.get(5, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        catch (ExecutionException | TimeoutException | CancellationException e) { return false; }
        finally { delivered.cancel(false); pending.remove(delivered); }
    }
}
