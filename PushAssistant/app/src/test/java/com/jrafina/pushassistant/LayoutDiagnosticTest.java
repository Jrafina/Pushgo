package com.jrafina.pushassistant;

import android.app.Activity;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.Assert;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.io.FileWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class LayoutDiagnosticTest {
    private StringBuilder report = new StringBuilder();

    private void dumpViewTree(View v, String indent) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        report.append(indent).append(v.getClass().getSimpleName())
            .append(" text=").append(v instanceof TextView ? ("\"" + ((TextView) v).getText() + "\"") : "-")
            .append(" xy=[").append(loc[0]).append(",").append(loc[1]).append("]")
            .append(" wh=[").append(v.getWidth()).append(",").append(v.getHeight()).append("]")
            .append("\n");
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dumpViewTree(g.getChildAt(i), indent + "  ");
        }
    }

    private void layoutDecor(Activity a) {
        View decor = a.getWindow().getDecorView();
        decor.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2664, View.MeasureSpec.EXACTLY));
        decor.layout(0, 0, 1200, 2664);
    }

    private View findClickableParentOfText(View root, String exactText) {
        if (root instanceof TextView && exactText.contentEquals(((TextView) root).getText())) {
            View cur = root;
            while (cur != null && !cur.isClickable() && !(cur.getParent() instanceof ViewGroup && cur.getParent() == root)) {
                // Continue up until clickable row
                if (cur.isClickable()) return cur;
                Object p = cur.getParent();
                if (!(p instanceof View)) break;
                cur = (View) p;
                if (cur.isClickable()) return cur;
            }
            View p = root;
            while (p != null) {
                if (p.isClickable()) return p;
                if (!(p.getParent() instanceof View)) break;
                p = (View) p.getParent();
            }
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = findClickableParentOfText(g.getChildAt(i), exactText);
                if (found != null) return found;
            }
        }
        return null;
    }

    private View findTextView(View root, String text) {
        if (root instanceof TextView && text.contentEquals(((TextView) root).getText())) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findTextView(g.getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    private void writeReport(String name) throws Exception {
        String path = System.getProperty("user.dir") + "/../layout-diag-" + name + ".txt";
        try (FileWriter w = new FileWriter(path, false)) { w.write(report.toString()); }
    }

    private static int topOf(View v) { int[] l = new int[2]; v.getLocationOnScreen(l); return l[1]; }

    @Test public void drawerStacksCategoriesFromTopAndBothVisible() throws Exception {
        MainActivity a = Robolectric.buildActivity(MainActivity.class).setup().get();
        Method m = MainActivity.class.getDeclaredMethod("openDrawer");
        m.setAccessible(true);
        m.invoke(a);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS);
        Field dpField = MainActivity.class.getDeclaredField("drawerPanel");
        dpField.setAccessible(true);
        View panel = (View) dpField.get(a);
        panel.setTranslationX(0);
        layoutDecor(a);
        dumpViewTree(panel, "");
        writeReport("drawer");

        View rowArranged = findClickableParentOfText(panel, "已安排");
        View rowSettings = findClickableParentOfText(panel, "设置");
        Assert.assertNotNull("已安排 clickable row missing", rowArranged);
        Assert.assertNotNull("设置 clickable row missing", rowSettings);
        int yArr = topOf(rowArranged);
        int ySet = topOf(rowSettings);
        int hArr = rowArranged.getHeight();
        int hSet = rowSettings.getHeight();
        System.out.println("DRAWER_ROWS yArranged=" + yArr + " h=" + hArr + " ySettings=" + ySet + " hSet=" + hSet);
        Assert.assertTrue("已安排 must be near top under header (<650px), got " + yArr, yArr > 100 && yArr < 650);
        Assert.assertTrue("已安排 row height must be normal (<250px), got " + hArr, hArr > 40 && hArr < 250);
        Assert.assertTrue("设置 must stack directly below 已安排", ySet >= yArr + hArr - 2 && ySet - (yArr + hArr) < 100);
        Assert.assertTrue("设置 must be fully visible on screen", topOf(rowSettings) + hSet < 2664);
    }

    @Test public void scheduledScreenShowsTabsAtTopAndTaskCardsVisible() throws Exception {
        ScheduledTasksActivity a = Robolectric.buildActivity(ScheduledTasksActivity.class).setup().get();
        List<ScheduledTask> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ScheduledTask t = new ScheduledTask();
            t.id = "task-" + i;
            t.title = "测试喝水提醒" + i;
            t.body = "记得喝水休息";
            t.status = "pending";
            t.runAt = System.currentTimeMillis() + 600000L;
            list.add(t);
        }
        Field cf = TaskApi.class.getDeclaredField("cache");
        cf.setAccessible(true);
        cf.set(null, list);
        Method r = ScheduledTasksActivity.class.getDeclaredMethod("renderList");
        r.setAccessible(true);
        r.invoke(a);
        layoutDecor(a);
        View root = a.getWindow().getDecorView();
        dumpViewTree(root, "");
        writeReport("scheduled");

        View tabsRow = findTextView(root, "全部");
        Assert.assertNotNull(tabsRow);
        View tabContainer = (View) tabsRow.getParent();
        int yTabs = topOf(tabContainer);
        System.out.println("TABS_TOP=" + yTabs + " h=" + tabContainer.getHeight());
        Assert.assertTrue("Tabs must sit near top right below app bar (<300px), got " + yTabs, yTabs > 50 && yTabs < 300);

        View firstCard = findClickableParentOfText(root, "测试喝水提醒0");
        View secondCard = findClickableParentOfText(root, "测试喝水提醒1");
        Assert.assertNotNull("First scheduled task card not rendered", firstCard);
        Assert.assertNotNull("Second scheduled task card not rendered", secondCard);
        int y0 = topOf(firstCard), y1 = topOf(secondCard);
        System.out.println("CARD0 top=" + y0 + " h=" + firstCard.getHeight() + " CARD1 top=" + y1);
        Assert.assertTrue("First task card must be visible near top (<650px), got " + y0, y0 > yTabs && y0 < 650);
        Assert.assertTrue("First card height normal (<700px), got " + firstCard.getHeight(), firstCard.getHeight() > 80 && firstCard.getHeight() < 700);
        Assert.assertTrue("Second card below first and visible on screen", y1 > y0 && y1 < 1600);
    }
}
