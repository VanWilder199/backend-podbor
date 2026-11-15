package by.marketplace.purchase.mapper;

import by.marketplace.car.dto.ReportDto;
import by.marketplace.car.dto.ReportMediaDto;
import by.marketplace.car.dto.ReportSectionDto;
import by.marketplace.purchase.dto.ReportMediaViewDto;
import by.marketplace.purchase.dto.ReportSectionViewDto;
import by.marketplace.purchase.dto.ReportViewDto;
import by.marketplace.shared.s3.MediaUrlService;
import org.springframework.stereotype.Component;

@Component
public class ReportViewMapper {
    private final MediaUrlService mediaUrlService;

    public ReportViewMapper(MediaUrlService mediaUrlService) {
        this.mediaUrlService = mediaUrlService;
    }

    public ReportViewDto toViewDto(ReportDto report) {
        return new ReportViewDto(
                report.id(), report.carId(), report.priceByn(), report.conclusionText(),
                report.stopFactors(),
                report.sections().stream().map(this::toSectionViewDto).toList(),
                report.paintMeasurements(),
                report.globalMedia().stream().map(this::toMediaViewDto).toList());

    }

    private ReportSectionViewDto toSectionViewDto(ReportSectionDto section) {
        return new ReportSectionViewDto(
                section.id(), section.sectionKey(), section.orderNo(), section.summary(),
                section.items(),
                section.media().stream().map(this::toMediaViewDto).toList());
    }

    private ReportMediaViewDto toMediaViewDto(ReportMediaDto media) {
        return new ReportMediaViewDto(
                media.id(), media.kind(), mediaUrlService.generateViewUrl(media.s3Key()), media.status(), media.orderNo());
    }
}
