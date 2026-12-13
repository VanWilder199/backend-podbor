package by.marketplace.purchase.enums;

import lombok.Getter;

@Getter
public enum PurchaseStatus {
    PENDING("pending"),
    PAID("paid"),
    FAILED("failed"),
    REQUIRES_REVIEW("requires_review");

    private final String code;

    PurchaseStatus(String code) {
        this.code = code;
    }
}
