package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowSystemClock;

@RunWith(RobolectricTestRunner.class)
public class BatchAndWaitTest {
    private static final String SHOP = "com.example.shop";
    private static final String VAULT = "com.x8bit.bitwarden";
    private Thread ticker;
    private volatile boolean ticking;

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, VAULT).commit();
        A11y.reset();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        // Keep ShadowSystemClock moving 1:1 with wall time so sleeps and uptimeMillis agree.
        ticking = true;
        ticker = new Thread(() -> {
            long lastNs = System.nanoTime();
            while (ticking) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
                long nowNs = System.nanoTime();
                long deltaMs = (nowNs - lastNs) / 1_000_000L;
                if (deltaMs > 0) {
                    lastNs += deltaMs * 1_000_000L;
                    ShadowSystemClock.advanceBy(Duration.ofMillis(deltaMs));
                }
            }
        });
        ticker.setDaemon(true);
        ticker.start();
    }

    @After
    public void stopTicker() throws Exception {
        ticking = false;
        ticker.join(1000);
    }

    private static Node view(String cls, int l, int t, int r, int b) {
        return Node.of(SHOP, "android.widget." + cls, l, t, r, b);
    }

    private A11y a;
    private Node status;
    private final AtomicInteger clicks = new AtomicInteger();
    private boolean openVault;

    private void vault() {
        a.clear().app("Vault", Node.of(VAULT, "android.widget.FrameLayout", 0, 0, 320, 470));
    }

    private void shop() {
        a = new A11y();
        status = view("TextView", 0, 0, 320, 30).text("Pending");
        Node root = view("FrameLayout", 0, 0, 320, 470).add(status,
                view("Button", 0, 40, 160, 80).click().text("Open"),
                view("Button", 0, 90, 160, 130).click().text("Close"));
        for (Node child : root.children()) {
            if (!child.info.isClickable()) continue;
            shadowOf(child.info).setOnPerformActionListener((action, args) -> {
                clicks.incrementAndGet();
                if (openVault) vault();
                else status.info.setText("Opened");
                return true;
            });
        }
        a.app("Shop", root);
        PhoneAccessibilityService.instance = a.service;
    }

    private static long deadline() {
        return SystemClock.uptimeMillis() + 5000;
    }

    private static JSONObject text(String s) throws Exception {
        return new JSONObject().put("text", s);
    }

    private JSONObject dispatch(String action, JSONObject p) throws Exception {
        return new RpcDispatcher(TestApp.app()).dispatch(action, p, deadline(), "test", 0);
    }

    private JSONObject duringWait(JSONObject p, Runnable change) throws Exception {
        Thread worker = new Thread(() -> {
            try {
                Thread.sleep(100);
                change.run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        worker.start();
        try {
            return a.service.waitForText(p.put("timeout_ms", 1500), deadline());
        } finally {
            worker.join();
        }
    }

    private static void lite(JSONObject r, String label) throws Exception {
        JSONObject screen = r.getJSONObject("screen");
        assertEquals("lite", screen.getString("format"));
        assertTrue(screen.getString("tree").contains(label));
    }

    @Test
    public void waitForTextMatchesWhenPresent() throws Exception {
        shop();
        JSONObject r = dispatch("wait_for_text", text("Pending"));
        assertTrue(r.toString(), r.getBoolean("matched"));
        assertTrue(r.getLong("waited_ms") >= 0 && r.getLong("waited_ms") < 1500);
        lite(r, "Pending");
        assertFalse(a.service.waitForText(text("Pend").put("exact", true).put("timeout_ms", 0),
                deadline()).getBoolean("matched"));
    }

    @Test
    public void waitForTextMatchesWhenItAppears() throws Exception {
        shop();
        JSONObject r = duringWait(text("Done"), () -> status.info.setText("Done"));
        assertTrue(r.getBoolean("matched"));
        assertTrue(r.getLong("waited_ms") < 1500);
        lite(r, "Done");
    }

    @Test
    public void waitForTextGone() throws Exception {
        shop();
        JSONObject p = text("Pending").put("gone", true);
        JSONObject r = duringWait(p, () -> status.info.setText("Done"));
        assertTrue(r.getBoolean("matched"));
        lite(r, "Done");
        a.clear();
        assertFalse(a.service.waitForText(p.put("timeout_ms", 80), deadline()).getBoolean("matched"));
    }

    @Test
    public void waitForTextTimeoutIsNotAnError() throws Exception {
        shop();
        JSONObject r = a.service.waitForText(text("Absent").put("timeout_ms", 80), deadline());
        assertFalse(r.getBoolean("matched"));
        assertFalse(r.has("error_code"));
        assertFalse(r.has("budget_exhausted"));
        assertTrue(r.getLong("waited_ms") >= 60);
        lite(r, "Pending");
    }

    @Test
    public void waitForTextStopsOnGuard() throws Exception {
        shop();
        // A protected app arrives while the wait is still polling. The window is built here on
        // the test thread; the worker only swaps the reference, never the window list.
        Node vaultRoot = Node.of(VAULT, "android.widget.FrameLayout", 0, 0, 320, 470);
        AccessibilityWindowInfo vaultWin = AccessibilityWindowInfo.obtain();
        shadowOf(vaultWin).setId(77);
        shadowOf(vaultWin).setType(AccessibilityWindowInfo.TYPE_APPLICATION);
        shadowOf(vaultWin).setTitle("Vault");
        shadowOf(vaultWin).setBoundsInScreen(new Rect(0, 0, 320, 470));
        shadowOf(vaultWin).setActive(true);
        shadowOf(vaultWin).setFocused(true);
        shadowOf(vaultWin).setRoot(vaultRoot.info);
        vaultRoot.into(vaultWin);
        List<AccessibilityWindowInfo> vaultWindows = Collections.singletonList(vaultWin);
        try {
            duringWait(text("Absent"), () -> {
                shadowOf(a.service).setWindows(vaultWindows);
                shadowOf(a.service).setRootInActiveWindow(vaultRoot.info);
            });
            fail("read through protected app");
        } catch (BridgeException e) {
            assertEquals("blocked_app", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
        }
        a.clear();
        // Put the shop back before the pause case. With no app window listed the guard falls
        // back to the last package it saw (the vault above) and would answer blocked_app.
        shop();
        // Paused while polling: only the pause bit changes, no window is touched.
        try {
            duringWait(text("Absent"),
                    () -> TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit());
            fail("read while paused");
        } catch (BridgeException e) {
            assertEquals("paused", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
        }
    }

    @Test
    public void waitForTextStopsOnPrivateBrowser() throws Exception {
        shop();
        try (var browser = Robolectric.buildActivity(BrowserActivity.class).setup()) {
            try {
                a.service.waitForText(text("Pending"), deadline());
                fail("read private browser");
            } catch (BridgeException e) {
                assertEquals("protected_ui", e.code);
            } finally {
                browser.get().finish();
            }
        }
    }

    @Test
    public void waitForTextValidatesOptions() throws Exception {
        shop();
        for (JSONObject p : new JSONObject[]{new JSONObject(), text("  "), text("Done").put("timeout_ms", 10001),
                text("Done").put("gone", "yes"), text("Done").put("bogus", true)}) {
            try {
                a.service.waitForText(p, deadline());
                fail(p.toString());
            } catch (BridgeException e) {
                assertEquals("invalid_args", e.code);
                assertTrue(e.outcome == null);
            }
        }
    }

    private static JSONObject step(String action, Object args) throws Exception {
        return new JSONObject().put("action", action).put("args", args);
    }

    private static JSONObject batch(Object... steps) throws Exception {
        JSONArray list = new JSONArray();
        for (Object step : steps) list.put(step);
        return new JSONObject().put("steps", list);
    }

    @Test
    public void batchRunsStepsAndReturnsLiteScreen() throws Exception {
        shop();
        JSONObject r = dispatch("batch", batch(step("tap_text", text("Open")),
                step("wait_for_text", text("Opened")), step("get_tree", new JSONObject().put("format", "lite"))));
        assertTrue(r.toString(), r.getBoolean("ok"));
        assertEquals(3, r.getInt("completed"));
        assertEquals("sent", r.getString("outcome"));
        JSONArray results = r.getJSONArray("results");
        assertEquals(3, results.length());
        assertEquals("tap_text", results.getJSONObject(0).getString("action"));
        assertEquals("wait_for_text", results.getJSONObject(1).getString("action"));
        assertEquals("get_tree", results.getJSONObject(2).getString("action"));
        assertFalse(results.getJSONObject(0).has("screen"));
        assertFalse(results.getJSONObject(1).has("screen"));
        assertTrue(results.getJSONObject(1).getBoolean("matched"));
        lite(results.getJSONObject(2), "Opened");
        lite(r, "Opened");
        assertEquals(1, clicks.get());
    }

    private void refused(JSONObject p) throws Exception {
        JSONObject r = dispatch("batch", p);
        assertEquals(p.toString(), "invalid_args", r.optString("error_code"));
        assertEquals("not_sent", r.optString("outcome"));
        assertEquals(0, clicks.get());
    }

    @Test
    public void batchRefusesBadStepsBeforeRunning() throws Exception {
        shop();
        JSONObject first = step("click", text("Open"));
        refused(new JSONObject());
        refused(batch());
        refused(batch(first, first, first, first, first, first, first, first, first));
        for (Object bad : new Object[]{
                step("batch", null), step("update", null), "click", new JSONObject(),
                step("key", new JSONObject().put("key", "paste")),
                step("key", new JSONObject().put("key", "select_all")),
                step("global_action", new JSONObject().put("action", "lock")),
                step("global_action", new JSONObject().put("action", "wake")),
                step("click", new JSONObject().put("target", new JSONObject().put("bogus", 1))),
                step("sleep", null), step("sleep", new JSONObject().put("ms", 2001)),
                step("click", text("Close").put("return_screenshot", true)),
                step("get_tree", null).put("foo", 1), step("get_tree", "oops"),
                step("wait_for_text", text("Done").put("timeout_ms", 10001)),
                step("tap_text", new JSONObject()), step("get_tree", new JSONObject().put("_caller_id", "x"))}) {
            refused(batch(first, bad));
        }
    }

    @Test
    public void batchStopsOnErrorByDefault() throws Exception {
        shop();
        JSONObject p = batch(step("tap_text", text("Missing")), step("click", text("Close")));
        JSONObject r = dispatch("batch", p);
        assertFalse(r.getBoolean("ok"));
        assertEquals(0, r.getInt("stopped_at"));
        assertEquals(1, r.getJSONArray("results").length());
        assertEquals("no_match", r.getJSONArray("results").getJSONObject(0).getString("error_code"));
        assertFalse(r.has("error_code"));
        assertEquals("not_sent", r.getString("outcome"));
        lite(r, "Pending");
        assertEquals(0, clicks.get());
        r = dispatch("batch", p.put("stop_on_error", false));
        assertFalse(r.getBoolean("ok"));
        assertEquals(0, r.getInt("stopped_at"));
        assertEquals(2, r.getJSONArray("results").length());
        assertFalse(r.has("error_code"));
        assertEquals("sent", r.getString("outcome"));
        assertEquals(1, clicks.get());
    }

    @Test
    public void batchGuardStopsRegardlessOfStopOnError() throws Exception {
        shop();
        openVault = true;
        JSONObject p = batch(step("click", text("Open").put("return_tree", false).put("settle", "none")),
                step("click", text("Close"))).put("stop_on_error", false);
        JSONObject r = dispatch("batch", p);
        assertFalse(r.toString(), r.getBoolean("ok"));
        assertEquals("blocked_app", r.getString("error_code"));
        assertEquals(1, r.getInt("stopped_at"));
        assertEquals("sent", r.getString("outcome"));
        assertFalse(r.has("screen"));
        assertEquals(1, clicks.get());
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        r = dispatch("batch", p);
        assertEquals("paused", r.getString("error_code"));
        assertEquals("not_sent", r.getString("outcome"));
        assertEquals(1, clicks.get());
    }

    @Test
    public void batchSleepAndDeadline() throws Exception {
        shop();
        JSONObject p = batch(step("sleep", new JSONObject().put("ms", 60))).put("return_screen", false);
        JSONObject r = dispatch("batch", p);
        assertTrue(r.toString(), r.getBoolean("ok"));
        assertFalse(r.has("screen"));
        assertTrue(r.getJSONArray("results").getJSONObject(0).getLong("slept_ms") >= 60);
        r = new RpcDispatcher(TestApp.app()).dispatch("batch", p, SystemClock.uptimeMillis() + 1000, "test", 0);
        assertEquals("deadline_exceeded", r.getString("error_code"));
        assertEquals("not_sent", r.getString("outcome"));
        assertFalse(r.has("screen"));
    }
}
