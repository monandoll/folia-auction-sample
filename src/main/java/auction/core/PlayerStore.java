package auction.core;

import java.util.Collection;
import java.util.Set;

/** A player's inventory and marks. Only valid on the thread that owns the player. */
public interface PlayerStore {
    Set<String> marks();

    void removeMarks(Collection<String> marks);

    /** Removes the held item and adds the mark. Changes nothing and returns false if the held item is different. */
    boolean takeFromHand(byte[] expectedItem, String mark);

    /** Adds the item and the mark. Changes nothing and returns false if the player cannot hold it now. */
    boolean give(byte[] item, String mark);

    /** Writes inventory and marks to disk. The server may log a failed write without throwing. */
    void save();
}
