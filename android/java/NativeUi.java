package studio.minigames.codexremote;

import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.*;

final class NativeUi extends Views {
    final Map<String,JSONObject> rows=new LinkedHashMap<>();
    final LinearLayout home, chat, offline, searchBar, codeForm;
    final FrameLayout pair;
    final ImageView create, more;
    final TextView connection, computer, heading, group, pageTitle, recentTab, projectTab;
    private static final int PAGE_SIZE=20;
    private boolean recent=true;
    private int recentLimit=PAGE_SIZE;
    // A desktop-owned chat can still report the previous turn after accepting a send.
    private static final class Start {
        final long at=System.currentTimeMillis();
        final String previousTurn;
        String queuedId="";
        Start(JSONObject row) { previousTurn=str(row,"turn"); }
    }
    private final Map<String,Start> localStarts=new HashMap<>();
    private boolean returnToTop;
    final View other;
    final Transcript transcript;
    final ChatMedia media;
    WebPage browser;
    Terminal terminal;
    GamePlay game;
    final Composer composer;
    final QuestionCard questions;
    private JSONObject waiting=new JSONObject();
    final Preferences settings;
    IpPairing pairing;
    final ListView list;
    final EditText query;
    final Chats adapter=new Chats();
    private final Set<String> expanded=new HashSet<>();
    String current="", project="", pending="", documentKey="";
    boolean connected,compact,fresh,canPick,canPredict,queueActions,directSteer,expandedReady;
    JSONObject menu;

    NativeUi(Main a) {
        super(a);
        settings=new Preferences(this);
        pair=new FrameLayout(a);
        ScrollView welcome=new ScrollView(a);
        welcome.setFillViewport(true);
        LinearLayout center=column();
        center.setGravity(Gravity.CENTER);
        center.setPadding(dp(24),dp(64),dp(24),dp(32));
        welcome.addView(center,FILL,FIT);
        pair.addView(welcome,FILL,FILL);
        ImageView gear=tool(R.drawable.ic_gear,"设置",settings::show);
        FrameLayout.LayoutParams corner=new FrameLayout.LayoutParams(dp(44),dp(44),Gravity.TOP|Gravity.END);
        corner.setMargins(0,dp(10),dp(7),0);
        pair.addView(gear,corner);
        ImageView mark=new ImageView(a);
        mark.setImageResource(R.drawable.icon);
        center.addView(mark,dp(72),dp(72));
        space(center,24);
        center.addView(title("连接电脑",24));
        TextView note=text("打开电脑上的「Codex 远程连接」\n用移动数据也能扫「跨网二维码」",14,MUTED);
        note.setGravity(Gravity.CENTER);
        note.setLineSpacing(dp(5),1.1f);
        put(center,note,16);
        space(center,16);
        LinearLayout scan=row();
        scan.setBackground(rounded(WHITE,25));
        scan.setGravity(Gravity.CENTER);
        scan.addView(symbol(R.drawable.ic_qr,22,0xff141414));
        space(scan,9);
        TextView button=title("扫码连接",15);
        button.setTextColor(0xff141414);
        scan.addView(button);
        click(scan,a::scan);
        center.addView(scan,Math.min(dp(340),getResources().getDisplayMetrics().widthPixels-dp(48)),dp(50));
        LinearLayout options=row();
        options.addView(button("输入 IP 连接",this::pairByIp));
        center.addView(options);
        codeForm=row();
        EditText code=edit("电脑上复制的配对码");
        code.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        code.setSaveEnabled(false);
        flex(codeForm,code);
        codeForm.addView(button("连接",()->{
            String value=code.getText().toString().trim();
            code.setText("");
            keyboard(code,false);
            a.pair(value);
        }));
        codeForm.setVisibility(GONE);
        TextView manual=button("粘贴配对码",()->{
            boolean open=codeForm.getVisibility()!=VISIBLE;
            codeForm.setVisibility(open?VISIBLE:GONE);
            keyboard(code,open);
        });
        manual.setTextColor(MUTED);
        center.addView(manual);
        center.addView(codeForm,FILL,FIT);
        flex(this,pair);
        offline=row();
        offline.setBackgroundColor(SURFACE);
        connection=text("正在连接电脑…",13,MUTED);
        pad(connection,14,4);
        flex(offline,connection);
        offline.addView(button("切换电脑",settings::computers));
        addView(offline,FILL,FIT);
        home=column();
        flex(this,home);
        LinearLayout bar=row();
        bar.setPadding(dp(17),dp(12),dp(7),dp(10));
        pageTitle=title("所有聊天",Math.min(29,Math.max(21,font*1.66f)));
        pageTitle.setLetterSpacing(-.025f);
        LinearLayout titles=column();
        titles.addView(pageTitle);
        computer=text("",13,MUTED);
        computer.setSingleLine();
        computer.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titles.addView(computer);
        click(titles,settings::computers);
        flex(bar,titles);
        query=edit("搜索聊天或项目");
        watch(query,s->resetList());
        bar.addView(tool(R.drawable.ic_glass,"搜索聊天",this::search));
        bar.addView(tool(R.drawable.ic_term,"远程终端",this::terminal));
        create=tool(R.drawable.ic_edit,"新建聊天",this::projects);
        bar.addView(create);
        bar.addView(tool(R.drawable.ic_gear,"设置",settings::show));
        home.addView(bar);
        searchBar=row();
        searchBar.setPadding(dp(15),0,dp(10),dp(10));
        flex(searchBar,query);
        space(searchBar,9);
        searchBar.addView(button("取消",this::search));
        searchBar.setVisibility(GONE);
        home.addView(searchBar,FILL,FIT);
        LinearLayout tabs=row();
        tabs.setBackground(rounded(0xff1d1d1f,14));
        pad(tabs,3,3);
        recentTab=button("最近",()->showRecent(true));
        projectTab=button("按项目",()->showRecent(false));
        flex(tabs,recentTab);
        flex(tabs,projectTab);
        LinearLayout.LayoutParams tabLayout=new LinearLayout.LayoutParams(FILL,FIT);
        tabLayout.setMargins(dp(15),0,dp(15),dp(8));
        home.addView(tabs,tabLayout);
        styleTabs();
        list=new ListView(a);
        list.setSelector(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x22ffffff),null,rounded(WHITE,15)));
        list.setDrawSelectorOnTop(true);
        list.setDivider(null);
        list.setPadding(0,dp(4),0,dp(18));
        list.setClipToPadding(false);
        list.setVerticalScrollBarEnabled(false);
        list.setAdapter(adapter);
        list.setOnItemClickListener((v,item,i,id)->adapter.open(i));
        list.setOnItemLongClickListener((v,item,i,id)->adapter.actions(i));
        flex(home,list);
        chat=column();
        chat.setBackgroundColor(0xff16181b);
        flex(this,chat);
        LinearLayout top=row();
        top.setPadding(dp(3),dp(9),dp(5),dp(10));
        FrameLayout back=new FrameLayout(a);
        ImageView arrow=tool(R.drawable.ic_chev,"返回",this::home);
        arrow.setRotation(180);
        back.addView(arrow,dp(44),dp(44));
        other=dot();
        FrameLayout.LayoutParams badge=new FrameLayout.LayoutParams(dp(9),dp(9),Gravity.TOP|Gravity.END);
        badge.setMargins(0,dp(6),dp(4),0);
        back.addView(other,badge);
        top.addView(back,dp(44),dp(44));
        LinearLayout title=column();
        heading=title("",font*1.09f);
        group=text("",Math.max(12,font*.84f),MUTED);
        heading.setGravity(Gravity.CENTER);
        group.setGravity(Gravity.CENTER);
        group.setSingleLine();
        group.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.addView(heading);
        space(title,3);
        title.addView(group);
        flex(top,title);
        top.addView(tool(R.drawable.ic_game,"Unity 试玩",()->{
            if (!connected || current.isEmpty()) { toast("请先连接电脑并打开 Unity 项目会话"); return; }
            if (game==null) {
                game=new GamePlay(this);
                game.show();
            }
        }));
        top.addView(tool(R.drawable.ic_term,"远程终端",this::terminal));
        top.addView(tool(R.drawable.ic_gear,"设置",settings::show));
        more=tool(R.drawable.ic_more,"会话操作",()->actions(current));
        top.addView(more);
        top.setMinimumHeight(dp(65));
        chat.addView(top,FILL,FIT);
        media=new ChatMedia(this);
        transcript=new Transcript(this);
        FrameLayout history=new FrameLayout(a);
        history.addView(transcript.scroll,FILL,FILL);
        history.addView(transcript.loading,new FrameLayout.LayoutParams(FIT,FIT,Gravity.CENTER));
        FrameLayout.LayoutParams jump=new FrameLayout.LayoutParams(dp(38),dp(38),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        jump.bottomMargin=dp(4);
        history.addView(transcript.bottom,jump);
        flex(chat,history);
        LinearLayout.LayoutParams progress=new LinearLayout.LayoutParams(FIT,FIT);
        progress.gravity=Gravity.CENTER_HORIZONTAL;
        progress.setMargins(dp(12),dp(3),dp(12),0);
        chat.addView(transcript.progress,progress);
        questions=new QuestionCard(this);
        LinearLayout.LayoutParams card=new LinearLayout.LayoutParams(FILL,FIT);
        card.setMargins(dp(15),dp(4),dp(15),0);
        chat.addView(questions,card);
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

    private void terminal() {
        if (!connected) { toast("请先连接电脑"); return; }
        if (terminal==null) {
            terminal=new Terminal(this);
            terminal.show();
        }
    }

    void browse(android.net.Uri url) {
        if (browser!=null) return;
        if (android.webkit.WebView.getCurrentWebViewPackage()==null) {
            toast("系统 WebView 不可用，请使用系统浏览器");
            WebPage.menu(this,url,null);
            return;
        }
        browser=new WebPage(this,url);
        browser.showPage();
    }

    void activate(String target) {
        if (game!=null && !target.isEmpty()) game.dismiss();
        if (browser!=null) {
            if (!target.isEmpty()) browser.dispose();
            else browser.web.onResume();
        }
        if (!a.prefs.contains("code")) { pair.setVisibility(VISIBLE); return; }
        pair.setVisibility(GONE);
        codeForm.setVisibility(GONE);
        computer.setText(Computers.label(a.prefs)+" ▾");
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
        if (game!=null) game.dismiss();
        if (browser!=null) browser.web.onPause();
        removeCallbacks(adapter.clock);
        media.pause();
        if (pairing!=null) pairing.cancel();
    }
    void destroy() {
        if (terminal!=null) terminal.close();
        if (browser!=null) browser.dispose();
        pause(); media.destroy(); settings.close();
    }

    boolean back() {
        if (browser!=null) { browser.back(); return true; }
        if (questions.expanded()) { questions.expand(false); return true; }
        if (pair.getVisibility()==VISIBLE && codeForm.getVisibility()==VISIBLE) {
            codeForm.setVisibility(GONE);
        } else if (chat.getVisibility()==VISIBLE) home();
        else if (searchBar.getVisibility()==VISIBLE) search();
        else return false;
        return true;
    }

    void pairByIp() {
        settings.close();
        pairing=new IpPairing(this);
        pairing.show();
    }

    void clearSession() {
        if (terminal!=null) terminal.close();
        if (browser!=null) browser.dispose();
        media.clear();
        connected=fresh=compact=canPick=canPredict=expandedReady=false;
        rows.clear();
        expanded.clear();
        query.setText("");
        searchBar.setVisibility(GONE);
        create.setEnabled(false);
        connection.setText("正在连接电脑…");
        localStarts.clear();
        returnToTop=false;
        recentLimit=PAGE_SIZE;
        waiting=new JSONObject();
        questions.display(null);
        pending=project=current=documentKey="";
        menu=null;
        transcript.cache.evictAll();
        transcript.clear();
        composer.offline();
        composer.reset();
        offline.setVisibility(GONE);
        home.setVisibility(GONE);
        chat.setVisibility(GONE);
        pair.setVisibility(VISIBLE);
        pause();
    }

    private void styleTabs() {
        for (TextView tab:new TextView[]{recentTab,projectTab}) {
            boolean selected=(tab==recentTab)==recent;
            tab.setSelected(selected);
            tab.setTextSize(font);
            tab.setTextColor(selected?WHITE:MUTED);
            tab.setBackground(selected?rounded(0xff38383b,11):null);
        }
    }

    private void showRecent(boolean value) {
        if (recent==value) return;
        recent=value;
        styleTabs();
        resetList();
    }

    private void resetList() {
        recentLimit=PAGE_SIZE;
        adapter.refresh();
        list.setSelection(0);
    }

    private void search() {
        boolean open=searchBar.getVisibility()!=VISIBLE;
        searchBar.setVisibility(open?VISIBLE:GONE);
        if (!open) query.setText("");
        keyboard(query,open);
    }

    private void projects() {
        LinkedHashMap<String,String> names=new LinkedHashMap<>();
        for (JSONObject row:rows.values()) names.put(str(row,"project"),str(row,"group"));
        names.put("-","未归入项目");
        Sheet sheet=new Sheet("在哪个项目新建聊天？","取消",.80f);
        names.forEach((key,name)->sheet.item(name,"",R.drawable.ic_folder,false,()->open("",key)));
        sheet.show();
    }

    void actions(String id) {
        if (!rows.containsKey(id)) return;
        Sheet sheet=new Sheet(str(rows.get(id),"name"),"取消",.80f);
        sheet.item("复制深度链接","",R.drawable.ic_link,false,()->a.copyChat(id,true));
        sheet.item("复制会话 ID","",R.drawable.ic_copy,false,()->a.copyChat(id,false));
        sheet.show();
    }

    private void home() {
        if (terminal!=null) terminal.close();
        questions.display(null);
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
        if (recent && returnToTop) list.setSelection(0);
        returnToTop=false;
        adapter.tick();
    }

    void open(String id,String key) {
        if (terminal!=null) terminal.close();
        removeCallbacks(adapter.clock);
        media.clear();
        keyboard(query,false);
        pending=documentKey="";
        if (!current.equals(id)) questions.display(null);
        current=id;
        project=key;
        fresh=id.isEmpty();
        menu=null;
        a.visible(id);
        chat.setVisibility(VISIBLE);
        home.setVisibility(GONE);
        if (connected && a.foreground) {
            send("open","recent",!fresh);
            if (canPick) send("models");
        }
        transcript.open(id);
        composer.reset();
        header();
        if (fresh) keyboard(composer.input,true);
    }

    void starting(String id) {
        if (id.isEmpty()) return;
        localStarts.put(id,new Start(rows.get(id)));
        if (home.getVisibility()==VISIBLE) {
            adapter.refresh();
            if (recent) list.setSelection(0);
        } else returnToTop=true;
    }

    void queuedStart(String id,String key) {
        if (!localStarts.containsKey(id)) starting(id);
        Start start=localStarts.get(id);
        if (start!=null) start.queuedId=key;
    }

    void cancelStart(String id) {
        if (localStarts.remove(id)==null) return;
        if (current.equals(id)) returnToTop=false;
        if (home.getVisibility()==VISIBLE) adapter.refresh();
    }

    boolean thinking(JSONObject row) {
        return running(row) || localStarts.containsKey(str(row,"id"));
    }

    private long activityTime(JSONObject row) {
        Start start=localStarts.get(str(row,"id"));
        long at=row.optLong("at")*1000L;
        return start==null?at:Math.max(at,start.at);
    }

    JSONObject thread() { return rows.get(current); }
    String draftKey() { return fresh?"new:"+project:current; }
    void header() {
        boolean unread=false;
        for (JSONObject r:rows.values()) {
            if (!str(r,"id").equals(current) && !thinking(r) && a.unread(str(r,"id"),str(r,"turn"))) {
                unread=true;
                break;
            }
        }
        other.setVisibility(unread?VISIBLE:INVISIBLE);
        more.setVisibility(fresh?GONE:VISIBLE);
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
            directSteer=m.optBoolean("directSteer");
            settings.refresh();
            offline.setVisibility(GONE);
            create.setEnabled(true);
            media.refresh();
        }
        JSONArray changes=array(m,"rows"), removed=array(m,"removed");
        for (int i=0;i<removed.length();i++) {
            String id=removed.optString(i);
            rows.remove(id);
            transcript.cache.remove(id);
            localStarts.remove(id);
        }
        for (int i=0;i<changes.length();i++) {
            JSONObject row=changes.optJSONObject(i);
            String id=str(row,"id");
            rows.put(id,row);
            Start start=localStarts.get(id);
            if (start!=null && (running(row) || !start.previousTurn.equals(str(row,"turn")))) localStarts.remove(id);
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
            if (canPick && (reconnect || "list".equals(str(m,"type")))) send("models");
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
            case "ready":
                if (a.foreground) send("open","sync",true,"follow",transcript.following);
                return;
            case "offline":
                connected=false;
                localStarts.clear();
                if (home.getVisibility()==VISIBLE) adapter.refresh();
                media.pause();
                menu=null;
                create.setEnabled(false);
                if (a.prefs.contains("code")) {
                    offline.setVisibility(VISIBLE);
                    connection.setText(message);
                }
                questions.retry();
                composer.offline();
                settings.refresh();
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
            case "questions":
                waiting=m.optJSONObject("pending");
                if (home.getVisibility()==VISIBLE) adapter.refresh();
                if (same) questions.display(m.optJSONObject("prompt"));
                return;
            case "routes":
                computer.setText(Computers.label(a.prefs)+" ▾");
                settings.refresh();
                return;
            case "alerts": settings.refresh(); return;
            case "install": settings.status(message); return;
            case "update": settings.offer(str(m,"version"),false); return;
            case "withdrawn":
                Start start=localStarts.get(id);
                if (start!=null && start.queuedId.equals(str(m,"key"))) cancelStart(id);
                composer.receipt(m);
                return;
            case "sent": case "steered": composer.receipt(m); return;
            case "error":
                if (same && "open".equals(str(m,"op"))) transcript.loading.setVisibility(GONE);
                if (str(m,"op").endsWith("Update")) settings.localStatus(message);
                else if ("answer".equals(str(m,"op"))) { questions.retry(); toast(message); }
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
                Sheet doc=new Sheet(file,"关闭",.91f);
                doc.body.addView(content,FILL,FIT);
                doc.show();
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
            sorted.sort((l,r)->Long.compare(activityTime(r),activityTime(l)));
            for (JSONObject row:sorted) {
                if (!(str(row,"name")+" "+str(row,"group")).toLowerCase(Locale.ROOT).contains(q)) continue;
                if (recent) {
                    if (entries.size()==recentLimit) {
                        entries.add(obj("more",true));
                        break;
                    }
                    entries.add(row);
                } else groups.computeIfAbsent(str(row,"project"),k->new ArrayList<>()).add(row);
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
            if (item.has("more")) {
                recentLimit+=PAGE_SIZE;
                refresh();
                return;
            }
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
            java.time.LocalDate date=java.time.Instant.ofEpochSecond(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
            java.time.LocalDate today=java.time.LocalDate.now();
            if (today.equals(date)) return minutes/60+" 小时";
            if (today.minusDays(1).equals(date)) return "昨天";
            return (today.getYear()==date.getYear()?"":date.getYear()+"/")+date.getMonthValue()+"/"+date.getDayOfMonth();
        }
        public View getView(int i,View recycled,ViewGroup parent) {
            JSONObject item=getItem(i);
            if (item.has("more")) {
                TextView more=text("加载更多",font,BLUE);
                more.setGravity(Gravity.CENTER);
                more.setMinHeight(dp(48));
                return more;
            }
            if (item.has("empty")) {
                TextView v=text(str(item,"empty"),font,MUTED);
                v.setGravity(Gravity.CENTER);
                pad(v,20,54);
                return v;
            }
            boolean header=item.has("key"), show=item.optBoolean("expanded");
            boolean last=i+1==getCount() || getItem(i+1).has("key") || getItem(i+1).has("more");
            LinearLayout wrap=column(), line=row();
            wrap.setPadding(dp(15),0,dp(15),last?dp(12):0);
            int top=header || i==0?dp(15):0, bot=last?dp(15):0;
            GradientDrawable bg=rounded(0xff1d1d1f,0);
            bg.setCornerRadii(new float[]{top,top,top,top,bot,bot,bot,bot});
            LinearLayout section=column();
            section.setBackground(bg);
            section.setPadding(dp(17),0,dp(header?14:17),0);
            wrap.addView(section,FILL,FIT);
            boolean separated=!header && i>0 && !getItem(i-1).has("key");
            if (separated) divider(section,31);
            line.setMinimumHeight(dp(header?49:45)-(separated?Math.max(1,dp(.65f)):0));
            section.addView(line,FILL,FIT);
            if (header) {
                List<JSONObject> items=groups.get(str(item,"key"));
                boolean busy=false, blue=false;
                for (JSONObject r:items) {
                    busy|=thinking(r);
                    blue|=a.unread(str(r,"id"),str(r,"turn"));
                }
                line.addView(symbol(R.drawable.ic_folder,20,WHITE));
                space(line,11);
                flex(line,title(str(items.get(0),"group"),font*1.09f));
                space(line,8);
                if (!show && blue) { line.addView(dot(),dp(9),dp(9)); space(line,8); }
                if (!show && busy) { line.addView(new Ring(),dp(16),dp(16)); space(line,8); }
                line.addView(text(String.valueOf(items.size()),Math.max(12,font*.97f),MUTED));
                space(line,5);
                ImageView arrow=symbol(R.drawable.ic_chev,18,MUTED);
                arrow.setRotation(show?90:0);
                line.addView(arrow);
            } else {
                FrameLayout slot=new FrameLayout(a);
                if (waiting.has(str(item,"id"))) {
                    ImageView ask=symbol(R.drawable.ic_question,19,BLUE);
                    ask.setContentDescription("有问题待回答");
                    slot.addView(ask);
                } else if (thinking(item)) slot.addView(new Ring(),new FrameLayout.LayoutParams(dp(16),dp(16),Gravity.CENTER));
                else if (a.unread(str(item,"id"),str(item,"turn"))) slot.addView(dot(),new FrameLayout.LayoutParams(dp(9),dp(9),Gravity.CENTER));
                line.addView(slot,dp(20),dp(20));
                space(line,11);
                TextView name=text(str(item,"name"),font,WHITE);
                name.setSingleLine();
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                if (recent) {
                    LinearLayout labels=column();
                    pad(labels,0,10);
                    labels.addView(name);
                    TextView projectName=text(str(item,"group"),Math.max(12,font-2),MUTED);
                    projectName.setSingleLine();
                    projectName.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    labels.addView(projectName);
                    flex(line,labels);
                } else flex(line,name);
                space(line,8);
                long at=activityTime(item)/1000;
                TextView time=text(when(at),Math.max(12,font-2),MUTED);
                time.setTag(at);
                wrap.setTag(time);
                line.addView(time);
            }
            return wrap;
        }
    }

    void resizeFont(int size) {
        if (font==size) return;
        font=size;
        pageTitle.setTextSize(Math.min(29,Math.max(21,font*1.66f)));
        heading.setTextSize(font*1.09f);
        group.setTextSize(Math.max(12,font*.84f));
        query.setTextSize(font);
        styleTabs();
        a.prefs.edit().putInt("fontSize",font).apply();
        composer.restyle();
        transcript.restyle();
        adapter.refresh();
    }
}
