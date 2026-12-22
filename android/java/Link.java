package studio.minigames.codexremote;

import android.app.*;
import android.content.*;
import android.os.*;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.*;
import java.util.concurrent.*;
import javax.net.ssl.*;
import org.json.*;

public class Link extends Service {
    static final String PREF = "pairing";
    static final String PAIR = "CR1:(?:[0-9]{1,3}\\.){3}[0-9]{1,3}:47653:[A-Za-z0-9_-]{43}:[A-Za-z0-9_-]{43}";
    static volatile Link instance;
    static volatile Main screen;
    static volatile String visible = "";
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private NotificationManager notifications;
    private Alerts alerts;
    private SharedPreferences prefs;
    private volatile SSLSocket socket;
    private volatile String status = "正在连接电脑…";
    private volatile String catalog;
    private Thread worker;
    private String code;

    public IBinder onBind(Intent i) { return null; }

    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("watch","电脑连接",NotificationManager.IMPORTANCE_LOW));
        alerts = new Alerts(this);
        prefs = getSharedPreferences(PREF, 0);
        instance = this;
        startForeground(1, ongoing());
    }

    public int onStartCommand(Intent i, int flags, int startId) {
        String next = prefs.getString("code","");
        if ("disconnect".equals(i == null ? null : i.getAction()) || next.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!next.equals(code)) {
            shutdown();
            code = next;
            catalog = null;
            worker = new Thread(() -> run(next), "CodexLink");
            worker.start();
        }
        return START_STICKY;
    }

    private void shutdown() {
        if (worker != null) worker.interrupt();
        close(socket);
        socket = null;
    }

    public void onDestroy() {
        instance = null;
        shutdown();
        sender.shutdownNow();
        event("{\"type\":\"offline\",\"message\":\"连接已暂停\"}");
        super.onDestroy();
    }

    static void event(String json) {
        Main s = screen;
        if (s != null) s.event(json);
    }

    void attach() {
        if (catalog != null) event(catalog);
        if (socket == null) event("{\"type\":\"offline\",\"message\":" + JSONObject.quote(status) + "}");
    }

    private PendingIntent target(String id) {
        Intent intent = new Intent(this, Main.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!id.isEmpty()) intent.setData(android.net.Uri.parse(Main.THREAD+id));
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification ongoing() {
        PendingIntent pause = PendingIntent.getService(this, 0, new Intent(this, Link.class).setAction("disconnect"), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this,"watch").setContentTitle("Codex 远程").setContentText(status)
                .setSmallIcon(R.drawable.notice).setOngoing(true).setOnlyAlertOnce(true)
                .setContentIntent(target("")).addAction(new Notification.Action.Builder(null,"断开",pause).build()).build();
    }

    private void state(String value) {
        status = value;
        notifications.notify(1, ongoing());
        if (socket == null) event("{\"type\":\"offline\",\"message\":" + JSONObject.quote(value) + "}");
    }

    private void update(JSONObject msg) throws JSONException {
        JSONArray rows = msg.getJSONArray("rows");
        long since = prefs.getLong("sync", Long.MAX_VALUE);
        SharedPreferences.Editor edit = prefs.edit();
        for (int i=0; i<rows.length(); ++i) {
            JSONObject row = rows.getJSONObject(i);
            String id = row.getString("id"), turn = row.getString("turn");
            String before = prefs.getString("last:"+id, "");
            String now = turn + ":" + row.getString("status");
            if (now.equals(before)) continue;
            edit.putString("last:"+id, now);
            if (before.isEmpty() && row.optBoolean("unread") && !id.equals(visible)) {
                edit.putString("dot:"+id,turn);
            }
            if ("completed".equals(row.getString("status")) && !turn.isEmpty()
                    && (!before.isEmpty() || row.optLong("done") >= since)) {
                if (id.equals(visible)) {
                    if (alerts.enabled()) alerts.chime(this);
                    continue;
                }
                edit.putString("dot:"+id, turn);
                if (alerts.enabled()) notifications.notify(id,2,new Notification.Builder(this,alerts.channel())
                        .setContentTitle(row.getString("group")+" · 已完成")
                        .setContentText(row.getString("name")).setSmallIcon(R.drawable.notice)
                        .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
                        .setContentIntent(target(id)).build());
            }
        }
        edit.putLong("sync",msg.getLong("now")).apply();
        catalog = msg.toString();
        Main ui = screen;
        if (ui != null && ui.foreground) ui.event(catalog);
    }

    // Trust just the certificate pinned by the computer's QR code, before sending the pairing secret.
    private SSLSocket connect(String[] parts, boolean handover) throws Exception {
        byte[] expected = Base64.decode(parts[3], Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("Unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing certificate");
                chain[0].checkValidity();
                try {
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(expected, actual)) throw new CertificateException("Wrong computer");
                } catch (NoSuchAlgorithmException e) { throw new CertificateException(e); }
            }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null,new TrustManager[]{trust},null);
        SSLSocket s = (SSLSocket)tls.getSocketFactory().createSocket();
        try {
            s.connect(new InetSocketAddress(parts[1],handover ? 47654 : Integer.parseInt(parts[2])), handover ? 900 : 5000);
            s.setSoTimeout(handover ? 3000 : 20000);
            s.startHandshake();
            boolean release = getPackageName().equals("studio.minigames.codexremote");
            write(s, "{\"token\":"+JSONObject.quote(parts[4])+",\"release\":"+release+"}");
            return s;
        } catch (Exception ex) { close(s); throw ex; }
    }

    private static void close(Socket s) {
        if (s != null) try { s.close(); } catch (IOException ignored) {}
    }

    private static void write(Socket s, String text) throws IOException {
        s.getOutputStream().write((text+"\n").getBytes(StandardCharsets.UTF_8));
    }

    void request(String json) {
        SSLSocket dest = socket;
        sender.execute(() -> {
            try {
                if (dest == null || dest != socket) throw new IOException();
                write(dest,json);
            } catch (IOException e) {
                close(dest);
                event("{\"type\":\"error\",\"message\":\"连接断开，请先核对聊天记录。\"}");
            }
        });
    }

    private void run(String pair) {
        int retry = 1;
        String[] parts=pair.split(":");
        while (!Thread.currentThread().isInterrupted()) {
            SSLSocket s = null;
            try {
                s = connect(parts,false);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String first = in.readLine();
                if (first == null) throw new EOFException();
                if (Thread.currentThread().isInterrupted()) return;
                JSONObject initial = new JSONObject(first);
                if (!"list".equals(initial.optString("type"))) throw new SSLHandshakeException("Pairing rejected");
                // Only a paired legacy host needs the temporary upgrade listener.
                if (!initial.optBoolean("modelPicker")) {
                    SSLSocket upgrade = null;
                    try {
                        upgrade = connect(parts,true);
                        BufferedReader next = new BufferedReader(new InputStreamReader(upgrade.getInputStream(), StandardCharsets.UTF_8));
                        String hello = next.readLine();
                        if (hello != null) {
                            JSONObject catalog = new JSONObject(hello);
                            if ("list".equals(catalog.optString("type")) && catalog.optBoolean("modelPicker")) {
                                close(s);
                                s = upgrade;
                                upgrade = null;
                                in = next;
                                initial = catalog;
                            }
                        }
                    } catch (IOException | JSONException unavailable) {
                        // Keep the authenticated original connection until the upgrade is ready.
                    } finally { close(upgrade); }
                    if (Thread.currentThread().isInterrupted()) return;
                }
                s.setSoTimeout(100000);
                socket = s;
                retry = 1;
                state("已连接电脑");
                update(initial);
                for (String raw; (raw = in.readLine()) != null;) {
                    if (Thread.currentThread().isInterrupted()) return;
                    JSONObject msg = new JSONObject(raw);
                    String type = msg.optString("type");
                    Main ui = screen;
                    if ("list".equals(type)) update(msg);
                    else if ("update".equals(type) && msg.has("apk")) {
                        if (ui != null) ui.receivedApk(msg.optString("version"),msg.optString("apk"));
                    }
                    else if (ui != null && !"ping".equals(type) && (ui.foreground ||
                            "sent".equals(type) || "withdrawn".equals(type) || "steered".equals(type)
                            || "document".equals(type) || "error".equals(type))) ui.event(raw);
                }
            } catch (SSLHandshakeException e) {
                if (!Thread.currentThread().isInterrupted()) state("配对码已失效，请重新扫码");
                return;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) return;
            } finally {
                if (socket == s) socket = null;
                close(s);
            }
            if (Thread.currentThread().isInterrupted()) return;
            state("电脑未连接，正在重试…");
            try { Thread.sleep(retry * 1000L); } catch (InterruptedException ex) { return; }
            retry = Math.min(24, retry*2);
        }
    }
}
