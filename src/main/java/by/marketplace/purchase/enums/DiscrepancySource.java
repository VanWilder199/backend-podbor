package by.marketplace.purchase.enums;

import lombok.Getter;

@Getter
public enum DiscrepancySource {
    WEBHOOK("webhook"),
    RECONCILE("reconcile");

    private final String code;

    DiscrepancySource(String code) {
        this.code = code;
    }
}
