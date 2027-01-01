package studio.minigames.codexremote;

import android.graphics.drawable.LayerDrawable;
import android.text.InputFilter;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.widget.*;
import java.util.*;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class Composer extends LinearLayout {
    private final NativeUi ui;
    private final Main a;
    private final LinearLayout queue, ghost, conflict;
    private final UsageBar stats;
    private final ScrollView queueBox;
    final EditText input;
    final PlayNotes notes;
    private String sentNotes="", sentMessage="";
    private final TextView suggestion, model, effort, submit, immediate;
    private JSONObject selection, sentSelection, usage;
    private String sentKey="", sentText="", ticket="", prediction="", queueKey="";
    private JSONArray queued=new JSONArray();
    private boolean loading, canStop, canSteer, starting, queueButton, optimistic;
    private boolean sendingQueued;

    Composer(NativeUi ui) {
        super(ui.a);
        this.ui=ui;
        a=ui.a;
        setOrientation(VERTICAL);
        setPadding(ui.dp(15),ui.dp(8),ui.dp(15),ui.dp(10));
        queue=ui.column();
        queueBox=new ScrollView(a) {
            protected void onMeasure(int w,int h) {
                int max=Math.max(ui.dp(86),Math.round(getResources().getDisplayMetrics().heightPixels*.23f));
                super.onMeasure(w,MeasureSpec.makeMeasureSpec(max,MeasureSpec.AT_MOST));
            }
        };
        queueBox.addView(queue);
        queueBox.setBackground(ui.rounded(0xff222222,16));
        queueBox.setClipToOutline(true);
        queueBox.setVisibility(GONE);
        conflict=ui.column();
        conflict.setVisibility(GONE);
        conflict.setBackground(ui.rounded(0xff232325,16));
        ui.pad(conflict,14,9);
        for (View v:new View[]{queueBox,conflict}) {
            LayoutParams lp=new LayoutParams(FILL,FIT);
            lp.bottomMargin=ui.dp(8);
            addView(v,lp);
        }
        LinearLayout editor=ui.column();
        editor.setBackground(ui.outlined(0xff222222,0xff3a3a3a,23));
        editor.setPadding(ui.dp(16),ui.dp(6),ui.dp(9),ui.dp(6));
        addView(editor,FILL,FIT);
        notes=new PlayNotes(ui);
        editor.addView(notes,FILL,FIT);
        FrameLayout entry=new FrameLayout(a);
        editor.addView(entry,FILL,FIT);
        input=ui.edit("输入消息");
        input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setSingleLine(false);
        input.setMaxLines(6);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(16000)});
        input.setImeOptions(EditorInfo.IME_ACTION_SEND|EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setBackground(null);
        input.setContentDescription("输入消息");
        input.setPadding(0,ui.dp(7),ui.dp(6),ui.dp(7));
        input.setMinHeight(ui.dp(38));
        input.setIncludeFontPadding(false);
        entry.addView(input,FILL,FIT);
        ghost=ui.row();
        suggestion=ui.text("",ui.font,0xff939398);
        suggestion.setMaxLines(3);
        suggestion.setEllipsize(android.text.TextUtils.TruncateAt.END);
        ui.pad(suggestion,0,7);
        ui.flex(ghost,suggestion);
        ImageView fill=ui.tool(R.drawable.ic_fill,"填入预测，不发送",()->{
            if (!prediction.isEmpty() && input.length()==0) {
                String text=prediction;
                prediction="";
                input.setText(text);
                input.setSelection(input.length());
            }
        });
        fill.setImageTintList(android.content.res.ColorStateList.valueOf(MUTED));
        ui.pad(fill,3,3);
        fill.setBackground(ui.outlined(0x00000000,0xff636367,6));
        FrameLayout target=new FrameLayout(a);
        target.addView(fill,new FrameLayout.LayoutParams(ui.dp(22),ui.dp(22),Gravity.CENTER));
        ui.click(target,fill::performClick);
        target.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        ghost.addView(target,ui.dp(40),ui.dp(38));
        ghost.setGravity(Gravity.TOP);
        entry.addView(ghost,FILL,FIT);
        ghost.setVisibility(GONE);

        LinearLayout bar=ui.row();
        editor.addView(bar);
        model=ui.button("跟随 Codex",()->pick(false));
        effort=ui.button("思考深度",()->pick(true));
        for (TextView v:new TextView[]{model,effort}) {
            v.setTextColor(0xffcccccc);
            v.setSingleLine();
            v.setEllipsize(android.text.TextUtils.TruncateAt.END);
            v.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_down,15,MUTED),null);
            v.setCompoundDrawablePadding(ui.dp(3));
            v.setMinHeight(ui.dp(44));
            v.setMinWidth(0);
            ui.pad(v,0,0);
        }
        LinearLayout selectors=ui.row();
        selectors.addView(model,new LayoutParams(FIT,FIT,1));
        ui.space(selectors,12);
        selectors.addView(effort);
        FrameLayout left=new FrameLayout(a);
        left.addView(selectors,FIT,FIT);
        ui.flex(bar,left);
        immediate=ui.button("立即发送",()->submit("steer",true));
        immediate.setTextSize(13);
        immediate.setVisibility(GONE);
        bar.addView(immediate);
        ui.space(bar,8);
        submit=ui.button("",()->{
            if (canStop) ui.send("stop","turn",str(ui.thread(),"turn"));
            else submit("send",false);
        });
        submit.setMinWidth(ui.dp(38));
        submit.setMinHeight(ui.dp(38));
        submit.setTextSize(13);
        submit.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        submit.setTextColor(0xff111111);
        bar.addView(submit,FIT,ui.dp(38));
        stats=new UsageBar();
        LayoutParams usageLayout=new LayoutParams(FILL,FIT);
        usageLayout.gravity=Gravity.CENTER_HORIZONTAL;
        usageLayout.topMargin=ui.dp(8);
        addView(stats,usageLayout);
        ui.watch(input,text->{
            conflict.setVisibility(GONE);
            if (!loading && !ui.draftKey().isEmpty()) a.save("draft:"+ui.draftKey(),text);
            if (!loading) update();
        });
        input.setOnFocusChangeListener((v,focus)->{ if (focus && ui.transcript.following) ui.transcript.end(); });
        input.setOnEditorActionListener((v,action,event)->{
            if (event!=null && event.isShiftPressed()) return false;
            if (action!=EditorInfo.IME_ACTION_SEND && (event==null || event.getKeyCode()!=KeyEvent.KEYCODE_ENTER)) return false;
            if (event==null || (event.getAction()==KeyEvent.ACTION_DOWN && event.getRepeatCount()==0)) submit("send",false);
            return true;
        });
        restyle();
    }

    boolean waiting() { return !sentKey.isEmpty(); }

    void restyle() {
        input.setTextSize(ui.font);
        suggestion.setTextSize(ui.font);
        lineHeight(input,1.52f);
        lineHeight(suggestion,1.52f);
        model.setTextSize(Math.max(12,ui.font-1));
        effort.setTextSize(Math.max(12,ui.font-1));
        usage(usage);
    }

    void reset() {
        ticket=prediction=queueKey="";
        starting=sendingQueued=false;
        queue(new JSONArray());
        loading=true;
        notes.load();
        input.setText(a.saved("draft:"+ui.draftKey()));
        input.setSelection(input.length());
        loading=false;
        String pref=a.saved("pick:"+ui.draftKey());
        selection=null;
        if (!pref.isEmpty()) try { selection=new JSONObject(pref); }
        catch (JSONException bad) { a.save("pick:"+ui.draftKey(),""); }
        usage(null);
        update();
    }

    void offline() {
        conflict.setVisibility(GONE);
        if (waiting() || sendingQueued) ui.toast("连接中断，请核对记录后再发送");
        sentKey=queueKey=ticket=prediction="";
        sendingQueued=false;
        ui.transcript.offline();
        queue(queued);
        update();
    }

    private static String number(JSONObject o,String k,String pattern) {
        return o==null || o.isNull(k)?"—":String.format(Locale.ROOT,pattern,o.optDouble(k));
    }
    void usage(JSONObject m) {
        usage=m;
        stats.removeAllViews();
        String cost="会话 —";
        if (m!=null && !m.isNull("usd")) {
            double usd=m.optDouble("usd");
            cost=(m.optBoolean("partial")?"部分约 ":"会话约 ")+(usd>0 && usd<.0001?"<$0.0001":
                    number(m,"usd",usd>0 && usd<.01?"$%.4f":"$%.2f"));
        }
        String[] values={number(m,"tps","%.0f")+" tok/s","缓存命中 "+number(m,"hit","%.2f")+"%",
                cost,"剩余 "+number(m,"remaining","%.0f")+"%"};
        int i=0;
        for (String value:values) {
            TextView t=ui.text(value,Math.max(12,ui.font*.82f),i==0?0xffeab16c:i==3?0xffa1d2f7:0xffb8b8bb);
            t.setSingleLine();
            stats.addView(t,FIT,FIT);
            i++;
        }
    }

    // Keep each metric together; switch to two columns only when the four labels don't fit.
    private final class UsageBar extends ViewGroup {
        int columns, rowHeight;
        UsageBar() { super(ui.a); }
        protected void onMeasure(int w,int h) {
            int width=Math.min(ui.dp(510),MeasureSpec.getSize(w));
            int total=0;
            rowHeight=0;
            for (int i=0;i<getChildCount();i++) {
                View v=getChildAt(i);
                v.measure(MeasureSpec.makeMeasureSpec(width/2,MeasureSpec.AT_MOST),0);
                total+=v.getMeasuredWidth();
                rowHeight=Math.max(rowHeight,v.getMeasuredHeight());
            }
            columns=total+ui.dp(24)>width?2:4;
            setMeasuredDimension(width,columns==4?rowHeight:rowHeight*2+ui.dp(3));
        }
        protected void onLayout(boolean changed,int l,int t,int r,int b) {
            for (int start=0;start<getChildCount();start+=columns) {
                int free=r-l;
                for (int i=0;i<columns;i++) free-=getChildAt(start+i).getMeasuredWidth();
                int gap=free/(columns+1), x=gap, y=start==0?0:rowHeight+ui.dp(3);
                for (int i=0;i<columns;i++) {
                    View v=getChildAt(start+i);
                    v.layout(x,y,x+v.getMeasuredWidth(),y+rowHeight);
                    x+=v.getMeasuredWidth()+gap;
                }
            }
        }
    }

    private boolean canSendNow() {
        JSONObject chat=ui.thread();
        return ui.connected && ui.queueActions && running(chat)
                && (chat.optBoolean("mine") || chat.optBoolean("canSteer"));
    }

    private boolean pausedQueue() {
        String status=str(ui.thread(),"status");
        return ui.directSteer && (status.equals("interrupted") || status.equals("failed"));
    }

    private void linkedHelp() {
        Views.Sheet sheet=ui.new Sheet("如何立即发送","关闭",.65f);
        TextView hint=ui.text("这轮任务没有联动，消息会在本轮结束后发送。\n\n下次请从手机发起任务，或在电脑端连接程序中点「联动打开 Codex」再开始任务。",ui.font,WHITE);
        ui.pad(hint,6,12);
        sheet.body.addView(hint);
        sheet.show();
    }

    void queue(JSONArray items) {
        if (items.length()>0) ticket=prediction="";
        if (starting && items.length()==0) ui.cancelStart(ui.current);
        queued=items;
        queue.removeAllViews();
        boolean busy=running(ui.thread());
        canSteer=canSendNow();
        starting=!busy && !pausedQueue() && items.length()>0 && ui.connected;
        int first=starting?1:0;
        if (!starting) ui.transcript.outgoing("",null);
        for (int i=0;i<items.length();i++) {
            JSONObject item=items.optJSONObject(i);
            String key=str(item,"id");
            if (sendingQueued && key.equals(queueKey)) continue;
            TextView withdraw=ui.button("撤回",()->queuedAction(item,false));
            withdraw.setTextColor(0xffbbbbbb);
            withdraw.setEnabled(ui.connected && queueKey.isEmpty());
            if (i<first) {
                ui.queuedStart(ui.current,key);
                ui.transcript.outgoing(str(item,"text"),withdraw);
                continue;
            }
            if (queue.getChildCount()>0) ui.divider(queue,0);
            LinearLayout box=ui.column(), line=ui.row();
            box.setPadding(ui.dp(13),ui.dp(11),ui.dp(13),ui.dp(1));
            TextView label=ui.text(str(item,"text"),ui.font,WHITE);
            label.setSingleLine();
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            box.addView(label,FILL,FIT);
            ui.flex(line,ui.text("已排队",Math.max(12,ui.font-1),MUTED));
            if ((busy || pausedQueue()) && ui.queueActions) {
                TextView now=canSteer || pausedQueue() ? ui.button("立即发送",()->queuedAction(item,true))
                        : ui.button("如何立即发送",this::linkedHelp);
                now.setEnabled(withdraw.isEnabled());
                line.addView(now);
            }
            line.addView(withdraw);
            box.addView(line);
            queue.addView(box);
        }
        queueBox.setVisibility(queue.getChildCount()==0?GONE:VISIBLE);
    }

    private void queuedAction(JSONObject item,boolean now) {
        if (!ui.connected || !queueKey.isEmpty()) return;
        String key=str(item,"id");
        queueKey=key;
        sendingQueued=now;
        if (now) {
            ui.keyboard(input,false);
            ui.transcript.immediate(key,str(item,"text"));
        }
        queue(queued);
        update();
        if (now) ui.send(pausedQueue()?"startQueued":"sendNow","key",key,"turn",str(ui.thread(),"turn"));
        else ui.send("withdraw","key",key);
    }

    private String value(String k) {
        for (JSONObject item:new JSONObject[]{selection,ui.thread(),ui.menu})
            if (!str(item,k).isEmpty()) return str(item,k);
        return "";
    }
    private JSONObject choice(String id) {
        JSONArray choices=array(ui.menu,"choices");
        for (int i=0;i<choices.length();i++) {
            JSONObject item=choices.optJSONObject(i);
            if (str(item,"id").equals(id)) return item;
        }
        return null;
    }
    static List<String> levels(JSONObject item) {
        List<String> result=new ArrayList<>();
        JSONArray list=array(item,"levels");
        for (int i=0;i<list.length();i++) result.add(list.optString(i));
        if (item!=null && item.optBoolean("auto") && !result.contains("auto")) result.add(0,"auto");
        return result;
    }
    static String depth(String level) {
        switch (level) {
            case "low":return "低";
            case "minimal":return "最低";
            case "none":return "关闭";
            case "medium":return "中";
            case "high":return "高";
            case "xhigh":return "极高";
            case "persistent":return "持续";
            case "auto":return "Auto";
            case "":return "思考深度";
            default:return level;
        }
    }
    private void select(JSONObject pick) {
        selection=pick;
        a.save("pick:"+ui.draftKey(),pick==null?"":pick.toString());
        update();
    }
    void models() {
        ticket=prediction="";
        if (selection!=null) {
            JSONObject selected=choice(str(selection,"model"));
            List<String> levels=levels(selected);
            if (selected==null || (!levels.isEmpty() && !levels.contains(str(selection,"effort")))) {
                select(null);
                ui.toast("之前的模型或思考深度已不可用，已改为跟随 Codex。");
            }
        }
        update();
    }
    private void pick(boolean depth) {
        if (!ui.connected || !ui.canPick) { ui.toast("请先连接支持模型选择的电脑端"); return; }
        if (ui.menu==null) { ui.send("models"); ui.toast("正在读取模型，请稍后重试"); return; }
        List<String> labels=new ArrayList<>();
        List<JSONObject> choices=new ArrayList<>();
        int index=-1;
        String id=value("model"), effort=value("effort");
        if (depth) {
            for (String level:levels(choice(id))) {
                if (level.equals(effort)) index=choices.size();
                labels.add(depth(level));
                choices.add(obj("model",id,"effort",level));
            }
        } else {
            labels.add("跟随 Codex");
            choices.add(null);
            if (selection==null) index=0;
            JSONArray list=array(ui.menu,"choices");
            for (int i=0;i<list.length();i++) {
                JSONObject item=list.optJSONObject(i);
                if (selection!=null && id.equals(str(item,"id"))) index=i+1;
                labels.add(str(item,"name"));
                choices.add(obj("model",str(item,"id"),"effort",levels(item).contains(effort)?effort:item.opt("default")));
            }
        }
        if (labels.isEmpty()) { ui.toast("当前模型没有可选档位"); return; }
        Views.Sheet picker=ui.new Sheet(depth?"思考深度":"选择模型","取消",.78f);
        if (running(ui.thread())) {
            TextView hint=ui.text("排队消息沿用当前设置。新选择在下一次直接发送时生效。",13,MUTED);
            ui.pad(hint,6,10);
            picker.body.addView(hint);
        }
        for (int i=0;i<labels.size();i++) {
            JSONObject option=choices.get(i);
            String detail=option==null?str(ui.menu,"model"):
                    depth && "auto".equals(str(option,"effort"))?"由 Codex++ 按每条消息选择深度":"";
            picker.item(labels.get(i),detail,0,index==i,()->select(option));
        }
        picker.show();
    }

    String predictionModel() {
        String saved=a.saved("predictionModel");
        return saved.isEmpty()?"gpt-6.3-astra":saved;
    }
    boolean automaticPredictions() {
        String saved=a.saved("automaticPredictions");
        return saved.isEmpty()?!"off".equals(predictionModel()):"on".equals(saved);
    }
    private boolean predict() {
        JSONObject turn=ui.transcript.last();
        String mode=str(ui.menu,"predictionMode"), id=str(turn,"id");
        boolean manual="model".equals(mode);
        String model=manual?predictionModel():"";
        boolean enabled=manual?!"off".equals(model) && levels(choice(model)).contains("low")
                :("desktop".equals(mode) || "gateway".equals(mode)) && automaticPredictions();
        boolean ready=a.foreground && ui.connected && ui.canPredict && !ui.current.isEmpty()
                && input.length()==0 && notes.empty() && !waiting() && queued.length()==0 && enabled
                && !ui.thinking(ui.thread())
                && "completed".equals(str(ui.thread(),"status")) && "completed".equals(str(turn,"status"))
                && id.equals(str(ui.thread(),"turn")) && !str(turn,"answer").isEmpty();
        String key=ui.current+":"+id+":"+mode+":"+model;
        if (ready && !ticket.equals(key)) {
            ticket=key;
            prediction="";
            if (manual) ui.send("predict","turn",id,"mode",mode,"model",model);
            else ui.send("predict","turn",id,"mode",mode);
        }
        boolean show=ready && !prediction.isEmpty();
        ghost.setVisibility(show?VISIBLE:GONE);
        if (show && !prediction.contentEquals(suggestion.getText())) suggestion.setText(prediction);
        return show;
    }
    void predicted(JSONObject m) {
        if (!ticket.equals(str(m,"id")+":"+str(m,"turn")+":"+str(m,"mode")+":"+str(m,"model"))) return;
        if (m.has("error")) ui.toast(str(m,"error"));
        prediction=str(m,"text");
        update();
    }
    void update() {
        boolean busy=running(ui.thread()), typed=!notes.empty() || !input.getText().toString().trim().isEmpty();
        boolean own=busy && ui.thread().optBoolean("mine");
        if (queued.length()!=0 && (canSteer!=canSendNow() || starting!=(!busy && !pausedQueue() && ui.connected))) queue(queued);
        boolean stop=own && !typed;
        boolean enabled=ui.connected && !waiting() && (stop || typed);
        boolean queueing=(busy || queued.length()>0) && typed;
        immediate.setVisibility(queueing && ui.directSteer && canSendNow()?VISIBLE:GONE);
        immediate.setEnabled(enabled && queueKey.isEmpty());
        if (canStop!=stop || queueButton!=queueing || submit.getBackground()==null) {
            ui.pad(submit,queueing?13:0,0);
            submit.setText(queueing?"排队":"");
            if (queueing) submit.setBackground(ui.rounded(WHITE,20));
            else {
                LayerDrawable icon=new LayerDrawable(new android.graphics.drawable.Drawable[]{
                    ui.rounded(WHITE,20),stop?ui.rounded(0xff101010,3):ui.glyph(R.drawable.ic_up,23,0xff111111)});
                int side=ui.dp(stop?13:23);
                icon.setLayerSize(1,side,side);
                icon.setLayerGravity(1,Gravity.CENTER);
                submit.setBackground(icon);
            }
        }
        canStop=stop;
        queueButton=queueing;
        submit.setEnabled(enabled);
        submit.setAlpha(enabled?1f:.42f);
        submit.setContentDescription(stop?"停止":queueing?"排队发送":"发送");
        String hint=predict()?"":busy?"回车排队":"输入消息";
        if (!hint.contentEquals(input.getHint())) input.setHint(hint);
        String id=value("model"), label=str(choice(id),"name");
        if (label.isEmpty()) label=id.isEmpty()?"跟随 Codex":id;
        String level=depth(value("effort"));
        effort.setTextColor("Auto".equals(level)?BLUE:0xffcccccc);
        if (!label.contentEquals(model.getText())) model.setText(label);
        if (!level.contentEquals(effort.getText())) effort.setText(level);
    }

    private void submit(String op,boolean inherit) {
        if (!ui.connected || waiting() || ui.draftKey().isEmpty()) return;
        String value=input.getText().toString();
        String message=notes.message(value).trim();
        if (message.isEmpty()) return;
        if (message.codePointCount(0,message.length())>16000) { ui.toast("消息和标签超过 16000 字，请缩短后发送"); return; }
        ui.keyboard(input,false);
        conflict.setVisibility(GONE);
        sentNotes=notes.serialized();
        sentMessage=message;
        sentKey=ui.draftKey();
        sentText=value;
        sentSelection=inherit || running(ui.thread()) || queued.length()>0?null:selection;
        optimistic=!running(ui.thread()) && queued.length()==0 && op.equals("send") && !ui.current.isEmpty();
        if (optimistic) ui.starting(ui.current);
        if (op.equals("steer")) ui.transcript.immediate("",message);
        else if (!running(ui.thread()) && queued.length()==0) ui.transcript.outgoing(message,null);
        if (op.equals("steer")) ui.send(op,"text",message,"turn",str(ui.thread(),"turn"));
        else ui.send(op,"text",message,"project",ui.project.isEmpty()?"-":ui.project,"selection",sentSelection);
        update();
        ui.transcript.end();
    }
    void receipt(JSONObject m) {
        String id=str(m,"id"), type=str(m,"type");
        if ("sent".equals(type)) {
            String key=sentKey;
            sentKey="";
            if (key.isEmpty()) return;
            if (key.equals(ui.draftKey())) ui.transcript.delivered("",true);
            if (!sentNotes.isEmpty() && sentNotes.equals(a.saved("notes:"+key))) {
                a.save("notes:"+key,"");
                if (key.equals(ui.draftKey())) notes.load();
            }
            if (sentText.equals(a.saved("draft:"+key))) a.save("draft:"+key,"");
            if (key.equals(ui.draftKey()) && sentText.contentEquals(input.getText())) input.setText("");
            if (optimistic && m.has("queuedId")) ui.queuedStart(id,str(m,"queuedId"));
            if (m.has("queuedId") && id.equals(ui.current)) {
                queued.put(obj("id",str(m,"queuedId"),"text",sentMessage));
                queue(queued);
            }
            if (!id.equals(str(m,"origin"))) {
                ui.starting(id);
                if (sentSelection!=null) a.save("pick:"+id,sentSelection.toString());
                if (str(m,"origin").isEmpty()) a.save("pick:"+key,"");
                if (key.equals(ui.draftKey())) {
                    if (ui.rows.containsKey(id)) ui.open(id,""); else ui.pending=id;
                }
            }
        } else if (id.equals(ui.current)) {
            if ("steered".equals(type)) ui.transcript.delivered(str(m,"key"),true);
            queueKey="";
            sendingQueued=false;
            for (int i=0;i<queued.length();i++) {
                JSONObject item=queued.optJSONObject(i);
                if (!str(item,"id").equals(str(m,"key"))) continue;
                if ("withdrawn".equals(type) && input.length()==0) input.setText(str(item,"text"));
                queued.remove(i);
                break;
            }
            queue(queued);
            if ("withdrawn".equals(type)) ui.toast("已撤回");
        }
        update();
    }
    void error(JSONObject m) {
        String op=str(m,"op"), code=str(m,"code"), msg=str(m,"message");
        boolean same=sentKey.equals(ui.draftKey()) && !sentKey.isEmpty() && sentText.contentEquals(input.getText()) && sentNotes.equals(notes.serialized());
        if (op.isEmpty() || op.equals("send") || op.equals("steer") || op.equals("forkSend")) {
            if (sentKey.equals(ui.draftKey())) ui.transcript.delivered("",false);
            if (optimistic && waiting()) ui.cancelStart(sentKey);
            if (sentKey.equals(ui.draftKey()) && queued.length()==0) ui.transcript.outgoing("",null);
            sentKey="";
        }
        if (op.isEmpty() || (str(m,"id").equals(ui.current) &&
                (op.equals("withdraw") || op.equals("sendNow") || op.equals("startQueued")))) {
            if (sendingQueued) ui.transcript.delivered(queueKey,false);
            queueKey="";
            sendingQueued=false;
            if (code.equals("unconfirmed") && str(m,"id").equals(ui.current)) {
                for (int i=0;i<queued.length();i++) {
                    JSONObject item=queued.optJSONObject(i);
                    if (str(item,"id").equals(str(m,"key"))) input.append((input.length()>0?"\n":"")+str(item,"text"));
                }
            }
            queue(queued);
        }
        update();
        if (same && (code.equals("writerBusy") || code.equals("settingsBusy"))) {
            boolean mismatch=code.equals("settingsBusy");
            conflict.removeAllViews();
            conflict.addView(ui.title(mismatch?"当前设置无法用于排队":"电脑未接受排队请求，消息未发送",14));
            conflict.addView(ui.text(msg,13,MUTED));
            LinearLayout actions=ui.row();
            ui.flex(actions,ui.button(mismatch?"沿用原设置":"重试原聊天",()->submit("send",mismatch)));
            actions.addView(ui.button("取消",()->conflict.setVisibility(GONE)));
            conflict.addView(actions);
            conflict.setVisibility(VISIBLE);
        } else ui.toast(msg);
    }
}
