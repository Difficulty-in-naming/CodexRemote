package studio.minigames.codexremote;

import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.java_websocket.drafts.Draft_6455;
import org.json.JSONObject;

/** WebSocket is only a binary pipe. The existing pinned TLS socket authenticates the computer. */
final class Relay extends WebSocketClient {
    private final CountDownLatch ready=new CountDownLatch(1);
    private final Socket pipe;
    private volatile boolean paired;
    private volatile Exception failure;

    static SSLSocket open(JSONObject routes,String pin) throws Exception {
        String url=routes.getString("url"), ticket=routes.getString("ticket");
        if (!url.matches("wss://[a-zA-Z0-9.-]+") || !ticket.matches("[a-f0-9]{64}"))
            throw new IOException("无效的中继配置");
        Socket client=new Socket();
        Relay relay=null;
        try {
            try (ServerSocket local=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
                client.connect(local.getLocalSocketAddress(),2000);
                Socket pipe=local.accept();
                if (!pipe.getRemoteSocketAddress().equals(client.getLocalSocketAddress())) {
                    pipe.close();
                    throw new IOException("本地通道建立失败");
                }
                relay=new Relay(new URI(url+"/phone"),ticket,pipe);
            }
            relay.connect();
            if (!relay.ready.await(12,TimeUnit.SECONDS)) throw new SocketTimeoutException("中继响应超时");
            if (!relay.paired) throw new IOException("中继未就绪",relay.failure);
            new Thread(relay::upload,"RelayUpload").start();
            return Link.secure(client,pin,false);
        } catch (Exception e) {
            Link.close(client);
            if (relay!=null) relay.finish();
            throw e;
        }
    }

    private Relay(URI uri,String ticket,Socket pipe) {
        super(uri,new Draft_6455(Collections.emptyList(),65536),
                Collections.singletonMap("Authorization","Bearer "+ticket),8000);
        this.pipe=pipe;
        setConnectionLostTimeout(0);
    }

    private void upload() {
        try {
            byte[] bytes=new byte[32768];
            InputStream in=pipe.getInputStream();
            for (int n;(n=in.read(bytes))!=-1;) {
                send(java.util.Arrays.copyOf(bytes,n));
            }
        } catch (IOException | RuntimeException disconnected) {
            // Closing either half tears down this stream, never the other paired streams.
        } finally { finish(); }
    }

    private void finish() {
        Link.close(pipe);
        ready.countDown();
        close();
    }
    public void onOpen(ServerHandshake handshake) {}
    public void onMessage(String text) {
        if (paired || !"ready".equals(text)) { finish(); return; }
        paired=true;
        ready.countDown();
    }
    public void onMessage(ByteBuffer frame) {
        if (!paired) { finish(); return; }
        byte[] bytes=new byte[frame.remaining()];
        frame.get(bytes);
        try { pipe.getOutputStream().write(bytes); }
        catch (IOException e) { finish(); }
    }
    public void onClose(int code,String reason,boolean remote) {
        Link.close(pipe);
        ready.countDown();
    }
    public void onError(Exception e) { failure=e; finish(); }
}
