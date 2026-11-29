package by.marketplace.car.service.impl;

import by.marketplace.car.enums.ReportStatus;
import by.marketplace.car.service.ReportGuard;
import by.marketplace.jooq.tables.records.ReportsRecord;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static by.marketplace.jooq.Tables.REPORTS;
import static by.marketplace.jooq.Tables.REPORT_SECTION;

@Slf4j
@Service
public class ReportGuardImpl implements ReportGuard {
    private final DSLContext dslContext;

    public ReportGuardImpl(DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    @Override
    public ReportsRecord requireOwned(UUID reportId, UUID inspectorId) {
        ReportsRecord report = dslContext.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .and(REPORTS.DELETED_AT.isNull())
                .fetchOne();

        if (report == null) {
            throw new AppException(ErrorCode.REPORT_NOT_FOUND);
        }

        if (!report.getInspectorId().equals(inspectorId)) {
            log.warn("Report access denied: reportId={}, inspectorId={}, ownerId={}",
                    reportId, inspectorId, report.getInspectorId());
            throw new AppException(ErrorCode.REPORT_ACCESS_DENIED);
        }

        return report;
    }

    @Override
    public ReportsRecord requireEditable(UUID reportId, UUID inspectorId) {
        ReportsRecord report = requireOwned(reportId, inspectorId);

        if (!Set.of(ReportStatus.DRAFT.getCode(), ReportStatus.REVISION_REQUIRED.getCode()).contains(report.getStatus())) {
            throw new AppException(ErrorCode.REPORT_NOT_EDITABLE);
        }

        return report;
    }

    @Override
    public void requireSection(UUID reportId, UUID sectionId) {
        Optional<UUID> foundSectionId = dslContext.select(REPORT_SECTION.ID)
                .from(REPORT_SECTION)
                .where(REPORT_SECTION.ID.eq(sectionId))
                .and(REPORT_SECTION.REPORT_ID.eq(reportId))
                .fetchOptional(REPORT_SECTION.ID);

        if (foundSectionId.isEmpty()) {
            throw new AppException(ErrorCode.SECTION_NOT_FOUND);
        }
    }
}
