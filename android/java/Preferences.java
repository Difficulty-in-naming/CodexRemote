package studio.minigames.codexremote;

import android.graphics.drawable.*;
import android.view.*;
import android.content.res.ColorStateList;
import android.widget.*;
import java.util.*;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class Preferences {
    private final NativeUi ui;
    private final Main a;
    private Views.Sheet dialog;
    private LinearLayout prediction;
    private Switch notify,sound,automatic;
    private TextView predict,predictionNote,check,note,online,release,route;
    private Thread checking;
    private boolean viaGitHub;
    private String available="";
    private final Runnable timeout=()->status("请求超时，请重试");
    Preferences(NativeUi ui) { this.ui=ui; a=ui.a; }

    private LinearLayout group(int index) {
        LinearLayout page=dialog.pages[index];
        LinearLayout box=ui.column();
        box.setBackground(ui.rounded(SURFACE,16));
        ui.pad(box,16,1);
        if (page.getChildCount()>0) ui.space(page,13);
        page.addView(box,FILL,FIT);
        return box;
    }

    private LinearLayout line(LinearLayout box,String label) {
        LinearLayout row=ui.row();
        row.setMinimumHeight(ui.dp(48));
        if (!label.isEmpty()) ui.flex(row,ui.text(label,Math.max(14,ui.font),WHITE));
        box.addView(row,FILL,FIT);
        return row;
    }

    private Switch toggle(String name) {
        Switch v=new Switch(a);
        v.setShowText(false);
        v.setText(name);
        v.setTextColor(WHITE);
        v.setTextSize(Math.max(14,ui.font));
        v.setMinHeight(ui.dp(48));
        v.setSwitchMinWidth(ui.dp(43));
        float[] corners=new float[8];
        Arrays.fill(corners,ui.dp(13));
        ShapeDrawable track=new ShapeDrawable(new android.graphics.drawable.shapes.RoundRectShape(corners,null,null));
        track.setIntrinsicHeight(ui.dp(25));
        track.setPadding(ui.dp(3),0,ui.dp(3),0);
        v.setTrackDrawable(track);
        v.setTrackTintList(new ColorStateList(new int[][]{{android.R.attr.state_checked},{}},
                new int[]{0xff168af3,0xff535358}));
        GradientDrawable knob=ui.rounded(0xffffffff,10);
        knob.setSize(ui.dp(19),ui.dp(19));
        LayerDrawable thumb=new LayerDrawable(new Drawable[]{knob});
        thumb.setLayerInset(0,0,ui.dp(3),0,ui.dp(3));
        v.setThumbDrawable(thumb);
        v.setThumbTintList(ColorStateList.valueOf(0xffffffff));
        v.setSplitTrack(false);
        return v;
    }

    private void fontSettings() {
        LinearLayout box=group(0), top=line(box,""), controls=line(box,"");
        top.addView(ui.text("字号",Math.max(14,ui.font),WHITE));
        TextView points=ui.text("  "+ui.font,14,MUTED);
        ui.flex(top,points);
        SeekBar slider=new SeekBar(a);
        slider.setContentDescription("字号");
        slider.setMin(12);
        slider.setMax(20);
        slider.setProgress(ui.font);
        slider.setProgressTintList(ColorStateList.valueOf(WHITE));
        slider.setProgressBackgroundTintList(ColorStateList.valueOf(0xff535358));
        slider.setThumbTintList(ColorStateList.valueOf(WHITE));
        slider.setLayoutParams(new LinearLayout.LayoutParams(0,ui.dp(44),1));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar bar,int value,boolean user) {
                points.setText("  "+value);
                if (!bar.isPressed()) ui.resizeFont(value);
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) { ui.resizeFont(bar.getProgress()); }
        });
        TextView reset=ui.button("恢复默认",()->slider.setProgress(14));
        ui.pad(reset,0,0);
        reset.setTextColor(0xffb7b7bc);
        reset.setTextSize(14);
        top.addView(reset);
        for (int delta:new int[]{-1,1}) {
            TextView step=ui.button("A",()->slider.setProgress(slider.getProgress()+delta));
            step.setContentDescription(delta<0?"减小字号":"增大字号");
            step.setTextSize(delta<0?13:23);
            step.setTextColor(WHITE);
            ui.pad(step,0,0);
            step.setGravity(Gravity.CENTER_VERTICAL|(delta<0?Gravity.START:Gravity.END));
            controls.addView(step,ui.dp(34),ui.dp(46));
            if (delta<0) controls.addView(slider);
        }
    }

    private TextView caption(LinearLayout box,String value) {
        TextView label=ui.text(value,Math.max(13,ui.font-1),0xffb9b9bf);
        label.setPadding(0,ui.dp(3),0,ui.dp(11));
        lineHeight(label,1.52f);
        label.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.watch(label,s->label.setVisibility(s.isEmpty()?View.GONE:View.VISIBLE));
        if (value.isEmpty()) label.setVisibility(View.GONE);
        box.addView(label,FILL,FIT);
        return label;
    }

    void computers() {
        close();
        Views.Sheet picker=ui.new Sheet("切换电脑","取消",.86f);
        for (android.content.SharedPreferences item:a.computers.saved()) {
            String code=item.getString("code","");
            String[] parts=code.split(":");
            boolean active=item==a.prefs;
            String detail=parts[1]+" · "+parts[3].substring(0,6);
            picker.item(Computers.label(item),detail,0,active,()->{
                if (!active) a.changeComputer(code);
            });
        }
        picker.item("添加电脑","扫码、粘贴配对码或输入 IP",R.drawable.ic_qr,false,this::addComputer);
        picker.item("移除当前电脑","仅从这台手机移除",0,false,()->{
            new android.app.AlertDialog.Builder(a)
                    .setTitle("移除 "+Computers.label(a.prefs)+"？")
                    .setMessage("下次连接这台电脑需要重新配对。")
                    .setNegativeButton("取消",null)
                    .setPositiveButton("移除",(d,which)->a.changeComputer(null)).show();
        });
        picker.show();
    }

    private void addComputer() {
        Views.Sheet add=ui.new Sheet("添加电脑","取消",.9f);
        add.item("扫码连接","",R.drawable.ic_qr,false,a::scan);
        add.item("输入 IP 连接","",0,false,ui::pairByIp);
        EditText code=ui.edit("粘贴配对码");
        code.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setSaveEnabled(false);
        ui.put(add.body,code,8);
        add.body.addView(ui.button("连接",()->{
            String value=code.getText().toString().trim();
            if (!value.matches(Computers.PAIR)) {
                code.setError("不是有效的 Codex 远程配对码");
                return;
            }
            add.dismiss();
            a.pair(value);
        }),FILL,FIT);
        add.show();
    }

    void show() {
        if (dialog!=null) return;
        boolean paired=a.prefs.contains("code");
        dialog=ui.new Sheet("设置","完成",.90f,"聊天","通知",paired?"连接与更新":"更新");
        fontSettings();
        if (paired) {
            LinearLayout models=group(0);
            automatic=toggle("下一步预测");
            automatic.setOnClickListener(v->{
                a.save("automaticPredictions",automatic.isChecked()?"on":"off");
                ui.composer.update();
            });
            models.addView(automatic,FILL,FIT);
            prediction=line(models,"下一步预测");
            predict=ui.text("",Math.max(13,ui.font-1),0xffcccccc);
            predict.setSingleLine();
            predict.setEllipsize(android.text.TextUtils.TruncateAt.END);
            prediction.addView(predict,new LinearLayout.LayoutParams(0,FIT,1.4f));
            predict.setGravity(Gravity.END);
            ui.space(prediction,5);
            prediction.addView(ui.symbol(R.drawable.ic_chev,16,MUTED));
            ui.click(prediction,this::choose);
            predictionNote=caption(models,"");
        }
        LinearLayout alerts=group(1);
        notify=toggle("完成与授权通知");
        sound=toggle("通知提示音");
        notify.setOnClickListener(v->{ a.setAlert(false,notify.isChecked()); refresh(); });
        sound.setOnClickListener(v->{ a.setAlert(true,sound.isChecked()); refresh(); });
        alerts.addView(notify,FILL,FIT);
        ui.divider(alerts,0);
        alerts.addView(sound,FILL,FIT);
        ui.divider(alerts,0);
        LinearLayout system=line(alerts,"系统通知设置");
        system.addView(ui.symbol(R.drawable.ic_chev,17,MUTED));
        ui.click(system,a::alertSettings);
        note=caption(alerts,"");

        if (paired) {
            LinearLayout connections=group(2);
            LinearLayout current=line(connections,"切换电脑");
            TextView name=ui.text(Computers.label(a.prefs),14,MUTED);
            name.setSingleLine();
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            name.setGravity(Gravity.END);
            ui.flex(current,name);
            current.addView(ui.symbol(R.drawable.ic_chev,16,MUTED));
            ui.click(current,this::computers);
            ui.divider(connections,0);
            route=ui.text("",13,MUTED);
            line(connections,"连接方式").addView(route);
            ui.divider(connections,0);
            connections.addView(ui.button("输入 IP 连接",ui::pairByIp),FILL,FIT);
        }
        LinearLayout version=group(2);
        line(version,"当前版本").addView(ui.text(a.version()+(Update.preview(a)?" · 测试版":" · 正式版"),14,0xffb7b7bc));
        online=ui.button("从 GitHub 检查更新",()->start(true));
        check=ui.button("从电脑检查更新",()->start(false));
        for (TextView button:new TextView[]{check,online}) {
            ui.divider(version,0);
            button.setMinHeight(ui.dp(48));
            version.addView(button,FILL,FIT);
        }
        release=caption(version,"");
        dialog.show();
        dialog.setOnDismissListener(d->{
            dialog=null;
            prediction=null;
            predict=predictionNote=check=note=online=release=route=null;
            notify=sound=automatic=null;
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
        if (route!=null) route.setText(Link.instance==null?"未连接":Link.instance.routeStatus());
        notify.setChecked(a.alerts.enabled());
        sound.setChecked(a.alerts.sound() && !a.alerts.muted());
        sound.setEnabled(a.alerts.enabled());
        sound.setAlpha(sound.isEnabled()?1f:.42f);
        note.setText(!a.alerts.allowed()?"系统通知已关闭":a.alerts.blocked()?"系统禁止了提醒":
                a.alerts.sound() && a.alerts.muted()?"系统已将通知静音":"");
        if (prediction==null) return;
        String mode=ui.connected && ui.canPredict?str(ui.menu,"predictionMode"):"";
        boolean manual="model".equals(mode);
        prediction.setVisibility(manual?View.VISIBLE:View.GONE);
        automatic.setVisibility(manual?View.GONE:View.VISIBLE);
        automatic.setEnabled("desktop".equals(mode) || "gateway".equals(mode));
        automatic.setChecked(automatic.isEnabled() && ui.composer.automaticPredictions());
        if (!manual) {
            predictionNote.setText("desktop".equals(mode)?"只显示联动桌面已有的建议。点灰色箭头填入草稿。":
                    "gateway".equals(mode)?"使用网关的官方预测配置，可能消耗额度。点灰色箭头填入草稿。":
                    !ui.connected?"请先连接电脑。":ui.menu==null?"正在读取预测设置…":"请将电脑连接程序更新至 1.0.25 或更高版本。");
            return;
        }
        predictionNote.setText("每轮额外调用一次模型，使用低思考。点灰色箭头只填入草稿，不会发送。");
        String id=ui.composer.predictionModel(), label=id;
        JSONArray choices=array(ui.menu,"choices");
        for (int i=0;i<choices.length();i++) {
            JSONObject item=choices.optJSONObject(i);
            if (id.equals(str(item,"id"))) label=str(item,"name");
        }
        predict.setText(id.equals("off")?"关闭":label);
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
        Views.Sheet picker=ui.new Sheet("下一步预测","取消",.78f);
        for (int i=0;i<ids.size();i++) {
            String id=ids.get(i);
            picker.item(names.get(i),"",0,id.equals(ui.composer.predictionModel()),()->{
                a.save("predictionModel",id);
                refresh();
                ui.composer.update();
            });
        }
        picker.show();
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
        if (!message.isEmpty()) release.post(()->{
            if (dialog!=null && release.isShown()) release.requestRectangleOnScreen(new android.graphics.Rect(0,0,release.getWidth(),release.getHeight()));
        });
    }
    void close() { if (dialog!=null) dialog.dismiss(); }
}
