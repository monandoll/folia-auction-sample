package auction.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

/** Sits between the plugin and MariaDB and cuts the connection at one chosen moment. */
final class LossyProxy implements AutoCloseable {
    enum Loss {
        /** The next request never reaches MariaDB. */
        REQUEST,
        /** MariaDB handles the next request, but its answer never arrives. */
        ANSWER
    }

    final AtomicReference<Loss> next = new AtomicReference<>();
    volatile String affectedRequest = "";
    private final ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    private final String host;
    private final int port;

    LossyProxy(String host, int port) throws IOException {
        this.host = host;
        this.port = port;
        Thread.startVirtualThread(this::accept);
    }

    int port() {
        return listener.getLocalPort();
    }

    private void accept() {
        while (!listener.isClosed()) {
            try {
                Socket client = listener.accept();
                Socket server = new Socket(host, port);
                client.setTcpNoDelay(true);
                server.setTcpNoDelay(true);
                new Link(client, server).start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private final class Link {
        private final Socket client;
        private final Socket server;
        private volatile boolean dropAnswer;

        Link(Socket client, Socket server) {
            this.client = client;
            this.server = server;
        }

        void start() {
            Thread.startVirtualThread(() -> pump(client, server, true));
            Thread.startVirtualThread(() -> pump(server, client, false));
        }

        private void pump(Socket from, Socket to, boolean isRequest) {
            byte[] buffer = new byte[65_536];
            try (from; to; InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                for (int length = in.read(buffer); length >= 0; length = in.read(buffer)) {
                    if (isRequest) {
                        Loss loss = next.getAndSet(null);
                        if (loss != null) {
                            affectedRequest = new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
                        }
                        if (loss == Loss.REQUEST) {
                            return;
                        }
                        dropAnswer |= loss == Loss.ANSWER;
                    } else if (dropAnswer) {
                        return;
                    }
                    out.write(buffer, 0, length);
                    out.flush();
                }
            } catch (IOException e) {
                // The other side closed the connection.
            }
        }
    }

    @Override
    public void close() throws IOException {
        listener.close();
    }
}
