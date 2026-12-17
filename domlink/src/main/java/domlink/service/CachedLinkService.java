package domlink.service;

import domlink.api.Link;
import domlink.api.LinkService;
import domlink.db.LinkRepository;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** 正・負双方を30秒キャッシュ。変更前に開始した読出しで古いキャッシュを復活させない。 */
public final class CachedLinkService implements LinkService {
    private record Value(Optional<Link> link, long expires) {}
    private final ConcurrentMap<UUID, Value> uuids = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Value> discords = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong();
    private final LinkRepository repository;
    @FunctionalInterface public interface Task<T> { T run() throws java.sql.SQLException; }
    public interface Runner { <T> CompletableFuture<T> submit(Task<T> task); }
    private final Runner runner;
    public CachedLinkService(LinkRepository repository, Runner runner) { this.repository = repository; this.runner = runner; }
    @Override public CompletableFuture<Optional<Link>> byUuid(UUID uuid) {
        java.util.Objects.requireNonNull(uuid);
        Value value = valid(uuids.get(uuid));
        if (value != null) return CompletableFuture.completedFuture(value.link());
        long before = generation.get();
        return runner.submit(() -> repository.byUuid(uuid)).thenApply(result -> {
            store(uuid, null, result, before); return result;
        });
    }
    @Override public CompletableFuture<Optional<Link>> byDiscord(String id) {
        java.util.Objects.requireNonNull(id);
        Value value = valid(discords.get(id));
        if (value != null) return CompletableFuture.completedFuture(value.link());
        long before = generation.get();
        return runner.submit(() -> repository.byDiscord(id)).thenApply(result -> {
            store(null, id, result, before); return result;
        });
    }
    @Override public Optional<Link> cached(UUID uuid) {
        Value value = valid(uuids.get(uuid));
        return value == null ? Optional.empty() : value.link();
    }
    public synchronized void invalidate() { generation.incrementAndGet(); uuids.clear(); discords.clear(); }
    private synchronized void store(UUID uuid, String id, Optional<Link> result, long before) {
        if (before != generation.get()) return;
        long current = System.nanoTime();
        uuids.entrySet().removeIf(e -> e.getValue().expires() <= current);
        discords.entrySet().removeIf(e -> e.getValue().expires() <= current);
        Value value = new Value(result, current + TimeUnit.SECONDS.toNanos(30));
        if (uuid != null) uuids.put(uuid, value);
        if (id != null) discords.put(id, value);
        result.ifPresent(link -> { uuids.put(link.uuid(), value); discords.put(link.discordId(), value); });
    }
    private static Value valid(Value value) { return value != null && value.expires() > System.nanoTime() ? value : null; }
}
