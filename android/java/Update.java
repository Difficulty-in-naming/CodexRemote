package studio.minigames.codexremote;

import android.content.*;
import android.content.pm.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
import java.util.Arrays;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;

/** Grants the system installer read access to one verified APK, never to other app files. */
public class Update extends ContentProvider {
    static final String MIME = "application/vnd.android.package-archive";

    static File file(Context c) { return new File(c.getCacheDir(), "update.apk"); }
    static Uri uri(Context c) { return Uri.parse("content://"+c.getPackageName()+".updates/update.apk"); }
    static PackageInfo installed(Context c) {
        try {
            return c.getPackageManager().getPackageInfo(c.getPackageName(), PackageManager.GET_SIGNATURES);
        } catch (PackageManager.NameNotFoundException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static final String RELEASES = "https://github.com/Difficulty-in-naming/CodexRemote/releases/";

    static boolean preview(Context c) { return c.getPackageName().endsWith(".preview"); }

    private static HttpsURLConnection request(String url,String method) throws IOException {
        HttpsURLConnection connection=(HttpsURLConnection)new URL(url).openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setUseCaches(false);
        connection.setRequestMethod(method);
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent","CodexRemote-Android");
        return connection;
    }

    static String latest() throws IOException {
        HttpsURLConnection connection=request(RELEASES+"latest","HEAD");
        try {
            int status=connection.getResponseCode();
            String url=connection.getHeaderField("Location");
            String prefix=RELEASES+"tag/v";
            if (status/100!=3 || url==null || !url.startsWith(prefix)) throw new IOException("无法读取 GitHub 版本（"+status+"）");
            String version=url.substring(prefix.length());
            if (!version.matches("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}")) throw new IOException("GitHub 版本格式无效");
            return version;
        } finally { connection.disconnect(); }
    }

    static int compare(String left,String right) {
        String[] a=left.split("\\."), b=right.split("\\.");
        for (int i=0;i<3;i++) {
            int cmp=Integer.compare(Integer.parseInt(a[i]),Integer.parseInt(b[i]));
            if (cmp!=0) return cmp;
        }
        return 0;
    }

    static String asset(String version,boolean preview) {
        return RELEASES+"download/v"+version+"/CodexRemote-"+version+(preview?"-preview":"")+".apk";
    }

    static boolean hasPreview(String version) throws IOException {
        HttpsURLConnection connection=request(asset(version,true),"HEAD");
        try {
            int status=connection.getResponseCode();
            if (status==404) return false;
            if (status==200 || status/100==3) return true;
            throw new IOException("无法确认测试版安装包");
        } finally { connection.disconnect(); }
    }

    static byte[] download(Context c,String version) throws IOException {
        String url=asset(version,preview(c));
        for (int redirects=0;redirects<4;redirects++) {
            HttpsURLConnection connection=request(url,"GET");
            try {
                int status=connection.getResponseCode();
                if (status/100==3) {
                    URL next=new URL(connection.getHeaderField("Location"));
                    if (!"https".equals(next.getProtocol()) || !(next.getHost().equals("github.com")
                            || next.getHost().endsWith(".githubusercontent.com"))) throw new IOException();
                    url=next.toString();
                    continue;
                }
                if (status!=200 || connection.getContentLengthLong()>8*1024*1024) throw new IOException();
                try (InputStream in=connection.getInputStream(); ByteArrayOutputStream data=new ByteArrayOutputStream()) {
                    byte[] buf=new byte[32768];
                    for (int n;(n=in.read(buf))!=-1;) {
                        if (Thread.currentThread().isInterrupted() || data.size()+n>8*1024*1024) throw new IOException();
                        data.write(buf,0,n);
                    }
                    return data.toByteArray();
                }
            } finally { connection.disconnect(); }
        }
        throw new IOException();
    }

    static Intent prepare(Context c, String version, byte[] data) throws IOException {
        if (data.length==0 || data.length>8*1024*1024) throw new IOException();
        File apk = file(c);
        try (FileOutputStream out = new FileOutputStream(apk)) {
            out.write(data);
        }
        PackageInfo next = c.getPackageManager().getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNATURES);
        PackageInfo current = installed(c);
        if (next == null || !current.packageName.equals(next.packageName) || !version.equals(next.versionName)
                || next.versionCode <= current.versionCode || current.signatures == null
                || !Arrays.equals(current.signatures, next.signatures)) {
            apk.delete();
            throw new SecurityException("版本或签名不匹配");
        }
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri(c), MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    public boolean onCreate() { return true; }
    public String getType(Uri u) { return MIME; }
    public ParcelFileDescriptor openFile(Uri u, String mode) throws FileNotFoundException {
        if (!uri(getContext()).equals(u) || !"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file(getContext()), ParcelFileDescriptor.MODE_READ_ONLY);
    }
    public Cursor query(Uri u, String[] projection, String s, String[] a, String sort) {
        if (!uri(getContext()).equals(u)) return null;
        File apk = file(getContext());
        MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE});
        cursor.addRow(new Object[]{apk.getName(),apk.length()});
        return cursor;
    }
    public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
