use rand::Rng;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};
use std::sync::LazyLock;

#[derive(Clone, Copy, PartialEq, Eq)]
struct Interval {
    v6: bool,
    first: u128,
    last: u128,
}

impl Interval {
    fn prefix(address: IpAddr, prefix: u32) -> Self {
        let (v6, bits, max) = match address {
            IpAddr::V4(address) => (false, u32::from(address) as u128, u32::MAX as u128),
            IpAddr::V6(address) => (true, u128::from(address), u128::MAX),
        };
        let host_mask = max.checked_shr(prefix).unwrap_or(0);
        Self {
            v6,
            first: bits & !host_mask,
            last: bits | host_mask,
        }
    }

    fn same_address(address: IpAddr) -> Self {
        Self::prefix(address, if address.is_ipv6() { 128 } else { 32 })
    }

    fn subtract(self, other: Self) -> [Option<Self>; 2] {
        if self.v6 != other.v6 || other.last < self.first || self.last < other.first {
            return [Some(self), None];
        }
        let lower = (self.first < other.first).then(|| Self {
            last: other.first - 1,
            ..self
        });
        let upper = (self.last > other.last).then(|| Self {
            first: other.last + 1,
            ..self
        });
        [lower, upper]
    }

    fn length(self) -> u128 {
        self.last - self.first + 1
    }

    fn address_at(self, offset: u128) -> IpAddr {
        let bits = self.first + offset;
        if self.v6 {
            Ipv6Addr::from(bits).into()
        } else {
            Ipv4Addr::from(bits as u32).into()
        }
    }
}

static NON_TARGETS: LazyLock<[Interval; 6]> = LazyLock::new(|| {
    [
        Interval::prefix(Ipv4Addr::UNSPECIFIED.into(), 8),
        Interval::prefix(Ipv4Addr::new(224, 0, 0, 0).into(), 3),
        Interval::same_address(Ipv6Addr::UNSPECIFIED.into()),
        Interval::prefix(Ipv6Addr::from(0xffff_u128 << 32).into(), 96),
        Interval::prefix("fe80::".parse().unwrap(), 10),
        Interval::prefix("ff00::".parse().unwrap(), 8),
    ]
});

pub(crate) fn ip_literal(value: &str) -> Option<IpAddr> {
    let address = value.parse::<IpAddr>().ok()?;
    if matches!(address, IpAddr::V6(v6) if v6.to_ipv4_mapped().is_some()) {
        return None;
    }
    Some(address)
}

fn entry(line: &str) -> Option<Interval> {
    let (address, prefix) = match line.split_once('/') {
        Some((address, prefix))
            if !prefix.is_empty() && prefix.bytes().all(|c| c.is_ascii_digit()) =>
        {
            (ip_literal(address)?, Some(prefix.parse::<u32>().ok()?))
        }
        Some(_) => return None,
        None => (ip_literal(line)?, None),
    };
    let bits = if address.is_ipv6() { 128 } else { 32 };
    let prefix = prefix.unwrap_or(bits);
    if prefix > bits {
        return None;
    }
    let mut interval = Interval::prefix(address, prefix);
    if bits == 32 && prefix < 31 {
        interval.first += 1;
        interval.last -= 1;
    }
    Some(interval)
}

#[derive(Clone)]
pub(crate) struct AddressPool(Vec<Vec<Interval>>);

impl AddressPool {
    pub(crate) fn parse(text: &str, per_address: bool) -> Result<Self, String> {
        let mut groups = Vec::new();
        let lines = text.replace("\r\n", "\n").replace('\r', "\n");
        for (index, line) in lines.lines().enumerate() {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            let line_number = index + 1;
            let interval =
                entry(line).ok_or_else(|| format!("第 {line_number} 行的地址或前缀无效"))?;
            let mut usable = vec![interval];
            for block in *NON_TARGETS {
                subtract(&mut usable, block);
            }
            if usable.is_empty() {
                return Err(format!("第 {line_number} 行没有可拨号的地址"));
            }
            groups.push(usable);
        }
        if groups.is_empty() {
            return Err("至少填写一个地址或网段".into());
        }
        if per_address {
            let mut all: Vec<_> = groups.into_iter().flatten().collect();
            all.sort_unstable_by_key(|range| (range.v6, range.first));
            let mut merged: Vec<Interval> = Vec::new();
            for range in all {
                if let Some(last) = merged.last_mut()
                    && last.v6 == range.v6
                    && range.first <= last.last.saturating_add(1)
                {
                    last.last = last.last.max(range.last);
                } else {
                    merged.push(range);
                }
            }
            groups = vec![merged];
        }
        Ok(Self(groups))
    }

    pub(crate) fn pick(&mut self, rng: &mut impl Rng, previous: Option<IpAddr>) -> Option<IpAddr> {
        let mut family = previous.map(|address| address.is_ipv4());
        let mut eligible = self.matching_groups(family);
        if eligible.is_empty() && family.is_some() {
            family = None;
            eligible = self.matching_groups(family);
        }
        if eligible.is_empty() {
            return None;
        }
        let group = eligible[rng.gen_range(0..eligible.len())];
        let ranges = group
            .iter()
            .filter(|range| family.is_none_or(|v6| v6 == range.v6));
        // Even a full IPv6 prefix loses the multicast block before sampling.
        // The combined capacity of both address families therefore fits in u128.
        let total: u128 = ranges.clone().map(|range| range.length()).sum();
        let mut offset = rng.gen_range(0..total);
        for range in ranges {
            if offset < range.length() {
                let address = range.address_at(offset);
                self.exclude(address);
                return Some(address);
            }
            offset -= range.length();
        }
        unreachable!("sample offset was inside the selected ranges");
    }

    pub(crate) fn exclude(&mut self, address: IpAddr) {
        self.exclude_range(Interval::same_address(address.to_canonical()));
    }

    pub(crate) fn exclude_loopback(&mut self) {
        self.exclude_range(Interval::prefix(Ipv4Addr::LOCALHOST.into(), 8));
        self.exclude(Ipv6Addr::LOCALHOST.into());
    }

    fn matching_groups(&self, family: Option<bool>) -> Vec<&Vec<Interval>> {
        self.0
            .iter()
            .filter(|group| {
                group
                    .iter()
                    .any(|range| family.is_none_or(|v6| range.v6 == v6))
            })
            .collect()
    }

    fn exclude_range(&mut self, excluded: Interval) {
        self.0.retain_mut(|group| {
            subtract(group, excluded);
            !group.is_empty()
        });
    }
}

fn subtract(intervals: &mut Vec<Interval>, excluded: Interval) {
    *intervals = intervals
        .iter()
        .flat_map(|range| range.subtract(excluded))
        .flatten()
        .collect();
}

#[cfg(test)]
mod tests {
    use super::*;
    use rand::{SeedableRng, rngs::StdRng};
    use std::collections::BTreeSet;

    fn exhaust(text: &str) -> BTreeSet<IpAddr> {
        let mut rng = StdRng::seed_from_u64(1);
        let mut pool = AddressPool::parse(text, true).unwrap();
        std::iter::from_fn(|| pool.pick(&mut rng, None)).collect()
    }

    fn addresses(values: &[&str]) -> BTreeSet<IpAddr> {
        values.iter().map(|entry| entry.parse().unwrap()).collect()
    }

    #[test]
    fn cidr_boundaries_and_host_bits() {
        assert_eq!(
            exhaust("192.0.2.3/30"),
            addresses(&["192.0.2.1", "192.0.2.2"])
        );
        assert_eq!(
            exhaust("192.0.2.1/31"),
            addresses(&["192.0.2.0", "192.0.2.1"])
        );
        assert_eq!(exhaust("192.0.2.0/32"), addresses(&["192.0.2.0"]));
        assert_eq!(
            exhaust("2001:db8::1/127"),
            addresses(&["2001:db8::", "2001:db8::1"])
        );
        assert_eq!(exhaust("2001:db8::1/128"), addresses(&["2001:db8::1"]));
    }

    #[test]
    fn largest_prefixes_and_reserved_addresses() {
        let mut pool = AddressPool::parse("::/0\n0.0.0.0/0", true).unwrap();
        let mut rng = StdRng::seed_from_u64(7);
        for _ in 0..128 {
            let IpAddr::V6(ip) = pool.pick(&mut rng, None).unwrap() else {
                continue;
            };
            assert!(!ip.is_unspecified() && !ip.is_multicast() && !ip.is_unicast_link_local());
            assert!(ip.to_ipv4_mapped().is_none());
        }
        for invalid in [
            "::ffff:192.0.2.1",
            "fe80::/10",
            "224.0.0.0/3",
            "192.0.2.1/33",
        ] {
            assert!(AddressPool::parse(invalid, false).is_err());
        }
        assert!(
            AddressPool::parse("192.0.2.1\r\nexample.test", false)
                .err()
                .unwrap()
                .contains("第 2 行")
        );
    }

    #[test]
    fn overlap_weighting_and_family_preference() {
        let text = "192.0.2.0/31\n192.0.2.1\n2001:db8::1";
        let overlap: IpAddr = "192.0.2.1".parse().unwrap();
        let mut rng = StdRng::seed_from_u64(5);
        for (mode, expected) in [(false, 1800..2200), (true, 1170..1500)] {
            let pool = AddressPool::parse(text, mode).unwrap();
            let matching = (0..4000)
                .filter(|_| pool.clone().pick(&mut rng, None) == Some(overlap))
                .count();
            assert!(expected.contains(&matching), "{matching} samples");
        }
        let mut pool = AddressPool::parse(text, false).unwrap();
        let mut seen = BTreeSet::new();
        let mut previous: Option<IpAddr> = None;
        for index in 0..3 {
            let next = pool.pick(&mut rng, previous).unwrap();
            if index == 1 {
                assert_ne!(previous.unwrap().is_ipv6(), next.is_ipv6());
            }
            assert!(seen.insert(next));
            previous = Some(next);
        }
        assert!(pool.pick(&mut rng, previous).is_none());
    }
}
