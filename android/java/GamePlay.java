package studio.minigames.codexremote;

import android.app.AlertDialog;
import android.app.Dialog;
import android.graphics.*;
import android.media.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;
import org.json.*;
import static studio.minigames.codexremote.Views.*;

final class GamePlay extends Dialog implements SurfaceHolder.Callback {
    private final NativeUi ui;
    private final String thread;
    private final SurfaceView video;
    private final FrameLayout stage, edge;
    private final LinearLayout tools, actions;
    private LinearLayout editor;
    private final TextView status, pause, stop, retry;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService upload=Executors.newSingleThreadExecutor();
    private volatile SSLSocket socket;
    private volatile boolean closed;
    private boolean paused, streaming, saving, keepSnapshots, preferHevc=true;
    private JSONArray pendingLabels;
    private int width, height, seq, lastInput, shown, fps, ms=-1;
    private volatile int ack, kbps;
    private long interval;
    private String codec;
    private final long[] starts=new long[256];
    private final int[] phases=new int[256];
    private final ConcurrentHashMap<Long,Integer> marks=new ConcurrentHashMap<>();

    GamePlay(NativeUi ui) {
        super(ui.a,R.style.Dark);
        this.ui=ui;
        thread=ui.current;
        stage=new FrameLayout(ui.a);
        stage.setBackgroundColor(Color.BLACK);
        stage.setMotionEventSplittingEnabled(false);
        video=new SurfaceView(ui.a);
        video.getHolder().addCallback(this);
        video.setContentDescription("Unity 游戏画面");
        video.setOnTouchListener(this::touch);
        stage.addView(video,new FrameLayout.LayoutParams(FILL,FILL,Gravity.CENTER));
        stage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->fit());

        edge=new FrameLayout(ui.a);
        edge.setContentDescription("显示工具栏");
        edge.setOnClickListener(v->showTools(true));
        edge.setOnTouchListener(new View.OnTouchListener() {
            float x,y;
            public boolean onTouch(View v,MotionEvent e) {
                if (e.getActionMasked()==MotionEvent.ACTION_DOWN) { x=e.getX(); y=e.getY(); }
                if (v.isShown() && e.getActionMasked()==MotionEvent.ACTION_MOVE && y-e.getY()>ui.dp(20)
                        && y-e.getY()>Math.abs(x-e.getX())) v.performClick();
                return true;
            }
        });
        View grip=new View(ui.a);
        grip.setBackground(ui.rounded(0x99ffffff,2));
        grip.setTranslationY(ui.dp(6));
        edge.addView(grip,new FrameLayout.LayoutParams(ui.dp(46),ui.dp(3),Gravity.CENTER));
        stage.addView(edge,new FrameLayout.LayoutParams(FILL,ui.dp(26),Gravity.BOTTOM));

        tools=ui.column();
        ui.pad(tools,12,14);
        tools.setGravity(Gravity.CENTER_HORIZONTAL);
        tools.setOnClickListener(v->{ if (streaming) showTools(false); });
        LinearLayout bar=ui.row();
        LinearLayout left=ui.column();
        LinearLayout info=ui.row();
        info.setBackground(ui.rounded(0xe51b1b1f,23));
        ImageView back=ui.tool(R.drawable.ic_chev,"返回聊天",this::dismiss);
        back.setRotation(180);
        info.addView(back);
        status=ui.text("连接 Unity…",13,WHITE);
        status.setPadding(0,ui.dp(6),ui.dp(16),ui.dp(6));
        info.addView(status,FIT,FIT);
        left.addView(info,FIT,FIT);
        ui.flex(bar,left);
        ui.space(bar,8);
        stop=ui.button("停止运行",()->new AlertDialog.Builder(ui.a).setTitle("退出 Unity 运行模式？")
            .setMessage("电脑上的游戏也会停止。只想退出试玩，请点返回。")
            .setPositiveButton("停止运行",(d,i)->send(obj("op","stop"))).setNegativeButton("取消",null).show());
        stop.setTextColor(0xffff978e);
        stop.setBackground(ui.rounded(0xe51b1b1f,23));
        ui.pad(stop,14,4);
        bar.addView(stop);
        tools.addView(bar,FILL,FIT);
        ui.flex(tools,new Space(ui.a));
        actions=ui.row();
        ui.pad(actions,8,4);
        actions.setBackground(ui.rounded(0xef1b1b1f,28));
        pause=ui.button("暂停",()->send(obj("op","pause","paused",!paused)));
        pause.setTextColor(WHITE);
        actions.addView(pause);
        ui.space(actions,6);
        TextView capture=ui.button("截图标注",this::captureFrame);
        capture.setCompoundDrawables(ui.glyph(R.drawable.ic_edit,18,BLUE),null,null,null);
        capture.setCompoundDrawablePadding(ui.dp(6));
        actions.addView(capture);
        ui.space(actions,6);
        actions.addView(ui.tool(R.drawable.ic_down,"收起工具栏",()->showTools(false)));
        tools.addView(actions,FIT,FIT);
        stage.addView(tools,FILL,FILL);
        retry=ui.button("重新连接",()->connect(false));
        retry.setBackground(ui.rounded(SURFACE,22));
        retry.setVisibility(View.GONE);
        stage.addView(retry,new FrameLayout.LayoutParams(FIT,FIT,Gravity.CENTER));
        setContentView(stage);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT>=30) {
            tools.setOnApplyWindowInsetsListener((v,insets)->{
                Insets cutout=insets.getInsets(WindowInsets.Type.displayCutout());
                v.setPadding(ui.dp(12)+cutout.left,ui.dp(14)+cutout.top,
                    ui.dp(12)+cutout.right,ui.dp(14)+cutout.bottom);
                return insets;
            });
            WindowInsetsController bars=getWindow().getInsetsController();
            bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            bars.hide(WindowInsets.Type.systemBars());
        } else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION);
        setOnDismissListener(d->{
            closed=true;
            ui.game=null;
            main.removeCallbacksAndMessages(null);
            Link.close(socket);
            upload.shutdownNow();
        });
        enabled(false);
    }

    private void enabled(boolean live) {
        streaming=live;
        saving=false;
        if (!live && editor!=null) closeEditor();
        actions.setVisibility(live?View.VISIBLE:View.GONE);
        stop.setVisibility(live?View.VISIBLE:View.GONE);
        showTools(!live);
    }

    private void showTools(boolean visible) {
        edge.setVisibility(visible?View.GONE:View.VISIBLE);
        tools.setVisibility(visible?View.VISIBLE:View.GONE);
        if (streaming && visible) {
            actions.setTranslationY(ui.dp(22));
            actions.animate().translationY(0).setDuration(160).start();
        }
    }

    @Override public void onBackPressed() {
        if (saving) return;
        if (editor!=null) closeEditor();
        else if (streaming && tools.isShown()) showTools(false);
        else dismiss();
    }

    private void fit() {
        if (width==0 || stage.getWidth()==0 || stage.getHeight()==0) return;
        float s=Math.min(stage.getWidth()/(float)width,stage.getHeight()/(float)height);
        video.setLayoutParams(new FrameLayout.LayoutParams(Math.round(width*s),Math.round(height*s),Gravity.CENTER));
    }

    public void surfaceCreated(SurfaceHolder holder) { connect(true); }
    public void surfaceChanged(SurfaceHolder holder,int format,int w,int h) {}
    public void surfaceDestroyed(SurfaceHolder holder) { Link.close(socket); }

    private void captureFrame() {
        if (saving || !streaming) return;
        Bitmap frame=Bitmap.createBitmap(width,height,Bitmap.Config.ARGB_8888);
        saving=true;
        try {
            PixelCopy.request(video,frame,result->{
                saving=false;
                if (!closed && streaming) annotate(result==PixelCopy.SUCCESS?frame:null);
            },main);
        } catch (IllegalArgumentException unavailable) {
            saving=false;
            annotate(null);
        }
    }

    private void connect(boolean start) {
        status.setText(start?"正在检查 Unity…":"连接 Unity…");
        pause.setText("暂停");
        paused=false;
        lastInput=seq=ack=shown=fps=0;
        ms=-1;
        marks.clear();
        interval=SystemClock.elapsedRealtime();
        Surface surface=video.getHolder().getSurface();
        new Thread(()->{
            MediaCodec decoder=null;
            Thread drain=null;
            boolean hevc=preferHevc && new MediaCodecList(MediaCodecList.REGULAR_CODECS)
                .findDecoderForFormat(MediaFormat.createVideoFormat("video/hevc",540,1152))!=null;
            String error="已结束试玩";
            boolean idle=false, fallback=false;
            boolean usingHevc=false;
            try (SSLSocket s=Link.instance.auxiliary(obj("op","play","id",thread,"hevc",hevc,"start",start))) {
                socket=s;
                if (closed) return;
                boolean usb=Link.usb(s);
                s.setTcpNoDelay(true);
                s.setSoTimeout(65000);
                DataInputStream in=new DataInputStream(new BufferedInputStream(s.getInputStream(),65536));
                while(!closed) {
                    JSONObject p=header(in);
                    String type=str(p,"type");
                    if ("idle".equals(type)) { idle=true; break; }
                    if ("error".equals(type)) { error=str(p,"message"); break; }
                    if ("readyGame".equals(type)) {
                        s.setSoTimeout(15000);
                        width=p.getInt("w"); height=p.getInt("h");
                        main.post(()->{ keepSnapshots=p.optBoolean("keepSnapshots"); fit(); status.setText("正在获取画面…"); main.post(heartbeat); });
                        continue;
                    }
                    if ("snapshot".equals(type)) {
                        boolean keep=p.optBoolean("keep");
                        main.post(()->{
                            if (closed || !thread.equals(ui.current) || pendingLabels==null) return;
                            ui.composer.notes.add(p,pendingLabels);
                            pendingLabels=null;
                            saving=false;
                            if (keep) {
                                closeEditor();
                                ui.toast("已暂存到原聊天");
                            } else dismiss();
                        });
                        if (keep) continue;
                        return;
                    }
                    if ("stopping".equals(type)) { main.post(this::dismiss); return; }
                    if ("alive".equals(type)) {
                        if (p.has("message")) main.post(()->status.setText(str(p,"message")));
                        continue;
                    }
                    if ("pause".equals(type)) {
                        main.post(()->{
                            paused=p.optBoolean("paused");
                            lastInput=seq;
                            ms=-1;
                            shown=0;
                            interval=SystemClock.elapsedRealtime();
                            status.setText(paused?"已暂停":codec);
                            pause.setText(paused?"继续":"暂停");
                        });
                        continue;
                    }
                    if (!"frame".equals(type)) { error="请更新电脑连接程序"; break; }
                    kbps=p.optInt("kbps");
                    int length=p.getInt("size");
                    if (length<=0 || length>2097152) throw new IOException();
                    byte[] bytes=new byte[length];
                    in.readFully(bytes);
                    if (decoder==null) {
                        usingHevc="hevc".equals(str(p,"codec"));
                        codec=(usb?"USB · ":"")+(usingHevc?"H.265":"H.264");
                        String mime=usingHevc?"video/hevc":"video/avc";
                        MediaFormat format=MediaFormat.createVideoFormat(mime,width,height);
                        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,2097152);
                        format.setInteger(MediaFormat.KEY_PRIORITY,0);
                        format.setInteger(MediaFormat.KEY_OPERATING_RATE,60);
                        format.setInteger(MediaFormat.KEY_FRAME_RATE,60);
                        decoder=MediaCodec.createDecoderByType(mime);
                        if (Build.VERSION.SDK_INT>=30 && decoder.getCodecInfo().getCapabilitiesForType(mime)
                                .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
                            format.setInteger(MediaFormat.KEY_LOW_LATENCY,1);
                        decoder.configure(format,surface,null,0);
                        decoder.setOnFrameRenderedListener((dec,pts,nanos)->{
                            // Some decoders echo our synthetic PTS as the render time.
                            if (socket==s && pts>ack*16667L) rendered(pts,System.nanoTime());
                        },main);
                        decoder.start();
                        android.util.Log.i("CodexPlay",str(p,"encoder")+" -> "+decoder.getName()+" "+width+"x"+height
                                +" usb="+usb);
                        MediaCodec dec=decoder;
                        drain=new Thread(()->render(dec,s),"PlayOutput");
                        drain.start();
                    }
                    int index=decoder.dequeueInputBuffer(1000000);
                    if (index<0) throw new IOException("解码超时");
                    ByteBuffer buf=decoder.getInputBuffer(index);
                    buf.put(bytes);
                    long pts=p.getLong("frame")*16667;
                    marks.put(pts,p.getInt("seq"));
                    decoder.queueInputBuffer(index,0,length,pts,0);
                }
            } catch (Exception e) {
                if (!closed) {
                    android.util.Log.w("CodexPlay",e.getClass().getSimpleName()+": "+e.getMessage());
                    if (usingHevc && ack==0) {
                        fallback=true;
                    } else error="试玩连接中断，请检查电脑和 Unity";
                }
            } finally {
                socket=null;
                if (drain!=null) {
                    try { drain.join(1000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                if (decoder!=null) decoder.release();
                main.removeCallbacks(heartbeat);
            }
            String note=error;
            boolean offer=idle, switchCodec=fallback;
            main.post(()->{
                if (closed) return;
                enabled(false);
                if (switchCodec) {
                    preferHevc=false;
                    connect(false);
                    return;
                }
                status.setText(offer?"Unity 尚未运行":note);
                retry.setText(offer?"进入运行模式":"重新连接");
                retry.setVisibility(View.VISIBLE);
                retry.setOnClickListener(v->{ retry.setVisibility(View.GONE); connect(true); });
            });
        },"CodexPlay").start();
    }

    private static JSONObject header(DataInputStream in) throws Exception {
        ByteArrayOutputStream line=new ByteArrayOutputStream();
        for(int n=0;n<8192;n++) {
            int b=in.read();
            if (b<0) throw new EOFException();
            if (b==10) return new JSONObject(line.toString("UTF-8"));
            line.write(b);
        }
        throw new IOException();
    }

    private void render(MediaCodec decoder,SSLSocket s) {
        MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
        try {
            while (socket==s && !closed) {
                int i=decoder.dequeueOutputBuffer(info,100000);
                if (i>=0) decoder.releaseOutputBuffer(i,true);
            }
        } catch (IllegalStateException e) { Link.close(s); }
    }

    private void rendered(long pts,long nanos) {
        Integer seq=marks.remove(pts);
        if (closed || seq==null) return;
        int frame=(int)(pts/16667);
        for (int i=ack+1;i<frame;i++) marks.remove(i*16667L);
        ack=frame;
        if (!streaming) enabled(true);
        if (!paused && seq>lastInput) {
            lastInput=seq;
            int slot=seq%256;
            ms=(int)((nanos-starts[slot])/1000000);
            android.util.Log.i("CodexPlay","frame="+ack+" input="+seq+" phase="+phases[slot]+" ms="+ms+" touchNs="+starts[slot]);
        }
        shown++;
        long now=SystemClock.elapsedRealtime();
        if (!paused && (now-interval>=1000 || ack==1)) {
            if (ack!=1) fps=(int)Math.round(shown*1000.0/(now-interval));
            shown=0;
            interval=now;
            status.setText(codec+(fps>0?" · "+fps+" fps":"")+(ms>=0?" · "+ms+" ms":""));
            android.util.Log.d("CodexPlay","fps="+fps+" frame="+ack+" kbps="+kbps);
        }
        send(obj("op","ack","frame",ack));
    }

    private final Runnable heartbeat=new Runnable() {
        public void run() {
            if (closed || socket==null) return;
            send(obj("op","ack","frame",ack));
            main.postDelayed(this,500);
        }
    };

    private boolean touch(View v, MotionEvent e) {
        if (!streaming || paused) return false;
        int a=e.getActionMasked();
        int phase=a==MotionEvent.ACTION_DOWN || a==MotionEvent.ACTION_POINTER_DOWN ? 1 :
            a==MotionEvent.ACTION_MOVE ? 2 : a==MotionEvent.ACTION_CANCEL ? 4 : 3;
        for(int i=0;i<e.getPointerCount();i++) {
            if ((phase==1 || phase==3) && i!=e.getActionIndex()) continue;
            int slot=++seq%256;
            starts[slot]=System.nanoTime()-(SystemClock.uptimeMillis()-e.getEventTime())*1000000L;
            phases[slot]=phase;
            send(obj("op","touch","seq",seq,"finger",e.getPointerId(i)+1,"phase",phase,
                "x",Math.max(0f,Math.min(1f,e.getX(i)/v.getWidth())),
                "y",Math.max(0f,Math.min(1f,e.getY(i)/v.getHeight()))));
        }
        return true;
    }

    private void send(JSONObject data) {
        SSLSocket s=socket;
        if (closed || s==null) return;
        upload.execute(()->{
            try { if (s==socket) Link.write(s,data.toString()); }
            catch (IOException e) { Link.close(s); }
        });
    }

    void annotate(Bitmap frame) {
        if (frame==null) { ui.toast("暂时无法截图"); return; }
        tools.setVisibility(View.GONE);
        editor=ui.column();
        editor.setBackgroundColor(Color.BLACK);
        editor.setClickable(true);
        editor.setMotionEventSplittingEnabled(false);
        editor.setGravity(Gravity.CENTER_HORIZONTAL);
        ui.pad(editor,0,12);
        LinearLayout row=ui.row();
        row.setBackground(ui.rounded(SURFACE,26));
        ui.pad(row,6,4);
        row.addView(ui.button("取消",this::closeEditor));
        Sketch sketch=new Sketch(frame);
        ui.flex(editor,sketch);
        TextView hint=ui.text("轻点放标签，点标签写说明，拖动涂鸦",13,MUTED);
        ui.pad(hint,0,8);
        editor.addView(hint,FIT,FIT);
        editor.addView(row,FIT,FIT);
        ui.space(row,6);
        row.addView(sketch.undo);
        ui.space(row,10);
        if (keepSnapshots) row.addView(ui.button("暂存继续",()->snapshot(sketch,true)));
        TextView done=ui.button("放入草稿",()->snapshot(sketch,false));
        done.setBackground(ui.rounded(BLUE,22));
        done.setTextColor(Color.BLACK);
        row.addView(done);
        stage.addView(editor,FILL,FILL);
        sketch.announceForAccessibility(hint.getText());
    }

    private void closeEditor() {
        stage.removeView(editor);
        editor=null;
        showTools(false);
    }

    private static final class Pin {
        final float x,y;
        final int n, lineCount;
        String text="";

        Pin(float x,float y,int n,int lineCount) {
            this.x=x; this.y=y; this.n=n; this.lineCount=lineCount;
        }
    }

    final class Sketch extends View {
        final Bitmap image;
        final ArrayList<Path> lines=new ArrayList<>();
        final ArrayList<Pin> pins=new ArrayList<>();
        final Paint marker=new Paint(Paint.ANTI_ALIAS_FLAG);
        final float radius;
        float startX,startY;
        boolean tracking;
        Path stroke;
        final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        final TextView undo;
        float scale,left,top;

        Sketch(Bitmap image) {
            super(ui.a);
            this.image=image;
            radius=Math.min(image.getWidth(),image.getHeight())*.036f;
            marker.setTextAlign(Paint.Align.CENTER);
            marker.setTypeface(Typeface.DEFAULT_BOLD);
            setContentDescription("在截图上添加标签或涂鸦");
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeJoin(Paint.Join.ROUND);
            undo=ui.button("撤销",()->{
                if (!pins.isEmpty() && pins.get(pins.size()-1).lineCount==lines.size()) pins.remove(pins.size()-1);
                else lines.remove(lines.size()-1);
                changed();
            });
            changed();
        }

        void changed() {
            undo.setEnabled(!lines.isEmpty() || !pins.isEmpty());
            undo.setAlpha(undo.isEnabled()?1:.4f);
            invalidate();
        }

        @Override protected void onSizeChanged(int w,int h,int oldW,int oldH) {
            scale=Math.min((float)w/image.getWidth(),(float)h/image.getHeight());
            left=(w-scale*image.getWidth())/2;
            top=(h-scale*image.getHeight())/2;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float x=(e.getX()-left)/scale, y=(e.getY()-top)/scale;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (x<0 || x>=image.getWidth() || y<0 || y>=image.getHeight()) return false;
                    startX=x; startY=y;
                    tracking=true;
                    stroke=null;
                    break;
                case MotionEvent.ACTION_MOVE:
                case MotionEvent.ACTION_UP:
                    if (!tracking) return false;
                    if (stroke==null && Math.hypot(x-startX,y-startY)*scale>ViewConfiguration.get(ui.a).getScaledTouchSlop()) {
                        stroke=new Path();
                        stroke.moveTo(startX,startY);
                    }
                    if (stroke!=null) {
                        for(int i=0;i<e.getHistorySize();i++)
                            stroke.lineTo((e.getHistoricalX(i)-left)/scale,(e.getHistoricalY(i)-top)/scale);
                        stroke.lineTo(x,y);
                    }
                    if (e.getActionMasked()==MotionEvent.ACTION_UP) {
                        tracking=false;
                        if (stroke==null) tap(startX,startY);
                        else lines.add(stroke);
                        stroke=null;
                    }
                    break;
                case MotionEvent.ACTION_CANCEL:
                    tracking=false;
                    stroke=null;
                    break;
            }
            changed();
            return true;
        }

        void tap(float x,float y) {
            for (Pin pin:pins) {
                if (Math.hypot(pin.x-x,pin.y-y)<=Math.max(radius,ui.dp(18)/scale)) {
                    ui.composer.notes.edit("标签 "+pin.n,pin.text,value->{
                        if (value==null) pins.remove(pin);
                        else pin.text=value;
                        changed();
                    });
                    return;
                }
            }
            int n=pins.isEmpty()?ui.composer.notes.next():pins.get(pins.size()-1).n+1;
            float inset=radius*1.14f;
            pins.add(new Pin(Math.max(inset,Math.min(image.getWidth()-inset,x)),
                Math.max(inset,Math.min(image.getHeight()-inset,y)),n,lines.size()));
        }

        JSONArray labels() {
            JSONArray result=new JSONArray();
            for (Pin pin:pins) result.put(obj("n",pin.n,"text",pin.text));
            return result;
        }

        void paintLines(Canvas canvas) {
            float size=Math.max(3,Math.min(image.getWidth(),image.getHeight())*.009f);
            pen.setStrokeWidth(size*1.55f);
            pen.setColor(Color.WHITE);
            for (Path path:lines) canvas.drawPath(path,pen);
            if (stroke!=null) canvas.drawPath(stroke,pen);
            pen.setStrokeWidth(size);
            pen.setColor(0xffff3349);
            for (Path path:lines) canvas.drawPath(path,pen);
            if (stroke!=null) canvas.drawPath(stroke,pen);
            for (Pin pin:pins) {
                marker.setColor(WHITE);
                canvas.drawCircle(pin.x,pin.y,radius*1.12f,marker);
                marker.setColor(0xff155ae3);
                canvas.drawCircle(pin.x,pin.y,radius,marker);
                marker.setColor(Color.WHITE);
                marker.setTextSize(radius*(pin.n<10?1.26f:pin.n<100?1f:.77f));
                canvas.drawText(String.valueOf(pin.n),pin.x,pin.y-(marker.ascent()+marker.descent())/2,marker);
            }
        }

        @Override protected void onDraw(Canvas c) {
            c.translate(left,top);
            c.scale(scale,scale);
            c.clipRect(0,0,image.getWidth(),image.getHeight());
            c.drawBitmap(image,0,0,pen);
            paintLines(c);
        }
    }

    private void snapshot(Sketch sketch,boolean keep) {
        SSLSocket s=socket;
        if (s==null) return;
        Bitmap image=sketch.image.copy(Bitmap.Config.ARGB_8888,true);
        sketch.paintLines(new Canvas(image));
        pendingLabels=sketch.labels();
        saving=true;
        editor.removeAllViews();
        editor.setGravity(Gravity.CENTER);
        editor.addView(ui.text("正在添加截图…",15,WHITE));
        upload.execute(()->{
            try {
                ByteArrayOutputStream bytes=new ByteArrayOutputStream();
                if (!image.compress(Bitmap.CompressFormat.JPEG,94,bytes)) throw new IOException();
                Link.write(s,obj("op","snapshot","size",bytes.size(),"keep",keep).toString());
                bytes.writeTo(s.getOutputStream());
            } catch (IOException e) { Link.close(s); }
            finally { image.recycle(); }
        });
    }
}
