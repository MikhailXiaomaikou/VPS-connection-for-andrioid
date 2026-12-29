package dev.vpslink;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getField;
import static org.robolectric.util.ReflectionHelpers.setField;
import android.app.AlertDialog;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30,qualifiers="zh-rCN-w360dp-h720dp")
public class UpdatesTest {
    private MainActivity app;
    private AppUpdates updates;
    private SharedPreferences prefs;
    private TextView banner, action;
    private String feed;
    private int code;
    @Before public void setup() {
        ShadowBuild.setSupportedAbis(new String[]{"arm64-v8a"});
        code=(int)UpdatePackage.installed(RuntimeEnvironment.getApplication()).getLongVersionCode();
        feed=(code+1)+" 99.0 tag\narm64-v8a 3 "+"a".repeat(64)+"\n";
        prefs=RuntimeEnvironment.getApplication().getSharedPreferences("updates",0);
        prefs.edit().clear().putBoolean("auto",false).putString("feed",feed).commit();
        app=Robolectric.buildActivity(MainActivity.class).setup().get();
        updates=getField(app,"updates");
        banner=getField(updates,"banner");
        action=getField(updates,"action");
        assertEquals(UpdatePackage.installed(app).versionName,updates.version);
    }
    private AlertDialog dialog(){
        AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(d.isShowing());
        return d;
    }
    private Switch toggle(View v){
        if (v instanceof Switch) return (Switch)v;
        if (v instanceof ViewGroup group) for(int i=0;i<group.getChildCount();i++){
            Switch child=toggle(group.getChildAt(i));
            if(child!=null)return child;
        }
        return null;
    }
    private void click(AlertDialog d,int which){
        d.getButton(which).performClick();
        shadowOf(Looper.getMainLooper()).idle();
    }
    private void waitCheck(AppUpdates controller) throws Exception {
        Future<?> task=getField(controller,"task");
        task.get(20,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse((boolean)getField(controller,"checking"));
    }
    @Test public void dailyCheckAndManualOverride() throws Exception {
        AtomicInteger calls=new AtomicInteger();
        prefs.edit().clear().commit();
        AppUpdates controller=new AppUpdates(app,action,banner,()->{
            calls.incrementAndGet();
            return feed;
        });
        assertEquals(View.GONE,banner.getVisibility());
        controller.resume();
        waitCheck(controller);
        assertEquals(1,calls.get());
        assertEquals(View.VISIBLE,banner.getVisibility());
        assertEquals(feed,prefs.getString("feed",""));
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.pause();
        controller.resume();
        assertFalse((boolean)getField(controller,"checking"));
        action.performClick();
        click(dialog(),-3);
        waitCheck(controller);
        assertEquals(2,calls.get());
        assertEquals("下载更新",dialog().getButton(-1).getText().toString());
        controller.destroy();
    }
    @Test public void disabledCheckAndNetworkFailure() throws Exception {
        prefs.edit().remove("feed").commit();
        AtomicInteger calls=new AtomicInteger();
        AppUpdates controller=new AppUpdates(app,action,banner,()->{
            calls.incrementAndGet();
            throw new IOException();
        });
        controller.resume();
        assertNull(getField(controller,"task"));
        assertEquals(0,calls.get());
        action.performClick();
        click(dialog(),-1);
        waitCheck(controller);
        assertEquals(1,calls.get());
        assertEquals("查看发布页",dialog().getButton(-1).getText().toString());
        assertEquals(View.GONE,banner.getVisibility());
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.destroy();
    }
    @Test public void changedVersionRequiresAnotherConfirmation() throws Exception {
        prefs.edit().putBoolean("auto",true).commit();
        AppUpdates controller=new AppUpdates(app,action,banner,
                () -> feed.replace("99.0", "99.1").replaceFirst("^[0-9]+ ",(code+2)+" "));
        banner.performClick();
        AlertDialog old=dialog();
        controller.resume();
        waitCheck(controller);
        click(old,-1);
        assertNotSame(old,dialog());
        assertEquals("下载更新",dialog().getButton(-1).getText().toString());
        assertNull(getField(controller,"progress"));
        assertNull(shadowOf(app).getNextStartedActivity());
        controller.destroy();
    }
    @Test public void waitingForVpnDoesNotFallBackToDirect() throws Exception {
        int previous = TunnelService.state;
        try {
            TunnelService.state = TunnelService.STARTING;
            UpdateFeed.Route route = TunnelService.updateRoute();
            TunnelService.state = TunnelService.OFF;
            try {
                route.open(UpdateFeed.LATEST);
                fail("Do not switch an in-flight check to a direct connection");
            } catch (IOException expected) { }
        } finally {
            TunnelService.state = previous;
        }
    }
    @Test public void networkDiagnosisAndRecovery() {
        int previous = TunnelService.state;
        String message = TunnelService.message;
        try {
            assertEquals("连接超时", TunnelService.failureReason(-4));
            assertEquals("连接被重置", TunnelService.failureReason(-3));
            assertEquals("地址解析失败", TunnelService.failureReason(-1));
            TunnelService.state = TunnelService.UNVERIFIED;
            TunnelService.message = "移动数据  ·  连接超时，正在重试";
            ReflectionHelpers.callInstanceMethod(app,"render");
            TextView help = getField(app,"error");
            assertEquals(View.VISIBLE, help.getVisibility());
            assertTrue(help.performClick());
            assertTrue(shadowOf(dialog()).getMessage().toString().contains("移动数据"));
            click(dialog(), -1);
            TunnelService.state = TunnelService.ONLINE;
            ReflectionHelpers.callInstanceMethod(app,"render");
            assertEquals(View.GONE, help.getVisibility());
        } finally {
            TunnelService.state = previous;
            TunnelService.message = message;
        }
    }
    @Test public void cachedNewVersionAndPreference() {
        assertEquals(View.VISIBLE,banner.getVisibility());
        assertTrue(banner.getText().toString().contains("99.0"));
        assertTrue(banner.performClick());
        AlertDialog d=dialog();
        assertEquals("下载更新",d.getButton(-1).getText().toString());
        Switch t=toggle(d.getWindow().getDecorView());
        assertNotNull(t);
        assertFalse(t.isChecked());
        t.performClick();
        assertTrue(prefs.getBoolean("auto",false));
        click(d,-2);
        action.performClick();
        assertTrue(toggle(dialog().getWindow().getDecorView()).isChecked());
        assertNull(shadowOf(app).getNextStartedActivity());
    }
    @Test public void currentAndOlderAreHidden() {
        for (int ver : new int[]{code, code-1}) {
            prefs.edit().putString("feed",feed.replaceFirst("^[0-9]+ ",ver+" ")).commit();
            AppUpdates other=new AppUpdates(app,action,banner);
            assertEquals(View.GONE,banner.getVisibility());
            action.performClick();
            AlertDialog d=dialog();
            assertEquals("立即检查",d.getButton(-1).getText().toString());
            click(d,-3);
            Intent next=shadowOf(app).getNextStartedActivity();
            assertEquals(UpdateFeed.RELEASES,next.getDataString());
            other.destroy();
        }
    }
    @Test public void limitedReadOnlyGrant() throws Exception {
        UpdateProvider provider=Robolectric.setupContentProvider(UpdateProvider.class,"dev.vpslink.update");
        File apk=UpdateProvider.apk(app);
        Files.writeString(apk.toPath(),"abc");
        assertEquals(UpdateProvider.MIME,provider.getType(UpdateProvider.URI));
        try (var stream=new ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(UpdateProvider.URI,"r"))){
            assertEquals("abc",new String(stream.readAllBytes()));
        }
        try(var cursor=provider.query(UpdateProvider.URI,null,null,null,null)){
            assertTrue(cursor.moveToFirst());
            assertEquals("VPSLink.apk",cursor.getString(0));
            assertEquals(3,cursor.getLong(1));
        }
        Uri evil=Uri.parse("content://dev.vpslink.update/../nodes.bin");
        assertThrows(FileNotFoundException.class,()->provider.openFile(evil,"r"));
        assertThrows(FileNotFoundException.class,()->provider.openFile(UpdateProvider.URI,"w"));
        assertNull(provider.query(evil,null,null,null,null));
    }
    @Test public void installationAlwaysGoesThroughAndroidSettingsAndInstaller() throws Exception {
        setField(updates,"ready",getField(updates,"next"));
        Files.writeString(UpdateProvider.apk(app).toPath(),"abc");
        ShadowPackageManager pm=shadowOf(app.getPackageManager());
        pm.setCanRequestPackageInstalls(false);
        action.performClick();
        click(dialog(),-1);
        assertNull(shadowOf(app).getNextStartedActivity());
        assertEquals("去设置",dialog().getButton(-1).getText().toString());
        click(dialog(),-1);
        Intent settings=shadowOf(app).getNextStartedActivity();
        assertEquals(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,settings.getAction());
        assertEquals("package:dev.vpslink",settings.getDataString());
        pm.setCanRequestPackageInstalls(true);
        updates.resume();
        Intent installer=shadowOf(app).getNextStartedActivity();
        assertEquals(Intent.ACTION_VIEW, installer.getAction());
        assertEquals(UpdateProvider.URI,installer.getData());
        assertEquals(UpdateProvider.MIME,installer.getType());
        assertTrue((installer.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)!=0);
        assertEquals(0,installer.getFlags()&Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    }
    private SigningInfo info(String hex){
        SigningInfo info=ReflectionHelpers.callConstructor(SigningInfo.class);
        ShadowSigningInfo shadow=org.robolectric.shadow.api.Shadow.extract(info);
        shadow.setSignatures(new Signature[]{new Signature(hex)});
        return info;
    }
    @Test public void onlyMatchingPackageSignerVersionAndAbi() throws Exception {
        ShadowPackageManager pm=shadowOf(app.getPackageManager());
        PackageInfo local=UpdatePackage.installed(app);
        local.signingInfo=info("ab01");
        pm.installPackage(local);
        PackageInfo candidate=new PackageInfo();
        candidate.packageName=local.packageName;
        candidate.setLongVersionCode(code+1);
        candidate.versionName="99.0";
        candidate.applicationInfo=new ApplicationInfo();
        candidate.applicationInfo.minSdkVersion=28;
        candidate.signingInfo=info("ab01");
        File apk=UpdateProvider.apk(app);
        try(ZipOutputStream out=new ZipOutputStream(new FileOutputStream(apk))){
            out.putNextEntry(new ZipEntry("lib/arm64-v8a/liblink.so"));
            out.write(42);
            out.closeEntry();
        }
        pm.setPackageArchiveInfo(apk.getAbsolutePath(),candidate);
        UpdateFeed.Release release=getField(updates,"next");
        assertNotNull(UpdatePackage.installed(app).signingInfo);
        UpdatePackage.verify(app,apk,release);
        candidate.signingInfo=info("ab02");
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.signingInfo=info("ab01");
        candidate.packageName="dev.wrong";
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.packageName=local.packageName;
        candidate.setLongVersionCode(code);
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.setLongVersionCode(code+1);
        candidate.applicationInfo.minSdkVersion=35;
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,release));
        candidate.applicationInfo.minSdkVersion=28;
        UpdateFeed.Release wrong=UpdateFeed.parse(feed.replace("arm64-v8a","x86_64"),new String[]{"x86_64"});
        assertThrows(UpdateFeed.Invalid.class,()-> UpdatePackage.verify(app,apk,wrong));
    }
}
