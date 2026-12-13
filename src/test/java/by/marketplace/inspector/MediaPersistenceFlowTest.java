package by.marketplace.inspector;

import by.marketplace.AbstractIntegrationTest;
import by.marketplace.inspector.dto.MediaKind;
import by.marketplace.inspector.service.MediaPersistenceService;
import by.marketplace.jooq.tables.records.ReportMediaRecord;
import org.jooq.DSLContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.UUID;

import static by.marketplace.jooq.Tables.REPORTS;
import static by.marketplace.jooq.Tables.REPORT_MEDIA;
import static by.marketplace.jooq.Tables.REPORT_SECTION;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class MediaPersistenceFlowTest extends AbstractIntegrationTest {

    private final DSLContext dsl;
    private final MediaPersistenceService mediaPersistenceService;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public MediaPersistenceFlowTest(
            DSLContext dsl,
            MediaPersistenceService mediaPersistenceService,
            PlatformTransactionManager transactionManager
    ) {
        this.dsl = dsl;
        this.mediaPersistenceService = mediaPersistenceService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Test
    void saveConfirmedMedia_persistsMediaAndBumpsUpdatedAt() {
        UUID reportId = insertReport();
        dsl.update(REPORTS)
                .set(REPORTS.UPDATED_AT, OffsetDateTime.now().minusDays(1))
                .where(REPORTS.ID.eq(reportId))
                .execute();

        String s3Key = "reports/" + reportId + "/photo.jpg";

        mediaPersistenceService.saveConfirmedMedia(reportId, null, s3Key, MediaKind.PHOTO, "uploaded");

        ReportMediaRecord media = dsl.selectFrom(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .fetchOne();

        assertThat(media).isNotNull();
        assertThat(media.getS3Key()).isEqualTo(s3Key);
        assertThat(media.getKind()).isEqualTo("PHOTO");
        assertThat(media.getStatus()).isEqualTo("uploaded");

        OffsetDateTime updatedAt = dsl.selectFrom(REPORTS)
                .where(REPORTS.ID.eq(reportId))
                .fetchOne(REPORTS.UPDATED_AT);

        assertThat(updatedAt).isAfter(OffsetDateTime.now().minusMinutes(1));
    }

    @Test
    void saveConfirmedMedia_rollsBackMediaWhenSameTransactionFails() {
        UUID reportId = insertReport();

        assertThatThrownBy(() -> transactionTemplate.execute(status -> {
            mediaPersistenceService.saveConfirmedMedia(
                    reportId, null, "reports/" + reportId + "/photo.jpg", MediaKind.PHOTO, "uploaded");

            dsl.update(REPORTS)
                    .set(REPORTS.UPDATED_AT, (OffsetDateTime) null)
                    .where(REPORTS.ID.eq(reportId))
                    .execute();

            return null;
        })).isInstanceOf(RuntimeException.class);

        assertThat(dsl.selectFrom(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .fetch()).isEmpty();
    }

    @Test
    void saveConfirmedMedia_appendsOrderNoWithinSection() {
        UUID reportId = insertReport();
        UUID sectionId = insertSection(reportId);

        mediaPersistenceService.saveConfirmedMedia(reportId, sectionId, "reports/" + reportId + "/a.jpg", MediaKind.PHOTO, "uploaded");
        mediaPersistenceService.saveConfirmedMedia(reportId, sectionId, "reports/" + reportId + "/b.jpg", MediaKind.PHOTO, "uploaded");

        var orderNos = dsl.select(REPORT_MEDIA.S3_KEY, REPORT_MEDIA.ORDER_NO)
                .from(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .orderBy(REPORT_MEDIA.ORDER_NO)
                .fetch(r -> r.get(REPORT_MEDIA.ORDER_NO));

        assertThat(orderNos).containsExactly(0, 1);
    }

    @Test
    void saveConfirmedMedia_numbersGlobalAndSectionMediaIndependently() {
        UUID reportId = insertReport();
        UUID sectionId = insertSection(reportId);

        mediaPersistenceService.saveConfirmedMedia(reportId, sectionId, "reports/" + reportId + "/a.jpg", MediaKind.PHOTO, "uploaded");
        mediaPersistenceService.saveConfirmedMedia(reportId, null, "reports/" + reportId + "/video.mp4", MediaKind.VIDEO, "pending");
        mediaPersistenceService.saveConfirmedMedia(reportId, null, "reports/" + reportId + "/odometer.jpg", MediaKind.PHOTO, "uploaded");

        var sectionOrderNo = dsl.selectFrom(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .and(REPORT_MEDIA.SECTION_ID.isNotNull())
                .fetchOne(REPORT_MEDIA.ORDER_NO);

        var globalOrderNos = dsl.select(REPORT_MEDIA.ORDER_NO)
                .from(REPORT_MEDIA)
                .where(REPORT_MEDIA.REPORT_ID.eq(reportId))
                .and(REPORT_MEDIA.SECTION_ID.isNull())
                .orderBy(REPORT_MEDIA.ORDER_NO)
                .fetch(r -> r.get(REPORT_MEDIA.ORDER_NO));

        assertThat(sectionOrderNo).isEqualTo(0);
        assertThat(globalOrderNos).containsExactly(0, 1);
    }

    @Test
    void saveConfirmedMedia_duplicateS3Key_isIdempotent() {
        UUID reportId = insertReport();
        String s3Key = "reports/" + reportId + "/photo.jpg";

        mediaPersistenceService.saveConfirmedMedia(reportId, null, s3Key, MediaKind.PHOTO, "uploaded");
        // повторный confirm с тем же s3Key (ретрай клиента) не должен бросить исключение
        mediaPersistenceService.saveConfirmedMedia(reportId, null, s3Key, MediaKind.PHOTO, "uploaded");

        int count = dsl.fetchCount(REPORT_MEDIA,
                REPORT_MEDIA.REPORT_ID.eq(reportId).and(REPORT_MEDIA.S3_KEY.eq(s3Key)));

        assertThat(count).isEqualTo(1);
    }

    private UUID insertReport() {
        return dsl.insertInto(REPORTS)
                .set(REPORTS.STATUS, "draft")
                .returning(REPORTS.ID)
                .fetchOne(REPORTS.ID);
    }

    private UUID insertSection(UUID reportId) {
        return dsl.insertInto(REPORT_SECTION)
                .set(REPORT_SECTION.REPORT_ID, reportId)
                .set(REPORT_SECTION.SECTION_KEY, "test")
                .set(REPORT_SECTION.ORDER_NO, 0)
                .set(REPORT_SECTION.SUMMARY, "")
                .returning(REPORT_SECTION.ID)
                .fetchOne(REPORT_SECTION.ID);
    }
}
