package studio.minigames.codexremote;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.File;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import org.json.JSONObject;

public class Main extends Activity {
    WebView web;
    SharedPreferences prefs;
    Alerts alerts;
    volatile String download;
    boolean resumeDownload;
    boolean ready;
    volatile boolean foreground;
    String target = "";

    public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(Link.PREF,0);
        alerts = new Alerts(this);
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(16,16,16));
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Phone(), "Phone");
        web.setWebViewClient(new WebViewClient(){
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r){ return true; }
            public void onPageFinished(WebView v, String url) {
                if (url.equals("file:///android_asset/index.html")) {
                    ready = true;
                    attach();
                }
            }
        });
        setContentView(web);
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets p = insets.getInsets(WindowInsets.Type.systemBars() |
                                      WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(p.left,p.top,p.right,p.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        readTarget(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }

    static final String THREAD = "codex://threads/";
    private static long used(File f) {
        if (!f.isDirectory()) return f.length();
        long total=0;
        File[] files=f.listFiles();
        if (files!=null) for (File child : files) total+=used(child);
        return total;
    }

    // Aggregate sizes only; never print individual filenames or draft contents.
    @Override public void dump(String prefix, FileDescriptor fd, PrintWriter out, String[] args) {
        if (args==null || args.length!=1 || !"storage".equals(args[0])) {
            super.dump(prefix,fd,out,args);
            return;
        }
        try {
            android.app.usage.StorageStats stats = getSystemService(android.app.usage.StorageStatsManager.class)
                    .queryStatsForPackage(android.os.storage.StorageManager.UUID_DEFAULT, getPackageName(), android.os.Process.myUserHandle());
            out.println("CodexStorage code="+stats.getAppBytes()+" data="+stats.getDataBytes()+" cache="+stats.getCacheBytes());
        } catch (Exception e) {
            out.println("CodexStorage system totals unavailable");
        }
        for (String dir : new String[]{"app_webview","cache","code_cache","files","shared_prefs","databases","no_backup"})
            out.println("CodexStorage "+dir+"="+used(new File(getDataDir(),dir)));
    }
    private static final String ID = "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}";

    private void readTarget(Intent i) {
        Uri uri = i.getData();
        if (uri == null) return;
        String id = uri.getLastPathSegment();
        if (id != null && id.matches(ID) && (uri.toString().equals(THREAD+id)
                || uri.toString().equals("codexremote://chat/"+id))) target = id;
    }

    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        readTarget(i);
        if (ready) attach();
    }

    protected void onResume() {
        super.onResume();
        foreground = true;
        if (prefs.contains("code")) startForegroundService(new Intent(this, Link.class));
        if (ready) attach();
        if (resumeDownload) {
            resumeDownload=false;
            if (download!=null) downloadApk();
        }
    }

    void attach() {
        if (!foreground) return;
        Link.screen = this;
        web.evaluateJavascript("activate("+prefs.contains("code")+","+JSONObject.quote(target)+")",null);
        target = "";
        if (Link.instance != null) Link.instance.attach();
    }

    protected void onPause() {
        foreground = false;
        Link.visible = "";
        super.onPause();
    }

    protected void onDestroy() {
        if (Link.screen == this) Link.screen = null;
        ready = false;
        web.destroy();
        super.onDestroy();
    }

    public void onBackPressed() {
        web.evaluateJavascript("back()", value -> {if (!"true".equals(value)) moveTaskToBack(true);});
    }

    void event(String json) {
        runOnUiThread(() -> {
            if (ready)
                web.evaluateJavascript("receive(JSON.parse("+JSONObject.quote(json)+"))",null);
        });
    }

    void pair(String code) {
        if (!code.matches(Link.PAIR)) {
            Toast.makeText(this,"不是有效的 Codex 远程配对码",Toast.LENGTH_SHORT).show();
            return;
        }
        SharedPreferences.Editor edit = prefs.edit();
        if (!code.equals(prefs.getString("code",""))) edit.clear();
        edit.putString("code",code).apply();
        startForegroundService(new Intent(this, Link.class));
        event("{\"type\":\"paired\"}");
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
    }

    void scan() {
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startActivityForResult(new Intent(this,Scan.class), 7);
        else requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    public void onRequestPermissionsResult(int req,String[] names,int[] results) {
        if (req==1 && results.length>0 && results[0]==PackageManager.PERMISSION_GRANTED) scan();
        if (req==2) event("{\"type\":\"alerts\"}");
    }

    protected void onActivityResult(int req,int result,Intent data) {
        if (req==7 && result==RESULT_OK && data!=null) pair(data.getStringExtra("code"));
        if (req==8) resumeDownload=true;
    }

    void updateStatus(String message) {
        download=null;
        event("{\"type\":\"install\",\"message\":"+JSONObject.quote(message)+"}");
    }

    void downloadApk() {
        Link link=Link.instance;
        if (!getPackageManager().canRequestPackageInstalls()) {
            updateStatus("未允许安装，授权后可再点更新。");
        } else if (link==null) {
            updateStatus("请先连接电脑。");
        } else {
            link.request("{\"op\":\"downloadUpdate\",\"version\":"+JSONObject.quote(download)+"}");
        }
    }

    void receivedApk(String version, String data) {
        if (!version.equals(download)) return;
        if (!foreground) {
            updateStatus("已暂停安装，请在前台重新检查更新。");
            return;
        }
        try {
            Intent install = Update.prepare(this,version,data);
            runOnUiThread(() -> {
                if (!version.equals(download) || !foreground) return;
                try {
                    startActivity(install);
                    updateStatus("请在系统安装界面确认更新。");
                } catch (ActivityNotFoundException | SecurityException e) {
                    updateStatus("无法打开系统安装界面。");
                }
            });
        } catch (Exception e) {
            updateStatus("安装包校验失败，请检查版本和签名。");
        }
    }

    public final class Phone {
        private SharedPreferences composer() {
            String code=prefs.getString("code","");
            if (code.isEmpty()) return null;
            // Scope drafts to the paired certificate, including when the computer changes address.
            return getSharedPreferences("composer-"+code.split(":")[3],0);
        }
        @JavascriptInterface public String saved(String key) {
            SharedPreferences store=composer();
            return store==null ? "" : store.getString(key,"");
        }
        @JavascriptInterface public void save(String key,String text) {
            SharedPreferences store=composer();
            if (store==null) return;
            SharedPreferences.Editor edit=store.edit();
            if (text.isEmpty()) edit.remove(key);
            else edit.putString(key,text);
            edit.apply();
        }
        @JavascriptInterface public void copyChat(String id, boolean link) {
            if (id == null || !id.matches(ID)) return;
            runOnUiThread(() -> {
                String label = link ? "深度链接" : "会话 ID";
                getSystemService(ClipboardManager.class).setPrimaryClip(
                    ClipData.newPlainText(label, link ? THREAD+id : id));
                if (Build.VERSION.SDK_INT < 33)
                    Toast.makeText(Main.this,"已复制"+label,Toast.LENGTH_SHORT).show();
            });
        }
        @JavascriptInterface public String version() { return Update.installed(Main.this).versionName; }
        @JavascriptInterface public void install(String version) {
            if (!version.matches("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}")) return;
            runOnUiThread(() -> {
                download=version;
                if (getPackageManager().canRequestPackageInstalls()) downloadApk();
                else try {
                    startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:"+getPackageName())),8);
                } catch (ActivityNotFoundException | SecurityException e) {
                    updateStatus("请在系统设置中允许本应用安装更新。");
                }
            });
        }
        @JavascriptInterface public void cancelDownload() { download=null; }
        @JavascriptInterface public String alerts() {
            return "{\"enabled\":"+alerts.enabled()+",\"sound\":"+alerts.sound()+",\"allowed\":"+alerts.allowed()+
                   ",\"blocked\":"+alerts.blocked()+",\"muted\":"+alerts.muted()+"}";
        }
        @JavascriptInterface public void alertSettings() {
            runOnUiThread(() -> {
                try { startActivity(alerts.settings(Main.this)); }
                catch (ActivityNotFoundException e) {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
                }
            });
        }
        @JavascriptInterface public void setAlert(boolean soundSwitch, boolean on) {
            alerts.set(soundSwitch,on);
            if (on && !alerts.allowed() && Build.VERSION.SDK_INT >= 33 &&
                    shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},2));
            } else if (on && (!alerts.allowed() || alerts.blocked() || (soundSwitch && alerts.muted()))) {
                alertSettings();
            }
        }
        @JavascriptInterface public void scan() {runOnUiThread(Main.this::scan);}
        @JavascriptInterface public void pair(String s) {runOnUiThread(() -> Main.this.pair(s.trim()));}
        @JavascriptInterface public void forget() {
            runOnUiThread(() -> {
                prefs.edit().clear().apply();
                stopService(new Intent(Main.this,Link.class));
                getSystemService(NotificationManager.class).cancelAll();
            });
        }
        @JavascriptInterface public void request(String json) {
            Link link = Link.instance;
            if (link != null) link.request(json);
            else event("{\"type\":\"offline\",\"message\":\"连接已暂停\"}");
        }
        @JavascriptInterface public boolean unread(String id,String turn) {
            return !turn.isEmpty() && prefs.getString("dot:"+id,"").equals(turn);
        }
        @JavascriptInterface public void visible(String id) {
            if (!foreground) return;
            Link.visible = id;
            if (id.isEmpty()) return;
            prefs.edit().remove("dot:"+id).apply();
            getSystemService(NotificationManager.class).cancel(id,2);
        }
    }
}
