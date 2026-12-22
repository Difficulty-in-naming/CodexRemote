package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.widget.*;
import java.util.*;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class Preferences {
    private final NativeUi ui;
    private final Main a;
    private AlertDialog dialog;
    private Switch notify,sound;
    private TextView predict,check,note,online,release;
    private Thread checking;
    private boolean viaGitHub;
    private String available="";
    private final Runnable timeout=()->status("请求超时，请重试");
    Preferences(NativeUi ui) { this.ui=ui; a=ui.a; }

    void show() {
        LinearLayout panel=ui.column(), size=ui.row();
        TextView label=ui.text("字号  "+ui.font,15,WHITE);
        ui.flex(size,label);
        for (String key:new String[]{"−","＋","恢复默认"}) {
            size.addView(ui.button(key,()->{
                int n=key.equals("恢复默认")?14:ui.font+(key.equals("−")?-1:1);
                ui.resizeFont(Math.min(20,Math.max(12,n)));
                label.setText("字号  "+ui.font);
            }));
        }
        panel.addView(size);
        predict=ui.button("下一步预测",this::choose);
        panel.addView(predict);
        panel.addView(ui.text("使用低思考，每轮额外调用一次模型。灰色箭头仅填入草稿。",13,MUTED));
        notify=new Switch(a);
        sound=new Switch(a);
        notify.setText("完成与授权通知");
        sound.setText("通知提示音");
        for (Switch toggle:new Switch[]{notify,sound}) {
            toggle.setMinHeight(ui.dp(48));
            panel.addView(toggle);
            toggle.setOnClickListener(v->{ a.setAlert(v==sound,toggle.isChecked()); refresh(); });
        }
        panel.addView(ui.button("系统通知设置",a::alertSettings));
        note=ui.text("",13,MUTED);
        panel.addView(note);
        panel.addView(ui.text("当前版本 "+a.version()+(Update.preview(a)?" · 测试版":" · 正式版"),14,MUTED));
        release=ui.text("",13,MUTED);
        panel.addView(release);
        online=ui.button("从 GitHub 检查更新",()->start(true));
        check=ui.button("从电脑检查更新",()->start(false));
        panel.addView(online);
        panel.addView(check);
        if (a.prefs.contains("code")) {
            LinearLayout connections=ui.row();
            ui.flex(connections,ui.button("输入 IP 连接",()->ui.pairByIp(false)));
            ui.flex(connections,ui.button("CF 连接",()->ui.pairByIp(true)));
            panel.addView(connections);
        }
        dialog=ui.dialog("设置",panel);
        dialog.setOnDismissListener(d->{
            dialog=null;
            available="";
            ui.removeCallbacks(timeout);
            a.cancelDownload();
            if (checking!=null) checking.interrupt();
            checking=null;
        });
        refresh();
        if (ui.connected && ui.canPredict && ui.menu==null) ui.send("models");
    }
    void refresh() {
        if (dialog==null) return;
        notify.setChecked(a.alerts.enabled());
        sound.setChecked(a.alerts.sound() && !a.alerts.muted());
        sound.setEnabled(a.alerts.enabled());
        note.setText(!a.alerts.allowed()?"系统通知已关闭":a.alerts.blocked()?"系统禁止了提醒":
                a.alerts.sound() && a.alerts.muted()?"系统已将通知静音":"");
        String id=ui.composer.predictionModel();
        predict.setText("下一步预测  ·  "+(id.equals("off")?"关闭":id));
        predict.setEnabled(ui.menu!=null && ui.canPredict);
    }
    private void choose() {
        List<String> names=new ArrayList<>(), ids=new ArrayList<>();
        names.add("关闭"); ids.add("off");
        JSONArray list=array(ui.menu,"choices");
        for (int i=0;i<list.length();i++) {
            JSONObject item=list.optJSONObject(i);
            if (Composer.levels(item).contains("low")) {
                names.add(str(item,"name"));
                ids.add(str(item,"id"));
            }
        }
        new AlertDialog.Builder(a).setTitle("下一步预测").setSingleChoiceItems(names.toArray(new String[0]),
                ids.indexOf(ui.composer.predictionModel()),(d,i)->{
                    a.save("predictionModel",ids.get(i));
                    refresh();
                    ui.composer.update();
                    d.dismiss();
                }).show();
    }
    private void start(boolean web) {
        if (!web && !ui.connected) { status("请先连接电脑。"); return; }
        boolean install=viaGitHub==web && !available.isEmpty();
        viaGitHub=web;
        check.setEnabled(false);
        online.setEnabled(false);
        release.setText(install?"正在准备安装包…":"正在检查…");
        ui.postDelayed(timeout,60000);
        if (install) { a.install(available,web); return; }
        available="";
        if (!web) { ui.send("checkUpdate","id",""); return; }
        checking=new Thread(()->{
            Thread job=Thread.currentThread();
            try {
                String version=Update.latest();
                boolean preview=Update.preview(a);
                boolean separate=preview && (Update.compare(version,a.version())<=0 || !Update.hasPreview(version));
                a.runOnUiThread(()->{
                    if (checking!=job || dialog==null) return;
                    if (separate) {
                        status("GitHub 正式版 "+version+" 与测试版独立安装，不能覆盖。测试版请从电脑更新。");
                        online.setText("单独下载正式版 "+version);
                        online.setOnClickListener(v->{
                            try {
                                a.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(Update.asset(version,false))));
                            } catch (android.content.ActivityNotFoundException e) { status("请先安装浏览器。"); }
                        });
                    } else offer(version,true);
                });
            } catch (Exception e) {
                a.runOnUiThread(()->{ if (checking==job) status("无法连接 GitHub，请检查网络或从电脑更新。"); });
            }
        },"GitHubVersion");
        checking.start();
    }

    void offer(String version,boolean web) {
        if (dialog==null || viaGitHub!=web || check.isEnabled()) return;
        if (Update.compare(version,a.version())<=0) {
            status((web?"GitHub":"电脑")+"上的版本为 "+version+"，没有可用更新。");
            return;
        }
        status("发现新版本 "+version);
        available=version;
        (web?online:check).setText("从"+(web?" GitHub ":"电脑")+"安装 "+version);
    }
    void localStatus(String message) { if (!viaGitHub) status(message); }
    void status(String message) {
        if (dialog==null) return;
        ui.removeCallbacks(timeout);
        a.cancelDownload();
        if (checking!=null) checking.interrupt();
        checking=null;
        available="";
        online.setEnabled(true);
        check.setEnabled(true);
        online.setOnClickListener(v->start(true));
        online.setText("从 GitHub 检查更新");
        check.setText("从电脑检查更新");
        release.setText(message);
    }
    void close() { if (dialog!=null) dialog.dismiss(); }
}
