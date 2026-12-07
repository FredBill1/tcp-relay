package dev.tcprelay.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.channels.UnsupportedAddressTypeException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Owns all upstream sockets for one session, including the winning socket. */
final class TcpDialer implements Closeable {
    private final Set<SocketChannel> channels = new HashSet<>();
    private volatile boolean closed;
    private Selector selector;

    SocketChannel connect(AddressPool.Selection addresses, RelayConfig config) throws IOException {
        SocketChannel winner = null;
        try (Selector ready = Selector.open()) {
            synchronized (this) {
                if (closed) {
                    return null;
                }
                selector = ready;
            }
            winner = awaitConnection(addresses, config, ready);
        } finally {
            synchronized (this) {
                selector = null;
                closeExcept(winner);
            }
        }
        if (winner == null) {
            return null;
        }
        winner.configureBlocking(true);
        return winner;
    }

    private SocketChannel awaitConnection(AddressPool.Selection addresses, RelayConfig config,
            Selector ready) throws IOException {
        List<Attempt> pending = new ArrayList<>(2);
        int parallelism = config.race ? 2 : 1;
        long attemptsLeft = (long) config.retries + 1;
        long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(config.timeoutMillis);
        InetAddress previous = null;

        while (!closed) {
            SocketChannel immediate = null;
            int slots = parallelism - pending.size();
            for (int i = 0; i < slots && attemptsLeft > 0 && !closed; i++) {
                InetAddress address = addresses.next(previous);
                if (address == null) {
                    attemptsLeft = 0;
                    break;
                }
                previous = address;
                attemptsLeft--;
                Attempt attempt = start(address, config.targetPort, timeoutNanos, ready);
                if (attempt != null) {
                    pending.add(attempt);
                    if (immediate == null && attempt.channel.isConnected()) {
                        immediate = attempt.channel;
                    }
                }
            }
            if (immediate != null) {
                return immediate;
            }
            if (pending.isEmpty()) {
                if (attemptsLeft == 0) {
                    return null;
                }
                continue;
            }

            if (pending.size() < parallelism && attemptsLeft > 0) {
                ready.selectNow();
            } else {
                waitForConnect(ready, pending);
            }
            SocketChannel connected = completeReady(ready, pending);
            if (connected != null) {
                return connected;
            }
            expire(pending);
        }
        return null;
    }

    private Attempt start(InetAddress address, int port, long timeoutNanos, Selector ready) {
        SocketChannel channel = null;
        try {
            channel = openChannel();
            channel.configureBlocking(false);
            Attempt attempt = new Attempt(channel, System.nanoTime() + timeoutNanos);
            if (!channel.connect(new InetSocketAddress(address, port))) {
                channel.register(ready, SelectionKey.OP_CONNECT, attempt);
            }
            return attempt;
        } catch (IOException | UnsupportedAddressTypeException error) {
            if (channel != null) {
                discard(channel);
            }
            return null;
        }
    }

    private synchronized SocketChannel openChannel() throws IOException {
        if (closed) {
            throw new ClosedChannelException();
        }
        SocketChannel channel = SocketChannel.open();
        channels.add(channel);
        return channel;
    }

    private static void waitForConnect(Selector ready, List<Attempt> pending) throws IOException {
        long now = System.nanoTime();
        long remaining = Long.MAX_VALUE;
        for (Attempt attempt : pending) {
            remaining = Math.min(remaining, attempt.deadlineNanos - now);
        }
        if (remaining <= 0) {
            ready.selectNow();
        } else {
            long millis = TimeUnit.NANOSECONDS.toMillis(remaining - 1) + 1;
            ready.select(millis);
        }
    }

    private SocketChannel completeReady(Selector ready, List<Attempt> pending) {
        Iterator<SelectionKey> selected = ready.selectedKeys().iterator();
        while (selected.hasNext()) {
            SelectionKey key = selected.next();
            selected.remove();
            if (!key.isValid()) {
                continue;
            }
            Attempt attempt = (Attempt) key.attachment();
            try {
                if (attempt.channel.finishConnect()) {
                    return attempt.channel;
                }
            } catch (IOException error) {
                pending.remove(attempt);
                discard(attempt.channel);
            }
        }
        return null;
    }

    private void expire(List<Attempt> pending) {
        long now = System.nanoTime();
        Iterator<Attempt> iterator = pending.iterator();
        while (iterator.hasNext()) {
            Attempt attempt = iterator.next();
            if (attempt.deadlineNanos - now <= 0) {
                iterator.remove();
                discard(attempt.channel);
            }
        }
    }

    private synchronized void discard(SocketChannel channel) {
        channels.remove(channel);
        closeQuietly(channel);
    }

    private void closeExcept(SocketChannel winner) {
        Iterator<SocketChannel> iterator = channels.iterator();
        while (iterator.hasNext()) {
            SocketChannel channel = iterator.next();
            if (channel != winner) {
                iterator.remove();
                closeQuietly(channel);
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (selector != null) {
            selector.wakeup();
        }
        closeExcept(null);
    }

    static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // A failed close must not interrupt cleanup of another socket.
        }
    }

    private static final class Attempt {
        final SocketChannel channel;
        final long deadlineNanos;

        Attempt(SocketChannel channel, long deadlineNanos) {
            this.channel = channel;
            this.deadlineNanos = deadlineNanos;
        }
    }
}
