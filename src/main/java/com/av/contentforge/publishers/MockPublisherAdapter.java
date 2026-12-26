package com.av.contentforge.publishers;

import com.av.contentforge.spi.PublishRequest;
import com.av.contentforge.spi.PublishResult;
import com.av.contentforge.spi.PublisherAdapter;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "contentforge.publisher.mode", havingValue = "mock", matchIfMissing = true)
public class MockPublisherAdapter implements PublisherAdapter {

    @Override
    public String platform() {
        return "MOCK_BLOG";
    }

    @Override
    public PublishResult publish(PublishRequest request) {
        String fakeId = "mock-" + UUID.nameUUIDFromBytes(request.idempotencyKey().getBytes());
        return new PublishResult(
                true,
                fakeId,
                "http://localhost:8080/mock-posts/" + fakeId,
                null
        );
    }
}