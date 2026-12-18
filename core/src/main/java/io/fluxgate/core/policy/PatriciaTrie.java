package io.fluxgate.core.policy;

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
            if (!ip.matches("[0-9a-fA-F:.]+")) {
                throw new IllegalArgumentException("invalid IPv6 literal");
            }
            try {
                return InetAddress.getByName(ip).getAddress();
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("invalid IPv6 literal", e);
            }
        }
        String[] parts = ip.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("invalid IPv4 literal");
        }
        byte[] bytes = new byte[4];
        for (int i = 0; i < parts.length; i++) {
            if (!parts[i].matches("0|[1-9][0-9]{0,2}")) {
                throw new IllegalArgumentException("invalid IPv4 literal");
            }
            int value = Integer.parseInt(parts[i]);
            if (value > 255) {
                throw new IllegalArgumentException("invalid IPv4 literal");
            }
            bytes[i] = (byte) value;
        }
        return bytes;
    }

    private static int bit(byte[] address, int index) {
        return (address[index / 8] >>> (7 - index % 8)) & 1;
    }

    private static final class Node {
        private final Node[] children = new Node[2];
        private boolean terminal;
    }
}
