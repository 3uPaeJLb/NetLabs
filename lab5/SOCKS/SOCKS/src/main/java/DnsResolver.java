import org.xbill.DNS.*;
import org.xbill.DNS.Record;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

public class DnsResolver {

    private static final int MAX_ATTEMPTS = 3;
    private static final long TIMEOUT_MS = 2000L;
    private static final long TIMEOUT_NS = TIMEOUT_MS * 1_000_000L;
    private static final long NS_PER_MS = 1_000_000L;
    private static final int MAX_PENDING = 60000;
    private static final int MAX_READS_PER_TICK = 64;
    private static final int MAX_CNAME_DEPTH = 8;

    private static final int DNS_PORT = 53;
    private static final int MAX_UDP_PACKET = 1500;
    private static final int ID_SPACE = 0x10000;
    private static final int ID_MASK = 0xFFFF;

    private static final String RESOLV_CONF = "/etc/resolv.conf";
    private static final String NAMESERVER_PREFIX = "nameserver";
    private static final String IPV4_REGEX = "\\.";
    private static final int IPV4_PARTS = 4;
    private static final int OCTET_MIN = 0;
    private static final int OCTET_MAX = 255;
    private static final int PORT_MIN = 1;
    private static final int PORT_MAX = 65535;
    private static final String DNS_NAME_SUFFIX = ".";
    private static final String WHITESPACE_REGEX = "\\s+";
    private static final int NAMESERVER_MIN_PARTS = 2;

    private final DatagramChannel channel;
    private final InetSocketAddress resolverAddr;
    private final Map<Integer, Pending> pending = new HashMap<>();

    public interface Callback {
        void onResolved(byte[] ipv4);
        void onFailure();
    }

    public final class Query {
        private final int id;
        private boolean done;
        Query(int id) { this.id = id; }
        public void cancel() {
            if (done) return;
            done = true;
            cancelInternal(id);
        }
        void markDone() { done = true; }
    }

    private static final class Pending {
        final String name;
        final Name qname;
        final Callback cb;
        final Query query;
        int attempts;
        long deadlineNanos;
        byte[] wire;
        Pending(String name, Name qname, Callback cb, Query query) {
            this.name = name;
            this.qname = qname;
            this.cb = cb;
            this.query = query;
        }
    }

    public DnsResolver(Selector selector, String resolverSpec) throws IOException {
        this.resolverAddr = parseResolver(resolverSpec);
        this.channel = DatagramChannel.open();
        this.channel.configureBlocking(false);
        this.channel.bind(null);
        this.channel.register(selector, SelectionKey.OP_READ, this);
    }

    InetSocketAddress resolverAddr() { return resolverAddr; }

    private static InetSocketAddress parseResolver(String spec) {
        if (spec != null) {
            int idx = spec.lastIndexOf(':');
            if (idx <= 0) throw new IllegalArgumentException("Bad resolver spec: " + spec);
            String host = spec.substring(0, idx);
            int port;
            try { port = Integer.parseInt(spec.substring(idx + 1)); }
            catch (NumberFormatException e) {
                throw new IllegalArgumentException("Bad resolver port: " + spec);
            }
            if (port < PORT_MIN || port > PORT_MAX) {
                throw new IllegalArgumentException("Bad resolver port: " + spec);
            }
            return new InetSocketAddress(parseIpv4(host), port);
        }

        boolean sawFile = false;
        try {
            java.io.File f = new java.io.File(RESOLV_CONF);
            if (f.isFile()) {
                sawFile = true;
                try (var r = new java.io.BufferedReader(new java.io.FileReader(f))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        line = line.trim();
                        if (line.startsWith(NAMESERVER_PREFIX)) {
                            String[] parts = line.split(WHITESPACE_REGEX);
                            if (parts.length >= NAMESERVER_MIN_PARTS) {
                                try {
                                    return new InetSocketAddress(parseIpv4(parts[1]), DNS_PORT);
                                } catch (IllegalArgumentException e) {
                                    Log.warn("dns: skip non-IPv4 nameserver %s", parts[1]);
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.warn("dns: failed to read %s: %s", RESOLV_CONF, e.toString());
        }

        if (!sawFile) {
            throw new IllegalStateException(
                    "No DNS resolver configured: " + RESOLV_CONF + " is missing and no dns spec given");
        }
        throw new IllegalStateException(
                "No IPv4 nameserver found in " + RESOLV_CONF + " and no dns spec given");
    }

    private static InetAddress parseIpv4(String host) {
        String[] parts = host.split(IPV4_REGEX);
        if (parts.length != IPV4_PARTS) throw new IllegalArgumentException("Not an IPv4 literal: " + host);
        byte[] b = new byte[IPV4_PARTS];
        for (int i = 0; i < IPV4_PARTS; i++) {
            int v;
            try { v = Integer.parseInt(parts[i]); }
            catch (NumberFormatException e) {
                throw new IllegalArgumentException("Not an IPv4 literal: " + host);
            }
            if (v < OCTET_MIN || v > OCTET_MAX) throw new IllegalArgumentException("Not an IPv4 literal: " + host);
            b[i] = (byte) v;
        }
        try { return InetAddress.getByAddress(b); }
        catch (UnknownHostException e) {
            throw new IllegalArgumentException("Not an IPv4 literal: " + host);
        }
    }

    public Query resolve(String name, Callback cb) {
        if (pending.size() >= MAX_PENDING) {
            Log.warn("dns: too many pending (%d), reject %s", pending.size(), name);
            cb.onFailure();
            return null;
        }
        try {
            Name qname = Name.fromString(name.endsWith(DNS_NAME_SUFFIX) ? name : name + DNS_NAME_SUFFIX);
            int id = allocId();
            byte[] wire = buildQuery(qname, id);
            Query query = new Query(id);
            Pending p = new Pending(name, qname, cb, query);
            p.wire = wire;
            pending.put(id, p);
            Log.debug("dns: query id=0x%04x name=%s", id, name);
            if (!sendAttempt(id, p)) {
                pending.remove(id);
                query.markDone();
                p.cb.onFailure();
                return null;
            }
            return query;
        } catch (Exception e) {
            Log.warn("dns: build query for %s failed: %s", name, e.toString());
            cb.onFailure();
            return null;
        }
    }

    private void cancelInternal(int id) {
        Pending p = pending.remove(id);
        if (p != null) {
            Log.debug("dns: id=0x%04x cancelled (%s)", id, p.name);
        }
    }

    private int allocId() {
        int id = ThreadLocalRandom.current().nextInt(0, ID_SPACE);
        while (pending.containsKey(id)) id = (id + 1) & ID_MASK;
        return id;
    }

    private byte[] buildQuery(Name qname, int id) throws Exception {
        Record q = Record.newRecord(qname, Type.A, DClass.IN);
        Message m = Message.newQuery(q);
        m.getHeader().setID(id);
        return m.toWire();
    }

    private boolean sendAttempt(int id, Pending p) {
        try {
            channel.send(ByteBuffer.wrap(p.wire), resolverAddr);
            p.attempts++;
            p.deadlineNanos = System.nanoTime() + TIMEOUT_NS;
            Log.debug("dns: send id=0x%04x attempt=%d name=%s", id, p.attempts, p.name);
            return true;
        } catch (IOException e) {
            Log.warn("dns: send id=0x%04x failed: %s", id, e.toString());
            return false;
        }
    }

    public void onReadable() {
        ByteBuffer bb = ByteBuffer.allocate(MAX_UDP_PACKET);
        try {
            for (int i = 0; i < MAX_READS_PER_TICK; i++) {
                bb.clear();
                SocketAddress src = channel.receive(bb);
                if (src == null) return;
                if (!resolverAddr.equals(src)) {
                    Log.debug("dns: ignore packet from unexpected source %s", src);
                    continue;
                }
                bb.flip();
                handleResponse(bb);
            }
        } catch (IOException e) {
            Log.warn("dns: receive failed (transient, pending queries will retry): %s", e.toString());
        }
    }

    private void handleResponse(ByteBuffer bb) {
        try {
            byte[] data = new byte[bb.remaining()];
            bb.get(data);
            Message m = new Message(data);

            if (!m.getHeader().getFlag(Flags.QR)) {
                Log.debug("dns: ignore non-response packet");
                return;
            }

            int id = m.getHeader().getID();
            Pending p = pending.get(id);
            if (p == null) {
                Log.debug("dns: unexpected/expired response id=0x%04x", id);
                return;
            }

            Record q = m.getQuestion();
            if (q == null
                    || q.getType() != Type.A
                    || q.getDClass() != DClass.IN
                    || !p.qname.equals(q.getName())) {
                Log.debug("dns: id=0x%04x question mismatch (got %s, expected %s)",
                        id, q == null ? "null" : q.getName(), p.name);
                return;
            }

            pending.remove(id);
            p.query.markDone();
            byte[] ip = extractA(m, p.qname);
            if (ip == null) {
                Log.info("dns: id=0x%04x name=%s no A record (rcode=%s tc=%s)",
                        id, p.name, m.getRcode(), m.getHeader().getFlag(Flags.TC));
                p.cb.onFailure();
            } else {
                Log.info("dns: id=0x%04x name=%s -> %s", id, p.name,
                        InetAddress.getByAddress(ip).getHostAddress());
                p.cb.onResolved(ip);
            }
        } catch (Exception e) {
            Log.debug("dns: malformed response: %s", e.toString());
        }
    }

    private static byte[] extractA(Message m, Name qname) {
        if (m.getRcode() != Rcode.NOERROR) return null;
        Name current = qname;
        for (int depth = 0; depth < MAX_CNAME_DEPTH; depth++) {
            for (Record r : m.getSection(Section.ANSWER)) {
                if (r instanceof ARecord a && r.getName().equals(current)) {
                    return a.getAddress().getAddress();
                }
            }
            Name next = null;
            for (Record r : m.getSection(Section.ANSWER)) {
                if (r instanceof CNAMERecord c && r.getName().equals(current)) {
                    next = c.getTarget();
                    break;
                }
            }
            if (next == null) return null;
            current = next;
        }
        return null;
    }

    private void failAll() {
        Log.warn("dns: transport failure, failing %d pending queries", pending.size());
        var it = pending.values().iterator();
        while (it.hasNext()) {
            Pending p = it.next();
            it.remove();
            p.query.markDone();
            p.cb.onFailure();
        }
    }

    public void close() throws IOException {
        channel.close();
    }

    public long onTick() {
        if (pending.isEmpty()) return Long.MAX_VALUE;
        long now = System.nanoTime();
        long nextNanos = Long.MAX_VALUE;
        Iterator<Map.Entry<Integer, Pending>> it = pending.entrySet().iterator();
        while (it.hasNext()) {
            var e = it.next();
            Pending p = e.getValue();
            if (now - p.deadlineNanos >= 0) {
                if (p.attempts >= MAX_ATTEMPTS) {
                    it.remove();
                    p.query.markDone();
                    Log.warn("dns: id=0x%04x name=%s timeout after %d attempts",
                            e.getKey(), p.name, p.attempts);
                    p.cb.onFailure();
                } else {
                    Log.debug("dns: id=0x%04x name=%s timeout, retry", e.getKey(), p.name);
                    if (!sendAttempt(e.getKey(), p)) {
                        it.remove();
                        p.query.markDone();
                        p.cb.onFailure();
                    } else {
                        long diff = p.deadlineNanos - nextNanos;
                        if (diff < 0) nextNanos = p.deadlineNanos;
                    }
                }
            } else {
                long diff = p.deadlineNanos - nextNanos;
                if (diff < 0) nextNanos = p.deadlineNanos;
            }
        }
        if (nextNanos == Long.MAX_VALUE) return Long.MAX_VALUE;
        long deltaNanos = nextNanos - now;
        long deltaMs = deltaNanos / NS_PER_MS;
        return deltaMs > 0 ? deltaMs : 1L;
    }
}