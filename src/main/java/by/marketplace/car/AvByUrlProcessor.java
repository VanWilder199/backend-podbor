package by.marketplace.car;

import by.marketplace.shared.exception.AppException;
import by.marketplace.shared.exception.ErrorCode;

import java.net.URI;
import java.net.URISyntaxException;

public class AvByUrlProcessor {

    public static String validateAndNormalize(String url) {
        if (url == null || url.isBlank()) {
            throw new AppException(ErrorCode.INVALID_AvBy_URL);
        }

        try {
            URI uri = new URI(url);
            String path = uri.getPath();
            boolean isHttps = "https".equals(uri.getScheme());
            boolean isAllowedHost = "cars.av.by".equalsIgnoreCase(uri.getHost());
            boolean hasNoExplicitPort = uri.getPort() == -1;
            boolean hasListingPath = path != null && !path.isBlank() && !"/".equals(path);

            if (isHttps && isAllowedHost && hasNoExplicitPort && hasListingPath) {
                return new URI(uri.getScheme(), uri.getHost().toLowerCase(), path, null, null).toString();
            }

        } catch (URISyntaxException e) {
            throw new AppException(ErrorCode.INVALID_AvBy_URL);
        }
        throw new AppException(ErrorCode.INVALID_AvBy_URL);
    }
}
