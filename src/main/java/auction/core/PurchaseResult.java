package auction.core;

public sealed interface PurchaseResult {
    record Bought(Delivery delivery, long price) implements PurchaseResult {
    }

    record NotAvailable() implements PurchaseResult {
    }

    record OwnListing() implements PurchaseResult {
    }

    record InsufficientFunds(long balance, long price) implements PurchaseResult {
    }

    /** The database stopped answering during COMMIT. If the sale went through, the item is still owed. */
    record Unknown() implements PurchaseResult {
    }
}
