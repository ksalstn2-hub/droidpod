package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * The lite tree (format "lite") and the one-shot tap_text action: how much a
 * lite tree saves, what it never shows, and when a tap is refused or waited on.
 */
@RunWith(RobolectricTestRunner.class)
public class LiteAndTapTextTest {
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

    /** 206 nodes: 50 list rows of three views under a scroll list, a heading, a password box and a wrapper button. */
    private static Node listScreen() {
        Node list = Node.of(SHOP, "androidx.recyclerview.widget.RecyclerView", 0, 40, 320, 440)
                .scroll().id(SHOP + ":id/list");
        for (int i = 0; i < 50; i++) {
            int top = 40 + i * 8;
            Node row = view("LinearLayout", 0, top, 320, top + 8).id(SHOP + ":id/row");
            row.add(view("TextView", 4, top, 200, top + 8).text("Item " + i).id(SHOP + ":id/title"),
                    view("TextView", 4, top, 200, top + 8).text("Detail line " + i).id(SHOP + ":id/summary"),
                    view("Button", 220, top, 310, top + 8).click().text("Open").id(SHOP + ":id/open"));
            list.add(row);
        }
        Node footer = view("FrameLayout", 0, 440, 320, 470).click().id(SHOP + ":id/footer").add(
                view("Button", 16, 444, 140, 468).click().text("Checkout"));
        return view("FrameLayout", 0, 0, 320, 470).add(
                view("TextView", 16, 8, 200, 32).text("Today"),
                list,
                view("EditText", 0, 400, 320, 430).edit().password().text("hunter2").id(SHOP + ":id/password"),
                footer);
    }

    private static int bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }

    @Test
    public void liteCompressesAndNeverShowsSecrets() throws Exception {
        A11y a = new A11y();
        a.app("Shop", listScreen());

        JSONObject compact = a.service.captureScreen(new JSONObject("{\"max_nodes\":300}"));
        JSONObject lite = a.service.captureScreen(new JSONObject("{\"format\":\"lite\",\"max_nodes\":300}"));
        assertEquals("compact", compact.getString("format"));
        assertEquals("lite", lite.getString("format"));
        String compactTree = compact.getString("tree");
        String liteTree = lite.getString("tree");
        int compactBytes = bytes(compactTree);
        int liteBytes = bytes(liteTree);
        String sizeNote = "lite " + liteBytes + "B vs compact " + compactBytes + "B";
        assertTrue(sizeNote, liteBytes * 100 <= compactBytes * 70);

        String[] compactLines = compactTree.split("\n");
        String[] liteLines = liteTree.split("\n");
        assertTrue("fewer lines: lite " + liteLines.length + " vs compact " + compactLines.length,
                liteLines.length < compactLines.length);
        assertTrue("node_count stays the number of listed nodes", lite.getInt("node_count") == liteLines.length);
        boolean sawBareItem = false, sawBareToday = false;
        for (String line : liteLines) {
            if ("\"Item 0\"".equals(line)) sawBareItem = true;
            if ("\"Today\"".equals(line)) sawBareToday = true;
        }
        assertTrue("a static text node is its text alone", sawBareItem && sawBareToday);
        assertFalse("lite has no rectangle bounds", liteTree.matches("(?s).*\\[\\d+,-?\\d+,-?\\d+,-?\\d+\\].*"));
        assertTrue("a labelled button keeps its centre and click flag", liteTree.contains("\"Checkout\" ("));
        assertFalse("the password text is never read", liteTree.contains("hunter2"));
        assertTrue("the password field says only that it is filled", liteTree.contains("pw:filled"));
        assertFalse("an unlabelled wrapper with an id is folded away", liteTree.contains("#footer"));
        JSONObject liteOnly = a.service.captureScreen(
                new JSONObject("{\"format\":\"lite\",\"only_interactive\":false,\"max_nodes\":300}"));
        assertTrue(liteOnly.getString("tree").length() >= liteTree.length());

        // A protected app hides its text in lite exactly as in compact.
        a.clear();
        a.app("Vault", Node.of(VAULT, "android.widget.FrameLayout", 0, 0, 320, 470).add(
                Node.of(VAULT, "android.widget.TextView", 0, 0, 320, 40).text("Master password")));
        JSONObject blocked = a.service.captureScreen(new JSONObject("{\"format\":\"lite\"}"));
        assertFalse(blocked.getString("tree").contains("Master password"));
        assertEquals("blocked_app", blocked.getString("error"));
    }

    @Test
    public void getTreeAcceptsLiteOnly() throws Exception {
        A11y a = new A11y();
        a.app("Shop", listScreen());
        JSONObject out = a.service.getTree(new JSONObject("{\"format\":\"lite\"}"));
        assertEquals("lite", out.getJSONObject("screen").getString("format"));
        assertEquals("compact", a.service.getTree(new JSONObject("{}")).getJSONObject("screen").getString("format"));
        try {
            a.service.getTree(new JSONObject("{\"format\":\"xml\"}"));
            fail("an unknown format must be refused");
        } catch (BridgeException e) {
            assertEquals("invalid_args", e.code);
        }
    }

    private static Node cart() {
        Node shop = view("FrameLayout", 0, 0, 320, 470);
        shop.add(view("TextView", 0, 0, 320, 20).text("Cart"));
        shop.add(view("Button", 220, 40, 310, 80).click().text("Remove").id(SHOP + ":id/remove"));
        shop.add(view("Button", 220, 100, 310, 140).click().text("Remove").id(SHOP + ":id/remove"));
        shop.add(view("Button", 220, 160, 310, 200).click().text("Pay").disable().id(SHOP + ":id/pay"));
        shop.add(view("Button", 220, 220, 310, 260).click().text("Close").id(SHOP + ":id/close"));
        return shop;
    }

    @Test
    public void tapTextRefusesZeroAmbiguousAndDisabled() throws Exception {
        A11y a = new A11y();
        Node root = cart();
        AtomicInteger clicks = new AtomicInteger();
        // Every clickable button counts its taps; record which label was tapped.
        AtomicReference<String> last = new AtomicReference<>("");
        // Listen on the buttons themselves: getChild() hands out a fresh copy, whose
        // listener the copy taken during the service's own walk would not have.
        for (Node child : root.children()) {
            if (child.info.isClickable()) {
                shadowOf(child.info).setOnPerformActionListener((action, args) -> {
                    clicks.incrementAndGet();
                    last.set(String.valueOf(child.info.getText()));
                    return true;
                });
            }
        }
        a.app("Shop", root);
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());
        long deadline = SystemClock.uptimeMillis() + 5000;

        JSONObject none = rpc.dispatch("tap_text", new JSONObject("{\"text\":\"Nope\"}"), deadline, "test", 0);
        assertEquals("no_match", none.optString("error_code"));
        assertEquals(BridgeException.NOT_SENT, none.optString("outcome"));
        assertEquals("lite", none.getJSONObject("screen").getString("format"));

        JSONObject two = rpc.dispatch("tap_text", new JSONObject("{\"text\":\"Remove\"}"), deadline, "test", 0);
        assertEquals("ambiguous_selector", two.optString("error_code"));
        assertEquals(BridgeException.NOT_SENT, two.optString("outcome"));
        JSONArray candidates = two.getJSONArray("candidates");
        assertEquals(2, candidates.length());
        assertEquals("lite", two.getJSONObject("screen").getString("format"));
        assertEquals("nothing is tapped when the target is ambiguous", 0, clicks.get());

        JSONObject exactNone = rpc.dispatch("tap_text", new JSONObject("{\"text\":\"Remov\",\"exact\":true}"), deadline, "test", 0);
        assertEquals("no_match", exactNone.optString("error_code"));
        assertEquals(0, clicks.get());

        JSONObject disabled = rpc.dispatch("tap_text", new JSONObject("{\"text\":\"Pay\"}"), deadline, "test", 0);
        assertEquals("node_disabled", disabled.optString("error_code"));
        assertEquals(BridgeException.NOT_SENT, disabled.optString("outcome"));
        assertEquals(0, clicks.get());

        JSONObject picked = rpc.dispatch("tap_text",
                new JSONObject("{\"text\":\"Remove\",\"index\":1,\"timeout_ms\":80}"), deadline, "test", 0);
        assertEquals(picked.toString(), BridgeException.SENT, picked.optString("outcome"));
        assertEquals(1, clicks.get());
        assertEquals("Remove", last.get());
        assertEquals("lite", picked.getJSONObject("screen").getString("format"));
        assertEquals(100, picked.getJSONObject("tapped").getJSONArray("bounds").getInt(1));
        assertEquals(false, picked.getBoolean("changed"));
        assertTrue("waited for the timeout when nothing changed", picked.getInt("waited_ms") >= 60);
    }

    @Test
    public void tapTextWaitsForTheChangeAndReturnsTheLiteTree() throws Exception {
        A11y a = new A11y();
        Node status = view("TextView", 0, 0, 320, 30).text("Closed").id(SHOP + ":id/status");
        AtomicInteger clicks = new AtomicInteger();
        Node open = view("Button", 0, 40, 160, 80).click().text("Open").id(SHOP + ":id/open");
        shadowOf(open.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            status.info.setText("Opened");
            return true;
        });
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(status, open));

        JSONObject out = a.service.tapText(new JSONObject("{\"text\":\"Open\",\"timeout_ms\":1500}"),
                SystemClock.uptimeMillis() + 5000);
        assertEquals(BridgeException.SENT, out.getString("outcome"));
        assertEquals(1, clicks.get());
        assertTrue("the tap's own event is not mistaken for a change, the new text is", out.getBoolean("changed"));
        assertTrue(out.getString("waited_ms") + "ms", out.getInt("waited_ms") < 1500);
        assertEquals("lite", out.getJSONObject("screen").getString("format"));
        assertTrue(out.getJSONObject("screen").getString("tree").contains("Opened"));
        assertEquals("Open", out.getJSONObject("tapped").getString("text"));
        assertEquals("accessibility_action", out.getString("method"));
    }

    @Test
    public void tapTextRefusesWhilePaused() throws Exception {
        A11y a = new A11y();
        AtomicInteger clicks = new AtomicInteger();
        Node open = view("Button", 0, 40, 160, 80).click().text("Open");
        shadowOf(open.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            return true;
        });
        a.app("Shop", view("FrameLayout", 0, 0, 320, 470).add(open));
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        try {
            a.service.tapText(new JSONObject("{\"text\":\"Open\"}"), SystemClock.uptimeMillis() + 5000);
            fail("tap_text must refuse while paused");
        } catch (BridgeException e) {
            assertEquals("paused", e.code);
            assertEquals(BridgeException.NOT_SENT, e.outcome);
        }
        assertEquals(0, clicks.get());
    }
}
