package dev.tcprelay.core;

import java.math.BigInteger;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/** An immutable, numeric address pool. Each dial takes its own mutable sample. */
public final class AddressPool {
    public enum Weighting { PER_ENTRY, PER_ADDRESS }

    public static final class ParseException extends IllegalArgumentException {
        public enum Reason { EMPTY_POOL, INVALID_ENTRY, NO_TARGETS }

        public final int line;
        public final Reason reason;

        private ParseException(int line, Reason reason) {
            super(reason + (line > 0 ? " on line " + line : ""));
            this.line = line;
            this.reason = reason;
        }
    }

    private static final BigInteger ONE = BigInteger.ONE;
    private static final Interval IPV4_LOOPBACK = Interval.cidr(IpLiteral.parse("127.0.0.0"), 8);
    private static final List<Interval> NON_TARGETS = nonTargets();

    private final List<List<Interval>> groups;

    private AddressPool(List<List<Interval>> groups) {
        this.groups = groups;
    }

    public static AddressPool parse(String text, Weighting weighting) {
        List<List<Interval>> entries = new ArrayList<>();
        String[] lines = text.split("\\r\\n|\\n|\\r", -1);
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            Interval range;
            try {
                range = parseEntry(line);
            } catch (IllegalArgumentException error) {
                throw new ParseException(i + 1, ParseException.Reason.INVALID_ENTRY);
            }
            List<Interval> usable = Collections.singletonList(range);
            for (Interval excluded : NON_TARGETS) {
                usable = subtract(usable, excluded);
            }
            if (usable.isEmpty()) {
                throw new ParseException(i + 1, ParseException.Reason.NO_TARGETS);
            }
            entries.add(usable);
        }
        if (entries.isEmpty()) {
            throw new ParseException(0, ParseException.Reason.EMPTY_POOL);
        }
        return new AddressPool(weighting == Weighting.PER_ENTRY
                ? entries : Collections.singletonList(union(entries)));
    }

    Selection selection(Random random) {
        return new Selection(groups, random);
    }

    static final class Selection {
        private List<List<Interval>> remaining;
        private final Random random;

        private Selection(List<List<Interval>> groups, Random random) {
            this.remaining = groups;
            this.random = random;
        }

        InetAddress next(InetAddress previous) {
            List<List<Interval>> choices = remaining;
            if (previous != null) {
                int alternateWidth = previous.getAddress().length == 4 ? 16 : 4;
                List<List<Interval>> alternate = matchingWidth(alternateWidth);
                if (!alternate.isEmpty()) {
                    choices = alternate;
                }
            }
            if (choices.isEmpty()) {
                return null;
            }

            List<Interval> group = choices.get(random.nextInt(choices.size()));
            BigInteger total = BigInteger.ZERO;
            for (Interval interval : group) {
                total = total.add(interval.size());
            }
            BigInteger offset;
            do {
                offset = new BigInteger(total.subtract(ONE).bitLength(), random);
            } while (offset.compareTo(total) >= 0);

            for (Interval interval : group) {
                BigInteger length = interval.size();
                if (offset.compareTo(length) < 0) {
                    InetAddress address = interval.addressAt(offset);
                    exclude(address);
                    return address;
                }
                offset = offset.subtract(length);
            }
            throw new AssertionError("Offset outside address pool");
        }

        void exclude(InetAddress address) {
            exclude(Interval.cidr(address, address.getAddress().length * 8));
        }

        void excludeIpv4Loopback() {
            exclude(IPV4_LOOPBACK);
        }

        private List<List<Interval>> matchingWidth(int width) {
            List<List<Interval>> matching = new ArrayList<>();
            for (List<Interval> row : remaining) {
                List<Interval> filtered = new ArrayList<>();
                for (Interval interval : row) {
                    if (interval.width == width) {
                        filtered.add(interval);
                    }
                }
                if (!filtered.isEmpty()) {
                    matching.add(filtered);
                }
            }
            return matching;
        }

        private void exclude(Interval excluded) {
            List<List<Interval>> kept = new ArrayList<>();
            for (List<Interval> row : remaining) {
                List<Interval> filtered = subtract(row, excluded);
                if (!filtered.isEmpty()) {
                    kept.add(filtered);
                }
            }
            remaining = kept;
        }
    }

    private static Interval parseEntry(String text) {
        int slash = text.indexOf('/');
        InetAddress address = IpLiteral.parse(slash < 0 ? text : text.substring(0, slash));
        int bits = address.getAddress().length * 8;
        int prefix = slash < 0 ? bits : IpLiteral.decimal(text.substring(slash + 1));
        if (prefix > bits) {
            throw new IllegalArgumentException("Invalid prefix length");
        }
        Interval range = Interval.cidr(address, prefix);
        if (bits == 32 && prefix < 31) {
            return new Interval(range.width, range.first.add(ONE), range.last.subtract(ONE));
        }
        return range;
    }

    private static List<Interval> nonTargets() {
        List<Interval> excluded = new ArrayList<>();
        excluded.add(Interval.cidr(IpLiteral.parse("0.0.0.0"), 8));
        excluded.add(Interval.cidr(IpLiteral.parse("224.0.0.0"), 3));
        excluded.add(Interval.cidr(IpLiteral.parse("::"), 128));
        // Mapped addresses are filtered from IPv6 ranges as well as rejected as literals.
        BigInteger mapped = BigInteger.valueOf(0xffff).shiftLeft(32);
        excluded.add(new Interval(16, mapped, mapped.add(ONE.shiftLeft(32)).subtract(ONE)));
        excluded.add(Interval.cidr(IpLiteral.parse("fe80::"), 10));
        excluded.add(Interval.cidr(IpLiteral.parse("ff00::"), 8));
        return excluded;
    }

    private static List<Interval> subtract(List<Interval> ranges, Interval excluded) {
        List<Interval> result = new ArrayList<>();
        for (Interval range : ranges) {
            if (range.width != excluded.width || range.last.compareTo(excluded.first) < 0
                    || range.first.compareTo(excluded.last) > 0) {
                result.add(range);
                continue;
            }
            if (range.first.compareTo(excluded.first) < 0) {
                result.add(new Interval(range.width, range.first, excluded.first.subtract(ONE)));
            }
            if (range.last.compareTo(excluded.last) > 0) {
                result.add(new Interval(range.width, excluded.last.add(ONE), range.last));
            }
        }
        return result;
    }

    private static List<Interval> union(List<List<Interval>> entries) {
        List<Interval> ordered = new ArrayList<>();
        for (List<Interval> entry : entries) {
            ordered.addAll(entry);
        }
        ordered.sort(Comparator.comparingInt((Interval range) -> range.width)
                .thenComparing(range -> range.first));
        List<Interval> merged = new ArrayList<>();
        Interval previous = ordered.get(0);
        for (int i = 1; i < ordered.size(); i++) {
            Interval next = ordered.get(i);
            if (previous.width == next.width && next.first.compareTo(previous.last.add(ONE)) <= 0) {
                previous = new Interval(previous.width, previous.first, previous.last.max(next.last));
            } else {
                merged.add(previous);
                previous = next;
            }
        }
        merged.add(previous);
        return merged;
    }

    private static final class Interval {
        private final int width;
        private final BigInteger first;
        private final BigInteger last;

        private Interval(int width, BigInteger first, BigInteger last) {
            this.width = width;
            this.first = first;
            this.last = last;
        }

        static Interval cidr(InetAddress address, int prefix) {
            byte[] bytes = address.getAddress();
            int hostBits = bytes.length * 8 - prefix;
            BigInteger first = new BigInteger(1, bytes).shiftRight(hostBits).shiftLeft(hostBits);
            return new Interval(bytes.length, first, first.add(ONE.shiftLeft(hostBits)).subtract(ONE));
        }

        BigInteger size() {
            return last.subtract(first).add(ONE);
        }

        InetAddress addressAt(BigInteger offset) {
            byte[] value = first.add(offset).toByteArray();
            byte[] address = new byte[width];
            int size = Math.min(value.length, width);
            System.arraycopy(value, value.length - size, address, width - size, size);
            return IpLiteral.fromBytes(address);
        }
    }
}
