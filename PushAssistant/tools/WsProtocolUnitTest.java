import com.jrafina.pushassistant.net.WsClient;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class WsProtocolUnitTest {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        final String expected = "你好-大文本-" + repeat('x', 70000);
        final String expectedFrag = "{\"type\":\"message\",\"body\":\"分片测试✅\"}";
        final CountDownLatch textLatch = new CountDownLatch(1);
        final CountDownLatch pongLatch = new CountDownLatch(1);
        final CountDownLatch closeLatch = new CountDownLatch(1);
        final AtomicReference<String> gotText = new AtomicReference<String>();
        final AtomicReference<String> gotPong = new AtomicReference<String>();
        final AtomicReference<String> err = new AtomicReference<String>();
        final AtomicReference<Integer> closeCode = new AtomicReference<Integer>();

        WsClient c = new WsClient(new URI("ws://127.0.0.1:" + port + "/ws"), new HashMap<String, String>(), 5000, new WsClient.Listener() {
            @Override public void onOpen(WsClient client) {
                if (!client.sendText(expected)) err.set("sendText returned false");
            }
            @Override public void onText(WsClient client, String text) {
                gotText.set(text);
                textLatch.countDown();
                client.sendPing("client-ping-payload".getBytes(StandardCharsets.UTF_8));
            }
            @Override public void onPong(WsClient client, String payload) {
                gotPong.set(payload);
                pongLatch.countDown();
            }
            @Override public void onClosed(WsClient client, int code, String reason, Throwable error) {
                closeCode.set(code);
                if (error != null) err.set(error.toString());
                closeLatch.countDown();
            }
        });
        c.start();
        if (!textLatch.await(10, TimeUnit.SECONDS)) throw new AssertionError("fragmented text timeout: " + err.get());
        if (!expectedFrag.equals(gotText.get())) throw new AssertionError("fragmented text mismatch: " + gotText.get());
        if (!pongLatch.await(10, TimeUnit.SECONDS) || !"client-ping-payload".equals(gotPong.get())) {
            throw new AssertionError("pong mismatch: " + gotPong.get() + " err=" + err.get());
        }
        if (!closeLatch.await(10, TimeUnit.SECONDS)) throw new AssertionError("close timeout: " + err.get());
        if (closeCode.get() == null || closeCode.get() != 1000 || err.get() != null) {
            throw new AssertionError("unexpected close: code=" + closeCode.get() + " err=" + err.get());
        }
        System.out.println("JAVA_PROTOCOL_UNIT_PASS bytesSent=" + expected.getBytes(StandardCharsets.UTF_8).length);
    }

    private static String repeat(char ch, int n) {
        char[] a = new char[n];
        java.util.Arrays.fill(a, ch);
        return new String(a);
    }
}
