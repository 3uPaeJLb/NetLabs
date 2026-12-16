package org.example.snake.game;

import org.example.snake.DiscoveredGame;
import org.example.snake.config.GameConfig;
import org.example.snake.messages.NetworkManager;
import org.example.snake.network.v2.CourseServerClient;
import org.example.snake.network.v2.V2StateAdapter;
import org.example.snake.protocol.SnakesProto;
import org.example.snake.roles.NodeRole;
import org.example.snake.roles.OnRoleChangeListener;
import org.example.snake.roles.Role;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

public class GameManager implements OnRoleChangeListener, CourseServerClient.Listener {

    private static final boolean LOCAL_ONLY = Boolean.getBoolean("snake.localOnly");

    private Role player;
    private IGameListener listener;
    private final CourseServerClient courseClient; // null в LOCAL_ONLY
    private volatile boolean courseMode;
    private volatile GameState courseState;
    private volatile GameConfig courseConfig;
    private volatile String coursePlayerName;
    private volatile int coursePlayerId = -1;
    private volatile SnakesProto.NodeRole courseNodeRole = SnakesProto.NodeRole.NORMAL;

    private static class GameKey {
        final String gameName;
        final String hostAddress;
        final int port;

        GameKey(String gameName, String hostAddress, int port) {
            this.gameName = gameName;
            this.hostAddress = hostAddress;
            this.port = port;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof GameKey)) return false;
            GameKey key = (GameKey) o;
            return port == key.port && Objects.equals(gameName, key.gameName)
                    && Objects.equals(hostAddress, key.hostAddress);
        }
        @Override public int hashCode() { return Objects.hash(gameName, hostAddress, port); }
    }

    private static class TimestampedGame {
        final DiscoveredGame game;
        final long timestamp;
        TimestampedGame(DiscoveredGame game, long timestamp) {
            this.game = game;
            this.timestamp = timestamp;
        }
    }

    private final Map<GameKey, TimestampedGame> discoveredGames = new ConcurrentHashMap<>();
    private final Map<GameKey, DiscoveredGame> courseGames = new ConcurrentHashMap<>();

    public GameManager(String playerName) throws IOException {
        var networkManager = new NetworkManager();
        networkManager.setGameManager(this);
        player = Role.createBeginingRole(networkManager, playerName, this);
        networkManager.start();
        player.start();

        if (LOCAL_ONLY) {
            courseClient = null;
            System.out.println("GameManager: local-only mode (online disabled)");
        } else {
            courseClient = new CourseServerClient(this);
            courseClient.start();
        }
    }

    public boolean isLocalOnly() { return LOCAL_ONLY; }

    public void leaveGame() {
        if (courseMode) {
            if (courseClient != null) courseClient.leaveGame();
            courseMode = false;
            courseState = null;
            courseConfig = null;
            coursePlayerId = -1;
            courseNodeRole = SnakesProto.NodeRole.NORMAL;
            if (listener != null) listener.leaveGame();
            return;
        }
        player.leaveGame();
        player = player.changeRole(NodeRole.MENU);
        discoveredGames.clear();
        if (listener != null) listener.leaveGame();
    }

    public void stop() {
        if (courseClient != null) {
            if (courseMode) courseClient.leaveGame();
            courseClient.close();
        }
        player.leaveGame();
        player.stop();
        player.stopNetworkManager();
    }

    /** Локальная игра: создаём MASTER через NetworkManager (multicast/unicast). */
    public void createNewGame(GameConfig config) {
        courseMode = false;
        courseState = null;
        courseConfig = null;
        coursePlayerId = -1;
        courseNodeRole = SnakesProto.NodeRole.NORMAL;
        player.setConfig(config);
        player = player.changeRole(NodeRole.MASTER);
    }

    /** Онлайн-игра: создаём игру на snakes.ippolitov.me. Блокируется в LOCAL_ONLY. */
    public void createCourseGame(String gameName, String playerName) {
        if (LOCAL_ONLY) {
            if (listener != null) listener.showError("Онлайн-режим отключён (snake.localOnly=true)");
            return;
        }
        if (courseClient == null) {
            if (listener != null) listener.showError("CourseServerClient не инициализирован");
            return;
        }
        courseMode = true;
        courseState = null;
        courseConfig = null;
        coursePlayerName = playerName;
        coursePlayerId = -1;
        courseNodeRole = SnakesProto.NodeRole.NORMAL;
        courseClient.createGame(gameName, playerName);
    }

    /** Присоединение: для course-игры — онлайн (блокируется в LOCAL_ONLY), иначе локально. */
    public void joinGame(DiscoveredGame game, SnakesProto.NodeRole role) {
        if (game.isCourseServer()) {
            if (LOCAL_ONLY) {
                if (listener != null) listener.showError("Онлайн-режим отключён (snake.localOnly=true)");
                return;
            }
            if (courseClient == null) {
                if (listener != null) listener.showError("CourseServerClient не инициализирован");
                return;
            }
            courseMode = true;
            courseState = null;
            courseConfig = null;
            coursePlayerName = player.getPlayerName();
            coursePlayerId = -1;
            courseNodeRole = SnakesProto.NodeRole.NORMAL;
            courseClient.joinGame(game, coursePlayerName,
                    role == SnakesProto.NodeRole.VIEWER);
            return;
        }
        courseMode = false;
        player.joinGame(game, role);
    }

    public void handleIncomingMessage(SnakesProto.GameMessage message, InetSocketAddress sender) {
        if (!message.hasDiscover() && !message.hasJoin() && !message.hasAnnouncement()) {
            player.updateNodeActivity(sender);
        }
        switch (message.getTypeCase()) {
            case STATE: player.handleStateMessage(message, sender); break;
            case STEER: player.handleSteerMessage(message, sender); break;
            case JOIN: player.handleJoinRequest(message.getJoin(), sender, message.getMsgSeq()); break;
            case ANNOUNCEMENT: updateDiscoveredGames(message.getAnnouncement(), sender); break;
            case ACK: player.handleAckMessage(message); break;
            case ROLE_CHANGE: player.handleRoleChange(message, sender); break;
            case ERROR: player.handleErrorMessage(message); break;
            case DISCOVER: player.handleDiscover(sender); break;
            case PING: player.handlePing(message, sender); break;
            case MAGNET: player.handleMagnet(message, sender); break;
        }
    }

    public void sendSteerCommand(SnakesProto.Direction direction) {
        if (courseMode) {
            if (courseClient != null) {
                courseClient.sendDirection(V2StateAdapter.toV2Direction(direction));
            }
        } else {
            player.sendSteerMessage(direction);
        }
    }

    private void updateDiscoveredGames(SnakesProto.GameMessage.AnnouncementMsg announcement, InetSocketAddress sender) {
        if (sender.equals(player.getMyAddress())) return;
        for (SnakesProto.GameAnnouncement game : announcement.getGamesList()) {
            GameKey key = new GameKey(game.getGameName(), sender.getAddress().getHostAddress(), sender.getPort());
            DiscoveredGame discoveredGame = new DiscoveredGame(game.getGameName(), sender,
                    game.getPlayers().getPlayersCount(), GameConfig.fromProtobuf(game.getConfig()));
            discoveredGames.put(key, new TimestampedGame(discoveredGame, System.currentTimeMillis()));
        }
    }

    public boolean isGameRunning() {
        if (courseMode) return courseClient != null && courseClient.isJoined();
        return player.getRole() != NodeRole.MENU;
    }

    public SnakesProto.GameState getGameState() {
        if (courseMode) return courseState == null ? null : courseState.toProtobuf();
        return player.getState() != null ? player.getState().toProtobuf() : null;
    }

    /** Все игры: LAN + онлайн (последние только если не LOCAL_ONLY). */
    public List<DiscoveredGame> getDiscoveredGames() {
        long now = System.currentTimeMillis();
        discoveredGames.entrySet().removeIf(entry -> now - entry.getValue().timestamp > 3000);
        Map<GameKey, DiscoveredGame> all = new HashMap<>();
        discoveredGames.forEach((key, value) -> all.put(key, value.game));
        if (!LOCAL_ONLY) all.putAll(courseGames);
        return all.values().stream().collect(Collectors.toList());
    }

    /** Только локальные (LAN) игры — для списка в локальном режиме. */
    public List<DiscoveredGame> getLocalGames() {
        return getDiscoveredGames().stream()
                .filter(g -> !g.isCourseServer())
                .collect(Collectors.toList());
    }

    /** Только онлайн-игры — для списка в онлайн-режиме. */
    public List<DiscoveredGame> getOnlineGames() {
        if (LOCAL_ONLY) return List.of();
        return getDiscoveredGames().stream()
                .filter(DiscoveredGame::isCourseServer)
                .collect(Collectors.toList());
    }

    public int getPlayerId() { return courseMode ? coursePlayerId : player.getPlayerId(); }
    public String getPlayerName() { return courseMode ? coursePlayerName : player.getPlayerName(); }
    public GameConfig getConfig() { return courseMode ? courseConfig : player.getConfig(); }
    public SnakesProto.NodeRole getCurrentRole() { return courseMode ? courseNodeRole : player.getRole().toProtobuf(); }
    public void setListener(IGameListener listener) { this.listener = listener; }

    @Override
    public void onRoleChangeRequest(NodeRole newRole) {
        if (newRole == player.getRole()) return;
        player = player.changeRole(newRole);
        player.start();
    }

    @Override
    public void onGames(List<DiscoveredGame> games) {
        if (LOCAL_ONLY) return;
        courseGames.clear();
        for (DiscoveredGame game : games) {
            GameKey key = new GameKey(game.getGameName(), game.getMasterAddress().getAddress().getHostAddress(),
                    game.getMasterAddress().getPort());
            courseGames.put(key, game);
        }
    }

    @Override
    public void onJoinAccepted(int playerId, me.ippolitov.fit.snakes.v2.SnakesProto.NodeRole role) {
        coursePlayerId = playerId;
        courseNodeRole = switch (role) {
            case MASTER -> SnakesProto.NodeRole.MASTER;
            case DEPUTY -> SnakesProto.NodeRole.DEPUTY;
            case NORMAL -> SnakesProto.NodeRole.NORMAL;
        };
    }

    @Override
    public void onGameConfig(GameConfig config) { courseConfig = config; }

    @Override
    public void onState(me.ippolitov.fit.snakes.v2.SnakesProto.GameState state) {
        courseState = V2StateAdapter.toLegacyState(state);
        for (me.ippolitov.fit.snakes.v2.SnakesProto.GamePlayer participant : state.getPlayers().getPlayersList()) {
            if (participant.getId() == coursePlayerId) {
                courseNodeRole = switch (participant.getRole()) {
                    case MASTER -> SnakesProto.NodeRole.MASTER;
                    case DEPUTY -> SnakesProto.NodeRole.DEPUTY;
                    case NORMAL -> SnakesProto.NodeRole.NORMAL;
                };
                break;
            }
        }
    }

    @Override
    public void onError(String message) {
        System.err.println("Course server: " + message);
        IGameListener current = listener;
        if (current != null) SwingUtilities.invokeLater(() -> current.showError(message));
    }

    public void setMagnetCheat(boolean enabled) {
        if (courseMode) {
            if (listener != null) listener.showError("Чит недоступен в онлайн-режиме");
            return;
        }
        player.requestMagnet(enabled);
    }

    public boolean isOnlineMode() {
        return courseMode;
    }
}