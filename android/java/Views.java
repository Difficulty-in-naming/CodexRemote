package studio.minigames.codexremote;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.graphics.*;
import android.graphics.drawable.*;
import android.text.*;
import android.util.TypedValue;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.function.Consumer;
import org.json.*;

class Views extends LinearLayout {
    static final int WHITE=0xfff4f4f5, MUTED=0xffaaaab0, BLUE=0xff67b6ff, SURFACE=0xff232325;
    static final int FILL=-1, FIT=-2;
    final Main a;
    int font;

    Views(Main activity) {
        super(activity);
        a=activity;
        font=a.prefs.getInt("fontSize",14);
        setOrientation(VERTICAL);
        setBackgroundColor(0xff101010);
    }

    static JSONObject obj(Object... fields) {
        JSONObject result=new JSONObject();
        try {
            for (int i=0;i<fields.length;i+=2) result.put((String)fields[i],fields[i+1]);
        } catch (JSONException e) { throw new IllegalArgumentException(e); }
        return result;
    }

    static String str(JSONObject o,String key) {
        return o==null || o.isNull(key) ? "" : o.optString(key);
    }

    static JSONArray array(JSONObject o,String key) {
        JSONArray v=o==null ? null : o.optJSONArray(key);
        return v==null ? new JSONArray() : v;
    }

    static boolean running(JSONObject o) { return "inProgress".equals(str(o,"status")); }
    int dp(float n) { return Math.round(getResources().getDisplayMetrics().density*n); }
    void pad(View v,int x,int y) { v.setPadding(dp(x),dp(y),dp(x),dp(y)); }
    GradientDrawable rounded(int color,float radius) {
        GradientDrawable d=new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }
    LinearLayout column() {
        LinearLayout v=new LinearLayout(a);
        v.setOrientation(VERTICAL);
        return v;
    }
    LinearLayout row() {
        LinearLayout v=new LinearLayout(a);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }
    void flex(LinearLayout parent,View v) {
        parent.addView(v,parent.getOrientation()==VERTICAL ? new LayoutParams(FILL,0,1) : new LayoutParams(0,FIT,1));
    }
    void space(LinearLayout parent,int n) { parent.addView(new Space(a),dp(n),dp(n)); }
    void put(LinearLayout parent,View child,int vertical) {
        LayoutParams params=new LayoutParams(FILL,FIT);
        params.setMargins(0,dp(vertical),0,dp(vertical));
        parent.addView(child,params);
    }
    TextView text(CharSequence value,float size,int color) {
        TextView t=new TextView(a);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP,size);
        t.setTextColor(color);
        t.setText(value);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(dp(2),1.07f);
        return t;
    }
    TextView title(String name,int size) {
        TextView v=text(name,size,WHITE);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }
    void click(View v,Runnable run) {
        v.setOnClickListener(x->run.run());
        v.setFocusable(true);
        v.setForeground(new RippleDrawable(android.content.res.ColorStateList.valueOf(0x26ffffff),null,rounded(WHITE,14)));
    }
    TextView button(String name,Runnable run) {
        TextView b=text(name,font,BLUE);
        b.setMinWidth(dp(42));
        b.setMinHeight(dp(42));
        b.setGravity(Gravity.CENTER);
        pad(b,9,4);
        click(b,run);
        return b;
    }
    TextView icon(String mark,String label,Runnable run) {
        TextView b=button(mark,run);
        b.setTextColor(WHITE);
        b.setTextSize(23);
        b.setContentDescription(label);
        return b;
    }
    void watch(EditText input,Consumer<String> change) {
        input.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable s){ change.accept(s.toString()); }
        });
    }
    EditText edit(String hint) {
        EditText e=new EditText(a);
        e.setTextSize(font);
        e.setTextColor(WHITE);
        e.setHintTextColor(0xff909096);
        e.setHint(hint);
        e.setSingleLine();
        e.setBackground(rounded(SURFACE,14));
        pad(e,14,11);
        return e;
    }
    void keyboard(View v,boolean show) {
        InputMethodManager keyboard=a.getSystemService(InputMethodManager.class);
        if (show) {
            v.requestFocus();
            v.post(()->keyboard.showSoftInput(v,InputMethodManager.SHOW_IMPLICIT));
        } else keyboard.hideSoftInputFromWindow(getWindowToken(),0);
    }
    void toast(String s) { Toast.makeText(a,s,Toast.LENGTH_SHORT).show(); }
    AlertDialog dialog(String heading,View content) {
        ScrollView scroll=new ScrollView(a);
        scroll.addView(content);
        pad(scroll,20,10);
        return new AlertDialog.Builder(a).setTitle(heading).setView(scroll).setPositiveButton("完成",null).show();
    }
    View dot() {
        View v=new View(a);
        v.setContentDescription("未读");
        v.setBackground(rounded(0xff27a8ff,6));
        return v;
    }

    // Rotate a cached 16dp layer. Align all visible rings to the same 50ms ticks.
    final class Ring extends ImageView implements ViewTreeObserver.OnScrollChangedListener,
            ViewTreeObserver.OnGlobalLayoutListener {
        boolean moving;
        final Runnable tick=new Runnable() {
            public void run() {
                if (!moving) return;
                long now=android.os.SystemClock.uptimeMillis();
                setRotation((now%1600)*360f/1600);
                postDelayed(this,50-now%50);
            }
        };
        final Rect clip=new Rect();
        Ring() {
            super(a);
            setImageResource(R.drawable.spinner);
            setLayerType(LAYER_TYPE_HARDWARE,null);
            setContentDescription("执行中");
        }
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            getViewTreeObserver().addOnScrollChangedListener(this);
            getViewTreeObserver().addOnGlobalLayoutListener(this);
        }
        protected void onDetachedFromWindow() {
            getViewTreeObserver().removeOnScrollChangedListener(this);
            getViewTreeObserver().removeOnGlobalLayoutListener(this);
            moving=false;
            removeCallbacks(tick);
            super.onDetachedFromWindow();
        }
        public void onScrollChanged() { refresh(); }
        public void onGlobalLayout() { refresh(); }
        public void onWindowFocusChanged(boolean focus) {
            super.onWindowFocusChanged(focus);
            refresh();
        }
        void refresh() {
            boolean show=a.foreground && hasWindowFocus() && isShown() && getLocalVisibleRect(clip)
                    && ValueAnimator.areAnimatorsEnabled();
            if (show==moving) return;
            moving=show;
            if (moving) tick.run(); else removeCallbacks(tick);
        }
    }
}
