package studio.minigames.codexremote;

import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.Build;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import org.json.JSONArray;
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
    private Transfer download;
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
        return key.matches("#(image|video)-[0-9]{1,18}-([0-9]{1,9}|g|v|u[0-9]{1,5})");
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

    void gallery(LinearLayout box,JSONArray keys) {
        HorizontalScrollView strip=new HorizontalScrollView(ui.a);
        strip.setHorizontalScrollBarEnabled(false);
        LinearLayout row=ui.row();
        for (int i=0;i<keys.length();i++) {
            String key=keys.optString(i);
            if (!valid(key)) continue;
            if (row.getChildCount()>0) ui.space(row,4);
            Thumb tile=new Thumb(key,"已检查的图像");
            tile.note.setText("…");
            row.addView(tile,ui.dp(108),ui.dp(82));
        }
        strip.addView(row);
        box.addView(strip,FILL,FIT);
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
    void clear() {
        pause();
        if (download!=null) download.cancel();
        download=null;
        cache.evictAll();
    }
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
            if (key.endsWith("-v")) {
                int width=Math.max(ui.dp(40),Math.round(ui.dp(82)*(float)bitmap.getWidth()/bitmap.getHeight()));
                if (getLayoutParams().width!=width) {
                    getLayoutParams().width=width;
                    requestLayout();
                }
            }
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
        String filename;
        Transfer(String key,boolean preview) {
            this.key=key;
            this.preview=preview;
            id=ui.current;
        }
        abstract void complete(File file, Drawable drawable,String error);
        void progress(int percent) {}
        void cancel() {
            cancelled=true;
            Link.close(socket);
            if (temp!=null) temp.delete();
        }
        void deliver(Drawable drawable,String error) {
            ui.post(()->{
                if (cancelled || !id.equals(ui.current) || !ui.a.foreground) {
                    if (download==this) download=null;
                    cancel();
                    return;
                }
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
                boolean attachment=key.startsWith("#file-");
                if (attachment) {
                    filename=new File(header.getString("name")).getName();
                    if (!ext.matches("apk|pdf|zip|docx|xlsx|pptx|csv") ||
                            !filename.toLowerCase(Locale.ROOT).endsWith("."+ext)) throw new IOException();
                } else if (!ext.matches(video?"mp4|m4v|mov|webm|mkv":"jpeg|png|webp|bmp|gif")) throw new IOException();
                if (size<=0 || size>(video?1024L:attachment?128L:64L)*1024*1024) throw new IOException();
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
                deliver(video || attachment?null:decode(temp,preview),"");
            } catch (Exception e) {
                if (!cancelled) deliver(null,"读取失败，请检查连接和文件格式");
            } finally {
                socket=null;
                if (temp!=null && (cancelled || preview)) temp.delete();
            }
        }
    }

    void saveFile(String key) {
        if (download!=null) { ui.toast("正在读取文件…"); return; }
        ui.toast("正在从电脑读取文件…");
        download=new Transfer(key,false) {
            void complete(File file,Drawable drawable,String error) {
                if (!error.isEmpty()) { ui.toast(error); finishSave(null); return; }
                Intent save=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,filename);
                try { ui.a.startActivityForResult(save,9); }
                catch (android.content.ActivityNotFoundException e) {
                    ui.toast("没有可用的文件管理器");
                    finishSave(null);
                }
            }
        };
        workers.execute(download);
    }

    void finishSave(Uri target) {
        Transfer task=download;
        download=null;
        if (task==null) return;
        if (target==null || !"content".equals(target.getScheme())) { task.cancel(); return; }
        workers.execute(()->{
            try (InputStream in=new FileInputStream(task.temp);
                 OutputStream out=ui.a.getContentResolver().openOutputStream(target,"wt")) {
                if (out==null) throw new IOException();
                byte[] buffer=new byte[65536];
                for (int n;(n=in.read(buffer))!=-1;) out.write(buffer,0,n);
            } catch (IOException | SecurityException e) {
                ui.post(()->ui.toast("保存失败，请检查剩余空间和写入权限"));
                return;
            } finally { task.temp.delete(); }
            ui.post(()->ui.toast("已保存 "+task.filename));
        });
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

    void open(String key,String label,boolean video) {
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
                    photo.transform(1,0,0);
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
        final Matrix matrix=new Matrix();
        float scale=1, offsetX, offsetY, lastX, lastY;

        Zoom() {
            super(ui.a);
            // Keep touch coordinates in screen pixels. Only the drawable moves.
            setScaleType(ScaleType.MATRIX);
            pinch=new ScaleGestureDetector(ui.a,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
                public boolean onScale(ScaleGestureDetector d) {
                    transform(scale*d.getScaleFactor(),offsetX,offsetY);
                    return true;
                }
            });
            pinch.setQuickScaleEnabled(false);
            gesture=new GestureDetector(ui.a,new GestureDetector.SimpleOnGestureListener(){
                public boolean onDown(MotionEvent e) { return true; }
                public boolean onDoubleTap(MotionEvent e) {
                    transform(scale>1?1:2.5f,0,0);
                    return true;
                }
            });
        }

        protected void onSizeChanged(int w,int h,int oldW,int oldH) {
            super.onSizeChanged(w,h,oldW,oldH);
            transform(scale,offsetX,offsetY);
        }

        void transform(float value,float x,float y) {
            Drawable image=getDrawable();
            if (image==null || getWidth()==0 || getHeight()==0) return;
            float w=image.getIntrinsicWidth(), h=image.getIntrinsicHeight();
            scale=Math.min(5,Math.max(1,value));
            float fit=Math.min(getWidth()/w,getHeight()/h)*scale;
            float left=(getWidth()-w*fit)/2, top=(getHeight()-h*fit)/2;
            offsetX=left<0?Math.max(left,Math.min(-left,x)):0;
            offsetY=top<0?Math.max(top,Math.min(-top,y)):0;
            matrix.setScale(fit,fit);
            matrix.postTranslate(left+offsetX,top+offsetY);
            setImageMatrix(matrix);
        }

        public boolean onTouchEvent(MotionEvent e) {
            pinch.onTouchEvent(e);
            gesture.onTouchEvent(e);
            int action=e.getActionMasked();
            // After a pinch, continue from the finger that stayed on the screen.
            int index=action==MotionEvent.ACTION_POINTER_UP && e.getActionIndex()==0?1:0;
            float x=e.getX(index), y=e.getY(index);
            if (scale>1 && e.getPointerCount()==1 &&
                    (action==MotionEvent.ACTION_MOVE || action==MotionEvent.ACTION_UP)) {
                transform(scale,offsetX+x-lastX,offsetY+y-lastY);
            }
            lastX=x;
            lastY=y;
            return true;
        }
    }
}
