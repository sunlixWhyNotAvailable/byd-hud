package com.bydhud.app;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAKeyGenParameterSpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;

/** The app's ADB identity. Only the runtime owner may create or repair files. */
final class AdbKeyStore {
    private static final int MAX_BYTES = 16384;
    final Path privateFile;
    final Path publicFile;
    private final Path legacyFile;

    AdbKeyStore(File filesDir) {
        Path directory = filesDir.toPath().resolve("adb_keys");
        privateFile = directory.resolve("adb_key.priv");
        publicFile = directory.resolve("adb_key.pub");
        legacyFile = filesDir.toPath().resolve("bydhud_adb_private.pk8");
    }

    static final class Loaded {
        final KeyPair pair;
        final String action;

        Loaded(KeyPair pair, String action) {
            this.pair = pair;
            this.action = action;
        }
    }

    // Diagnostics always check both files on disk, even when the runtime has a cached key.
    KeyPair loadExisting() throws IOException {
        PrivateKey privateKey = readPrivate(privateFile);
        byte[] encoded = read(publicFile, "public");
        RSAPublicKey publicKey;
        try {
            publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(encoded));
        } catch (Exception error) {
            throw new IOException("adb_key_public_decode", error);
        }
        return verify(privateKey, publicKey);
    }

    // Called under LocalAdbBridge's key lock. An unreadable identity must never trigger replacement.
    Loaded loadOrCreate() throws IOException {
        if (!Files.notExists(publicFile, LinkOption.NOFOLLOW_LINKS)) {
            return new Loaded(loadExisting(), "loaded");
        }
        if (!Files.notExists(privateFile, LinkOption.NOFOLLOW_LINKS)) {
            KeyPair pair = recover(readPrivate(privateFile));
            writeNew(publicFile, pair.getPublic().getEncoded(), "public");
            return new Loaded(pair, "repaired");
        }
        if (!Files.notExists(legacyFile, LinkOption.NOFOLLOW_LINKS)) {
            // Keep the original PKCS#8 representation even if the provider drops CRT fields.
            byte[] encoded = read(legacyFile, "legacy");
            try {
                KeyPair pair = recover(decodePrivate(encoded));
                writeNew(privateFile, encoded, "private");
                writeNew(publicFile, pair.getPublic().getEncoded(), "public");
                return new Loaded(pair, "migrated");
            } finally {
                Arrays.fill(encoded, (byte) 0);
            }
        }
        KeyPair pair = generate();
        byte[] encoded = pair.getPrivate().getEncoded();
        if (encoded == null) throw new IOException("adb_key_private_encode");
        try {
            writeNew(privateFile, encoded, "private");
        } finally {
            Arrays.fill(encoded, (byte) 0);
        }
        writeNew(publicFile, pair.getPublic().getEncoded(), "public");
        return new Loaded(pair, "generated");
    }

    private static KeyPair generate() throws IOException {
        KeyPair pair;
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            pair = generator.generateKeyPair();
        } catch (Exception error) {
            throw new IOException("adb_key_generate", error);
        }
        return verify(pair.getPrivate(), (RSAPublicKey) pair.getPublic());
    }

    private static PrivateKey readPrivate(Path path) throws IOException {
        byte[] encoded = read(path, "private");
        try {
            return decodePrivate(encoded);
        } finally {
            Arrays.fill(encoded, (byte) 0);
        }
    }

    private static PrivateKey decodePrivate(byte[] encoded) throws IOException {
        try {
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
        } catch (Exception error) {
            throw new IOException("adb_key_private_decode", error);
        }
    }

    private static KeyPair recover(PrivateKey privateKey) throws IOException {
        if (!(privateKey instanceof RSAPrivateKey)) throw new IOException("adb_key_public_missing");
        RSAPublicKey candidate;
        try {
            // F4 is only a candidate for keys whose provider does not expose the exponent.
            RSAPublicKeySpec spec = new RSAPublicKeySpec(((RSAPrivateKey) privateKey).getModulus(),
                    privateKey instanceof RSAPrivateCrtKey
                            ? ((RSAPrivateCrtKey) privateKey).getPublicExponent()
                            : RSAKeyGenParameterSpec.F4);
            candidate = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(spec);
        } catch (Exception error) {
            throw new IOException("adb_key_public_recovery", error);
        }
        return verify(privateKey, candidate);
    }

    private static KeyPair verify(PrivateKey privateKey, RSAPublicKey publicKey) throws IOException {
        if (publicKey.getModulus().bitLength() != 2048 || publicKey.getPublicExponent().signum() <= 0
                || publicKey.getPublicExponent().bitLength() > 32) {
            throw new IOException("adb_key_public_invalid");
        }
        // Android 10 can reload a signing key without exposing its CRT parameters.
        byte[] challenge = new byte[32];
        byte[] proof;
        try {
            new SecureRandom().nextBytes(challenge);
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(privateKey);
            signer.update(challenge);
            proof = signer.sign();
        } catch (Exception error) {
            throw new IOException("adb_key_sign_failed", error);
        }
        boolean matches;
        try {
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(challenge);
            matches = verifier.verify(proof);
        } catch (Exception error) {
            throw new IOException("adb_key_verify_failed", error);
        }
        if (!matches) throw new IOException("adb_key_pair_mismatch");
        return new KeyPair(publicKey, privateKey);
    }

    private static byte[] read(Path path, String part) throws IOException {
        String stage = "adb_key_" + part;
        try {
            BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            if (!attributes.isRegularFile() || attributes.size() <= 0 || attributes.size() > MAX_BYTES) {
                throw new IOException("Invalid key file or length: " + attributes.size());
            }
            byte[] bytes = new byte[(int) attributes.size()];
            try (DataInputStream stream = new DataInputStream(Files.newInputStream(path))) {
                stream.readFully(bytes);
                if (stream.read() != -1) throw new IOException("Key file grew during read");
            }
            return bytes;
        } catch (java.nio.file.NoSuchFileException error) {
            throw new IOException(stage + "_missing", error);
        } catch (IOException | SecurityException error) {
            throw new IOException(stage + "_read", error);
        }
    }

    private static void writeNew(Path path, byte[] bytes, String part) throws IOException {
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new IOException("adb_key_" + part + "_encode");
        }
        Path temp = null;
        try {
            Files.createDirectories(path.getParent());
            temp = Files.createTempFile(path.getParent(), ".adb-", ".tmp");
            Files.write(temp, bytes);
            Files.move(temp, path);
        } catch (IOException | SecurityException error) {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException | SecurityException cleanup) {
                    error.addSuppressed(cleanup);
                }
            }
            throw new IOException("adb_key_" + part + "_write", error);
        }
    }
}
