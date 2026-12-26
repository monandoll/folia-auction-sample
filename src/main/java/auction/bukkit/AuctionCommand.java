package auction.bukkit;

import auction.core.AuctionService;
import auction.core.AuctionService.Handover;
import auction.core.Listing;
import auction.core.PurchaseResult;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.Tag;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Locale;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

final class AuctionCommand implements CommandExecutor {
    private static final int PAGE_SIZE = 8;

    private final AuctionService service;
    private final Messages messages;
    private final long maxPrice;
    private final Logger logger;

    AuctionCommand(AuctionService service, Messages messages, long maxPrice, Logger logger) {
        this.service = service;
        this.messages = messages;
        this.maxPrice = maxPrice;
        this.logger = logger;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            messages.send(sender, "players-only");
            return true;
        }
        String action = args.length == 0 ? "list" : args[0].toLowerCase(Locale.ROOT);
        OptionalLong number = args.length < 2 ? OptionalLong.empty() : parse(args[1]);
        switch (action) {
            case "list" -> list(player, number.orElse(1));
            case "balance" -> answer(player, service.balance(player.getUniqueId()),
                    balance -> messages.send(player, "balance", money("balance", balance)));
            case "claim" -> answer(player, service.claim(player.getUniqueId()), handover -> {
                if (handover.given() == 0 && handover.waiting() == 0) {
                    messages.send(player, "nothing-to-claim");
                } else {
                    report(player, handover);
                }
            });
            case "sell", "buy", "cancel" -> {
                if (number.isEmpty()) {
                    messages.send(player, "usage");
                    return true;
                }
                switch (action) {
                    case "sell" -> sell(player, number.getAsLong());
                    case "buy" -> buy(player, number.getAsLong());
                    default -> cancel(player, number.getAsLong());
                }
            }
            default -> messages.send(player, "usage");
        }
        return true;
    }

    private void list(Player player, long page) {
        int index = Math.clamp(page - 1, 0, 100_000);
        answer(player, service.browse(player.getUniqueId(), index, PAGE_SIZE), listings -> {
            if (listings.isEmpty()) {
                messages.send(player, "list-empty");
                return;
            }
            messages.send(player, "list-header", text("page", index + 1));
            for (Listing listing : listings) {
                ItemStack item = ItemStack.deserializeBytes(listing.item());
                messages.send(player, "list-entry",
                        text("id", listing.id()),
                        Placeholder.component("item", item.effectiveName().hoverEvent(item)),
                        text("amount", item.getAmount()),
                        money("price", listing.price()),
                        text("hours", Math.max(1, listing.timeLeft().toHours())),
                        TagResolver.resolver("buy", Tag.styling(ClickEvent.runCommand("/ah buy " + listing.id()))));
            }
        });
    }

    private void sell(Player player, long price) {
        ItemStack held = player.getInventory().getItemInMainHand();
        if (held.isEmpty()) {
            messages.send(player, "hold-an-item");
            return;
        }
        if (price < 1 || price > maxPrice) {
            messages.send(player, "bad-price", money("max", maxPrice));
            return;
        }
        answer(player, service.sell(player.getUniqueId(), held.serializeAsBytes(), price), id -> {
            if (id.isPresent()) {
                messages.send(player, "listed", text("id", id.get()), money("price", price));
            } else {
                messages.send(player, "item-changed");
            }
        });
    }

    private void buy(Player player, long id) {
        answer(player, service.buy(player.getUniqueId(), id), purchase -> {
            switch (purchase.result()) {
                case PurchaseResult.Bought bought -> {
                    messages.send(player, "bought", text("id", id), money("price", bought.price()));
                    report(player, purchase.handover());
                }
                case PurchaseResult.NotAvailable() -> messages.send(player, "not-available");
                case PurchaseResult.OwnListing() -> messages.send(player, "own-listing");
                case PurchaseResult.InsufficientFunds(long balance, long price) -> messages.send(player,
                        "insufficient-funds", money("balance", balance), money("price", price));
                case PurchaseResult.Unknown() -> messages.send(player, "purchase-unknown");
            }
        });
    }

    private void cancel(Player player, long id) {
        answer(player, service.cancel(player.getUniqueId(), id), handover -> {
            if (handover.isEmpty()) {
                messages.send(player, "not-available");
                return;
            }
            messages.send(player, "cancelled", text("id", id));
            report(player, handover.get());
        });
    }

    private void report(Player player, Handover handover) {
        if (handover.given() > 0) {
            messages.send(player, "items-received", text("count", handover.given()));
        }
        if (handover.waiting() > 0) {
            messages.send(player, "items-waiting", text("count", handover.waiting()));
        }
    }

    private <T> void answer(Player player, CompletableFuture<T> future, Consumer<T> onSuccess) {
        future.thenAccept(onSuccess).exceptionally(failure -> {
            logger.log(Level.SEVERE, "Auction command failed for " + player.getName(), failure);
            messages.send(player, "error");
            return null;
        });
    }

    private static OptionalLong parse(String text) {
        try {
            return OptionalLong.of(Long.parseLong(text));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    private static TagResolver text(String name, long value) {
        return Placeholder.unparsed(name, Long.toString(value));
    }

    private static TagResolver money(String name, long value) {
        return Placeholder.unparsed(name, String.format(Locale.US, "%,d", value));
    }

    static List<String> actions() {
        return List.of("list", "sell", "buy", "cancel", "claim", "balance");
    }
}
