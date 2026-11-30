import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.*;
import java.util.Iterator;
import java.util.Set;

public class SocksProxy {

    private static final int MAX_ACCEPTS_PER_TICK = 64;
    private static final int MAX_EVENTS_PER_TICK = 256;

    private final Selector selector;
    private final ServerSocketChannel server;
    private final DnsResolver dns;
    private final String authUser;
    private final String authPass;

    public SocksProxy(int port, String dnsSpec, String authUser, String authPass) throws IOException {
        this.authUser = authUser;
        this.authPass = authPass;
        this.selector = Selector.open();
        this.server = ServerSocketChannel.open();
        this.server.bind(new InetSocketAddress(port));
        this.server.configureBlocking(false);
        this.server.register(selector, SelectionKey.OP_ACCEPT);
        this.dns = new DnsResolver(selector, dnsSpec);

        String authLog = (authUser != null) ? "username/password required" : "no auth";
        Log.info("listening on %s, dns=%s, auth=%s", server.getLocalAddress(), dns.resolverAddr(), authLog);
    }

    Selector selector() { return selector; }
    DnsResolver dns() { return dns; }

    public void run() {
        Log.info("event loop started");
        try {
            while (!Thread.currentThread().isInterrupted()) {
                long timeout = dns.onTick();
                Set<SelectionKey> keys = selector.selectedKeys();

                if (keys.isEmpty()) {
                    if (timeout == Long.MAX_VALUE) {
                        selector.select();
                    } else if (timeout <= 0) {
                        selector.selectNow();
                    } else {
                        selector.select(timeout);
                    }
                    keys = selector.selectedKeys();
                }

                if (!keys.isEmpty()) {
                    Iterator<SelectionKey> it = keys.iterator();
                    int processed = 0;
                    while (it.hasNext() && processed < MAX_EVENTS_PER_TICK) {
                        SelectionKey key = it.next();
                        it.remove();
                        processed++;
                        try {
                            handleKey(key);
                        } catch (CancelledKeyException e) {
                            Log.debug("cancelled key: %s", key);
                        } catch (IOException e) {
                            Object att = key.attachment();
                            if (att instanceof ClientSession cs) {
                                Log.warn("I/O error in session %s: %s", cs.tag(), e.toString());
                                cs.closeAll("io error: " + e.getMessage());
                            } else {
                                Log.error("I/O error: %s", e.toString());
                            }
                        } catch (RuntimeException e) {
                            Object att = key.attachment();
                            if (att instanceof ClientSession cs) cs.closeAll("runtime: " + e);
                            Log.error("unexpected error: %s", e);
                            e.printStackTrace();
                        }
                    }
                }
            }
        } catch (IOException e) {
            Log.error("fatal: %s", e.toString());
        } finally {
            try { server.close(); } catch (IOException ignored) {}
            try { dns.close(); } catch (IOException ignored) {}
            try { selector.close(); } catch (IOException ignored) {}
            Log.info("event loop stopped");
        }
    }

    private void handleKey(SelectionKey key) throws IOException {
        if (!key.isValid()) return;
        Object att = key.attachment();

        if (key.isAcceptable()) {
            acceptNew();
            return;
        }
        if (att == dns) {
            if (key.isReadable()) dns.onReadable();
            return;
        }
        if (att instanceof ClientSession cs) handleSession(cs, key);
    }

    private void handleSession(ClientSession cs, SelectionKey key) throws IOException {
        if (cs.closed) return;
        if (Log.isDebug()) Log.debug("%s ready %s", cs.tag(), describeOps(key.readyOps()));

        if (key.channel() == cs.client) {
            if (key.isValid() && key.isReadable()) cs.readFromClient();
            if (cs.closed) return;
            if (cs.state == ClientSession.State.GREETING
                    || cs.state == ClientSession.State.AUTHENTICATING
                    || cs.state == ClientSession.State.REQUEST) {
                cs.tryAdvance(this);
            }
            if (cs.closed) return;
            if (key.isValid() && key.isWritable()) cs.writeToClient();
        } else if (key.channel() == cs.remote) {
            if (key.isValid() && key.isConnectable()) {
                boolean connected;
                try {
                    connected = cs.remote.finishConnect();
                } catch (IOException e) {
                    Log.warn("%s finishConnect: %s", cs.tag(), e.toString());
                    cs.onConnectFailed();
                    return;
                }
                if (!connected) return;
                cs.onConnected();
                if (cs.closed) return;
            }
            if (key.isValid() && key.isReadable()) cs.readFromRemote();
            if (cs.closed) return;
            if (key.isValid() && key.isWritable()) cs.writeToRemote();
        }

        cs.pump();
        if (!cs.closed) updateInterestOps(cs);
    }

    private void acceptNew() throws IOException {
        SocketChannel ch;
        int accepted = 0;
        while (accepted < MAX_ACCEPTS_PER_TICK && (ch = server.accept()) != null) {
            accepted++;
            try {
                ch.configureBlocking(false);
                ClientSession cs = new ClientSession(ch, this, authUser, authPass);
                SelectionKey key = ch.register(selector, SelectionKey.OP_READ, cs);
                cs.attachClient(key);
                Log.info("accepted %s", cs.tag());
            } catch (IOException | RuntimeException e) {
                try { ch.close(); } catch (IOException ignored) {}
                throw e;
            }
        }
    }

    void updateInterestOps(ClientSession cs) {
        if (cs.closed) return;
        try {
            if (cs.clientKey != null && cs.clientKey.isValid()) {
                int ops = 0;
                boolean canRead = !cs.clientEof
                        && cs.state != ClientSession.State.CLOSING
                        && cs.hasClientInRoom();
                if (canRead) ops |= SelectionKey.OP_READ;
                if (cs.wantsClientWrite()) ops |= SelectionKey.OP_WRITE;
                if (cs.clientKey.interestOps() != ops) {
                    if (Log.isDebug()) Log.debug("%s client ops -> %s", cs.tag(), describeOps(ops));
                    cs.clientKey.interestOps(ops);
                }
            }
            if (cs.remoteKey != null && cs.remoteKey.isValid() && cs.remote != null) {
                int ops;
                if (cs.state == ClientSession.State.CONNECTING) {
                    ops = SelectionKey.OP_CONNECT;
                } else if (cs.state == ClientSession.State.RELAY) {
                    ops = 0;
                    boolean canRead = !cs.remoteEof && cs.hasRemoteInRoom();
                    if (canRead) ops |= SelectionKey.OP_READ;
                    if (cs.wantsRemoteWrite()) ops |= SelectionKey.OP_WRITE;
                } else {
                    ops = 0;
                }
                if (cs.remoteKey.interestOps() != ops) {
                    if (Log.isDebug()) Log.debug("%s remote ops -> %s", cs.tag(), describeOps(ops));
                    cs.remoteKey.interestOps(ops);
                }
            }
        } catch (CancelledKeyException ignored) {
            cs.closeAll("cancelled key");
        }
    }

    private static String describeOps(int ops) {
        if (ops == 0) return "0";
        StringBuilder sb = new StringBuilder();
        if ((ops & SelectionKey.OP_READ) != 0) sb.append("R");
        if ((ops & SelectionKey.OP_WRITE) != 0) sb.append("W");
        if ((ops & SelectionKey.OP_CONNECT) != 0) sb.append("C");
        if ((ops & SelectionKey.OP_ACCEPT) != 0) sb.append("A");
        return sb.toString();
    }
}
