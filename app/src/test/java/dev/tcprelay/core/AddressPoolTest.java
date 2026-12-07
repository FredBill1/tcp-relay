package dev.tcprelay.core;

import static dev.tcprelay.core.AddressPool.Weighting.PER_ADDRESS;
import static dev.tcprelay.core.AddressPool.Weighting.PER_ENTRY;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import org.junit.Test;

public class AddressPoolTest {
    @Test
    public void parsesOnlyNumericLiterals() {
        assertArrayEquals(new byte[] { (byte) 192, 0, 2, 1 },
                IpLiteral.parse("192.0.2.1").getAddress());
        assertEquals(IpLiteral.parse("2001:0db8:0:0:0:0:c000:201"),
                IpLiteral.parse("2001:db8::192.0.2.1"));
        assertEquals(IpLiteral.parse("::1"), IpLiteral.parse("0:0:0:0:0:0:0:1"));

        for (String invalid : new String[] { "localhost", "1.2.3", "192.00.2.1", "256.0.0.1",
                "fe80::1%wlan0", "::ffff:192.0.2.1", "1::2::3", ":::1", "1:2:3:4:5:6:7:8::" }) {
            assertThrows(invalid, IllegalArgumentException.class, () -> IpLiteral.parse(invalid));
        }
    }

    @Test
    public void removesIpv4NetworkAndBroadcastButKeepsPointToPointEndpoints() {
        assertEquals(Set.of("192.0.2.1", "192.0.2.2"),
                exhaust("192.0.2.3/30", 2));
        assertEquals(Set.of("192.0.2.0", "192.0.2.1"),
                exhaust("192.0.2.1/31", 2));
        assertEquals(Set.of("192.0.2.0"), exhaust("192.0.2.0/32", 1));
        assertEquals(Set.of(IpLiteral.parse("2001:db8::").getHostAddress(),
                        IpLiteral.parse("2001:db8::1").getHostAddress()),
                exhaust("2001:db8::1/127", 2));
        assertEquals(Set.of(IpLiteral.parse("2001:db8::2").getHostAddress()),
                exhaust("2001:db8::2/128", 1));
    }

    @Test
    public void samplesHugeRangesAndReportsInvalidLines() {
        Random random = new Random(7);
        AddressPool ipv6 = AddressPool.parse("::/0", PER_ADDRESS);
        AddressPool ipv4 = AddressPool.parse("0.0.0.0/0", PER_ADDRESS);
        Set<InetAddress> destinations = new HashSet<>();
        for (int i = 0; i < 128; i++) {
            InetAddress address = ipv6.selection(random).next(null);
            assertTrue(address instanceof Inet6Address);
            assertFalse(address.isAnyLocalAddress() || address.isMulticastAddress()
                    || address.isLinkLocalAddress());
            destinations.add(address);
            int firstOctet = Byte.toUnsignedInt(ipv4.selection(random).next(null).getAddress()[0]);
            assertTrue(firstOctet > 0 && firstOctet < 224);
        }
        assertEquals(128, destinations.size());
        var empty = assertThrows(AddressPool.ParseException.class,
                () -> AddressPool.parse("\nfe80::/10", PER_ENTRY));
        assertEquals(2, empty.line);
        assertEquals(AddressPool.ParseException.Reason.NO_TARGETS, empty.reason);
        var invalid = assertThrows(AddressPool.ParseException.class,
                () -> AddressPool.parse("192.0.2.1\r\n192.0.2.2/33", PER_ENTRY));
        assertEquals(2, invalid.line);
        assertEquals(AddressPool.ParseException.Reason.INVALID_ENTRY, invalid.reason);
    }

    @Test
    public void weightsRepeatedAndOverlappingEntriesDifferentlyFromTheirUnion() {
        String pool = "192.0.2.0/31\n192.0.2.1\n2001:db8::1";
        InetAddress repeated = IpLiteral.parse("192.0.2.1");
        int samples = 4000;
        int byEntry = count(AddressPool.parse(pool, PER_ENTRY), repeated, samples);
        int byAddress = count(AddressPool.parse(pool, PER_ADDRESS), repeated, samples);
        assertTrue("Expected about one half, got " + byEntry, byEntry > 1800 && byEntry < 2200);
        assertTrue("Expected about one third, got " + byAddress, byAddress > 1170 && byAddress < 1500);
    }

    @Test
    public void retriesUseTheOtherFamilyAndNeverRepeatAnAddress() {
        AddressPool pool = AddressPool.parse(
                "192.0.2.0/31\n192.0.2.1\n2001:db8::1", PER_ENTRY);
        var draw = pool.selection(new Random(5));
        InetAddress first = draw.next(null);
        InetAddress second = draw.next(first);
        InetAddress third = draw.next(second);
        assertNotEquals(first.getAddress().length, second.getAddress().length);
        assertEquals(3, Set.of(first, second, third).size());
        assertNull(draw.next(third));
    }

    private static Set<String> exhaust(String entry, int size) {
        var draw = AddressPool.parse(entry, PER_ADDRESS).selection(new Random(3));
        Set<String> addresses = new HashSet<>();
        for (int i = 0; i < size; i++) {
            addresses.add(draw.next(null).getHostAddress());
        }
        assertNull(draw.next(null));
        return addresses;
    }

    private static int count(AddressPool pool, InetAddress target, int samples) {
        Random random = new Random(17);
        int matches = 0;
        for (int i = 0; i < samples; i++) {
            if (target.equals(pool.selection(random).next(null))) {
                matches++;
            }
        }
        return matches;
    }
}
