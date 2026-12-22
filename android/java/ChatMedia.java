package studio.minigames.codexremote;

import android.app.Dialog;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.Build;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.SSLSocket;
import static studio.minigames.codexremote.Views.*;

final class ChatMedia {
    private final NativeUi ui;
    private final ExecutorService workers=Executors.newFixedThreadPool(2);
    private final Set<Thumb> attached=new HashSet<>();
    private final LruCache<String,Bitmap> cache=new LruCache<String,Bitmap>(12*1024*1024) {
        protected int sizeOf(String key,Bitmap value) { return value.getByteCount(); }
    };
    private Dialog viewer;
    private final Runnable checkVisibility=()->{
        for (Thumb thumb:attached) thumb.check();
    };

    ChatMedia(NativeUi ui) {
        this.ui=ui;
        ui.getViewTreeObserver().addOnScrollChangedListener(this::refresh);
        ui.getViewTreeObserver().addOnGlobalLayoutListener(this::refresh);
        File[] stale=ui.a.getCacheDir().listFiles((dir,name)->name.startsWith("chat-media-"));
        if (stale!=null) for (File file:stale) file.delete();
    }

    static boolean valid(String key) {
        return key.matches("#(image|video)-[0-9]{1,18}-([0-9]{1,9}|g|u[0-9]{1,5})");
    }

    void add(LinearLayout box,String key,String label) {
        if (!valid(key)) return;
        if (key.startsWith("#video-")) {
            TextView play=ui.button("▶   "+(label.isEmpty()?"播放视频":label),()->open(key,label,true));
            play.setBackground(ui.rounded(SURFACE,14));
            play.setContentDescription("播放视频："+label);
            play.setMinHeight(ui.dp(64));
            ui.put(box,play,7);
        } else {
            Thumb tile=new Thumb(key,label);
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(FILL,ui.dp(210));
            p.setMargins(0,ui.dp(7),0,ui.dp(7));
            box.addView(tile,p);
        }
    }

    void refresh() {
        if (attached.isEmpty() || !ui.a.foreground) return;
        ui.removeCallbacks(checkVisibility);
        ui.postDelayed(checkVisibility,100);
    }

    void pause() {
        ui.removeCallbacks(checkVisibility);
        if (viewer!=null) viewer.dismiss();
        for (Thumb thumb:attached) thumb.cancel();
    }
    void clear() { pause(); cache.evictAll(); }
    void destroy() { clear(); workers.shutdownNow(); }

    private final class Thumb extends FrameLayout {
        final String key;
        final ImageView image;
        final TextView note;
        Transfer task;
        boolean failed;

        Thumb(String key,String label) {
            super(ui.a);
            this.key=key;
            setBackground(ui.rounded(0xff1c1c1e,12));
            setClipToOutline(true);
            image=new ImageView(ui.a);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            addView(image,FILL,FILL);
            note=ui.text("正在读取图片…",13,MUTED);
            note.setGravity(Gravity.CENTER);
            addView(note,FILL,FILL);
            setContentDescription("查看图片："+label);
            ui.click(this,()->open(key,label,false));
        }
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            attached.add(this);
            refresh();
        }
        protected void onDetachedFromWindow() {
            attached.remove(this);
            cancel();
            super.onDetachedFromWindow();
        }
        void cancel() {
            if (task!=null) task.cancel();
            task=null;
            image.setImageDrawable(null);
        }
        void display(Bitmap bitmap) {
            image.setImageBitmap(bitmap);
            note.setVisibility(GONE);
        }
        void check() {
            if (!ui.a.foreground || !ui.connected || !isShown() || !getLocalVisibleRect(new Rect())) {
                if (task!=null || image.getDrawable()!=null) cancel();
                return;
            }
            if (failed || task!=null || image.getDrawable()!=null) return;
            Bitmap saved=cache.get(key);
            if (saved!=null) { display(saved); return; }
            note.setVisibility(VISIBLE);
            task=new Transfer(key,true) {
                void complete(File file,Drawable drawable,String error) {
                    task=null;
                    if (drawable instanceof BitmapDrawable) {
                        Bitmap bitmap=((BitmapDrawable)drawable).getBitmap();
                        cache.put(key,bitmap);
                        display(bitmap);
                    } else {
                        failed=true;
                        note.setText(error+"\n点按查看原图");
                    }
                }
            };
            workers.execute(task);
        }
    }

    private abstract class Transfer implements Runnable {
        final String key,id;
        final boolean preview;
        volatile SSLSocket socket;
        volatile boolean cancelled;
        File temp;
        Transfer(String key,boolean preview) {
            this.key=key;
            this.preview=preview;
            id=ui.current;
        }
        abstract void complete(File file, Drawable drawable,String error);
        void progress(int percent) {}
        void cancel() {
            cancelled=true;
            SSLSocket s=socket;
            if (s!=null) try { s.close(); } catch (IOException ignored) {}
            if (temp!=null) temp.delete();
        }
        void deliver(Drawable drawable,String error) {
            ui.post(()->{
                if (cancelled || !id.equals(ui.current) || !ui.a.foreground) { cancel(); return; }
                complete(temp,drawable,error);
            });
        }
        public void run() {
            Link link=Link.instance;
            if (cancelled) return;
            if (link==null) { deliver(null,"请先连接电脑"); return; }
            try (SSLSocket s=link.media(id,key,preview)) {
                socket=s;
                if (cancelled) return;
                BufferedInputStream in=new BufferedInputStream(s.getInputStream(),65536);
                ByteArrayOutputStream line=new ByteArrayOutputStream();
                for (int c;(c=in.read())!='\n';) {
                    if (c<0 || line.size()>2048) throw new IOException();
                    line.write(c);
                }
                JSONObject header=new JSONObject(line.toString(StandardCharsets.UTF_8.name()));
                if (!"media".equals(header.optString("type"))) {
                    deliver(null,header.optString("message","请更新电脑连接程序"));
                    return;
                }
                long size=header.getLong("size");
                String ext=header.getString("ext");
                boolean video=key.startsWith("#video-");
                if (!ext.matches(video?"mp4|m4v|mov|webm|mkv":"jpeg|png|webp|bmp|gif") ||
                        size<=0 || size>(video?1024L:64L)*1024*1024) throw new IOException();
                temp=File.createTempFile("chat-media-","."+ext,ui.a.getCacheDir());
                try (FileOutputStream out=new FileOutputStream(temp)) {
                    byte[] buf=new byte[65536];
                    int last=-1;
                    for (long received=0;received<size;) {
                        if (cancelled) return;
                        int n=in.read(buf,0,(int)Math.min(size-received,buf.length));
                        if (n<0) throw new EOFException();
                        out.write(buf,0,n);
                        received+=n;
                        int pct=(int)(received*100/size);
                        if (!preview && pct!=last) {
                            last=pct;
                            ui.post(()->{if (!cancelled) progress(pct);});
                        }
                    }
                }
                if (cancelled) return;
                deliver(video?null:decode(temp,preview),"");
            } catch (Exception e) {
                if (!cancelled) deliver(null,"读取失败，请检查连接和文件格式");
            } finally {
                socket=null;
                if (temp!=null && (cancelled || preview)) temp.delete();
            }
        }
    }

    private Drawable decode(File file,boolean preview) throws IOException {
        int max=preview?800:3200;
        if (Build.VERSION.SDK_INT>=28) {
            return ImageDecoder.decodeDrawable(ImageDecoder.createSource(file),(decoder,info,source)->{
                int w=info.getSize().getWidth(), h=info.getSize().getHeight();
                if (Math.max(w,h)>max) {
                    float scale=(float)max/Math.max(w,h);
                    decoder.setTargetSize(Math.max(1,Math.round(w*scale)),Math.max(1,Math.round(h*scale)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
        }
        BitmapFactory.Options opt=new BitmapFactory.Options();
        opt.inJustDecodeBounds=true;
        BitmapFactory.decodeFile(file.getPath(),opt);
        opt.inJustDecodeBounds=false;
        opt.inSampleSize=1;
        while (Math.max(opt.outWidth,opt.outHeight)/opt.inSampleSize>max) opt.inSampleSize*=2;
        Bitmap bitmap=BitmapFactory.decodeFile(file.getPath(),opt);
        if (bitmap==null) throw new IOException();
        return new BitmapDrawable(ui.getResources(),bitmap);
    }

    private void open(String key,String label,boolean video) {
        if (!ui.connected) { ui.toast("请先连接电脑"); return; }
        Dialog dialog=new Dialog(ui.a,android.R.style.Theme_Material_NoActionBar_Fullscreen);
        viewer=dialog;
        FrameLayout root=new FrameLayout(ui.a);
        root.setBackgroundColor(Color.BLACK);
        TextView status=ui.text(video?"正在读取视频…":"正在读取原图…",15,WHITE);
        status.setGravity(Gravity.CENTER);
        root.addView(status,FILL,FILL);
        VideoView player=video?new VideoView(ui.a):null;
        Zoom photo=video?null:new Zoom();
        if (video) {
            root.addView(player,0,new FrameLayout.LayoutParams(FILL,FILL,Gravity.CENTER));
            player.setVisibility(View.INVISIBLE);
        } else root.addView(photo,0,new FrameLayout.LayoutParams(FILL,FILL));
        TextView close=ui.icon("×","关闭预览",dialog::dismiss);
        close.setBackground(ui.rounded(0x99000000,24));
        FrameLayout.LayoutParams params=new FrameLayout.LayoutParams(ui.dp(46),ui.dp(46),Gravity.TOP|Gravity.END);
        params.setMargins(ui.dp(14),ui.dp(36),ui.dp(14),0);
        root.addView(close,params);
        Transfer task=new Transfer(key,false) {
            void progress(int percent) { status.setText("正在读取  "+percent+"%"); }
            void complete(File file,Drawable drawable,String error) {
                if (!error.isEmpty()) { status.setText(error); return; }
                status.setVisibility(View.GONE);
                if (!video) {
                    photo.setContentDescription(label);
                    photo.setImageDrawable(drawable);
                    if (drawable instanceof Animatable) ((Animatable)drawable).start();
                    return;
                }
                player.setVisibility(View.VISIBLE);
                player.setMediaController(new MediaController(ui.a));
                player.setOnErrorListener((v,what,extra)->{
                    status.setVisibility(View.VISIBLE);
                    status.setText("设备不支持此视频编码");
                    return true;
                });
                player.setVideoPath(file.getAbsolutePath());
                player.start();
            }
        };
        dialog.setContentView(root);
        dialog.setOnDismissListener(d->{
            if (video) player.stopPlayback();
            else if (photo.getDrawable() instanceof Animatable) ((Animatable)photo.getDrawable()).stop();
            task.cancel();
            viewer=null;
        });
        dialog.show();
        workers.execute(task);
    }

    private final class Zoom extends ImageView {
        final ScaleGestureDetector pinch;
        final GestureDetector gesture;
        Zoom() {
            super(ui.a);
            setScaleType(ScaleType.FIT_CENTER);
            pinch=new ScaleGestureDetector(ui.a,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
                public boolean onScale(ScaleGestureDetector d) {
                    zoom(getScaleX()*d.getScaleFactor());
                    return true;
                }
            });
            gesture=new GestureDetector(ui.a,new GestureDetector.SimpleOnGestureListener(){
                public boolean onDown(MotionEvent e) { return true; }
                public boolean onDoubleTap(MotionEvent e) { zoom(getScaleX()>1?1:2.5f); return true; }
                public boolean onScroll(MotionEvent e1,MotionEvent e2,float dx,float dy) {
                    if (!pinch.isInProgress()) pan(getTranslationX()-dx,getTranslationY()-dy);
                    return true;
                }
            });
        }
        void zoom(float value) {
            float scale=Math.min(5,Math.max(1,value));
            setScaleX(scale);
            setScaleY(scale);
            pan(getTranslationX(),getTranslationY());
        }
        void pan(float x,float y) {
            float maxX=getWidth()*(getScaleX()-1)/2, maxY=getHeight()*(getScaleY()-1)/2;
            setTranslationX(Math.max(-maxX,Math.min(maxX,x)));
            setTranslationY(Math.max(-maxY,Math.min(maxY,y)));
        }
        public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            gesture.onTouchEvent(e);
            return true;
        }
    }
}
