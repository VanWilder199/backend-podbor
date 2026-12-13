package by.marketplace.inspector.service.impl;

import by.marketplace.auth.dto.Channel;
import by.marketplace.inspector.TelegramUser;
import by.marketplace.inspector.dto.InspectorDto;
import by.marketplace.inspector.dto.RegisterInspectorRequest;
import by.marketplace.inspector.enums.InspectorStatus;
import by.marketplace.inspector.mapper.InspectorMapper;
import by.marketplace.inspector.service.InspectorService;
import by.marketplace.jooq.tables.records.InspectorsRecord;
import by.marketplace.notification.NotificationSender;
import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static by.marketplace.jooq.Tables.INSPECTORS;

@Slf4j
@Service
public class InspectorServiceImpl implements InspectorService {
    private final DSLContext dsl;
    private final InspectorMapper mapper;
    private final NotificationSender notificationSender;

    public InspectorServiceImpl(DSLContext dsl, InspectorMapper mapper, NotificationSender notificationSender) {
        this.dsl = dsl;
        this.mapper = mapper;
        this.notificationSender = notificationSender;
    }


    @Override
    public InspectorDto findByTelegramId(long telegramUserId) {
        InspectorsRecord  inspectorsRecord = dsl.selectFrom(INSPECTORS)
                .where(INSPECTORS.TELEGRAM_USER_ID.eq(telegramUserId))
                .limit(1)
                .fetchOne();

        if (inspectorsRecord == null) {
            throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND);
        }

        return mapper.toDto(inspectorsRecord);
    }

    @Override
    @Transactional
    public InspectorDto register(TelegramUser telegramUser, RegisterInspectorRequest req) {
        Optional<InspectorsRecord> inspectorsRecord =  dsl.insertInto(INSPECTORS)
                .set(INSPECTORS.TELEGRAM_USER_ID, telegramUser.id())
                .set(INSPECTORS.FULL_NAME, req.fullName())
                .set(INSPECTORS.PHONE, req.phone())
                .set(INSPECTORS.EMAIL, req.email())
                .onConflict(INSPECTORS.TELEGRAM_USER_ID)
                .doNothing()
                 .returning()
                .fetchOptional();


         InspectorsRecord record = inspectorsRecord.orElseThrow(() -> new AppException(ErrorCode.INSPECTOR_ALREADY_REGISTERED));

         log.info("Inspector registered: inspectorId={}, tgUserId={}",
                 record.getId(), record.getTelegramUserId());

         return mapper.toDto(record);
    }

    @Override
    public List<InspectorDto> listInspectors(String status) {
        Condition condition = status == null ? DSL.noCondition() : INSPECTORS.STATUS.eq(status);

        return dsl.selectFrom(INSPECTORS)
                .where(condition)
                .fetch()
                .stream()
                .map(mapper::toDto)
                .toList();
    }

    @Override
    @Transactional
    public InspectorDto verifyInspector(UUID inspectorId, UUID adminId) {
         InspectorsRecord inspector = requirePendingInspector(inspectorId);

        dsl.update(INSPECTORS)
                .set(INSPECTORS.STATUS, InspectorStatus.VERIFIED.getCode())
                .where(INSPECTORS.ID.eq(inspectorId))
                .execute();

         log.info("Inspector verified: inspectorId={}, adminId={}", inspectorId, adminId);

         notificationSender.notify(Channel.EMAIL, inspector.getEmail(), "Ваш аккаунт подборщика подтверждён");

         return findByTelegramId(inspector.getTelegramUserId());
    }

    @Override
    @Transactional
    public InspectorDto banInspector(UUID inspectorId, UUID adminId, String reason) {
        InspectorsRecord inspectorsRecord = requireNonBannedInspector(inspectorId);

        dsl.update(INSPECTORS)
                .set(INSPECTORS.STATUS, InspectorStatus.BANNED.getCode())
                .where(INSPECTORS.ID.eq(inspectorId))
                .execute();

        log.warn("Inspector banned: inspectorId={}, adminId={}, previousStatus={}, reasonLength={}",
                inspectorId, adminId, inspectorsRecord.getStatus(),
                reason == null ? 0 : reason.length());

        notificationSender.notify(Channel.EMAIL, inspectorsRecord.getEmail(),
                "Ваш аккаунт подборщика заблокирован: " + reason);

        return findByTelegramId(inspectorsRecord.getTelegramUserId());
    }

    @Override
    public InspectorsRecord requireVerified(long telegramUserid) {
        InspectorsRecord inspector = dsl.selectFrom(INSPECTORS)
                .where(INSPECTORS.TELEGRAM_USER_ID.eq(telegramUserid))
                .limit(1)
                .fetchOne();


        if (inspector == null) {
            throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND);
        }

        if (InspectorStatus.BANNED.getCode().equals(inspector.getStatus())) {
            throw new AppException(ErrorCode.INSPECTOR_BANNED);
        }

        if (!InspectorStatus.VERIFIED.getCode().equals(inspector.getStatus())) {
            throw new AppException(ErrorCode.INSPECTOR_NOT_VERIFIED);
        }

        return inspector;
    }

    private InspectorsRecord requireInspector(UUID id) {
        InspectorsRecord inspectorsRecord = dsl.selectFrom(INSPECTORS)
                .where(INSPECTORS.ID.eq(id))
                .fetchOne();

        if (inspectorsRecord == null) {
            throw new AppException(ErrorCode.INSPECTOR_NOT_FOUND);
        }
        return inspectorsRecord;
    }

    private InspectorsRecord requirePendingInspector(UUID id) {
        InspectorsRecord inspector = requireInspector(id);
        if (!InspectorStatus.PENDING.getCode().equals(inspector.getStatus())) {
            throw new AppException(ErrorCode.INSPECTOR_NOT_PENDING);
        }
        return inspector;
    }

    private InspectorsRecord requireNonBannedInspector(UUID id) {
        InspectorsRecord inspector = requireInspector(id);
        if (InspectorStatus.BANNED.getCode().equals(inspector.getStatus())) {
            throw new AppException(ErrorCode.INSPECTOR_ALREADY_BANNED);
        }
        return inspector;
    }
}
