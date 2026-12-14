package com.paylab.core.session;

import java.time.OffsetDateTime;

public record SessionRow(String id, String merchantId, String reference, long amount, String currency, String status,
                         String returnUrl, String cancelUrl, OffsetDateTime expiresAt, OffsetDateTime createdAt) {
    public boolean open() { return status.equals("CREATED") || status.equals("PENDING_AUTH"); }
}
