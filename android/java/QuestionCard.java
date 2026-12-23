package studio.minigames.codexremote;

import android.graphics.Typeface;
import android.text.InputFilter;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;
import static studio.minigames.codexremote.Views.*;

final class QuestionCard extends LinearLayout {
    private final NativeUi ui;
    private final LinearLayout body, actions;
    private final TextView title, toggle, skip, send;
    private final ScrollView scroll;
    private final List<Field> fields=new ArrayList<>();
    private String key="", turn="";
    private boolean sending;

    QuestionCard(NativeUi ui) {
        super(ui.a);
        this.ui=ui;
        setOrientation(VERTICAL);
        setVisibility(GONE);
        setBackground(ui.outlined(0xff2b2c2e,0xff414244,20));
        LinearLayout bar=ui.row();
        bar.setPadding(ui.dp(15),0,ui.dp(5),0);
        bar.addView(ui.symbol(R.drawable.ic_question,16,MUTED));
        ui.space(bar,7);
        title=ui.title("问题",13);
        title.setTextColor(MUTED);
        ui.flex(bar,title);
        toggle=ui.text("",20,MUTED);
        toggle.setGravity(Gravity.CENTER);
        bar.addView(toggle,ui.dp(40),ui.dp(44));
        ui.click(bar,()->expand(!expanded()));
        addView(bar,FILL,FIT);

        scroll=new ScrollView(ui.a);
        body=ui.column();
        body.setPadding(ui.dp(12),0,ui.dp(12),0);
        scroll.addView(body,FILL,FIT);
        addView(scroll,new LayoutParams(FILL,FIT,1));
        actions=ui.row();
        actions.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
        actions.setPadding(ui.dp(12),ui.dp(5),ui.dp(12),ui.dp(11));
        skip=ui.button("跳过",()->submit(true));
        skip.setTextColor(WHITE);
        skip.setBackground(ui.outlined(0xff333436,0xff494a4c,20));
        send=ui.button("发送",()->submit(false));
        send.setTextColor(0xff1a1a1b);
        actions.addView(skip);
        ui.space(actions,8);
        actions.addView(send);
        for (TextView button:new TextView[]{skip,send}) {
            button.setMinHeight(ui.dp(39));
            ui.pad(button,17,6);
        }
        addView(actions,FILL,FIT);
    }

    protected void onMeasure(int width,int height) {
        int available=MeasureSpec.getSize(height);
        int cap=Math.min(available,Math.max(ui.dp(165),Math.round(available*.56f)));
        super.onMeasure(width,MeasureSpec.makeMeasureSpec(cap,MeasureSpec.AT_MOST));
    }

    boolean expanded() { return getVisibility()==VISIBLE && scroll.getVisibility()==VISIBLE; }

    void expand(boolean show) {
        if (!show && hasFocus()) {
            ui.keyboard(this,false);
            clearFocus();
        }
        toggle.setText(show?"×":"⌃");
        toggle.setContentDescription(show?"收起问题":"展开问题");
        title.setText(show?"问题"+(fields.size()>1?"  ·  "+fields.size()+" 题":""):"有问题待回答");
        scroll.setVisibility(show?VISIBLE:GONE);
        actions.setVisibility(show?VISIBLE:GONE);
    }

    void display(JSONObject prompt) {
        sending=false;
        String next=str(prompt,"key");
        if (key.equals(next)) { refresh(); return; }
        expand(false);
        fields.clear();
        body.removeAllViews();
        key=next;
        turn=str(prompt,"turn");
        JSONArray questions=array(prompt,"questions");
        if (questions.length()==0) { setVisibility(GONE); return; }
        for (int i=0;i<questions.length();i++) {
            if (i>0) { ui.space(body,9); ui.divider(body,0); ui.space(body,12); }
            fields.add(new Field(questions.optJSONObject(i),i));
        }
        skip.setText(fields.size()==1?"跳过":"全部跳过");
        scroll.scrollTo(0,0);
        setVisibility(VISIBLE);
        expand(prompt.optBoolean("blocking",true));
        refresh();
    }

    void retry() { sending=false; refresh(); }

    private void refresh() {
        boolean answered=false;
        for (Field f:fields) answered|=!f.value().isEmpty();
        send.setEnabled(answered && !sending && ui.connected);
        send.setBackground(ui.rounded(send.isEnabled()?WHITE:0xff78797a,20));
        send.setText(sending?"发送中…":"发送");
        skip.setEnabled(!sending && ui.connected);
    }

    private void submit(boolean skipAll) {
        if (sending || !ui.connected || key.isEmpty()) return;
        JSONArray answers=new JSONArray();
        for (Field f:fields) {
            String value=f.value();
            answers.put(skipAll || value.isEmpty()?JSONObject.NULL:value);
        }
        sending=true;
        refresh();
        ui.keyboard(this,false);
        ui.send("answer","key",key,"turn",turn,"answers",answers);
    }

    private final class Field {
        final List<LinearLayout> choices=new ArrayList<>();
        final JSONArray options;
        EditText input;
        int selected=-1;

        Field(JSONObject q,int index) {
            String header=str(q,"header");
            if (!header.isEmpty() && !"问题".equals(header)) {
                TextView hint=ui.text(header,12,MUTED);
                ui.pad(hint,4,3);
                body.addView(hint);
            }
            TextView label=ui.text(str(q,"question"),ui.font,WHITE);
            label.setTypeface(Typeface.DEFAULT_BOLD);
            ui.pad(label,4,7);
            body.addView(label,FILL,FIT);
            options=array(q,"options");
            for (int i=0;i<options.length();i++) {
                JSONObject option=options.optJSONObject(i);
                LinearLayout row=ui.row();
                row.setMinimumHeight(ui.dp(44));
                ui.pad(row,5,6);
                TextView number=ui.text(String.valueOf(i+1),13,MUTED);
                number.setGravity(Gravity.CENTER);
                number.setBackground(ui.outlined(0xff353638,0xff47484a,5));
                row.addView(number,ui.dp(23),ui.dp(23));
                ui.space(row,9);
                LinearLayout detail=ui.column();
                detail.addView(ui.text(str(option,"label"),ui.font,WHITE));
                String note=str(option,"description");
                if (!note.isEmpty()) detail.addView(ui.text(note,Math.max(12,ui.font-2),MUTED));
                ui.flex(row,detail);
                final int position=i;
                ui.click(row,()->{
                    if (sending) return;
                    if (input!=null) {
                        input.setText("");
                        if (input.hasFocus()) { ui.keyboard(input,false); input.clearFocus(); }
                    }
                    select(selected==position?-1:position);
                });
                choices.add(row);
                body.addView(row,FILL,FIT);
            }
            if (options.length()==0 || q.optBoolean("isOther")) {
                input=ui.edit(options.length()==0?"输入回答":"或自行撰写回复");
                input.setContentDescription("回答问题 "+(index+1));
                input.setSaveEnabled(false);
                input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4000)});
                if (q.optBoolean("isSecret"))
                    input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
                else { input.setSingleLine(false); input.setMaxLines(4); }
                input.setBackground(null);
                input.setCompoundDrawables(ui.glyph(R.drawable.ic_edit,16,MUTED),null,null,null);
                input.setCompoundDrawablePadding(ui.dp(9));
                ui.pad(input,7,11);
                ui.watch(input,value->select(-1));
                body.addView(input,FILL,FIT);
            }
        }

        void select(int next) {
            if (selected>=0) {
                choices.get(selected).setSelected(false);
                choices.get(selected).setBackground(null);
            }
            selected=next;
            if (next>=0) {
                choices.get(next).setSelected(true);
                choices.get(next).setBackground(ui.outlined(0xff233c51,0xff4c87b0,12));
            }
            refresh();
        }

        String value() {
            if (selected>=0) return str(options.optJSONObject(selected),"label");
            return input==null?"":input.getText().toString().trim();
        }
    }
}
