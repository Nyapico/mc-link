package domlink.api;

import java.time.Instant;
import java.util.UUID;

public record Link(UUID uuid, String mcName, String discordId, String discordName, Instant linkedAt) {}
