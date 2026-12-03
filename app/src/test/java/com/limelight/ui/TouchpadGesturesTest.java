package com.limelight.ui;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

public class TouchpadGesturesTest {
    private final List<String> log = new ArrayList<>();
    private final TouchpadGestures.Mouse mouse = new TouchpadGestures.Mouse() {
        @Override public void move(int dx, int dy) { log.add("move " + dx + "," + dy); }
        @Override public void button(boolean down, boolean right) { log.add((down ? "down " : "up ") + (right ? "R" : "L")); }
        @Override public void scroll(int amount) { log.add("scroll " + amount); }
    };
    private final TouchpadGestures g = new TouchpadGestures(mouse, 10, 2f);

    @Test public void tapIsLeftClick() {
        g.down(100, 100, 0);
        g.move(1, 102, 101);
        g.up(120);
        assertEquals(List.of("move 4,2", "down L", "up L"), log);
    }

    @Test public void slowTouchIsNotAClick() {
        g.down(100, 100, 0);
        g.up(500);
        assertEquals(List.of(), log);
    }

    @Test public void dragMovesScaled() {
        g.down(0, 0, 0);
        g.move(1, 30, -10);
        g.move(1, 60, -20);
        g.up(400);
        assertEquals(List.of("move 60,-20", "move 60,-20"), log);
    }

    @Test public void twoFingerTapIsRightClick() {
        g.down(100, 100, 0);
        g.pointerDown(2, 150, 100);
        g.pointerUp(100, 100);
        g.up(150);
        assertEquals(List.of("down R", "up R"), log);
    }

    @Test public void twoFingerMoveScrollsAndIsNoClick() {
        g.down(100, 100, 0);
        g.pointerDown(2, 150, 100);
        g.move(2, 150, 90);  // up 10 px -> natural scrolling: scroll down
        g.pointerUp(100, 90);
        g.move(1, 100, 80);  // remaining finger after a two-finger gesture: ignored
        g.up(150);
        assertEquals(List.of("scroll -40"), log);
    }

    @Test public void tapThenTouchDrags() {
        g.down(0, 0, 0);
        g.up(100);
        g.down(0, 0, 200);
        g.move(1, 20, 0);
        g.up(600);
        assertEquals(List.of("down L", "up L", "down L", "move 40,0", "up L"), log);
    }
}
