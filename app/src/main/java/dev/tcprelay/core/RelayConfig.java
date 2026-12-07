package dev.tcprelay.core;

import java.net.InetSocketAddress;
import java.util.Objects;

public final class RelayConfig {
    final InetSocketAddress listen;
    final int targetPort;
    final AddressPool pool;
    final int retries;
    final int timeoutMillis;
    final boolean race;

    public RelayConfig(InetSocketAddress listen, int targetPort, AddressPool pool,
            int retries, int timeoutMillis, boolean race) {
        this.listen = Objects.requireNonNull(listen);
        this.pool = Objects.requireNonNull(pool);
        if (listen.isUnresolved() || targetPort < 1 || targetPort > 65535
                || retries < 0 || timeoutMillis <= 0) {
            throw new IllegalArgumentException("Invalid relay configuration");
        }
        this.targetPort = targetPort;
        this.retries = retries;
        this.timeoutMillis = timeoutMillis;
        this.race = race;
    }
}
