package auction.core;

import java.util.UUID;

/** Marks are saved in the same player file as the inventory, so both survive or roll back together. */
public final class Marks {
    private static final String DELIVERY = "d:";
    private static final String LISTING = "l:";

    private Marks() {
    }

    public static String delivery(UUID id) {
        return DELIVERY + id;
    }

    public static String listing(long id) {
        return LISTING + id;
    }

    static boolean isDelivery(String mark) {
        return mark.startsWith(DELIVERY);
    }

    static UUID deliveryId(String mark) {
        return UUID.fromString(mark.substring(DELIVERY.length()));
    }

    static long listingId(String mark) {
        return Long.parseLong(mark.substring(LISTING.length()));
    }
}
