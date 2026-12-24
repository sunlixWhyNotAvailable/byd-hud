package com.bydhud.app;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class NavAppTaskAndroid10Test {
    private static final String CONFIG = "          CurrentConfiguration={1.0 land night "
            + "winConfig={ mBounds=Rect(0, 0 - 1920, 1080) mAppBounds=Rect(0, 0 - 1920, 990)}}\n";
    // Recorded on DiLink 3.0, Android 10, shortened.
    private static final String DUMP = """
            ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)
            Display #0 (activities from top to bottom):

              Stack #28: type=standard mode=fullscreen
              isSleeping=false
              mBounds=Rect(0, 0 - 0, 0)
                Task id #27
                mBounds=Rect(0, 0 - 0, 0)
                mMinWidth=-1
                * TaskRecord{20a3d26 #27 A=com.bydhud.app U=0 StackId=28 sz=1}
                  mActivityComponent=com.bydhud.app/.MainActivity
                  stackId=28
                  * Hist #0: ActivityRecord{c9321e1 u0 com.bydhud.app/.MainActivity t27}
                      packageName=com.bydhud.app processName=com.bydhud.app
                      frontOfTask=true task=TaskRecord{20a3d26 #27 A=com.bydhud.app U=0 StackId=28 sz=1}
            """ + CONFIG + """
                      keysPaused=false inHistory=true visible=true sleeping=false idle=true

                Running activities (most recent first):
                  TaskRecord{20a3d26 #27 A=com.bydhud.app U=0 StackId=28 sz=1}
                    Run #0: ActivityRecord{c9321e1 u0 com.bydhud.app/.MainActivity t27}

              Stack #25: type=standard mode=fullscreen
              isSleeping=false
              mBounds=Rect(0, 0 - 0, 0)

                Task id #24
                mBounds=Rect(0, 0 - 0, 0)
                * TaskRecord{e40714 #24 I=com.android.launcher3/.Launcher U=0 StackId=25 sz=1}
                  mActivityComponent=com.android.launcher3/.Launcher
                  stackId=25
                  * Hist #0: ActivityRecord{bef3cf5 u0 com.android.launcher3/.Launcher t24}
                      packageName=com.android.launcher3 processName=com.android.launcher3
                      keysPaused=false inHistory=true visible=false sleeping=false idle=true

                Running activities (most recent first):
                  TaskRecord{e40714 #24 I=com.android.launcher3/.Launcher U=0 StackId=25 sz=1}
                    Run #0: ActivityRecord{bef3cf5 u0 com.android.launcher3/.Launcher t24}

            Display #1 (activities from top to bottom):

            ActivityStackSupervisor state:
              topDisplayFocusedStack=ActivityStack{7ab990a stackId=28 type=standard visible=true, 1 tasks}
            """;
    // android.graphics.Rect does not exist on the host, so parsing runs without the bounds line.
    private static final String TASKS = DUMP.replace(CONFIG, "");

    @Test public void findsARunningAppAndItsVisibility() {
        NavAppDisplayState shown = NavAppDisplayController.parseTask("com.bydhud.app", TASKS, false);
        assertEquals(27, shown.taskId);
        assertEquals(0, shown.displayId);
        assertTrue(shown.visible);
        // The list of running activities repeats a hidden task without its visibility.
        NavAppDisplayState hidden = NavAppDisplayController.parseTask("com.android.launcher3", TASKS, false);
        assertEquals(24, hidden.taskId);
        assertFalse(hidden.visible);
        assertEquals(24, NavAppDisplayController.parseTaskId(
                "com.android.launcher3", 24, TASKS, false).taskId);
        assertNull(NavAppDisplayController.parseTask("com.waze", TASKS, false));
    }

    @Test public void followsAnAppToTheDashboardDisplay() {
        String moved = TASKS.replace("Display #0", "Display #7");
        assertEquals(7, NavAppDisplayController.parseTask("com.bydhud.app", moved, false).displayId);
    }

    @Test public void ignoresTheEmptyBoundsOfTheNextStack() {
        String lines = String.join("\n", NavAppTaskScanner.activityTaskLines(DUMP));
        assertArrayEquals(new int[]{0, 0, 1920, 1080}, NavAppTaskScanner.parseTaskBounds(lines));
        // The same for a second task in one stack.
        String together = DUMP.substring(0, DUMP.indexOf("  Stack #25:"))
                + DUMP.substring(DUMP.indexOf("    Task id #24"), DUMP.indexOf("* TaskRecord{e40714"));
        lines = String.join("\n", NavAppTaskScanner.activityTaskLines(together));
        assertArrayEquals(new int[]{0, 0, 1920, 1080}, NavAppTaskScanner.parseTaskBounds(lines));
    }

    @Test public void movesTheStackInsteadOfTheTask() {
        assertEquals(28, NavAppTaskScanner.stackId(DUMP, 27));
        assertEquals(25, NavAppTaskScanner.stackId(DUMP, 24));
        // 25 is a stack here, not a task.
        assertEquals(-1, NavAppTaskScanner.stackId(DUMP, 25));
        assertEquals(-1, NavAppTaskScanner.stackId("* Task{aaa #41 type=standard A=10226:com.waze}", 41));
    }
}
