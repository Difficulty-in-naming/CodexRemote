package studio.minigames.codexremote;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.io.FileDescriptor;
import java.io.PrintWriter;
import org.json.JSONObject;
import org.json.JSONException;

public class Main extends Activity {
    NativeUi ui;
    SharedPreferences prefs;
    Computers computers;
    private volatile int session;
    Alerts alerts;
    volatile String download;
    boolean github;
    private Thread transfer;

    void cancelDownload() {
        download=null;
        github=false;
        if (transfer!=null) transfer.interrupt();
        transfer=null;
    }
    boolean resumeDownload;
    volatile boolean foreground;
    String target = "";

    public void onCreate(Bundle state) {
        super.onCreate(state);
        computers = new Computers(this);
        prefs = computers.current();
        alerts = new Alerts(this);
        ui = new NativeUi(this);
        setContentView(ui);
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().getDecorView().setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets p = insets.getInsets(WindowInsets.Type.systemBars() |
                                      WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(p.left,p.top,p.right,p.bottom);
                return WindowInsets.CONSUMED;
            });
        }
        readTarget(getIntent());
        if (state != null) target=state.getString("chat","");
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

    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("chat",ui.current);
    }

    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        readTarget(i);
        attach();
    }

    protected void onResume() {
        super.onResume();
        foreground = true;
        if (prefs.contains("code")) startForegroundService(new Intent(this, Link.class));
        attach();
        if (resumeDownload) {
            resumeDownload=false;
            if (download!=null) downloadApk();
        }
    }

    void attach() {
        if (!foreground) return;
        Link.screen = this;
        ui.activate(target);
        target = "";
        if (Link.instance != null) Link.instance.attach();
    }

    protected void onPause() {
        foreground = false;
        Link.visible = "";
        Link link = Link.instance;
        ui.pause();
        if (Link.screen == this && link != null) link.pauseDetails();
        super.onPause();
    }

    protected void onDestroy() {
        if (Link.screen == this) Link.screen = null;
        cancelDownload();
        ui.destroy();
        super.onDestroy();
    }

    public void onBackPressed() {
        if (!ui.back()) moveTaskToBack(true);
    }

    void event(String json) {
        try {
            event(new JSONObject(json));
        } catch (JSONException e) {
            runOnUiThread(() -> ui.toast("电脑返回的数据格式不正确"));
        }
    }

    void event(JSONObject msg) {
        int source=session;
        runOnUiThread(() -> {
            if (!isDestroyed() && source==session) ui.receive(msg);
        });
    }

    void pair(String code) {
        if (!code.matches(Computers.PAIR)) {
            Toast.makeText(this,"不是有效的 Codex 远程配对码",Toast.LENGTH_SHORT).show();
            return;
        }
        changeComputer(code);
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
        if (req==9) ui.media.finishSave(result==RESULT_OK && data!=null?data.getData():null);
    }

    void updateStatus(String message) {
        download=null;
        event("{\"type\":\"install\",\"message\":"+JSONObject.quote(message)+"}");
    }

    void downloadApk() {
        Link link=Link.instance;
        if (!getPackageManager().canRequestPackageInstalls()) {
            updateStatus("未允许安装，授权后可再点更新。");
        } else if (github) {
            String version=download;
            transfer=new Thread(()->{
                try {
                    byte[] bytes=Update.download(this,version);
                    if (!Thread.currentThread().isInterrupted()) receivedApk(version,bytes);
                } catch (Exception e) {
                    runOnUiThread(()->{
                        if (version.equals(download) && github) updateStatus("GitHub 下载失败，请检查网络后重试。");
                    });
                }
            },"GitHubDownload");
            transfer.start();
        } else if (link==null) {
            updateStatus("请先连接电脑。");
        } else {
            link.request("{\"op\":\"downloadUpdate\",\"version\":"+JSONObject.quote(download)+"}");
        }
    }

    void receivedApk(String version, String encoded) {
        if (github || !version.equals(download)) return;
        if (encoded.length()>11184812) { updateStatus("安装包过大"); return; }
        try { receivedApk(version,android.util.Base64.decode(encoded,android.util.Base64.NO_WRAP)); }
        catch (IllegalArgumentException bad) { updateStatus("安装包无效"); }
    }

    private void receivedApk(String version, byte[] data) {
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

    private SharedPreferences composer() {
        String code=prefs.getString("code","");
        if (code.isEmpty()) return null;
        // Scope drafts to the paired certificate, including when the computer changes address.
        return getSharedPreferences("composer-"+code.split(":")[3],0);
    }
    String saved(String key) {
        SharedPreferences store=composer();
        return store==null ? "" : store.getString(key,"");
    }
    void save(String key,String text) {
        SharedPreferences store=composer();
        if (store==null) return;
        SharedPreferences.Editor edit=store.edit();
        if (text.isEmpty()) edit.remove(key);
        else edit.putString(key,text);
        edit.apply();
    }
    void copyChat(String id, boolean link) {
        if (id == null || !id.matches(ID)) return;
        runOnUiThread(() -> {
            String label = link ? "深度链接" : "会话 ID";
            getSystemService(ClipboardManager.class).setPrimaryClip(
                ClipData.newPlainText(label, link ? THREAD+id : id));
            if (Build.VERSION.SDK_INT < 33)
                Toast.makeText(Main.this,"已复制"+label,Toast.LENGTH_SHORT).show();
        });
    }
    String version() { return Update.installed(Main.this).versionName; }
    void install(String version,boolean viaGitHub) {
        if (!version.matches("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}")) return;
        runOnUiThread(() -> {
            github=viaGitHub;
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
    void alertSettings() {
        runOnUiThread(() -> {
            try { startActivity(alerts.settings(Main.this)); }
            catch (ActivityNotFoundException e) {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));
            }
        });
    }
    void setAlert(boolean soundSwitch, boolean on) {
        alerts.set(soundSwitch,on);
        if (on && !alerts.allowed() && Build.VERSION.SDK_INT >= 33 &&
                shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            runOnUiThread(() -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},2));
        } else if (on && (!alerts.allowed() || alerts.blocked() || (soundSwitch && alerts.muted()))) {
            alertSettings();
        }
    }
    void changeComputer(String code) {
        ui.settings.close();
        Link.visible="";
        if (Link.instance!=null) Link.instance.shutdown();
        session++;
        getSystemService(NotificationManager.class).cancelAll();
        if (code==null) computers.removeCurrent();
        else computers.select(code);
        prefs=computers.current();
        ui.clearSession();
        if (prefs.contains("code")) {
            startForegroundService(new Intent(this,Link.class));
            ui.activate("");
        } else stopService(new Intent(this,Link.class));
    }
    boolean unread(String id,String turn) {
        return !turn.isEmpty() && prefs.getString("dot:"+id,"").equals(turn);
    }
    void visible(String id) {
        if (!foreground) return;
        Link.visible = id;
        if (id.isEmpty()) return;
        prefs.edit().remove("dot:"+id).apply();
        getSystemService(NotificationManager.class).cancel(id,2);
    }
}
