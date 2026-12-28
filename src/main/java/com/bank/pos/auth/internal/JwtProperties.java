package com.bank.pos.auth.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "app.security.jwt")
public class JwtProperties {

    public static final String DEFAULT_DEV_TX_HMAC_SECRET = "dev-only-pos-tx-hmac-secret-change-in-prod-2026";

    private String issuer = "pos-estate-monitor";
    private String audience = "pos-estate-monitor-api";
    private String keyId = "";
    private String privateKeyPem = "";
    private String publicKeyPem = "";
    private long accessTtlSeconds = 900L;
    private long refreshTtlSeconds = 604800L;
    private String txHmacSecret = DEFAULT_DEV_TX_HMAC_SECRET;

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    public String getAudience() {
        return audience;
    }

    public void setAudience(String audience) {
        this.audience = audience;
    }

    public String getKeyId() {
        return keyId;
    }

    public void setKeyId(String keyId) {
        this.keyId = keyId;
    }

    public String getPrivateKeyPem() {
        return privateKeyPem;
    }

    public void setPrivateKeyPem(String privateKeyPem) {
        this.privateKeyPem = privateKeyPem;
    }

    public String getPublicKeyPem() {
        return publicKeyPem;
    }

    public void setPublicKeyPem(String publicKeyPem) {
        this.publicKeyPem = publicKeyPem;
    }

    public long getAccessTtlSeconds() {
        return accessTtlSeconds;
    }

    public void setAccessTtlSeconds(long accessTtlSeconds) {
        this.accessTtlSeconds = accessTtlSeconds;
    }

    public long getRefreshTtlSeconds() {
        return refreshTtlSeconds;
    }

    public void setRefreshTtlSeconds(long refreshTtlSeconds) {
        this.refreshTtlSeconds = refreshTtlSeconds;
    }

    public String getTxHmacSecret() {
        return txHmacSecret;
    }

    public void setTxHmacSecret(String txHmacSecret) {
        this.txHmacSecret = txHmacSecret;
    }
}
