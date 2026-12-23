package org.example.snake.roles;

import org.example.snake.DiscoveredGame;
import org.example.snake.config.GameConfig;
import org.example.snake.entities.Player;
import org.example.snake.entities.PlayerStatus;
import org.example.snake.game.GameEngine;
import org.example.snake.game.GameState;
import org.example.snake.messages.NetworkManager;
import org.example.snake.protocol.SnakesProto;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

public class Master extends Role {
    // Фиксированные интервалы сетевых таймеров
    private static final long NODE_ACTIVITY_CHECK_INTERVAL_MS = 1000L;
    private static final long RESEND_INTERVAL_MS = 100L;
    private static final long ANNOUNCEMENT_INTERVAL_MS = 1000L;

    private final GameEngine gameEngine;

    private final Map<InetSocketAddress, Integer> playersAddress =
            new ConcurrentHashMap<>();

    private final Map<Integer, SnakesProto.Direction> pendingDirections =
            new ConcurrentHashMap<>();

    // Последний принятый msg_seq для SteerMsg по каждому игроку
    private final Map<Integer, Long> lastSteerSeq =
            new ConcurrentHashMap<>();

    private int maxId = -1;

    public Master(GameConfig config, NetworkManager networkManager,
                  int playerId, String playerName,
                  OnRoleChangeListener listener,
                  InetSocketAddress masterAddress, GameState state) {

        super(config, networkManager, playerId, playerName,
                listener, masterAddress);

        role = NodeRole.MASTER;
        gameEngine = new GameEngine(config);
        gameEngine.setState(state);

        // Восстанавливаем maxId из состояния
        this.maxId = Math.max(state.getMaxPlayerId(), playerId);
    }

    public Master(GameConfig config, NetworkManager networkManager,
                  String playerName, OnRoleChangeListener listener) {

        super(config, networkManager, 0, playerName, listener, null);

        role = NodeRole.MASTER;
        gameEngine = new GameEngine(config);

        playerId = generateNewPlayerId();

        Player player = new Player(
                playerId,
                playerName,
                new InetSocketAddress("", 0),
                role.toProtobuf(),
                SnakesProto.PlayerType.HUMAN
        );

        boolean success = gameEngine.addPlayer(player);
        masterAddress = networkManager.getMyAddress();

        if (success) {
            gameEngine.getState().updateMaxPlayerId(playerId);
            networkManager.addPlayerAddress(playerId, masterAddress);
            startScheduledTasks();

            System.out.println("Новая игра создана. Вы мастер.");
        } else {
            scheduler.shutdown();
            System.err.println(
                    "Не удалось создать игру: нет места для спавна"
            );
        }
    }

    private void updatePlayers() {
        int masterId = -1;

        for (var player : gameEngine.getState().getPlayers()) {
            var address = player.getAddress();

            if (player.getId() == playerId) {
                player.setRole(SnakesProto.NodeRole.MASTER);
                continue;
            }

            if (address.equals(myAddress)) {
                player.setRole(SnakesProto.NodeRole.MASTER);
                continue;
            }

            if (address.equals(masterAddress)) {
                masterId = player.getId();
                continue;
            }

            if (address.equals(new InetSocketAddress("", 0))) {
                if (player.getId() != playerId) {
                    masterId = player.getId();
                }
                continue;
            }

            networkManager.addPlayerAddress(player.getId(), address);
            playersAddress.put(address, player.getId());

            networkManager.sendRoleChangeMessage(
                    player.getId(),
                    address,
                    SnakesProto.NodeRole.MASTER,
                    player.getRole()
            );
        }

        if (masterId != -1) {
            gameEngine.removePlayer(masterId);
        }
    }

    @Override
    public void requestMagnet(boolean enabled) {
        gameEngine.getMagnetCheat().setEnabled(enabled);
        gameEngine.getMagnetCheat().setTargetPlayerId(playerId);
    }

    @Override
    public void handleMagnet(
            SnakesProto.GameMessage message,
            InetSocketAddress sender) {

        boolean enabled = message.getMagnet().getEnabled();
        int initiator = message.getMagnet().getInitiatorId();

        Integer pid = playersAddress.get(sender);
        if (pid != null) {
            initiator = pid;
        }

        gameEngine.getMagnetCheat().setEnabled(enabled);
        gameEngine.getMagnetCheat().setTargetPlayerId(initiator);

        networkManager.sendAck(
                message.getMsgSeq(),
                playerId,
                message.getSenderId(),
                sender
        );

        System.out.println(
                "MagnetCheat " + (enabled ? "ON" : "OFF")
                        + " by player " + initiator + " (" + sender + ")"
        );
    }

    private void startScheduledTasks() {
        scheduler.scheduleAtFixedRate(
                this::checkNodeActivity,
                NODE_ACTIVITY_CHECK_INTERVAL_MS,
                NODE_ACTIVITY_CHECK_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );

        scheduler.scheduleAtFixedRate(
                this::updateGame,
                0,
                config.getStateDelayMs(),
                TimeUnit.MILLISECONDS
        );

        scheduler.scheduleAtFixedRate(
                this::resendMessages,
                RESEND_INTERVAL_MS,
                RESEND_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );

        scheduler.scheduleAtFixedRate(
                () -> networkManager.sendGameAnnouncement(
                        createGameAnnouncement()
                ),
                0,
                ANNOUNCEMENT_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );
    }

    private void updateGame() {
        try {
            var deads = gameEngine.update(
                    new HashMap<>(pendingDirections)
            );

            pendingDirections.clear();

            var deputyIsDead = false;

            for (var player : deads) {
                if (player.getId() != playerId
                        && player.getAddress().equals(deputyAddress)) {
                    deputyIsDead = true;
                }
            }

            if (deputyIsDead) {
                selectNewDeputy();
            }

            updateDeputyFromState(
                    gameEngine.getState().toProtobuf()
            );

            if (deputyAddress == null) {
                selectNewDeputy();
            }

            SnakesProto.GameState state =
                    gameEngine.getState().toProtobuf();

            if (state.getStateOrder() != lastStateOrder) {
                lastStateOrder = state.getStateOrder();

                var map =
                        new HashMap<Integer, InetSocketAddress>();

                for (var player : gameEngine.getState().getPlayers()) {
                    if (player.getRole()
                            != SnakesProto.NodeRole.MASTER) {
                        map.put(
                                player.getId(),
                                player.getAddress()
                        );
                    }
                }

                networkManager.broadcastState(state, playerId, map);
            }

        } catch (Exception e) {
            System.err.println(
                    "Ошибка при обновлении игры: " + e.getMessage()
            );
            e.printStackTrace();
        }
    }

    public void handleJoinRequest(
            SnakesProto.GameMessage.JoinMsg joinMsg,
            InetSocketAddress sender,
            long msgSeq) {

        System.out.println(
                "!!! MASTER: Получен JOIN запрос от "
                        + sender + ", имя: " + joinMsg.getPlayerName()
        );

        Player existingPlayer = findPlayerByAddress(sender);

        // Повторное подключение существующего игрока
        if (existingPlayer != null) {

            System.out.println(
                    "Повторный JOIN от существующего игрока ID="
                            + existingPlayer.getId()
                            + " (" + existingPlayer.getName()
                            + "), адрес " + sender
            );

            if (joinMsg.getPlayerName() != null
                    && !joinMsg.getPlayerName().isEmpty()) {
                existingPlayer.setName(joinMsg.getPlayerName());
            }

            if (joinMsg.hasPlayerType()) {
                existingPlayer.setType(joinMsg.getPlayerType());
            }

            SnakesProto.NodeRole requestedRole =
                    joinMsg.getRequestedRole();

            // Изменяем только сетевую роль
            if (requestedRole != null
                    && (existingPlayer.getRole()
                    == SnakesProto.NodeRole.NORMAL
                    || existingPlayer.getRole()
                    == SnakesProto.NodeRole.VIEWER)) {

                existingPlayer.setRole(requestedRole);
            }

            // Отдельно изменяем игровой статус
            if (requestedRole == SnakesProto.NodeRole.VIEWER) {
                existingPlayer.setStatus(PlayerStatus.VIEWING);

            } else if (requestedRole != null) {
                existingPlayer.setStatus(PlayerStatus.PLAYING);
            }

            // Создаём змейку только для участника со статусом PLAYING
            if (existingPlayer.getStatus() == PlayerStatus.PLAYING
                    && gameEngine.getState().getSnakeByPlayerId(
                    existingPlayer.getId()) == null) {

                gameEngine.trySpawnSnakeFor(existingPlayer);
            }

            playersAddress.put(sender, existingPlayer.getId());

            networkManager.addPlayerAddress(
                    existingPlayer.getId(),
                    sender
            );

            updateNodeActivity(sender);

            networkManager.sendAck(
                    msgSeq,
                    playerId,
                    existingPlayer.getId(),
                    sender
            );

            return;
        }

        // Проверяем, запрашивает ли новый участник статус наблюдателя
        boolean isViewer =
                joinMsg.getRequestedRole()
                        == SnakesProto.NodeRole.VIEWER;

        if (!isViewer && !gameEngine.canAcceptNewPlayers()) {
            System.err.println("Нет места для новых игроков");

            networkManager.sendError(
                    "Нет места для новых игроков",
                    msgSeq,
                    sender
            );

            return;
        }

        int newPlayerId = generateNewPlayerId();

        Player newPlayer = new Player(
                newPlayerId,
                joinMsg.getPlayerName(),
                sender,
                joinMsg.getRequestedRole(),
                SnakesProto.PlayerType.HUMAN
        );

        // Статус задаётся отдельно от сетевой роли
        if (isViewer) {
            newPlayer.setStatus(PlayerStatus.VIEWING);
        }

        boolean success = gameEngine.addPlayer(newPlayer);

        if (success) {
            System.out.println(
                    "Отправляем ACK с receiverId="
                            + newPlayerId + " на адрес " + sender
            );

            networkManager.sendAck(
                    msgSeq,
                    playerId,
                    newPlayerId,
                    sender
            );

            networkManager.addPlayerAddress(newPlayerId, sender);

            playersAddress.put(sender, newPlayerId);

            updateNodeActivity(sender);

            System.out.println(
                    "!!! Игрок " + joinMsg.getPlayerName()
                            + " успешно присоединился с ID: "
                            + newPlayerId
            );

            if (deputyAddress == null
                    && newPlayer.getRole()
                    == SnakesProto.NodeRole.NORMAL) {

                appointDeputy(newPlayerId, sender);
            }

        } else {
            networkManager.sendError(
                    "Не удалось добавить игрока",
                    msgSeq,
                    sender
            );

            System.err.println(
                    "Не удалось добавить игрока "
                            + joinMsg.getPlayerName()
            );
        }
    }

    private Player findPlayerByAddress(InetSocketAddress address) {
        if (address == null) return null;

        for (Player player : gameEngine.getState().getPlayers()) {
            if (address.equals(player.getAddress())) {
                return player;
            }
        }

        return null;
    }

    private Player findPlayerByName(String playerName) {
        for (Player player : gameEngine.getState().getPlayers()) {
            if (player.getName().equals(playerName)) {
                return player;
            }
        }

        return null;
    }

    @Override
    public void handlePing(
            SnakesProto.GameMessage message,
            InetSocketAddress sender) {

        updateNodeActivity(sender);

        networkManager.sendAck(
                message.getMsgSeq(),
                playerId,
                message.getSenderId(),
                sender
        );
    }

    @Override
    public void handleDiscover(InetSocketAddress sender) {
        networkManager.sendGameAnnouncement(
                createGameAnnouncement(),
                sender
        );
    }

    @Override
    public void sendSteerMessage(SnakesProto.Direction direction) {
        pendingDirections.put(playerId, direction);
    }

    @Override
    public void handleSteerMessage(
            SnakesProto.GameMessage message,
            InetSocketAddress sender) {

        Integer playerIdFromAddress = playersAddress.get(sender);

        if (playerIdFromAddress == null) {
            System.err.println(
                    "Получено STEER сообщение от неизвестного адреса: "
                            + sender
            );
            return;
        }

        long seq = message.getMsgSeq();
        Long lastSeq = lastSteerSeq.get(playerIdFromAddress);

        if (lastSeq != null && seq <= lastSeq) {
            System.out.println(
                    "Ignored outdated STEER from player "
                            + playerIdFromAddress
                            + ": seq=" + seq + " <= last=" + lastSeq
            );

            networkManager.sendAck(
                    message.getMsgSeq(),
                    playerId,
                    message.getSenderId(),
                    sender
            );

            return;
        }

        lastSteerSeq.put(playerIdFromAddress, seq);

        pendingDirections.put(
                playerIdFromAddress,
                message.getSteer().getDirection()
        );

        networkManager.sendAck(
                message.getMsgSeq(),
                playerId,
                message.getSenderId(),
                sender
        );
    }

    @Override
    public void handleRoleChange(
            InetSocketAddress sender,
            SnakesProto.NodeRole role) {

        var player = findPlayer(sender);

        if (player != null) {
            if (player.getRole() == SnakesProto.NodeRole.DEPUTY) {
                selectNewDeputy();
            }

            // Изменяем сетевую роль, не меняя игровой статус
            player.setRole(role);

            var snake = gameEngine.getState()
                    .getSnakeByPlayerId(player.getId());

            if (snake != null) {
                snake.setState(
                        SnakesProto.GameState.Snake.SnakeState.ZOMBIE
                );
            }
        }
    }

    @Override
    public void joinGame(
            DiscoveredGame game,
            SnakesProto.NodeRole role) {
    }

    @Override
    public void start() {
        updatePlayers();
        startScheduledTasks();
        updateId();
    }

    private void updateId() {
        maxId = Math.max(
                maxId,
                gameEngine.getState().getMaxPlayerId()
        );

        for (var player : gameEngine.getState().getPlayers()) {
            if (player.getId() > maxId) {
                maxId = player.getId();
            }
        }

        gameEngine.getState().setMaxPlayerId(maxId);
    }

    @Override
    public void updateNodeActivity(InetSocketAddress address) {
        if (myAddress == null && findPlayer(address) == null) {
            myAddress = address;

            gameEngine.getState()
                    .getPlayer(playerId)
                    .setAddress(address);

            System.out.println("My master address " + myAddress);
        }

        super.updateNodeActivity(address);
    }

    private Player findPlayer(InetSocketAddress address) {
        for (var player : gameEngine.getState().getPlayers()) {
            if (player.getAddress().equals(address)) {
                return player;
            }
        }

        return null;
    }

    protected void checkNodeActivity(List<InetSocketAddress> adds) {
        boolean deputyDisconnected = false;

        for (var address : adds) {
            Integer playerId = playersAddress.get(address);

            if (playerId != null) {
                System.out.println(
                        "Игрок " + playerId + " отключился по таймауту"
                );

                Player player =
                        gameEngine.getState().getPlayer(playerId);

                if (player != null
                        && player.getRole()
                        == SnakesProto.NodeRole.DEPUTY) {

                    deputyDisconnected = true;
                }

                var snake = gameEngine.getState()
                        .getSnakeByPlayerId(playerId);

                if (snake != null) {
                    snake.setState(
                            SnakesProto.GameState.Snake.SnakeState.ZOMBIE
                    );
                }

                gameEngine.removePlayer(playerId);

                playersAddress.remove(address);
                lastSteerSeq.remove(playerId);

                networkManager.removePlayerAddress(playerId);
            }
        }

        if (deputyDisconnected) {
            selectNewDeputy();
        }
    }

    @Override
    public void handleStateMessage(
            SnakesProto.GameMessage message,
            InetSocketAddress sender) {
    }

    private void appointDeputy(
            int playerId,
            InetSocketAddress address) {

        Player player = gameEngine.getState().getPlayer(playerId);

        if (player != null) {
            player.setRole(SnakesProto.NodeRole.DEPUTY);
            deputyAddress = address;

            System.out.println(
                    "Назначен новый депутат: " + player.getName()
            );

            networkManager.sendRoleChangeMessage(
                    playerId,
                    address,
                    SnakesProto.NodeRole.MASTER,
                    SnakesProto.NodeRole.DEPUTY
            );
        }
    }

    private void selectNewDeputy() {
        for (Player player : gameEngine.getState().getPlayers()) {
            if (player.getRole() == SnakesProto.NodeRole.NORMAL
                    && player.getId() != playerId) {

                var address = player.getAddress();

                if (address != null) {
                    appointDeputy(player.getId(), address);
                    break;
                }
            }
        }
    }

    private SnakesProto.GameAnnouncement createGameAnnouncement() {
        return SnakesProto.GameAnnouncement.newBuilder()
                .setGameName("Игра-" + playerName)
                .setConfig(config.toProtobuf())
                .setPlayers(gameEngine.getState().getPlayersProto())
                .setCanJoin(gameEngine.canAcceptNewPlayers())
                .build();
    }

    private int generateNewPlayerId() {
        int id = ++maxId;

        if (gameEngine != null && gameEngine.getState() != null) {
            gameEngine.getState().updateMaxPlayerId(id);
        }

        return id;
    }

    public GameState getState() {
        return gameEngine.getState();
    }
}