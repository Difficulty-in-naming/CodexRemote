package studio.minigames.codexremote;

import android.app.*;
import android.content.*;
import android.os.*;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.LinkProperties;
import android.net.RouteInfo;
import android.net.NetworkCapabilities;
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
    private static final int USB_PORT=47655;
    static volatile Link instance;
    static volatile Main screen;
    static volatile String visible = "";
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private NotificationManager notifications;
    private Alerts alerts;
    private SharedPreferences prefs;
    private volatile SSLSocket socket;
    private volatile String status = "正在连接电脑…";
    private volatile JSONObject catalog;
    private volatile boolean compact;
    private final Object reconnect = new Object();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable syncTimeout = () -> close(socket);
    private volatile Thread worker;
    private volatile String code;
    private final ExecutorService dialer=Executors.newCachedThreadPool();
    private volatile JSONObject routes=new JSONObject();
    private volatile String path="";
    private volatile long lastSend;
    private Network network;
    private SSLSocket preferred;
    private volatile SSLSocket punched;
    private long nextPunch;
    private String proven="";
    private long lastUpgrade;
    private int successes;
    private boolean arrival;
    private final ConnectivityManager.NetworkCallback changes=new ConnectivityManager.NetworkCallback(){
        public void onAvailable(Network active) {
            if (network!=null && !active.equals(network) && !usb(socket)) {
                if (relayed(socket) && wifi()) probeSoon(true);
                else close(socket);
            }
            network=active;
            synchronized (reconnect) { reconnect.notifyAll(); }
        }
        public void onLost(Network lost) {
            if (lost.equals(network) && !usb(socket)) close(socket);
        }
    };
    private final Runnable checkDirect=this::probe;
    private final Runnable expireIdle=()->{ if (!foreground() && relayed(socket) && !alerts.enabled()) close(socket); };

    private volatile String directError="-",relayError="-",sessionError="-";

    // Report the failed stage, never addresses, credentials or chat contents.
    protected void dump(FileDescriptor fd,PrintWriter out,String[] args) {
        out.println("CodexLink connected="+(socket!=null)+" route="+path+" hasRelay="+routes.has("url")
                +" direct="+directError+" relay="+relayError+" session="+sessionError);
    }

    private static String failure(Throwable e) {
        String reason=e.getClass().getSimpleName();
        for (int i=0;i<5 && e.getCause()!=null;i++) {
            e=e.getCause();
            reason+="/"+e.getClass().getSimpleName();
        }
        if (e instanceof android.system.ErrnoException) reason+=":"+((android.system.ErrnoException)e).errno;
        return reason;
    }

    String routeStatus() {
        if (socket==null) return "未连接";
        return path+(routes.has("url") && !relayed(socket)?" · 已配置中继":"");
    }
    static boolean usb(Socket s) {
        return s!=null && s.getPort()==USB_PORT && s.getInetAddress().isLoopbackAddress();
    }
    private static boolean relayed(Socket s) {
        InetAddress peer=s==null?null:s.getInetAddress();
        return peer!=null && peer.isLoopbackAddress() && !usb(s);
    }
    private SSLSocket tryUsb(String pin) {
        try { return tls(this,"127.0.0.1",USB_PORT,pin,true); }
        catch (Exception unavailable) { return null; }
    }
    private boolean wifi() {
        ConnectivityManager cm=getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps=cm.getNetworkCapabilities(cm.getActiveNetwork());
        return caps!=null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
    }
    private void probeSoon(boolean changed) {
        handler.removeCallbacks(checkDirect);
        successes=0;
        proven="";
        arrival=changed;
        if (relayed(socket) && foreground()) {
            long cooldown=lastUpgrade==0?0:60000-(SystemClock.elapsedRealtime()-lastUpgrade);
            handler.postDelayed(checkDirect,Math.max(cooldown,changed?300:15000));
        }
    }

    private void probe() {
        SSLSocket current=socket;
        if (!relayed(current) || !foreground()) return;
        String[] pair=code.split(":");
        dialer.execute(()->{
            for (String addr:addresses(pair)) {
                try {
                    SSLSocket test=tls(this,addr,47653,pair[3],true);
                    handler.post(()->consider(current,test,addr));
                    return;
                } catch (Exception unavailable) { /* Try the next paired private address. */ }
            }
            handler.post(()->{
                if (socket!=current) return;
                probeSoon(false);
                if ("tcp1".equals(routes.optString("p2p")) && SystemClock.elapsedRealtime()>=nextPunch)
                    handler.postDelayed(()->probePeer(current,pair[3]),2600);
            });
        });
    }

    private SSLSocket punch(SSLSocket current,String pin) throws Exception {
        String nonce=java.util.UUID.randomUUID().toString().replace("-","");
        JSONObject route=routes;
        sender.execute(()->{
            if (current!=socket || current.isClosed()) return;
            try {
                write(current,Views.obj("op","punch","nonce",nonce).toString());
            } catch (IOException lost) {
                close(current);
            }
        });
        return Punch.open(route,pin,nonce);
    }

    private void probePeer(SSLSocket current,String pin) {
        if (socket!=current || !foreground() || current.isClosed() || SystemClock.elapsedRealtime()<nextPunch) return;
        nextPunch=SystemClock.elapsedRealtime()+60000;
        dialer.execute(()->{
            SSLSocket candidate;
            try {
                candidate=punch(current,pin);
            } catch (Exception unavailable) {
                return;
            }
            synchronized (reconnect) {
                long now=SystemClock.elapsedRealtime();
                if (socket==current && foreground() && !current.isClosed() && preferred==null && now-lastSend>2500) {
                    punched=candidate;
                    preferred=candidate;
                    lastUpgrade=now;
                    close(current);
                    return;
                }
            }
            close(candidate);
        });
    }

    private void consider(SSLSocket current,SSLSocket test,String addr) {
        if (socket!=current || !foreground() || current.isClosed()) { close(test); return; }
        successes=addr.equals(proven)?successes+1:1;
        proven=addr;
        handler.removeCallbacks(checkDirect);
        long now=SystemClock.elapsedRealtime();
        if (successes>=(arrival?2:3) && now-lastSend>2500) {
            synchronized (reconnect) {
                if (socket==current) {
                    lastUpgrade=now;
                    preferred=test;
                    close(current);
                    return;
                }
            }
        }
        close(test);
        handler.postDelayed(checkDirect,arrival?3000:5000);
    }

    public IBinder onBind(Intent i) { return null; }

    public void onCreate() {
        super.onCreate();
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel("watch","电脑连接",NotificationManager.IMPORTANCE_LOW));
        alerts = new Alerts(this);
        instance = this;
        startForeground(1, ongoing());
        getSystemService(ConnectivityManager.class).registerDefaultNetworkCallback(changes,handler);
    }

    public int onStartCommand(Intent i, int flags, int startId) {
        SharedPreferences selected=new Computers(this).current();
        String next = selected.getString("code","");
        if ("disconnect".equals(i == null ? null : i.getAction()) || next.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!next.equals(code)) {
            shutdown();
            prefs=selected;
            code = next;
            try { routes=new JSONObject(prefs.getString("routes:"+next.split(":")[3],"{}")); }
            catch (JSONException invalid) { routes=new JSONObject(); }
            catalog = null;
            worker = new Thread(() -> run(next), "CodexLink");
            worker.start();
        }
        return START_STICKY;
    }

    void shutdown() {
        handler.removeCallbacks(syncTimeout);
        handler.removeCallbacks(checkDirect);
        handler.removeCallbacks(expireIdle);
        synchronized (reconnect) {
            if (worker != null) worker.interrupt();
            worker=null;
            code=null;
            close(preferred);
            preferred=null;
            punched=null;
            nextPunch=0;
            close(socket);
            socket=null;
            catalog=null;
            status="正在连接电脑…";
            path="";
            lastUpgrade=0;
        }
    }

    public void onDestroy() {
        instance = null;
        shutdown();
        getSystemService(ConnectivityManager.class).unregisterNetworkCallback(changes);
        dialer.shutdownNow();
        sender.shutdownNow();
        event("{\"type\":\"offline\",\"message\":\"连接已暂停\"}");
        super.onDestroy();
    }

    static void event(String json) {
        Main s = screen;
        if (s != null) s.event(json);
    }

    private static boolean foreground() {
        Main ui = screen;
        return ui != null && ui.foreground;
    }

    void attach() {
        if (code==null) return;
        handler.removeCallbacks(expireIdle);
        probeSoon(false);
        synchronized (reconnect) { reconnect.notifyAll(); }
        if (socket != null && compact) {
            // A sleeping Wi-Fi/VPN connection can be stale well before the read timeout.
            handler.removeCallbacks(syncTimeout);
            handler.postDelayed(syncTimeout, 15000);
            event("{\"type\":\"ready\"}");
        } else {
            Main ui = screen;
            if (catalog != null && ui != null) ui.event(catalog);
            if (socket == null) event("{\"type\":\"offline\",\"message\":" + JSONObject.quote(status) + "}");
        }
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

    private void notifyChat(JSONObject row, String suffix) throws JSONException {
        if (!alerts.enabled()) return;
        String id = row.getString("id");
        notifications.notify(id, 2, new Notification.Builder(this, alerts.channel())
                .setContentTitle(row.getString("group") + " · " + suffix)
                .setContentText(row.getString("name")).setSmallIcon(R.drawable.notice)
                .setVisibility(Notification.VISIBILITY_PRIVATE).setAutoCancel(true)
                .setContentIntent(target(id)).build());
    }

    private void approval(JSONObject msg) throws JSONException {
        String id = msg.getString("id"), key = msg.getString("turn") + ":" + msg.getString("key");
        if (key.equals(prefs.getString("approval:"+id, ""))) return;
        prefs.edit().putString("approval:"+id, key).apply();
        if (!id.equals(visible)) notifyChat(msg, "等待授权");
    }

    private void updateRow(JSONObject row, SharedPreferences.Editor edit, long since, boolean event) throws JSONException {
        String id = row.getString("id"), turn = row.getString("turn");
        String before = prefs.getString("last:"+id, "");
        String state = event ? "completed" : row.getString("status");
        String now = turn + ":" + state;
        // A desktop read changes neither the turn nor the task status.
        boolean read = row.optBoolean("desktopRead");
        if (read && turn.equals(prefs.getString("dot:"+id, null))) edit.remove("dot:"+id);
        if (now.equals(before)) return;
        edit.putString("last:"+id, now);
        if (prefs.contains("approval:"+id)) {
            edit.remove("approval:"+id);
            notifications.cancel(id, 2);
        }
        boolean open = id.equals(visible);
        boolean done = "completed".equals(state) && !turn.isEmpty()
                && (event || !before.isEmpty() || row.optLong("done") >= since);
        if (!open && !read && (done || (before.isEmpty() && row.optBoolean("unread"))))
            edit.putString("dot:"+id, turn);
        if (!done || !row.optBoolean("mobileStarted")) return;
        if (!open) notifyChat(row, "已完成");
        else if (alerts.enabled()) alerts.chime(this);
    }

    private void update(JSONObject msg) throws JSONException {
        SharedPreferences.Editor edit = prefs.edit();
        if ("completed".equals(msg.getString("type"))) {
            updateRow(msg, edit, 0, true);
            edit.apply();
            return;
        }
        if ("list".equals(msg.getString("type"))) handler.removeCallbacks(syncTimeout);
        JSONArray rows = msg.getJSONArray("rows");
        long since = prefs.getLong("sync", Long.MAX_VALUE);
        for (int i=0; i<rows.length(); ++i) updateRow(rows.getJSONObject(i), edit, since, false);
        edit.putLong("sync",msg.getLong("now")).apply();
        if (!compact) catalog = msg;
        Main ui = screen;
        if (ui != null && ui.foreground) ui.event(msg);
    }

    // A VPN may also advertise TRANSPORT_WIFI. Only select a real, directly attached Wi-Fi subnet.
    private static Socket directSocket(Context context,InetAddress peer) throws IOException {
        ConnectivityManager cm=context.getSystemService(ConnectivityManager.class);
        NetworkCapabilities active=cm.getNetworkCapabilities(cm.getActiveNetwork());
        if (active!=null && active.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && peer.isSiteLocalAddress()) {
            for (Network network:cm.getAllNetworks()) {
                NetworkCapabilities caps=cm.getNetworkCapabilities(network);
                if (caps==null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                        || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) continue;
                LinkProperties links=cm.getLinkProperties(network);
                if (links==null) continue;
                for (RouteInfo route:links.getRoutes()) {
                    if (!route.isDefaultRoute() && !route.hasGateway() && route.matches(peer))
                        return network.getSocketFactory().createSocket();
                }
            }
        }
        return new Socket();
    }

    // The first IP request has no credentials. It must verify the peer on both screens before saving a pin.
    static SSLSocket tls(Context context,String ip,int port,String pin,boolean handover) throws Exception {
        InetSocketAddress target=new InetSocketAddress(ip,port);
        if (target.isUnresolved()) throw new UnknownHostException();
        Socket raw=directSocket(context,target.getAddress());
        try {
            raw.connect(target,handover?1200:5000);
            return secure(raw,pin,handover);
        } catch (Exception ex) { close(raw); throw ex; }
    }

    static SSLSocket secure(Socket raw,String pin,boolean quick) throws Exception {
        byte[] expected = pin==null?null:Base64.decode(pin, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                throw new CertificateException("Unsupported");
            }
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing certificate");
                chain[0].checkValidity();
                if (expected==null) return;
                try {
                    byte[] actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    if (!MessageDigest.isEqual(expected, actual)) throw new CertificateException("Wrong computer");
                } catch (NoSuchAlgorithmException e) { throw new CertificateException(e); }
            }
        };
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(null,new TrustManager[]{trust},null);
        SSLSocket s=(SSLSocket)tls.getSocketFactory().createSocket(raw,raw.getInetAddress().getHostAddress(),raw.getPort(),true);
        try {
            s.setSoTimeout(quick ? 3000 : 20000);
            s.startHandshake();
            return s;
        } catch (Exception ex) { close(s); throw ex; }
    }

    private java.util.Set<String> addresses(String[] parts) {
        java.util.Set<String> ips=new java.util.LinkedHashSet<>();
        ips.add(parts[1]);
        JSONArray learned=routes.optJSONArray("direct");
        for (int i=0;learned!=null && i<learned.length() && i<2;i++) {
            String ip=learned.optString(i);
            if (IpPairing.valid(ip)) ips.add(ip);
        }
        return ips;
    }

    private SSLSocket fastest(String[] pair) throws Exception {
        synchronized (reconnect) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            if (preferred!=null) {
                SSLSocket s=preferred;
                preferred=null;
                s.setSoTimeout(20000);
                return s;
            }
        }
        SSLSocket wired=tryUsb(pair[3]);
        if (wired!=null) return wired;
        JSONObject route=routes;
        java.util.Set<String> ips=addresses(pair);
        boolean cloud=route.has("url");
        if (!cloud && ips.size()==1) {
            try { return tls(this,pair[1],47653,pair[3],false); }
            catch (Exception e) { directError=failure(e); throw e; }
        }
        CompletableFuture<SSLSocket> winner=new CompletableFuture<>();
        CountDownLatch failed=new CountDownLatch(ips.size());
        boolean relayFirst=cloud && route.optBoolean("relayFirst");
        CountDownLatch fallback=new CountDownLatch(relayFirst?1:0);
        for (String ip:ips) dialer.execute(()->{
            try {
                fallback.await(2500,TimeUnit.MILLISECONDS);
                if (winner.isDone()) return;
                SSLSocket s=tls(this,ip,47653,pair[3],false);
                if (!winner.complete(s)) close(s);
            } catch (Exception e) {
                directError=failure(e);
                failed.countDown();
                if (failed.getCount()==0 && !cloud) winner.completeExceptionally(e);
            }
        });
        if (cloud) {
            boolean preferDirect=!relayFirst && wifi();
            dialer.execute(()->{
                try {
                    if (preferDirect) failed.await(2500,TimeUnit.MILLISECONDS);
                    if (winner.isDone()) return;
                    SSLSocket s=Relay.open(route,pair[3]);
                    if (!winner.complete(s)) close(s);
                } catch (Exception unavailable) {
                    fallback.countDown();
                    relayError=failure(unavailable);
                    try { failed.await(6,TimeUnit.SECONDS); }
                    catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
                    winner.completeExceptionally(unavailable);
                }
            });
        }
        try { return winner.get(19,TimeUnit.SECONDS); }
        finally { winner.cancel(false); }
    }

    private SSLSocket connect(String[] parts, boolean handover, JSONObject request) throws Exception {
        SSLSocket s;
        SSLSocket current=socket;
        if (handover) s=tls(this,parts[1],47654,parts[3],true);
        else if (request==null || current==null || usb(current) || current.getPort()==47654) s=fastest(parts);
        else {
            // A cable can be connected after the chat was opened.
            s="play".equals(request.optString("op")) ? tryUsb(parts[3]) : null;
            if (s==null && current==punched) {
                try {
                    s=punch(current,parts[3]);
                } catch (Exception unavailable) {
                    s=Relay.open(routes,parts[3]);
                }
            }
            if (s==null) s=relayed(current) ? Relay.open(routes,parts[3])
                    : tls(this,current.getInetAddress().getHostAddress(),47653,parts[3],false);
        }
        try {
            if (request != null) {
                s.setSoTimeout(30000);
                request.put("token",parts[4]);
                write(s,request.toString());
                return s;
            }
            boolean release = getPackageName().equals("studio.minigames.codexremote");
            long since = foreground() ? 0 : prefs.getLong("sync", Long.MAX_VALUE);
            write(s, "{\"token\":"+JSONObject.quote(parts[4])+",\"release\":"+release+
                     ",\"compact\":true,\"media\":true,\"inlineMedia\":true,\"questions\":true,\"routes\":true,\"since\":"+since+"}");
            return s;
        } catch (Exception ex) { close(s); throw ex; }
    }

    private volatile boolean playHost;

    SSLSocket media(String id, String key, boolean preview) throws Exception {
        return auxiliary(Views.obj("op","media","id",id,"key",key,"preview",preview));
    }

    SSLSocket auxiliary(JSONObject request) throws Exception {
        SSLSocket session = socket;
        if (session==null || !foreground()) throw new IOException("已离线");
        String[] pair = code.split(":");
        if (session.getPort()==47654 || ("play".equals(request.optString("op")) && !relayed(session) && !playHost)) {
            try { return connect(pair,true,request); }
            catch (ConnectException | SocketTimeoutException unavailable) { /* The new host reclaimed its normal listener. */ }
        }
        return connect(pair,false,request);
    }

    static void close(Socket s) {
        if (s==null || s.isClosed()) return;
        // Closing TLS can send close_notify, which Android forbids on the UI thread.
        if (Looper.myLooper()==Looper.getMainLooper()) {
            new Thread(()->close(s),"CloseLink").start();
            return;
        }
        try { s.close(); } catch (IOException ignored) {}
    }

    static void write(Socket s, String text) throws IOException {
        s.getOutputStream().write((text+"\n").getBytes(StandardCharsets.UTF_8));
    }

    void pauseDetails() {
        handler.removeCallbacks(checkDirect);
        handler.removeCallbacks(expireIdle);
        if (relayed(socket)) handler.postDelayed(expireIdle,30000);
        handler.removeCallbacks(syncTimeout);
        if (socket != null) request("{\"op\":\"open\",\"id\":\"\",\"suspend\":true}");
    }

    void request(String json) {
        lastSend=SystemClock.elapsedRealtime();
        SSLSocket dest = socket;
        Thread owner=worker;
        sender.execute(() -> {
            try {
                if (dest == null || dest != socket) throw new IOException();
                write(dest,json);
            } catch (IOException e) {
                close(dest);
                if (owner==worker) event("{\"type\":\"error\",\"message\":\"连接断开，请先核对聊天记录。\"}");
            }
        });
    }

    private static final class PairRejected extends IOException {}

    private void run(String pair) {
        int retry = 1;
        String[] parts=pair.split(":");
        while (!Thread.currentThread().isInterrupted()) {
            SSLSocket s = null;
            try {
                synchronized (reconnect) {
                    while (!foreground() && !alerts.enabled() && routes.has("url")) reconnect.wait();
                }
                s = connect(parts,false,null);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String first = in.readLine();
                if (first == null) throw new EOFException();
                if (Thread.currentThread().isInterrupted()) return;
                JSONObject initial = new JSONObject(first);
                if (!"list".equals(initial.optString("type")) && !"ready".equals(initial.optString("type")))
                    throw new PairRejected();
                // Only a paired legacy host needs the temporary upgrade listener.
                if (!initial.optBoolean("routes") && !relayed(s)) {
                    SSLSocket upgrade = null;
                    try {
                        upgrade = connect(parts,true,null);
                        BufferedReader next = new BufferedReader(new InputStreamReader(upgrade.getInputStream(), StandardCharsets.UTF_8));
                        String hello = next.readLine();
                        if (hello != null) {
                            JSONObject catalog = new JSONObject(hello);
                            if (("ready".equals(catalog.optString("type")) && (catalog.optBoolean("routes") || !initial.optBoolean("questions") && catalog.optBoolean("questions")
                                    || !initial.optBoolean("media") && catalog.optBoolean("media") || !initial.optBoolean("compact"))) || ("list".equals(catalog.optString("type"))
                                    && ((!initial.optBoolean("predictions") && catalog.optBoolean("predictions"))
                                    || (!initial.optBoolean("modelPicker") && catalog.optBoolean("modelPicker"))))) {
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
                synchronized (reconnect) {
                    if (worker!=Thread.currentThread()) return;
                    catalog = null;
                    playHost=initial.optBoolean("play");
                    compact = "ready".equals(initial.optString("type"));
                    s.setSoTimeout(s==punched ? 60000 : compact ? 375000 : 100000);
                    socket = s;
                    directError=relayError=sessionError="-";
                    retry = 1;
                    path=s==punched?"P2P 直连":usb(s)?"USB 直连":relayed(s)?"云中继":
                            s.getInetAddress().getHostAddress().equals(parts[1])?"直连":"备用地址直连";
                    state("已连接电脑 · "+path);
                    if (compact) {
                        if (foreground()) event("{\"type\":\"ready\"}");
                    } else update(initial);
                }
                handler.post(()->{
                    probeSoon(routes.optBoolean("relayFirst"));
                    if (relayed(socket) && !foreground()) handler.postDelayed(expireIdle,30000);
                });
                for (String raw; (raw = in.readLine()) != null;) {
                    if (Thread.currentThread().isInterrupted()) return;
                    JSONObject msg = new JSONObject(raw);
                    synchronized (reconnect) {
                        if (worker!=Thread.currentThread()) return;
                        receive(msg,parts[3]);
                    }
                }
            } catch (PairRejected e) {
                sessionError=failure(e);
                if (!Thread.currentThread().isInterrupted()) state("配对码已失效，请重新扫码");
                return;
            } catch (Exception e) {
                if (Thread.currentThread().isInterrupted()) return;
                sessionError=failure(e);
            } finally {
                synchronized (reconnect) {
                    if (socket == s) {
                        socket = null;
                        handler.removeCallbacks(syncTimeout);
                    }
                }
                close(s);
            }
            if (Thread.currentThread().isInterrupted()) return;
            synchronized (reconnect) {
                if (worker!=Thread.currentThread()) return;
                if (preferred!=null) continue;
                state(routes.has("url")?"电脑未连接，正在重试…":"直连失败，跨网请扫电脑上的「跨网二维码」");
                int delay = Math.min(foreground() ? 24 : 300, retry);
                try { reconnect.wait(delay * 1000L); } catch (InterruptedException ex) { return; }
                retry = delay * 2;
            }
        }
    }

    private void receive(JSONObject msg,String pin) throws JSONException {
        String type=msg.optString("type");
        Main ui=screen;
        if ("list".equals(type) || "rows".equals(type) || "completed".equals(type)) update(msg);
        else if ("routes".equals(type)) {
            routes=msg;
            prefs.edit().putString("routes:"+pin,msg.toString()).putString("name",msg.optString("name")).apply();
            if (ui!=null && ui.foreground) ui.event(msg);
        } else if ("approval".equals(type)) approval(msg);
        else if ("questionNotice".equals(type)) notifyChat(msg,"有问题待回答");
        else if ("update".equals(type) && msg.has("apk")) {
            if (ui!=null) ui.receivedApk(msg.optString("version"),msg.optString("apk"));
        } else if (ui!=null && !"ping".equals(type) && (ui.foreground ||
                "sent".equals(type) || "withdrawn".equals(type) || "steered".equals(type)
                || "document".equals(type) || "prediction".equals(type) || "error".equals(type))) ui.event(msg);
    }
}
