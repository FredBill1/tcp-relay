package dev.tcprelay.core;

import static dev.tcprelay.core.AddressPool.Weighting.PER_ENTRY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.channels.SocketChannel;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.Test;

public class RelayServerTest {
    @Test(timeout = 7000)
    public void copiesBothDirectionsAndHalfClosesOverIpv4() throws Exception {
        verifyDuplex("127.0.0.1");
    }

    @Test(timeout = 7000)
    public void copiesBothDirectionsAndHalfClosesOverIpv6() throws Exception {
        verifyDuplex("::1");
    }

    @Test(timeout = 7000)
    public void raceSendsPayloadOnlyToTheWinner() throws Exception {
        try (ServerSocket ipv4 = listener("127.0.0.1", 0);
                ServerSocket ipv6 = listener("::1", ipv4.getLocalPort());
                TestRelay relay = new TestRelay(config("127.0.0.1", 0, ipv4.getLocalPort(),
                        "127.0.0.1\n::1", 1, 1500, true));
                Socket client = connect(relay.address());
                Socket first = ipv4.accept();
                Socket second = ipv6.accept()) {
            first.setSoTimeout(2000);
            second.setSoTimeout(2000);
            byte[] data = new byte[] { 0, (byte) 0xf0, 10, 4 };
            client.getOutputStream().write(data);
            client.shutdownOutput();
            byte[] firstData = first.getInputStream().readAllBytes();
            byte[] secondData = second.getInputStream().readAllBytes();
            assertTrue(firstData.length == 0 || secondData.length == 0);
            assertArrayEquals(data, firstData.length == 0 ? secondData : firstData);
        }
    }

    @Test(timeout = 7000)
    public void respectsRetryBudgetAndTriesAnAvailableFamily() throws Exception {
        try (ServerSocket v4 = listener("127.0.0.1", 0);
                TcpDialer oneAttempt = new TcpDialer();
                TcpDialer retry = new TcpDialer()) {
            // Both modes start with the first entry. The port is listening only on IPv4.
            AddressPool pool = AddressPool.parse("::1\n127.0.0.1", PER_ENTRY);
            RelayConfig noRetry = config("127.0.0.1", 0, v4.getLocalPort(),
                    "::1\n127.0.0.1", 0, 1000, true);
            RelayConfig oneRetry = config("127.0.0.1", 0, v4.getLocalPort(),
                    "::1\n127.0.0.1", 1, 1000, false);

            assertNull(oneAttempt.connect(pool.selection(new FirstEntry()), noRetry));
            try (SocketChannel upstream = retry.connect(pool.selection(new FirstEntry()), oneRetry);
                    Socket accepted = v4.accept()) {
                assertNotNull(upstream);
                assertEquals(v4.getLocalSocketAddress(), upstream.getRemoteAddress());
            }
        }
    }

    @Test(timeout = 7000)
    public void timeoutIsAppliedToEachDial() throws Exception {
        try (FullBacklog first = new FullBacklog("127.0.0.1", 0);
                FullBacklog second = new FullBacklog("::1", first.port());
                TcpDialer dialer = new TcpDialer()) {
            String entries = "127.0.0.1\n::1";
            RelayConfig config = config("127.0.0.1", 0, first.port(), entries, 1, 180, false);
            long start = System.nanoTime();
            assertNull(dialer.connect(AddressPool.parse(entries, PER_ENTRY)
                    .selection(new FirstEntry()), config));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) >= 330);
        }
    }

    @Test(timeout = 7000)
    public void stoppingCancelsPendingDialAndFreesPort() throws Exception {
        try (FullBacklog first = new FullBacklog("127.0.0.1", 0);
                FullBacklog second = new FullBacklog("::1", first.port());
                TestRelay relay = new TestRelay(config("127.0.0.1", 0, first.port(),
                        "127.0.0.1\n::1", 2, 30000, true));
                Socket client = connect(relay.address())) {
            assertTrue(relay.active.await(2, TimeUnit.SECONDS));
            client.setSoTimeout(150);
            assertThrows(SocketTimeoutException.class, () -> client.getInputStream().read());
            client.setSoTimeout(2000);
            relay.close();
            assertEquals(-1, client.getInputStream().read());
            assertEquals(0, relay.server.activeConnections());
            try (ServerSocket rebound = listener("127.0.0.1", relay.address().getPort())) {
                assertTrue(rebound.isBound());
            }
        }
    }

    @Test(timeout = 7000)
    public void listenerCannotDialItself() throws Exception {
        int port;
        try (ServerSocket reservation = listener("127.0.0.1", 0)) {
            port = reservation.getLocalPort();
        }
        try (TestRelay relay = new TestRelay(config("127.0.0.1", port, port,
                "127.0.0.1", 1, 1000, true));
                Socket client = connect(relay.address())) {
            assertEquals(-1, client.getInputStream().read());
            assertEquals(1, relay.server.failedConnections());
        }
    }

    private static void verifyDuplex(String address) throws Exception {
        try (ServerSocket target = listener(address, 0);
                TestRelay relay = new TestRelay(config(address, 0, target.getLocalPort(),
                        address, 2, 1500, false));
                Socket client = connect(relay.address());
                Socket upstream = target.accept()) {
            upstream.setSoTimeout(2000);
            byte[] earlyReply = { 2, 0, 13 };
            upstream.getOutputStream().write(earlyReply);
            assertArrayEquals(earlyReply, client.getInputStream().readNBytes(earlyReply.length));

            byte[] payload = new byte[64 * 1024 + 19];
            new Random(42).nextBytes(payload);
            client.getOutputStream().write(payload);
            client.shutdownOutput();
            assertArrayEquals(payload, upstream.getInputStream().readAllBytes());

            byte[] reply = { 0, 10, 13, (byte) 255 };
            upstream.getOutputStream().write(reply);
            upstream.shutdownOutput();
            assertArrayEquals(reply, client.getInputStream().readAllBytes());
        }
    }

    private static RelayConfig config(String host, int port, int targetPort, String pool,
            int retries, int timeout, boolean race) {
        return new RelayConfig(new InetSocketAddress(IpLiteral.parse(host), port), targetPort,
                AddressPool.parse(pool, PER_ENTRY), retries, timeout, race);
    }

    private static ServerSocket listener(String host, int port) throws IOException {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(IpLiteral.parse(host), port));
        server.setSoTimeout(2000);
        return server;
    }

    private static Socket connect(InetSocketAddress address) throws IOException {
        Socket socket = new Socket();
        socket.connect(address, 1500);
        socket.setSoTimeout(2000);
        return socket;
    }

    private static final class TestRelay implements AutoCloseable {
        final RelayServer server;
        final CountDownLatch active = new CountDownLatch(1);
        private final CountDownLatch listening = new CountDownLatch(1);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final Thread thread;

        TestRelay(RelayConfig config) throws InterruptedException {
            server = new RelayServer(config, this::changed);
            thread = new Thread(() -> {
                try {
                    server.serve();
                } catch (Throwable error) {
                    failure.set(error);
                    listening.countDown();
                }
            });
            thread.start();
            assertTrue(listening.await(2, TimeUnit.SECONDS));
            assertNull(failure.get());
        }

        InetSocketAddress address() {
            return server.listeningAddress();
        }

        private void changed() {
            if (address() != null) {
                listening.countDown();
            }
            if (server.activeConnections() > 0) {
                active.countDown();
            }
        }

        @Override
        public void close() throws InterruptedException {
            server.close();
            thread.join(2000);
            assertTrue("Listener and sessions should close promptly", !thread.isAlive());
            assertNull(failure.get());
        }
    }

    private static final class FirstEntry extends Random {
        @Override
        public int nextInt(int bound) {
            return 0;
        }
    }

    /** A loopback accept queue that drops further SYNs until the listener closes. */
    private static final class FullBacklog implements AutoCloseable {
        private final ServerSocket server;
        private final Socket first;
        private final Socket second;

        FullBacklog(String host, int port) throws IOException {
            server = new ServerSocket();
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(IpLiteral.parse(host), port), 1);
            first = new Socket();
            second = new Socket();
            boolean full = false;
            try (Socket probe = new Socket()) {
                first.connect((InetSocketAddress) server.getLocalSocketAddress(), 500);
                second.connect((InetSocketAddress) server.getLocalSocketAddress(), 500);
                probe.connect((InetSocketAddress) server.getLocalSocketAddress(), 150);
            } catch (SocketTimeoutException | SocketException expected) {
                full = first.isConnected() && second.isConnected()
                        && expected instanceof SocketTimeoutException;
            } finally {
                if (!full) {
                    close();
                }
            }
            assumeTrue("Requires a loopback backlog that delays connects when full", full);
        }

        int port() {
            return server.getLocalPort();
        }

        @Override
        public void close() {
            TcpDialer.closeQuietly(server);
            TcpDialer.closeQuietly(first);
            TcpDialer.closeQuietly(second);
        }
    }
}
