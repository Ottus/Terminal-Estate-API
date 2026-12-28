package com.bank.pos.auth.internal;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.annotation.PostConstruct;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.UUID;

@Component
public class JwtKeyProvider {

    private final boolean prodProfile;
    private final String configuredKeyId;
    private final String configuredPrivateKeyPem;
    private final String configuredPublicKeyPem;
    private final String configuredTxHmacSecret;

    private volatile String keyId;
    private volatile RSAPrivateKey privateKey;
    private volatile RSAPublicKey publicKey;

    public JwtKeyProvider(JwtProperties properties, Environment environment) {
        this.prodProfile = environment.acceptsProfiles(Profiles.of("prod"));
        this.configuredKeyId = properties.getKeyId();
        this.configuredPrivateKeyPem = properties.getPrivateKeyPem();
        this.configuredPublicKeyPem = properties.getPublicKeyPem();
        this.configuredTxHmacSecret = properties.getTxHmacSecret();
    }

    @PostConstruct
    void initializeKeys() {
        boolean missingKeys = isBlank(configuredKeyId)
                || isBlank(configuredPrivateKeyPem)
                || isBlank(configuredPublicKeyPem);

        if (prodProfile && missingKeys) {
            throw new IllegalStateException(
                    "Production profile requires app.security.jwt.key-id, private-key-pem, and public-key-pem");
        }
        if (prodProfile && (isBlank(configuredTxHmacSecret)
                || JwtProperties.DEFAULT_DEV_TX_HMAC_SECRET.equals(configuredTxHmacSecret.trim()))) {
            throw new IllegalStateException(
                    "Production profile requires a non-default app.security.jwt.tx-hmac-secret");
        }

        if (!missingKeys) {
            this.keyId = configuredKeyId.trim();
            this.privateKey = parsePrivateKey(configuredPrivateKeyPem);
            this.publicKey = parsePublicKey(configuredPublicKeyPem);
        } else {
            KeyPair kp = generateEphemeralRsa2048KeyPair();
            this.keyId = isBlank(configuredKeyId) ? "dev-pos-rsa-" + UUID.randomUUID() : configuredKeyId.trim();
            this.privateKey = (RSAPrivateKey) kp.getPrivate();
            this.publicKey = (RSAPublicKey) kp.getPublic();
        }
    }

    public String getKeyId() {
        return keyId;
    }

    public String sign(JWTClaimsSet claims) {
        try {
            JWSHeader header = new JWSHeader.Builder(JWSAlgorithm.RS256)
                    .keyID(keyId)
                    .type(JOSEObjectType.JWT)
                    .build();
            SignedJWT jwt = new SignedJWT(header, claims);
            jwt.sign(new RSASSASigner(privateKey));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign RS256 JWT", ex);
        }
    }

    public boolean verifySignature(SignedJWT jwt) {
        try {
            return jwt.verify(new RSASSAVerifier(publicKey));
        } catch (JOSEException ex) {
            return false;
        }
    }

    private static KeyPair generateEphemeralRsa2048KeyPair() {
        try {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048, new SecureRandom());
            return kpg.generateKeyPair();
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("RSA unavailable", ex);
        }
    }

    private static RSAPrivateKey parsePrivateKey(String pem) {
        try {
            return (RSAPrivateKey) KeyFactory.getInstance("RSA")
                    .generatePrivate(new PKCS8EncodedKeySpec(decodePem(pem, "PRIVATE KEY")));
        } catch (NoSuchAlgorithmException | InvalidKeySpecException | IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid RSA PKCS#8 private key PEM", ex);
        }
    }

    private static RSAPublicKey parsePublicKey(String pem) {
        try {
            return (RSAPublicKey) KeyFactory.getInstance("RSA")
                    .generatePublic(new X509EncodedKeySpec(decodePem(pem, "PUBLIC KEY")));
        } catch (NoSuchAlgorithmException | InvalidKeySpecException | IllegalArgumentException ex) {
            throw new IllegalStateException("Invalid RSA X.509 public key PEM", ex);
        }
    }

    private static byte[] decodePem(String pem, String label) {
        String normalized = pem
                .replace("\\n", "\n")
                .replace("\\r", "")
                .replace("-----BEGIN " + label + "-----", "")
                .replace("-----END " + label + "-----", "")
                .replaceAll("\\s+", "");
        return Base64.getDecoder().decode(normalized);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
