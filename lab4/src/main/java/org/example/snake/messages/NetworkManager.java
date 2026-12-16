package org.example.snake.messages;

import org.example.snake.game.GameManager;
import org.example.snake.protocol.SnakesProto;

import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class NetworkManager {
    private static final String MULTICAST_ADDRESS = "239.192.0.4";
    private static final int MULTICAST_PORT = 9192;
    private static final long PENDING_TIMEOUT_MS = 5_000L;

    private final DatagramSocket unicastSocket;
    private final MulticastSocket multicastSendSocket;
    private final MulticastSocket multicastSocket;
    private final InetAddress multicastGroup;
    private final NetworkInterface networkInterface;
    private final InetAddress localAddress;
    private final ConcurrentHashMap<Integer, InetSocketAddress> playerAddresses = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, PendingMessage> pendingMessages = new ConcurrentHashMap<>();
    private final AtomicLong msgSeqGenerator = new AtomicLong(0);

    private final ScheduledExecutorService receiverScheduler;
    private volatile boolean running = false;
    private GameManager gameManager;

    public NetworkManager() throws IOException {
        this.networkInterface = findNetworkInterface();
        this.localAddress = findIpv4(networkInterface);
        System.out.println("LAN interface: " + (networkInterface != null ? networkInterface.getName() : "none")
                + ", local address: " + localAddress);

        if (localAddress != null) {
            this.unicastSocket = new DatagramSocket(new InetSocketAddress(localAddress, 0));
        } else {
            this.unicastSocket = new DatagramSocket();
        }
        this.unicastSocket.setSoTimeout(100);

        MulticastSocket send = new MulticastSocket();
        if (networkInterface != null) {
            send.setNetworkInterface(networkInterface);
        }
        send.setTimeToLive(4);
        this.multicastSendSocket = send;

        this.multicastGroup = InetAddress.getByName(MULTICAST_ADDRESS);
        MulticastSocket recv = new MulticastSocket(null);
        recv.setReuseAddress(true);
        if (networkInterface != null) {
            recv.setNetworkInterface(networkInterface);
        }
        recv.bind(new InetSocketAddress(MULTICAST_PORT));
        if (networkInterface != null) {
            recv.joinGroup(new InetSocketAddress(multicastGroup, MULTICAST_PORT), networkInterface);
        } else {
            recv.joinGroup(multicastGroup);
        }
        recv.setSoTimeout(1000);
        this.multicastSocket = recv;

        this.receiverScheduler = Executors.newScheduledThreadPool(3);
    }

    // ---------- Выбор интерфейса ----------

    private static InetAddress findIpv4(NetworkInterface iface) {
        String forced = System.getProperty("snake.host");
        if (forced != null && !forced.isBlank()) {
            try {
                return InetAddress.getByName(forced.trim());
            } catch (UnknownHostException e) {
                System.err.println("Bad -Dsnake.host=" + forced);
            }
        }
        if (iface == null) return null;
        for (InetAddress addr : Collections.list(iface.getInetAddresses())) {
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                return addr;
            }
        }
        return null;
    }

    private static boolean isVirtual(NetworkInterface iface) {
        String text = (iface.getName() + " " + iface.getDisplayName()).toLowerCase();
        for (String bad : new String[]{
                "docker", "veth", "virbr", "vmnet", "vbox", "virtualbox",
                "vethernet", "hyper-v", "wsl", "tun", "tap", "utun", "vpn",
                "tailscale", "zerotier", "radmin", "famatech", "bridge", "br-",
                "loopback", "pseudo", "awdl", "llw",
                "wan miniport", "npcap", "qos packet", "wfp", "filter"
        }) {
            if (text.contains(bad)) return true;
        }
        return false;
    }

    private static int score(NetworkInterface iface) throws SocketException {
        int score = 0;
        String name = iface.getName().toLowerCase();
        if (isVirtual(iface)) score -= 100;
        for (InetAddress addr : Collections.list(iface.getInetAddresses())) {
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                score += addr.isSiteLocalAddress() ? 50 : 10;
                if (addr.isLinkLocalAddress()) score -= 30;
                break;
            }
        }
        if (name.startsWith("wlan") || name.startsWith("wlp") || name.startsWith("wi-fi")
                || name.startsWith("wifi") || name.startsWith("wireless")) {
            score += 30;
        }
        if (name.startsWith("en") || name.startsWith("eth")) {
            score += 20;
        }
        return score;
    }

    private NetworkInterface findNetworkInterface() throws SocketException {
        String forced = System.getProperty("snake.iface");
        if (forced != null && !forced.isBlank()) {
            NetworkInterface fi = NetworkInterface.getByName(forced.trim());
            if (fi != null) {
                System.out.println("Selected interface from -Dsnake.iface: " + fi.getName());
                return fi;
            }
            System.err.println("Interface not found: " + forced);
        }

        NetworkInterface best = null;
        int bestScore = Integer.MIN_VALUE;
        System.out.println("Available network interfaces:");
        for (NetworkInterface iface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            System.out.println("  - " + iface.getName() + ": " + iface.getDisplayName()
                    + " (up=" + iface.isUp() + ", loopback=" + iface.isLoopback()
                    + ", multicast=" + iface.supportsMulticast() + ")");
            if (!iface.isUp() || iface.isLoopback() || !iface.supportsMulticast()) continue;
            if (findIpv4(iface) == null) continue;
            int sc = score(iface);
            if (best == null || sc > bestScore) {
                best = iface;
                bestScore = sc;
            }
        }
        if (best != null) {
            System.out.println("Selected interface: " + best.getName() + " (score=" + bestScore + ")");
        } else {
            System.err.println("No suitable network interface found!");
        }
        return best;
    }

    // ---------- Жизненный цикл ----------

    public void setGameManager(GameManager gameManager) {
        this.gameManager = gameManager;
    }

    public void start() {
        running = true;
        startReceivers();
        startPendingCleanup();
    }

    public void stop() {
        running = false;
        receiverScheduler.shutdownNow();
        try { unicastSocket.close(); } catch (Exception ignored) {}
        try { multicastSendSocket.close(); } catch (Exception ignored) {}
        try { multicastSocket.close(); } catch (Exception ignored) {}
    }

    // ---------- Генерация msg_seq ----------

    private long nextSeq() {
        return msgSeqGenerator.incrementAndGet();
    }

    // ---------- Отправка ----------

    public void sendSteerMessage(SnakesProto.Direction direction, InetSocketAddress master, int playerId) {
        System.out.println("Sending STEER to " + master + " with playerId: " + playerId);
        SnakesProto.GameMessage message = MessageFactory.createSteerMessage(
                nextSeq(), playerId, direction);
        sendUnicast(message, master);
        add(message, master);
    }

    public void sendMagnetMessage(boolean enabled, InetSocketAddress master, int playerId) {
        SnakesProto.GameMessage message = MessageFactory.createMagnetMessage(
                nextSeq(), playerId, enabled, playerId);
        sendUnicast(message, master);
        add(message, master);
    }

    public void sendJoinMessage(String playerName, String gameName, SnakesProto.NodeRole role, InetSocketAddress master) {
        System.out.println("Sending JOIN to " + master + " for game: " + gameName + " as " + role);
        SnakesProto.GameMessage message = MessageFactory.createJoinMessage(
                nextSeq(), playerName, gameName, role);
        sendUnicast(message, master);
        add(message, master);
    }

    public void sendAck(long msgSeq, int senderId, int receiverId, InetSocketAddress address) {
        SnakesProto.GameMessage message = MessageFactory.createAckMessage(
                msgSeq, senderId, receiverId);
        sendUnicast(message, address);
    }

    private void sendUnicast(SnakesProto.GameMessage message, InetSocketAddress address) {
        try {
            System.out.println("Send " + message.getTypeCase() + " to " + address);
            byte[] data = message.toByteArray();
            DatagramPacket packet = new DatagramPacket(data, data.length, address);
            unicastSocket.send(packet);
        } catch (IOException e) {
            System.err.println("Failed to send " + message.getTypeCase() + " to " + address + ": " + e.getMessage());
        }
    }

    private void add(SnakesProto.GameMessage message, InetSocketAddress address) {
        pendingMessages.put(message.getMsgSeq(), new PendingMessage(message, address));
    }

    public void sendPing(InetSocketAddress master, int playerId) {
        var message = MessageFactory.createPingMessage(nextSeq(), playerId);
        sendUnicast(message, master);
        add(message, master);
    }

    public void broadcastState(SnakesProto.GameState state, int senderId) {
        broadcastState(state, senderId, playerAddresses);
    }

    public void broadcastState(SnakesProto.GameState state, int senderId,
                               Map<Integer, InetSocketAddress> addresses) {
        SnakesProto.GameMessage message = MessageFactory.createStateMessage(
                nextSeq(), senderId, state);
        for (var entry : addresses.entrySet()) {
            if (entry.getKey() != senderId) {
                sendUnicast(message, entry.getValue());
                add(message, entry.getValue());
            }
        }
    }

    public void sendGameAnnouncement(SnakesProto.GameAnnouncement announcement) {
        SnakesProto.GameMessage message = MessageFactory.createAnnouncementMessage(
                nextSeq(), announcement);
        sendMulticast(message);
    }

    public void sendGameAnnouncement(SnakesProto.GameAnnouncement announcement, InetSocketAddress address) {
        SnakesProto.GameMessage message = MessageFactory.createAnnouncementMessage(
                nextSeq(), announcement);
        sendUnicast(message, address);
    }

    /**
     * Отправляет ErrorMsg как ответ на исходный запрос (использует его msg_seq)
     * и ставит сообщение в очередь повторной отправки до ACK.
     */
    public void sendError(String errorMessage, long replyToSeq, InetSocketAddress address) {
        SnakesProto.GameMessage message = MessageFactory.createErrorMessage(
                replyToSeq, 0, errorMessage);
        sendUnicast(message, address);
        add(message, address);
    }

    @Deprecated
    public void sendError(String errorMessage, InetSocketAddress address) {
        sendError(errorMessage, nextSeq(), address);
    }

    public void sendDiscoverMessage() {
        SnakesProto.GameMessage message = MessageFactory.createDiscoverMessage(nextSeq());
        sendMulticast(message);
    }

    public void sendRoleChangeMessage(int receiverId, InetSocketAddress address,
                                      SnakesProto.NodeRole senderRole, SnakesProto.NodeRole receiverRole) {
        SnakesProto.GameMessage message = MessageFactory.createRoleChangeMessage(
                nextSeq(), 0, receiverId, senderRole, receiverRole);
        sendUnicast(message, address);
        add(message, address);
    }

    // ---------- Multicast ----------

    private void sendMulticast(SnakesProto.GameMessage message) {
        try {
            byte[] data = message.toByteArray();
            DatagramPacket packet = new DatagramPacket(data, data.length, multicastGroup, MULTICAST_PORT);
            unicastSocket.send(packet);
        } catch (IOException e) {
            System.err.println("Failed to send multicast: " + e.getMessage());
        }
    }

    // ---------- Приём ----------

    private void startReceivers() {
        receiverScheduler.execute(this::receiveUnicast);
        receiverScheduler.execute(this::receiveMulticast);
    }

    private void startPendingCleanup() {
        receiverScheduler.scheduleAtFixedRate(() -> {
            long now = System.currentTimeMillis();
            pendingMessages.entrySet().removeIf(e ->
                    now - e.getValue().getSendTime() > PENDING_TIMEOUT_MS);
        }, PENDING_TIMEOUT_MS, PENDING_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    }

    private void receiveUnicast() {
        byte[] buffer = new byte[4096];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                unicastSocket.receive(packet);
                SnakesProto.GameMessage message = parseMessage(packet);
                if (message != null) {
                    InetSocketAddress sender = new InetSocketAddress(packet.getAddress(), packet.getPort());
                    System.out.println("Received " + message.getTypeCase() + " from " + sender);
                    if (gameManager != null) {
                        gameManager.handleIncomingMessage(message, sender);
                    }
                }
            } catch (SocketTimeoutException ignored) {
            } catch (IOException e) {
                if (running) System.err.println("Unicast receive error: " + e.getMessage());
            }
        }
    }

    private void receiveMulticast() {
        byte[] buffer = new byte[4096];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                multicastSocket.receive(packet);
                SnakesProto.GameMessage message = parseMessage(packet);
                if (message != null) {
                    InetSocketAddress sender = new InetSocketAddress(packet.getAddress(), packet.getPort());
                    if (isMyAddress(sender)) continue;
                    if (gameManager != null) {
                        gameManager.handleIncomingMessage(message, sender);
                    }
                }
            } catch (SocketTimeoutException ignored) {
            } catch (IOException e) {
                if (running) System.err.println("Multicast receive error: " + e.getMessage());
            }
        }
    }

    private boolean isMyAddress(InetSocketAddress address) {
        InetSocketAddress mine = getMyAddress();
        return mine != null
                && address.getAddress() != null
                && address.getAddress().equals(mine.getAddress())
                && address.getPort() == mine.getPort();
    }

    private SnakesProto.GameMessage parseMessage(DatagramPacket packet) {
        try {
            return SnakesProto.GameMessage.parseFrom(
                    Arrays.copyOf(packet.getData(), packet.getLength()));
        } catch (Exception e) {
            System.err.println("Failed to parse message from " + packet.getAddress() + ": " + e.getMessage());
            return null;
        }
    }

    // ---------- Повторная отправка / pending ----------

    public void resendMessage(long msgSeq) {
        PendingMessage pending = pendingMessages.get(msgSeq);
        if (pending != null) {
            resendMessage(msgSeq, pending.getAddress());
        }
    }

    public void resendMessage(long msgSeq, InetSocketAddress address) {
        PendingMessage pending = pendingMessages.get(msgSeq);
        if (pending != null) {
            System.out.println("Resending " + pending.getMessage().getTypeCase() + " to " + address);
            sendUnicast(pending.getMessage(), address);
            pending.update();
        }
    }

    public void removeMessage(Long msgSeq) {
        PendingMessage removed = pendingMessages.remove(msgSeq);
        if (removed != null) {
            System.out.println("Removed pending message: " + removed.getMessage().getTypeCase());
        }
    }

    // ---------- Адреса / геттеры ----------

    public InetSocketAddress getMyAddress() {
        if (localAddress != null) {
            return new InetSocketAddress(localAddress, unicastSocket.getLocalPort());
        }
        try {
            return new InetSocketAddress(InetAddress.getLocalHost(), unicastSocket.getLocalPort());
        } catch (UnknownHostException e) {
            return new InetSocketAddress("127.0.0.1", unicastSocket.getLocalPort());
        }
    }

    public void addPlayerAddress(int playerId, InetSocketAddress address) {
        playerAddresses.put(playerId, address);
        System.out.println("Added player " + playerId + " address: " + address);
    }

    public void removePlayerAddress(int playerId) {
        InetSocketAddress removed = playerAddresses.remove(playerId);
        System.out.println("Removed player " + playerId + " (address was: " + removed + ")");
    }

    public InetSocketAddress getPlayerAddress(int playerId) {
        return playerAddresses.get(playerId);
    }

    public ConcurrentHashMap<Long, PendingMessage> getPendingMessages() {
        return pendingMessages;
    }
}