package dev.tcprelay.app;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import dev.tcprelay.core.AddressPool;
import dev.tcprelay.core.IpLiteral;
import dev.tcprelay.core.RelayConfig;

final class RelaySettings {
    static final int MAX_TIMEOUT_SECONDS = Integer.MAX_VALUE / 1000;

    enum Field { LISTEN_IP, LISTEN_PORT, TARGET_PORT, RETRIES, TIMEOUT }

    static final class FieldException extends IllegalArgumentException {
        final Field field;

        FieldException(Field field) {
            super(field.name());
            this.field = field;
        }
    }

    private static final String PREFERENCES = "relay_settings";

    final String listenIp;
    final String listenPort;
    final String targetPort;
    final String addresses;
    final String retries;
    final String timeout;
    final boolean perAddress;
    final boolean race;

    RelaySettings(String listenIp, String listenPort, String targetPort, String addresses,
            String retries, String timeout, boolean perAddress, boolean race) {
        this.listenIp = listenIp.trim();
        this.listenPort = listenPort.trim();
        this.targetPort = targetPort.trim();
        this.addresses = addresses;
        this.retries = retries.trim();
        this.timeout = timeout.trim();
        this.perAddress = perAddress;
        this.race = race;
    }

    static RelaySettings load(Context context) {
        SharedPreferences values = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return new RelaySettings(values.getString("listen_ip", "127.0.0.1"),
                values.getString("listen_port", "18443"), values.getString("target_port", "443"),
                values.getString("addresses", ""), values.getString("retries", "2"),
                values.getString("timeout_seconds", "3"), values.getBoolean("per_address", false),
                values.getBoolean("race", false));
    }

    void save(Context context) {
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putString("listen_ip", listenIp)
                .putString("listen_port", listenPort)
                .putString("target_port", targetPort)
                .putString("addresses", addresses)
                .putString("retries", retries)
                .putString("timeout_seconds", timeout)
                .putBoolean("per_address", perAddress)
                .putBoolean("race", race)
                .apply();
    }

    RelayConfig compile() {
        InetAddress localAddress;
        try {
            localAddress = IpLiteral.parse(listenIp);
            if (localAddress.isMulticastAddress()) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException error) {
            throw new FieldException(Field.LISTEN_IP);
        }
        int localPort = number(listenPort, 1, 65535, Field.LISTEN_PORT);
        int remotePort = number(targetPort, 1, 65535, Field.TARGET_PORT);
        int retryCount = number(retries, 0, Integer.MAX_VALUE, Field.RETRIES);
        int timeoutSeconds = number(timeout, 1, MAX_TIMEOUT_SECONDS, Field.TIMEOUT);
        AddressPool pool = AddressPool.parse(addresses,
                perAddress ? AddressPool.Weighting.PER_ADDRESS : AddressPool.Weighting.PER_ENTRY);
        return new RelayConfig(new InetSocketAddress(localAddress, localPort), remotePort, pool,
                retryCount, timeoutSeconds * 1000, race);
    }

    private static int number(String value, int minimum, int maximum, Field field) {
        try {
            int parsed = IpLiteral.decimal(value);
            if (parsed >= minimum && parsed <= maximum) {
                return parsed;
            }
        } catch (IllegalArgumentException ignored) {
            // Report the field with the invalid input.
        }
        throw new FieldException(field);
    }
}
