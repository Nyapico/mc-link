package domlink.api;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public interface LinkService {
    CompletableFuture<Optional<Link>> byUuid(UUID uuid);
    CompletableFuture<Optional<Link>> byDiscord(String discordId);
    Optional<Link> cached(UUID uuid);
}
