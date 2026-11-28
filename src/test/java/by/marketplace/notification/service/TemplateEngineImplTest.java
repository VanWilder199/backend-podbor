package by.marketplace.notification.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateEngineImplTest {

    private TemplateEngineImpl renderer;

    @BeforeEach
    void setUp() {
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);

        SpringTemplateEngine templateEngine = new SpringTemplateEngine();
        templateEngine.setTemplateResolver(resolver);

        renderer = new TemplateEngineImpl(templateEngine);
    }

    @Test
    void renderOtpHtml_containsCode() {
        assertThat(renderer.renderOtpHtml("654321")).contains("654321");
    }

    @Test
    void renderNotificationHtml_escapesHtmlInMessage() {
        String html = renderer.renderNotificationHtml("<script>alert(1)</script>");

        assertThat(html)
                .doesNotContain("<script>")
                .contains("&lt;script&gt;");
    }

    @Test
    void renderReportPublishedHtml_containsViewUrl() {
        assertThat(renderer.renderReportPublishedHtml("https://example.by/reports/view?token=abc"))
                .contains("https://example.by/reports/view?token=abc");
    }
}
