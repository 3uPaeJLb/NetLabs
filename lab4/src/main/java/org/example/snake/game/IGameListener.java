package org.example.snake.game;

public interface IGameListener {
    void leaveGame();
    default void showError(String message) { }
}
