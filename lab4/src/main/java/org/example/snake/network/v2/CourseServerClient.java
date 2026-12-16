package org.example.snake.network.v2;

import org.example.snake.DiscoveredGame;
import org.example.snake.config.GameConfig;
import me.ippolitov.fit.snakes.v2.SnakesProto;

import java.io.IOException;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public class CourseServerClient implements AutoCloseable {
    public interface Listener {
        void onGames(List<DiscoveredGame> games);
        void onJoinAccepted(int playerId, SnakesProto.NodeRole role);
        void onGameConfig(GameConfig config);
        void onState(SnakesProto.GameState state);
        void onError(String message);
    }

    private static final int PORT = 9193;
    private static final String HOST = "snakes.ippolitov.me";
    private static final String MULTICAST_HOST = "239.192.0.4";
    private static final int MAX_DATAGRAM = 1200;
    private static final long RETRY_MS = 100;
    private static final long CONNECT_TIMEOUT_MS = 5000;

    private final DatagramSocket socket;
    private final MulticastSocket multicastSocket;
    private final List<NetworkInterface> multicastInterfaces = new CopyOnWriteArrayList<>();
    private volatile InetSocketAddress serverAddress;
    private final InetAddress multicastAddress;
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final AtomicLong sequence = new AtomicLong(1);
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, TimedGame> discovered = new ConcurrentHashMap<>();
    private final Listener listener;

    private volatile boolean running;
    private volatile boolean joined;
    private volatile boolean joinAcknowledged;
    private volatile boolean configReceived;
    private volatile long joinStartedAt;
    private volatile long joinSequence = -1;
    private volatile int playerId = -1;
    private volatile int masterId = -1;
    private volatile int lastStateOrder = -1;
    private volatile String activeGameName;
    private volatile InetSocketAddress activeEndpoint;
    private volatile String playerName;
    private volatile SnakesProto.PlayerStatus requestedStatus;
    private volatile SnakesProto.GameState bufferedState;
    private volatile GameConfig activeConfig;
    private volatile long lastReceiveTime;
    private volatile long lastSendTime;
    private volatile long lastPingTime;

    private static final class Pending {
        final SnakesProto.GameMessage message;
        final InetSocketAddress target;
        volatile long sentAt;
        volatile int retries;

        Pending(SnakesProto.GameMessage message, InetSocketAddress target) {
            this.message = message;
            this.target = target;
            this.sentAt = System.nanoTime();
        }
    }

    private static final class TimedGame {
        final DiscoveredGame game;
        volatile long seenAt;
        TimedGame(DiscoveredGame game) {
            this.game = game;
            this.seenAt = System.nanoTime();
        }
    }

    public CourseServerClient(Listener listener) throws IOException {
        this.listener = Objects.requireNonNull(listener);
        InetSocketAddress resolvedServer;
        try {
            resolvedServer = new InetSocketAddress(Inet4Address.getByName(HOST), PORT);
        } catch (UnknownHostException e) {
            resolvedServer = InetSocketAddress.createUnresolved(HOST, PORT);
        }
        this.serverAddress = resolvedServer;
        this.multicastAddress = InetAddress.getByName(MULTICAST_HOST);
        this.socket = new DatagramSocket();
        this.socket.setSoTimeout(500);
        MulticastSocket groupSocket = null;
        try {
            groupSocket = new MulticastSocket(null);
            groupSocket.setReuseAddress(true);
            groupSocket.bind(new InetSocketAddress(PORT));
            groupSocket.setSoTimeout(500);
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface iface = interfaces.nextElement();
                try {
                    if (iface.isUp() && iface.supportsMulticast() && hasIPv4(iface)) {
                        groupSocket.joinGroup(new InetSocketAddress(multicastAddress, PORT), iface);
                        multicastInterfaces.add(iface);
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (IOException e) {
            if (groupSocket != null) groupSocket.close();
            groupSocket = null;
        }
        this.multicastSocket = groupSocket;
    }

    private static boolean hasIPv4(NetworkInterface iface) {
        Enumeration<InetAddress> addresses = iface.getInetAddresses();
        while (addresses.hasMoreElements()) {
            if (addresses.nextElement() instanceof Inet4Address) return true;
        }
        return false;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        Thread receiver = new Thread(this::receiveLoop, "snakes-v2-udp-receiver");
        receiver.setDaemon(true);
        receiver.start();
        if (multicastSocket != null) {
            Thread multicastReceiver = new Thread(this::receiveMulticastLoop, "snakes-v2-multicast-receiver");
            multicastReceiver.setDaemon(true);
            multicastReceiver.start();
        }
        scheduler.scheduleAtFixedRate(this::discover, 0, 1000, TimeUnit.MILLISECONDS);
        scheduler.scheduleAtFixedRate(this::discoverActiveGame, 500, 500, TimeUnit.MILLISECONDS);
        scheduler.scheduleAtFixedRate(this::retryPending, RETRY_MS, RETRY_MS, TimeUnit.MILLISECONDS);
        scheduler.scheduleAtFixedRate(this::checkConnection, 100, 100, TimeUnit.MILLISECONDS);
        scheduler.scheduleAtFixedRate(this::expireGames, 1000, 1000, TimeUnit.MILLISECONDS);
    }

    public InetSocketAddress getServerAddress() {
        return serverAddress;
    }

    public int getPlayerId() {
        return playerId;
    }

    public boolean isJoined() {
        return joined && bufferedState != null;
    }

    public GameConfig getActiveConfig() {
        return activeConfig;
    }

    public synchronized void createGame(String gameName, String playerName) {
        InetSocketAddress endpoint = resolveServer();
        if (endpoint == null) {
            listener.onError("Не удалось разрешить адрес snakes.ippolitov.me");
            return;
        }
        beginJoin(endpoint, gameName, playerName, SnakesProto.PlayerStatus.PLAYING);
    }

    private InetSocketAddress resolveServer() {
        if (!serverAddress.isUnresolved()) return serverAddress;
        try {
            serverAddress = new InetSocketAddress(Inet4Address.getByName(HOST), PORT);
            return serverAddress;
        } catch (UnknownHostException e) {
            return null;
        }
    }

    public synchronized void joinGame(DiscoveredGame game, String playerName, boolean viewing) {
        beginJoin(game.getMasterAddress(), game.getGameName(), playerName,
                viewing ? SnakesProto.PlayerStatus.VIEWING : SnakesProto.PlayerStatus.PLAYING);
    }

    private void beginJoin(InetSocketAddress endpoint, String gameName, String name,
                           SnakesProto.PlayerStatus status) {
        if (endpoint == null || endpoint.isUnresolved()) {
            listener.onError("Не удалось определить адрес выбранной игры");
            return;
        }
        if (utf8Length(gameName) == 0 || utf8Length(gameName) > 32) {
            listener.onError("Название игры должно занимать от 1 до 32 байт UTF-8");
            return;
        }
        if (utf8Length(name) == 0 || utf8Length(name) > 24) {
            listener.onError("Имя игрока должно занимать от 1 до 24 байт UTF-8");
            return;
        }

        pending.clear();
        activeEndpoint = endpoint;
        activeGameName = gameName;
        playerName = name;
        requestedStatus = status;
        joinAcknowledged = false;
        configReceived = false;
        joined = false;
        playerId = -1;
        masterId = -1;
        lastStateOrder = -1;
        bufferedState = null;
        activeConfig = null;
        joinStartedAt = System.nanoTime();

        long seq = nextSequence();
        joinSequence = seq;
        SnakesProto.GameMessage join = base(seq, gameName)
                .setJoin(SnakesProto.GameMessage.JoinMsg.newBuilder()
                        .setPlayerName(name)
                        .setGameName(gameName)
                        .setRequestedStatus(status)
                        .setPlayerType(SnakesProto.PlayerType.HUMAN)
                        .build())
                .build();
        sendTracked(join, endpoint);
    }

    public void sendDirection(SnakesProto.Direction direction) {
        if (!isJoined() || playerId < 0 || activeEndpoint == null || requestedStatus == SnakesProto.PlayerStatus.VIEWING) return;
        long seq = nextSequence();
        SnakesProto.GameMessage.Builder builder = base(seq, activeGameName)
                .setSenderId(playerId)
                .setSteer(SnakesProto.GameMessage.SteerMsg.newBuilder().setDirection(direction));
        if (masterId >= 0) builder.setReceiverId(masterId);
        sendTracked(builder.build(), activeEndpoint);
    }

    public void leaveGame() {
        if (playerId >= 0 && activeEndpoint != null) {
            long seq = nextSequence();
            SnakesProto.GameMessage.Builder builder = base(seq, activeGameName)
                    .setSenderId(playerId)
                    .setLeave(SnakesProto.GameMessage.LeaveMsg.newBuilder().build());
            if (masterId >= 0) builder.setReceiverId(masterId);
            sendTracked(builder.build(), activeEndpoint);
        }
        joined = false;
        activeGameName = null;
        activeEndpoint = null;
        playerId = -1;
        activeConfig = null;
        bufferedState = null;
    }

    private SnakesProto.GameMessage.Builder base(long seq, String gameName) {
        SnakesProto.GameMessage.Builder builder = SnakesProto.GameMessage.newBuilder()
                .setMsgSeq(seq)
                .setProtocolVersion(2);
        if (gameName != null && !gameName.isEmpty()) builder.setGameName(gameName);
        return builder;
    }

    private long nextSequence() {
        long value = sequence.getAndIncrement();
        if (value < 0 || value == Long.MAX_VALUE) {
            listener.onError("Исчерпан диапазон номеров UDP-сообщений; требуется перезапуск клиента");
            throw new IllegalStateException("Message sequence exhausted");
        }
        return value;
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }

    private void discover() {
        if (!running) return;
        SnakesProto.GameMessage message = base(nextSequence(), null)
                .setDiscover(SnakesProto.GameMessage.DiscoverMsg.newBuilder().build())
                .build();
        InetSocketAddress server = resolveServer();
        if (server != null) send(message, server);
        try {
            byte[] data = message.toByteArray();
            DatagramPacket packet = new DatagramPacket(data, data.length, multicastAddress, PORT);
            socket.send(packet);
        } catch (IOException ignored) {
        }
    }

    private void discoverActiveGame() {
        if (running && joinAcknowledged && !configReceived && activeEndpoint != null) {
            SnakesProto.GameMessage request = base(nextSequence(), null)
                    .setDiscover(SnakesProto.GameMessage.DiscoverMsg.newBuilder().build())
                    .build();
            send(request, activeEndpoint);
        }
    }

    private void retryPending() {
        long now = System.nanoTime();
        for (Pending item : pending.values()) {
            if (now - item.sentAt >= TimeUnit.MILLISECONDS.toNanos(RETRY_MS)) {
                if (item.retries >= 100) {
                    pending.remove(item.message.getMsgSeq());
                    continue;
                }
                send(item.message, item.target);
                item.sentAt = now;
                item.retries++;
            }
        }
    }

    private void checkConnection() {
        if (!running) return;
        if (joinSequence >= 0 && !joined && System.nanoTime() - joinStartedAt >= TimeUnit.MILLISECONDS.toNanos(CONNECT_TIMEOUT_MS)) {
            pending.remove(joinSequence);
            joinSequence = -1;
            listener.onError("Не удалось подключиться к игре за 5 секунд: сервер не подтвердил Join или не прислал конфигурацию");
            return;
        }
        if (joined && activeEndpoint != null && System.nanoTime() - lastSendTime >= TimeUnit.MILLISECONDS.toNanos(100)
                && System.nanoTime() - lastPingTime >= TimeUnit.MILLISECONDS.toNanos(100)) {
            boolean pingOutstanding = pending.values().stream().anyMatch(p -> p.message.hasPing());
            if (!pingOutstanding) sendPing();
        }
    }

    private void sendPing() {
        if (!joined || activeEndpoint == null || playerId < 0) return;
        long seq = nextSequence();
        SnakesProto.GameMessage.Builder builder = base(seq, activeGameName)
                .setSenderId(playerId)
                .setPing(SnakesProto.GameMessage.PingMsg.newBuilder().build());
        if (masterId >= 0) builder.setReceiverId(masterId);
        sendTracked(builder.build(), activeEndpoint);
        lastPingTime = System.nanoTime();
    }

    private void expireGames() {
        long now = System.nanoTime();
        discovered.entrySet().removeIf(entry -> now - entry.getValue().seenAt > TimeUnit.SECONDS.toNanos(3));
        listener.onGames(snapshotGames());
    }

    private List<DiscoveredGame> snapshotGames() {
        List<DiscoveredGame> result = new ArrayList<>();
        for (TimedGame item : discovered.values()) result.add(item.game);
        result.sort(Comparator.comparing(DiscoveredGame::getGameName));
        return result;
    }

    private void receiveLoop() {
        byte[] buffer = new byte[MAX_DATAGRAM + 1];
        while (running) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                socket.receive(packet);
                if (packet.getLength() > MAX_DATAGRAM) continue;
                SnakesProto.GameMessage message = SnakesProto.GameMessage.parseFrom(
                        Arrays.copyOf(packet.getData(), packet.getLength()));
                if (message.getProtocolVersion() != 2) continue;
                InetSocketAddress sender = new InetSocketAddress(packet.getAddress(), packet.getPort());
                lastReceiveTime = System.nanoTime();
                handle(message, sender);
            } catch (SocketTimeoutException ignored) {
            } catch (IOException | RuntimeException e) {
                if (running) System.err.println("Ошибка приёма v2 UDP: " + e.getMessage());
            }
        }
    }

    private void receiveMulticastLoop() {
        byte[] buffer = new byte[MAX_DATAGRAM + 1];
        while (running && multicastSocket != null) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                multicastSocket.receive(packet);
                if (packet.getLength() > MAX_DATAGRAM) continue;
                SnakesProto.GameMessage message = SnakesProto.GameMessage.parseFrom(
                        Arrays.copyOf(packet.getData(), packet.getLength()));
                if (message.getProtocolVersion() != 2) continue;
                InetSocketAddress sender = new InetSocketAddress(packet.getAddress(), packet.getPort());
                handle(message, sender);
            } catch (SocketTimeoutException ignored) {
            } catch (IOException | RuntimeException e) {
                if (running) System.err.println("Ошибка приёма multicast v2: " + e.getMessage());
            }
        }
    }

    private void handle(SnakesProto.GameMessage message, InetSocketAddress sender) {
        switch (message.getTypeCase()) {
            case ANNOUNCEMENT:
                handleAnnouncement(message, sender);
                break;
            case ACK:
                handleAck(message, sender);
                break;
            case STATE:
                if (isActiveMessage(message, sender)) handleState(message, sender);
                break;
            case ERROR:
                if (isActiveMessage(message, sender)) handleError(message, sender);
                break;
            case PING:
                if (isActiveMessage(message, sender)) acknowledge(message, sender);
                break;
            case NODE_ROLE_CHANGE:
                if (isActiveMessage(message, sender)) acknowledge(message, sender);
                break;
            default:
                break;
        }
    }

    private boolean isActiveMessage(SnakesProto.GameMessage message, InetSocketAddress sender) {
        return activeGameName != null && activeEndpoint != null && sender.equals(activeEndpoint)
                && message.hasGameName() && activeGameName.equals(message.getGameName());
    }

    private void handleAnnouncement(SnakesProto.GameMessage message, InetSocketAddress sender) {
        for (SnakesProto.GameAnnouncement announcement : message.getAnnouncement().getGamesList()) {
            GameConfig config = new GameConfig(
                    announcement.getConfig().getWidth(),
                    announcement.getConfig().getHeight(),
                    announcement.getConfig().getFoodStatic(),
                    announcement.getConfig().getStateDelayMs());
            DiscoveredGame game = new DiscoveredGame(
                    announcement.getGameName(), "Сервер/игра v2", sender,
                    config, announcement.getPlayers().getPlayersCount(), true);
            String key = announcement.getGameName() + "@" + sender.getAddress().getHostAddress() + ":" + sender.getPort();
            discovered.compute(key, (k, old) -> {
                if (old == null) return new TimedGame(game);
                old.seenAt = System.nanoTime();
                return new TimedGame(game);
            });

            if (activeGameName != null && activeGameName.equals(announcement.getGameName()) && sender.equals(activeEndpoint)) {
                activeConfig = config;
                for (SnakesProto.GamePlayer player : announcement.getPlayers().getPlayersList()) {
                    if (player.getRole() == SnakesProto.NodeRole.MASTER) masterId = player.getId();
                }
                configReceived = true;
                listener.onGameConfig(config);
                tryApplyBufferedState();
            }
        }
        listener.onGames(snapshotGames());
    }

    private void handleAck(SnakesProto.GameMessage message, InetSocketAddress sender) {
        Pending expected = pending.get(message.getMsgSeq());
        if (expected != null && !expected.target.equals(sender)) return;
        Pending removed = pending.remove(message.getMsgSeq());
        if (joinSequence == message.getMsgSeq() && sender.equals(activeEndpoint)) {
            joinAcknowledged = true;
            if (message.hasReceiverId()) playerId = message.getReceiverId();
            if (message.hasSenderId()) masterId = message.getSenderId();
            if (playerId > 0) {
                listener.onJoinAccepted(playerId, SnakesProto.NodeRole.NORMAL);
            }
            tryApplyBufferedState();
        }
    }

    private void handleState(SnakesProto.GameMessage message, InetSocketAddress sender) {
        acknowledge(message, sender);
        SnakesProto.GameState state = message.getState().getState();
        if (message.hasReceiverId() && playerId < 0) playerId = message.getReceiverId();
        if (message.hasSenderId()) masterId = message.getSenderId();
        if (state.getStateOrder() <= lastStateOrder) return;
        bufferedState = state;
        lastStateOrder = state.getStateOrder();
        tryApplyBufferedState();
    }

    private void tryApplyBufferedState() {
        if (!joinAcknowledged || !configReceived || bufferedState == null || playerId < 0) return;
        joined = true;
        listener.onState(bufferedState);
        joinSequence = -1;
    }

    private void handleError(SnakesProto.GameMessage message, InetSocketAddress sender) {
        acknowledge(message, sender);
        long failedRequest = message.getError().getRequestSeq();
        if (failedRequest == joinSequence) {
            pending.remove(joinSequence);
            joinSequence = -1;
            listener.onError(message.getError().getErrorMessage());
        } else {
            listener.onError(message.getError().getErrorMessage());
        }
    }

    private void acknowledge(SnakesProto.GameMessage incoming, InetSocketAddress target) {
        SnakesProto.GameMessage.Builder ack = SnakesProto.GameMessage.newBuilder()
                .setMsgSeq(incoming.getMsgSeq())
                .setProtocolVersion(2)
                .setAck(SnakesProto.GameMessage.AckMsg.newBuilder().build());
        if (playerId >= 0) ack.setSenderId(playerId);
        if (incoming.hasSenderId()) ack.setReceiverId(incoming.getSenderId());
        if (activeGameName != null) ack.setGameName(activeGameName);
        send(ack.build(), target);
    }

    private void sendTracked(SnakesProto.GameMessage message, InetSocketAddress target) {
        if (pending.size() >= 64) {
            listener.onError("Слишком много неподтверждённых сообщений; дождитесь ACK");
            return;
        }
        if (message.getSerializedSize() > MAX_DATAGRAM) {
            listener.onError("UDP-сообщение превышает ограничение 1200 байт");
            return;
        }
        pending.put(message.getMsgSeq(), new Pending(message, target));
        send(message, target);
    }

    private void send(SnakesProto.GameMessage message, InetSocketAddress target) {
        if (target == null || target.isUnresolved()) return;
        try {
            byte[] data = message.toByteArray();
            if (data.length > MAX_DATAGRAM) {
                listener.onError("UDP-сообщение превышает ограничение 1200 байт");
                return;
            }
            socket.send(new DatagramPacket(data, data.length, target));
            lastSendTime = System.nanoTime();
        } catch (IOException e) {
            if (running) System.err.println("Не удалось отправить UDP: " + e.getMessage());
        }
    }

    @Override
    public synchronized void close() {
        running = false;
        scheduler.shutdownNow();
        socket.close();
        if (multicastSocket != null) multicastSocket.close();
        pending.clear();
        discovered.clear();
    }
}
