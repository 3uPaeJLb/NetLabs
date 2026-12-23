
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

    // Координата головы и направление, для которого проверено место хвоста.
    private record SpawnPosition(Coordinate head, Direction direction) {}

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

        boolean isViewer = player.getStatus() == PlayerStatus.VIEWING;

        if (isViewer) {
            state.addPlayer(player);
            return true;
        }

        if (countAliveSnakes() >= MAX_SNAKES) return false;

        SpawnPosition spawnPosition = findSpawnPoint();
        if (spawnPosition == null) return false;

        state.addPlayer(player);
        state.addSnake(Snake.createNewSnake(
                player.getId(), spawnPosition.head(), spawnPosition.direction()));

        // После появления новой змейки сразу поддерживаем целевое количество еды.
        spawnFood();
        return true;
    }

    /**
     * Попытаться создать змейку уже существующему игроку (например, при повторном JOIN
     * после потери змейки). Ничего не делает, если змейка уже есть или игровой статус игрока — VIEWING.
     */
    public void trySpawnSnakeFor(Player player) {
        if (player == null) return;
        if (player.getStatus() == PlayerStatus.VIEWING) return;
        if (state.getSnakeByPlayerId(player.getId()) != null) return;
        if (countAliveSnakes() >= MAX_SNAKES) return;

        SpawnPosition spawnPosition = findSpawnPoint();
        if (spawnPosition == null) return;

        state.addSnake(Snake.createNewSnake(
                player.getId(), spawnPosition.head(), spawnPosition.direction()));

        // После появления новой змейки сразу поддерживаем целевое количество еды.
        spawnFood();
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

    /**
     * Все столкновения одного хода определяются по одному и тому же снимку
     * состояния. Только после этого начисляются очки и погибают змейки.
     */
    private void checkCollisions() {
        List<Snake> snakes = new ArrayList<>(state.getSnakes());
        Set<Snake> aliveAtStart = new HashSet<>();
        Set<Snake> dying = new HashSet<>();

        for (Snake snake : snakes) {
            if (snake.getState() == SnakesProto.GameState.Snake.SnakeState.ALIVE) {
                aliveAtStart.add(snake);
            }
        }

        // Этап 1. Находим все змейки, которые столкнулись в этом ходу.
        for (Snake snake : aliveAtStart) {
            Coordinate head = snake.getHeadAbsolute();

            if (snake.collision(width, height)) {
                dying.add(snake);
            }

            // Не прекращаем проверку после собственного столкновения:
            // проверяем голову со всеми остальными змейками.
            for (Snake other : snakes) {
                if (other == snake) continue;
                if (other.collision(head, width, height)) {
                    dying.add(snake);
                }
            }
        }

        // Этап 2. Начисляем очки по исходному снимку.
        // Змейка, которая погибает в этом же ходу, всё ещё может получить очко.
        for (Snake dead : dying) {
            Coordinate deadHead = dead.getHeadAbsolute();
            Set<Snake> awarded = new HashSet<>();

            for (Snake other : aliveAtStart) {
                if (other == dead) continue;
                if (other.collision(deadHead, width, height)) {
                    awarded.add(other);
                }
            }

            for (Snake killer : awarded) {
                Player player = state.getPlayer(killer.getPlayerId());
                if (player != null) {
                    player.incrementScore();
                }
            }
        }

        // Этап 3. Применяем смерти только после обработки всех столкновений.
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

    /**
     * Находит свободную позицию головы и направление, при котором
     * клетка хвоста также допустима. Возвращает оба значения вместе.
     */
    private SpawnPosition findSpawnPoint() {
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
            for (Direction direction : Direction.values()) {
                Coordinate head = new Coordinate(center.getX(), center.getY());
                Direction tailDirection = direction.getOpposite();
                Coordinate tailCell = head.move(tailDirection);
                tailCell = new Coordinate(
                        Math.floorMod(tailCell.getX(), width),
                        Math.floorMod(tailCell.getY(), height));

                if (!hasFoodAt(head) && !hasFoodAt(tailCell)) {
                    return new SpawnPosition(head, direction);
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
