package studio.minigames.codexremote;

import android.view.*;
import android.widget.*;
import android.graphics.Typeface;
import android.text.*;
import android.text.style.BackgroundColorSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.ImageSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class Transcript {
    private final NativeUi ui;
    final ScrollView scroll;
    private final LinearLayout content, outgoing, sending;
    final LinearLayout loading;
    final Chronometer progress;
    final android.util.LruCache<String,JSONObject> cache=new android.util.LruCache<>(6);
    final ImageView bottom;
    private final TextView older;
    private final TreeMap<Long,JSONObject> turns=new TreeMap<>();
    private final Set<String> expanded=new HashSet<>();
    private final Map<String,LinearLayout> articles=new HashMap<>();
    private final Map<String,Integer> listPositions=new HashMap<>();
    private final Markup markdown;
    private JSONObject live, approval;
    private LinearLayout liveText, answer;
    private TextView activeTitle;
    boolean following=true;
    private int revision=-1;
    private boolean positioning, preview, prepend, resizingDetail;
    private String toggled;
    private final List<Delivery> deliveries=new ArrayList<>();
    private static final class Delivery {
        String key, text, turn;
        int previous;
        boolean confirmed;
    }

    Transcript(NativeUi ui) {
        this.ui=ui;
        markdown=new Markup(ui);
        content=ui.column();
        scroll=new ScrollView(ui.a) {
            @Override protected void onLayout(boolean changed,int l,int t,int r,int b) {
                int top=getScrollY(), height=content.getHeight();
                positioning=true;
                super.onLayout(changed,l,t,r,b);
                // A posted callback can run before the new turn has been measured.
                if (prepend) scrollTo(0,top+content.getHeight()-height);
                else if (following && !resizingDetail) scrollTo(0,content.getHeight());
                positioning=false;
                if (resizingDetail || prepend) follow(nearEnd());
                prepend=resizingDetail=false;
            }
        };
        outgoing=ui.column();
        sending=ui.column();
        loading=ui.row();
        Views.Ring spinner=ui.new Ring();
        spinner.setContentDescription(null);
        loading.addView(spinner,ui.dp(16),ui.dp(16));
        ui.space(loading,8);
        loading.addView(ui.text("正在加载聊天…",ui.font,MUTED));
        progress=new Chronometer(ui.a);
        progress.setTextColor(MUTED);
        progress.setTextSize(Math.max(12,ui.font-2));
        progress.setGravity(Gravity.CENTER);
        progress.setBackground(ui.outlined(0xff282a2d,0xff323537,18));
        ui.pad(progress,12,7);
        progress.setOnChronometerTickListener(timer->showProgress());
        content.setPadding(ui.dp(12),ui.dp(20),ui.dp(12),ui.dp(6));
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
            if (!positioning) follow(nearEnd());
        });
        clear();
    }

    void open(String id) {
        clear();
        if (id.isEmpty()) return;
        JSONObject cached=cache.get(id);
        if (cached==null) {
            loading.setVisibility(View.VISIBLE);
        } else {
            preview=true;
            turns.put(cached.optLong("seq"),cached);
            render();
            end();
        }
    }

    void clear() {
        revision=-1;
        preview=prepend=resizingDetail=false;
        jumpTo(0);
        live=approval=null;
        liveText=answer=null;
        activeTitle=null;
        turns.clear();
        articles.clear();
        expanded.clear();
        listPositions.clear();
        content.removeAllViews();
        content.addView(older);
        outgoing.removeAllViews();
        content.addView(outgoing);
        deliveries.clear();
        sending.removeAllViews();
        content.addView(sending);
        loading.setVisibility(View.GONE);
        progress.stop();
        progress.setVisibility(View.GONE);
        older.setVisibility(View.GONE);
        bottom.setVisibility(View.INVISIBLE);
        following=true;
    }

    JSONObject last() { return turns.isEmpty()?null:turns.lastEntry().getValue(); }
    void olderBusy(boolean busy) { older.setEnabled(!busy); }
    private boolean nearEnd() {
        return content.getHeight()-scroll.getHeight()-scroll.getScrollY()<ui.dp(110);
    }
    private void jumpTo(int y) {
        positioning=true;
        scroll.scrollTo(0,y);
        // Even a zero-velocity fling would replay its starting position on the next draw.
        scroll.fling(0);
        scroll.computeScroll();
        positioning=false;
    }
    private void follow(boolean value) {
        bottom.setVisibility(value?View.INVISIBLE:View.VISIBLE);
        if (value==following) return;
        following=value;
        if (ui.compact && ui.a.foreground && ui.connected && !ui.current.isEmpty())
            ui.send("follow","enabled",value);
    }
    void end() {
        if (!following) jumpTo(content.getHeight());
        else scroll.scrollTo(0,content.getHeight());
        follow(true);
        prepend=resizingDetail=false;
    }

    void page(JSONObject m) {
        boolean history="older".equals(str(m,"type"));
        JSONArray incoming=array(m,"turns");
        if (!history) {
            loading.setVisibility(View.GONE);
            if (preview) {
                turns.clear();
                preview=false;
            }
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
        if (!history) {
            if (last()==null) cache.remove(ui.current);
            else cache.put(ui.current,last());
            reconcile();
        }
        if (history) prepend=!m.optBoolean("backfill") || !following;
        render(history);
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
        reconcile();
        boolean rebuild=m.has("approval") || m.has("live") || m.has("stepsFrom");
        if (fields!=null && !rebuild && fields.length()==1 && !str(fields,"headline").isEmpty()
                && activeTitle!=null && live==null) {
            activeTitle.setText(str(fields,"headline"));
        } else if (fields!=null || rebuild) {
            render();
        } else {
            if (m.has("liveAppend") && liveText!=null) markdown.render(liveText,str(live,"text"),true);
            if (m.has("answerAppend") && answer!=null) markdown.render(answer,str(turn,"answer"),true);
        }
        if (following) end();
    }

    void restyle() {
        progress.setTextSize(Math.max(12,ui.font-2));
        articles.clear();
        content.removeAllViews();
        content.addView(older);
        content.addView(outgoing);
        content.addView(sending);
        render();
        if (following) end();
    }

    private void render() {
        render(false);
    }

    private void render(boolean history) {
        List<JSONObject> items=new ArrayList<>(turns.values());
        Set<String> stale=new HashSet<>(articles.keySet());
        for (int i=0,index=1;i<items.size();i++,index++) {
            JSONObject first=items.get(i), t=first;
            JSONObject prior=i>0?items.get(i-1):null;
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
            } else if (!history && !tail && !running(t) && box.getTag()==t) continue;
            // Prepending earlier turns changes the date/effort divider, not the article being read.
            boolean keep=history && box.getTag()==t;
            if (keep) box.removeViewAt(0);
            else box.removeAllViews();
            LinearLayout header=ui.column();
            box.addView(header,0);
            long previousTime=prior==null?0:prior.optLong("answered",prior.optLong("start"));
            if (first.optLong("start")>0 && (prior==null || first.optLong("start")-previousTime>=3600)) {
                ZonedDateTime at=Instant.ofEpochSecond(first.optLong("start")).atZone(ZoneId.systemDefault());
                LocalDate day=at.toLocalDate(), today=LocalDate.now();
                String date=day.equals(today)?"今天":day.equals(today.minusDays(1))?"昨天":day.format(DateTimeFormatter.ofPattern("M月d日"));
                caption(header,date+" "+at.format(DateTimeFormatter.ofPattern("H:mm")));
            }
            String previous=str(prior,"effort"), effort=str(first,"effort");
            if (!previous.isEmpty() && !effort.isEmpty() && !previous.equals(effort)) {
                String level=effort.equals("persistent")?"Persistent":Composer.depth(effort);
                LinearLayout divider=ui.row();
                divider.addView(rule(),new LinearLayout.LayoutParams(0,1,1));
                ui.space(divider,18);
                TextView notice=ui.text("推理强度已从 "+Composer.depth(previous)+" 调整为 "+level,Math.max(12,ui.font-1),MUTED);
                notice.setGravity(Gravity.CENTER);
                divider.addView(notice);
                ui.space(divider,18);
                divider.addView(rule(),new LinearLayout.LayoutParams(0,1,1));
                ui.put(header,divider,16);
            }
            if (keep) continue;
            box.setTag(t);
            if (tail) activeTitle=null;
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
                List<JSONObject> visible=new ArrayList<>();
                JSONObject intro=null;
                for (JSONObject part:steps) {
                    if (intro==null && part.has("text")) intro=part;
                    if (!part.has("message")) continue;
                    if (intro!=null) visible.add(intro);
                    visible.add(part);
                    intro=null;
                }
                if (visible.size()<steps.size()) {
                    long seconds=Math.max(1,t.optLong("ms")/1000);
                    String duration=seconds>=3600?seconds/3600+"小时 "+seconds/60%60+"分钟":
                            (seconds>=60 ? seconds/60+"分钟 ":"")+(seconds%60)+"秒";
                    LinearLayout detail=fold(box,id+"/process",t.optLong("ms")>0?"用时 "+duration:"执行记录",0,false);
                    if (detail!=null) activities(detail,id,steps,false);
                    else activities(box,id,visible,false);
                } else {
                    activities(box,id,visible,false);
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
            if (!steps.isEmpty() && !str(t,"answer").isEmpty()) reply.setPadding(0,ui.dp(8),0,0);
            box.addView(reply);
            if (tail) answer=reply;
            markdown.render(reply,str(t,"answer"),true);
            related(box,array(t,"threads"));
            if (!running(t) && t.optLong("answered")>0) footer(box,t);
            JSONArray files=array(t,"files");
            if (files.length()>0) changes(box,id,files);
        }
        for (String id:stale) content.removeView(articles.remove(id));
        if (running(last()) && last().optLong("start")>0) {
            progress.setVisibility(View.VISIBLE);
            progress.start();
            showProgress();
        } else {
            progress.stop();
            progress.setVisibility(View.GONE);
        }
    }

    private void showProgress() {
        JSONObject turn=last();
        if (!running(turn)) return;
        long seconds=Math.max(0,System.currentTimeMillis()/1000-turn.optLong("start"));
        String duration=(seconds>=3600?seconds/3600+"小时 ":"")+(seconds/60%60>0?seconds/60%60+"分钟 ":"")+seconds%60+"秒";
        SpannableStringBuilder label=new SpannableStringBuilder("处理中  "+duration);
        label.setSpan(new ForegroundColorSpan(0xffdfdfdf),0,3,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if ("persistent".equals(str(turn,"effort"))) {
            label.insert(0,"∞  ");
            label.setSpan(new ForegroundColorSpan(0xffb38cd7),0,1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        JSONObject net=turn.optJSONObject("net");
        if (net!=null) {
            int split=label.length();
            label.append("   此智能体修改了 ").append(String.valueOf(array(turn,"files").length())).append(" 个文件");
            int plus=label.length();
            label.append(String.format(Locale.US," +%,d",net.optInt("added")));
            label.setSpan(new ForegroundColorSpan(0xff8ed6a5),plus,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int minus=label.length();
            label.append(String.format(Locale.US," -%,d",net.optInt("removed")));
            label.setSpan(new ForegroundColorSpan(0xffff9999),minus,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            float reserve=seconds%60<10?progress.getPaint().measureText("0"):0;
            if (Layout.getDesiredWidth(label,progress.getPaint())+reserve>ui.chat.getWidth()-ui.dp(48)) {
                label.replace(split,split+3,"\n");
            }
        }
        progress.setText(label);
    }

    private View rule() {
        View line=new View(ui.a);
        line.setBackgroundColor(0xff2b2d30);
        return line;
    }

    private String time(long timestamp) {
        ZonedDateTime at=Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault());
        LocalDate day=at.toLocalDate(), today=LocalDate.now();
        String pattern=day.equals(today)?"H:mm":day.isAfter(today.minusDays(7))?"EEEEH:mm":"M月d日 H:mm";
        return at.format(DateTimeFormatter.ofPattern(pattern,Locale.CHINESE));
    }

    private void footer(LinearLayout box,JSONObject turn) {
        LinearLayout row=ui.row();
        row.addView(ui.inlineTool(R.drawable.ic_copy,"复制",()->ui.copy("回复",str(turn,"answer"))));
        row.addView(ui.inlineTool(R.drawable.ic_more,"更多操作",()->ui.actions(ui.current)));
        row.addView(ui.text(time(turn.optLong("answered")),Math.max(12,ui.font-2),MUTED));
        box.addView(row);
    }

    private void caption(LinearLayout box,String label) {
        TextView text=ui.text(label,Math.max(12,ui.font-1),MUTED);
        text.setGravity(Gravity.CENTER);
        ui.pad(text,0,12);
        box.addView(text,FILL,FIT);
    }

    private void changes(LinearLayout box,String id,JSONArray files) {
        String key=id+"/files";
        boolean open=expanded.contains(key);
        LinearLayout panel=ui.column();
        panel.setBackground(ui.outlined(0xff242629,0xff303235,11));
        panel.setClipToOutline(true);
        LinearLayout head=ui.row();
        ui.pad(head,12,0);
        head.setMinimumHeight(ui.dp(40));
        ImageView arrow=ui.symbol(R.drawable.ic_chev,14,MUTED);
        arrow.setRotation(open?90:0);
        head.addView(arrow);
        ui.space(head,6);
        ui.flex(head,ui.title("本轮改动 · "+files.length()+" 个文件",Math.max(12,ui.font-1)));
        TextView edit=ui.text("差异编辑",Math.max(12,ui.font-2),MUTED);
        edit.setCompoundDrawables(ui.glyph(R.drawable.ic_split,14,MUTED),null,null,null);
        edit.setCompoundDrawablePadding(ui.dp(5));
        edit.setGravity(Gravity.CENTER);
        ui.click(edit,()->{
            Views.Sheet sheet=ui.new Sheet("差异编辑","关闭",.65f);
            sheet.item("复制深度链接","在电脑端打开这条聊天，查看或编辑差异。",R.drawable.ic_copy,false,
                    ()->ui.a.copyChat(ui.current,true));
            sheet.show();
        });
        head.addView(edit,FIT,ui.dp(40));
        panel.addView(head,FILL,FIT);
        ui.put(box,panel,9);
        ui.click(head,()->toggle(key,box));
        if (!open) return;
        ui.divider(panel,0);
        LinearLayout list=ui.column();
        list.setBackgroundColor(0xff2b2d30);
        for (int i=0;i<files.length();i++) {
            JSONObject file=files.optJSONObject(i);
            String name=str(file,"name"), folder=str(file,"folder");
            LinearLayout line=ui.row();
            ui.pad(line,14,0);
            String icon=name.endsWith(".cs")?"C#":name.endsWith(".json")?"{}":"≡";
            line.addView(ui.text(icon,11,0xffb9a4ff),ui.dp(23),FIT);
            SpannableStringBuilder label=new SpannableStringBuilder(name);
            if (!folder.isEmpty()) {
                label.append(" ").append(folder);
                label.setSpan(new ForegroundColorSpan(MUTED),name.length(),label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            String kind=str(file,"kind");
            int color=kind.equals("add")?0xff61d995:kind.equals("delete")?0xffff9999:0xff82bcff;
            TextView path=ui.text(label,Math.max(12,ui.font-2),color);
            path.setTypeface(Typeface.MONOSPACE);
            path.setSingleLine();
            path.setEllipsize(TextUtils.TruncateAt.END);
            path.setTooltipText(label);
            ui.flex(line,path);
            TextView plus=ui.text(String.format(Locale.US,"  +%,d",file.optInt("added")),12,0xff8ed6a5);
            TextView minus=ui.text(String.format(Locale.US,"  −%,d",file.optInt("removed")),12,0xffff9999);
            plus.setTypeface(Typeface.MONOSPACE);
            minus.setTypeface(Typeface.MONOSPACE);
            line.addView(plus);
            line.addView(minus);
            list.addView(line,FILL,ui.dp(Math.max(29,ui.font+14)));
        }
        int height=Math.max(29,ui.font+14);
        insetList(panel,list,files.length()>8?height*8:0,key);
    }

    private void insetList(LinearLayout panel,LinearLayout list,int height,String key) {
        if (height==0) {
            panel.addView(list,FILL,FIT);
            return;
        }
        ScrollView inner=new ScrollView(ui.a);
        inner.setNestedScrollingEnabled(true);
        if (key!=null) {
            inner.setOnScrollChangeListener((v,x,y,oldX,oldY)->listPositions.put(key,y));
            inner.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
                if (ob==ot) inner.scrollTo(0,listPositions.getOrDefault(key,0));
            });
        }
        inner.addView(list,FILL,FIT);
        panel.addView(inner,FILL,ui.dp(height));
    }

    private void related(LinearLayout box,JSONArray threads) {
        if (threads.length()==0) return;
        LinearLayout card=ui.column(), list=ui.column();
        card.setBackground(ui.outlined(0xff202326,0xff323537,15));
        card.setClipToOutline(true);
        int count=0;
        for (int i=0;i<threads.length();i++) {
            JSONObject item=threads.optJSONObject(i);
            String id=str(item,"id");
            JSONObject row=ui.rows.get(id);
            if (row==null) continue;
            count++;
            if (list.getChildCount()>0) ui.divider(list,12);
            LinearLayout entry=ui.row(), labels=ui.column();
            entry.setPadding(ui.dp(26),ui.dp(9),ui.dp(18),ui.dp(9));
            entry.addView(ui.symbol(R.drawable.ic_chat,20,MUTED));
            ui.space(entry,20);
            labels.addView(ui.title(str(row,"name"),Math.max(12,ui.font-1)));
            TextView summary=ui.text(str(item,"preview"),Math.max(12,ui.font-1),MUTED);
            summary.setSingleLine();
            summary.setEllipsize(TextUtils.TruncateAt.END);
            if (summary.length()>0) {
                ui.space(labels,4);
                labels.addView(summary);
            }
            ui.flex(entry,labels);
            ui.click(entry,()->{
                if (ui.rows.containsKey(id)) ui.open(id,"");
                else ui.toast("聊天已归档或不可用");
            });
            list.addView(entry,FILL,FIT);
        }
        if (count==0) return;
        insetList(card,list,count>4?256:0,null);
        ui.divider(card,0);
        TextView footer=ui.text(count+" 个聊天",Math.max(12,ui.font-1),MUTED);
        ui.pad(footer,16,14);
        card.addView(footer);
        ui.put(box,card,12);
    }

    private void followup(LinearLayout box,JSONObject item) {
        String source=str(item,"source");
        if (!source.isEmpty()) {
            JSONObject row=ui.rows.get(source);
            SpannableStringBuilder label=new SpannableStringBuilder("由其他聊天发来");
            if (row!=null) {
                label=new SpannableStringBuilder("由 ChatGPT 从 ");
                int start=label.length();
                label.append(str(row,"name"));
                label.setSpan(new ForegroundColorSpan(0xff5cb6ff),start,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label.append(" 发来");
            }
            LinearLayout from=ui.row();
            from.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            from.addView(ui.symbol(R.drawable.ic_chat,13,MUTED));
            ui.space(from,5);
            TextView sender=ui.text(label,Math.max(12,ui.font-2),MUTED);
            sender.setGravity(Gravity.END);
            from.addView(sender,FIT,FIT);
            if (row!=null) ui.click(from,()->{
                if (ui.rows.containsKey(source)) ui.open(source,"");
            });
            ui.put(box,from,8);
        }
        bubble(box,str(item,"message"),!source.isEmpty(),array(item,"segments"));
        JSONArray photos=array(item,"images");
        for (int i=0;i<photos.length();i++) ui.media.add(box,photos.optString(i),"图片附件");
    }

    private void bubble(LinearLayout box,String text) {
        bubble(box,text,false,null);
    }

    private CharSequence decorated(JSONArray parts) {
        SpannableStringBuilder label=new SpannableStringBuilder();
        for (int i=0;i<parts.length();i++) {
            JSONObject part=parts.optJSONObject(i);
            if (part.has("text")) {
                label.append(str(part,"text"));
                continue;
            }
            int start=label.length(), blue=0xff36acff;
            if (part.has("code")) {
                label.append(str(part,"code"));
                label.setSpan(new TypefaceSpan("monospace"),start,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label.setSpan(new RelativeSizeSpan(.93f),start,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label.setSpan(new BackgroundColorSpan(0xff363739),start,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }
            label.append("\ufffc\u00a0").append(str(part,"mention"));
            label.setSpan(new ImageSpan(ui.glyph(R.drawable.ic_cube,ui.font,blue),ImageSpan.ALIGN_BASELINE),
                    start,start+1,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            label.setSpan(new ForegroundColorSpan(blue),start,label.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return label;
    }

    private void bubble(LinearLayout box,String text,boolean collapsible,JSONArray parts) {
        if (text.isEmpty()) return;
        LinearLayout right=ui.column(), surface=ui.column();
        right.setPadding(ui.dp(36),0,0,0);
        surface.setBackground(ui.rounded(0xff202225,20));
        ui.pad(surface,16,13);
        CharSequence display=parts!=null && parts.length()>0?decorated(parts):text;
        TextView v=ui.text(display,ui.font,0xffdfdfdf);
        v.setMaxWidth(ui.dp(483));
        v.setLetterSpacing(.018f);
        lineHeight(v,1.60f);
        surface.addView(v,FIT,FIT);
        String key="note/"+text;
        boolean open=collapsible && expanded.contains(key);
        v.setTextIsSelectable(!collapsible || open);
        if (collapsible) {
            if (!open) {
                v.setMaxLines(2);
                v.setEllipsize(TextUtils.TruncateAt.END);
            }
            LinearLayout control=ui.row();
            TextView more=ui.text(open?"收起":"显示更多",ui.font,0xffdfdfdf);
            control.addView(more);
            ui.space(control,4);
            ImageView arrow=ui.symbol(R.drawable.ic_chev,14,0xffdfdfdf);
            arrow.setRotation(open?-90:90);
            control.addView(arrow);
            ui.click(control,()->toggle(key,box));
            control.setPadding(0,ui.dp(10),0,0);
            surface.addView(control,FIT,FIT);
            if (!open) v.addOnLayoutChangeListener((view,l,t,r,b,ol,ot,or,ob)->{
                Layout layout=v.getLayout();
                if (layout==null || layout.getLineCount()==0) return;
                int last=layout.getLineCount()-1;
                boolean clipped=layout.getEllipsisCount(last)>0 || layout.getLineEnd(last)<display.length();
                int visibility=clipped?View.VISIBLE:View.GONE;
                if (control.getVisibility()!=visibility) control.post(()->control.setVisibility(visibility));
            });
        }
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(FIT,FIT);
        p.gravity=Gravity.END;
        p.bottomMargin=ui.dp(open || box==sending?3:39);
        right.addView(surface,p);
        if (open) {
            ImageView copy=ui.inlineTool(R.drawable.ic_copy,"复制消息",()->ui.copy("消息",text));
            LinearLayout.LayoutParams controls=(LinearLayout.LayoutParams)copy.getLayoutParams();
            controls.gravity=Gravity.END;
            right.addView(copy);
        }
        box.addView(right,FILL,FIT);
    }

    void outgoing(String text,TextView withdraw) {
        outgoing.removeAllViews();
        if (text.isEmpty()) return;
        bubble(outgoing,text);
        LinearLayout row=ring(outgoing);
        if (withdraw!=null) row.addView(withdraw);
        if (following) end();
    }

    private int occurrences(String text) {
        int count=0;
        JSONObject turn=last();
        JSONArray messages=array(turn,"user"), steps=array(turn,"steps");
        for (int i=0;i<messages.length();i++) if (text.equals(messages.optString(i))) count++;
        for (int i=0;i<steps.length();i++) {
            JSONObject step=steps.optJSONObject(i);
            if (!step.has("source") && text.equals(str(step,"message"))) count++;
        }
        return count;
    }

    void immediate(String key,String text) {
        Delivery item=new Delivery();
        item.key=key;
        item.text=text.trim();
        item.turn=str(ui.thread(),"turn");
        item.previous=occurrences(item.text);
        for (Delivery d:deliveries) if (d.text.equals(item.text)) item.previous++;
        deliveries.add(item);
        showDeliveries();
        end();
    }

    void delivered(String key,boolean success) {
        for (Iterator<Delivery> it=deliveries.iterator();it.hasNext();) {
            Delivery d=it.next();
            if (d.confirmed || !d.key.equals(key)) continue;
            if (success) d.confirmed=true;
            else it.remove();
            showDeliveries();
            return;
        }
    }

    void offline() {
        deliveries.clear();
        showDeliveries();
    }

    private void reconcile() {
        if (deliveries.isEmpty() || last()==null) return;
        String id=str(last(),"id");
        if (deliveries.removeIf(d->id.equals(d.turn) ? occurrences(d.text)>d.previous :
                id.equals(str(ui.thread(),"turn")) && array(last(),"user").length()>0)) showDeliveries();
    }

    private void showDeliveries() {
        sending.removeAllViews();
        for (Delivery d:deliveries) {
            bubble(sending,d.text);
            TextView status=ui.text(d.confirmed?"已发送":"发送中…",Math.max(12,ui.font-1),MUTED);
            status.setGravity(Gravity.END);
            status.setPadding(0,0,ui.dp(4),ui.dp(9));
            sending.addView(status,FILL,FIT);
        }
    }

    private LinearLayout ring(LinearLayout box) {
        return ring(box,"正在思考");
    }

    private LinearLayout ring(LinearLayout box,String label) {
        LinearLayout row=ui.row();
        row.addView(ui.new Ring(),ui.dp(16),ui.dp(16));
        ui.space(row,7);
        ui.flex(row,ui.text(label,ui.font,MUTED));
        ui.put(box,row,8);
        return row;
    }

    private LinearLayout fold(LinearLayout box,String key,String label,int icon,boolean busy) {
        LinearLayout row=ui.row();
        row.setMinimumHeight(ui.dp(37));
        boolean process=icon==0, gallery=icon==R.drawable.ic_images;
        if (!process) {
            row.addView(ui.symbol(icon,16,MUTED));
            ui.space(row,8);
        }
        boolean open=gallery!=expanded.contains(key);
        TextView title=ui.text(label,ui.font,0xff97999c);
        if (busy) activeTitle=title;
        lineHeight(title,1.5f);
        row.addView(title,new LinearLayout.LayoutParams(FIT,FIT,1));
        ui.space(row,4);
        ImageView arrow=ui.symbol(R.drawable.ic_chev,15,MUTED);
        if (key.equals(toggled)) {
            toggled=null;
            arrow.setRotation(open?0:90);
            arrow.animate().rotation(open?90:0).setDuration(140).start();
        } else arrow.setRotation(open?90:0);
        if (process || gallery || open) row.addView(arrow);
        box.addView(row,FIT,FIT);
        ui.click(row,()->toggle(key,box));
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

    private void toggle(String key,View v) {
        if (!expanded.remove(key)) expanded.add(key);
        toggled=key;
        resizingDetail=!key.endsWith("/files");
        while (v.getParent()!=content && v.getParent() instanceof View) v=(View)v.getParent();
        v.setTag(null);
        render();
    }

    private boolean action(JSONObject part) {
        return part.has("label") && !part.has("gallery") && !"上下文已自动压缩".equals(str(part,"label"));
    }

    private int actionIcon(String label) {
        if (label.startsWith("已编辑") || label.startsWith("编辑了")) return R.drawable.ic_pen;
        if (label.startsWith("已创建")) return R.drawable.ic_edit;
        if (label.contains("聊天") && !label.startsWith("已运行")) return R.drawable.ic_chat;
        return R.drawable.ic_term;
    }

    private void activities(LinearLayout box,String id,List<JSONObject> items,boolean active) {
        String headline=active && live==null?str(last(),"headline"):"";
        int i=0;
        while (i<items.size()) {
            JSONObject item=items.get(i);
            if (item.has("message")) {
                followup(box,item);
                i++;
                continue;
            }
            if (item.has("text")) {
                LinearLayout part=ui.column();
                ui.put(box,part,8);
                String stamp=item.optLong("at")>0?time(item.optLong("at")):"";
                markdown.render(part,str(item,"text"),true,stamp);
                i++;
                continue;
            }
            if (item.has("gallery")) {
                JSONArray keys=array(item,"gallery");
                LinearLayout detail=fold(box,id+"/images","已查看 "+keys.length()+" 张图像",R.drawable.ic_images,false);
                if (detail!=null) ui.media.gallery(detail,keys);
                i++;
                continue;
            }
            if (!action(item)) {
                TextView text=ui.text(str(item,"label"),ui.font,0xff97999c);
                text.setCompoundDrawables(ui.glyph(R.drawable.ic_compress,16,MUTED),null,null,null);
                text.setCompoundDrawablePadding(ui.dp(8));
                ui.put(box,text,10);
                i++;
                continue;
            }
            int start=i, commands=0;
            while (i<items.size() && action(items.get(i))) {
                JSONObject step=items.get(i++);
                commands+=step.optInt("cmd");
                if (step.has("summary")) break;
            }
            boolean busy=active && i==items.size();
            String label=str(items.get(i-1),"summary");
            if (busy && !headline.isEmpty()) label=headline;
            if (label.isEmpty()) label=commands==0?"执行记录":(busy?"正在执行 ":"执行了 ")+commands+" 条命令";
            int icon=actionIcon(busy?str(items.get(i-1),"label"):label);
            LinearLayout details=fold(box,id+"/"+start,label,icon,busy);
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
        if (active) ring(box,headline.isEmpty()?"正在思考":headline);
    }
}
