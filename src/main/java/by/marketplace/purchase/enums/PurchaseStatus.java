package by.marketplace.purchase.enums;

public enum PurchaseStatus {
    PENDING("pending"),
    PAID("paid"),
    FAILED("failed");

    private final String code;

    PurchaseStatus(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
