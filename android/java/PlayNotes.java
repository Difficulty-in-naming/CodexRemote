package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.text.InputType;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.function.Consumer;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class PlayNotes extends HorizontalScrollView {
    private final NativeUi ui;
    private final LinearLayout row;
    private JSONArray notes=new JSONArray();

    PlayNotes(NativeUi ui) {
        super(ui.a);
        this.ui=ui;
        row=ui.row();
        addView(row);
        setHorizontalScrollBarEnabled(false);
        setVisibility(GONE);
    }

    boolean empty() { return notes.length()==0; }
    String serialized() { return empty()?"":notes.toString(); }

    void load() {
        String saved=ui.a.saved("notes:"+ui.draftKey());
        try { notes=saved.isEmpty()?new JSONArray():new JSONArray(saved); }
        catch (JSONException e) { notes=new JSONArray(); ui.toast("无法读取试玩标签"); }
        render();
    }

    int next() {
        int number=1;
        for (int i=0;i<notes.length();i++) number=Math.max(number,notes.optJSONObject(i).optInt("n")+1);
        return number;
    }

    void add(JSONObject shot,JSONArray labels) {
        String path=str(shot,"path").replace('\\','/');
        String info="Unity 试玩 · "+str(shot,"scene")+" · "+shot.optInt("width")+"×"+shot.optInt("height");
        if (labels.length()==0) labels.put(obj("n",0,"text",""));
        for(int i=0;i<labels.length();i++) {
            JSONObject label=labels.optJSONObject(i);
            notes.put(obj("path",path,"info",info,"n",label.optInt("n"),"text",str(label,"text")));
        }
        changed();
    }

    String message(String draft) {
        StringBuilder result=new StringBuilder(draft);
        String previous="";
        for(int i=0;i<notes.length();i++) {
            JSONObject note=notes.optJSONObject(i);
            String path=str(note,"path");
            if (!path.equals(previous)) {
                result.append("\n").append(str(note,"info")).append("\n![试玩截图](").append(path).append(")");
                previous=path;
            }
            int n=note.optInt("n");
            String text=str(note,"text");
            if (n>0) result.append("\n标签 ").append(n).append("：").append(text.isEmpty()?"见图中标记":text);
            else if (!text.isEmpty()) result.append("\n").append(text);
        }
        return result.toString();
    }

    private void changed() {
        ui.a.save("notes:"+ui.draftKey(),serialized());
        render();
        ui.composer.update();
    }

    private void render() {
        setVisibility(empty()?GONE:VISIBLE);
        row.removeAllViews();
        for(int i=0;i<notes.length();i++) {
            final int index=i;
            JSONObject note=notes.optJSONObject(i);
            int n=note.optInt("n");
            String title=n==0?"试玩截图":"标签 "+n;
            String text=str(note,"text");
            TextView chip=ui.button(title+(text.isEmpty()?"  ＋":"   "+text),()->{
                String key=ui.draftKey();
                edit(title,text,value->{
                    if (!key.equals(ui.draftKey()) || notes.opt(index)!=note) return;
                    if (value==null) notes.remove(index);
                    else try { note.put("text",value); } catch (JSONException e) { throw new IllegalArgumentException(e); }
                    changed();
                });
            });
            chip.setSingleLine();
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setMaxWidth(ui.dp(185));
            chip.setBackground(ui.rounded(0xff20374b,16));
            ui.pad(chip,12,4);
            row.addView(chip);
            ui.space(row,7);
        }
    }

    void edit(String title,String text,Consumer<String> save) {
        EditText field=ui.edit("这里想怎么改？");
        field.setSingleLine(false);
        field.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        field.setMinLines(2);
        field.setMaxLines(6);
        field.setGravity(Gravity.TOP|Gravity.START);
        field.setText(text);
        field.setSelection(text.length());
        LinearLayout box=ui.column();
        ui.pad(box,22,12);
        box.addView(field,FILL,FIT);
        AlertDialog dialog=new AlertDialog.Builder(ui.a).setTitle(title).setView(box)
            .setNegativeButton("取消",null)
            .setNeutralButton("删除", (d,i)->save.accept(null))
            .setPositiveButton("暂存",(d,i)->save.accept(field.getText().toString().trim())).create();
        dialog.setOnShowListener(d->ui.keyboard(field,true));
        dialog.show();
    }
}
