package dev.tcprelay.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.StandardSocketOptions;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class RelayServer implements Closeable {
    private static final int MAX_SESSIONS = 64;
    private static final int BUFFER_SIZE = 16 * 1024;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final RelayConfig config;
    private final Runnable changed;
    private final Object lifecycle = new Object();
    private final Set<Session> sessions = new HashSet<>();
    private final AtomicLong failedConnections = new AtomicLong();
    private final ExecutorService workers = Executors.newCachedThreadPool(task ->
            new Thread(task, "tcp-relay-session"));

    private volatile boolean closed;
    private volatile InetSocketAddress listeningAddress;
    private ServerSocketChannel listener;

    public RelayServer(RelayConfig config, Runnable changed) {
        this.config = config;
        this.changed = changed;
    }

    /** Binds and serves on the calling thread until closed or the listener fails. */
    public void serve() throws IOException {
        try (ServerSocketChannel socket = ServerSocketChannel.open()) {
            synchronized (lifecycle) {
                if (closed) {
                    return;
                }
                listener = socket;
            }
            socket.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            socket.bind(config.listen);
            listeningAddress = (InetSocketAddress) socket.getLocalAddress();
            changed.run();

            while (!closed) {
                admit(socket.accept());
            }
        } catch (IOException error) {
            if (!closed) {
                throw error;
            }
        } finally {
            close();
            try {
                workers.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public InetSocketAddress listeningAddress() {
        return listeningAddress;
    }

    public int activeConnections() {
        synchronized (lifecycle) {
            return sessions.size();
        }
    }

    public long failedConnections() {
        return failedConnections.get();
    }

    private void admit(SocketChannel socket) {
        synchronized (lifecycle) {
            if (!closed && sessions.size() < MAX_SESSIONS) {
                Session session = new Session(socket);
                sessions.add(session);
                workers.execute(session::run);
            } else {
                TcpDialer.closeQuietly(socket);
                if (!closed) {
                    failedConnections.incrementAndGet();
                }
            }
        }
        changed.run();
    }

    @Override
    public void close() {
        ServerSocketChannel server;
        List<Session> open;
        synchronized (lifecycle) {
            if (closed) {
                return;
            }
            closed = true;
            server = listener;
            open = new ArrayList<>(sessions);
            workers.shutdown();
        }
        if (server != null) {
            TcpDialer.closeQuietly(server);
        }
        for (Session session : open) {
            session.close();
        }
    }

    private void excludeListener(AddressPool.Selection selection, InetSocketAddress accepted) {
        if (accepted.getPort() != config.targetPort) {
            return;
        }
        selection.exclude(accepted.getAddress());
        InetAddress bound = config.listen.getAddress();
        if (!bound.isAnyLocalAddress()) {
            selection.exclude(bound);
            return;
        }
        selection.excludeIpv4Loopback();
        selection.exclude(IpLiteral.parse("::1"));
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                Enumeration<InetAddress> addresses = interfaces.nextElement().getInetAddresses();
                while (addresses.hasMoreElements()) {
                    selection.exclude(addresses.nextElement());
                }
            }
        } catch (SocketException ignored) {
            // The address of the accepted socket is still excluded.
        }
    }

    private final class Session {
        private final SocketChannel client;
        private final TcpDialer dialer = new TcpDialer();
        private final AtomicInteger openDirections = new AtomicInteger(2);

        Session(SocketChannel client) {
            this.client = client;
        }

        private void run() {
            boolean forwarding = false;
            try {
                AddressPool.Selection addresses = config.pool.selection(RANDOM);
                excludeListener(addresses, (InetSocketAddress) client.getLocalAddress());
                SocketChannel upstream = dialer.connect(addresses, config);
                if (upstream == null) {
                    markFailed();
                    return;
                }
                client.setOption(StandardSocketOptions.TCP_NODELAY, true);
                upstream.setOption(StandardSocketOptions.TCP_NODELAY, true);
                workers.execute(() -> copy(upstream, client));
                forwarding = true;
                copy(client, upstream);
            } catch (IOException | RejectedExecutionException error) {
                markFailed();
            } finally {
                if (!forwarding) {
                    finish();
                }
            }
        }

        private void copy(SocketChannel from, SocketChannel to) {
            try {
                ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
                while (from.read(buffer) != -1) {
                    buffer.flip();
                    while (buffer.hasRemaining()) {
                        to.write(buffer);
                    }
                    buffer.clear();
                }
                to.shutdownOutput();
            } catch (IOException error) {
                close();
            } finally {
                if (openDirections.decrementAndGet() == 0) {
                    finish();
                }
            }
        }

        private void markFailed() {
            if (!closed) {
                failedConnections.incrementAndGet();
            }
        }

        private void finish() {
            close();
            synchronized (lifecycle) {
                sessions.remove(this);
            }
            changed.run();
        }

        private void close() {
            TcpDialer.closeQuietly(client);
            dialer.close();
        }
    }
}
