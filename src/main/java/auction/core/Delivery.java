package auction.core;

import java.util.UUID;

/** An item owed to a player: a purchase, or a returned listing. */
public record Delivery(UUID id, byte[] item) {
}
