package domlink.api;

import java.util.Optional;
import java.util.UUID;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** 紐付けの作成・更新・解除が確定した後に、処理した台のメインスレッドで発火する。 */
public final class LinkChangedEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();
    private final UUID uuid;
    private final Optional<Link> link;
    public LinkChangedEvent(UUID uuid, Optional<Link> link) {
        this.uuid = java.util.Objects.requireNonNull(uuid);
        this.link = java.util.Objects.requireNonNull(link);
    }
    public UUID getUuid() { return uuid; }
    public Optional<Link> getLink() { return link; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
