package org.example.snake.cheat;

import org.example.snake.config.GameConfig;
import org.example.snake.entities.Coordinate;
import org.example.snake.entities.Food;
import org.example.snake.entities.Snake;
import org.example.snake.game.GameState;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MagnetCheat {
    private volatile boolean enabled = false;
    private volatile int targetPlayerId = -1;

    public boolean isEnabled() { return enabled; }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
        System.out.println("MagnetCheat: " + (enabled ? "ON" : "OFF"));
    }

    public void setTargetPlayerId(int playerId) { this.targetPlayerId = playerId; }
    public int getTargetPlayerId() { return targetPlayerId; }

    public void apply(GameState state, GameConfig config) {
        if (!enabled || state == null || config == null) return;

        List<Snake> snakes = state.getSnakes();
        if (snakes.isEmpty()) return;

        Snake target = pickTarget(snakes);
        if (target == null) return;

        Coordinate head = target.getHeadAbsolute();
        if (head == null) return;

        int width = config.getWidth();
        int height = config.getHeight();

        // Все занятые клетки (тела всех змей) — чтобы не ставить еду на тело.
        Set<Coordinate> occupied = new HashSet<>();
        for (Snake s : snakes) {
            occupied.addAll(s.getAllCellsAbsolute(width, height));
        }

        // Снимок еды: GameState.getFoods() возвращает копию списка,
        // поэтому remove/add безопасны.
        List<Food> foods = state.getFoods();
        for (Food food : foods) {
            Coordinate f = food.getCoordinate();
            int dx = Integer.compare(head.getX(), f.getX());
            int dy = Integer.compare(head.getY(), f.getY());
            if (dx == 0 && dy == 0) continue; // уже на голове

            Coordinate moved = new Coordinate(f.getX() + dx, f.getY() + dy);
            if (moved.getX() < 0 || moved.getY() < 0
                    || moved.getX() >= width || moved.getY() >= height) continue;
            if (occupied.contains(moved)) continue;

            state.removeFood(food);
            state.addFood(new Food(moved));
            occupied.remove(f);
            occupied.add(moved);
        }
    }

    private Snake pickTarget(List<Snake> snakes) {
        if (targetPlayerId >= 0) {
            for (Snake s : snakes) if (s.getPlayerId() == targetPlayerId) return s;
        }
        for (Snake s : snakes) if (s.getPlayerId() == 0) return s;
        return snakes.get(0);
    }
}