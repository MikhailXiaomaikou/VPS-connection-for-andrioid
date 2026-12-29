package dev.vpslink;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.HttpsURLConnection;

final class Vault {
    private static final String ALIAS = "vpslink.profile";
    private final AtomicFile file;

    Vault(Context context) {
        file = new AtomicFile(new File(context.getNoBackupFilesDir(), "nodes.bin"));
    }

    static String fetch(String url) throws IOException {
        URL target = new URL(url);
        for (int redirects = 0; redirects <= 3; redirects++) {
            if (!target.getProtocol().equals("https") || target.getUserInfo() != null
                    || target.getHost().isEmpty())
                throw new Profiles.InputError("仅支持 HTTPS 订阅地址。");
            HttpsURLConnection connection = (HttpsURLConnection) target.openConnection();
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(10000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("User-Agent", "clash.meta/v1.19.36 VPSLink/1.1");
            try {
                int status = connection.getResponseCode();
                if (status == 200) return ImportText.read(connection.getInputStream());
                String next = connection.getHeaderField("Location");
                if (status < 300 || status > 399 || next == null) throw new IOException();
                target = new URL(target, next);
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException();
    }

    private SecretKey key() throws Exception {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.containsAlias(ALIAS)) return (SecretKey) store.getKey(ALIAS, null);
        KeyGenerator generator = KeyGenerator.getInstance("AES", "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return generator.generateKey();
    }

    List<Profiles.Node> load() throws Exception {
        if (!file.getBaseFile().exists()) return Collections.emptyList();
        byte[] bytes = file.readFully();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, Arrays.copyOf(bytes, 12)));
        return Profiles.parse(new String(cipher.doFinal(bytes, 12, bytes.length - 12), StandardCharsets.UTF_8));
    }

    void save(List<Profiles.Node> nodes) throws Exception {
        // Store only selected fields from parsed nodes. Do not persist the URL or desktop settings.
        StringBuilder data = new StringBuilder("{\"proxies\":[");
        for (int i = 0; i < nodes.size(); i++) {
            if (i > 0) data.append(',');
            data.append(nodes.get(i).json());
        }
        data.append("]}");
        byte[] plain = data.toString().getBytes(StandardCharsets.UTF_8);
        if (plain.length > Profiles.MAX_BYTES) throw new Profiles.InputError("节点数据超过 2 MB。");
        Profiles.parse(data.toString());
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key());
        byte[] encrypted = cipher.doFinal(plain);
        FileOutputStream out = file.startWrite();
        try {
            out.write(cipher.getIV());
            out.write(encrypted);
            file.finishWrite(out);
        } catch (IOException e) {
            file.failWrite(out);
            throw e;
        }
    }

    void clear() throws Exception {
        file.delete();
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        store.deleteEntry(ALIAS);
    }
}
