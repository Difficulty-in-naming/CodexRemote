package studio.minigames.codexremote;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.hardware.Camera;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;

@SuppressWarnings("deprecation")
public class Scan extends Activity implements TextureView.SurfaceTextureListener {
    Camera camera;
    TextureView preview;
    final QRCodeReader decoder = new QRCodeReader();
    long last;
    public void onCreate(Bundle b) {
        super.onCreate(b);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        setContentView(preview);
        TextView title = new TextView(this);
        title.setText("对准电脑上的配对二维码");
        title.setGravity(Gravity.CENTER);
        title.setTextSize(17);
        title.setTextColor(Color.WHITE);
        title.setBackgroundColor(0x99000000);
        int pad = (int)(getResources().getDisplayMetrics().density*32);
        title.setPadding(0,pad,0,pad);
        addContentView(title,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
    }
    protected void onResume(){
        super.onResume();
        if (preview.isAvailable()) start(preview.getSurfaceTexture());
    }
    protected void onPause(){ release(); super.onPause(); }
    void release(){
        if (camera!=null) {
            camera.setPreviewCallback(null);
            camera.release();
            camera=null;
        }
    }
    void start(SurfaceTexture texture) {
        if (camera!=null) return;
        try {
            camera=Camera.open();
            Camera.Parameters p=camera.getParameters();
            Camera.Size best=null;
            for (Camera.Size s:p.getSupportedPreviewSizes())
                if (best==null || Math.abs(s.width-1280)<Math.abs(best.width-1280)) best=s;
            p.setPreviewSize(best.width,best.height);
            if(p.getSupportedFocusModes().contains("continuous-picture")) p.setFocusMode("continuous-picture");
            camera.setParameters(p);
            camera.setDisplayOrientation(90);
            camera.setPreviewTexture(texture);
            camera.setPreviewCallback((data,c)->{
                long now=android.os.SystemClock.elapsedRealtime();
                if(now-last<230 || isFinishing() || camera==null) return;
                last=now;
                Camera.Size s=c.getParameters().getPreviewSize();
                PlanarYUVLuminanceSource src=new PlanarYUVLuminanceSource(data,s.width,s.height,0,0,s.width,s.height,false);
                try {
                    String code=decoder.decode(new BinaryBitmap(new HybridBinarizer(src))).getText();
                    if(code.matches(Computers.PAIR)){
                        setResult(RESULT_OK,new Intent().putExtra("code",code));
                        finish();
                    }
                } catch(ReaderException ignored) {} finally {decoder.reset();}
            });
            camera.startPreview();
        } catch(Exception e) {
            Toast.makeText(this,"无法使用相机，请粘贴配对码",Toast.LENGTH_LONG).show();
            finish();
        }
    }
    public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){start(t);}
    public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){}
    public void onSurfaceTextureUpdated(SurfaceTexture t){}
    public boolean onSurfaceTextureDestroyed(SurfaceTexture t){release();return true;}
}
