package dev.vpslink;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.zip.ZipFile;

final class UpdatePackage {
    static PackageInfo installed(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static void verify(Context context, File file, UpdateFeed.Release release) throws IOException {
        PackageInfo local = installed(context);
        PackageInfo candidate = context.getPackageManager().getPackageArchiveInfo(
                file.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
        if (candidate == null || !local.packageName.equals(candidate.packageName)
                || candidate.getLongVersionCode() != release.code
                || candidate.getLongVersionCode() <= local.getLongVersionCode()
                || !release.name.equals(candidate.versionName)
                || candidate.applicationInfo == null
                || candidate.applicationInfo.minSdkVersion > android.os.Build.VERSION.SDK_INT
                || candidate.signingInfo == null || local.signingInfo == null) throw new UpdateFeed.Invalid();
        Signature[] current = local.signingInfo.getApkContentsSigners();
        Signature[] incoming = candidate.signingInfo.getApkContentsSigners();
        if (current == null || incoming == null || current.length != 1 || incoming.length != 1
                || !current[0].equals(incoming[0])) throw new UpdateFeed.Invalid();
        try (ZipFile zip = new ZipFile(file)) {
            if (zip.getEntry("lib/" + release.abi + "/liblink.so") == null) throw new UpdateFeed.Invalid();
        }
    }

    static void download(Context context, UpdateFeed.Release release, UpdateFeed.Progress progress)
            throws IOException {
        File apk = UpdateProvider.apk(context);
        File tmp = new File(context.getCacheDir(), "VPSLink-part.apk");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                UpdateFeed.download(release, out, progress, TunnelService.updateRoute());
            }
            verify(context, tmp, release);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            if (!tmp.renameTo(apk)) throw new IOException();
        } finally {
            tmp.delete();
        }
    }
}
