package auction.bukkit;

import auction.core.PlayerStore;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataType;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Marks live in the player's PersistentDataContainer, which is saved in the same file as the inventory. */
final class BukkitPlayerStore implements PlayerStore {
    private final Player player;
    private final NamespacedKey key;

    BukkitPlayerStore(Player player, NamespacedKey key) {
        this.player = player;
        this.key = key;
    }

    @Override
    public Set<String> marks() {
        List<String> saved = player.getPersistentDataContainer().get(key, PersistentDataType.LIST.strings());
        return saved == null ? new HashSet<>() : new HashSet<>(saved);
    }

    @Override
    public void removeMarks(Collection<String> marks) {
        Set<String> remaining = marks();
        remaining.removeAll(marks);
        write(remaining);
    }

    @Override
    public boolean takeFromHand(byte[] expectedItem, String mark) {
        PlayerInventory inventory = player.getInventory();
        ItemStack held = inventory.getItemInMainHand();
        if (player.isDead() || held.isEmpty() || !held.equals(ItemStack.deserializeBytes(expectedItem))) {
            return false;
        }
        inventory.setItemInMainHand(null);
        addMark(mark);
        return true;
    }

    @Override
    public boolean give(byte[] item, String mark) {
        ItemStack stack = ItemStack.deserializeBytes(item);
        PlayerInventory inventory = player.getInventory();
        int slot = inventory.firstEmpty();
        // Items given to a dead player are lost on respawn.
        if (slot < 0 || player.isDead()) {
            return false;
        }
        inventory.setItem(slot, stack);
        addMark(mark);
        return true;
    }

    @Override
    public void save() {
        player.saveData();
    }

    private void addMark(String mark) {
        Set<String> marks = marks();
        marks.add(mark);
        write(marks);
    }

    private void write(Set<String> marks) {
        if (marks.isEmpty()) {
            player.getPersistentDataContainer().remove(key);
        } else {
            player.getPersistentDataContainer().set(key, PersistentDataType.LIST.strings(), List.copyOf(marks));
        }
    }
}
