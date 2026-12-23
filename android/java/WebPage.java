package studio.minigames.codexremote;

import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.text.TextUtils;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import static studio.minigames.codexremote.Views.*;

final class WebPage extends LinearLayout {
    final WebView web;
    private final NativeUi ui;
    private final TextView title, domain, error;
    private final ProgressBar progress;
    private Uri current;
    private boolean closing;

    static Uri address(String raw) {
        if (raw==null || raw.contains("\\")) return null;
        Uri url=Uri.parse(raw).normalizeScheme();
        if (!("https".equals(url.getScheme()) || "http".equals(url.getScheme())) ||
                TextUtils.isEmpty(url.getHost()) || url.getUserInfo()!=null) return null;
        return url;
    }

    static void menu(NativeUi ui,Uri url,Runnable reload) {
        Views.Sheet sheet=ui.new Sheet(url.getHost(),"取消",.70f);
        TextView path=ui.text(url.toString(),13,MUTED);
        path.setMaxLines(3);
        path.setEllipsize(TextUtils.TruncateAt.END);
        ui.pad(path,5,10);
        sheet.body.addView(path,FILL,FIT);
        sheet.item("在系统浏览器中打开","",R.drawable.ic_link,false,()->{
            Intent intent=new Intent(Intent.ACTION_VIEW,url).addCategory(Intent.CATEGORY_BROWSABLE);
            // Resolve a generic URL so verified links do not launch the site's native app.
            Intent generic=new Intent(Intent.ACTION_VIEW,Uri.parse("https://example.org/")).addCategory(Intent.CATEGORY_BROWSABLE);
            ResolveInfo browser=ui.a.getPackageManager().resolveActivity(generic,PackageManager.MATCH_DEFAULT_ONLY);
            if (browser!=null && !"android".equals(browser.activityInfo.packageName))
                intent.setPackage(browser.activityInfo.packageName);
            try { ui.a.startActivity(intent); }
            catch (ActivityNotFoundException | SecurityException e) { ui.toast("没有可用的浏览器"); }
        });
        sheet.item("复制链接","",R.drawable.ic_copy,false,()->{
            ui.a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("网页链接",url.toString()));
            if (android.os.Build.VERSION.SDK_INT<33) ui.toast("链接已复制");
        });
        if (reload!=null) sheet.item("重新加载","",0,false,reload);
        sheet.show();
    }

    WebPage(NativeUi ui,Uri url) {
        super(ui.a);
        this.ui=ui;
        current=url;
        setOrientation(VERTICAL);
        setBackgroundColor(0xff131313);
        setClickable(true);
        LinearLayout bar=ui.row();
        ui.pad(bar,5,4);
        ImageView back=ui.tool(R.drawable.ic_chev,"返回聊天",this::close);
        back.setRotation(180);
        bar.addView(back);
        LinearLayout heading=ui.column();
        title=ui.title(url.getHost(),15);
        title.setGravity(Gravity.CENTER);
        domain=ui.text("",12,MUTED);
        domain.setGravity(Gravity.CENTER);
        domain.setSingleLine();
        domain.setEllipsize(TextUtils.TruncateAt.END);
        heading.addView(title,FILL,FIT);
        heading.addView(domain,FILL,FIT);
        ui.flex(bar,heading);
        web=new WebView(ui.a);
        bar.addView(ui.tool(R.drawable.ic_more,"网页操作",()->menu(ui,current,web::reload)));
        addView(bar,FILL,FIT);
        progress=new ProgressBar(ui.a,null,android.R.attr.progressBarStyleHorizontal);
        addView(progress,FILL,ui.dp(2));
        error=ui.text("",14,MUTED);
        error.setGravity(Gravity.CENTER);
        ui.pad(error,20,18);
        error.setVisibility(GONE);
        ui.click(error,web::reload);
        addView(error,FILL,FIT);
        ui.flex(this,web);

        WebSettings settings=web.getSettings();
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        CookieManager.getInstance().setAcceptThirdPartyCookies(web,false);
        web.setBackgroundColor(0xff171717);
        web.setWebViewClient(new WebViewClient(){
            public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest request) {
                return address(request.getUrl().toString())==null;
            }
            public void onPageStarted(WebView view,String target,android.graphics.Bitmap icon) {
                Uri next=address(target);
                if (next==null) return;
                current=next;
                title.setText(next.getHost());
                domain.setText("");
                error.setVisibility(GONE);
                web.setVisibility(VISIBLE);
            }
            public void doUpdateVisitedHistory(WebView view,String target,boolean reload) {
                Uri page=address(target);
                if (page!=null) {
                    current=page;
                    domain.setText(page.getHost());
                }
            }
            public void onReceivedError(WebView view,WebResourceRequest request,WebResourceError failure) {
                if (!request.isForMainFrame()) return;
                error.setText("无法加载网页，点此重试，或从右上角用系统浏览器打开。");
                error.setVisibility(VISIBLE);
                web.setVisibility(INVISIBLE);
            }
            public boolean onRenderProcessGone(WebView view,RenderProcessGoneDetail detail) {
                dispose();
                ui.toast("网页已停止运行，请重新打开");
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient(){
            public void onReceivedTitle(WebView view,String value) {
                title.setText(value);
                domain.setText(current.getHost());
            }
            public void onProgressChanged(WebView view,int percent) {
                progress.setProgress(percent);
                progress.setVisibility(percent<100?VISIBLE:INVISIBLE);
            }
        });
        web.setOnLongClickListener(v->{
            Uri link=address(web.getHitTestResult().getExtra());
            if (link==null) return false;
            menu(ui,link,null);
            return true;
        });
        web.setDownloadListener((target,agent,disposition,mime,size)->{
            Uri link=address(target);
            if (link!=null) menu(ui,link,null);
        });
    }

    void showPage() {
        ui.keyboard(ui,false);
        ui.a.addContentView(this,new ViewGroup.LayoutParams(FILL,FILL));
        ui.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setTranslationX(ui.getWidth());
        ui.animate().translationX(-ui.getWidth()*.28f).setDuration(230).start();
        animate().translationX(0).setDuration(230).withEndAction(()->{
            if (!closing && ui.browser==this) ui.setVisibility(INVISIBLE);
        }).start();
        web.loadUrl(current.toString());
    }

    void back() {
        if (web.canGoBack()) web.goBack();
        else close();
    }

    void close() {
        if (closing) return;
        closing=true;
        ui.keyboard(web,false);
        ui.setVisibility(VISIBLE);
        ui.animate().translationX(0).setDuration(205).start();
        animate().translationX(getWidth()).setDuration(205).withEndAction(this::dispose).start();
    }

    void dispose() {
        if (ui.browser!=this) return;
        ui.browser=null;
        animate().cancel();
        ui.animate().cancel();
        ui.setVisibility(VISIBLE);
        ui.setTranslationX(0);
        ui.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        ((ViewGroup)getParent()).removeView(this);
        removeView(web);
        web.destroy();
    }
}
