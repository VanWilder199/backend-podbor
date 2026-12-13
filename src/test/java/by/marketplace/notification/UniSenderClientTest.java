package by.marketplace.notification;

import by.marketplace.config.UnisenderProperties;
import by.marketplace.shared.exception.AppException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withBadRequest;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class UniSenderClientTest {

    private MockRestServiceServer server;
    private UniSenderClient client;

    @BeforeEach
    void setUp() {
        UnisenderProperties properties = new UnisenderProperties(
                "test-key", "ru", "TestSender", "Test", "sender@test.by", "123");

        RestClient.Builder builder = RestClient.builder()
                .baseUrl("https://api.unisender.com/" + properties.region() + "/api")
                .defaultUriVariables(Map.of("apiKey", properties.apiKey()));
        server = MockRestServiceServer.bindTo(builder).build();

        client = new UniSenderClient(builder.build(), properties);
    }

    @Test
    void sendSms_succeeds_whenResponseHasSmsId() {
        server.expect(requestTo(containsString("/sendSms")))
                .andRespond(withSuccess("{\"result\":{\"sms_id\":123}}", MediaType.APPLICATION_JSON));

        client.sendSms("+375291234567", "text");

        server.verify();
    }

    @Test
    void sendSms_throws_onTopLevelApiError() {
        server.expect(requestTo(containsString("/sendSms")))
                .andRespond(withSuccess("{\"error\":\"invalid api_key\",\"code\":\"invalid_api_key\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);
    }

    @Test
    void sendSms_retriesThreeTimes_on5xx() {
        server.expect(ExpectedCount.times(3), requestTo(containsString("/sendSms")))
                .andRespond(withServerError());

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);

        server.verify();
    }

    @Test
    void sendSms_doesNotRetry_on4xx() {
        server.expect(ExpectedCount.once(), requestTo(containsString("/sendSms")))
                .andRespond(withBadRequest());

        assertThatThrownBy(() -> client.sendSms("+375291234567", "text"))
                .isInstanceOf(AppException.class);

        server.verify();
    }

    @Test
    void sendEmail_throws_whenResultHasPerRecipientError() {
        server.expect(requestTo(containsString("/sendEmail")))
                .andRespond(withSuccess("""
                        {"result":[{"index":0,"email":"a@b.com","errors":[{"code":"unchecked_sender_email","message":"not confirmed"}]}]}
                        """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.sendEmail("a@b.com", "subject", "<p>hi</p>"))
                .isInstanceOf(AppException.class);
    }
}
