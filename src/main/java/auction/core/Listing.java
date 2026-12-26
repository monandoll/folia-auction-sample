package auction.core;

import java.time.Duration;
import java.util.UUID;

public record Listing(long id, UUID seller, byte[] item, long price, Duration timeLeft) {
}
