package com.bydhud.app;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPrivateKeySpec;

import static org.junit.Assert.*;

public final class AdbKeyStoreTest {
    @Rule public final TemporaryFolder files = new TemporaryFolder();

    private static byte[] withoutCrt(KeyPair pair) throws Exception {
        RSAPrivateKey key = (RSAPrivateKey) pair.getPrivate();
        return KeyFactory.getInstance("RSA").generatePrivate(
                new RSAPrivateKeySpec(key.getModulus(), key.getPrivateExponent())).getEncoded();
    }

    @Test public void runtimeAndDiagnosticsReopenTheSameNonCrtIdentity() throws Exception {
        AdbKeyStore store = new AdbKeyStore(files.getRoot());
        assertThrows(IOException.class, store::loadExisting);
        assertFalse(Files.exists(store.privateFile.getParent()));
        KeyPair original = store.loadOrCreate().pair;
        byte[] encoded = withoutCrt(original);
        Files.write(store.privateFile, encoded);

        for (KeyPair reopened : new KeyPair[]{store.loadExisting(), store.loadOrCreate().pair}) {
            assertFalse(reopened.getPrivate() instanceof RSAPrivateCrtKey);
            assertArrayEquals(original.getPublic().getEncoded(), reopened.getPublic().getEncoded());
            assertArrayEquals(LocalAdbBridge.signAuthToken(original.getPrivate(), new byte[20]),
                    LocalAdbBridge.signAuthToken(reopened.getPrivate(), new byte[20]));
        }
        assertArrayEquals(encoded, Files.readAllBytes(store.privateFile));
    }

    @Test public void onlyRuntimeMayMigrateOrReconstructTheMissingPublicHalf() throws Exception {
        AdbKeyStore store = new AdbKeyStore(files.getRoot());
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair original = generator.generateKeyPair();
        byte[] encoded = withoutCrt(original);
        Path legacy = files.getRoot().toPath().resolve("bydhud_adb_private.pk8");
        Files.write(legacy, encoded);
        assertThrows(IOException.class, store::loadExisting);
        assertFalse(Files.exists(store.privateFile));
        assertArrayEquals(original.getPublic().getEncoded(), store.loadOrCreate().pair.getPublic().getEncoded());
        assertArrayEquals(encoded, Files.readAllBytes(legacy));

        Files.delete(store.publicFile);
        assertEquals("adb_key_public_missing", assertThrows(IOException.class, store::loadExisting).getMessage());
        assertFalse(Files.exists(store.publicFile));
        store.loadOrCreate();
        assertArrayEquals(encoded, Files.readAllBytes(store.privateFile));
        assertArrayEquals(original.getPublic().getEncoded(), store.loadExisting().getPublic().getEncoded());
    }

    @Test public void invalidStoredFilesNeverTriggerIdentityReplacement() throws Exception {
        AdbKeyStore store = new AdbKeyStore(files.getRoot());
        KeyPair original = store.loadOrCreate().pair;
        byte[] unrelated = new AdbKeyStore(files.newFolder()).loadOrCreate().pair.getPublic().getEncoded();
        Files.write(store.publicFile, unrelated);
        assertEquals("adb_key_pair_mismatch", assertThrows(IOException.class, store::loadExisting).getMessage());
        assertEquals("adb_key_pair_mismatch", assertThrows(IOException.class, store::loadOrCreate).getMessage());
        assertArrayEquals(unrelated, Files.readAllBytes(store.publicFile));
        assertArrayEquals(original.getPrivate().getEncoded(), Files.readAllBytes(store.privateFile));

        Files.write(store.publicFile, new byte[]{1});
        IOException invalid = assertThrows(IOException.class, store::loadOrCreate);
        assertEquals("adb_key_public_decode", invalid.getMessage());
        assertNotNull(invalid.getCause());
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(store.publicFile));
        Files.delete(store.privateFile);
        assertEquals("adb_key_private_missing", assertThrows(IOException.class, store::loadOrCreate).getMessage());
        assertFalse(Files.exists(store.privateFile));
    }

    @Test public void wrongInferredExponentCannotPublishAnUnverifiedPublicKey() throws Exception {
        AdbKeyStore store = new AdbKeyStore(files.getRoot());
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(new RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F0));
        byte[] encoded = withoutCrt(generator.generateKeyPair());
        Files.createDirectories(store.privateFile.getParent());
        Files.write(store.privateFile, encoded);
        assertThrows(IOException.class, store::loadOrCreate);
        assertFalse(Files.exists(store.publicFile));
        assertArrayEquals(encoded, Files.readAllBytes(store.privateFile));
    }
}
