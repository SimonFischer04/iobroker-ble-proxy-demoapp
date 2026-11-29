package com.simonfischer04.bleproxydemo;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Calendar;
import java.util.Date;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.x500.X500Principal;

record ProxyIdentity(SSLContext tls, String fingerprint, String ownerToken) {
    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String ALIAS = "ble-proxy-pairing-server";

    static ProxyIdentity load(Context context) throws GeneralSecurityException, IOException {
        var store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        if (!store.containsAlias(ALIAS)) {
            var generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KEYSTORE);
            var expires = Calendar.getInstance();
            expires.add(Calendar.YEAR, 10);
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                            KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384,
                            KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(new X500Principal("CN=ioBroker BLE Proxy Demo"))
                    .setCertificateNotBefore(new Date(0))
                    .setCertificateNotAfter(expires.getTime())
                    .build());
            generator.generateKeyPair();
        }

        var keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(store, null);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keyManagers.getKeyManagers(), null, null);
        byte[] certificate = store.getCertificate(ALIAS).getEncoded();
        String fingerprint = AdvertisementData.hex(MessageDigest.getInstance("SHA-256").digest(certificate));

        var preferences = context.getSharedPreferences("pairing_identity", Context.MODE_PRIVATE);
        String token = preferences.getString("owner_token", "");
        if (token.isEmpty()) {
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            token = AdvertisementData.hex(random);
            if (!preferences.edit().putString("owner_token", token).commit()) {
                throw new IOException("Could not persist the owner token");
            }
        }
        return new ProxyIdentity(tls, fingerprint, token);
    }

    boolean authenticates(String token) {
        return MessageDigest.isEqual(ownerToken.getBytes(StandardCharsets.UTF_8),
                token.getBytes(StandardCharsets.UTF_8));
    }
}
