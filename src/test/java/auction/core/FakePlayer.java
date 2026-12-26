package auction.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Like the real player file: inventory and marks are written together, and unsaved changes die with the JVM. */
final class FakePlayer implements PlayerStore {
    private final Path file;
    private final int capacity;
    private final List<String> items = new ArrayList<>();
    private final Set<String> marks = new HashSet<>();

    FakePlayer(Path file, int capacity) {
        this.file = file;
        this.capacity = capacity;
        if (Files.exists(file)) {
            try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
                for (int i = in.readInt(); i > 0; i--) {
                    items.add(in.readUTF());
                }
                for (int i = in.readInt(); i > 0; i--) {
                    marks.add(in.readUTF());
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    synchronized List<String> items() {
        return List.copyOf(items);
    }

    synchronized void put(String item) {
        items.add(item);
    }

    synchronized void drop(String item) {
        items.remove(item);
    }

    @Override
    public synchronized Set<String> marks() {
        return new HashSet<>(marks);
    }

    @Override
    public synchronized void removeMarks(Collection<String> finished) {
        marks.removeAll(finished);
    }

    @Override
    public synchronized boolean takeFromHand(byte[] expectedItem, String mark) {
        if (!items.remove(new String(expectedItem, StandardCharsets.UTF_8))) {
            return false;
        }
        marks.add(mark);
        return true;
    }

    @Override
    public synchronized boolean give(byte[] item, String mark) {
        if (items.size() >= capacity) {
            return false;
        }
        items.add(new String(item, StandardCharsets.UTF_8));
        marks.add(mark);
        return true;
    }

    @Override
    public synchronized void save() {
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(temporary))) {
                out.writeInt(items.size());
                for (String item : items) {
                    out.writeUTF(item);
                }
                out.writeInt(marks.size());
                for (String mark : marks) {
                    out.writeUTF(mark);
                }
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
