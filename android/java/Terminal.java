package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.graphics.Typeface;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import javax.net.ssl.SSLSocket;
import org.json.JSONObject;
import static android.view.View.*;
import static studio.minigames.codexremote.Views.*;

final class Terminal {
    private final NativeUi ui;
    private final Views.Sheet sheet;
    private final LinearLayout form;
    private final EditText pin, target, command;
    private final TextView local, ssh, location, status, action, output;
    private final ImageView copy;
    private volatile SSLSocket socket;
    private volatile boolean dismissed;
    private boolean remote, running;
    private String host, cwd;

    Terminal(NativeUi ui) {
        this.ui=ui;
        sheet=ui.new Sheet("远程终端","关闭",.92f);
        sheet.setOnDismissListener(d->{
            dismissed=true;
            Link.close(socket);
            ui.terminal=null;
        });
        pin=ui.edit("8 位终端授权码");
        pin.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        pin.setSaveEnabled(false);
        pin.setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        pin.setVisibility(GONE);
        ui.put(sheet.body,pin,6);
        form=ui.column();
        form.setVisibility(GONE);
        sheet.body.addView(form,FILL,FIT);
        LinearLayout modes=ui.row();
        modes.setBackground(ui.rounded(SURFACE,14));
        ui.pad(modes,3,3);
        local=ui.button("PowerShell",()->mode(false));
        ssh=ui.button("SSH",()->mode(true));
        ui.flex(modes,local);
        ui.flex(modes,ssh);
        form.addView(modes,FILL,FIT);
        location=ui.text("",13,MUTED);
        location.setTextIsSelectable(true);
        ui.put(form,location,10);
        target=ui.edit("主机别名或 user@host");
        target.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        target.setSaveEnabled(false);
        ui.put(form,target,5);
        command=ui.edit("输入或粘贴命令");
        command.setSingleLine(false);
        command.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        command.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        command.setTypeface(Typeface.MONOSPACE);
        command.setGravity(Gravity.TOP|Gravity.START);
        command.setMinLines(3);
        command.setMaxLines(8);
        command.setSaveEnabled(false);
        command.setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO);
        command.setContentDescription("命令");
        ui.put(form,command,6);
        LinearLayout info=ui.row();
        status=ui.text("",13,MUTED);
        status.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        ui.flex(info,status);
        output=ui.text("",Math.max(13,ui.font-1),WHITE);
        copy=ui.tool(R.drawable.ic_copy,"复制输出",()->{
            ui.a.getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText("终端输出",output.getText().toString()));
            if (android.os.Build.VERSION.SDK_INT<33) ui.toast("已复制输出");
        });
        copy.setVisibility(GONE);
        info.addView(copy);
        ui.put(sheet.body,info,10);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setBackground(ui.rounded(0xff101011,14));
        ui.pad(output,12,12);
        output.setVisibility(GONE);
        sheet.body.addView(output,FILL,FIT);
        action=ui.button("连接中…",this::submit);
        action.setTextColor(0xff141414);
        action.setBackground(ui.rounded(WHITE,24));
        ui.put(sheet.body,action,10);
    }

    void show() {
        sheet.show();
        connect("");
    }

    void close() { sheet.dismiss(); }

    private void connect(String code) {
        pin.setText("");
        pin.setVisibility(GONE);
        action.setEnabled(false);
        action.setText("连接中…");
        status.setText("正在连接电脑…");
        String access=ui.a.prefs.getString("terminalAccess",null);
        if (access==null) {
            access=UUID.randomUUID().toString().replace("-","");
            ui.a.prefs.edit().putString("terminalAccess",access).apply();
        }
        JSONObject hello=obj("op","terminal","id",ui.current,"access",access,"code",code);
        new Thread(()->{
            try (SSLSocket s=Link.instance.auxiliary(hello)) {
                socket=s;
                if (dismissed) return;
                BufferedReader in=new BufferedReader(new InputStreamReader(s.getInputStream(),StandardCharsets.UTF_8));
                JSONObject first=new JSONObject(in.readLine());
                if (!"terminal".equals(str(first,"type"))) {
                    ui.a.runOnUiThread(()->locked(first,!code.isEmpty()));
                    return;
                }
                s.setSoTimeout(320000);
                ui.a.runOnUiThread(()->ready(first));
                for (String line;(line=in.readLine())!=null;) {
                    JSONObject result=new JSONObject(line);
                    ui.a.runOnUiThread(()->finished(result));
                }
            } catch (Exception e) {
                // No command is retried: the computer may already have received it.
            } finally { socket=null; }
            ui.a.runOnUiThread(this::disconnected);
        },"RemoteTerminal").start();
    }

    private void locked(JSONObject reply,boolean tried) {
        if (dismissed) return;
        action.setEnabled(true);
        if ("locked".equals(str(reply,"type"))) {
            pin.setVisibility(VISIBLE);
            status.setText((tried?"授权码无效或已过期。\n":"")+"在电脑连接程序点「授权终端」，输入一次性授权码。仅此手机可用，电脑端退出后失效。");
            action.setText("授权此手机");
            ui.keyboard(pin,true);
        } else {
            status.setText(reply.optString("message","请更新电脑连接程序后再使用终端。"));
            action.setText("重新连接");
        }
    }

    private void ready(JSONObject reply) {
        if (dismissed) return;
        host=str(reply,"host");
        cwd=str(reply,"cwd");
        local.setText(str(reply,"shell"));
        form.setVisibility(VISIBLE);
        mode(remote);
        action.setEnabled(true);
        action.setText("运行命令");
    }

    private void mode(boolean useSsh) {
        remote=useSsh;
        for (TextView tab:new TextView[]{local,ssh}) {
            boolean active=(tab==ssh)==remote;
            tab.setSelected(active);
            tab.setTextColor(active?WHITE:MUTED);
            tab.setBackground(active?ui.rounded(0xff424246,11):null);
        }
        target.setVisibility(remote?VISIBLE:GONE);
        location.setText(remote?"通过 "+host+" 的 SSH 客户端连接":host+"\n"+cwd);
        status.setText(remote?"使用电脑上已信任、可免交互登录的主机。":"每次启动新进程，命令不会发给 Codex。");
        clearOutput();
    }

    private void clearOutput() {
        output.setText("");
        output.setVisibility(GONE);
        copy.setVisibility(GONE);
    }

    private void submit() {
        if (running) { Link.close(socket); return; }
        if (pin.getVisibility()==VISIBLE) {
            String code=pin.getText().toString();
            if (!code.matches("[0-9]{8}")) { pin.setError("请输入 8 位授权码"); return; }
            ui.keyboard(pin,false);
            connect(code);
            return;
        }
        if (form.getVisibility()!=VISIBLE) { connect(""); return; }
        String text=command.getText().toString(), address=target.getText().toString().trim();
        if (remote && address.isEmpty()) { target.setError("请输入 SSH 主机"); return; }
        if (text.trim().isEmpty() || text.length()>16000) { command.setError("请输入 1 至 16000 个字符"); return; }
        SSLSocket dest=socket;
        JSONObject request=obj("op","run","mode",remote?"ssh":"local","target",remote?address:"","command",text);
        ui.keyboard(command,false);
        new AlertDialog.Builder(ui.a).setTitle("确认运行命令？")
            .setMessage((remote?host+" → SSH · "+address:host+" · "+local.getText()+"\n"+cwd)+"\n\n"+text)
            .setNegativeButton("取消",null)
            .setPositiveButton("运行",(d,i)->{
                if (dismissed || running || dest==null || socket!=dest || !ui.a.foreground) return;
                clearOutput();
                busy(true);
                status.setText("运行中 · 最长 60 秒，关闭会断开终端");
                new Thread(()->{
                    try { Link.write(dest,request.toString()); }
                    catch (IOException e) { Link.close(dest); }
                },"TerminalRun").start();
            }).show();
    }

    private void busy(boolean value) {
        running=value;
        local.setEnabled(!value);
        ssh.setEnabled(!value);
        target.setEnabled(!value);
        command.setEnabled(!value);
        action.setText(value?"停止并断开":"运行命令");
        action.setBackground(ui.rounded(value?0xffffa29c:WHITE,24));
    }

    private void finished(JSONObject reply) {
        if (dismissed) return;
        busy(false);
        String text=str(reply,"output");
        status.setText(reply.has("exit")?"退出码 "+reply.optInt("exit")+(text.isEmpty()?" · 无输出":""):str(reply,"error"));
        if (!text.isEmpty()) {
            output.setText(text);
            output.setVisibility(VISIBLE);
            copy.setVisibility(VISIBLE);
        }
    }

    private void disconnected() {
        if (dismissed) return;
        status.setText(running?"终端已断开，命令可能已执行，请核对结果。":"终端已断开，请检查连接和授权。");
        busy(false);
        form.setVisibility(GONE);
        action.setEnabled(true);
        action.setText("重新连接");
    }
}
