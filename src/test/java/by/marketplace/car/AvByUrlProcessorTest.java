package by.marketplace.car;

import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AvByUrlProcessorTest {

    @ParameterizedTest(name = "{0} → {1}")
    @CsvSource({
            "https://cars.av.by/bmw/123,         https://cars.av.by/bmw/123",
            "https://CARS.AV.BY/bmw/123,         https://cars.av.by/bmw/123",
            "https://cars.av.by/bmw/123?utm=abc, https://cars.av.by/bmw/123",
            "https://cars.av.by/bmw/123#photo,   https://cars.av.by/bmw/123"
    })
    void shouldNormalizeListingUrl(String url, String expectedUrl) {
        String actualUrl = AvByUrlProcessor.validateAndNormalize(url);

        assertThat(actualUrl).isEqualTo(expectedUrl);
    }

    @ParameterizedTest(name = "[{index}] invalid URL: {0}")
    @NullAndEmptySource
    @ValueSource(strings = {
            "http://cars.av.by/bmw/123",
            "https://example.com/bmw/123",
            "https://av.by/bmw/123",
            "https://cars.av.by:8080/bmw/123",
            "https://cars.av.by",
            "https://cars.av.by/",
            "https://cars.av.by/bmw/invalid path",
            "https:/bmw/123"
    })
    void shouldRejectInvalidListingUrl(String url) {
        AppException exception = assertThrows(AppException.class,
                () -> AvByUrlProcessor.validateAndNormalize(url));

        assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.INVALID_AvBy_URL);
    }
}
