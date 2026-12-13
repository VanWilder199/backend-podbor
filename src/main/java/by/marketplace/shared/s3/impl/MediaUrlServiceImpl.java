package by.marketplace.shared.s3.impl;

import by.marketplace.config.S3Properties;
import by.marketplace.shared.s3.MediaUrlService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.time.Duration;

@Service
@Slf4j
public class MediaUrlServiceImpl implements MediaUrlService {
    private final S3Presigner s3Presigner;
    private final S3Properties s3Properties;

    public MediaUrlServiceImpl(S3Presigner s3Presigner, S3Properties s3Properties) {
        this.s3Presigner = s3Presigner;
        this.s3Properties = s3Properties;
    }


    @Override
    public String generateViewUrl(String s3Key) {
        GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                .signatureDuration(Duration.ofMinutes(s3Properties.presignedUrlTtlMinutes()))
                .getObjectRequest(b -> b.bucket(s3Properties.bucket()).key(s3Key)).build();

        String url = s3Presigner.presignGetObject(presignRequest).url().toString();

        log.debug("Presigned GET issued: s3Key={}, ttlMinutes={}", s3Key, s3Properties.presignedUrlTtlMinutes());

        return url;
    }
}
