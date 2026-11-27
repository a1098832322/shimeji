package com.group_finity.mascot.mischief;

import java.awt.Point;
import java.awt.Rectangle;
import java.util.Properties;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.*;

public class CursorPushTest {
    private final Properties properties = new Properties();
    @After public void cleanup() { MischiefMode.set(properties, false, false); CursorPush.resetForTest(); }
    @Test public void dragFollowsMascotAndStaysOnScreen() {
        Rectangle screen = new Rectangle(0, 0, 800, 600);
        assertEquals(new Point(115, 105), CursorPush.dragTarget(new Point(100, 100),
            new Point(200, 200), new Point(215, 205), screen));
        assertEquals(new Point(799, 0), CursorPush.dragTarget(new Point(790, 5),
            new Point(200, 200), new Point(230, 180), screen));
    }
    @Test public void respectsInterval() {
        CursorPush.resetForTest();
        assertTrue(CursorPush.reserve(20000, 15000));
        assertFalse(CursorPush.reserve(34999, 15000));
        assertTrue(CursorPush.reserve(35000, 15000));
    }
    @Test public void proximityUsesVisibleMascotBounds() {
        Rectangle bounds = new Rectangle(100, 100, 120, 180);
        assertTrue(CursorPush.nearMascot(bounds, new Point(110, 110)));
        assertTrue(CursorPush.nearMascot(bounds, new Point(250, 200)));
        assertFalse(CursorPush.nearMascot(bounds, new Point(300, 200)));
    }
}
