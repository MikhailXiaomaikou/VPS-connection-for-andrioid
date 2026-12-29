package dev.vpslink;

import java.security.*;
import java.security.spec.AlgorithmParameterSpec;
import java.security.cert.Certificate;
import java.util.*;
import javax.crypto.*;
import java.io.*;

// Robolectric JVM has no system Keystore. Supply test-only keys, exercising the actual app cipher, file and lifecycle.
public class FakeKeystore extends Provider {
    public FakeKeystore(){
        super("AndroidKeyStore","1.0","Test-only ephemeral key storage");
        put("KeyStore.AndroidKeyStore",Store.class.getName());
        put("KeyGenerator.AES",Generator.class.getName());
    }
    static SecretKey key;
    public static class Store extends KeyStoreSpi {
        public Key engineGetKey(String alias,char[] pass){return key;}
        public Certificate[] engineGetCertificateChain(String name){return null;}
        public Certificate engineGetCertificate(String name){return null;}
        public Date engineGetCreationDate(String name){return null;}
        public void engineSetKeyEntry(String alias, Key k, char[] p, Certificate[] c){throw new UnsupportedOperationException();}
        public void engineSetKeyEntry(String alias, byte[] k, Certificate[] c){throw new UnsupportedOperationException();}
        public void engineSetCertificateEntry(String alias, Certificate c){throw new UnsupportedOperationException();}
        public void engineDeleteEntry(String alias){key=null;}
        public Enumeration<String> engineAliases(){return Collections.emptyEnumeration();}
        public boolean engineContainsAlias(String name){return key!=null;}
        public int engineSize(){return key==null?0:1;}
        public boolean engineIsKeyEntry(String name){return key!=null;}
        public boolean engineIsCertificateEntry(String name){return false;}
        public String engineGetCertificateAlias(Certificate c){return null;}
        public void engineStore(OutputStream o,char[] p){}
        public void engineLoad(InputStream in,char[] p){}
    }
    public static class Generator extends KeyGeneratorSpi {
        public void engineInit(SecureRandom r){}
        public void engineInit(AlgorithmParameterSpec spec, SecureRandom r){}
        public void engineInit(int size, SecureRandom r){}
        public SecretKey engineGenerateKey(){
            try {key=KeyGenerator.getInstance("AES","SunJCE").generateKey();return key;}
            catch(Exception e){throw new RuntimeException(e);}
        }
    }
}
