package com.group_finity.mascot.mischief;

import java.awt.GraphicsEnvironment;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Robot;
import com.group_finity.mascot.Main;
import com.group_finity.mascot.Mascot;

/** Pointer movement is opt-in and performed off the engine tick thread. */
public final class CursorPush {
    private static volatile String capability = "supported";
    private static long lastAttempt;
    private CursorPush() {}
    static synchronized boolean reserve(long now, long interval) {
        if (now - lastAttempt < interval) return false;
        lastAttempt = now;
        return true;
    }
    static synchronized void resetForTest() { lastAttempt = 0; capability = "supported"; clear(); }
    public static String capability() { return capability; }
    private static Mascot active;
    private static com.group_finity.mascot.behavior.Behavior action;
    private static boolean dragging;
    private static Point lastAnchor, lastPointer;
    private static long started;
    private static Robot robot;

    public static synchronized void tick(Mascot mascot) {
        if (!MischiefMode.isCursorEnabled() || "unsupported".equals(capability)) { clear(); return; }
        if (active != null && active.isPaused()) clear();
        if (active != null && active != mascot) return;
        try {
            long now = System.currentTimeMillis();
            if (active != null && (mascot.isDragging() || mascot.getBehavior() != action || now - started > 12000)) {
                clear();
                return;
            }
            Point pointer = MouseInfo.getPointerInfo().getLocation();
            if (active == null) {
                if (mascot.isDragging() || !mascot.getEnvironment().getFloor().isOn(mascot.getAnchor())) return;
                long interval = Math.max(15000, Long.parseLong(Main.getInstance().getProperties().getProperty("Mischief.PushCursorInterval", "15000")));
                if (!reserve(now, interval)) return;
                action = Main.getInstance().getConfiguration(mascot.getImageSet()).buildBehavior("ChaseMouse", mascot);
                mascot.setBehavior(action);
                active = mascot;
                dragging = false;
                started = now;
                return;
            }
            if (!dragging) {
                if (!nearMascot(mascot.getBounds(), pointer) || !mascot.getEnvironment().getFloor().isOn(mascot.getAnchor())) return;
                Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
                String walk = pointer.x < screen.x + screen.width / 2 ? "WalkRightAndSit" : "WalkLeftAndSit";
                action = Main.getInstance().getConfiguration(mascot.getImageSet()).buildBehavior(walk, mascot);
                mascot.setBehavior(action);
                robot = new Robot();
                lastAnchor = new Point(mascot.getAnchor());
                lastPointer = pointer;
                dragging = true;
                started = now;
                return;
            }
            if (pointer.distance(lastPointer) > 25) { clear(); return; }
            Point anchor = mascot.getAnchor();
            Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            Point target = dragTarget(lastPointer, lastAnchor, anchor, screen);
            if (!target.equals(lastPointer)) {
                if (!MischiefMode.moveCursor(() -> robot.mouseMove(target.x, target.y))) { clear(); return; }
                lastPointer = target;
            }
            lastAnchor = new Point(anchor);
            if (now - started > 3000) clear();
        } catch (Exception | LinkageError e) { clear(); }
    }

    private static void clear() {
        active = null; action = null; dragging = false; robot = null;
    }
    static boolean nearMascot(Rectangle bounds, Point pointer) {
        Rectangle area = new Rectangle(bounds);
        area.grow(40, 40);
        return area.contains(pointer);
    }
    static Point dragTarget(Point pointer, Point previousAnchor, Point anchor, Rectangle bounds) {
        int x = pointer.x + anchor.x - previousAnchor.x;
        int y = pointer.y + anchor.y - previousAnchor.y;
        return new Point(Math.max(bounds.x, Math.min(bounds.x + bounds.width - 1, x)),
            Math.max(bounds.y, Math.min(bounds.y + bounds.height - 1, y)));
    }
}
