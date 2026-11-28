package by.marketplace.admin.service.impl;

import by.marketplace.admin.dto.*;
import by.marketplace.admin.service.ModerationService;
import by.marketplace.auth.dto.Channel;
import by.marketplace.car.dto.CarDto;
import by.marketplace.car.dto.ReportDto;
import by.marketplace.car.enums.ReportStatus;
import by.marketplace.car.mapper.CarMapper;
import by.marketplace.car.service.ReportService;
import by.marketplace.config.AppProperties;
import by.marketplace.inspector.dto.InspectorCompanyDto;
import by.marketplace.inspector.mapper.InspectorMapper;
import by.marketplace.jooq.tables.ModerationLog;
import by.marketplace.jooq.tables.records.InspectorsRecord;
import by.marketplace.jooq.tables.records.ReportsRecord;
import by.marketplace.notification.NotificationSender;
import by.marketplace.purchase.enums.PurchaseStatus;
import by.marketplace.purchase.mapper.ReportViewMapper;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static by.marketplace.jooq.Tables.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class ModerationServiceImpl implements ModerationService {
    private final DSLContext dslContext;
    private final ReportService reportService;
    private final NotificationSender notificationService;
    private final ReportViewMapper reportViewMapper;
    private final InspectorMapper inspectorMapper;
    private final AppProperties properties;

    @Override
    public List<ModerationQueueItemDto> getQueue() {
        Field<Boolean> resubmitted = DSL.field(
                DSL.exists(DSL.selectOne().from(MODERATION_LOG).where(REPORTS.ID.eq(MODERATION_LOG.REPORT_ID)).and(MODERATION_LOG.ACTION.eq("revise")))
        ).as("resubmitted");
        return dslContext.select(REPORTS.ID, REPORTS.VERSION_NO, REPORTS.PRICE_BYN, REPORTS.SUBMITTED_AT, resubmitted,
                        CARS.ID, CARS.VIN, CARS.MAKE, CARS.MODEL, CARS.YEAR,
                        INSPECTORS.ID, INSPECTORS.FULL_NAME, INSPECTORS.STATUS)
                .from(REPORTS)
                .join(CARS).on(REPORTS.CAR_ID.eq(CARS.ID))
                .join(INSPECTORS).on(REPORTS.INSPECTOR_ID.eq(INSPECTORS.ID))
                .where(REPORTS.STATUS.eq(ReportStatus.PENDING_REVIEW.getCode()))
                .and(REPORTS.DELETED_AT.isNull())
                .orderBy(REPORTS.SUBMITTED_AT.asc())
                .fetch(r -> new ModerationQueueItemDto(
                        new ModerationQueueReportDto(r.get(REPORTS.ID), r.get(REPORTS.VERSION_NO),
                                r.get(REPORTS.PRICE_BYN), r.get(REPORTS.SUBMITTED_AT), r.get(resubmitted)),
                        new ModerationQueueCarDto(r.get(CARS.ID), r.get(CARS.VIN), r.get(CARS.MAKE),
                                r.get(CARS.MODEL), r.get(CARS.YEAR)),
                        new ModerationQueueInspectorDto(r.get(INSPECTORS.ID), r.get(INSPECTORS.FULL_NAME),
                                r.get(INSPECTORS.STATUS))));
    }

    @Override
    public AdminReportDetailDto getReportDetail(UUID reportId) {
        ReportsRecord reportsRecord = requireExistingReport(reportId);

        ReportDto reportDto = reportService.getReportForModeration(reportId);

        List<ModerationHistoryEntryDto> history = dslContext.select(
                MODERATION_LOG.ID,
                ADMINS.EMAIL,
                MODERATION_LOG.ACTION,
                MODERATION_LOG.ADMIN_ID,
                MODERATION_LOG.REASON,
                MODERATION_LOG.CREATED_AT
                        )
                .from(MODERATION_LOG)
                .join(ADMINS).on(ADMINS.ID.eq(MODERATION_LOG.ADMIN_ID))
                .where(MODERATION_LOG.REPORT_ID.eq(reportId))
                .orderBy(MODERATION_LOG.CREATED_AT.desc())
                .fetch(r -> new ModerationHistoryEntryDto(
                        r.get(MODERATION_LOG.ADMIN_ID),
                        r.get(ADMINS.EMAIL),
                        r.get(MODERATION_LOG.ACTION),
                        r.get(MODERATION_LOG.REASON),
                        r.get(MODERATION_LOG.CREATED_AT)));



        CarDto car = dslContext.selectFrom(CARS)
                .where(CARS.ID.eq(reportDto.carId()))
                .fetchOne(CarMapper::toDto);

        if (car == null) {
            log.warn("Car not found: reportId={}, carId={}", reportId, reportDto.carId());

            throw new AppException(ErrorCode.CAR_NOT_FOUND);
        }

        InspectorsRecord inspector = dslContext.selectFrom(INSPECTORS)
                .where(INSPECTORS.ID.eq(reportDto.inspectorId()))
                .fetchOne();

        if (inspector == null) {
            log.warn("Inspector not found: reportId={}, inspectorId={}", reportId, reportDto.inspectorId());

            throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND);
        }

        InspectorCompanyDto company = inspector.getCompanyId() == null
                ? null
                : dslContext.selectFrom(INSPECTOR_COMPANIES)
                        .where(INSPECTOR_COMPANIES.ID.eq(inspector.getCompanyId()))
                        .fetchOne(inspectorMapper::toCompanyDto);

        int waitingBuyersCount = dslContext.fetchCount(
                REPORT_REQUESTS,
                REPORT_REQUESTS.CAR_ID.eq(reportDto.carId())
                        .and(REPORT_REQUESTS.NOTIFIED_AT.isNull()));

        int paidPurchasesCount = dslContext.fetchCount(
                PURCHASES,
                PURCHASES.REPORT_ID.eq(reportDto.id())
                        .and(PURCHASES.STATUS.eq(PurchaseStatus.PAID.getCode()))
        );

        return new AdminReportDetailDto(
                reportDto.status(),
                reportDto.versionNo(),
                reportDto.inspectorId(),
                reportsRecord.getCreatedAt(),
                reportsRecord.getSubmittedAt(),
                reportsRecord.getDeletedAt(),
                waitingBuyersCount,
                paidPurchasesCount,
                reportViewMapper.toViewDto(reportDto), history, car,
                inspectorMapper.toModerationDto(inspector), company);
    }

    @Transactional
    @Override
    public void approve(UUID reportId, UUID adminId) {
        ReportsRecord report = requirePendingReview(reportId);

        dslContext.update(REPORTS)
                .set(REPORTS.STATUS, ReportStatus.PUBLISHED.getCode())
                .set(REPORTS.PUBLISHED_AT, OffsetDateTime.now())
                .where(REPORTS.ID.eq(reportId))
                .execute();

        logDecision(reportId, adminId, "approve", null);

        log.info("Report approved: reportId={}, adminId={}, inspectorId={}, carId={}, versionNo={}",
                reportId, adminId, report.getInspectorId(), report.getCarId(), report.getVersionNo());

        String inspectorEmail = getInspectorEmail(report);
        notificationService.notify(Channel.EMAIL, inspectorEmail, "Ваш отчёт одобрен и опубликован: " + properties.frontendUrl() + "/cars/" + report.getCarId());

        var reportRequests = dslContext.selectFrom(REPORT_REQUESTS)
                .where(REPORT_REQUESTS.CAR_ID.eq(report.getCarId()))
                .and(REPORT_REQUESTS.NOTIFIED_AT.isNull())
                .fetch();

        reportRequests.forEach(request -> {
            dslContext.update(REPORT_REQUESTS)
                    .set(REPORT_REQUESTS.NOTIFIED_AT, OffsetDateTime.now())
                    .where(REPORT_REQUESTS.ID.eq(request.getId()))
                    .execute();

            notificationService.notify(Channel.EMAIL, request.getEmail(),
                    "Ваш запрос на отчёт был одобрен: " + properties.frontendUrl() + "/cars/" + request.getCarId() );
        });
        log.info("Report request notifications sent: reportId={}, carId={}, count={}",
                reportId, report.getCarId(), reportRequests.size());
    }

    @Transactional
    @Override
    public void requestRevision(UUID reportId, UUID adminId, String reasonText) {
        ReportsRecord report = requirePendingReview(reportId);

        dslContext.update(REPORTS)
                .set(REPORTS.STATUS, ReportStatus.REVISION_REQUIRED.getCode())
                .where(REPORTS.ID.eq(reportId))
                .execute();

        logDecision(reportId, adminId, "revise", reasonText);

        log.info("Report sent to revision: reportId={}, adminId={}, inspectorId={}, reasonLength={}",
                reportId, adminId, report.getInspectorId(),
                reasonText == null ? 0 : reasonText.length());

        String inspectorEmail = getInspectorEmail(report);
        notificationService.notify(Channel.EMAIL, inspectorEmail, "Отчёт требует правок: " + reasonText);
    }

    @Transactional
    @Override
    public void delete(UUID reportId, UUID adminId, String reasonText) {
        ReportsRecord report = requireNotDeleted(reportId);

        dslContext.update(REPORTS)
                .set(REPORTS.DELETED_AT, OffsetDateTime.now())
                .where(REPORTS.ID.eq(reportId))
                .execute();

        logDecision(reportId, adminId, "delete", reasonText);

        log.info("Report deleted: reportId={}, adminId={}, inspectorId={}, previousStatus={}, reasonLength={}",
                reportId, adminId, report.getInspectorId(), report.getStatus(),
                reasonText == null ? 0 : reasonText.length());

        String inspectorEmail = getInspectorEmail(report);
        notificationService.notify(Channel.EMAIL, inspectorEmail, "Ваш отчёт удалён: " + reasonText);
    }

    private ReportsRecord requireExistingReport(UUID reportId) {
        ReportsRecord report = dslContext.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne();

        if (report == null) {
            throw new AppException(ErrorCode.REPORT_NOT_FOUND);
        }

        return report;
    }

    private ReportsRecord requireNotDeleted(UUID reportId) {
        ReportsRecord report = requireExistingReport(reportId);

        if (report.getDeletedAt() != null) {
            throw new AppException(ErrorCode.REPORT_ALREADY_DELETED);
        }

        return report;
    }

    private ReportsRecord requirePendingReview(UUID reportId) {
        ReportsRecord report = requireNotDeleted(reportId);

        if (!ReportStatus.PENDING_REVIEW.getCode().equals(report.getStatus())) {
            throw new AppException(ErrorCode.REPORT_NOT_PENDING_REVIEW);
        }

        return report;
    }

    private String getInspectorEmail(ReportsRecord report) {
        String email = dslContext.select(INSPECTORS.EMAIL)
                .from(INSPECTORS)
                .where(INSPECTORS.ID.eq(report.getInspectorId()))
                .fetchOne(INSPECTORS.EMAIL);

        if (email == null) {
            log.warn("Inspector email missing, notification skipped: reportId={}, inspectorId={}",
                    report.getId(), report.getInspectorId());
        }
        return email;
    }

    private void logDecision(UUID reportId, UUID adminId, String action, String reason) {
        dslContext.insertInto(MODERATION_LOG)
                .set(MODERATION_LOG.REPORT_ID, reportId)
                .set(MODERATION_LOG.ADMIN_ID, adminId)
                .set(MODERATION_LOG.ACTION, action)
                .set(MODERATION_LOG.REASON, reason)
                .execute();
    }
}