package studio.minigames.codexremote;

import android.view.*;
import android.widget.*;
import java.util.*;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class Transcript {
    private final NativeUi ui;
    final ScrollView scroll;
    private final LinearLayout content, outgoing;
    final ImageView bottom;
    private final TextView older;
    private final TreeMap<Long,JSONObject> turns=new TreeMap<>();
    private final Set<String> expanded=new HashSet<>();
    private final Map<String,LinearLayout> articles=new HashMap<>();
    private final Markup markdown;
    private JSONObject live, approval;
    private LinearLayout liveText, answer;
    boolean following=true;
    private int revision=-1;
    private boolean positioning;
    private String toggled;

    Transcript(NativeUi ui) {
        this.ui=ui;
        markdown=new Markup(ui);
        scroll=new ScrollView(ui.a);
        content=ui.column();
        outgoing=ui.column();
        ui.pad(content,16,6);
        scroll.addView(content);
        bottom=ui.tool(R.drawable.ic_up,"回到最新消息",this::end);
        bottom.setRotation(180);
        ui.pad(bottom,7,7);
        bottom.setBackground(ui.outlined(0xff292929,0xff444444,19));
        older=ui.button("查看更早的消息",()->{
            if (ui.connected && !turns.isEmpty()) {
                olderBusy(true);
                ui.send("more","before",turns.firstKey());
            }
        });
        older.setTextColor(MUTED);
        scroll.setOnScrollChangeListener((v,x,y,oldX,oldY)->{
            if (!positioning) follow(content.getHeight()-scroll.getHeight()-y<ui.dp(110));
        });
        scroll.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if (following && b-t!=ob-ot) end();
        });
        clear();
    }

    void clear() {
        revision=-1;
        live=approval=null;
        liveText=answer=null;
        turns.clear();
        articles.clear();
        expanded.clear();
        content.removeAllViews();
        content.addView(older);
        outgoing.removeAllViews();
        content.addView(outgoing);
        older.setVisibility(View.GONE);
        bottom.setVisibility(View.GONE);
        following=true;
    }

    JSONObject last() { return turns.isEmpty()?null:turns.lastEntry().getValue(); }
    void olderBusy(boolean busy) { older.setEnabled(!busy); }
    private void follow(boolean value) {
        bottom.setVisibility(value?View.GONE:View.VISIBLE);
        if (value==following) return;
        following=value;
        if (ui.compact && ui.a.foreground && ui.connected && !ui.current.isEmpty())
            ui.send("follow","enabled",value);
    }
    void end() {
        follow(true);
        scroll.post(()->scroll.scrollTo(0,content.getHeight()));
    }

    void page(JSONObject m) {
        boolean history="older".equals(str(m,"type"));
        JSONArray incoming=array(m,"turns");
        int top=scroll.getScrollY(), height=content.getHeight();
        if (!history) {
            revision=m.optInt("revision",-1);
            live=m.optJSONObject("live");
            approval=m.optJSONObject("approval");
            ui.queue(array(m,"queue"));
        }
        if (incoming.length()>0) {
            long first=incoming.optJSONObject(0).optLong("seq");
            if (!history && !turns.isEmpty() && first>turns.lastKey() && incoming.length()>=12) turns.clear();
            if (turns.isEmpty() || first<=turns.firstKey()) older.setVisibility(m.optBoolean("more")?View.VISIBLE:View.GONE);
        }
        olderBusy(false);
        for (int i=0;i<incoming.length();i++) {
            JSONObject item=incoming.optJSONObject(i);
            turns.put(item.optLong("seq"),item);
        }
        positioning=true;
        render();
        scroll.post(()->{
            if (history) scroll.scrollTo(0,Math.max(0,top+content.getHeight()-height));
            else if (following) scroll.scrollTo(0,content.getHeight());
            positioning=false;
            follow(content.getHeight()-scroll.getHeight()-scroll.getScrollY()<ui.dp(110));
        });
    }

    void delta(JSONObject m) throws JSONException {
        JSONObject turn=last();
        if (revision<0) return;
        if (turn==null || revision!=m.optInt("base") || !str(turn,"id").equals(str(m,"turn"))) {
            revision=-1;
            ui.send("open","follow",following);
            return;
        }
        revision++;
        JSONObject fields=m.optJSONObject("fields");
        if (fields!=null) for (Iterator<String> it=fields.keys();it.hasNext();) {
            String key=it.next();
            turn.put(key,fields.get(key));
        }
        if (m.has("stepsFrom")) {
            JSONArray steps=turn.getJSONArray("steps"), extra=m.getJSONArray("steps");
            int from=m.getInt("stepsFrom");
            if (from<0 || from>steps.length()) throw new JSONException("Invalid step offset");
            while (steps.length()>from) steps.remove(steps.length()-1);
            for (int i=0;i<extra.length();i++) steps.put(extra.get(i));
        }
        if (m.has("queue")) ui.queue(array(m,"queue"));
        if (m.has("approval")) approval=m.optJSONObject("approval");
        if (m.has("live")) live=m.optJSONObject("live");
        if (m.has("liveAppend")) {
            if (live==null) throw new JSONException("Missing live baseline");
            live.put("text",str(live,"text")+str(m,"liveAppend"));
        }
        if (m.has("answerAppend")) turn.put("answer",str(turn,"answer")+str(m,"answerAppend"));
        if (fields!=null || m.has("approval") || m.has("live") || m.has("stepsFrom")) {
            render();
        } else {
            if (m.has("liveAppend") && liveText!=null) markdown.render(liveText,str(live,"text"),true);
            if (m.has("answerAppend") && answer!=null) markdown.render(answer,str(turn,"answer"),true);
        }
        if (following) end();
    }

    void restyle() {
        articles.clear();
        content.removeAllViews();
        content.addView(older);
        content.addView(outgoing);
        render();
        if (following) end();
    }

    private void render() {
        List<JSONObject> items=new ArrayList<>(turns.values());
        Set<String> stale=new HashSet<>(articles.keySet());
        for (int i=0,index=1;i<items.size();i++,index++) {
            JSONObject first=items.get(i), t=first;
            String id=str(t,"id");
            List<JSONObject> steps=new ArrayList<>();
            while (true) {
                JSONArray parts=array(t,"steps");
                for (int j=0;j<parts.length();j++) steps.add(parts.optJSONObject(j));
                // Desktop can continue an in-progress turn in a record without a new question.
                if (i+1==items.size() || !running(t) || !str(t,"answer").isEmpty()
                        || array(items.get(i+1),"user").length()!=0) break;
                t=items.get(++i);
            }
            boolean tail=i+1==items.size();
            stale.remove(id);
            LinearLayout box=articles.get(id);
            if (box==null) {
                box=ui.column();
                box.setPadding(0,ui.dp(16),0,ui.dp(9));
                articles.put(id,box);
                content.addView(box,index);
            } else if (!tail && !running(t) && str(t,"status").equals(box.getTag())) continue;
            box.setTag(str(t,"status"));
            box.removeAllViews();
            JSONArray messages=array(first,"user");
            JSONArray inputs=array(first,"inputs");
            for (int j=0;j<messages.length();j++) {
                bubble(box,messages.optString(j));
                for (int k=0;k<inputs.length();k++) {
                    JSONObject photo=inputs.optJSONObject(k);
                    if (photo.optInt("index")==j) ui.media.add(box,str(photo,"key"),"图片附件");
                }
            }
            if (running(t)) {
                if (tail && live!=null && !live.has("text")) steps.add(live);
                activities(box,id,steps,tail && (live==null || !live.has("text")));
                if (tail && live!=null && live.has("text")) {
                    liveText=ui.column();
                    box.addView(liveText);
                    markdown.render(liveText,str(live,"text"),true);
                    ring(box);
                }
            } else {
                for (JSONObject part:steps) if (part.has("message")) followup(box,part);
                steps.removeIf(s->s.has("message"));
                if (!steps.isEmpty()) {
                    int seconds=Math.max(1,Math.round(t.optLong("ms")/1000f));
                    String duration=(seconds>=60 ? seconds/60+" 分钟 ":"")+(seconds%60)+" 秒";
                    LinearLayout detail=fold(box,id+"/process",t.optLong("ms")>0?"用时 "+duration:"执行记录",false);
                    if (detail!=null) activities(detail,id,steps,false);
                }
            }
            if (tail && approval!=null) {
                LinearLayout request=ui.column();
                request.setBackground(ui.rounded(SURFACE,14));
                ui.pad(request,12,10);
                request.addView(ui.text(str(approval,"reason"),ui.font,WHITE));
                TextView command=ui.text(str(approval,"detail"),Math.max(12,ui.font-1),0xffbbbbbb);
                command.setTypeface(android.graphics.Typeface.MONOSPACE);
                command.setTextIsSelectable(true);
                command.setBackground(ui.rounded(0xff202020,6));
                ui.pad(command,12,9);
                ui.put(request,command,8);
                LinearLayout buttons=ui.row();
                Object key=approval.opt("key");
                buttons.addView(ui.button("拒绝",()->ui.send("approve","key",key,"yes",false)));
                buttons.addView(ui.button("允许这一次",()->ui.send("approve","key",key,"yes",true)));
                request.addView(buttons);
                box.addView(request);
            }
            LinearLayout reply=ui.column();
            box.addView(reply);
            if (tail) answer=reply;
            markdown.render(reply,str(t,"answer"),true);
        }
        for (String id:stale) content.removeView(articles.remove(id));
    }

    private void followup(LinearLayout box,JSONObject item) {
        bubble(box,str(item,"message"));
        JSONArray photos=array(item,"images");
        for (int i=0;i<photos.length();i++) ui.media.add(box,photos.optString(i),"图片附件");
    }

    private void bubble(LinearLayout box,String text) {
        if (text.isEmpty()) return;
        TextView v=ui.text(text,ui.font,WHITE);
        v.setTextIsSelectable(true);
        v.setBackground(ui.outlined(0xff262626,0xff373737,17));
        lineHeight(v,1.53f);
        ui.pad(v,14,10);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(FIT,FIT);
        p.gravity=Gravity.END;
        p.bottomMargin=ui.dp(17);
        LinearLayout row=ui.row();
        row.addView(new Space(ui.a),new LinearLayout.LayoutParams(0,1,.12f));
        LinearLayout right=ui.column();
        right.addView(v,p);
        row.addView(right,new LinearLayout.LayoutParams(0,FIT,.88f));
        box.addView(row,FILL,FIT);
    }

    void outgoing(String text,TextView withdraw) {
        outgoing.removeAllViews();
        if (text.isEmpty()) return;
        bubble(outgoing,text);
        LinearLayout row=ring(outgoing);
        if (withdraw!=null) row.addView(withdraw);
        if (following) end();
    }

    private LinearLayout ring(LinearLayout box) {
        LinearLayout row=ui.row();
        row.addView(ui.new Ring(),ui.dp(16),ui.dp(16));
        ui.space(row,7);
        ui.flex(row,ui.text("正在思考",Math.max(12,ui.font-1),MUTED));
        ui.put(box,row,8);
        return row;
    }

    private LinearLayout fold(LinearLayout box,String key,String label,boolean busy) {
        LinearLayout row=ui.row();
        row.setMinimumHeight(ui.dp(34));
        boolean process=key.endsWith("/process");
        if (!process && !busy) {
            row.addView(ui.symbol(R.drawable.ic_term,16,MUTED));
            ui.space(row,7);
        }
        if (busy) {
            row.addView(ui.new Ring(),ui.dp(16),ui.dp(16));
            ui.space(row,7);
        }
        boolean open=expanded.contains(key);
        row.addView(ui.text(label,Math.max(12,ui.font-1),MUTED));
        ui.space(row,4);
        ImageView arrow=ui.symbol(R.drawable.ic_chev,15,MUTED);
        if (key.equals(toggled)) {
            toggled=null;
            arrow.setRotation(open?0:90);
            arrow.animate().rotation(open?90:0).setDuration(140).start();
        } else arrow.setRotation(open?90:0);
        row.addView(arrow);
        box.addView(row);
        ui.click(row,()->{
            if (!expanded.remove(key)) expanded.add(key);
            toggled=key;
            boxToRefresh(box);
            render();
            scroll.post(()->follow(content.getHeight()-scroll.getHeight()-scroll.getScrollY()<ui.dp(110)));
        });
        if (!open) return null;
        LinearLayout detail=ui.column();
        if (process) box.addView(detail);
        else {
            LinearLayout branch=ui.row();
            View rail=new View(ui.a);
            rail.setBackgroundColor(0xff414141);
            ui.space(branch,8);
            branch.addView(rail,ui.dp(1),FILL);
            ui.space(branch,15);
            ui.flex(branch,detail);
            ui.put(box,branch,6);
        }
        return detail;
    }

    private void boxToRefresh(View v) {
        while (v.getParent()!=content && v.getParent() instanceof View) v=(View)v.getParent();
        v.setTag(null);
    }

    private void activities(LinearLayout box,String id,List<JSONObject> items,boolean active) {
        int i=0;
        while (i<items.size()) {
            JSONObject item=items.get(i);
            if (item.has("message")) { followup(box,item); i++; continue; }
            if (item.has("text")) {
                LinearLayout part=ui.column();
                box.addView(part);
                markdown.render(part,str(item,"text"),true);
                i++;
                continue;
            }
            int start=i, commands=0;
            while (i<items.size() && !items.get(i).has("message") && !items.get(i).has("text"))
                commands+=items.get(i++).optInt("cmd");
            boolean busy=active && i==items.size();
            String label=commands==0?"执行记录":(busy?"正在执行 ":"执行了 ")+commands+" 条命令";
            LinearLayout details=fold(box,id+"/"+start,label,busy);
            if (details!=null) for (int j=start;j<i;j++) {
                JSONObject step=items.get(j);
                String info=str(step,"info");
                LinearLayout action=ui.column();
                action.addView(ui.text(str(step,"label"),Math.max(12,ui.font-1),0xffcccccc));
                if (!info.isEmpty()) action.addView(ui.text(info,Math.max(12,ui.font-2),0xff999999));
                ui.put(details,action,5);
            }
            if (busy) return;
        }
        if (active) ring(box);
    }
}
