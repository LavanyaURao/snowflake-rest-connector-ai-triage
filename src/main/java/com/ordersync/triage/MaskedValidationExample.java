package com.ordersync.triage;

import java.math.BigDecimal;

/**
 * PII-masked validation failure example safe to include in an LLM triage prompt.
 */
public record MaskedValidationExample(
        String orderId,
        String maskedCustomerEmail,
        String status,
        BigDecimal amount,
        String currency,
        String rejectionReason
) {
}
