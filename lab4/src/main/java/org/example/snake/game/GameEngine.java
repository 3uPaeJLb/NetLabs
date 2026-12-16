package org.example.snake.game;

import org.example.snake.cheat.MagnetCheat;
import org.example.snake.config.GameConfig;
import org.example.snake.entities.*;
import org.example.snake.protocol.SnakesProto;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

public class GameEngine {
    public static final int MAX_PLAYERS = 6;
    public static final int MAX_SNAKES = 4;

    private GameState state;
    private final GameConfig config;
    private final int width;
    private final int height;
    private final int foodStatic;
    private final MagnetCheat magnetCheat = new MagnetCheat();
    private final Random random = new Random();

    public MagnetCheat getMagnetCheat() { return magnetCheat; }

    public GameEngine(GameConfig config) {
        this.config = config;
        this.width = config.getWidth();
        this.height = config.getHeight();
        this.state = new GameState();
        this.foodStatic = config.getFoodStatic();
    }

    public List<Player> update(Map<Integer, SnakesProto.Direction> directionUpdates) {
        magnetCheat.apply(state, config);

        applyDirectionUpdates(directionUpdates);
        moveSnakes();

        checkFood();
        state.getSnakes().forEach(Snake::moveTail);
        for (var food : state.getFoods()) {
            if (food.isEaten()) state.removeFood(food);
        }

        checkCollisions();

        var deads = new ArrayList<Player>();
        for (var snake : state.getSnakes()) {
            if (snake.isDead()) {
                Player owner = state.getPlayer(snake.getPlayerId());
                if (owner != null) {
                    owner.setStatus(PlayerStatus.VIEWING);
                    deads.add(owner);
                }
                state.removeSnake(snake);
            }
        }

        spawnFood();
        state.incrementStateOrder();

        return deads;
    }

    public boolean addPlayer(Player player) {
        if (state.getPlayers().size() >= MAX_PLAYERS) return false;

        boolean isViewer = player.getRole() == SnakesProto.NodeRole.VIEWER;

        if (isViewer) {
            state.addPlayer(player);
            return true;
        }

        if (countAliveSnakes() >= MAX_SNAKES) return false;

        Coordinate spawnPoint = findSpawnPoint();
        if (spawnPoint == null) return false;

        state.addPlayer(player);
        state.addSnake(Snake.createNewSnake(player.getId(), spawnPoint));
        return true;
    }

    /**
     * Попытаться создать змейку уже существующему игроку (например, при повторном JOIN
     * после потери змейки). Ничего не делает, если змейка уже есть или игрок — VIEWER.
     */
    public void trySpawnSnakeFor(Player player) {
        if (player == null) return;
        if (player.getRole() == SnakesProto.NodeRole.VIEWER) return;
        if (state.getSnakeByPlayerId(player.getId()) != null) return;
        if (countAliveSnakes() >= MAX_SNAKES) return;

        Coordinate spawnPoint = findSpawnPoint();
        if (spawnPoint == null) return;

        state.addSnake(Snake.createNewSnake(player.getId(), spawnPoint));
    }

    public void removePlayer(int playerId) {
        state.removePlayer(state.getPlayer(playerId));
        Snake snake = state.getSnakeByPlayerId(playerId);
        if (snake != null) snake.zombie();
    }

    public GameState getState() { return state; }
    public void setState(GameState state) { this.state = state; }

    private void applyDirectionUpdates(Map<Integer, SnakesProto.Direction> directionUpdates) {
        for (Map.Entry<Integer, SnakesProto.Direction> entry : directionUpdates.entrySet()) {
            Player player = state.getPlayer(entry.getKey());
            if (player == null || player.getStatus() != PlayerStatus.PLAYING) continue;

            Snake snake = state.getSnakeByPlayerId(entry.getKey());
            if (snake != null) snake.requestDirection(Direction.fromProtobuf(entry.getValue()));
        }
    }

    private void moveSnakes() {
        for (Snake snake : state.getSnakes()) snake.moveHead(width, height);
    }

    private void checkFood() {
        for (var food : state.getFoods()) {
            for (var snake : state.getSnakes()) {
                if (snake.getState() == SnakesProto.GameState.Snake.SnakeState.ZOMBIE) continue;
                if (snake.collision(food.getCoordinate(), width, height)) {
                    snake.eat();
                    food.eat();
                    state.getPlayer(snake.getPlayerId()).incrementScore();
                }
            }
        }
    }

    private void checkCollisions() {
        List<Snake> snakes = new ArrayList<>(state.getSnakes());

        Set<Snake> dying = new HashSet<>();
        Map<Snake, Snake> killerOf = new HashMap<>();

        for (Snake snake1 : snakes) {
            if (snake1.getState() != SnakesProto.GameState.Snake.SnakeState.ALIVE) continue;

            Coordinate head = snake1.getHeadAbsolute();

            if (snake1.collision(width, height)) {
                dying.add(snake1);
                killerOf.put(snake1, snake1);
                continue;
            }

            for (Snake snake2 : snakes) {
                if (snake2 == snake1) continue;
                if (snake2.collision(head, width, height)) {
                    dying.add(snake1);
                    killerOf.put(snake1, snake2);
                    break;
                }
            }
        }

        for (Snake dead : dying) {
            Snake killer = killerOf.get(dead);
            if (killer != null && killer != dead
                    && killer.getState() == SnakesProto.GameState.Snake.SnakeState.ALIVE
                    && !dying.contains(killer)) {
                Player killerPlayer = state.getPlayer(killer.getPlayerId());
                if (killerPlayer != null) {
                    killerPlayer.incrementScore();
                }
            }
        }

        for (Snake dead : dying) {
            dead.kill();
        }
    }

    private void spawnFood() {
        int targetFood = foodStatic + countAliveSnakes();
        int currentFood = state.getFoods().size();
        if (currentFood < targetFood) {
            List<Coordinate> emptyCells = getEmptyCells();
            Collections.shuffle(emptyCells);
            int toSpawn = Math.min(targetFood - currentFood, emptyCells.size());
            for (int i = 0; i < toSpawn; i++) {
                Coordinate spawnCoord = emptyCells.get(i);
                if (isCellEmpty(spawnCoord)) state.addFood(new Food(spawnCoord));
            }
        }
    }

    private Coordinate findSpawnPoint() {
        List<Coordinate> candidates = new ArrayList<>();
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                if (isAreaEmpty(x, y, 5)) {
                    candidates.add(new Coordinate(x, y));
                }
            }
        }
        if (candidates.isEmpty()) return null;

        Collections.shuffle(candidates, random);

        for (Coordinate center : candidates) {
            for (Direction dir : Direction.values()) {
                Coordinate head = new Coordinate(center.getX(), center.getY());
                Direction tailDir = dir.getOpposite();
                Coordinate step = new Coordinate(0, 0).move(tailDir);

                Coordinate tailCell = new Coordinate(
                        Math.floorMod(head.getX() + step.getX(), width),
                        Math.floorMod(head.getY() + step.getY(), height)
                );

                if (!hasFoodAt(head) && !hasFoodAt(tailCell)) {
                    return center;
                }
            }
        }
        return null;
    }

    private boolean hasFoodAt(Coordinate coord) {
        for (Food food : state.getFoods()) {
            if (food.getCoordinate().equals(coord)) return true;
        }
        return false;
    }

    private boolean isAreaEmpty(int centerX, int centerY, int size) {
        int radius = size / 2;
        for (int x = centerX - radius; x <= centerX + radius; x++) {
            for (int y = centerY - radius; y <= centerY + radius; y++) {
                Coordinate coord = new Coordinate(Math.floorMod(x, width), Math.floorMod(y, height));
                if (!isCellEmptyForSnake(coord)) return false;
            }
        }
        return true;
    }

    private boolean isCellEmptyForSnake(Coordinate coord) {
        for (Snake snake : state.getSnakes()) {
            if (snake.collision(coord, width, height)) return false;
        }
        return true;
    }

    private boolean isCellEmpty(Coordinate coord) {
        for (Snake snake : state.getSnakes()) {
            if (snake.collision(coord, width, height)) return false;
        }
        for (Food food : state.getFoods()) {
            if (food.getCoordinate().equals(coord)) return false;
        }
        return true;
    }

    private List<Coordinate> getEmptyCells() {
        List<Coordinate> empty = new ArrayList<>();
        for (int x = 0; x < width; x++) {
            for (int y = 0; y < height; y++) {
                Coordinate coord = new Coordinate(x, y);
                if (isCellEmpty(coord)) empty.add(coord);
            }
        }
        return empty;
    }

    private int countAliveSnakes() {
        return (int) state.getSnakes().stream()
                .filter(snake -> snake.getState() == SnakesProto.GameState.Snake.SnakeState.ALIVE)
                .count();
    }

    public boolean canAcceptNewPlayers() {
        return state.getPlayers().size() < MAX_PLAYERS && countAliveSnakes() < MAX_SNAKES;
    }
}