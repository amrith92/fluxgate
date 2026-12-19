package io.ratebraid.core.policy;

import java.net.InetAddress;
import java.net.UnknownHostException;

/** Numeric IPv4/IPv6 CIDR trie. No DNS resolution is permitted. */
final class PatriciaTrie {

    private final Node ipv4 = new Node();
    private final Node ipv6 = new Node();
    private boolean frozen;

    void insert(String cidr) {
        if (frozen) {
            throw new IllegalStateException("Trie already frozen");
        }
        String[] parts = cidr.split("/", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("invalid CIDR");
        }
        byte[] address = parse(parts[0]);
        int length = parts.length == 1 ? address.length * 8 : Integer.parseInt(parts[1]);
        if (length < 0 || length > address.length * 8) {
            throw new IllegalArgumentException("invalid CIDR prefix length");
        }
        Node node = address.length == 4 ? ipv4 : ipv6;
        for (int i = 0; i < length; i++) {
            int bit = bit(address, i);
            if (node.children[bit] == null) {
                node.children[bit] = new Node();
            }
            node = node.children[bit];
        }
        node.terminal = true;
    }

    void freeze() {
        frozen = true;
    }

    boolean matches(String ip) {
        if (!frozen) {
            throw new IllegalStateException("Trie must be frozen before lookups");
        }
        if (ip == null || ip.indexOf(':') < 0) {
            long bits = ipv4Bits(ip);
            if (bits < 0) {
                return false;
            }
            Node node = ipv4;
            for (int i = 31; node != null && i >= 0; i--) {
                if (node.terminal) {
                    return true;
                }
                node = node.children[(int) (bits >>> i) & 1];
            }
            return node != null && node.terminal;
        }
        final byte[] address;
        try {
            address = parse(ip);
        } catch (IllegalArgumentException e) {
            return false;
        }
        Node node = address.length == 4 ? ipv4 : ipv6;
        for (int i = 0; node != null && i < address.length * 8; i++) {
            if (node.terminal) {
                return true;
            }
            node = node.children[bit(address, i)];
        }
        return node != null && node.terminal;
    }

    static String canonical(String ip) {
        if (ip == null) {
            return null;
        }
        if (ip.indexOf(':') < 0) {
            return ipv4Bits(ip) < 0 ? null : ip;
        }
        try {
            return InetAddress.getByAddress(parse(ip)).getHostAddress();
        } catch (UnknownHostException | IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] parse(String ip) {
        if (ip == null || ip.length() > 45 || ip.isEmpty()) {
            throw new IllegalArgumentException("invalid IP literal");
        }
        if (ip.indexOf(':') >= 0) {
            for (int i = 0; i < ip.length(); i++) {
                char ch = ip.charAt(i);
                if (!(ch == ':' || ch == '.' || ch >= '0' && ch <= '9'
                        || ch >= 'a' && ch <= 'f' || ch >= 'A' && ch <= 'F')) {
                    throw new IllegalArgumentException("invalid IPv6 literal");
                }
            }
            try {
                return InetAddress.getByName(ip).getAddress();
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("invalid IPv6 literal", e);
            }
        }
        long bits = ipv4Bits(ip);
        if (bits < 0L) {
            throw new IllegalArgumentException("invalid IPv4 literal");
        }
        return new byte[]{(byte) (bits >>> 24), (byte) (bits >>> 16), (byte) (bits >>> 8), (byte) bits};
    }

    /** Non-throwing primitive parse: all unsigned IPv4 bit patterns fit in a long. */
    private static long ipv4Bits(String ip) {
        if (ip == null || ip.length() < 7 || ip.length() > 15) {
            return -1;
        }
        long bits = 0;
        int octet = 0;
        int digits = 0;
        int value = 0;
        for (int i = 0; i <= ip.length(); i++) {
            char ch = i == ip.length() ? '.' : ip.charAt(i);
            if (ch == '.') {
                if (digits == 0 || octet == 4 || value > 255) {
                    return -1;
                }
                bits = bits << 8 | value;
                octet++;
                digits = 0;
                value = 0;
            } else {
                if (ch < '0' || ch > '9' || digits == 3 || digits > 0 && value == 0) {
                    return -1;
                }
                value = value * 10 + ch - '0';
                digits++;
            }
        }
        return octet == 4 ? bits : -1;
    }

    private static int bit(byte[] address, int index) {
        return (address[index / 8] >>> (7 - index % 8)) & 1;
    }

    private static final class Node {
        private final Node[] children = new Node[2];
        private boolean terminal;
    }
}
