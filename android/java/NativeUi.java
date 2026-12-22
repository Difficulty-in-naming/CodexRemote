package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.*;

final class NativeUi extends Views {
    final Map<String,JSONObject> rows=new LinkedHashMap<>();
    final LinearLayout home, chat, offline, pair;
    final TextView connection, heading, group, create;
    final View other;
    final Transcript transcript;
    final ChatMedia media;
    final Composer composer;
    final Preferences settings;
    IpPairing pairing;
    final ListView list;
    final EditText query;
    final Chats adapter=new Chats();
    private final Set<String> expanded=new HashSet<>();
    String current="", project="", pending="", documentKey="";
    boolean connected,compact,fresh,canPick,canPredict,queueActions,expandedReady;
    JSONObject menu;

    NativeUi(Main a) {
        super(a);
        settings=new Preferences(this);
        pair=column();
        pair.setGravity(Gravity.CENTER);
        pad(pair,26,20);
        TextView mark=title("❯_",29);
        mark.setBackground(rounded(SURFACE,22));
        pad(mark,21,16);
        pair.addView(mark);
        space(pair,20);
        pair.addView(title("连接电脑",25));
        TextView note=text("打开电脑上的「Codex 远程连接」\n手机和电脑需在同一局域网或私人 VPN",14,MUTED);
        note.setGravity(Gravity.CENTER);
        put(pair,note,16);
        TextView scan=button("扫码连接",a::scan);
        scan.setBackground(rounded(WHITE,24));
        scan.setTextColor(0xff171717);
        pair.addView(scan,dp(236),dp(48));
        LinearLayout options=row();
        options.addView(button("输入 IP 连接",()->pairByIp(false)));
        options.addView(button("CF 连接",()->pairByIp(true)));
        pair.addView(options);
        pair.addView(button("粘贴配对码",this::manual));
        pair.addView(button("设置",settings::show));
        flex(this,pair);
        offline=row();
        offline.setBackgroundColor(SURFACE);
        connection=text("正在连接电脑…",13,MUTED);
        pad(connection,14,4);
        flex(offline,connection);
        offline.addView(button("重新配对",this::forget));
        addView(offline,FILL,FIT);
        home=column();
        flex(this,home);
        LinearLayout bar=row();
        bar.setPadding(dp(18),dp(7),dp(6),dp(5));
        flex(bar,title("所有聊天",23));
        query=edit("搜索聊天或项目");
        watch(query,s->adapter.refresh());
        bar.addView(icon("⌕","搜索聊天",this::search));
        create=icon("＋","新建聊天",this::projects);
        bar.addView(create);
        bar.addView(icon("⚙︎","设置",settings::show));
        home.addView(bar);
        query.setVisibility(GONE);
        LayoutParams search=new LayoutParams(FILL,FIT);
        search.setMargins(dp(15),0,dp(15),dp(10));
        home.addView(query,search);
        list=new ListView(a);
        list.setSelector(android.R.color.transparent);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setOnItemClickListener((v,item,i,id)->adapter.open(i));
        list.setOnItemLongClickListener((v,item,i,id)->adapter.actions(i));
        flex(home,list);
        chat=column();
        chat.setBackgroundColor(0xff131313);
        flex(this,chat);
        LinearLayout top=row();
        pad(top,4,4);
        top.addView(icon("‹","返回",this::home));
        other=dot();
        top.addView(other,dp(9),dp(9));
        LinearLayout title=column();
        heading=title("",16);
        group=text("",12,MUTED);
        heading.setGravity(Gravity.CENTER);
        group.setGravity(Gravity.CENTER);
        group.setSingleLine();
        title.addView(heading);
        title.addView(group);
        flex(top,title);
        top.addView(icon("⚙︎","设置",settings::show));
        top.addView(icon("⋯","会话操作",()->actions(current)));
        chat.addView(top,FILL,dp(58));
        media=new ChatMedia(this);
        transcript=new Transcript(this);
        flex(chat,transcript.scroll);
        chat.addView(transcript.bottom);
        composer=new Composer(this);
        chat.addView(composer,FILL,FIT);
        create.setEnabled(false);
        home.setVisibility(GONE);
        chat.setVisibility(GONE);
        pair.setVisibility(GONE);
        offline.setVisibility(GONE);
    }

    protected void onMeasure(int width,int height) {
        int side=Math.max(0,(MeasureSpec.getSize(width)-dp(760))/2);
        if (getPaddingLeft()!=side) setPadding(side,0,side,0);
        super.onMeasure(width,height);
    }

    void send(String op,Object... fields) {
        Link link=Link.instance;
        if (link==null) { toast("请先连接电脑"); return; }
        JSONObject request=obj("op",op,"id",current);
        try {
            for (int i=0;i<fields.length;i+=2) request.put((String)fields[i],fields[i+1]);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        link.request(request.toString());
    }

    void activate(String target) {
        if (!a.prefs.contains("code")) { pair.setVisibility(VISIBLE); return; }
        pair.setVisibility(GONE);
        if (!target.isEmpty()) pending=target;
        if (!fresh && current.isEmpty()) home.setVisibility(VISIBLE);
        if (!connected) offline.setVisibility(VISIBLE);
        if (pending.isEmpty()) a.visible(current);
        if (connected && !compact) send("open");
        if (home.getVisibility()==VISIBLE) adapter.tick();
        settings.refresh();
        media.refresh();
    }

    void pause() {
        removeCallbacks(adapter.clock);
        media.pause();
        if (pairing!=null) pairing.cancel();
    }
    void destroy() { pause(); media.destroy(); settings.close(); }

    boolean back() {
        if (chat.getVisibility()==VISIBLE) home();
        else if (query.getVisibility()==VISIBLE) search();
        else return false;
        return true;
    }

    void pairByIp(boolean mesh) {
        settings.close();
        pairing=new IpPairing(this,mesh);
        pairing.show();
    }

    private void manual() {
        EditText field=edit("电脑上复制的配对码");
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        new AlertDialog.Builder(a).setTitle("粘贴配对码").setView(field)
                .setNegativeButton("取消",null).setPositiveButton("连接",(d,i)->a.pair(field.getText().toString().trim())).show();
    }
    private void forget() {
        a.forget();
        clearSession();
    }

    void clearSession() {
        media.clear();
        connected=fresh=compact=canPick=canPredict=expandedReady=false;
        rows.clear(); expanded.clear();
        pending=project=current="";
        menu=null;
        transcript.clear();
        composer.reset();
        offline.setVisibility(GONE);
        home.setVisibility(GONE);
        chat.setVisibility(GONE);
        pair.setVisibility(VISIBLE);
        pause();
    }

    private void search() {
        boolean open=query.getVisibility()!=VISIBLE;
        query.setVisibility(open?VISIBLE:GONE);
        if (!open) query.setText("");
        keyboard(query,open);
    }

    private void projects() {
        LinkedHashMap<String,String> names=new LinkedHashMap<>();
        for (JSONObject row:rows.values()) names.put(str(row,"project"),str(row,"group"));
        names.put("-","未归入项目");
        List<String> keys=new ArrayList<>(names.keySet());
        new AlertDialog.Builder(a).setTitle("在哪个项目新建聊天？")
                .setItems(names.values().toArray(new String[0]),(d,i)->open("",keys.get(i))).show();
    }

    private void actions(String id) {
        if (id.isEmpty()) return;
        new AlertDialog.Builder(a).setTitle(str(rows.get(id),"name")).setItems(
                new String[]{"复制深度链接","复制会话 ID"},(d,i)->a.copyChat(id,i==0)).show();
    }

    private void home() {
        media.clear();
        keyboard(composer.input,false);
        current=project=pending=documentKey="";
        fresh=false;
        a.visible("");
        chat.setVisibility(GONE);
        home.setVisibility(VISIBLE);
        menu=null;
        if (connected) send("open");
        adapter.refresh();
        adapter.tick();
    }

    void open(String id,String key) {
        removeCallbacks(adapter.clock);
        media.clear();
        keyboard(query,false);
        pending=documentKey="";
        current=id;
        project=key;
        fresh=id.isEmpty();
        menu=null;
        a.visible(id);
        chat.setVisibility(VISIBLE);
        home.setVisibility(GONE);
        transcript.clear();
        composer.reset();
        header();
        if (connected && a.foreground) {
            send("open");
            if (canPick) send("models");
        }
        if (fresh) keyboard(composer.input,true);
    }

    JSONObject thread() { return rows.get(current); }
    String draftKey() { return fresh?"new:"+project:current; }
    void header() {
        boolean unread=false;
        for (JSONObject r:rows.values()) {
            if (!str(r,"id").equals(current) && !running(r) && a.unread(str(r,"id"),str(r,"turn"))) {
                unread=true;
                break;
            }
        }
        other.setVisibility(unread?VISIBLE:INVISIBLE);
        heading.setText(fresh?"新聊天":str(thread(),"name"));
        String name=str(thread(),"group");
        if (fresh) for (JSONObject r:rows.values()) if (project.equals(str(r,"project"))) {
            name=str(r,"group"); break;
        }
        group.setText(name.isEmpty()?"未归入项目":name);
    }

    private void catalog(JSONObject m) {
        boolean reconnect=!connected;
        if ("list".equals(str(m,"type"))) {
            rows.clear();
            connected=true;
            compact=m.optBoolean("compact");
            canPick=m.optBoolean("modelPicker");
            canPredict=m.optBoolean("predictions");
            queueActions=m.optBoolean("queueActions");
            offline.setVisibility(GONE);
            create.setEnabled(true);
            media.refresh();
        }
        JSONArray changes=array(m,"rows"), removed=array(m,"removed");
        for (int i=0;i<removed.length();i++) rows.remove(removed.optString(i));
        for (int i=0;i<changes.length();i++) {
            JSONObject row=changes.optJSONObject(i);
            rows.put(str(row,"id"),row);
        }
        if (!expandedReady && !rows.isEmpty()) {
            if (a.prefs.contains("expanded")) expanded.addAll(a.prefs.getStringSet("expanded",Collections.emptySet()));
            else for (JSONObject row:rows.values()) {
                expanded.add(str(row,"project"));
                if (expanded.size()==2) break;
            }
            expandedReady=true;
        }
        if (!pending.isEmpty() && rows.containsKey(pending)) { open(pending,""); return; }
        if (!current.isEmpty() && thread()==null && !composer.waiting()) {
            home();
            toast("聊天已归档或不可用");
        } else if (chat.getVisibility()==VISIBLE) {
            header();
            if (reconnect && !compact && !fresh) send("open");
            if (canPick && (reconnect || menu==null && "list".equals(str(m,"type")))) send("models");
            composer.update();
        } else {
            adapter.refresh();
            if (reconnect) adapter.tick();
        }
    }

    void queue(JSONArray items) { composer.queue(items); }

    void document(String key) {
        if (!connected) { toast("请先连接电脑"); return; }
        documentKey=key;
        send("document","key",key);
    }

    void receive(JSONObject m) {
        String id=str(m,"id"), type=str(m,"type"), message=str(m,"message");
        boolean same=current.equals(id);
        switch (type) {
            case "paired": activate(""); return;
            case "ready":
                if (a.foreground) send("open","sync",true,"follow",transcript.following);
                return;
            case "offline":
                connected=false;
                media.pause();
                menu=null;
                create.setEnabled(false);
                if (a.prefs.contains("code")) {
                    offline.setVisibility(VISIBLE);
                    connection.setText(message);
                }
                composer.offline();
                settings.localStatus("");
                return;
            case "list": case "rows": catalog(m); return;
            case "models":
                if (same) {
                    menu=m;
                    composer.models();
                    settings.refresh();
                }
                return;
            case "alerts": settings.refresh(); return;
            case "install": settings.status(message); return;
            case "update": settings.offer(str(m,"version"),false); return;
            case "sent": case "withdrawn": case "steered": composer.receipt(m); return;
            case "error":
                if (str(m,"op").endsWith("Update")) settings.localStatus(message);
                else composer.error(m);
                transcript.olderBusy(false);
                return;
        }
        if (!same || chat.getVisibility()!=VISIBLE) return;
        switch (type) {
            case "document":
                if (!documentKey.equals(str(m,"key"))) break;
                documentKey="";
                if (m.has("error")) { toast(str(m,"error")); break; }
                String file=str(m,"name"), body=str(m,"text");
                LinearLayout content=column();
                if (file.toLowerCase(Locale.ROOT).endsWith(".md")) new Markup(this).render(content,body,false);
                else content.addView(text(body.isEmpty()?"空文档":body,font,WHITE));
                dialog(file,content);
                break;
            case "usage": composer.usage(m); break;
            case "prediction": composer.predicted(m); break;
            case "page": case "older":
                transcript.page(m);
                composer.update();
                break;
            case "delta":
                try { transcript.delta(m); }
                catch (JSONException e) { send("open","follow",transcript.following); }
                composer.update();
                break;
        }
    }

    private final class Chats extends BaseAdapter {
        final List<JSONObject> entries=new ArrayList<>();
        final Map<String,List<JSONObject>> groups=new LinkedHashMap<>();
        final Runnable clock=this::tick;
        void tick() {
            removeCallbacks(clock);
            if (!a.foreground || home.getVisibility()!=VISIBLE) return;
            for (int i=0;i<list.getChildCount();i++) {
                View v=list.getChildAt(i);
                if (v.getTag() instanceof TextView) {
                    TextView time=(TextView)v.getTag();
                    String label=when((long)time.getTag());
                    if (!label.contentEquals(time.getText())) time.setText(label);
                }
            }
            postDelayed(clock,60000);
        }
        void refresh() {
            String q=query.getText().toString().trim().toLowerCase(Locale.ROOT);
            entries.clear();
            groups.clear();
            List<JSONObject> sorted=new ArrayList<>(rows.values());
            sorted.sort((l,r)->Long.compare(r.optLong("at"),l.optLong("at")));
            for (JSONObject row:sorted) {
                if (!(str(row,"name")+" "+str(row,"group")).toLowerCase(Locale.ROOT).contains(q)) continue;
                groups.computeIfAbsent(str(row,"project"),k->new ArrayList<>()).add(row);
            }
            for (Map.Entry<String,List<JSONObject>> group:groups.entrySet()) {
                boolean show=!q.isEmpty() || expanded.contains(group.getKey());
                entries.add(obj("key",group.getKey(),"expanded",show));
                if (show) entries.addAll(group.getValue());
            }
            if (entries.isEmpty() && connected) entries.add(obj("empty",q.isEmpty()?"还没有聊天，点右上角新建":"没有匹配的聊天"));
            notifyDataSetChanged();
        }
        public int getCount() { return entries.size(); }
        public JSONObject getItem(int i) { return entries.get(i); }
        public long getItemId(int i) { return i; }
        public boolean isEnabled(int i) { return !getItem(i).has("empty"); }
        public void open(int i) {
            JSONObject item=getItem(i);
            if (item.has("id")) { NativeUi.this.open(str(item,"id"),""); return; }
            String k=str(item,"key");
            if (!query.getText().toString().isEmpty()) {
                expanded.clear();
                expanded.add(k);
                search();
            } else if (!expanded.remove(k)) expanded.add(k);
            a.prefs.edit().putStringSet("expanded",new HashSet<>(expanded)).apply();
            refresh();
        }
        public boolean actions(int i) {
            if (!getItem(i).has("id")) return false;
            NativeUi.this.actions(str(getItem(i),"id"));
            return true;
        }
        String when(long at) {
            long minutes=(System.currentTimeMillis()/1000-at)/60;
            if (minutes<1) return "刚刚";
            if (minutes<60) return minutes+" 分钟";
            if (minutes<1440) return minutes/60+" 小时";
            return android.text.format.DateFormat.format("M/d",at*1000).toString();
        }
        public View getView(int i,View recycled,ViewGroup parent) {
            JSONObject item=getItem(i);
            if (item.has("empty")) {
                TextView v=text(str(item,"empty"),font,MUTED);
                pad(v,24,30);
                return v;
            }
            boolean header=item.has("key"), show=item.optBoolean("expanded");
            boolean last=i+1==getCount() || getItem(i+1).has("key");
            LinearLayout wrap=column(), line=row();
            wrap.setPadding(dp(14),0,dp(14),last?dp(12):0);
            int top=header?dp(15):0, bot=last?dp(15):0;
            GradientDrawable bg=rounded(header?0xff222225:0xff1d1d20,0);
            bg.setCornerRadii(new float[]{top,top,top,top,bot,bot,bot,bot});
            line.setBackground(bg);
            line.setMinimumHeight(dp(header?50:46));
            pad(line,15,6);
            wrap.addView(line);
            if (header) {
                List<JSONObject> items=groups.get(str(item,"key"));
                boolean busy=false, blue=false;
                for (JSONObject r:items) {
                    busy|=running(r);
                    blue|=a.unread(str(r,"id"),str(r,"turn"));
                }
                line.addView(text(show?"⌄":"›",19,MUTED),dp(26),FIT);
                flex(line,title(str(items.get(0),"group"),font+1));
                if (!show && blue) { line.addView(dot(),dp(9),dp(9)); space(line,8); }
                if (!show && busy) { line.addView(new Ring(),dp(16),dp(16)); space(line,8); }
                line.addView(text(String.valueOf(items.size()),font-1,MUTED));
            } else {
                FrameLayout slot=new FrameLayout(a);
                if (running(item)) slot.addView(new Ring(),new FrameLayout.LayoutParams(dp(16),dp(16),Gravity.CENTER));
                else if (a.unread(str(item,"id"),str(item,"turn"))) slot.addView(dot(),new FrameLayout.LayoutParams(dp(9),dp(9),Gravity.CENTER));
                line.addView(slot,dp(17),dp(18));
                space(line,10);
                TextView name=text(str(item,"name"),font,WHITE);
                name.setSingleLine();
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                flex(line,name);
                space(line,8);
                TextView time=text(when(item.optLong("at")),Math.max(12,font-2),MUTED);
                time.setTag(item.optLong("at"));
                wrap.setTag(time);
                line.addView(time);
            }
            return wrap;
        }
    }

    void resizeFont(int size) {
        font=size;
        a.prefs.edit().putInt("fontSize",font).apply();
        composer.restyle();
        transcript.restyle();
        adapter.refresh();
    }
}
