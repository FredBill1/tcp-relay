package dev.tcprelay.core;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Parses unscoped numeric addresses without consulting a name service. */
public final class IpLiteral {
    private IpLiteral() {}

    public static InetAddress parse(String text) {
        if (text.indexOf(':') < 0) {
            return fromBytes(ipv4Bytes(text));
        }

        int dot = text.indexOf('.');
        if (dot >= 0) {
            int separator = text.lastIndexOf(':');
            byte[] tail = ipv4Bytes(text.substring(separator + 1));
            int first = (Byte.toUnsignedInt(tail[0]) << 8) | Byte.toUnsignedInt(tail[1]);
            int second = (Byte.toUnsignedInt(tail[2]) << 8) | Byte.toUnsignedInt(tail[3]);
            text = text.substring(0, separator + 1)
                    + Integer.toHexString(first) + ":" + Integer.toHexString(second);
        }

        int compression = text.indexOf("::");
        String[] leading = groups(compression < 0 ? text : text.substring(0, compression));
        String[] trailing = groups(compression < 0 ? "" : text.substring(compression + 2));
        int count = leading.length + trailing.length;
        if ((compression < 0 && count != 8) || (compression >= 0 && count >= 8)) {
            throw invalid();
        }

        byte[] bytes = new byte[16];
        writeGroups(leading, bytes, 0);
        writeGroups(trailing, bytes, 8 - trailing.length);
        InetAddress address = fromBytes(bytes);
        if (!(address instanceof Inet6Address)) {
            // InetAddress converts IPv4-mapped IPv6 bytes into an IPv4 address.
            throw invalid();
        }
        return address;
    }

    public static int decimal(String text) {
        if (text.isEmpty()) {
            throw invalid();
        }
        for (int i = 0; i < text.length(); i++) {
            char character = text.charAt(i);
            if (character < '0' || character > '9') {
                throw invalid();
            }
        }
        return Integer.parseInt(text);
    }

    static InetAddress fromBytes(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes);
        } catch (UnknownHostException error) {
            throw new IllegalArgumentException("Invalid address size", error);
        }
    }

    private static byte[] ipv4Bytes(String text) {
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            throw invalid();
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
                throw invalid();
            }
            int value = decimal(part);
            if (value > 255) {
                throw invalid();
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    private static String[] groups(String text) {
        return text.isEmpty() ? new String[0] : text.split(":", -1);
    }

    private static void writeGroups(String[] groups, byte[] bytes, int firstGroup) {
        for (int i = 0; i < groups.length; i++) {
            String group = groups[i];
            if (group.isEmpty() || group.length() > 4) {
                throw invalid();
            }
            int value = 0;
            for (int j = 0; j < group.length(); j++) {
                char character = group.charAt(j);
                int digit = character < 128 ? Character.digit(character, 16) : -1;
                if (digit < 0) {
                    throw invalid();
                }
                value = (value << 4) | digit;
            }
            int byteIndex = 2 * (firstGroup + i);
            bytes[byteIndex] = (byte) (value >>> 8);
            bytes[byteIndex + 1] = (byte) value;
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Expected a numeric IPv4 or IPv6 address");
    }
}
