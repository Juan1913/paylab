package com.paylab.core.merchant;

public record Merchant(String id, String name, String keyId, String keyHash, String webhookUrl, String webhookSecretEnc,
                       String returnHosts, String profile, String lookupKey, String profileConfig) {}
