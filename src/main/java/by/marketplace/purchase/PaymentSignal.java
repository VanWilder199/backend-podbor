package by.marketplace.purchase;

import by.marketplace.purchase.enums.DiscrepancySource;

public record PaymentSignal(
        String uid,
        long amount,
        String currency,
        DiscrepancySource source
) {
}
