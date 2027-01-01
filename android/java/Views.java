package studio.minigames.codexremote;

import android.animation.ValueAnimator;
import android.app.Dialog;
import android.graphics.*;
import android.graphics.drawable.*;
import android.text.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import java.util.function.Consumer;
import org.json.*;

class Views extends LinearLayout {
    static final int WHITE=0xfff6f6f6, MUTED=0xffaaaab0, BLUE=0xff76c4ff, SURFACE=0xff252527;
    static final int FILL=-1, FIT=-2;
    final Main a;
    int font;

    Views(Main activity) {
        super(activity);
        a=activity;
        font=a.prefs.getInt("fontSize",14);
        setOrientation(VERTICAL);
        setBackgroundColor(0xff0a0a0a);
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
    GradientDrawable outlined(int color,int stroke,float radius) {
        GradientDrawable d=rounded(color,radius);
        d.setStroke(dp(1),stroke);
        return d;
    }

    Drawable glyph(int res,int size,int color) {
        Drawable d=a.getDrawable(res).mutate();
        d.setTint(color);
        d.setBounds(0,0,dp(size),dp(size));
        return d;
    }
    ImageView symbol(int res,int size,int color) {
        ImageView v=new ImageView(a);
        v.setImageDrawable(glyph(res,size,color));
        v.setLayoutParams(new LayoutParams(dp(size),dp(size)));
        return v;
    }
    ImageView tool(int res,String label,Runnable action) {
        ImageView v=symbol(res,23,WHITE);
        v.setContentDescription(label);
        v.setLayoutParams(new LayoutParams(dp(44),dp(44)));
        pad(v,10,10);
        click(v,action);
        return v;
    }
    ImageView inlineTool(int res,String label,Runnable action) {
        ImageView v=symbol(res,15,MUTED);
        v.setContentDescription(label);
        v.setTooltipText(label);
        v.setLayoutParams(new LayoutParams(dp(36),dp(36)));
        pad(v,10,10);
        click(v,action);
        return v;
    }
    void copy(String label,String value) {
        a.getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText(label,value));
        if (android.os.Build.VERSION.SDK_INT<33) toast("已复制"+label);
    }
    void divider(LinearLayout parent,int inset) {
        View rule=new View(a);
        rule.setBackgroundColor(0xff38383b);
        LayoutParams lp=new LayoutParams(FILL,Math.max(1,dp(.65f)));
        lp.leftMargin=dp(inset);
        parent.addView(rule,lp);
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
        t.setTextSize(size);
        t.setTextColor(color);
        t.setText(value);
        t.setIncludeFontPadding(false);
        t.setLineSpacing(0,1.04f);
        return t;
    }
    TextView title(String name,float size) {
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
        b.setMinWidth(dp(44));
        b.setMinHeight(dp(44));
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
    void watch(TextView input,Consumer<String> change) {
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
    static void lineHeight(TextView v,float factor) {
        Paint.FontMetricsInt metrics=v.getPaint().getFontMetricsInt();
        if (android.os.Build.VERSION.SDK_INT>=28) v.setFallbackLineSpacing(false);
        v.setLineSpacing(Math.max(0,v.getTextSize()*factor-(metrics.descent-metrics.ascent)),1f);
    }

    void keyboard(View v,boolean show) {
        InputMethodManager keyboard=a.getSystemService(InputMethodManager.class);
        if (show) {
            v.requestFocus();
            v.post(()->keyboard.showSoftInput(v,InputMethodManager.SHOW_IMPLICIT));
        } else keyboard.hideSoftInputFromWindow(v.getWindowToken(),0);
    }
    private TextView notice;
    private final Runnable hideNotice=()->notice.setVisibility(GONE);
    void toast(String message) {
        if (!a.foreground || !hasWindowFocus()) {
            Toast.makeText(a,message,Toast.LENGTH_SHORT).show();
            return;
        }
        if (notice==null) {
            notice=text("",Math.max(12,font-1),WHITE);
            notice.setBackground(rounded(0xff393939,15));
            notice.setElevation(dp(6));
            notice.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
            pad(notice,16,10);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(FIT,FIT,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
            lp.setMargins(dp(20),0,dp(20),dp(90));
            a.addContentView(notice,lp);
        }
        notice.setMaxHeight(getHeight()/2);
        notice.setText(message);
        notice.setVisibility(VISIBLE);
        removeCallbacks(hideNotice);
        postDelayed(hideNotice,4200);
    }

    // One bottom-anchored, inset-aware window for settings, menus and documents.
    final class Sheet extends Dialog {
        final LinearLayout body;
        final LinearLayout[] pages;

        Sheet(String heading,String close,float fraction,String... tabs) {
            this(heading,close,fraction,560,tabs);
        }

        Sheet(String heading,String close,float fraction,int maxWidth,String... tabs) {
            super(a,R.style.Sheet);
            setTitle(heading);
            setCanceledOnTouchOutside(true);
            Window window=getWindow();
            window.setGravity(Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            LinearLayout panel=new LinearLayout(a) {
                protected void onConfigurationChanged(android.content.res.Configuration config) {
                    super.onConfigurationChanged(config);
                    window.setLayout(Math.min(dp(maxWidth),getResources().getDisplayMetrics().widthPixels),FIT);
                }
                protected void onMeasure(int w,int h) {
                    int width=Math.min(dp(maxWidth),MeasureSpec.getSize(w));
                    int height=Math.min(MeasureSpec.getSize(h),(int)(getResources().getDisplayMetrics().heightPixels*fraction));
                    super.onMeasure(MeasureSpec.makeMeasureSpec(width,MeasureSpec.EXACTLY),
                            MeasureSpec.makeMeasureSpec(height,MeasureSpec.AT_MOST));
                }
            };
            panel.setOrientation(VERTICAL);
            GradientDrawable surface=rounded(0xff19191b,0);
            float r=dp(24);
            surface.setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
            panel.setBackground(surface);
            LinearLayout header=column();
            header.setGravity(Gravity.CENTER_HORIZONTAL);
            header.setPadding(dp(20),dp(8),dp(20),dp(4));
            View grip=new View(a);
            grip.setBackground(rounded(0xff545458,2));
            header.addView(grip,dp(36),dp(4));
            LinearLayout line=row();
            line.setMinimumHeight(dp(48));
            flex(line,title(heading,Math.max(19,font*1.21f)));
            TextView finish=button(close,this::dismiss);
            pad(finish,0,0);
            finish.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
            finish.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
            line.addView(finish);
            header.addView(line,FILL,FIT);
            panel.addView(header,FILL,FIT);
            header.setOnTouchListener(new OnTouchListener(){
                float start;
                public boolean onTouch(View v,MotionEvent e) {
                    switch(e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            panel.animate().cancel();
                            start=e.getRawY()-panel.getTranslationY();
                            break;
                        case MotionEvent.ACTION_MOVE:
                            panel.setTranslationY(Math.max(0,e.getRawY()-start));
                            break;
                        case MotionEvent.ACTION_UP:
                            if (panel.getTranslationY()>dp(68)) { dismiss(); break; }
                        case MotionEvent.ACTION_CANCEL:
                            panel.animate().translationY(0).setDuration(160).start();
                    }
                    return true;
                }
            });
            pages=new LinearLayout[Math.max(1,tabs.length)];
            for (int i=0;i<pages.length;i++) pages[i]=column();
            body=pages[0];
            if (tabs.length==0) panel.addView(scroller(body),FILL,FIT);
            else addTabs(panel,tabs);
            setContentView(panel);
            window.setLayout(Math.min(dp(maxWidth),getResources().getDisplayMetrics().widthPixels),FIT);
        }

        private ScrollView scroller(LinearLayout content) {
            ScrollView scroll=new ScrollView(a);
            content.setPadding(dp(16),0,dp(16),dp(16));
            scroll.addView(content,FILL,FIT);
            scroll.setVerticalScrollBarEnabled(pages.length>1);
            return scroll;
        }

        private void addTabs(LinearLayout panel,String[] labels) {
            LinearLayout tabs=row();
            tabs.setBackground(rounded(0xff29292c,14));
            pad(tabs,3,3);
            LinearLayout.LayoutParams layout=new LinearLayout.LayoutParams(FILL,FIT);
            layout.setMargins(dp(16),dp(4),dp(16),dp(14));
            panel.addView(tabs,layout);
            // Measure the tallest page once per layout; each page keeps its own scroll position.
            ViewAnimator pager=new ViewAnimator(a);
            pager.setMeasureAllChildren(true);
            for (int i=0;i<labels.length;i++) {
                int index=i;
                TextView tab=button(labels[i],()->{
                    int old=pager.getDisplayedChild();
                    if (old==index) return;
                    selectTab((TextView)tabs.getChildAt(old),false);
                    selectTab((TextView)tabs.getChildAt(index),true);
                    pager.setDisplayedChild(index);
                });
                tab.setTextSize(Math.min(16,Math.max(14,font)));
                pad(tab,3,5);
                selectTab(tab,i==0);
                tabs.addView(tab,new LinearLayout.LayoutParams(0,FIT,labels[i].length()>3?1.55f:1f));
                pager.addView(scroller(pages[i]),FILL,FIT);
            }
            panel.addView(pager,FILL,FIT);
        }

        private void selectTab(TextView tab,boolean selected) {
            tab.setSelected(selected);
            tab.setTextColor(selected?WHITE:MUTED);
            tab.setBackground(selected?rounded(0xff434347,11):null);
        }

        void item(String label,String detail,int icon,boolean selected,Runnable action) {
            if (body.getChildCount()>0) divider(body,5);
            LinearLayout line=row();
            line.setMinimumHeight(dp(50));
            pad(line,6,6);
            if (icon!=0) { line.addView(symbol(icon,20,WHITE)); space(line,12); }
            LinearLayout labels=column();
            labels.addView(text(label,font,WHITE));
            if (!detail.isEmpty()) labels.addView(text(detail,Math.max(12,font-2),MUTED));
            flex(line,labels);
            if (selected) {
                line.setSelected(true);
                line.addView(symbol(R.drawable.ic_accept,22,BLUE));
            }
            click(line,()->{ dismiss(); action.run(); });
            body.addView(line,FILL,FIT);
        }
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
