import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.CancelledKeyException;
import java.nio.channels.SelectionKey;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

public class ClientSession {

    public enum State { GREETING, AUTHENTICATING, REQUEST, RESOLVING, CONNECTING, RELAY, CLOSING }

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final int READ_BUDGET = 64 * 1024;
    static final int MAX_BUFFER = 256 * 1024;
    static final int READ_ROOM_MIN = 16 * 1024;
    private static final int READ_CHUNK = 16 * 1024;

    private static final byte SOCKS_VERSION = 0x05;
    private static final byte AUTH_VERSION = 0x01;
    private static final byte AUTH_METHOD_NONE = 0x00;
    private static final byte AUTH_METHOD_USERPASS = 0x02;
    private static final byte AUTH_METHOD_NO_ACCEPTABLE = (byte) 0xFF;
    private static final byte AUTH_STATUS_OK = 0x00;
    private static final byte AUTH_STATUS_FAIL = 0x01;
    private static final byte CMD_CONNECT = 0x01;
    private static final byte RSV_EXPECTED = 0x00;
    private static final byte ATYP_IPV4 = 0x01;
    private static final byte ATYP_DOMAIN = 0x03;

    private static final byte REP_SUCCESS = 0x00;
    private static final byte REP_GENERAL_FAILURE = 0x01;
    private static final byte REP_HOST_UNREACHABLE = 0x04;
    private static final byte REP_CONNECTION_REFUSED = 0x05;
    private static final byte REP_COMMAND_NOT_SUPPORTED = 0x07;
    private static final byte REP_ATYP_NOT_SUPPORTED = 0x08;

    private static final int PORT_SHIFT = 8;
    private static final int BYTE_MASK = 0xFF;
    private static final String IPV4_SEPARATOR = ".";

    private final int id = SEQ.incrementAndGet();
    private final SocksProxy proxy;

    final SocketChannel client;
    SocketChannel remote;
    State state = State.GREETING;
    boolean closed;

    SelectionKey clientKey;
    SelectionKey remoteKey;

    ByteBuffer clientIn, clientOut, remoteIn, remoteOut;
    boolean clientEof, remoteEof;
    private boolean clientWriteShutdown;
    private boolean remoteWriteShutdown;

    private byte[] dstAddr;
    private String dstName;
    private int dstPort;
    private DnsResolver.Query dnsQuery;

    private long bytesClientToRemote;
    private long bytesRemoteToClient;
    private int readBudgetLeft;

    private final String reqUser;
    private final String reqPass;

    ClientSession(SocketChannel client, SocksProxy proxy, String reqUser, String reqPass) {
        this.client = client;
        this.proxy = proxy;
        this.reqUser = reqUser;
        this.reqPass = reqPass;
    }

    void attachClient(SelectionKey k) { this.clientKey = k; }

    String tag() {
        String peer;
        try { peer = String.valueOf(client.getRemoteAddress()); }
        catch (IOException e) { peer = "?"; }
        return Log.tag(id, peer);
    }

    void readFromClient() throws IOException {
        readBudgetLeft = READ_BUDGET;
        while (readBudgetLeft > 0) {
            int roomInRemote = MAX_BUFFER - Buffers.size(remoteOut) - Buffers.size(clientIn);
            if (roomInRemote <= 0) return;
            int want = Math.min(READ_CHUNK, Math.min(roomInRemote, readBudgetLeft));
            ByteBuffer grown = Buffers.ensureWritable(clientIn, want, MAX_BUFFER);
            if (grown == null) return;
            clientIn = grown;
            int savedLimit = clientIn.limit();
            clientIn.limit(clientIn.position() + want);
            int n;
            try {
                n = client.read(clientIn);
            } finally {
                clientIn.limit(savedLimit);
            }
            if (n < 0) { clientEof = true; return; }
            if (n == 0) return;
            readBudgetLeft -= n;
        }
    }

    void readFromRemote() throws IOException {
        readBudgetLeft = READ_BUDGET;
        while (readBudgetLeft > 0) {
            int roomInClient = MAX_BUFFER - Buffers.size(clientOut) - Buffers.size(remoteIn);
            if (roomInClient <= 0) return;
            int want = Math.min(READ_CHUNK, Math.min(roomInClient, readBudgetLeft));
            ByteBuffer grown = Buffers.ensureWritable(remoteIn, want, MAX_BUFFER);
            if (grown == null) return;
            remoteIn = grown;
            int savedLimit = remoteIn.limit();
            remoteIn.limit(remoteIn.position() + want);
            int n;
            try {
                n = remote.read(remoteIn);
            } finally {
                remoteIn.limit(savedLimit);
            }
            if (n < 0) { remoteEof = true; return; }
            if (n == 0) return;
            readBudgetLeft -= n;
        }
    }

    void tryAdvance(SocksProxy ignored) {
        if (closed) return;
        try {
            if (state == State.GREETING) tryGreeting();
            if (state == State.AUTHENTICATING) tryAuthenticate();
            if (state == State.REQUEST) tryRequest();
        } catch (IOException e) {
            closeAll("io error in advance: " + e.getMessage());
            return;
        }
        if (clientEof && !closed && isHandshakeState()) {
            Log.info("%s client EOF during handshake in %s", tag(), state);
            closeAll("client EOF during handshake");
        }
    }

    private boolean isHandshakeState() {
        return state == State.GREETING
                || state == State.AUTHENTICATING
                || state == State.REQUEST;
    }

    private void tryGreeting() {
        ByteBuffer in = Buffers.toReadMode(clientIn);
        if (in == null || in.remaining() < 2) { clientIn = Buffers.toWriteMode(in); return; }
        int base = in.position();
        if (in.get(base) != SOCKS_VERSION) {
            Log.warn("%s bad greeting VER=0x%02x", tag(), in.get(base) & BYTE_MASK);
            clientIn = Buffers.toWriteMode(in);
            closeAll("bad greeting version");
            return;
        }
        int n = in.get(base + 1) & BYTE_MASK;
        if (in.remaining() < 2 + n) { clientIn = Buffers.toWriteMode(in); return; }

        boolean noAuth = false;
        boolean userPass = false;
        StringBuilder methods = new StringBuilder();
        for (int i = 0; i < n; i++) {
            byte m = in.get(base + 2 + i);
            methods.append(String.format("%02x", m)).append(i + 1 < n ? "," : "");
            if (m == AUTH_METHOD_NONE) noAuth = true;
            if (m == AUTH_METHOD_USERPASS) userPass = true;
        }
        in.position(base + 2 + n);
        clientIn = Buffers.toWriteMode(in);
        Log.debug("%s greeting methods=[%s] noAuth=%s userPass=%s", tag(), methods, noAuth, userPass);

        if (reqUser != null && reqPass != null && userPass) {
            if (!enqueueClientOutOrClose(new byte[]{SOCKS_VERSION, AUTH_METHOD_USERPASS})) return;
            state = State.AUTHENTICATING;
        } else if (noAuth) {
            if (!enqueueClientOutOrClose(new byte[]{SOCKS_VERSION, AUTH_METHOD_NONE})) return;
            state = State.REQUEST;
        } else {
            Log.info("%s no acceptable auth method", tag());
            if (!enqueueClientOutOrClose(new byte[]{SOCKS_VERSION, AUTH_METHOD_NO_ACCEPTABLE})) return;
            enterClosing();
        }
    }

    private void tryAuthenticate() {
        ByteBuffer in = Buffers.toReadMode(clientIn);
        if (in == null || in.remaining() < 2) { clientIn = Buffers.toWriteMode(in); return; }

        int base = in.position();
        if (in.get(base) != AUTH_VERSION) {
            clientIn = Buffers.toWriteMode(in);
            closeAll("bad auth version");
            return;
        }

        int ulen = in.get(base + 1) & BYTE_MASK;
        if (in.remaining() < 2 + ulen + 1) { clientIn = Buffers.toWriteMode(in); return; }

        int plen = in.get(base + 2 + ulen) & BYTE_MASK;
        if (in.remaining() < 2 + ulen + 1 + plen) { clientIn = Buffers.toWriteMode(in); return; }

        byte[] uBytes = new byte[ulen];
        for (int i = 0; i < ulen; i++) uBytes[i] = in.get(base + 2 + i);
        String user = new String(uBytes, StandardCharsets.US_ASCII);

        byte[] pBytes = new byte[plen];
        for (int i = 0; i < plen; i++) pBytes[i] = in.get(base + 3 + ulen + i);
        String pass = new String(pBytes, StandardCharsets.US_ASCII);

        in.position(base + 2 + ulen + 1 + plen);
        clientIn = Buffers.toWriteMode(in);

        if (reqUser.equals(user) && reqPass.equals(pass)) {
            Log.info("%s auth success for user '%s'", tag(), user);
            if (!enqueueClientOutOrClose(new byte[]{AUTH_VERSION, AUTH_STATUS_OK})) return;
            state = State.REQUEST;
        } else {
            Log.warn("%s auth failed for user '%s'", tag(), user);
            if (!enqueueClientOutOrClose(new byte[]{AUTH_VERSION, AUTH_STATUS_FAIL})) return;
            enterClosing();
        }
    }

    private void tryRequest() throws IOException {
        ByteBuffer in = Buffers.toReadMode(clientIn);
        if (in == null || in.remaining() < 4) { clientIn = Buffers.toWriteMode(in); return; }
        int base = in.position();
        if (in.get(base) != SOCKS_VERSION) { clientIn = Buffers.toWriteMode(in); closeAll("bad request VER"); return; }
        byte cmd = in.get(base + 1);
        byte rsv = in.get(base + 2);
        byte atyp = in.get(base + 3);
        if (rsv != RSV_EXPECTED) { clientIn = Buffers.toWriteMode(in); closeAll("bad RSV"); return; }
        if (cmd != CMD_CONNECT) {
            clientIn = Buffers.toWriteMode(in);
            Log.info("%s unsupported CMD=0x%02x", tag(), cmd & BYTE_MASK);
            sendReply(REP_COMMAND_NOT_SUPPORTED);
            return;
        }

        int need;
        if (atyp == ATYP_IPV4) {
            need = 4 + 4 + 2;
        } else if (atyp == ATYP_DOMAIN) {
            if (in.remaining() < 5) { clientIn = Buffers.toWriteMode(in); return; }
            int len = in.get(base + 4) & BYTE_MASK;
            need = 4 + 1 + len + 2;
        } else {
            clientIn = Buffers.toWriteMode(in);
            Log.info("%s unsupported ATYP=0x%02x", tag(), atyp & BYTE_MASK);
            sendReply(REP_ATYP_NOT_SUPPORTED);
            return;
        }
        if (in.remaining() < need) { clientIn = Buffers.toWriteMode(in); return; }

        if (atyp == ATYP_IPV4) {
            dstAddr = new byte[4];
            for (int i = 0; i < 4; i++) dstAddr[i] = in.get(base + 4 + i);
            dstPort = ((in.get(base + 8) & BYTE_MASK) << PORT_SHIFT) | (in.get(base + 9) & BYTE_MASK);
            Log.info("%s CONNECT ipv4 %s:%d", tag(), ipString(dstAddr), dstPort);
        } else {
            int len = in.get(base + 4) & BYTE_MASK;
            byte[] nameBytes = new byte[len];
            for (int i = 0; i < len; i++) nameBytes[i] = in.get(base + 5 + i);
            dstName = new String(nameBytes, StandardCharsets.US_ASCII);
            dstPort = ((in.get(base + 5 + len) & BYTE_MASK) << PORT_SHIFT) | (in.get(base + 6 + len) & BYTE_MASK);
            Log.info("%s CONNECT domain %s:%d", tag(), dstName, dstPort);
        }
        in.position(base + need);
        clientIn = Buffers.toWriteMode(in);

        if (dstName != null) {
            state = State.RESOLVING;
            final ClientSession self = this;
            dnsQuery = proxy.dns().resolve(dstName, new DnsResolver.Callback() {
                @Override public void onResolved(byte[] ipv4) {
                    self.dnsQuery = null;
                    if (self.closed) return;
                    self.dstAddr = ipv4;
                    self.dstName = null;
                    self.startConnect();
                }
                @Override public void onFailure() {
                    self.dnsQuery = null;
                    if (self.closed) return;
                    Log.info("%s dns failure -> REP=0x04", self.tag());
                    self.sendReply(REP_HOST_UNREACHABLE);
                }
            });
        } else {
            startConnect();
        }
    }

    void startConnect() {
        if (closed) return;
        try {
            remote = SocketChannel.open();
            remote.configureBlocking(false);
            InetSocketAddress target = new InetSocketAddress(
                    InetAddress.getByAddress(dstAddr), dstPort);
            Log.debug("%s connecting to %s", tag(), target);
            boolean connected = remote.connect(target);
            remoteKey = remote.register(proxy.selector(),
                    connected ? SelectionKey.OP_READ : SelectionKey.OP_CONNECT, this);
            if (connected) onConnected();
            else state = State.CONNECTING;
            proxy.updateInterestOps(this);
        } catch (IOException e) {
            Log.warn("%s connect to %s:%d failed: %s", tag(),
                    ipString(dstAddr), dstPort, e.toString());
            sendReply(REP_CONNECTION_REFUSED);
        }
    }

    void onConnected() {
        if (closed) return;
        state = State.RELAY;
        byte[] bndAddr = new byte[]{0, 0, 0, 0};
        int bndPort = 0;
        try {
            java.net.InetSocketAddress local = (java.net.InetSocketAddress) remote.getLocalAddress();
            if (local != null && local.getAddress() != null) {
                byte[] raw = local.getAddress().getAddress();
                if (raw.length == 4) bndAddr = raw;
            }
            if (local != null) bndPort = local.getPort();
        } catch (IOException ignored) {}
        Log.info("%s connected to %s:%d (bnd %s:%d)", tag(), ipString(dstAddr), dstPort,
                ipString(bndAddr), bndPort);
        if (!enqueueClientOutOrClose(new byte[]{
                SOCKS_VERSION, REP_SUCCESS, RSV_EXPECTED, ATYP_IPV4,
                bndAddr[0], bndAddr[1], bndAddr[2], bndAddr[3],
                (byte) ((bndPort >> PORT_SHIFT) & BYTE_MASK),
                (byte) (bndPort & BYTE_MASK)
        })) return;
    }

    void onConnectFailed() {
        Log.warn("%s finishConnect=false", tag());
        sendReply(REP_CONNECTION_REFUSED);
    }

    void writeToClient() throws IOException {
        if (clientOut == null) return;
        ByteBuffer out = Buffers.toReadMode(clientOut);
        client.write(out);
        clientOut = Buffers.toWriteMode(out);
        if (Buffers.size(clientOut) == 0) clientOut = null;
    }

    void writeToRemote() throws IOException {
        if (remoteOut == null || remote == null) return;
        ByteBuffer out = Buffers.toReadMode(remoteOut);
        remote.write(out);
        remoteOut = Buffers.toWriteMode(out);
        if (Buffers.size(remoteOut) == 0) remoteOut = null;
    }

    void pump() {
        if (closed) return;
        if (state == State.RELAY || state == State.CONNECTING) {
            if (Buffers.size(clientIn) > 0) {
                int n = Buffers.size(clientIn);
                ByteBuffer in = Buffers.toReadMode(clientIn);
                if (!enqueueRemoteOut(in)) {
                    clientIn = Buffers.toWriteMode(in);
                    return;
                }
                clientIn = null;
                bytesClientToRemote += n;
                if (Log.isDebug()) Log.debug("%s C->R %d B (total %d)", tag(), n, bytesClientToRemote);
            }
            if (Buffers.size(remoteIn) > 0) {
                int n = Buffers.size(remoteIn);
                ByteBuffer in = Buffers.toReadMode(remoteIn);
                if (!enqueueClientOut(in)) {
                    remoteIn = Buffers.toWriteMode(in);
                    return;
                }
                remoteIn = null;
                bytesRemoteToClient += n;
                if (Log.isDebug()) Log.debug("%s R->C %d B (total %d)", tag(), n, bytesRemoteToClient);
            }
        }
        if (state == State.RELAY) {
            if (clientEof && remoteOut == null && remote != null && !remoteWriteShutdown) {
                Log.debug("%s client EOF -> shutdown remote output", tag());
                try { remote.shutdownOutput(); } catch (IOException ignored) {}
                remoteWriteShutdown = true;
            }
            if (remoteEof && clientOut == null && !clientWriteShutdown) {
                Log.debug("%s remote EOF -> shutdown client output", tag());
                try { client.shutdownOutput(); } catch (IOException ignored) {}
                clientWriteShutdown = true;
            }
            if (clientEof && remoteEof && clientOut == null && remoteOut == null) {
                Log.info("%s done C->R=%d R->C=%d",
                        tag(), bytesClientToRemote, bytesRemoteToClient);
                closeAll("both sides EOF, queues empty");
                return;
            }
        }
        if (state == State.CLOSING && clientOut == null) {
            closeAll("closing after reply flush");
        }
    }

    private boolean enqueueClientOutOrClose(byte[] data) {
        if (enqueueClientOut(data)) return true;
        closeAll("cannot enqueue client reply");
        return false;
    }

    boolean enqueueClientOut(byte[] data) { return enqueueClientOut(ByteBuffer.wrap(data)); }

    boolean enqueueClientOut(ByteBuffer data) {
        if (closed) return false;
        ByteBuffer r = append(clientOut, data);
        if (r == null) {
            Log.debug("%s clientOut full, backpressure", tag());
            return false;
        }
        clientOut = r;
        return true;
    }

    boolean enqueueRemoteOut(ByteBuffer data) {
        if (closed) return false;
        ByteBuffer r = append(remoteOut, data);
        if (r == null) {
            Log.debug("%s remoteOut full, backpressure", tag());
            return false;
        }
        remoteOut = r;
        return true;
    }

    private static ByteBuffer append(ByteBuffer dst, ByteBuffer src) {
        if (src == null || !src.hasRemaining()) return dst;
        ByteBuffer d = Buffers.ensureWritable(dst, src.remaining(), MAX_BUFFER);
        if (d == null) return null;
        d.put(src);
        return d;
    }

    boolean wantsClientWrite() { return Buffers.size(clientOut) > 0; }
    boolean wantsRemoteWrite() { return Buffers.size(remoteOut) > 0; }
    boolean isClientOutFull() { return Buffers.size(clientOut) >= MAX_BUFFER; }
    boolean isRemoteOutFull() { return Buffers.size(remoteOut) >= MAX_BUFFER; }

    boolean hasClientInRoom() {
        return (MAX_BUFFER - Buffers.size(remoteOut) - Buffers.size(clientIn)) >= READ_ROOM_MIN;
    }

    boolean hasRemoteInRoom() {
        return (MAX_BUFFER - Buffers.size(clientOut) - Buffers.size(remoteIn)) >= READ_ROOM_MIN;
    }

    void sendReply(int rep) {
        if (closed) return;
        Log.debug("%s reply REP=0x%02x", tag(), rep);
        if (!enqueueClientOutOrClose(new byte[]{SOCKS_VERSION, (byte) rep, RSV_EXPECTED, ATYP_IPV4, 0, 0, 0, 0, 0, 0})) return;
        enterClosing();
    }

    private void enterClosing() {
        cancelDns();
        state = State.CLOSING;
        if (remote != null) {
            try { remote.close(); } catch (IOException ignored) {}
            if (remoteKey != null) {
                try { remoteKey.cancel(); } catch (CancelledKeyException ignored) {}
            }
            remote = null;
            remoteKey = null;
        }
        remoteIn = null;
        remoteOut = null;
        proxy.updateInterestOps(this);
    }

    private void cancelDns() {
        if (dnsQuery != null) {
            dnsQuery.cancel();
            dnsQuery = null;
        }
    }

    void closeAll(String reason) {
        if (closed) return;
        closed = true;
        cancelDns();
        Log.info("%s closing: %s", tag(), reason);
        try { client.close(); } catch (IOException ignored) {}
        if (remote != null) try { remote.close(); } catch (IOException ignored) {}
        if (clientKey != null) { try { clientKey.cancel(); } catch (CancelledKeyException ignored) {} }
        if (remoteKey != null) { try { remoteKey.cancel(); } catch (CancelledKeyException ignored) {} }
        clientIn = clientOut = remoteIn = remoteOut = null;
    }

    private static String ipString(byte[] ip) {
        return (ip[0] & BYTE_MASK) + IPV4_SEPARATOR + (ip[1] & BYTE_MASK)
                + IPV4_SEPARATOR + (ip[2] & BYTE_MASK) + IPV4_SEPARATOR + (ip[3] & BYTE_MASK);
    }
}