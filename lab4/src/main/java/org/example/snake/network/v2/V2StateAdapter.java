package org.example.snake.network.v2;

import org.example.snake.entities.Coordinate;
import org.example.snake.entities.Direction;
import org.example.snake.entities.Food;
import org.example.snake.entities.Player;
import org.example.snake.entities.PlayerStatus;
import org.example.snake.entities.Snake;
import org.example.snake.game.GameState;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;

public class V2StateAdapter {
    private V2StateAdapter() {}

    public static GameState toLegacyState(
            me.ippolitov.fit.snakes.v2.SnakesProto.GameState source) {

        GameState target = new GameState();
        target.setStateOrder(source.getStateOrder());

        for (me.ippolitov.fit.snakes.v2.SnakesProto.GameState.Snake snake
                : source.getSnakesList()) {

            List<Coordinate> points = new ArrayList<>();

            for (me.ippolitov.fit.snakes.v2.SnakesProto.GameState.Coord point
                    : snake.getPointsList()) {

                points.add(new Coordinate(point.getX(), point.getY()));
            }

            Direction direction = switch (snake.getHeadDirection()) {
                case UP -> Direction.UP;
                case DOWN -> Direction.DOWN;
                case LEFT -> Direction.LEFT;
                case RIGHT -> Direction.RIGHT;
            };

            target.addSnake(new Snake(
                    snake.getPlayerId(),
                    points,
                    direction,
                    org.example.snake.protocol.SnakesProto.GameState
                            .Snake.SnakeState.ALIVE
            ));
        }

        for (me.ippolitov.fit.snakes.v2.SnakesProto.GameState.Coord food
                : source.getFoodsList()) {

            target.addFood(
                    new Food(new Coordinate(food.getX(), food.getY()))
            );
        }

        for (me.ippolitov.fit.snakes.v2.SnakesProto.GamePlayer player
                : source.getPlayers().getPlayersList()) {

            InetSocketAddress address =
                    new InetSocketAddress("127.0.0.1", 0);

            if (player.hasIpAddress() && player.hasPort()) {
                try {
                    address = new InetSocketAddress(
                            InetAddress.getByName(player.getIpAddress()),
                            player.getPort()
                    );
                } catch (Exception ignored) {
                }
            }

            // Восстанавливаем сетевую роль
            org.example.snake.protocol.SnakesProto.NodeRole role =
                    switch (player.getRole()) {
                        case NORMAL ->
                                org.example.snake.protocol.SnakesProto
                                        .NodeRole.NORMAL;

                        case MASTER ->
                                org.example.snake.protocol.SnakesProto
                                        .NodeRole.MASTER;

                        case DEPUTY ->
                                org.example.snake.protocol.SnakesProto
                                        .NodeRole.DEPUTY;
                    };

            org.example.snake.protocol.SnakesProto.PlayerType type =
                    player.getType()
                            == me.ippolitov.fit.snakes.v2.SnakesProto
                            .PlayerType.ROBOT
                            ? org.example.snake.protocol.SnakesProto
                            .PlayerType.ROBOT
                            : org.example.snake.protocol.SnakesProto
                            .PlayerType.HUMAN;

            Player converted = new Player(
                    player.getId(),
                    player.getName(),
                    address,
                    role,
                    type
            );

            converted.setScore(player.getScore());

            // Игровой статус определяется независимо от сетевой роли.
            converted.setStatus(
                    target.getSnakeByPlayerId(player.getId()) != null
                            ? PlayerStatus.PLAYING
                            : PlayerStatus.VIEWING
            );

            target.addPlayer(converted);
        }

        return target;
    }

    public static me.ippolitov.fit.snakes.v2.SnakesProto.Direction
    toV2Direction(
            org.example.snake.protocol.SnakesProto.Direction direction) {

        return switch (direction) {
            case UP ->
                    me.ippolitov.fit.snakes.v2.SnakesProto.Direction.UP;

            case DOWN ->
                    me.ippolitov.fit.snakes.v2.SnakesProto.Direction.DOWN;

            case LEFT ->
                    me.ippolitov.fit.snakes.v2.SnakesProto.Direction.LEFT;

            case RIGHT ->
                    me.ippolitov.fit.snakes.v2.SnakesProto.Direction.RIGHT;
        };
    }
}