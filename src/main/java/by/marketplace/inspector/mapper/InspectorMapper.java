package by.marketplace.inspector.mapper;

import by.marketplace.admin.dto.ModerationInspectorDto;
import by.marketplace.inspector.dto.InspectorCompanyDto;
import by.marketplace.inspector.dto.InspectorDto;
import by.marketplace.jooq.tables.records.InspectorCompaniesRecord;
import by.marketplace.jooq.tables.records.InspectorsRecord;
import org.springframework.stereotype.Component;

@Component
public class InspectorMapper {

    public InspectorDto toDto(InspectorsRecord inspector) {
        return new InspectorDto(
                inspector.getId(),
                inspector.getTelegramUserId(),
                inspector.getFullName(),
                inspector.getPhone(),
                inspector.getEmail(),
                inspector.getStatus()
        );
    }

    public ModerationInspectorDto toModerationDto(InspectorsRecord inspector) {
        return new ModerationInspectorDto(
                inspector.getId(),
                inspector.getFullName(),
                inspector.getPhone(),
                inspector.getEmail(),
                inspector.getStatus()
        );
    }

    public InspectorCompanyDto toCompanyDto(InspectorCompaniesRecord company) {
        return new InspectorCompanyDto(
                company.getId(),
                company.getName(),
                company.getCity(),
                company.getLogoUrl()
        );
    }
}
