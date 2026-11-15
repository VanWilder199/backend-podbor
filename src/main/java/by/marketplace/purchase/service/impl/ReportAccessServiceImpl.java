package by.marketplace.purchase.service.impl;

import by.marketplace.car.dto.ReportDto;
import by.marketplace.car.service.ReportService;
import by.marketplace.purchase.dto.ReportViewDto;
import by.marketplace.purchase.mapper.ReportViewMapper;
import by.marketplace.purchase.service.ReportAccessService;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.springframework.stereotype.Service;

import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.UUID;

import static by.marketplace.jooq.Tables.*;
import static org.apache.commons.codec.digest.DigestUtils.sha256;

@Service
public class ReportAccessServiceImpl implements ReportAccessService {
    private final DSLContext dslContext;
    private final ReportService reportService;
    private final ReportViewMapper reportViewMapper;


    public ReportAccessServiceImpl(DSLContext dslContext, ReportService reportService, ReportViewMapper reportViewMapper) {
        this.dslContext = dslContext;
        this.reportService = reportService;
        this.reportViewMapper = reportViewMapper;
    }

    @Override
    public ReportViewDto getReportByToken(String rawToken) {
        String tokenHash = HexFormat.of().formatHex(sha256(rawToken));

        Record row = dslContext.select(
                        REPORT_ACCESS_TOKENS.EXPIRES_AT,
                        REPORT_ACCESS_TOKENS.REVOKED_AT,
                        PURCHASES.REPORT_ID,
                        REPORTS.DELETED_AT
                ).from(REPORT_ACCESS_TOKENS)
                .join(PURCHASES).on(PURCHASES.ID.eq(REPORT_ACCESS_TOKENS.PURCHASES_ID))
                .join(REPORTS).on(REPORTS.ID.eq(PURCHASES.REPORT_ID))
                .where(REPORT_ACCESS_TOKENS.TOKEN_HASH.eq(tokenHash))
                .fetchOne();

        if (row == null
                || row.get(REPORT_ACCESS_TOKENS.REVOKED_AT) != null
                || row.get(REPORT_ACCESS_TOKENS.EXPIRES_AT).isBefore(OffsetDateTime.now())
                || row.get(REPORTS.DELETED_AT) != null) {
            throw new AppException(ErrorCode.ACCESS_TOKEN_INVALID);
        }


        UUID reportId = row.get(PURCHASES.REPORT_ID);

        ReportDto report = reportService.getReportForModeration(reportId);

        return reportViewMapper.toViewDto(report);
    }
}
