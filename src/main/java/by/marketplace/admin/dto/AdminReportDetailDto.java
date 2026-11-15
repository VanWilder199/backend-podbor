package by.marketplace.admin.dto;

import by.marketplace.car.dto.CarDto;
import by.marketplace.inspector.dto.InspectorCompanyDto;
import by.marketplace.purchase.dto.ReportViewDto;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Schema(requiredProperties = {
        "status",
        "versionNo",
        "inspectorId",
        "report",
        "history",
        "car",
        "inspector",
        "createdAt",
        "waitingBuyersCount",
        "paidPurchasesCount"
})
public record AdminReportDetailDto (
        String status,
        int versionNo,
        UUID inspectorId,
        OffsetDateTime createdAt,
        OffsetDateTime submittedAt,
        OffsetDateTime deletedAt,
        int waitingBuyersCount,
        int paidPurchasesCount,
        ReportViewDto report,
        List<ModerationHistoryEntryDto> history,
        CarDto car,
        ModerationInspectorDto inspector,
        InspectorCompanyDto company
) {
}
