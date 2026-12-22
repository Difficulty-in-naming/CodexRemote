package studio.minigames.codexremote;

import android.content.*;
import android.content.pm.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.util.Base64;
import java.io.*;
import java.util.Arrays;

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

    static Intent prepare(Context c, String version, String encoded) throws IOException {
        if (encoded.length() > 11184812) throw new IOException();
        File apk = file(c);
        try (FileOutputStream out = new FileOutputStream(apk)) {
            out.write(Base64.decode(encoded, Base64.NO_WRAP));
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
