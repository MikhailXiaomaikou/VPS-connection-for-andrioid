package dev.vpslink;
import org.junit.*;
import org.junit.runner.*;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import static org.junit.Assert.*;
import android.app.*;
import android.content.*;
import android.widget.*;
import android.os.Looper;
import android.view.*;
import java.io.*;
import java.security.Security;
import java.nio.file.*;
import java.util.concurrent.*;
import static org.robolectric.Shadows.shadowOf;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, qualifiers="zh-rCN-w360dp-h720dp")
public class PasteTest {
    private MainActivity app;
    private ClipboardManager manager;
    private static final String NODE = "  - name: Paris\r\n    type: trojan\r\n    server: example.org\r\n    port: 8443\r\n    password: SENSITIVE";
    private void awaitIO() throws Exception {
        ExecutorService worker=ReflectionHelpers.getStaticField(MainActivity.class,"IO");
        worker.submit(()->{}).get(20,TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idle();
        assertFalse((boolean)ReflectionHelpers.getField(app,"busy"));
    }
    @Before public void init() throws Exception {
        Security.addProvider(new FakeKeystore());
        RuntimeEnvironment.getApplication().getSharedPreferences("updates",0).edit().putBoolean("auto",false).commit();
        app=Robolectric.buildActivity(MainActivity.class).setup().get();
        manager=app.getSystemService(ClipboardManager.class);
        awaitIO();
    }
    @After public void close() {
        Security.removeProvider("AndroidKeyStore");
    }
    private String field(String f) {return ((TextView)ReflectionHelpers.getField(app,f)).getText().toString();}
    private AlertDialog pick(int i) {
        TextView btn=ReflectionHelpers.getField(app,"importButton");
        assertTrue(btn.isEnabled());
        assertTrue(btn.performClick());
        AlertDialog options=ShadowAlertDialog.getLatestAlertDialog();
        assertEquals("从剪贴板导入",options.getListView().getItemAtPosition(0));
        options.getListView().performItemClick(null,i,i);
        AlertDialog preview=ShadowAlertDialog.getLatestAlertDialog();
        assertNotSame(options,preview);
        assertTrue(preview.isShowing());
        return preview;
    }
    private AlertDialog clip(String s) {
        manager.setPrimaryClip(ClipData.newPlainText("",s));
        AlertDialog d=pick(0);
        assertFalse(d.<TextView>findViewById(android.R.id.message).getText().toString().contains("SENSITIVE"));
        return d;
    }
    private void apply(AlertDialog d) throws Exception {
        assertEquals("导入",d.getButton(-1).getText().toString());
        d.getButton(-1).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        awaitIO();
    }
    @Test public void cancelSubscriptionWithoutNetwork() throws Exception {
        AlertDialog d=clip("https://example.org/test?token=SENSITIVE");
        assertTrue(d.<TextView>findViewById(android.R.id.message).getText().toString().contains("HTTPS"));
        d.getButton(-2).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("尚未添加节点",field("title"));
    }
    @Test public void clipboardRoundTrip() throws Exception {
        apply(clip(NODE));
        assertEquals(field("error"),"Paris",field("title"));
        assertEquals("管理配置",field("importButton"));
        assertTrue(field("subtitle").contains("TROJAN"));
        assertEquals("Paris",new Vault(app).load().get(0).name);
        File file=new File(app.getNoBackupFilesDir(),"nodes.bin");
        assertTrue(file.exists());
        assertFalse(new String(Files.readAllBytes(file.toPath())).contains("SENSITIVE"));
        apply(clip("proxies: [SENSITIVE"));
        assertEquals("Paris",field("title"));
        assertFalse(field("error").contains("SENSITIVE"));
        assertEquals("Paris",new Vault(app).load().get(0).name);
        AlertDialog d=clip(NODE.replace("Paris","New"));
        assertTrue(d.<TextView>findViewById(android.R.id.message).getText().toString().contains("替换"));
        d.getButton(-2).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Paris",new Vault(app).load().get(0).name);
    }
    private EditText edit(View root){
        if(root instanceof EditText) return (EditText)root;
        if(root instanceof ViewGroup group) for(int i=0;i<group.getChildCount();i++){
            EditText child=edit(group.getChildAt(i));
            if(child!=null) return child;
        }
        return null;
    }
    @Test public void emptyClipboardUsesManualMultiline() throws Exception {
        manager.clearPrimaryClip();
        AlertDialog d=pick(0);
        EditText input=edit(d.getWindow().getDecorView());
        assertNotNull(input);
        assertTrue((d.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE)!=0);
        assertFalse(input.isSaveEnabled());
        d.getButton(-1).performClick();
        assertTrue(d.isShowing());
        input.setText("proxies:\n"+NODE);
        assertTrue(input.getText().toString().contains("\n"));
        apply(d);
        assertEquals(field("error"),"Paris",field("title"));
    }
    @Test public void editPeerPreservesSelectionCredentialsAndOtherNodes() throws Exception {
        String hy = "  - {name: Second, type: hysteria2, server: '192.0.2.1', port: 443,"
                + " sni: example.org, fingerprint: 'pin', password: 'SENSITIVE'}";
        apply(clip("proxies:\n"+NODE+"\n"+hy));
        assertEquals(field("error"), 2, new Vault(app).load().size());
        // The activity may not have window focus after importing.
        if (!ShadowAlertDialog.getLatestAlertDialog().isShowing()) {
            TextView manage=ReflectionHelpers.getField(app,"manage");
            assertTrue(manage.performClick());
        }
        AlertDialog choose=ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(choose.getListView());
        choose.getListView().performItemClick(null,1,1);
        assertEquals("Second",field("title"));
        Vault vault=new Vault(app);
        java.util.List<Profiles.Node> original=vault.load();
        AlertDialog dialog=pick(3);
        EditText input=edit(dialog.getWindow().getDecorView());
        assertTrue((dialog.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE)!=0);
        assertFalse(input.isSaveEnabled());
        input.setText("not-a-host");
        dialog.getButton(-1).performClick();
        assertTrue(dialog.isShowing());
        assertNotNull(input.getError());
        assertEquals(original.get(1).json(),vault.load().get(1).json());
        input.setText("2001:db8::2");
        dialog.getButton(-1).performClick();
        awaitIO();
        assertEquals("Second",field("title"));
        assertTrue(field("subtitle").contains("IPv6 优先"));
        assertFalse(field("subtitle").contains("2001:"));
        assertFalse(new String(Files.readAllBytes(new File(app.getNoBackupFilesDir(),"nodes.bin").toPath())).contains("2001:db8"));
        assertEquals(original.get(0).json(),vault.load().get(0).json());
        assertEquals("2001:db8::2",vault.load().get(1).ipv6Peer);
        pick(3).getButton(-3).performClick();
        awaitIO();
        assertEquals(original.get(1).json(),vault.load().get(1).json());
        assertEquals("Second",field("title"));
    }
    @Test public void shareLinkToVault() throws Exception {
        File exe=new File("build/host-link");
        File dir=Files.createTempDirectory("libdir").toFile();
        Files.createSymbolicLink(new File(dir,"liblink.so").toPath(),exe.getAbsoluteFile().toPath());
        app.getApplicationInfo().nativeLibraryDir=dir.toString();
        apply(clip("trojan://SENSITIVE@example.org:443#Tokyo"));
        assertEquals(field("error"),"Tokyo",field("title"));
        assertEquals("Tokyo",new Vault(app).load().get(0).name);
    }
}
