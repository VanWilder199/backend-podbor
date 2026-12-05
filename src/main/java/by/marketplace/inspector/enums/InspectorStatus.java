package by.marketplace.inspector.enums;

import lombok.Getter;

@Getter
public enum InspectorStatus {
    PENDING("pending"),
    VERIFIED("verified"),
    BANNED("banned");

    private final String code;

    InspectorStatus(String code) {
        this.code = code;
    }

}
