package by.marketplace.inspector.service.impl;

import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.service.MediaPersistenceService;
import lombok.extern.slf4j.Slf4j;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

import static by.marketplace.jooq.Tables.REPORTS;
import static by.marketplace.jooq.Tables.REPORT_MEDIA;
import static org.jooq.impl.DSL.max;

@Slf4j
@Service
public class MediaPersistenceServiceImpl implements MediaPersistenceService {
    private final DSLContext dslContext;

    public MediaPersistenceServiceImpl(DSLContext dslContext) {
        this.dslContext = dslContext;
    }

    @Transactional
    @Override
    public void saveConfirmedMedia(UUID reportId, UUID sectionId, String s3Key, MediaKind kind, String status) {
        dslContext.update(REPORTS)
                .set(REPORTS.UPDATED_AT, OffsetDateTime.now())
                .where(REPORTS.ID.eq(reportId))
                .execute();

        Condition sectionCondition = sectionId == null
                ? REPORT_MEDIA.SECTION_ID.isNull()
                : REPORT_MEDIA.SECTION_ID.eq(sectionId);

        Integer maxOrderNo = dslContext.select(max(REPORT_MEDIA.ORDER_NO))
                .from(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .and(sectionCondition)
                .fetchOne(max(REPORT_MEDIA.ORDER_NO));

        int nextOrdernNo = Optional.ofNullable(maxOrderNo).orElse(-1) + 1;

        dslContext.insertInto(REPORT_MEDIA)
                .set(REPORT_MEDIA.REPORT_ID, reportId)
                .set(REPORT_MEDIA.SECTION_ID, sectionId)
                .set(REPORT_MEDIA.S3_KEY, s3Key)
                .set(REPORT_MEDIA.KIND, kind.toString())
                .set(REPORT_MEDIA.STATUS, status)
                .set(REPORT_MEDIA.ORDER_NO, nextOrdernNo)
                .onConflict(REPORT_MEDIA.REPORT_ID, REPORT_MEDIA.S3_KEY)
                .doNothing()
                .execute();

        log.debug("Confirmed media persisted: reportId={}, sectionId={}, kind={}, status={}, s3Key={}",
                reportId, sectionId, kind, status, s3Key);
    }
}
