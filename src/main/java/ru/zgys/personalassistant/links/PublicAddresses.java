package ru.zgys.personalassistant.links;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.stream.Stream;

/** Global unicast destinations for downloading articles. Special-purpose service addresses are excluded. */
final class PublicAddresses {
    // IANA IPv4/IPv6 Special-Purpose Address Registries. Keep protocol/transition blocks as a whole.
    private static final Prefix GLOBAL_V6 = Prefix.parse("2000::/3");
    private static final List<Prefix> EXCLUDED = Stream.of(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
            "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
            "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
            "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20").map(Prefix::parse).toList();

    static boolean allows(InetAddress address) {
        byte[] bytes = address.getAddress();
        return (bytes.length == 4 || GLOBAL_V6.contains(bytes)) && EXCLUDED.stream().noneMatch(p -> p.contains(bytes));
    }

    private record Prefix(byte[] network, int bits) {
        static Prefix parse(String cidr) {
            String[] parts = cidr.split("/");
            try {
                return new Prefix(InetAddress.getByName(parts[0]).getAddress(), Integer.parseInt(parts[1]));
            } catch (UnknownHostException ex) {
                throw new ExceptionInInitializerError(ex);
            }
        }

        boolean contains(byte[] address) {
            if (address.length != network.length) {
                return false;
            }
            for (int bit = 0; bit < bits; bit += 8) {
                int mask = 0xff << Math.max(0, bit + 8 - bits);
                if (((network[bit / 8] ^ address[bit / 8]) & mask) != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    private PublicAddresses() {}
}
