package by.marketplace.car.service;

import by.marketplace.jooq.tables.records.ReportsRecord;

import java.util.UUID;

public interface ReportGuard {
    ReportsRecord requireOwned(UUID reportId, UUID inspectorId);
    ReportsRecord requireEditable(UUID reportId, UUID inspectorId);

    void requireSection(UUID reportId, UUID sectionId);
}
