package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.text.method.DigitsKeyListener;
import android.util.Base64;
import android.view.Gravity;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import javax.net.ssl.SSLSocket;
import static studio.minigames.codexremote.Views.*;

final class IpPairing {
    private final NativeUi ui;
    private final EditText address;
    private final TextView note, number;
    private AlertDialog dialog;
    private Button action;
    private volatile SSLSocket socket;
    private volatile boolean cancelled, confirmed;

    private final boolean mesh;

    IpPairing(NativeUi ui,boolean mesh) {
        this.ui=ui;
        this.mesh=mesh;
        address=ui.edit(mesh?"电脑的 Mesh IPv4 地址":"电脑的局域网或 VPN 地址");
        address.setKeyListener(DigitsKeyListener.getInstance("0123456789."));
        number=ui.title("",24);
        number.setGravity(Gravity.CENTER);
        number.setVisibility(android.view.View.GONE);
        note=ui.text(mesh?"两端用 Cloudflare One 加入同一 Zero Trust 组织。请在电脑上点「CF 连接」，核对 Mesh 地址。":
                "输入电脑连接窗口中的 IPv4 地址。",14,MUTED);
    }

    void show() {
        LinearLayout box=ui.column();
        ui.pad(box,22,10);
        box.addView(address,FILL,FIT);
        ui.put(box,number,10);
        ui.put(box,note,8);
        dialog=new AlertDialog.Builder(ui.a).setTitle(mesh?"CF 连接":"输入 IP 连接").setView(box)
                .setNegativeButton("取消",null).setPositiveButton("请求配对",null).show();
        dialog.setOnDismissListener(d->cancel());
        action=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        action.setOnClickListener(v->start());
    }

    void cancel() {
        if (cancelled) return;
        cancelled=true;
        Link.close(socket);
        dialog.dismiss();
        if (ui.pairing==this) ui.pairing=null;
    }

    private void start() {
        String ip=address.getText().toString();
        if (!android.util.Patterns.IP_ADDRESS.matcher(ip).matches() ||
                !ip.matches("(10|192\\.168|172\\.(1[6-9]|2[0-9]|3[01])|100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7]))\\..+") ||
                ip.matches(".*\\.0[0-9].*")) {
            note.setText("请输入有效的局域网或私人 VPN IPv4 地址。");
            return;
        }
        if (mesh && !ip.matches("100\\.(9[6-9]|10[0-9]|11[01])\\..+")) {
            note.setText("请使用 Cloudflare Mesh 默认地址 100.96–100.111 开头的 IP。自定义地址请用「输入 IP 连接」。");
            return;
        }
        ui.keyboard(address,false);
        address.setEnabled(false);
        action.setEnabled(false);
        note.setText("正在请求配对…");
        new Thread(()->request(ip),"PairIP").start();
    }

    private static JSONObject read(InputStream in) throws Exception {
        StringBuilder packet=new StringBuilder();
        for (int c;(c=in.read())!='\n';) {
            if (c<0 || packet.length()>=512) throw new IOException();
            packet.append((char)c);
        }
        return new JSONObject(packet.toString());
    }

    private void request(String ip) {
        String error=mesh?"无法连接。请检查 Cloudflare One 登录、分流路由及电脑 TCP 47653 入站权限。":
                "连接失败，请检查 IP、网络和电脑端版本。";
        try (SSLSocket s=Link.tls(ip,47653,null,false)) {
            socket=s;
            if (cancelled) return;
            MessageDigest sha=MessageDigest.getInstance("SHA-256");
            String pin=Base64.encodeToString(sha.digest(s.getSession().getPeerCertificates()[0].getEncoded()),
                    Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING);
            Link.write(s,"{\"op\":\"pair\"}");
            InputStream in=new BufferedInputStream(s.getInputStream());
            JSONObject hello=read(in);
            String nonce=hello.optString("nonce");
            if ("busy".equals(hello.optString("type"))) {
                error="电脑正在处理配对，请稍后重试。";
                throw new IOException();
            }
            if (!"verify".equals(hello.optString("type")) || !nonce.matches("[0-9a-f]{32}")) {
                error="电脑不支持 IP 配对，请更新电脑连接程序。";
                throw new IOException();
            }
            byte[] digest=sha.digest((pin+":"+nonce).getBytes(StandardCharsets.US_ASCII));
            StringBuilder text=new StringBuilder();
            for (int i=0;i<6;i++) text.append(String.format(Locale.ROOT,"%02X",digest[i]));
            String match=text.toString();
            ui.a.runOnUiThread(()->verify(s,match));
            s.setSoTimeout(65000);
            error="电脑拒绝、已断开或配对超时。";
            JSONObject reply=read(in);
            String token=reply.optString("token");
            if (!confirmed || !"paired".equals(reply.optString("type")) || !token.matches("[A-Za-z0-9_-]{43}"))
                throw new IOException();
            ui.a.runOnUiThread(()->{
                if (cancelled || !ui.a.foreground) return;
                cancel();
                ui.a.pair("CR1:"+ip+":47653:"+pin+":"+token);
            });
        } catch (Exception e) {
            String message=error;
            ui.a.runOnUiThread(()->{
                if (cancelled) return;
                confirmed=false;
                number.setVisibility(android.view.View.GONE);
                note.setText(message);
                address.setEnabled(true);
                action.setText("重试");
                action.setOnClickListener(v->start());
                action.setEnabled(true);
            });
        }
    }

    private void verify(SSLSocket s,String code) {
        if (cancelled) return;
        number.setText(code.substring(0,4)+"  "+code.substring(4,8)+"  "+code.substring(8));
        number.setVisibility(android.view.View.VISIBLE);
        note.setText("请与电脑上的核对码逐位比对。两端都同意后才会连接，60 秒内有效。");
        action.setText("一致，同意配对");
        action.setEnabled(true);
        action.setOnClickListener(v->{
            confirmed=true;
            action.setEnabled(false);
            note.setText("正在等待电脑确认…");
            new Thread(()->{
                try { Link.write(s,obj("op","confirm","code",code).toString()); }
                catch (IOException e) { Link.close(s); }
            },"ConfirmIP").start();
        });
    }
}
