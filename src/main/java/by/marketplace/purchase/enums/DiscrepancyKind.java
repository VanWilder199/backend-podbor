package by.marketplace.purchase.enums;

import lombok.Getter;

@Getter
public enum DiscrepancyKind {
    AMOUNT_MISMATCH("amount_mismatch"),
    CURRENCY_MISMATCH("currency_mismatch"),
    UNKNOWN_PURCHASE("unknown_purchase"),
    UNEXPECTED_STATUS("unexpected_status");

    private final String code;

    DiscrepancyKind(String code) {
        this.code = code;
    }
}
